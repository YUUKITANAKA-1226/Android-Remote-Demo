package io.pocketfit.remote;

import java.io.IOException;
import java.net.SocketTimeoutException;

public final class PlaybackTraceCheck {
    private static void has(String value, String expected) {
        if (!value.contains(expected)) throw new AssertionError(expected + " missing in " + value);
    }

    public static void main(String[] args) {
        PlaybackTrace trace = new PlaybackTrace(1000);
        trace.initial(1920, 1080, 60, 20000);
        trace.picture(1000, false);
        trace.picture(1000, true);
        has(trace.summary(1010), "1/1（末尾11ms）");
        trace.change(2150, 0, 0, 0, 11000);
        trace.change(3400, 1600, 900, 30, 8000);
        trace.picture(4001, false);
        trace.picture(5001, false);
        trace.picture(5010, true);
        trace.picture(7000, false);
        trace.picture(1000, true); // delayed thread must not erase a newer bucket
        String summary = trace.summary(7499);
        has(summary, "1920×1080@60");
        has(summary, "+1150ms 速度 11000kbps → +2400ms 1600×900@30 8000kbps");
        has(summary, "0/0 1/0 1/1 0/0 1/0（末尾500ms）");
        has(trace.summary(12999), "0/0 0/0 0/0 0/0 0/0（末尾1000ms）");
        for (int i=0; i<12; i++) trace.change(13000+i, 0, 0, 0, 500);
        has(trace.summary(14000), "前2件省略");
        String reason = PlaybackTrace.failure("制御受信",
                new IOException("PIN secret 192.168.1.1", new SocketTimeoutException("secret")));
        has(reason, "タイムアウト");
        if (reason.contains("secret") || reason.contains("192.168")) throw new AssertionError(reason);
        has(PlaybackTrace.failure("受信", new java.io.EOFException()), "ストリーム終端");
        has(PlaybackTrace.failure("通知", new IOException("映像フォーマットの値が範囲外です")), "範囲外");
        System.out.println("PlaybackTraceCheck passed");
    }
}
