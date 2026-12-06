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
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

final class StreamMedia implements AutoCloseable {
    static final int CODEC_H264 = 0;
    static final int CODEC_HEVC = 1;
    static final int CODEC_AV1 = 2;

    static String codecName(int codec) {
        return codec == CODEC_AV1 ? "AV1" : codec == CODEC_HEVC ? "HEVC" : "H.264";
    }

    private final int width, height, fps, codec;
    private final Surface surface;
    private final MediaCodec.BufferInfo output = new MediaCodec.BufferInfo();
    private final StreamAudio audio;
    private final String explicitDecoderName;
    private final Object videoLock = new Object();
    private MediaCodec decoder;
    private Thread renderer;
    private volatile RuntimeException renderFailure;
    private volatile boolean needKey = true;
    private volatile boolean closed;
    private long lastTime;
    private final AtomicLong frames = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong decodeUs = new AtomicLong();

    StreamMedia(int width, int height, int fps, Surface surface, int rate, int audioBufferMs,
                int codec, String explicitDecoderName, boolean opus) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.codec = codec;
        this.surface = surface;
        this.explicitDecoderName = explicitDecoderName;
        audio = rate == 0 ? null : StreamAudio.open(rate, audioBufferMs, opus);
    }

    static String findHevcDecoder(int width, int height, int fps) {
        return findHardwareDecoder(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height, fps);
    }

    static String findAv1Decoder(int width, int height, int fps) {
        if (Build.VERSION.SDK_INT < 29) return null;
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

    void markPacketLoss() {
        needKey = true;
        dropped.incrementAndGet();
    }

    void video(byte[] packet, int length) throws IOException {
        synchronized (videoLock) {
            if (closed) return;
            videoLocked(packet, length);
        }
    }

    private void videoLocked(byte[] packet, int length) throws IOException {
        if (renderFailure != null) throw new IOException("映像デコーダーが停止しました", renderFailure);
        if (length < 2) throw new IOException("不正な映像フレームです");

        boolean key;
        if (codec == CODEC_AV1) {
            key = isAv1KeyFrame(packet, length);
            if (needKey && !key) { dropped.incrementAndGet(); return; }
            if (decoder == null) startDecoder(null, null, null);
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
                if (decoder == null && (hevc ? type >= 32 && type <= 34 : type == 7 || type == 8)) {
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
            if (needKey && !key) { dropped.incrementAndGet(); return; }
            if (decoder == null) {
                if (sps == null || pps == null || (hevc && vps == null)) { dropped.incrementAndGet(); return; }
                startDecoder(vps, sps, pps);
            }
        }

        int index = decoder.dequeueInputBuffer(15_000);
        if (index < 0) {
            dropped.incrementAndGet();
            needKey = true;
            return;
        }
        ByteBuffer buffer = decoder.getInputBuffer(index);
        if (buffer == null || buffer.capacity() < length) throw new IOException("映像フレームがデコーダーの上限を超えました");
        buffer.clear();
        buffer.put(packet, 0, length);
        long timestamp = Math.max(lastTime + 1, SystemClock.elapsedRealtimeNanos() / 1_000);
        lastTime = timestamp;
        decoder.queueInputBuffer(index, 0, length, timestamp, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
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
        String mime = codec == CODEC_AV1 ? MediaFormat.MIMETYPE_VIDEO_AV1
                : codec == CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
        var format = MediaFormat.createVideoFormat(mime, width, height);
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
        if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        return format;
    }

    private MediaCodec createDecoder() throws IOException {
        if (explicitDecoderName != null) return MediaCodec.createByCodecName(explicitDecoderName);
        String mime = codec == CODEC_AV1 ? MediaFormat.MIMETYPE_VIDEO_AV1
                : codec == CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
        return MediaCodec.createDecoderByType(mime);
    }

    private void startDecoder(byte[] vps, byte[] sps, byte[] pps) throws IOException {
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
        if (Build.VERSION.SDK_INT >= 30) {
            try { surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE); }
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
                    decoder.releaseOutputBuffer(latest, false);
                    dropped.incrementAndGet();
                    latest = next;
                    timestamp = output.presentationTimeUs;
                }
                decodeUs.addAndGet(Math.max(0, SystemClock.elapsedRealtimeNanos() / 1_000 - timestamp));
                decoder.releaseOutputBuffer(latest, true);
                frames.incrementAndGet();
            }
        } catch (RuntimeException error) {
            renderFailure = error;
        }
    }

    void audio(byte[] packet, int length, float volume) throws IOException {
        if (audio != null) audio.enqueue(packet, length, volume);
    }

    String[] stats(long elapsed, long bytes, long rtt, boolean udpActive, long fecRecovered) {
        long rendered = frames.getAndSet(0);
        long decodeTime = decodeUs.getAndSet(0);
        double fpsValue = rendered * 1000.0 / elapsed;
        String audioCodec = audio == null ? "" : (audio.isOpus() ? "Opus" : "PCM");
        String audioStat = audio == null ? ""
                : String.format(Locale.US, "   %s %dms(切%d)", audioCodec, audio.targetBufferMs(), audio.underrunCount() + audio.discardedCount());
        String codecLabel = codecName(codec);
        String transportLabel = udpActive ? (fecRecovered > 0 ? "UDP(FEC" + fecRecovered + ")" : "UDP") : "TCP";
        String full = String.format(Locale.US, "%.0f FPS   %.1f Mbps   RTT %s   デコード %.1f ms   欠落 %d%s   %s/%s",
                fpsValue, bytes * 0.008 / elapsed, rtt < 0 ? "–" : rtt + " ms",
                rendered == 0 ? 0 : decodeTime / (1000.0 * rendered), dropped.get(), audioStat, codecLabel, transportLabel);
        String compactAudio = audio == null ? "" : " · 切" + (audio.underrunCount() + audio.discardedCount());
        long dropTotal = dropped.get();
        String compactDrop = dropTotal > 0 ? " · 欠" + dropTotal : "";
        String compact = String.format(Locale.US, "%.0f FPS · %s · 復%.1fms%s%s · %s/%s",
                fpsValue, rtt < 0 ? "–" : rtt + "ms",
                rendered == 0 ? 0 : decodeTime / (1000.0 * rendered), compactDrop, compactAudio, codecLabel, udpActive ? "UDP" : "TCP");
        return new String[] {full, compact};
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
        synchronized (videoLock) {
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
    }
}
