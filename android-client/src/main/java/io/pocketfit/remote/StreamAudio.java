package io.pocketfit.remote;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;

final class StreamAudio implements AutoCloseable {
    static final int MIN_BUFFER_MS = 20;
    static final int MAX_BUFFER_MS = 120;
    static final int DEFAULT_VIDEO_PRIORITY_MS = 35;
    static final int DEFAULT_BALANCED_MS = 60;
    static final int DEFAULT_AUDIO_PRIORITY_MS = 100;

    private static final String TAG = "PocketFitStream";
    private static final int FRAME_BYTES = 4;
    private static final int MAX_PCM_BLOCK_BYTES = 192_000;
    private static final int MAX_OPUS_PACKET_BYTES = 4096;
    private static final long IDLE_PAUSE_MS = 120L;
    private static final long UNDERRUN_REPRIME_COOLDOWN_MS = 500L;
    private static final long RATE_ADJUST_INTERVAL_MS = 250L;
    private static final long CATCHUP_SUSTAIN_MS = 350L;
    private static final long CATCHUP_TRIM_INTERVAL_MS = 120L;
    private static final long CATCHUP_EXCESS_MS = 45L;
    private static final float QUEUE_EMA_DECAY = 0.92f;
    private static final float QUEUE_EMA_ALPHA = 0.08f;
    private static final float DRIFT_FAST_THRESHOLD = 6.0f;
    private static final float DRIFT_MEDIUM_THRESHOLD = 3.0f;
    private static final float DRIFT_NORMAL_THRESHOLD = 1.2f;
    private static final float DRIFT_FAST_RATE = 1.015f;
    private static final float DRIFT_MEDIUM_RATE = 1.005f;
    private static final long OPUS_DEQUEUE_IN_TIMEOUT_US = 5_000L;
    private static final long OPUS_DEQUEUE_OUT_TIMEOUT_US = 2_000L;
    private static final long OPUS_FRAME_STEP_US = 10_000L;
    private final AudioTrack track;
    private final MediaCodec opusDecoder;
    private final MediaCodec.BufferInfo opusInfo = new MediaCodec.BufferInfo();
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private final AudioPacketOrder udpOrder;
    private final int maxPending;
    private final int startBytes;
    private final int targetBufferMs;
    private final int baseSampleRate;
    private final boolean opus;
    private final Thread writer;
    private volatile float volume;
    private volatile boolean closed;
    private volatile boolean playing;
    private volatile int discarded;
    private boolean loggedPlaybackStart;
    private int reprimed;
    private int rateAdjusts;
    private int catchupTrims;
    private int currentSampleRate;
    private int lastUnderrunCount;
    private long lastUnderrunReprimeMs;
    private long lastRateAdjustMs;
    private long highBufferSinceMs;
    private long lastTrimMs;
    private long totalFramesWritten;
    private float smoothedQueueDepth;
    private byte[] decodedScratch = new byte[4096];
    private long opusPtsUs;
    private int bytesToPrime;

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    static boolean supportsOpus() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static StreamAudio open(int rate, int requestedStartMs, boolean opus, RemotePrefs.StreamTuning tuning) {
        int startMs = clampBufferMs(requestedStartMs);
        // Keep AudioTrack ring buffer roomy to absorb Wi-Fi jitter and OS scheduling hiccups;
        // on API 31+ setStartThresholdInFrames preserves the requested startMs latency.
        int capacityMs = Math.max(startMs + 80, startMs * 2);
        int maxPendingBlocks = opus ? Math.max(20, (startMs / 10) + 14) : Math.max(10, (startMs / 10) + 6);
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return null;
        int bufferFrames = Math.max((min + FRAME_BYTES - 1) / FRAME_BYTES, rate * capacityMs / 1_000);
        AudioTrack track = null;
        MediaCodec decoder = null;
        try {
            if (opus) decoder = openOpusDecoder(rate);
            track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(bufferFrames * FRAME_BYTES)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build();
            int startFrames = track.getBufferSizeInFrames();
            if (Build.VERSION.SDK_INT >= 31) {
                int target = rate * startMs / 1_000;
                startFrames = track.setStartThresholdInFrames(Math.min(startFrames, target));
            }
            Log.i(TAG, "Audio configured: codec=" + (opus ? "Opus" : "PCM") + ", target=" + startMs
                    + " ms, start=" + startFrames + " frames, capacity=" + track.getBufferSizeInFrames()
                    + " frames, queue=" + maxPendingBlocks);
            return new StreamAudio(track, decoder, maxPendingBlocks, startFrames * FRAME_BYTES, startMs, rate, opus, tuning);
        } catch (IOException | RuntimeException error) {
            if (decoder != null) try { decoder.release(); } catch (RuntimeException ignored) { }
            if (track != null) track.release();
            Log.w(TAG, "Audio output unavailable", error);
            return null;
        }
    }

    private static MediaCodec openOpusDecoder(int rate) throws IOException {
        var format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 2);
        byte[] head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
                .put("OpusHead".getBytes(StandardCharsets.US_ASCII))
                .put((byte) 1)       // version
                .put((byte) 2)       // stereo
                .putShort((short) 0) // pre-skip (low-delay encoder)
                .putInt(rate)
                .putShort((short) 0) // output gain
                .put((byte) 0)       // channel mapping family
                .array();
        byte[] preSkipNs = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(0L).array();
        byte[] seekPreRollNs = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(80_000_000L).array();
        format.setByteBuffer("csd-0", ByteBuffer.wrap(head));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(preSkipNs));
        format.setByteBuffer("csd-2", ByteBuffer.wrap(seekPreRollNs));
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
        var codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        codec.configure(format, null, null, 0);
        codec.start();
        return codec;
    }

    private StreamAudio(AudioTrack track, MediaCodec opusDecoder, int maxPending, int startBytes,
                        int targetBufferMs, int baseSampleRate, boolean opus, RemotePrefs.StreamTuning tuning) {
        this.track = track;
        this.opusDecoder = opusDecoder;
        this.maxPending = maxPending;
        this.startBytes = startBytes;
        this.targetBufferMs = targetBufferMs;
        this.baseSampleRate = baseSampleRate;
        this.currentSampleRate = baseSampleRate;
        this.opus = opus;
        udpOrder = new AudioPacketOrder(this::addPending, tuning.audioMaxForwardPackets(), tuning.audioGapWaitMs());
        writer = new Thread(this::play, "PocketFit audio output");
        writer.start();
    }

    boolean isOpus() { return opus; }
    int targetBufferMs() { return targetBufferMs; }

    int underrunCount() {
        if (closed || !playing) return 0;
        try { return track.getUnderrunCount(); }
        catch (IllegalStateException ignored) { return 0; }
    }

    int discardedCount() { return discarded; }

    long audioGapWaits() {
        synchronized (pending) {
            return udpOrder.audioGapWaits();
        }
    }

    long audioGapTimeouts() {
        synchronized (pending) {
            return udpOrder.audioGapTimeouts();
        }
    }

    void enqueue(byte[] packet, int length, float gain) throws IOException {
        if (opus) {
            if (length <= 0 || length > MAX_OPUS_PACKET_BYTES) throw new IOException("不正なOpusパケットです");
        } else {
            if (length < 0 || (length % FRAME_BYTES) != 0 || length > MAX_PCM_BLOCK_BYTES) {
                throw new IOException("不正なPCMブロックです");
            }
            if (length == 0) return;
        }
        byte[] copy = Arrays.copyOf(packet, length);
        synchronized (pending) {
            if (closed) return;
            volume = gain;
            udpOrder.resetForTcp();
            addPending(copy);
            pending.notify();
        }
    }

    void enqueueUdp(int sequence, byte[] packet, int offset, int length, float gain) throws IOException {
        if (!opus || length <= 0 || length > MAX_OPUS_PACKET_BYTES) throw new IOException("不正なOpusパケットです");
        byte[] copy = Arrays.copyOfRange(packet, offset, offset + length);
        synchronized (pending) {
            if (closed) return;
            volume = gain;
            udpOrder.offer(sequence, copy, SystemClock.elapsedRealtime());
            pending.notify();
        }
    }

    private void addPending(byte[] packet) {
        if (pending.size() == maxPending) {
            pending.removeFirst();
            discarded++;
        }
        pending.addLast(packet);
    }

    private void play() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); }
        catch (SecurityException | IllegalArgumentException ignored) { }
        bytesToPrime = startBytes;
        float lastVolume = -1;
        try {
            while (!closed) {
                byte[] packet = null;
                int queuedAfterTake = 0;
                boolean timedOutWhilePlaying = false;
                synchronized (pending) {
                    udpOrder.expire(SystemClock.elapsedRealtime());
                    while (pending.isEmpty() && !closed) {
                        long now = SystemClock.elapsedRealtime();
                        long reorderWait = udpOrder.waitMs(now);
                        if (reorderWait > 0) {
                            pending.wait(reorderWait);
                            udpOrder.expire(SystemClock.elapsedRealtime());
                            continue;
                        }
                        if (playing) {
                            long waitStart = SystemClock.elapsedRealtime();
                            pending.wait(IDLE_PAUSE_MS);
                            if (pending.isEmpty() && !closed
                                    && SystemClock.elapsedRealtime() - waitStart >= IDLE_PAUSE_MS - 5) {
                                timedOutWhilePlaying = true;
                                break;
                            }
                        } else {
                            pending.wait();
                        }
                    }
                    if (closed) break;
                    if (!timedOutWhilePlaying) {
                        packet = pending.removeFirst();
                        queuedAfterTake = pending.size();
                    }
                }
                if (timedOutWhilePlaying) {
                    // WASAPI loopback stops sending during PC silence; pause and flush cleanly
                    // so AudioTrack doesn't spin into underruns and properly re-primes on resume.
                    pauseForReprime();
                    continue;
                }
                boolean skipWrite = false;
                if (playing) {
                    int currentUnderruns = safeUnderrunCount();
                    if (currentUnderruns > lastUnderrunCount) {
                        lastUnderrunCount = currentUnderruns;
                        highBufferSinceMs = 0;
                        long now = SystemClock.elapsedRealtime();
                        if (queuedAfterTake <= 1 && now - lastUnderrunReprimeMs >= UNDERRUN_REPRIME_COOLDOWN_MS) {
                            lastUnderrunReprimeMs = now;
                            pauseForReprime();
                        }
                    } else {
                        adjustPlaybackRateForDrift(queuedAfterTake);
                        skipWrite = shouldTrimForCatchup(queuedAfterTake);
                    }
                }
                float gain = volume;
                if (gain != lastVolume) {
                    track.setVolume(gain);
                    lastVolume = gain;
                }
                if (opus && opusDecoder != null) {
                    decodeAndWriteOpus(packet, skipWrite);
                } else if (!skipWrite) {
                    writePcm(packet, packet.length);
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            if (!closed) Log.w(TAG, "Audio output stopped", error);
        } finally {
            synchronized (pending) {
                closed = true;
                pending.clear();
            }
            try {
                if (opusDecoder != null) opusDecoder.release();
            } catch (RuntimeException ignored) { }
            try {
                if (playing || reprimed > 0) {
                    Log.i(TAG, "Audio stopped: underruns=" + safeUnderrunCount()
                            + ", skipped blocks=" + discarded
                            + ", reprimes=" + reprimed
                            + ", rateAdjusts=" + rateAdjusts
                            + ", catchupTrims=" + catchupTrims);
                }
            } finally { track.release(); }
        }
    }

    private int safeUnderrunCount() {
        try { return track.getUnderrunCount(); }
        catch (IllegalStateException ignored) { return lastUnderrunCount; }
    }

    private void pauseForReprime() {
        if (!playing) return;
        try {
            track.pause();
            track.flush();
        } catch (IllegalStateException ignored) { }
        playing = false;
        bytesToPrime = startBytes;
        totalFramesWritten = 0;
        highBufferSinceMs = 0;
        smoothedQueueDepth = 0f;
        resetPlaybackRate();
        lastUnderrunCount = safeUnderrunCount();
        reprimed++;
    }

    private void resetPlaybackRate() {
        if (currentSampleRate == baseSampleRate) return;
        try {
            if (track.setPlaybackRate(baseSampleRate) == AudioTrack.SUCCESS) {
                currentSampleRate = baseSampleRate;
            }
        } catch (RuntimeException ignored) { }
    }

    private void adjustPlaybackRateForDrift(int queuedBlocks) {
        smoothedQueueDepth = smoothedQueueDepth * QUEUE_EMA_DECAY + queuedBlocks * QUEUE_EMA_ALPHA;
        long now = SystemClock.elapsedRealtime();
        if (now - lastRateAdjustMs < RATE_ADJUST_INTERVAL_MS) return;

        int desired = currentSampleRate;
        if (smoothedQueueDepth >= DRIFT_FAST_THRESHOLD) {
            desired = Math.round(baseSampleRate * DRIFT_FAST_RATE);
        } else if (smoothedQueueDepth >= DRIFT_MEDIUM_THRESHOLD) {
            desired = Math.round(baseSampleRate * DRIFT_MEDIUM_RATE);
        } else if (smoothedQueueDepth <= DRIFT_NORMAL_THRESHOLD) {
            desired = baseSampleRate;
        }
        if (desired != currentSampleRate) {
            try {
                if (track.setPlaybackRate(desired) == AudioTrack.SUCCESS) {
                    currentSampleRate = desired;
                    lastRateAdjustMs = now;
                    rateAdjusts++;
                }
            } catch (RuntimeException ignored) { }
        }
    }

    private long trackQueuedMs() {
        if (!playing) return 0;
        try {
            long head = track.getPlaybackHeadPosition() & 0xFFFF_FFFFL;
            long diff = totalFramesWritten - head;
            if (diff <= 0 || diff > baseSampleRate * 2L) return 0;
            return diff * 1_000L / baseSampleRate;
        } catch (IllegalStateException ignored) {
            return 0;
        }
    }

    private boolean shouldTrimForCatchup(int queuedBlocks) {
        long totalQueuedMs = trackQueuedMs() + (long) queuedBlocks * (opus ? 10L : 15L);
        long now = SystemClock.elapsedRealtime();
        if (totalQueuedMs >= targetBufferMs + CATCHUP_EXCESS_MS) {
            if (highBufferSinceMs == 0) highBufferSinceMs = now;
            if (now - highBufferSinceMs >= CATCHUP_SUSTAIN_MS && now - lastTrimMs >= CATCHUP_TRIM_INTERVAL_MS) {
                lastTrimMs = now;
                catchupTrims++;
                return true;
            }
        } else if (totalQueuedMs <= targetBufferMs + 20L) {
            highBufferSinceMs = 0;
        }
        return false;
    }

    private void decodeAndWriteOpus(byte[] packet, boolean skipWrite) {
        int inIndex = opusDecoder.dequeueInputBuffer(OPUS_DEQUEUE_IN_TIMEOUT_US);
        if (inIndex < 0 && !closed) {
            drainOpusOutput(0, skipWrite);
            inIndex = opusDecoder.dequeueInputBuffer(OPUS_DEQUEUE_IN_TIMEOUT_US);
        }
        if (inIndex >= 0) {
            ByteBuffer inBuf = opusDecoder.getInputBuffer(inIndex);
            if (inBuf != null && inBuf.capacity() >= packet.length) {
                inBuf.clear();
                inBuf.put(packet);
                opusDecoder.queueInputBuffer(inIndex, 0, packet.length, opusPtsUs, 0);
                opusPtsUs += OPUS_FRAME_STEP_US;
            }
        }
        drainOpusOutput(OPUS_DEQUEUE_OUT_TIMEOUT_US, skipWrite);
    }

    private void drainOpusOutput(long initialTimeoutUs, boolean skipWrite) {
        boolean produced = false;
        while (!closed) {
            int outIndex = opusDecoder.dequeueOutputBuffer(opusInfo, produced ? 0 : initialTimeoutUs);
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (outIndex < 0) break;
            produced = true;
            ByteBuffer outBuf = opusDecoder.getOutputBuffer(outIndex);
            int size = opusInfo.size;
            if (!skipWrite && outBuf != null && size > 0) {
                if (decodedScratch.length < size) decodedScratch = new byte[size];
                outBuf.position(opusInfo.offset);
                outBuf.get(decodedScratch, 0, size);
                writePcm(decodedScratch, size);
            }
            opusDecoder.releaseOutputBuffer(outIndex, false);
        }
    }

    private void writePcm(byte[] pcm, int totalLength) {
        for (int offset = 0; offset < totalLength && !closed;) {
            int length = playing ? totalLength - offset : Math.min(totalLength - offset, bytesToPrime);
            int written = track.write(pcm, offset, length, playing ? AudioTrack.WRITE_BLOCKING : AudioTrack.WRITE_NON_BLOCKING);
            if (written < 0 || (playing && written == 0)) {
                if (closed) break;
                throw new IllegalStateException("AudioTrack write returned " + written);
            }
            offset += written;
            totalFramesWritten += written / FRAME_BYTES;
            if (!playing) {
                bytesToPrime -= written;
                if (bytesToPrime <= 0 || written < length) {
                    if (closed) break;
                    track.play();
                    playing = true;
                    lastUnderrunCount = safeUnderrunCount();
                    if (!loggedPlaybackStart) {
                        loggedPlaybackStart = true;
                        Log.i(TAG, "Playback started: " + (opus ? "Opus -> stereo PCM" : "stereo PCM"));
                    }
                }
            }
        }
    }

    @Override public void close() {
        synchronized (pending) {
            if (closed) return;
            closed = true;
            pending.notify();
        }
        // Pausing also unblocks a blocking write before the player releases the track.
        try { track.pause(); }
        catch (IllegalStateException ignored) { }
        writer.interrupt();
        try { writer.join(500); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
