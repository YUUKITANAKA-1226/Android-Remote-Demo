package io.pocketfit.remote;

public final class NetworkProbeCheck {
    private static void feedCleanStep(NetworkProbe probe, int step, int count, long startMs) {
        for (int seq = 0; seq < count; seq++) {
            probe.onProbePacket(step, seq, startMs + Math.round(seq * NetworkProbe.PACKET_BYTES * 8.0 / NetworkProbe.DEFAULT_RATES_KBPS[step]));
        }
    }

    public static void main(String[] args) {
        var queued = new NetworkProbe(new int[]{30000});
        queued.baseline(50);
        queued.notePing(5500, 3021);
        for (int i = 0; i < 6250; i++)
            queued.onProbePacket(0, i, 3000 + Math.round(i * 10000.0 / 6249));
        var delayed = queued.finish(471, true, new int[]{6250}, 0);
        var row = delayed.steps().get(0);
        if (delayed.stableBandwidthKbps() != 0 || delayed.lossPct() != 0 || !delayed.highLatency()
                || delayed.baselineMs() != 50 || row.peakRttMs() != 3021 || delayed.receiveSpanMs() != 10000
                || Math.abs(row.actualKbps() - 6000) > 2)
            throw new AssertionError(delayed.details());

        // Default probe must cover all 9 host steps (1..30 Mbps).
        if (NetworkProbe.DEFAULT_RATES_KBPS.length != 9
                || NetworkProbe.DEFAULT_RATES_KBPS[6] != 15000
                || NetworkProbe.DEFAULT_RATES_KBPS[7] != 20000
                || NetworkProbe.DEFAULT_RATES_KBPS[8] != 30000) {
            throw new AssertionError("DEFAULT_RATES_KBPS must match host 9 steps");
        }

        // All 9 steps clean -> 30 Mbps stable, 20 Mbps recommended, 1080p60.
        var full = NetworkProbe.withDefaults();
        for (int step = 0; step < 9; step++) feedCleanStep(full, step, 20, step * 2000L);
        var fullRes = full.finish(12, true);
        if (!fullRes.udpOk() || fullRes.stableBandwidthKbps() != 30000
                || fullRes.bitrateMbps() != 20 || fullRes.height() != 1080 || fullRes.fps() != 60) {
            throw new AssertionError("30 Mbps probe result: " + fullRes);
        }

        // Up to 20 Mbps clean (step 8 has loss) -> 20 Mbps stable, 13 Mbps recommended, 1080p40.
        var mid = NetworkProbe.withDefaults();
        for (int step = 0; step < 8; step++) feedCleanStep(mid, step, 20, step * 2000L);
        mid.onProbePacket(8, 0, 16000L);
        mid.onProbePacket(8, 10, 16010L); // heavy loss
        var midRes = mid.finish(15, true);
        if (midRes.stableBandwidthKbps() != 20000 || midRes.bitrateMbps() != 13
                || midRes.height() != 1080 || midRes.fps() != 40) {
            throw new AssertionError("20 Mbps probe result: " + midRes);
        }

        // Up to 15 Mbps clean -> 15 Mbps stable, 10 Mbps recommended, 1080p40.
        var step6 = NetworkProbe.withDefaults();
        for (int step = 0; step < 7; step++) feedCleanStep(step6, step, 20, step * 2000L);
        var step6Res = step6.finish(18, true);
        if (step6Res.stableBandwidthKbps() != 15000 || step6Res.bitrateMbps() != 10
                || step6Res.height() != 1080 || step6Res.fps() != 40) {
            throw new AssertionError("15 Mbps probe result: " + step6Res);
        }

        // Issue #51: single packet at 30 Mbps without sent counts must not be rated stable.
        var singleOnly = NetworkProbe.withDefaults();
        singleOnly.onProbePacket(8, 0, 16000L);
        var singleRes = singleOnly.finish(-1, true);
        if (singleRes.stableBandwidthKbps() != 0 || "良好".equals(singleRes.quality())) {
            throw new AssertionError("Single-packet probe must not be stable: " + singleRes);
        }

        // Issue #51: tail cutoff with host-reported sent counts must count tail loss.
        var tailCut = NetworkProbe.withDefaults();
        int[] expectedCounts = new int[NetworkProbe.DEFAULT_RATES_KBPS.length];
        for (int step = 0; step < 9; step++) {
            expectedCounts[step] = tailCut.expectedPackets(NetworkProbe.DEFAULT_RATES_KBPS[step]);
        }
        // Steps 0..7 received completely; step 8 drops the second half (tail cutoff).
        for (int step = 0; step < 8; step++) {
            feedCleanStep(tailCut, step, expectedCounts[step], step * 2000L);
        }
        feedCleanStep(tailCut, 8, expectedCounts[8] / 2, 16000L);
        var tailCutRes = tailCut.finish(14, true, expectedCounts, 0);
        if (tailCutRes.stableBandwidthKbps() != 20000 || tailCutRes.bitrateMbps() != 13) {
            throw new AssertionError("Tail-cutoff step must not be rated stable: " + tailCutRes);
        }

        // Issue #51: step where host sending aborted mid-step must not be rated stable.
        var abortedStep = NetworkProbe.withDefaults();
        int[] abortedCounts = expectedCounts.clone();
        abortedCounts[8] = 10;
        for (int step = 0; step < 8; step++) {
            feedCleanStep(abortedStep, step, abortedCounts[step], step * 2000L);
        }
        feedCleanStep(abortedStep, 8, 10, 16000L);
        var abortedRes = abortedStep.finish(14, true, abortedCounts, 1 << 8);
        if (abortedRes.stableBandwidthKbps() != 20000) {
            throw new AssertionError("Aborted host step must not be rated stable: " + abortedRes);
        }
        // Even without abortedMask, far fewer sent packets than expected must not be stable.
        var shortSentRes = abortedStep.finish(14, true, abortedCounts, 0);
        if (shortSentRes.stableBandwidthKbps() != 20000) {
            throw new AssertionError("Under-sent host step must not be rated stable: " + shortSentRes);
        }

        // Issue #51: full clean reception with host-reported sent counts -> 30 Mbps stable.
        var reportedFull = NetworkProbe.withDefaults();
        for (int step = 0; step < 9; step++) {
            feedCleanStep(reportedFull, step, expectedCounts[step], step * 2000L);
        }
        var reportedFullRes = reportedFull.finish(11, true, expectedCounts, 0);
        if (!reportedFullRes.udpOk() || reportedFullRes.stableBandwidthKbps() != 30000
                || reportedFullRes.bitrateMbps() != 20 || !"良好".equals(reportedFullRes.quality())
                || reportedFullRes.lossPct() > 0.01) {
            throw new AssertionError("Full reported probe result: " + reportedFullRes);
        }

        reportedFull.notePing(17000, 3021);
        var high = reportedFull.finish(471, true, expectedCounts, 0);
        if (!high.highLatency() || "良好".equals(high.quality()) || high.stableBandwidthKbps() != 30000)
            throw new AssertionError("fast but delayed");

        // The same loss rate can hide very different bursts. Count unique packets
        // after reordering and include leading and trailing losses.
        var probe = new NetworkProbe(new int[]{1000, 2000, 4000, 6000});
        probe.onProbePacket(0, 1, 10);
        probe.onProbePacket(0, 3, 20);
        probe.onProbePacket(0, 3, 21);
        probe.onProbePacket(0, 2, 70);
        probe.onProbePacket(0, 4, 80);
        probe.onProbePacket(0, Integer.MAX_VALUE, 90);
        probe.onProbePacket(0, -1, 91);
        for (int seq : new int[]{1, 3, 5, 7}) probe.onProbePacket(1, seq, 100 + seq);
        var report = probe.finish(8, true, new int[]{8, 8, 8, 0}, 8);
        var burst = report.steps().get(0);
        var isolated = report.steps().get(1);
        if (burst.sent() != 8 || burst.received() != 4 || burst.lossPct() != 50
                || isolated.lossPct() != 50 || isolated.maxLostRun() != 1 || burst.maxLostRun() != 3
                || burst.maxGapMs() != 50 || Math.abs(burst.jitterMs() - 41.2 / 3) > 0.0001) {
            throw new AssertionError(report.details());
        }
        if (report.steps().get(2).maxLostRun() != 8 || !report.steps().get(3).aborted()
                || !report.details().contains("送信中断") || !report.details().contains("最大受信間隔 —")
                || !report.details().contains("最大連続欠落 3個")) throw new AssertionError(report.details());
        var legacy = probe.finish(-1, true);
        if (!legacy.steps().get(0).estimated() || legacy.steps().get(0).sent() != 5
                || legacy.steps().get(0).maxLostRun() != 1 || !legacy.details().contains("送信数推定")) {
            throw new AssertionError(legacy.details());
        }
        if (!probe.finish(-1, false).steps().isEmpty()) throw new AssertionError("UDP unavailable");
        if (reportedFullRes.steps().size() != 9 || !reportedFullRes.details().contains("30.0 Mbps")
                || reportedFullRes.steps().get(8).maxLostRun() != 0) throw new AssertionError("full report");

        System.out.println("NetworkProbeCheck passed");
    }
}
