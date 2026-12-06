package io.pocketfit.remote;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
    private final AudioTrack track;
    private final MediaCodec opusDecoder;
    private final MediaCodec.BufferInfo opusInfo = new MediaCodec.BufferInfo();
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private final int maxPending;
    private final int startBytes;
    private final int targetBufferMs;
    private final boolean opus;
    private final Thread writer;
    private volatile float volume;
    private volatile boolean closed;
    private volatile boolean playing;
    private volatile int discarded;
    private byte[] decodedScratch = new byte[4096];
    private long opusPtsUs;

    static int clampBufferMs(int ms) {
        return Math.max(MIN_BUFFER_MS, Math.min(MAX_BUFFER_MS, ms));
    }

    static boolean supportsOpus() {
        return Build.VERSION.SDK_INT >= 29;
    }

    static StreamAudio open(int rate, int requestedStartMs, boolean opus) {
        int startMs = clampBufferMs(requestedStartMs);
        int capacityMs = Math.max(startMs + 30, (int) Math.round(startMs * 1.4));
        int maxPendingBlocks = opus ? Math.max(12, (startMs / 10) + 8) : Math.max(6, (startMs / 10) + 4);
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
            return new StreamAudio(track, decoder, maxPendingBlocks, startFrames * FRAME_BYTES, startMs, opus);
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
                .put("OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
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

    private StreamAudio(AudioTrack track, MediaCodec opusDecoder, int maxPending, int startBytes, int targetBufferMs, boolean opus) {
        this.track = track;
        this.opusDecoder = opusDecoder;
        this.maxPending = maxPending;
        this.startBytes = startBytes;
        this.targetBufferMs = targetBufferMs;
        this.opus = opus;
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

    void enqueue(byte[] packet, int length, float gain) throws IOException {
        if (opus) {
            if (length <= 0 || length > 4096) throw new IOException("不正なOpusパケットです");
        } else {
            if ((length % FRAME_BYTES) != 0 || length > 192_000) throw new IOException("不正なPCMブロックです");
            if (length == 0) return;
        }
        byte[] copy = Arrays.copyOf(packet, length);
        synchronized (pending) {
            if (closed) return;
            volume = gain;
            if (pending.size() == maxPending) {
                pending.removeFirst();
                discarded++;
            }
            pending.addLast(copy);
            pending.notify();
        }
    }

    private void play() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); }
        catch (SecurityException | IllegalArgumentException ignored) { }
        int[] bytesToPrime = { startBytes };
        float lastVolume = -1;
        try {
            while (!closed) {
                byte[] packet;
                synchronized (pending) {
                    while (pending.isEmpty() && !closed) pending.wait();
                    if (closed) break;
                    packet = pending.removeFirst();
                }
                float gain = volume;
                if (gain != lastVolume) {
                    track.setVolume(gain);
                    lastVolume = gain;
                }
                if (opus && opusDecoder != null) {
                    decodeAndWriteOpus(packet, bytesToPrime);
                } else {
                    writePcm(packet, packet.length, bytesToPrime);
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
                if (playing) Log.i(TAG, "Audio stopped: underruns=" + track.getUnderrunCount() + ", skipped blocks=" + discarded);
            } finally { track.release(); }
        }
    }

    private void decodeAndWriteOpus(byte[] packet, int[] bytesToPrime) {
        int inIndex = opusDecoder.dequeueInputBuffer(5_000);
        if (inIndex >= 0) {
            ByteBuffer inBuf = opusDecoder.getInputBuffer(inIndex);
            if (inBuf != null && inBuf.capacity() >= packet.length) {
                inBuf.clear();
                inBuf.put(packet);
                opusDecoder.queueInputBuffer(inIndex, 0, packet.length, opusPtsUs, 0);
                opusPtsUs += 10_000L;
            }
        }
        boolean produced = false;
        while (!closed) {
            int outIndex = opusDecoder.dequeueOutputBuffer(opusInfo, produced ? 0 : 2_000);
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (outIndex < 0) break;
            produced = true;
            ByteBuffer outBuf = opusDecoder.getOutputBuffer(outIndex);
            int size = opusInfo.size;
            if (outBuf != null && size > 0) {
                if (decodedScratch.length < size) decodedScratch = new byte[size];
                outBuf.position(opusInfo.offset);
                outBuf.get(decodedScratch, 0, size);
                writePcm(decodedScratch, size, bytesToPrime);
            }
            opusDecoder.releaseOutputBuffer(outIndex, false);
        }
    }

    private void writePcm(byte[] pcm, int totalLength, int[] bytesToPrime) {
        for (int offset = 0; offset < totalLength && !closed;) {
            int length = playing ? totalLength - offset : Math.min(totalLength - offset, bytesToPrime[0]);
            int written = track.write(pcm, offset, length, playing ? AudioTrack.WRITE_BLOCKING : AudioTrack.WRITE_NON_BLOCKING);
            if (written < 0 || (playing && written == 0)) {
                if (closed) break;
                throw new IllegalStateException("AudioTrack write returned " + written);
            }
            offset += written;
            if (!playing) {
                bytesToPrime[0] -= written;
                if (bytesToPrime[0] <= 0 || written < length) {
                    if (closed) break;
                    track.play();
                    playing = true;
                    Log.i(TAG, "Playback started: " + (opus ? "Opus -> stereo PCM" : "stereo PCM"));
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
