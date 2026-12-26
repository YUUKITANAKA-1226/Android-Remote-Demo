package io.pocketfit.remote;

public final class FrameTimingCheck {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) {
        var ring = new FrameTiming();
        for (long id = 1; id <= 66; id++)
            ring.add(new FrameTiming.Frame(id, id * 100, 0, 1, 0));
        check(ring.find(100) == null && ring.find(6600).id() == 66 && ring.find(300).id() == 3);
        check(!ring.find(300).expired(100_000_000) && ring.find(300).expired(100_000_001));
        var latest = new FrameTiming.Frame(67, 6700, 0, 30_000_000, 0);
        check(!FrameTiming.pastDisplayDeadline(latest, 1, .5f, 100_000_000));
        check(FrameTiming.pastDisplayDeadline(latest, 1, .5f, 100_000_001));
        check(!FrameTiming.pastDisplayDeadline(latest, 1, 1f, 129_999_999));
        check(FrameTiming.pastDisplayDeadline(latest, 1, 1f, 130_000_000));
        check(!FrameTiming.pastDisplayDeadline(null, 0, 1f, 130_000_000));
        check(FrameTiming.repairDeadline(1000, 1098, 50) == 1100);
        check(FrameTiming.repairDeadline(1000, 1020, 20) == 1040);
        check(FrameTiming.internetRepairDeadline(1000, 1017, 10, 60, 29, 900) == 1050);
        check(FrameTiming.internetRepairDeadline(1000, 1017, 10, 60, 29, 1018) == 1027);
        check(FrameTiming.internetRepairDeadline(4000, 4017, 10, 60, 29, 1000) == 4027);
        check(FrameTiming.internetRepairDeadline(1000, 1017, 10, 60, 80, 990) == 1027);
        check(FrameTiming.internetRepairDeadline(1000, 1017, 10, 120, 29, 990) == 1027);
        check(FrameTiming.internetRepairDeadline(1000, 1098, 50, 60, 29, 990) == 1100);
        long tick = 33_333_332;
        check(FrameTiming.blend(tick, 0, tick, tick, false) == 1f);
        check(FrameTiming.blend(2*tick + tick/2, tick, 2*tick, tick, false) == .5f);
        check(FrameTiming.blend(2*tick + tick/2, tick, 2*tick, tick, true) == 1f);
        check(FrameTiming.suppressBlend(3*tick, tick, false));
        check(FrameTiming.suppressBlend(tick, tick, true));
        check(!FrameTiming.suppressBlend(tick, tick, false));
        check(FrameTiming.sceneChange(255*3*100, 100, 256));
        check(FrameTiming.sceneChange(255*3*4, 4, 256));
        check(!FrameTiming.sceneChange(10*3*256, 0, 256));
    }
}
