package io.pocketfit.remote;

import java.util.concurrent.atomic.AtomicLong;

// Separate transport events from picture discards. A single gap can invalidate
// several pictures and start a much longer wait for a random access picture.
final class VideoDiagnostics {
    final AtomicLong udpGaps = new AtomicLong();
    final AtomicLong udpIncomplete = new AtomicLong();
    final AtomicLong partial = new AtomicLong();
    final AtomicLong overflow = new AtomicLong();
    final AtomicLong inputTimeout = new AtomicLong();
    final AtomicLong invalidated = new AtomicLong();
    final AtomicLong queueDropped = new AtomicLong();
    final AtomicLong staleInput = new AtomicLong();
    final AtomicLong keyWait = new AtomicLong();
    final AtomicLong missingConfig = new AtomicLong();
    final AtomicLong submitted = new AtomicLong();
    final AtomicLong submittedKeys = new AtomicLong();
    final AtomicLong staleOutput = new AtomicLong();
    final AtomicLong expired = new AtomicLong();
    final AtomicLong superseded = new AtomicLong();
    final AtomicLong generations = new AtomicLong();
    final AtomicLong repairRequested = new AtomicLong();
    final AtomicLong repairCompleted = new AtomicLong();
    final AtomicLong repairExtended = new AtomicLong();
    final AtomicLong repairExtendedCompleted = new AtomicLong();
    final AtomicLong repairBurst = new AtomicLong();
    final AtomicLong retries = new AtomicLong();

    // Called on the control reader's stats tick only. Retry only while
    // dependent pictures continue to arrive, never on an idle connection.
    private long lastWaitCount, lastRendered, since = -1;
    private int attempts;
    boolean retryDue(long now, long lastRequest, boolean waiting, long rendered) {
        long count = keyWait.get();
        boolean advancing = count > lastWaitCount;
        lastWaitCount = count;
        if (rendered != lastRendered) {
            attempts = 0;
            lastRendered = rendered;
            since = -1;
        }
        if (!waiting || !advancing) {
            since = -1;
            return false;
        }
        if (since < 0) since = now;
        if (attempts >= 3 || now - since < 1500 || now - lastRequest < 1500) return false;
        attempts++;
        since = now;
        return true;
    }

    String summary(long rendered) {
        return "\n  映像 入力 " + submitted + "枚（KF判定 " + submittedKeys + "枚）/ 表示 " + rendered
                + "枚 / KF追加要求 " + retries + "回"
                + "\n  受信イベント UDP番号飛び " + udpGaps + "回 / 組立未完 " + udpIncomplete
                + "回 / 部分映像欠損 " + partial + "回 / キュー満杯 " + overflow
                + "回 / 入力待ち切れ " + inputTimeout + "回 / 世代切替 " + generations + "回"
                + "\n  再送要求後の組立完了 " + repairCompleted + "/" + repairRequested
                + "（待ち延長分 " + repairExtendedCompleted + "/" + repairExtended + "）/ 一時キュー追加 " + repairBurst
                + "\n  入力前破棄 KF待ち " + keyWait + " / 設定不足 " + missingConfig
                + " / キュー満杯 " + queueDropped + " / 無効化 " + invalidated + " / 旧世代 " + staleInput
                + "\n  復号後破棄 旧世代 " + staleOutput + " / 期限超過 " + expired + " / 新着優先 " + superseded;
    }
}
