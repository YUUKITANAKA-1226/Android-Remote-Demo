package io.pocketfit.remote;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTimestamp;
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
    static final int MIN_BUFFER_MS = 5;
    static final int MAX_BUFFER_MS = 120;
    static final int DEFAULT_ULTRA_LOW_MS = 18;
    static final int DEFAULT_ACTION_MS = 25;
    static final int DEFAULT_VIDEO_PRIORITY_MS = 35;
    static final int DEFAULT_BALANCED_MS = 60;
    static final int DEFAULT_AUDIO_PRIORITY_MS = 100;

    private static final String TAG = "PocketFitStream";
    private static final int FRAME_BYTES = 4;
    private static final int MAX_PCM_BLOCK_BYTES = 192_000;
    private static final int MAX_OPUS_PACKET_BYTES = 4096;
    private static final long IDLE_PAUSE_MS = 120L;
    private static final long UNDERRUN_REPRIME_COOLDOWN_MS = 500L;
    private static final long CATCHUP_SUSTAIN_MS = 250L;
    private static final long CATCHUP_TRIM_INTERVAL_MS = 100L;
    private static final long LATENCY_SAMPLE_INTERVAL_MS = 200L;
    private static final float LATENCY_EMA_DECAY = 0.85f;
    private static final float LATENCY_EMA_ALPHA = 0.15f;
    private static final double DRIFT_FAST_STEP = 1.020;   // +2.0% (~20 ms/s catch-up)
    private static final double DRIFT_MEDIUM_STEP = 1.008; // +0.8% (~8 ms/s catch-up, inaudible)
    private static final long OPUS_DEQUEUE_IN_TIMEOUT_US = 5_000L;
    private static final long OPUS_DEQUEUE_OUT_TIMEOUT_US = 2_000L;

    private volatile AudioTrack track;
    private volatile NativeAudioOutput nativeOut;
    private volatile String activeBackendLabel;
    private volatile boolean fastTrack;
    private final MediaCodec opusDecoder;
    private final MediaCodec.BufferInfo opusInfo = new MediaCodec.BufferInfo();
    private final AudioTimestamp audioTimestamp = new AudioTimestamp();
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private final AudioPacketOrder udpOrder;
    private final int maxPending;
    private final int startFrames;
    private final int startBytes;
    private final int targetBufferMs;
    private final int baseSampleRate;
    private final int packetDurationMs;
    private final boolean opus;
    private final boolean udpPcm;
    private final Thread writer;
    private volatile float volume;
    private volatile boolean closed;
    private volatile boolean playing;
    private volatile int discarded;
    private volatile long latestQueueLatencyMs = -1;
    private volatile long latestHalLatencyMs = -1;
    private boolean loggedPlaybackStart;
    private int reprimed;
    private int rateAdjusts;
    private int catchupTrims;
    private int lastUnderrunCount;
    private final boolean traceAudio = Log.isLoggable("PocketFitAudioTrace", Log.DEBUG);
    private long previousTcpAudioNs;
    private long lastUnderrunReprimeMs;
    private long highBufferSinceMs;
    private long lastTrimMs;
    private long lastLatencySampleMs;
    private long totalFramesWritten;
    private float smoothedLatencyMs;
    private double resampleStep = 1.0;
    private double resamplePhase;
    private short prevLeft, prevRight;
    private boolean hasPrevSample;
    private byte[] decodedScratch = new byte[4096];
    private byte[] resampledScratch = new byte[4096];
    private long opusPtsUs;
    private int bytesToPrime;
    private long queueLatencySumMs;
    private long queueLatencySamples;
    private long queueLatencyMaxMs;
    private long halLatencySumMs;
    private long halLatencySamples;
    private long halLatencyMaxMs;

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    static boolean supportsOpus() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static StreamAudio open(int rate, int requestedStartMs, boolean opus, boolean udpPcm, int packetDurationMs,
                            RemotePrefs.StreamTuning tuning) {
        int startMs = clampBufferMs(requestedStartMs);
        int pktMs = packetDurationMs == 5 ? 5 : (opus ? 10 : 5);
        int maxPendingBlocks = Math.max(16, (startMs / pktMs) + 12);
        String label = codecLabel(opus, udpPcm, pktMs);

        MediaCodec decoder = null;
        NativeAudioOutput nativeAudio = null;
        AudioTrack audioTrack = null;
        try {
            if (opus) decoder = openOpusDecoder(rate);
            if (tuning.useAAudio()) {
                nativeAudio = NativeAudioOutput.open(rate);
            }
            if (nativeAudio != null) {
                int targetFrames = Math.max(1, rate * startMs / 1_000);
                String backend = nativeAudio.backendLabel();
                Log.i(TAG, "Audio configured: codec=" + label + ", backend=" + backend
                        + ", exclusive=" + nativeAudio.isExclusive() + ", mmap=" + nativeAudio.isMMap()
                        + ", burst=" + nativeAudio.framesPerBurst() + " frames ("
                        + String.format(java.util.Locale.US, "%.2f", nativeAudio.framesPerBurst() * 1000.0 / rate) + " ms)"
                        + ", hwBuf=" + nativeAudio.bufferSizeFrames() + "/" + nativeAudio.bufferCapacityFrames() + " frames"
                        + ", target=" + startMs + " ms (" + targetFrames + " frames), queue=" + maxPendingBlocks);
                return new StreamAudio(null, nativeAudio, backend, true, decoder, maxPendingBlocks,
                        targetFrames, targetFrames * FRAME_BYTES, startMs, rate, pktMs, opus, udpPcm, tuning);
            }

            audioTrack = openAudioTrack(rate, startMs);
            if (audioTrack == null) {
                if (decoder != null) try { decoder.release(); } catch (RuntimeException ignored) { }
                return null;
            }
            int actualBufferFrames = audioTrack.getBufferSizeInFrames();
            int resolvedStartFrames = actualBufferFrames;
            if (Build.VERSION.SDK_INT >= 31) {
                int target = Math.max(1, rate * startMs / 1_000);
                resolvedStartFrames = audioTrack.setStartThresholdInFrames(Math.min(actualBufferFrames, target));
            }
            boolean isFast = Build.VERSION.SDK_INT >= 29
                    && audioTrack.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
            String backend = isFast ? "Fast" : "Normal";
            int minBytes = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            int minFrames = minBytes > 0 ? (minBytes + FRAME_BYTES - 1) / FRAME_BYTES : 0;
            Log.i(TAG, "Audio configured: codec=" + label + ", backend=AudioTrack(" + backend + ")"
                    + ", fastTrack=" + isFast
                    + ", target=" + startMs + " ms, start=" + resolvedStartFrames + " frames ("
                    + (resolvedStartFrames * 1000L / rate) + " ms), capacity=" + actualBufferFrames
                    + " frames (" + (actualBufferFrames * 1000L / rate) + " ms), min=" + minFrames
                    + " frames, queue=" + maxPendingBlocks);
            return new StreamAudio(audioTrack, null, backend, isFast, decoder, maxPendingBlocks,
                    resolvedStartFrames, resolvedStartFrames * FRAME_BYTES, startMs, rate, pktMs, opus, udpPcm, tuning);
        } catch (IOException | RuntimeException error) {
            if (decoder != null) try { decoder.release(); } catch (RuntimeException ignored) { }
            if (nativeAudio != null) nativeAudio.close();
            if (audioTrack != null) audioTrack.release();
            Log.w(TAG, "Audio output unavailable", error);
            return null;
        }
    }

    private static AudioTrack openAudioTrack(int rate, int startMs) {
        int capacityMs = startMs <= 20
                ? Math.max(startMs + 25, startMs * 2)
                : Math.max(startMs + 50, startMs * 2);
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return null;
        int minFrames = (min + FRAME_BYTES - 1) / FRAME_BYTES;
        int bufferFrames = Math.max(minFrames, rate * capacityMs / 1_000);
        return new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferFrames * FRAME_BYTES)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build();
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

    private static String codecLabel(boolean opus, boolean udpPcm, int packetDurationMs) {
        if (opus) return packetDurationMs == 5 ? "Opus5" : "Opus";
        return udpPcm ? "PCM5" : "PCM";
    }

    private StreamAudio(AudioTrack track, NativeAudioOutput nativeOut, String backendLabel, boolean fastTrack,
                        MediaCodec opusDecoder, int maxPending, int startFrames, int startBytes,
                        int targetBufferMs, int baseSampleRate, int packetDurationMs,
                        boolean opus, boolean udpPcm, RemotePrefs.StreamTuning tuning) {
        this.track = track;
        this.nativeOut = nativeOut;
        this.activeBackendLabel = backendLabel;
        this.fastTrack = fastTrack;
        this.opusDecoder = opusDecoder;
        this.maxPending = maxPending;
        this.startFrames = startFrames;
        this.startBytes = startBytes;
        this.targetBufferMs = targetBufferMs;
        this.baseSampleRate = baseSampleRate;
        this.packetDurationMs = packetDurationMs;
        this.opus = opus;
        this.udpPcm = udpPcm;
        this.smoothedLatencyMs = targetBufferMs;
        udpOrder = new AudioPacketOrder(this::addPending, tuning.audioMaxForwardPackets(), tuning.audioGapWaitMs());
        writer = new Thread(this::play, "PocketFit audio output");
        writer.start();
    }

    boolean isOpus() { return opus; }
    boolean isFastTrack() { return fastTrack; }
    String backendLabel() { return activeBackendLabel; }
    String codecLabel() { return codecLabel(opus, udpPcm, packetDurationMs); }
    int targetBufferMs() { return targetBufferMs; }
    long latestQueueLatencyMs() { return latestQueueLatencyMs; }
    long latestHalLatencyMs() { return latestHalLatencyMs; }
    long avgQueueLatencyMs() { return queueLatencySamples > 0 ? Math.round((double) queueLatencySumMs / queueLatencySamples) : -1; }
    long maxQueueLatencyMs() { return queueLatencySamples > 0 ? queueLatencyMaxMs : -1; }
    long avgHalLatencyMs() { return halLatencySamples > 0 ? Math.round((double) halLatencySumMs / halLatencySamples) : -1; }
    long maxHalLatencyMs() { return halLatencySamples > 0 ? halLatencyMaxMs : -1; }

    int underrunCount() {
        if (closed || !playing) return 0;
        NativeAudioOutput n = nativeOut;
        if (n != null) return n.underrunCount();
        AudioTrack t = track;
        if (t == null) return 0;
        try { return t.getUnderrunCount(); }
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
        if (traceAudio) {
            long now = SystemClock.elapsedRealtimeNanos();
            if (previousTcpAudioNs != 0 && now - previousTcpAudioNs >= 20_000_000L)
                Log.d(StreamStats.WIFI_DIAGNOSTICS, now + ",audio_gap," + (now - previousTcpAudioNs));
            previousTcpAudioNs = now;
        }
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
        if (opus) {
            if (length <= 0 || length > MAX_OPUS_PACKET_BYTES) throw new IOException("不正なOpusパケットです");
        } else if (udpPcm) {
            if (length <= 0 || (length % FRAME_BYTES) != 0 || length > MAX_PCM_BLOCK_BYTES) {
                throw new IOException("不正なUDP PCMパケットです");
            }
        } else {
            throw new IOException("予期しないUDP音声パケットです");
        }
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
                    pauseForReprime();
                    continue;
                }
                if (nativeOut != null && nativeOut.isDisconnected()) {
                    if (!recoverDisconnectedNative()) break;
                    lastVolume = -1;
                }
                boolean skipWrite = false;
                if (playing) {
                    int currentUnderruns = safeUnderrunCount();
                    if (currentUnderruns > lastUnderrunCount) {
                        int delta = currentUnderruns - lastUnderrunCount;
                        if (traceAudio) Log.d(StreamStats.WIFI_DIAGNOSTICS, SystemClock.elapsedRealtimeNanos()
                                + ",audio_xrun," + delta + "," + trackQueuedMs() + "," + queuedAfterTake);
                        lastUnderrunCount = currentUnderruns;
                        highBufferSinceMs = 0;
                        resampleStep = 1.0;
                        long now = SystemClock.elapsedRealtime();
                        // For AAudio (3ms burst), avoid flushing the ring on a single 1-burst hiccup;
                        // only reprime if multiple bursts starved consecutively.
                        boolean severe = nativeOut == null || delta >= 3;
                        if (severe && queuedAfterTake <= 1 && now - lastUnderrunReprimeMs >= UNDERRUN_REPRIME_COOLDOWN_MS) {
                            lastUnderrunReprimeMs = now;
                            pauseForReprime();
                        }
                    } else {
                        long totalQueuedMs = trackQueuedMs() + (long) queuedAfterTake * packetDurationMs;
                        sampleLatencyMetrics(totalQueuedMs);
                        updateSoftwareDriftControl(totalQueuedMs);
                        skipWrite = shouldTrimForCatchup(totalQueuedMs);
                    }
                }
                float gain = volume;
                if (gain != lastVolume) {
                    if (nativeOut != null) nativeOut.setVolume(gain);
                    else if (track != null) track.setVolume(gain);
                    lastVolume = gain;
                }
                if (opus && opusDecoder != null) {
                    decodeAndWriteOpus(packet, skipWrite);
                } else if (!skipWrite) {
                    writePcmMaybeResampled(packet, packet.length);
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
                    Log.i(TAG, "Audio stopped: codec=" + codecLabel() + ", backend=" + activeBackendLabel
                            + ", underruns=" + safeUnderrunCount()
                            + ", skipped=" + discarded
                            + ", reprimes=" + reprimed
                            + ", driftAdjusts=" + rateAdjusts
                            + ", catchupTrims=" + catchupTrims
                            + ", queueMs(avg/max)=" + avgQueueLatencyMs() + "/" + maxQueueLatencyMs()
                            + ", halMs(avg/max)=" + avgHalLatencyMs() + "/" + maxHalLatencyMs());
                }
            } finally {
                NativeAudioOutput n = nativeOut;
                nativeOut = null;
                if (n != null) n.close();
                AudioTrack t = track;
                track = null;
                if (t != null) t.release();
            }
        }
    }

    private boolean recoverDisconnectedNative() {
        Log.i(TAG, "AAudio stream disconnected (audio route changed); reopening...");
        NativeAudioOutput old = nativeOut;
        nativeOut = null;
        if (old != null) old.close();
        playing = false;
        bytesToPrime = startBytes;
        totalFramesWritten = 0;
        highBufferSinceMs = 0;
        smoothedLatencyMs = targetBufferMs;
        resampleStep = 1.0;
        resamplePhase = 0.0;
        hasPrevSample = false;
        lastUnderrunCount = 0;

        NativeAudioOutput reopened = NativeAudioOutput.open(baseSampleRate);
        if (reopened != null) {
            nativeOut = reopened;
            activeBackendLabel = reopened.backendLabel();
            fastTrack = true;
            Log.i(TAG, "AAudio reopened: backend=" + activeBackendLabel
                    + ", burst=" + reopened.framesPerBurst() + " frames");
            return true;
        }
        AudioTrack fallback = openAudioTrack(baseSampleRate, targetBufferMs);
        if (fallback == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            int target = Math.max(1, baseSampleRate * targetBufferMs / 1_000);
            fallback.setStartThresholdInFrames(Math.min(fallback.getBufferSizeInFrames(), target));
        }
        track = fallback;
        fastTrack = Build.VERSION.SDK_INT >= 29
                && fallback.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
        activeBackendLabel = fastTrack ? "Fast" : "Normal";
        Log.i(TAG, "Audio recovered via AudioTrack(" + activeBackendLabel + ")");
        return true;
    }

    private void sampleLatencyMetrics(long totalQueuedMs) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastLatencySampleMs < LATENCY_SAMPLE_INTERVAL_MS) return;
        lastLatencySampleMs = now;
        latestQueueLatencyMs = totalQueuedMs;
        queueLatencySumMs += totalQueuedMs;
        queueLatencySamples++;
        if (totalQueuedMs > queueLatencyMaxMs) queueLatencyMaxMs = totalQueuedMs;

        NativeAudioOutput n = nativeOut;
        if (n != null) {
            int halMs = n.estimatedTotalLatencyMs();
            if (halMs >= 0 && halMs <= 400) {
                latestHalLatencyMs = halMs;
                halLatencySumMs += halMs;
                halLatencySamples++;
                if (halMs > halLatencyMaxMs) halLatencyMaxMs = halMs;
            }
            return;
        }
        AudioTrack t = track;
        if (t == null) return;
        try {
            if (t.getTimestamp(audioTimestamp) && audioTimestamp.framePosition > 0) {
                long pendingFrames = totalFramesWritten - audioTimestamp.framePosition;
                long ageMs = (System.nanoTime() - audioTimestamp.nanoTime) / 1_000_000L;
                if (pendingFrames >= 0 && pendingFrames <= baseSampleRate && ageMs >= -50 && ageMs <= 250) {
                    long halMs = Math.max(0L, pendingFrames * 1_000L / baseSampleRate - ageMs);
                    if (halMs <= 400L) {
                        latestHalLatencyMs = halMs;
                        halLatencySumMs += halMs;
                        halLatencySamples++;
                        if (halMs > halLatencyMaxMs) halLatencyMaxMs = halMs;
                    }
                }
            }
        } catch (IllegalStateException ignored) { }
    }

    private int safeUnderrunCount() {
        NativeAudioOutput n = nativeOut;
        if (n != null) return n.underrunCount();
        AudioTrack t = track;
        if (t == null) return lastUnderrunCount;
        try { return t.getUnderrunCount(); }
        catch (IllegalStateException ignored) { return lastUnderrunCount; }
    }

    private void pauseForReprime() {
        if (!playing) return;
        if (nativeOut != null) {
            nativeOut.flush();
        } else if (track != null) {
            try {
                track.pause();
                track.flush();
            } catch (IllegalStateException ignored) { }
        }
        playing = false;
        bytesToPrime = startBytes;
        totalFramesWritten = 0;
        highBufferSinceMs = 0;
        smoothedLatencyMs = targetBufferMs;
        resampleStep = 1.0;
        resamplePhase = 0.0;
        hasPrevSample = false;
        lastUnderrunCount = safeUnderrunCount();
        reprimed++;
    }

    /**
     * Adjusts playback drain speed in software (without calling AudioTrack.setPlaybackRate) so Android
     * keeps native 48 kHz Fast Track / AAudio MMAP active while continuously pulling buffer buildup
     * back down to targetBufferMs.
     */
    private void updateSoftwareDriftControl(long totalQueuedMs) {
        smoothedLatencyMs = smoothedLatencyMs * LATENCY_EMA_DECAY + totalQueuedMs * LATENCY_EMA_ALPHA;
        float excess = smoothedLatencyMs - targetBufferMs;
        double desired = resampleStep;
        if (excess >= 20f) {
            desired = DRIFT_FAST_STEP;
        } else if (excess >= 8f) {
            desired = DRIFT_MEDIUM_STEP;
        } else if (excess <= 3f) {
            desired = 1.0;
        }
        if (desired != resampleStep) {
            resampleStep = desired;
            rateAdjusts++;
        }
    }

    private long trackQueuedMs() {
        if (!playing) return 0;
        NativeAudioOutput n = nativeOut;
        if (n != null) {
            return (long) n.queuedFrames() * 1_000L / baseSampleRate;
        }
        AudioTrack t = track;
        if (t == null) return 0;
        try {
            long head = t.getPlaybackHeadPosition() & 0xFFFF_FFFFL;
            long diff = totalFramesWritten - head;
            if (diff <= 0 || diff > baseSampleRate * 2L) return 0;
            return diff * 1_000L / baseSampleRate;
        } catch (IllegalStateException ignored) {
            return 0;
        }
    }

    private boolean shouldTrimForCatchup(long totalQueuedMs) {
        long excessThreshold = Math.max(25L, Math.min(45L, targetBufferMs + 15L));
        long now = SystemClock.elapsedRealtime();
        if (totalQueuedMs >= targetBufferMs + excessThreshold) {
            if (highBufferSinceMs == 0) highBufferSinceMs = now;
            if (now - highBufferSinceMs >= CATCHUP_SUSTAIN_MS && now - lastTrimMs >= CATCHUP_TRIM_INTERVAL_MS) {
                lastTrimMs = now;
                catchupTrims++;
                return true;
            }
        } else if (totalQueuedMs <= targetBufferMs + 10L) {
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
                opusPtsUs += packetDurationMs * 1_000L;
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
                writePcmMaybeResampled(decodedScratch, size);
            }
            opusDecoder.releaseOutputBuffer(outIndex, false);
        }
    }

    private void writePcmMaybeResampled(byte[] pcm, int totalLength) {
        int inFrames = totalLength / FRAME_BYTES;
        if (inFrames <= 0) return;
        double step = playing ? resampleStep : 1.0;
        if (step <= 1.0001) {
            int lastBase = (inFrames - 1) * FRAME_BYTES;
            prevLeft = readLe16(pcm, lastBase);
            prevRight = readLe16(pcm, lastBase + 2);
            hasPrevSample = true;
            resamplePhase = 0.0;
            writePcm(pcm, inFrames * FRAME_BYTES);
            return;
        }
        int outLen = resampleCompress(pcm, inFrames, step);
        if (outLen > 0) writePcm(resampledScratch, outLen);
    }

    private int resampleCompress(byte[] pcm, int inFrames, double step) {
        if (resampledScratch.length < inFrames * FRAME_BYTES) {
            resampledScratch = new byte[inFrames * FRAME_BYTES];
        }
        double pos = resamplePhase;
        int outPos = 0;
        while (pos < inFrames - 1) {
            int idx = (int) Math.floor(pos);
            double frac = pos - idx;
            short l0, r0, l1, r1;
            if (idx < 0 && hasPrevSample) {
                l0 = prevLeft;
                r0 = prevRight;
                l1 = readLe16(pcm, 0);
                r1 = readLe16(pcm, 2);
            } else {
                int base0 = Math.max(0, idx) * FRAME_BYTES;
                int base1 = Math.min(inFrames - 1, base0 / FRAME_BYTES + 1) * FRAME_BYTES;
                l0 = readLe16(pcm, base0);
                r0 = readLe16(pcm, base0 + 2);
                l1 = readLe16(pcm, base1);
                r1 = readLe16(pcm, base1 + 2);
            }
            int l = (int) Math.round(l0 + (l1 - l0) * frac);
            int r = (int) Math.round(r0 + (r1 - r0) * frac);
            writeLe16(resampledScratch, outPos, clamp16(l));
            writeLe16(resampledScratch, outPos + 2, clamp16(r));
            outPos += FRAME_BYTES;
            pos += step;
        }
        resamplePhase = pos - inFrames;
        int lastBase = (inFrames - 1) * FRAME_BYTES;
        prevLeft = readLe16(pcm, lastBase);
        prevRight = readLe16(pcm, lastBase + 2);
        hasPrevSample = true;
        return outPos;
    }

    private static short readLe16(byte[] buf, int off) {
        return (short) ((buf[off] & 0xFF) | (buf[off + 1] << 8));
    }

    private static void writeLe16(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >> 8) & 0xFF);
    }

    private static int clamp16(int v) {
        return v > 32767 ? 32767 : (v < -32768 ? -32768 : v);
    }

    private void writePcm(byte[] pcm, int totalLength) {
        NativeAudioOutput n = nativeOut;
        if (n != null) {
            writePcmNative(n, pcm, totalLength);
            return;
        }
        AudioTrack t = track;
        if (t == null) return;
        for (int offset = 0; offset < totalLength && !closed;) {
            int length = playing ? totalLength - offset : Math.min(totalLength - offset, bytesToPrime);
            int written = t.write(pcm, offset, length, playing ? AudioTrack.WRITE_BLOCKING : AudioTrack.WRITE_NON_BLOCKING);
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
                    t.play();
                    playing = true;
                    lastUnderrunCount = safeUnderrunCount();
                    if (!loggedPlaybackStart) {
                        loggedPlaybackStart = true;
                        Log.i(TAG, "Playback started: " + codecLabel() + " (" + activeBackendLabel + ")");
                    }
                }
            }
        }
    }

    private void writePcmNative(NativeAudioOutput n, byte[] pcm, int totalLength) {
        for (int offset = 0; offset < totalLength && !closed;) {
            int written = n.write(pcm, offset, totalLength - offset);
            if (written < 0) {
                if (closed) break;
                throw new IllegalStateException("AAudio write failed");
            }
            if (written == 0) {
                // Ring buffer full; drop excess oldest tail instead of stalling the receive/audio thread.
                discarded++;
                break;
            }
            offset += written;
            totalFramesWritten += written / FRAME_BYTES;
            if (!playing && n.queuedFrames() >= startFrames) {
                if (closed) break;
                n.setPrimed(true);
                playing = true;
                lastUnderrunCount = safeUnderrunCount();
                if (!loggedPlaybackStart) {
                    loggedPlaybackStart = true;
                    Log.i(TAG, "Playback started: " + codecLabel() + " (" + activeBackendLabel + ")");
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
        AudioTrack t = track;
        if (t != null) {
            try { t.pause(); }
            catch (IllegalStateException ignored) { }
        }
        writer.interrupt();
        try { writer.join(500); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
