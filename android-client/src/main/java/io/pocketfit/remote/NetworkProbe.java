package io.pocketfit.remote;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

// Pre-flight network probe: measures the actual delivery path (host -> client UDP)
// at stepped bitrates and recommends initial streaming settings.
final class NetworkProbe {
    static final int[] DEFAULT_RATES_KBPS = {1000, 2000, 4000, 6000, 8000, 10000, 15000, 20000, 30000};
    static final int DEFAULT_STEP_DURATION_MS = 2000;
    static final int PACKET_BYTES = 1200;

    // Share of the stable bandwidth usable for video. The rest goes to FEC (~12.5%
    // parity), audio/control/encryption overhead, and headroom for variation.
    private static final double VIDEO_SHARE = 0.67;

    private static boolean delayed(long average, long peak) {
        return average >= 200 || peak >= 500;
    }

    record Result(boolean udpOk, int stableBandwidthKbps, long avgRttMs, double lossPct, double jitterMs,
                  String quality, int height, int fps, int bitrateMbps, int durationMs, List<StepResult> steps,
                  long baselineMs, long peakMs, long receiveSpanMs) {
        boolean highLatency() {
            return delayed(avgRttMs, peakMs);
        }

        private static String ms(long n) { return n < 0 ? "—" : n + "ms"; }

        String details() {
            if (!udpOk) return "UDP 経路を測定できませんでした。";
            StringBuilder text = new StringBuilder("負荷前RTT " + ms(baselineMs) + "　負荷中最大RTT " + ms(peakMs)
                    + "\n全段階の受信時間 " + ms(receiveSpanMs)
                    + "\n速度別の受信結果（各" + durationMs + "ms送信）");
            for (StepResult step : steps) {
                String status = step.aborted ? "送信中断" : !step.complete ? "測定不足" : "";
                if (step.estimated) status += " 送信数推定";
                text.append(String.format(Locale.ROOT, "\n\n%.1f Mbps　%s%s\n受信 %d / 送信 %s　最大連続欠落 %s",
                        step.rateKbps / 1000.0,
                        step.sent == 0 ? "欠落率 —" : String.format(Locale.ROOT, "欠落 %.2f%%", step.lossPct),
                        status.isEmpty() ? "" : "（" + status.trim() + "）", step.received,
                        step.sent == 0 && step.estimated ? "不明" : Integer.toString(step.sent),
                        step.sent == 0 ? "—" : step.maxLostRun + "個"));
                text.append("\n受信時間 " + ms(step.spanMs) + "　実効 "
                        + (step.spanMs <= 0 ? "—" : String.format(Locale.ROOT, "%.2f Mbps", step.actualKbps() / 1000))
                        + "\nRTT 平均 " + ms(step.avgRttMs) + "　最大 " + ms(step.peakRttMs));
                text.append(step.received < 2 ? "\n最大受信間隔 —　ジッター —"
                        : String.format(Locale.ROOT, "\n最大受信間隔 %dms　ジッター %.2fms",
                                step.maxGapMs, step.jitterMs));
            }
            return text.append("\n\n低速でも欠けるか、速度を上げたときに欠け始めるかを比較してください。"
                    + "実効は各段階の最初から最後の受信までの推定値です。RTTはその間に送ったPingの応答で、— は未測定です。送信数推定の段階は末尾の欠落を検出できません。").toString();
        }
    }

    record StepResult(int rateKbps, int sent, int received, boolean estimated, boolean aborted,
                      boolean complete, double lossPct, int maxLostRun, long maxGapMs, double jitterMs,
                      long firstMs, long spanMs, long avgRttMs, long peakRttMs) {
        double actualKbps() {
            // N arrivals span N-1 packet intervals. Avoid inflating a short burst.
            return spanMs > 0 ? (received - 1) * PACKET_BYTES * 8.0 / spanMs : 0;
        }
    }

    private record Ping(long sentMs, long rttMs) { }
    private final List<Ping> pings = new ArrayList<>();
    private long baselineMs = -1;

    void baseline(long rtt) { baselineMs = rtt; }

    void notePing(long sentMs, long rtt) {
        if (rtt >= 0 && pings.size() < 120) pings.add(new Ping(sentMs, rtt));
    }

    private static final class StepStat {
        // Bound allocation even for a malformed sequence number. 50 Mbps for 5s
        // with the smallest supported 200-byte packet needs only 156250 bits.
        private static final int MAX_PACKETS = 200_000;
        final int rateKbps;
        final BitSet seen = new BitSet();
        long firstArrivalMs = -1, lastArrivalMs = -1;
        long maxGapMs;
        double jitterSum;
        int jitterSamples;

        StepStat(int rateKbps) {
            this.rateKbps = rateKbps;
        }

        synchronized void note(int seq, long arrivedAtMs) {
            if (seq < 0 || seq >= MAX_PACKETS || seen.get(seq)) return;
            seen.set(seq);
            if (firstArrivalMs < 0 || arrivedAtMs < firstArrivalMs) firstArrivalMs = arrivedAtMs;
            if (lastArrivalMs >= 0) {
                long gap = Math.max(0, arrivedAtMs - lastArrivalMs);
                maxGapMs = Math.max(maxGapMs, gap);
                double expected = PACKET_BYTES * 8.0 / rateKbps;
                jitterSum += Math.abs(gap - expected);
                jitterSamples++;
            }
            lastArrivalMs = Math.max(lastArrivalMs, arrivedAtMs);
        }

        synchronized StepResult snapshot(int reported, boolean aborted, int minExpected, List<Ping> samples) {
            int received = seen.cardinality();
            boolean estimated = reported < seen.length() || reported > MAX_PACKETS;
            int sent = estimated ? seen.length() : reported;
            // Count holes only after reordering and duplicates have settled.
            int longest = 0;
            for (int start = seen.nextClearBit(0); start < sent; ) {
                int end = seen.nextSetBit(start);
                longest = Math.max(longest, (end < 0 ? sent : end) - start);
                if (end < 0) break;
                start = seen.nextClearBit(end);
            }
            double loss = sent == 0 ? 100.0 : 100.0 * (sent - received) / sent;
            boolean complete = !aborted && (reported < 0 ? received >= 2 : !estimated && sent >= minExpected);
            long sum = 0, peak = -1;
            int count = 0;
            for (Ping ping : samples) {
                if (ping.sentMs < firstArrivalMs || ping.sentMs > lastArrivalMs) continue;
                sum += ping.rttMs;
                peak = Math.max(peak, ping.rttMs);
                count++;
            }
            return new StepResult(rateKbps, sent, received, estimated, aborted, complete, loss,
                    longest, maxGapMs, jitterSamples == 0 ? 0 : jitterSum / jitterSamples,
                    firstArrivalMs, received < 2 ? -1 : lastArrivalMs - firstArrivalMs,
                    count == 0 ? -1 : sum / count, peak);
        }
    }

    private final List<StepStat> steps = new ArrayList<>();
    private final int[] ratesKbps;
    private volatile int stepDurationMs = DEFAULT_STEP_DURATION_MS;

    NetworkProbe(int[] ratesKbps) {
        this.ratesKbps = ratesKbps.clone();
        for (int rate : ratesKbps) steps.add(new StepStat(rate));
    }

    static NetworkProbe withDefaults() {
        return new NetworkProbe(DEFAULT_RATES_KBPS);
    }

    void setStepDurationMs(int ms) {
        if (ms >= 500) stepDurationMs = ms;
    }

    int expectedPackets(int rateKbps) {
        return (int) Math.max(1L, (long) rateKbps * stepDurationMs / (PACKET_BYTES * 8L));
    }

    void onProbePacket(int step, int seq, long arrivedAtMs) {
        if (step < 0 || step >= steps.size()) return;
        steps.get(step).note(seq, arrivedAtMs);
    }

    Result finish(long avgRttMs, boolean udpOk) {
        return finish(avgRttMs, udpOk, null, 0);
    }

    Result finish(long avgRttMs, boolean udpOk, int[] sentCounts, int abortedMask) {
        if (!udpOk) {
            return new Result(false, 0, avgRttMs, 100.0, 0.0, "測定不可", 480, 30, 1, stepDurationMs, Collections.emptyList(), baselineMs, -1, -1);
        }
        long first = Long.MAX_VALUE, last = -1, peak = -1;
        for (Ping ping : pings) peak = Math.max(peak, ping.rttMs);
        int stableKbps = 0;
        double totalLoss = 0.0;
        double totalJitter = 0.0;
        List<StepResult> results = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            StepStat step = steps.get(i);
            int reported = sentCounts != null && i < sentCounts.length ? sentCounts[i] : -1;
            StepResult row = step.snapshot(reported, (abortedMask & (1 << i)) != 0,
                    Math.max(2, expectedPackets(step.rateKbps) / 2), pings);
            results.add(row);
            totalLoss += row.lossPct;
            totalJitter += row.jitterMs;
            if (row.firstMs >= 0) {
                first = Math.min(first, row.firstMs);
                last = Math.max(last, row.firstMs + Math.max(0, row.spanMs));
            }
            // Lossless but queued delivery is not sustainable at the requested rate.
            if (row.complete && row.lossPct < 1.0 && row.actualKbps() >= row.rateKbps * .90) {
                stableKbps = row.rateKbps;
            }
        }
        int counted = results.size();
        double lossPct = counted == 0 ? 100.0 : totalLoss / counted;
        double jitterMs = counted == 0 ? 0.0 : totalJitter / counted;

        int videoKbps = (int) (stableKbps * VIDEO_SHARE);
        int bitrateMbps = Math.max(1, Math.min(20, (int) Math.floor(videoKbps / 1000.0)));
        int height;
        int fps;
        String quality;
        if (stableKbps == 0) { height = 480; fps = 30; quality = "極めて悪い"; }
        else if (bitrateMbps >= 15) { height = 1080; fps = 60; quality = "良好"; }
        else if (bitrateMbps >= 10) { height = 1080; fps = 40; quality = "やや良好"; }
        else if (bitrateMbps >= 6) { height = 1080; fps = 30; quality = "普通"; }
        else if (bitrateMbps >= 4) { height = 900; fps = 30; quality = "やや不安定"; }
        else if (bitrateMbps >= 2) { height = 720; fps = 30; quality = "不安定"; }
        else { height = 540; fps = 30; quality = "かなり悪い"; }
        if (delayed(avgRttMs, peak)) quality = "高遅延（ゲーム非推奨）";
        return new Result(true, stableKbps, avgRttMs, lossPct, jitterMs, quality, height, fps, bitrateMbps,
                stepDurationMs, Collections.unmodifiableList(results), baselineMs, peak, last < 0 ? -1 : last - first);
    }
}
