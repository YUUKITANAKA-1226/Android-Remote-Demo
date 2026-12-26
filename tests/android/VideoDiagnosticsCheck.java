package io.pocketfit.remote;

public final class VideoDiagnosticsCheck {
    private static void tick(VideoDiagnostics v, long now, long last, boolean waiting, long rendered, boolean expected) {
        v.keyWait.addAndGet(59);
        if (v.retryDue(now, last, waiting, rendered) != expected) throw new AssertionError("tick " + now);
    }

    public static void main(String[] args) {
        var v = new VideoDiagnostics();
        tick(v, 1000, 0, true, 1, false);
        tick(v, 2000, 0, true, 1, false);
        tick(v, 3000, 2500, true, 1, false);
        tick(v, 4000, 2500, true, 1, true);
        tick(v, 5000, 4000, true, 1, false);
        tick(v, 6000, 4000, true, 1, true);
        tick(v, 8000, 6000, true, 1, true);
        tick(v, 10000, 8000, true, 1, false);
        tick(v, 12000, 8000, false, 2, false);
        tick(v, 14000, 8000, true, 2, false);
        if (v.retryDue(16000, 8000, true, 2)) throw new AssertionError("idle");
        tick(v, 18000, 8000, true, 2, false);
        tick(v, 20000, 8000, true, 2, true);
        v.udpIncomplete.incrementAndGet();
        v.submittedKeys.incrementAndGet();
        v.submitted.addAndGet(8);
        v.expired.addAndGet(6);
        String summary = v.summary(2);
        for (String field : new String[]{"入力 8枚", "KF判定 1枚", "表示 2枚", "組立未完 1回",
                "UDP番号飛び 0回", "KF待ち 708", "期限超過 6"})
            if (!summary.contains(field)) throw new AssertionError(summary);
        System.out.println("VideoDiagnosticsCheck passed");
    }
}
