package io.pocketfit.remote;

import java.util.ArrayList;
import java.util.List;

// Pre-flight network probe: measures the actual delivery path (host -> client UDP)
// at stepped bitrates and recommends initial streaming settings.
final class NetworkProbe {
    static final int[] DEFAULT_RATES_KBPS = {1000, 2000, 4000, 6000, 8000, 10000, 15000, 20000, 30000};
    static final int DEFAULT_STEP_DURATION_MS = 2000;
    static final int PACKET_BYTES = 1200;

    // Share of the stable bandwidth usable for video. The rest goes to FEC (~12.5%
    // parity), audio/control/encryption overhead, and headroom for variation.
    private static final double VIDEO_SHARE = 0.67;

    record Result(boolean udpOk, int stableBandwidthKbps, long avgRttMs, double lossPct, double jitterMs,
                  String quality, int height, int fps, int bitrateMbps) { }

    private static final class StepStat {
        final int rateKbps;
        int received;
        int maxSeq = -1;
        long firstArrivalMs = -1;
        long lastArrivalMs = -1;
        long prevArrivalMs = -1;
        double jitterSum;
        int jitterSamples;

        StepStat(int rateKbps) {
            this.rateKbps = rateKbps;
        }

        synchronized void note(int seq, long arrivedAtMs) {
            received++;
            if (seq > maxSeq) maxSeq = seq;
            if (firstArrivalMs < 0) firstArrivalMs = arrivedAtMs;
            if (prevArrivalMs >= 0) {
                double gap = arrivedAtMs - prevArrivalMs;
                // Expected gap for this step, in ms.
                double expected = PACKET_BYTES * 8.0 / rateKbps;
                jitterSum += Math.abs(gap - expected);
                jitterSamples++;
            }
            prevArrivalMs = arrivedAtMs;
            lastArrivalMs = arrivedAtMs;
        }

        synchronized double lossPct() {
            if (maxSeq < 0) return 100.0;
            int sent = maxSeq + 1;
            return sent <= 0 ? 100.0 : Math.max(0.0, 100.0 * (sent - received) / sent);
        }

        synchronized double jitterMs() {
            return jitterSamples == 0 ? 0.0 : jitterSum / jitterSamples;
        }
    }

    private final List<StepStat> steps = new ArrayList<>();
    private final int[] ratesKbps;

    NetworkProbe(int[] ratesKbps) {
        this.ratesKbps = ratesKbps.clone();
        for (int rate : ratesKbps) steps.add(new StepStat(rate));
    }

    static NetworkProbe withDefaults() {
        return new NetworkProbe(DEFAULT_RATES_KBPS);
    }

    void onProbePacket(int step, int seq, long arrivedAtMs) {
        if (step < 0 || step >= steps.size()) return;
        steps.get(step).note(seq, arrivedAtMs);
    }

    Result finish(long avgRttMs, boolean udpOk) {
        if (!udpOk) {
            return new Result(false, 0, avgRttMs, 100.0, 0.0, "測定不可", 480, 30, 1);
        }
        int stableKbps = 0;
        double totalLoss = 0.0;
        double totalJitter = 0.0;
        int counted = 0;
        for (StepStat step : steps) {
            double loss = step.lossPct();
            double jitter = step.jitterMs();
            totalLoss += loss;
            totalJitter += jitter;
            counted++;
            // Stable = highest step whose loss stays under 1%.
            if (loss < 1.0) stableKbps = step.rateKbps;
        }
        double lossPct = counted == 0 ? 100.0 : totalLoss / counted;
        double jitterMs = counted == 0 ? 0.0 : totalJitter / counted;

        int videoKbps = (int) (stableKbps * VIDEO_SHARE);
        int bitrateMbps = Math.max(1, Math.min(20, (int) Math.floor(videoKbps / 1000.0)));
        int height;
        int fps;
        String quality;
        if (bitrateMbps >= 15) { height = 1080; fps = 60; quality = "良好"; }
        else if (bitrateMbps >= 10) { height = 1080; fps = 40; quality = "やや良好"; }
        else if (bitrateMbps >= 6) { height = 1080; fps = 30; quality = "普通"; }
        else if (bitrateMbps >= 4) { height = 900; fps = 30; quality = "やや不安定"; }
        else if (bitrateMbps >= 2) { height = 720; fps = 30; quality = "不安定"; }
        else if (bitrateMbps >= 1) { height = 540; fps = 30; quality = "かなり悪い"; }
        else { height = 480; fps = 30; quality = "極めて悪い"; }
        return new Result(true, stableKbps, avgRttMs, lossPct, jitterMs, quality, height, fps, bitrateMbps);
    }
}
