package io.pocketfit.remote;

// Local monotonic times only. A codec can suppress output or reorder it;
// correlate by presentation timestamp rather than assuming FIFO order.
final class FrameTiming {
    static final long BUDGET_MS = 100;
    static final long BUDGET_NS = BUDGET_MS * 1_000_000L;
    record Frame(long id, long ptsUs, long firstPacketMs, long queuedNs, long generation) {
        boolean expired(long nowNs) { return nowNs - queuedNs >= BUDGET_NS; }
    }

    private final Frame[] ring = new Frame[64];
    private int cursor;

    synchronized void add(Frame frame) {
        ring[cursor] = frame;
        cursor = (cursor + 1) % ring.length;
    }

    synchronized Frame find(long ptsUs) {
        for (int i = 1; i <= ring.length; i++) {
            Frame f = ring[(cursor + ring.length - i) % ring.length];
            if (f == null || f.ptsUs() == ptsUs) return f;
        }
        return null;
    }

    static long repairDeadline(long firstMs, long nowMs, long graceMs) {
        return Math.min(firstMs + BUDGET_MS, nowMs + graceMs);
    }

    // Only spend extra time on an outstanding repair that can plausibly
    // return within three picture periods. Never shorten the existing grace.
    static long internetRepairDeadline(long first, long now, long grace, int fps, long rtt, long sampledAt) {
        long original = repairDeadline(first, now, grace);
        if (rtt <= 0 || rtt > 50 || now < sampledAt || now - sampledAt > 2500 || fps <= 0) return original;
        long limit = first + Math.min(50L, 3000L / fps);
        if (now + rtt >= limit) return original;
        return Math.max(original, Math.min(limit, now + rtt + 4));
    }

    static boolean pastDisplayDeadline(Frame current, long previousQueuedNs, float blend, long nowNs) {
        return (current != null && current.expired(nowNs))
                || (blend < 1f && previousQueuedNs != 0 && nowNs - previousQueuedNs >= BUDGET_NS);
    }

    static boolean suppressBlend(long gapNs, long intervalNs, boolean discontinuity) {
        return discontinuity || gapNs <= 0 || gapNs >= BUDGET_NS || gapNs > 2 * intervalNs;
    }

    static float blend(long now, long prev, long cur, long interval, boolean cut) {
        if (cut || prev == 0 || cur <= prev || now - prev >= BUDGET_NS) return 1f;
        return Math.max(0f, Math.min(1f, (float) (now - prev - interval) / (cur - prev)));
    }

    static boolean sceneChange(long diffSum, int strongPixels, int samples) {
        // A small high-contrast text change can sit below the global cut threshold.
        return diffSum > 0.18 * samples * 3 * 255
                || (strongPixels >= 3 && diffSum < 0.08 * samples * 3 * 255);
    }
}
