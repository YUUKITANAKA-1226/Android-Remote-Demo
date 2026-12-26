package io.pocketfit.remote;

import android.media.MediaCodec;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.function.Consumer;

final class StreamMedia implements AutoCloseable {
    static final int CODEC_H264 = 0;
    static final int CODEC_HEVC = 1;
    static final int CODEC_AV1 = 2;

    private static final int DECODE_RETRY_WAIT_US = 2_000;
    private static final int INITIAL_SLOT_BYTES = 128 * 1024;

    private static final class FrameSlot {
        byte[] data = new byte[INITIAL_SLOT_BYTES];
        int length;
        long generation;
        long enqueuedAtNs, frameId, firstPacketMs;
    }

    static String codecName(int codec) {
        return codec == CODEC_AV1 ? "AV1" : codec == CODEC_HEVC ? "HEVC" : "H.264";
    }

    private static String codecMime(int codec) {
        return codec == CODEC_AV1 ? MediaFormat.MIMETYPE_VIDEO_AV1
                : codec == CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
    }

    // Current video size (mutable: dynamic resolution changes it mid-session).
    private volatile int width, height;
    private final int codec;
    private volatile int fps;
    private final Surface displaySurface;
    private volatile Surface surface;
    private GlVideoRenderer glRenderer;
    // Session-start size: the auto-FSR trigger compares the new resolution
    // against this, not against the ceiling.
    private final int sessionWidth, sessionHeight;
    private volatile boolean autoFsr;
    private final MediaCodec.BufferInfo output = new MediaCodec.BufferInfo();
    private final StreamAudio audio;
    private final StreamStats stats;
    private final H264Subframes subframes;
    private final String explicitDecoderName;
    private final Runnable onKeyframeNeeded;
    private final Consumer<IOException> onFatalError;
    private final Object ingestLock = new Object();
    private final Object queueLock = new Object();
    private final Object decoderLock = new Object();
    private final RemotePrefs.StreamTuning tuning;
    private volatile long decodeRetryDeadlineNs;
    private final int videoQueueCapacity;
    private final boolean allowUsbBurst;
    private long usbBurstAdmissions;
    // Decoder setup and encoder restarts can deliver several dependent
    // pictures together. Keep the normal low-latency limit outside that burst.
    private volatile long restartWindowEndNs = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L;
    private long burstAdmissions;
    private final int videoPoolCapacity;
    private final ArrayDeque<FrameSlot> pendingFrames;
    private final ArrayDeque<FrameSlot> freeSlots;
    private final Thread feeder;
    private MediaCodec decoder;
    private Thread renderer;
    private volatile RuntimeException renderFailure;
    private volatile IOException feedFailure;
    private volatile boolean needKey = true;
    private volatile boolean closed;
    // Dynamic resolution (step 3): a VideoFormat notice with a new size
    // schedules decoder + renderer recreation on the feed thread (under
    // decoderLock). The notice arrives before the new format's first
    // keyframe, which carries the new SPS and restarts the decoder.
    private boolean formatChangePending;
    private int pendingWidth, pendingHeight;
    private volatile long lossGeneration;
    private final FrameTiming timing = new FrameTiming();
    private final boolean traceFrames = Log.isLoggable(StreamStats.WIFI_DIAGNOSTICS, Log.DEBUG);
    private long tcpFrameId, expiredOutputs, supersededOutputs;
    // Written by the TCP reader. Avoid logcat calls in the burst being measured.
    private final long[][] recentReads = traceFrames ? new long[16][4] : null;
    private long appliedGeneration;
    private long lastTime;
    private long queuedPictures;
    private long queueOverflows;
    private long dequeueTimeouts;
    private int maxQueueDepth;
    private long maxQueueWaitUs;
    private long maxDequeueUs;

    StreamMedia(int width, int height, int fps, Surface surface, int rate, int audioBufferMs,
                int codec, String explicitDecoderName, boolean opus, boolean udpPcm, int audioPacketMs,
                boolean acceptSubframes, RemotePrefs.StreamTuning tuning, boolean usb,
                Runnable onKeyframeNeeded, Consumer<IOException> onFatalError) {
        this.width = width;
        allowUsbBurst = usb && tuning.videoQueueCapacity() == 2;
        if (usb && traceFrames) Log.d(StreamStats.WIFI_DIAGNOSTICS, "usbBurstEnabled=" + allowUsbBurst);
        this.height = height;
        this.fps = fps;
        this.codec = codec;
        this.sessionWidth = width;
        this.sessionHeight = height;
        this.displaySurface = surface;
        // Step 4 (FSR integration): when a GL upscale mode is set, the
        // decoder renders into the renderer's input surface and the renderer
        // draws to the display surface with a quality upscale. If GL init
        // fails, fall back to the direct display path.
        // Interpolation is independent of the upscale mode, so the renderer is
        // also needed when interpolation is on even with a direct (mode 0) upscale.
        // Disable interpolation below 30 fps (excessive latency and blend artifacts).
        boolean interpolate = tuning.useInterpolation() && fps >= 30;
        GlVideoRenderer renderer = null;
        Surface decoderSurface = surface;
        if (tuning.glUpscaleMode() != GlVideoRenderer.MODE_DIRECT || interpolate) {
            try {
                renderer = new GlVideoRenderer(surface, width, height, tuning.glUpscaleMode(), interpolate, timing);
                decoderSurface = renderer.inputSurface();
            } catch (RuntimeException e) {
                Log.w("PocketFitStream", "GL renderer failed, falling back to direct display", e);
                renderer = null;
                decoderSurface = surface;
            }
        }
        this.glRenderer = renderer;
        this.surface = decoderSurface;
        this.explicitDecoderName = explicitDecoderName;
        this.onKeyframeNeeded = onKeyframeNeeded;
        this.onFatalError = onFatalError;
        this.stats = new StreamStats(width, height, fps, codec);
        subframes = acceptSubframes ? new H264Subframes() : null;
        this.tuning = tuning;
        decodeRetryDeadlineNs = (long) (1_000_000_000L * tuning.decodeRetryDeadlineFrames() / fps);
        videoQueueCapacity = tuning.videoQueueCapacity();
        videoPoolCapacity = videoQueueCapacity + 1;
        pendingFrames = new ArrayDeque<>(videoQueueCapacity);
        freeSlots = new ArrayDeque<>(videoPoolCapacity);
        audio = rate == 0 ? null : StreamAudio.open(rate, audioBufferMs, opus, udpPcm, audioPacketMs, tuning);
        for (int i = 0; i < videoPoolCapacity; i++) freeSlots.addLast(new FrameSlot());
        feeder = new Thread(this::feedLoop, "PocketFit video input");
        feeder.setPriority(Thread.MAX_PRIORITY - 1);
        feeder.start();
    }

    static String findHevcDecoder(int width, int height, int fps) {
        return findHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height, fps);
    }

    static String findAv1Decoder(int width, int height, int fps) {
        return findHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_AV1, width, height, fps);
    }

    private static String findHardwareDecoder(String mimeType, int width, int height, int fps) {
        if (Build.VERSION.SDK_INT < 29) return null;
        String candidate = null;
        for (var info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || !info.isHardwareAccelerated()) continue;
            for (String type : info.getSupportedTypes()) {
                if (!mimeType.equals(type)) continue;
                var caps = info.getCapabilitiesForType(type);
                var video = caps.getVideoCapabilities();
                if (video == null || !video.areSizeAndRateSupported(width, height, fps)) continue;
                if (Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported("low-latency")) return info.getName();
                if (candidate == null) candidate = info.getName();
            }
        }
        return candidate;
    }

    boolean retryDue(long now, long lastRequest) {
        return !closed && stats.retryDue(now, lastRequest, needKey);
    }

    void noteExtraRequest() { stats.video.retries.incrementAndGet(); }

    void markPacketLoss() { markPacketLoss(false); }

    void markPacketLoss(boolean wholeGap) {
        (wholeGap ? stats.video.udpGaps : stats.video.udpIncomplete).incrementAndGet();
        synchronized (ingestLock) {
            if (subframes != null) subframes.discardPartial();
            signalLoss(false);
        }
    }

    private void signalLoss(boolean requestKeyframe) {
        invalidateQueuedPictures();
        if (requestKeyframe && onKeyframeNeeded != null) onKeyframeNeeded.run();
    }

    private void invalidateQueuedPictures() {
        synchronized (queueLock) {
            lossGeneration++;
            while (!pendingFrames.isEmpty()) {
                returnSlotLocked(pendingFrames.removeFirst());
                stats.recordDropped(stats.video.invalidated);
            }
            queueLock.notifyAll();
        }
    }

    private void returnSlotLocked(FrameSlot slot) {
        if (freeSlots.size() < videoPoolCapacity) freeSlots.addLast(slot);
    }

    void noteAbrRateChange() {
        restartWindowEndNs = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L;
        stats.recordAbrChange();
    }

    // Dynamic FPS (step 2) and dynamic resolution (step 3): the host
    // changed the video format mid-session. A frame-rate change alone needs
    // no decoder recreation — MediaCodec decodes frames as they arrive
    // regardless of the configured rate; only the expected rate, the surface
    // refresh hint, and the decode-retry deadline follow the new value.
    // A resolution change recreates the decoder (and the GL renderer, whose
    // FBOs are sized to the input resolution) on the feed thread, before
    // the new format's first keyframe is decoded. Queued old-format frames
    // are dropped; the display keeps showing the last frame until the new
    // keyframe arrives, so the screen never goes black.
    void noteFormatChange(int width, int height, int fps, int bitrateKbps) {
        if (width < 320 || height < 240 || fps < 1 || fps > 240) return;
        restartWindowEndNs = SystemClock.elapsedRealtimeNanos() + 1_000_000_000L;
        this.fps = fps;
        decodeRetryDeadlineNs = (long) (1_000_000_000L * tuning.decodeRetryDeadlineFrames() / fps);
        stats.setFps(fps);
        if (Build.VERSION.SDK_INT >= 30 && !tuning.maxRefreshRate()) {
            try { displaySurface.setFrameRate(glRenderer != null && tuning.useInterpolation() && fps == 30 ? 60 : fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE); }
            catch (RuntimeException ignored) { }
        }
        Log.i("PocketFitStream", "Video format changed: " + width + "x" + height + " @" + fps
                + " fps, " + RemotePrefs.formatBitrateMbps(bitrateKbps <= 50 ? bitrateKbps * 1000 : bitrateKbps));
        if (width == this.width && height == this.height) return;
        synchronized (decoderLock) {
            pendingWidth = width;
            pendingHeight = height;
            formatChangePending = true;
        }
        // Drop queued old-format frames; the new keyframe restarts decoding.
        invalidateQueuedPictures();
        needKey = true;
    }

    // Runs on the feed thread under decoderLock, before the next picture is
    // decoded. Stops the render thread, releases the decoder and the GL
    // renderer, then rebuilds the renderer for the new input size (auto-
    // enabling FSR 1 when the resolution dropped and no upscale mode was
    // set) and leaves the decoder to be restarted by the next keyframe's SPS.
    private void applyFormatChangeLocked() {
        int newWidth = pendingWidth, newHeight = pendingHeight;
        formatChangePending = false;
        if (renderer != null) {
            renderer.interrupt();
            try { renderer.join(100); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            renderer = null;
        }
        if (decoder != null) {
            try { decoder.release(); }
            catch (RuntimeException ignored) { }
            decoder = null;
        }
        if (glRenderer != null) {
            glRenderer.release();
            glRenderer = null;
        }
        width = newWidth;
        height = newHeight;
        stats.setResolution(newWidth, newHeight);
        // Step 4: the picture is now smaller than the display, so route it
        // through the existing FSR 1 upscale (720p -> 1080p was verified on
        // device as sharper than bicubic/SGSR). Only auto-enables when the
        // user did not pick an upscale mode; a user choice is kept. Once
        // auto-enabled it stays on for the session (FSR 1 at 1:1 on recovery
        // is near-passthrough, and it avoids flapping renderers).
        int mode = autoFsr ? GlVideoRenderer.MODE_FSR1 : tuning.glUpscaleMode();
        if (mode == GlVideoRenderer.MODE_DIRECT
                && (newWidth < sessionWidth || newHeight < sessionHeight)) {
            mode = GlVideoRenderer.MODE_FSR1;
            autoFsr = true;
            Log.i("PocketFitStream", "Resolution dropped to " + newWidth + "x" + newHeight
                    + "; auto-enabling FSR 1 upscale for the session");
        }
        Surface decoderSurface = displaySurface;
        // Interpolation is independent of the upscale mode: recreate the
        // renderer when it is on even with a direct (mode 0) upscale, or a
        // format change would silently drop interpolation mid-session.
        boolean interpolate = tuning.useInterpolation() && fps >= 30;
        if (mode != GlVideoRenderer.MODE_DIRECT || interpolate) {
            try {
                glRenderer = new GlVideoRenderer(displaySurface, newWidth, newHeight, mode, interpolate, timing);
                decoderSurface = glRenderer.inputSurface();
            } catch (RuntimeException e) {
                Log.w("PocketFitStream", "GL renderer failed on format change, falling back to direct display", e);
                glRenderer = null;
                decoderSurface = displaySurface;
            }
        }
        surface = decoderSurface;
        needKey = true;
    }

    boolean tcpVideo(byte[] packet, int length, long startNs, long endNs) throws IOException {
        long id = ++tcpFrameId;
        if (recentReads != null) {
            long[] read = recentReads[(int)(id % recentReads.length)];
            read[0] = id;
            read[1] = startNs;
            read[2] = endNs;
            read[3] = length;
        }
        return video(packet, length, id, SystemClock.elapsedRealtime());
    }

    boolean video(byte[] packet, int length, long frameId, long firstPacketMs) throws IOException {
        boolean requestKeyframe = false;
        boolean accepted;
        synchronized (ingestLock) {
            if (closed) return false;
            checkFailure();
            if (subframes != null) {
                if (length > 0 && (packet[0] & 0xff) == H264Subframes.MARKER) {
                    length = subframes.append(packet, length);
                    if (subframes.lostPacket()) {
                        stats.video.partial.incrementAndGet();
                        signalLoss(false);
                        requestKeyframe = true;
                    }
                    if (length == 0) {
                        accepted = false;
                        // Release ingestLock before triggering control queue notification.
                        packet = null;
                    } else {
                        packet = subframes.buffer();
                    }
                } else if (subframes.discardPartial()) {
                    stats.video.partial.incrementAndGet();
                    signalLoss(false);
                    requestKeyframe = true;
                }
            }
            if (packet == null) {
                accepted = false;
            } else {
                if (length < 2 || length > Wire.MAX_FRAME_BYTES) throw new IOException("不正な映像フレームです");
                accepted = enqueuePicture(packet, length, frameId, firstPacketMs);
                if (!accepted) requestKeyframe = true;
            }
        }
        if (requestKeyframe && onKeyframeNeeded != null) onKeyframeNeeded.run();
        return accepted;
    }

    // A successful WAN repair can release three pictures in one drain.
    private volatile long repairBurstUntilNs;

    void noteRepairRequested(boolean extended) {
        stats.video.repairRequested.incrementAndGet();
        if (extended) stats.video.repairExtended.incrementAndGet();
    }

    void noteRepairCompleted(boolean extended) {
        stats.video.repairCompleted.incrementAndGet();
        if (extended) {
            stats.video.repairExtendedCompleted.incrementAndGet();
            repairBurstUntilNs = SystemClock.elapsedRealtimeNanos() + 2_000_000L;
        }
    }

    private volatile boolean receivedPicture;
    PlaybackTrace trace() { return stats.trace; }
    boolean hasReceivedPicture() { return receivedPicture; }
    boolean hasRenderedFrame() { return stats.hasRenderedFrame(); }

    private boolean enqueuePicture(byte[] packet, int length, long frameId, long firstPacketMs) {
        if (!receivedPicture) receivedPicture = true;
        synchronized (queueLock) {
            if (closed) return false;
            boolean full = pendingFrames.size() >= videoQueueCapacity;
            if (full && pendingFrames.size() < 8) {
                long now = SystemClock.elapsedRealtimeNanos();
                long ageNs = now - pendingFrames.getFirst().enqueuedAtNs;
                if (now < restartWindowEndNs && ageNs < 80_000_000L) {
                    full = false;
                    burstAdmissions++;
                } else if (videoQueueCapacity == 2 && pendingFrames.size() == 2
                        && now < repairBurstUntilNs && ageNs < 2_000_000L) {
                    full = false;
                    repairBurstUntilNs = 0;
                    stats.video.repairBurst.incrementAndGet();
                } else if (allowUsbBurst && pendingFrames.size() == 2 && ageNs < 1_000_000L) {
                    // USB TCP can deliver three pictures within a fraction of a millisecond.
                    // Allow just the third while the decoder thread is waking up.
                    full = false;
                    usbBurstAdmissions++;
                    if (traceFrames) Log.d(StreamStats.WIFI_DIAGNOSTICS, now / 1_000_000
                            + ",usb_burst," + frameId + "," + now + "," + ageNs);
                }
            }
            if (full) {
                if (traceFrames) {
                    long now = SystemClock.elapsedRealtimeNanos();
                    for (long[] read : recentReads) {
                        if (read[2] != 0) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                                read[2] / 1_000_000 + ",tcp_read," + read[0] + "," + read[1] + "," + read[2] + "," + read[3]);
                    }
                    for (FrameSlot pending : pendingFrames) {
                        Log.d(StreamStats.WIFI_DIAGNOSTICS, pending.enqueuedAtNs / 1_000_000
                                + ",queue_in," + pending.frameId + "," + pending.enqueuedAtNs);
                    }
                    Log.d(StreamStats.WIFI_DIAGNOSTICS, now / 1_000_000 + ",queue_overflow," + frameId
                            + "," + now + "," + pendingFrames.size() + "," + pendingFrames.getFirst().frameId
                            + "," + pendingFrames.getLast().frameId + "," + (now - pendingFrames.getFirst().enqueuedAtNs));
                }
                queueOverflows++;
                stats.video.overflow.incrementAndGet();
                lossGeneration++;
                while (!pendingFrames.isEmpty()) {
                    returnSlotLocked(pendingFrames.removeFirst());
                    stats.recordDropped(stats.video.queueDropped);
                }
                if (!isRandomAccessPicture(packet, length)) {
                    stats.recordDropped(stats.video.queueDropped);
                    queueLock.notifyAll();
                    return false;
                }
                // New picture itself is a random-access keyframe: keep it under the new generation for fast recovery.
            }
            FrameSlot slot = freeSlots.pollFirst();
            if (slot == null) slot = new FrameSlot();
            if (slot.data.length < length) {
                slot.data = new byte[Math.min(Wire.MAX_FRAME_BYTES, Math.max(length, slot.data.length * 2))];
            }
            System.arraycopy(packet, 0, slot.data, 0, length);
            slot.length = length;
            slot.generation = lossGeneration;
            slot.frameId = frameId;
            slot.firstPacketMs = firstPacketMs;
            slot.enqueuedAtNs = SystemClock.elapsedRealtimeNanos();
            pendingFrames.addLast(slot);
            queuedPictures++;
            stats.trace.picture(slot.enqueuedAtNs / 1_000_000L, false);
            int depth = pendingFrames.size();
            if (depth > maxQueueDepth) maxQueueDepth = depth;
            queueLock.notifyAll();
            return true;
        }
    }

    private void checkFailure() throws IOException {
        if (feedFailure != null) throw feedFailure;
        if (renderFailure != null) throw new IOException("映像デコーダーが停止しました", renderFailure);
    }

    private void feedLoop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); }
        catch (SecurityException | IllegalArgumentException ignored) { }
        try {
            // AV1 needs no out-of-band parameter sets. Overlap startup with
            // transport setup so the first burst retains its reference frames.
            if (codec == CODEC_AV1) {
                synchronized (decoderLock) {
                    if (!closed && !formatChangePending) startDecoder(null, null, null);
                }
            }
            while (!closed) {
                FrameSlot slot;
                long currentGen;
                synchronized (queueLock) {
                    while (pendingFrames.isEmpty() && !closed) {
                        queueLock.wait();
                    }
                    if (closed) break;
                    slot = pendingFrames.removeFirst();
                    currentGen = lossGeneration;
                }
                try {
                    if (slot.generation < currentGen) {
                        stats.recordDropped(stats.video.staleInput);
                        continue;
                    }
                    if (slot.generation > appliedGeneration) {
                        stats.recordLossStarted(needKey);
                        needKey = true;
                        appliedGeneration = slot.generation;
                    }
                    long waitUs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - slot.enqueuedAtNs) / 1_000L);
                    if (waitUs > maxQueueWaitUs) maxQueueWaitUs = waitUs;
                    synchronized (decoderLock) {
                        if (closed) break;
                        if (formatChangePending) applyFormatChangeLocked();
                        decodePicture(slot);
                    }
                } finally {
                    synchronized (queueLock) {
                        returnSlotLocked(slot);
                    }
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException error) {
            if (!closed) {
                feedFailure = error;
                if (onFatalError != null) onFatalError.accept(error);
            }
        } catch (RuntimeException error) {
            if (!closed) {
                IOException wrapped = new IOException("映像デコーダー入力が停止しました", error);
                feedFailure = wrapped;
                if (onFatalError != null) onFatalError.accept(wrapped);
            }
        }
    }

    private boolean isRandomAccessPicture(byte[] packet, int length) {
        if (codec == CODEC_AV1) return isAv1KeyFrame(packet, length);
        if (length < 5) return false;
        boolean hevc = codec == CODEC_HEVC;
        for (int start = startCode(packet, 0, length); start >= 0;) {
            int header = start + (packet[start + 2] == 1 ? 3 : 4);
            int type = hevc ? (packet[header] >> 1) & 63 : packet[header] & 31;
            if (hevc) {
                // Stop at the first VCL NAL: all slices in a picture share IRAP vs non-IRAP status.
                if (type <= 31) return type >= 16 && type <= 21;
            } else {
                if (type >= 1 && type <= 5) return type == 5;
            }
            start = startCode(packet, header + 1, length);
        }
        return false;
    }

    private void decodePicture(FrameSlot slot) throws IOException {
        byte[] packet = slot.data;
        int length = slot.length;
        if (renderFailure != null) throw new IOException("映像デコーダーが停止しました", renderFailure);
        if (length < 2) throw new IOException("不正な映像フレームです");
        stats.recordInputFrame(SystemClock.elapsedRealtime());

        boolean key;
        if (decoder != null) {
            if (codec != CODEC_AV1 && length < 5) throw new IOException("不正な映像フレームです");
            key = isRandomAccessPicture(packet, length);
            if (needKey && !key) { stats.recordDropped(stats.video.keyWait); return; }
        } else if (codec == CODEC_AV1) {
            key = isAv1KeyFrame(packet, length);
            if (needKey && !key) { stats.recordDropped(stats.video.keyWait); return; }
            startDecoder(null, null, null);
        } else {
            if (length < 5) throw new IOException("不正な映像フレームです");
            boolean hevc = codec == CODEC_HEVC;
            key = false;
            byte[] vps = null, sps = null, pps = null;
            for (int start = startCode(packet, 0, length); start >= 0;) {
                int header = start + (packet[start + 2] == 1 ? 3 : 4);
                int next = startCode(packet, header + 1, length);
                int type = hevc ? (packet[header] >> 1) & 63 : packet[header] & 31;
                key |= hevc ? (type >= 16 && type <= 21) : type == 5;
                if (hevc ? type >= 32 && type <= 34 : type == 7 || type == 8) {
                    int end = next < 0 ? length : next;
                    byte[] parameter = new byte[4 + end - header];
                    parameter[3] = 1;
                    System.arraycopy(packet, header, parameter, 4, end - header);
                    if (type == 32) vps = parameter;
                    else if (type == 7 || type == 33) sps = parameter;
                    else pps = parameter;
                }
                start = next;
            }
            if (needKey && !key) { stats.recordDropped(stats.video.keyWait); return; }
            if (sps == null || pps == null || (hevc && vps == null)) { stats.recordDropped(stats.video.missingConfig); return; }
            startDecoder(vps, sps, pps);
        }

        long dequeueStartNs = SystemClock.elapsedRealtimeNanos();
        int index = decoder.dequeueInputBuffer(tuning.decodeFirstWaitUs());
        for (int retry = 0; index < 0 && retry < tuning.decodeRetryMax() && decodeRetryDeadlineNs > 0; retry++) {
            long remainingUs = (slot.enqueuedAtNs + decodeRetryDeadlineNs
                    - SystemClock.elapsedRealtimeNanos()) / 1_000;
            synchronized (queueLock) {
                if (closed || slot.generation != lossGeneration) return;
            }
            if (remainingUs <= 0) break;
            stats.recordDecodeRetry();
            index = decoder.dequeueInputBuffer(Math.min(DECODE_RETRY_WAIT_US, remainingUs));
            if (index >= 0) stats.recordDecodeRetrySaved();
        }
        long dequeueUs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - dequeueStartNs) / 1_000L);
        if (dequeueUs > maxDequeueUs) maxDequeueUs = dequeueUs;
        if (index < 0) {
            dequeueTimeouts++;
            stats.video.inputTimeout.incrementAndGet();
            synchronized (queueLock) {
                if (closed || slot.generation != lossGeneration) return;
                signalLoss(false);
            }
            if (onKeyframeNeeded != null) onKeyframeNeeded.run();
            return;
        }
        ByteBuffer buffer = decoder.getInputBuffer(index);
        if (buffer == null || buffer.capacity() < length) throw new IOException("映像フレームがデコーダーの上限を超えました");
        buffer.clear();
        buffer.put(packet, 0, length);
        long timestamp = Math.max(lastTime + 1, SystemClock.elapsedRealtimeNanos() / 1_000);
        lastTime = timestamp;
        timing.add(new FrameTiming.Frame(slot.frameId, timestamp, slot.firstPacketMs, slot.enqueuedAtNs, slot.generation));
        if (traceFrames) Log.d(StreamStats.WIFI_DIAGNOSTICS, timestamp / 1000 + ",decoder_in," + slot.frameId
                + "," + timestamp + "," + (timestamp - slot.enqueuedAtNs / 1000) + "," + key);
        decoder.queueInputBuffer(index, 0, length, timestamp, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        stats.video.submitted.incrementAndGet();
        if (key) stats.video.submittedKeys.incrementAndGet();
        needKey = false;
    }

    private static boolean isAv1KeyFrame(byte[] packet, int length) {
        int pos = 0;
        while (pos < length) {
            int header = packet[pos++] & 0xFF;
            int obuType = (header >> 3) & 0x0F;
            boolean hasExt = (header & 0x04) != 0;
            boolean hasSize = (header & 0x02) != 0;
            if (obuType == 1) return true; // OBU_SEQUENCE_HEADER
            if (hasExt) {
                if (pos >= length) break;
                pos++;
            }
            if (!hasSize) break;
            long obuSize = 0;
            int shift = 0;
            while (pos < length && shift < 56) {
                int b = packet[pos++] & 0xFF;
                obuSize |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            if (obuSize < 0 || obuSize > length - pos) break;
            pos += (int) obuSize;
        }
        return false;
    }

    private MediaFormat decoderFormat(byte[] vps, byte[] sps, byte[] pps) {
        var format = MediaFormat.createVideoFormat(codecMime(codec), width, height);
        if (codec == CODEC_H264 && sps != null && pps != null) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        } else if (codec == CODEC_HEVC && vps != null && sps != null && pps != null) {
            var config = ByteBuffer.allocate(vps.length + sps.length + pps.length);
            config.put(vps).put(sps).put(pps).flip();
            format.setByteBuffer("csd-0", config);
        }
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(512 * 1024, width * height));
        // Adaptive playback (design 5.7): declare the largest size the
        // decoder may see mid-session (session-start size, at least the
        // 1080p display) so an in-band SPS change to a recovered resolution
        // is tolerated even if recreation is racing it.
        format.setInteger(MediaFormat.KEY_MAX_WIDTH, Math.max(1920, sessionWidth));
        format.setInteger(MediaFormat.KEY_MAX_HEIGHT, Math.max(1080, sessionHeight));
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        return format;
    }

    private MediaCodec createDecoder() throws IOException {
        if (explicitDecoderName != null) return MediaCodec.createByCodecName(explicitDecoderName);
        return MediaCodec.createDecoderByType(codecMime(codec));
    }

    private void startDecoder(byte[] vps, byte[] sps, byte[] pps) throws IOException {
        try {
            initializeDecoder(vps, sps, pps);
        } catch (IOException | RuntimeException failure) {
            throw new IOException("映像デコーダー起動失敗 " + width + "×" + height + " @" + fps
                    + " · " + failure.getClass().getSimpleName(), failure);
        }
    }

    private void initializeDecoder(byte[] vps, byte[] sps, byte[] pps) throws IOException {
        var format = decoderFormat(vps, sps, pps);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE);
        format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1);
        decoder = createDecoder();
        try {
            decoder.configure(format, surface, null, 0);
        } catch (RuntimeException fallback) {
            // Retry without vendor-specific operating rate hints if a decoder rejects them.
            decoder.release();
            decoder = null;
            decoder = createDecoder();
            decoder.configure(decoderFormat(vps, sps, pps), surface, null, 0);
        }
        if (Build.VERSION.SDK_INT >= 30 && !tuning.maxRefreshRate()) {
            try { displaySurface.setFrameRate(glRenderer != null && tuning.useInterpolation() && fps == 30 ? 60 : fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE); }
            catch (RuntimeException ignored) { }
        }
        decoder.start();
        Log.i("PocketFitStream", "Decoder started: " + decoder.getName() + " " + width + "x" + height + " @" + fps);
        renderer = new Thread(this::render, "PocketFit video output");
        renderer.start();
    }

    private void render() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY); }
        catch (SecurityException | IllegalArgumentException ignored) { }
        try {
            while (!Thread.currentThread().isInterrupted()) {
                int latest = decoder.dequeueOutputBuffer(output, 10_000);
                if (latest < 0) continue;
                long timestamp = output.presentationTimeUs;
                int next;
                while ((next = decoder.dequeueOutputBuffer(output, 0)) >= 0) {
                    supersededOutputs++;
                    decoder.releaseOutputBuffer(latest, false);
                    stats.recordDropped(stats.video.superseded);
                    latest = next;
                    timestamp = output.presentationTimeUs;
                }
                long nowNs = SystemClock.elapsedRealtimeNanos();
                long decUs = Math.max(0, nowNs / 1_000 - timestamp);
                var frame = timing.find(timestamp);
                // Decode references normally, but keep the last good image on
                // screen instead of playing stale or pre-loss output in a burst.
                boolean stale = frame != null && frame.generation() != lossGeneration;
                boolean obsolete = stale || (frame != null && frame.expired(nowNs));
                if (traceFrames && frame != null) Log.d(StreamStats.WIFI_DIAGNOSTICS, nowNs / 1_000_000
                        + (obsolete ? ",hold," : ",decoder_out,") + frame.id() + "," + decUs
                        + "," + (nowNs / 1_000_000 - frame.firstPacketMs()));
                if (obsolete) {
                    decoder.releaseOutputBuffer(latest, false);
                    expiredOutputs++;
                    stats.recordDropped(stale ? stats.video.staleOutput : stats.video.expired);
                    continue;
                }
                decoder.releaseOutputBuffer(latest, true);
                stats.recordRenderedFrame(decUs, SystemClock.elapsedRealtime(), needKey);
            }
        } catch (RuntimeException error) {
            renderFailure = error;
        }
    }

    void audio(byte[] packet, int length, float volume) throws IOException {
        if (audio != null) audio.enqueue(packet, length, volume);
    }

    void udpAudio(int sequence, byte[] packet, int offset, int length, float volume) throws IOException {
        if (audio != null) audio.enqueueUdp(sequence, packet, offset, length, volume);
    }

    void noteKeyframeRequested() {
        stats.recordKeyframeRequested();
    }

    String[] stats(long elapsed, long bytes, long rtt, boolean udpActive, boolean dualUdpActive,
                   boolean fecSplit, long fecRecovered) {
        return stats.formatLiveStats(elapsed, bytes, rtt, udpActive, dualUdpActive, fecSplit, fecRecovered, audio);
    }

    String buildSessionSummary(long rttSumMs, long rttSamples, long rttMaxMs, boolean udpActive,
                               long primaryWins, long secondaryWins, long fecRecovered, boolean fecSplit,
                               int configuredBitrate, boolean adaptive, long receivedVideoFrames) {
        return stats.buildSessionSummary(rttSumMs, rttSamples, rttMaxMs, udpActive, primaryWins, secondaryWins,
                fecRecovered, fecSplit, configuredBitrate, adaptive, receivedVideoFrames, audio);
    }

    private static int startCode(byte[] source, int start, int length) {
        for (int i = start; i + 3 < length; i++) {
            if (source[i] != 0 || source[i + 1] != 0) continue;
            if (source[i + 2] == 1 || (i + 4 < length && source[i + 2] == 0 && source[i + 3] == 1)) return i;
        }
        return -1;
    }

    @Override public void close() {
        closed = true;
        if (glRenderer != null) glRenderer.release();
        synchronized (queueLock) {
            while (!pendingFrames.isEmpty()) returnSlotLocked(pendingFrames.removeFirst());
            queueLock.notifyAll();
        }
        feeder.interrupt();
        if (Thread.currentThread() != feeder) {
            try { feeder.join(300); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        synchronized (decoderLock) {
            if (renderer != null) {
                renderer.interrupt();
                try { renderer.join(100); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            try { if (decoder != null) decoder.release(); }
            finally {
                decoder = null;
                if (audio != null) audio.close();
            }
        }
        Log.i("PocketFitStream", "Video correction: held=" + expiredOutputs + ", superseded=" + supersededOutputs);
        if (queuedPictures > 0) {
            Log.i("PocketFitStream", String.format(java.util.Locale.US,
                    "Video input queue: pictures=%d, maxDepth=%d, normalLimit=%d, overflows=%d, dequeueTimeouts=%d, maxQueueWait=%.2fms, maxDequeue=%.2fms, burstAdmissions=%d, usbBurstAdmissions=%d",
                    queuedPictures, maxQueueDepth, videoQueueCapacity, queueOverflows, dequeueTimeouts,
                    maxQueueWaitUs / 1000.0, maxDequeueUs / 1000.0, burstAdmissions, usbBurstAdmissions));
        }
    }
}
