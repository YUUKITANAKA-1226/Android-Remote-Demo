package io.pocketfit.remote;

import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

final class StreamStats {
    static final String WIFI_DIAGNOSTICS = "PocketFitWifiTrace";
    private final boolean traceWifi = Log.isLoggable(WIFI_DIAGNOSTICS, Log.DEBUG);
    private volatile int width, height;
    private final int codec;
    private volatile int fps;
    private final long sessionStartedMs = SystemClock.elapsedRealtime();
    private final AtomicLong frames = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong decodeUs = new AtomicLong();
    final PlaybackTrace trace = new PlaybackTrace(sessionStartedMs);
    private final AtomicLong totalRenderedFrames = new AtomicLong();
    private final AtomicLong totalDecodeUs = new AtomicLong();
    private final AtomicLong maxDecodeUs = new AtomicLong();
    private final AtomicLong gapOver50Count = new AtomicLong();
    private final AtomicLong gapOver100Count = new AtomicLong();
    private final AtomicLong maxGapMs = new AtomicLong();
    private final AtomicLong inputMaxGapMs = new AtomicLong();
    private final AtomicLong inputGapOver50Count = new AtomicLong();
    private final AtomicLong lossRecoveredCount = new AtomicLong();
    private final AtomicLong lossRecoveryTotalMs = new AtomicLong();
    private final AtomicLong lossRecoveryMaxMs = new AtomicLong();
    private final AtomicLong abrChanges = new AtomicLong();
    private final AtomicLong abrStallCount = new AtomicLong();
    private final AtomicLong abrStallTotalMs = new AtomicLong();
    private final AtomicLong abrStallMaxMs = new AtomicLong();
    private final AtomicLong decodeRetries = new AtomicLong();
    private final AtomicLong decodeRetrySaved = new AtomicLong();
    private final AtomicLong keyframeRequests = new AtomicLong();
    private volatile long lossStartedMs;
    private volatile long abrNoticeAtMs;
    private long lastInputMs;
    private long lastRenderMs;

    StreamStats(int width, int height, int fps, int codec) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.codec = codec;
    }

    // Dynamic FPS: the host changed the frame rate mid-session. Only the
    // expected rate changes; measured fps/dropped counts are unaffected.
    void setFps(int fps) {
        if (fps >= 1 && fps <= 240) this.fps = fps;
    }

    // Dynamic resolution (step 3): the host changed the size mid-session.
    void setResolution(int width, int height) {
        if (width >= 320 && height >= 240) {
            this.width = width;
            this.height = height;
        }
    }

    void recordInputFrame(long nowMs) {
        if (lastInputMs > 0) {
            long inGap = nowMs - lastInputMs;
            updateMax(inputMaxGapMs, inGap);
            if (inGap >= 50) {
                inputGapOver50Count.incrementAndGet();
                if (traceWifi) Log.d(WIFI_DIAGNOSTICS, nowMs + ",input_gap," + inGap);
            }
        }
        lastInputMs = nowMs;
    }

    final VideoDiagnostics video = new VideoDiagnostics();

    boolean retryDue(long now, long lastRequest, boolean waiting) {
        return video.retryDue(now, lastRequest, waiting, totalRenderedFrames.get());
    }

    void recordDropped(AtomicLong reason) {
        reason.incrementAndGet();
        dropped.incrementAndGet();
    }

    void recordDecodeRetry() { decodeRetries.incrementAndGet(); }

    void recordDecodeRetrySaved() { decodeRetrySaved.incrementAndGet(); }

    void recordKeyframeRequested() { keyframeRequests.incrementAndGet(); }

    void recordLossStarted(boolean alreadyWaitingForKey) {
        if (!alreadyWaitingForKey) {
            lossStartedMs = SystemClock.elapsedRealtime();
        }
        recordDropped(video.generations);
    }

    void recordAbrChange() {
        abrChanges.incrementAndGet();
        abrNoticeAtMs = SystemClock.elapsedRealtime();
    }

    boolean hasRenderedFrame() { return totalRenderedFrames.get() > 0; }

    void recordRenderedFrame(long decUs, long nowMs, boolean waitingForKey) {
        decodeUs.addAndGet(decUs);
        totalDecodeUs.addAndGet(decUs);
        updateMax(maxDecodeUs, decUs);
        frames.incrementAndGet();
        totalRenderedFrames.incrementAndGet();
        trace.picture(nowMs, true);

        if (lastRenderMs > 0) {
            long gap = nowMs - lastRenderMs;
            updateMax(maxGapMs, gap);
            if (gap >= 50) {
                gapOver50Count.incrementAndGet();
                if (traceWifi) Log.d(WIFI_DIAGNOSTICS, nowMs + ",render_gap," + gap);
            }
            if (gap >= 100) gapOver100Count.incrementAndGet();
            long abrAt = abrNoticeAtMs;
            if (abrAt > 0 && nowMs - abrAt <= 3_000 && gap >= 60) {
                abrNoticeAtMs = 0;
                abrStallCount.incrementAndGet();
                abrStallTotalMs.addAndGet(gap);
                updateMax(abrStallMaxMs, gap);
            } else if (abrAt > 0 && nowMs - abrAt > 3_000) {
                abrNoticeAtMs = 0;
            }
        }
        lastRenderMs = nowMs;

        long lostAt = lossStartedMs;
        if (lostAt > 0 && !waitingForKey) {
            lossStartedMs = 0;
            long recMs = Math.max(0, nowMs - lostAt);
            lossRecoveredCount.incrementAndGet();
            lossRecoveryTotalMs.addAndGet(recMs);
            updateMax(lossRecoveryMaxMs, recMs);
        }
    }

    String[] formatLiveStats(long elapsed, long bytes, long rtt, boolean udpActive, boolean dualUdpActive,
                             boolean fecSplit, long fecRecovered, StreamAudio audio) {
        long rendered = frames.getAndSet(0);
        long decodeTime = decodeUs.getAndSet(0);
        double fpsValue = rendered * 1000.0 / elapsed;
        String audioStat = "";
        String compactAudio = "";
        if (audio != null) {
            int glitches = audio.underrunCount() + audio.discardedCount();
            long qMs = audio.latestQueueLatencyMs();
            long halMs = audio.latestHalLatencyMs();
            String trackTag = audio.backendLabel();
            String measured = qMs >= 0
                    ? (halMs >= 0 ? String.format(Locale.US, " 実%d/HAL%dms %s", qMs, halMs, trackTag)
                            : String.format(Locale.US, " 実%dms %s", qMs, trackTag))
                    : (" " + trackTag);
            audioStat = String.format(Locale.US, "   %s %dms(%s 切%d)",
                    audio.codecLabel(), audio.targetBufferMs(), measured.trim(), glitches);
            String compactLat = halMs >= 0 ? " · 音" + halMs + "ms" : (qMs >= 0 ? " · 音" + qMs + "ms" : "");
            compactAudio = compactLat + " · 切" + glitches;
        }
        String codecLabel = StreamMedia.codecName(codec);
        String udpBase = dualUdpActive ? (fecSplit ? "UDP FEC分離" : "UDP×2") : "UDP";
        String transportLabel = udpActive ? (fecRecovered > 0 ? udpBase + "(FEC" + fecRecovered + ")" : udpBase) : "TCP";
        String full = String.format(Locale.US, "%.0f FPS   %.1f Mbps   RTT %s   デコード %.1f ms   欠落 %d%s   %s/%s",
                fpsValue, bytes * 0.008 / elapsed, rtt < 0 ? "–" : rtt + " ms",
                rendered == 0 ? 0 : decodeTime / (1000.0 * rendered), dropped.get(), audioStat, codecLabel, transportLabel);
        long dropTotal = dropped.get();
        String compactDrop = dropTotal > 0 ? " · 欠" + dropTotal : "";
        // 実測ビットレートを表示。CQP ではビットレートが内容で自動に変わるため、
        // 設定値ではなく実際に受信した量が分かるようにする。
        String compact = String.format(Locale.US, "%.0f FPS · %.1f Mbps · %s · 復%.1fms%s%s · %s/%s",
                fpsValue, bytes * 0.008 / elapsed, rtt < 0 ? "–" : rtt + "ms",
                rendered == 0 ? 0 : decodeTime / (1000.0 * rendered), compactDrop, compactAudio, codecLabel, udpActive ? udpBase : "TCP");
        long saved = decodeRetrySaved.get();
        long retries = decodeRetries.get();
        long kf = keyframeRequests.get();
        long timeouts = audio == null ? 0 : audio.audioGapTimeouts();
        long waits = audio == null ? 0 : audio.audioGapWaits();
        if (retries > 0) {
            full += "   再試 " + retries + "(成 " + saved + ")";
            compact += " · 再試 " + retries + "/" + saved;
        }
        if (kf > 0) {
            full += "   KF要求 " + kf;
            compact += " · KF " + kf;
        }
        if (waits > 0) {
            full += "   音待 " + waits + "(切 " + timeouts + ")";
            compact += " · 音待 " + waits + "/" + timeouts;
        }
        return new String[] {full, compact};
    }

    String buildSessionSummary(long rttSumMs, long rttSamples, long rttMaxMs, boolean udpActive,
                               long primaryWins, long secondaryWins, long fecRecovered, boolean fecSplit,
                               int configuredBitrate, boolean adaptive,
                               long receivedVideoFrames, StreamAudio audio) {
        long endMs = SystemClock.elapsedRealtime();
        long elapsedMs = Math.max(1, endMs - sessionStartedMs);
        long totalSec = elapsedMs / 1_000;
        long mins = totalSec / 60;
        long secs = totalSec % 60;
        String dur = mins > 0 ? String.format(Locale.US, "%dm%02ds", mins, secs) : secs + "s";

        if (elapsedMs < 3000) dur = elapsedMs + "ms";
        long rendered = totalRenderedFrames.get();
        double avgFps = rendered * 1000.0 / elapsedMs;
        double recvFps = receivedVideoFrames * 1000.0 / elapsedMs;
        double avgDecodeMs = rendered == 0 ? 0.0 : totalDecodeUs.get() / (1000.0 * rendered);
        double maxDecodeMs = maxDecodeUs.get() / 1000.0;
        String rttText = rttSamples > 0
                ? String.format(Locale.US, "avg %dms max %dms", Math.round((double) rttSumMs / rttSamples), rttMaxMs)
                : "–";

        long recovered = lossRecoveredCount.get();
        long recAvg = recovered > 0 ? Math.round((double) lossRecoveryTotalMs.get() / recovered) : 0;
        long recMax = lossRecoveryMaxMs.get();

        long abrCnt = abrChanges.get();
        long abrStalls = abrStallCount.get();
        long abrAvg = abrStalls > 0 ? Math.round((double) abrStallTotalMs.get() / abrStalls) : 0;
        long abrMax = abrStallMaxMs.get();
        String abrText = abrCnt > 0
                ? String.format(Locale.US, "ABR %d回(停止%d回 avg %dms max %dms)", abrCnt, abrStalls, abrAvg, abrMax)
                : "ABR 0回";

        int audioGlitches = audio == null ? 0 : (audio.underrunCount() + audio.discardedCount());
        String audioLine = "";
        if (audio != null) {
            long avgQ = audio.avgQueueLatencyMs();
            long maxQ = audio.maxQueueLatencyMs();
            long avgHal = audio.avgHalLatencyMs();
            long maxHal = audio.maxHalLatencyMs();
            String qText = avgQ >= 0 ? String.format(Locale.US, "滞留 avg %dms max %dms", avgQ, maxQ) : "滞留 –";
            String halText = avgHal >= 0 ? String.format(Locale.US, " / HAL推定 avg %dms max %dms", avgHal, maxHal) : "";
            audioLine = String.format(Locale.US, "\n  音声 %s(%s) 目標%dms / %s%s",
                    audio.codecLabel(), audio.backendLabel(),
                    audio.targetBufferMs(), qText, halText);
        }
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        boolean usedDual = secondaryWins > 0 && (!fecSplit || primaryWins > 0);
        String transport = !udpActive ? "TCP" : (usedDual ? (fecSplit ? "UDP FEC分離" : "UDP×2") : "UDP");
        String dualRatio = "";
        if (usedDual && primaryWins + secondaryWins > 0) {
            long totalWins = primaryWins + secondaryWins;
            int pPct = (int) Math.round(primaryWins * 100.0 / totalWins);
            String ratioLabel = fecSplit ? "2回線受信" : "2回線先着";
            dualRatio = String.format(Locale.US, " / %s 主%d%% 副%d%%", ratioLabel, pPct, 100 - pPct);
        }
        String rateStr = RemotePrefs.formatBitrateMbps(
                configuredBitrate <= 50 ? configuredBitrate * 1000 : configuredBitrate);
        String mode = StreamMedia.codecName(codec) + "/" + transport
                + " " + rateStr + (adaptive ? "(ABR)" : "(固定)");
        long saved = decodeRetrySaved.get();
        long retries = decodeRetries.get();
        long timeouts = audio == null ? 0 : audio.audioGapTimeouts();
        long waits = audio == null ? 0 : audio.audioGapWaits();
        return String.format(Locale.US,
                "%s (%s) %dx%d@%d %s\n"
                        + "  FPS %.1f(受信%.1f) / RTT %s / 復 %.1fms(max %.1fms)\n"
                        + "  欠落 %d(復帰%d回 avg %dms max %dms) / FEC %d%s / %s\n"
                        + "  停止50ms+ %d回(100ms+ %d回, max %dms / 受信50ms+ %d回 max %dms) / 音切 %d\n"
                        + "  再試行 %d回(成功 %d回) / KF要求 %d回 / 音待 %d回(タイムアウト %d回)%s",
                stamp, dur, width, height, fps, mode,
                avgFps, recvFps, rttText, avgDecodeMs, maxDecodeMs,
                dropped.get(), recovered, recAvg, recMax, fecRecovered, dualRatio, abrText,
                gapOver50Count.get(), gapOver100Count.get(), maxGapMs.get(),
                inputGapOver50Count.get(), inputMaxGapMs.get(), audioGlitches,
                retries, saved, keyframeRequests.get(), waits, timeouts, audioLine) + video.summary(rendered) + trace.summary(endMs);
    }

    private static void updateMax(AtomicLong target, long candidate) {
        long prev = target.get();
        while (candidate > prev && !target.compareAndSet(prev, candidate)) {
            prev = target.get();
        }
    }
}
