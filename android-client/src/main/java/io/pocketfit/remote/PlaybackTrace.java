package io.pocketfit.remote;

import java.io.EOFException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;

// Monotonic media timeline. Packet and decoder threads never wait on the
// control socket; empty seconds remain visible even during a read timeout.
final class PlaybackTrace {
    private static final int WINDOW = 6;
    private final long start;
    private final long[] epochs = new long[WINDOW];
    private final int[] received = new int[WINDOW], displayed = new int[WINDOW];
    private final ArrayDeque<String> changes = new ArrayDeque<>();
    private String initial = "";
    private int omitted;

    PlaybackTrace(long start) {
        this.start = start;
        java.util.Arrays.fill(epochs, -1);
    }

    private long elapsed(long now) { return Math.max(0, now - start); }

    synchronized void picture(long now, boolean render) {
        long sec = elapsed(now) / 1000;
        int i = (int) (sec % WINDOW);
        if (epochs[i] > sec) return;
        if (epochs[i] != sec) {
            epochs[i] = sec;
            received[i] = displayed[i] = 0;
        }
        if (render) displayed[i]++;
        else received[i]++;
    }

    // Only the control reader updates the format and builds the summary.
    void initial(int width, int height, int fps, int kbps) {
        initial = width + "×" + height + "@" + fps + " 設定上限 " + kbps + "kbps";
    }

    void change(long now, int width, int height, int fps, int kbps) {
        if (changes.size() == 12) { changes.removeFirst(); omitted++; }
        String format = width == 0 ? "速度" : width + "×" + height + "@" + fps;
        changes.addLast("+" + elapsed(now) + "ms " + format + " " + kbps + "kbps");
    }

    String summary(long now) {
        StringBuilder s = new StringBuilder("\n  開始 ").append(initial);
        if (omitted > 0) s.append(" → 前").append(omitted).append("件省略");
        for (String change : changes) s.append(" → ").append(change);
        long end = elapsed(now) + 1; // Include events timestamped in the final millisecond.
        long last = Math.max(0, end - 1) / 1000;
        long first = Math.max(0, last - 4);
        s.append("\n  直前 受信/表示（枚、開始+").append(first).append("秒から1秒ごと）");
        synchronized (this) {
            for (long sec = first; sec <= last; sec++) {
                int i = (int) (sec % WINDOW);
                s.append(" ").append(epochs[i] == sec ? received[i] : 0)
                        .append('/').append(epochs[i] == sec ? displayed[i] : 0);
            }
        }
        return s.append("（末尾").append(end - last * 1000).append("ms）").toString();
    }

    // Never persist arbitrary host messages, addresses, credentials or PINs.
    static String failure(String stage, Throwable failure) {
        StringBuilder text = new StringBuilder(stage);
        for (int depth = 0; failure != null && depth < 3; depth++, failure = failure.getCause()) {
            text.append(depth == 0 ? " · " : " ← ").append(failure.getClass().getSimpleName());
            if (failure instanceof EOFException) text.append("（ストリーム終端）");
            else if (failure instanceof SocketTimeoutException) text.append("（タイムアウト）");
            else if (failure instanceof java.net.ConnectException) text.append("（接続失敗）");
            else if (failure instanceof java.net.SocketException) text.append("（ソケット異常）");
            else if (failure instanceof javax.net.ssl.SSLException) text.append("（TLS異常）");
            else if (failure.getMessage() != null) {
                switch (failure.getMessage()) {
                    case "自動ビットレートの値が範囲外です", "自動ビットレートの通知が無効です",
                         "映像フォーマットの値が範囲外です", "映像フォーマットの通知が無効です",
                         "配信データのサイズが無効です", "不明な配信データです",
                         "映像デコーダー入力が停止しました", "映像デコーダーが停止しました",
                         "映像フレームがデコーダーの上限を超えました", "不正な映像フレームです",
                         "配信設定が無効です", "PIN認証の応答が無効です" -> text.append("（").append(failure.getMessage()).append("）");
                }
            }
            for (StackTraceElement frame : failure.getStackTrace()) {
                if (frame.getClassName().startsWith("io.pocketfit.remote.")) {
                    text.append(" ").append(frame.getFileName()).append(':').append(frame.getLineNumber());
                    break;
                }
            }
        }
        return text.toString();
    }
}
