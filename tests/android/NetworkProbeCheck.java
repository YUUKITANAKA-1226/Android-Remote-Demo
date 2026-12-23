package io.pocketfit.remote;

public final class NetworkProbeCheck {
    private static void feedCleanStep(NetworkProbe probe, int step, int count, long startMs) {
        for (int seq = 0; seq < count; seq++) {
            probe.onProbePacket(step, seq, startMs + seq);
        }
    }

    public static void main(String[] args) {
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

        System.out.println("NetworkProbeCheck passed");
    }
}
