package io.pocketfit.remote;

import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class UdpMediaReceiver implements AutoCloseable {
    private static final String TAG = "PocketFitUdp";
    private static final int SHARD_PAYLOAD_BYTES = 1280;
    private static final int HEADER_BYTES = 16; // 8B sessionId + 8B nonceCounter
    private static final int TAG_BYTES = 16;
    private static final int GCM_TAG_BITS = 128;
    private static final int REPLAY_WINDOW = 256;
    private static final int VIDEO_HEADER_BYTES = 15;
    private static final int AUDIO_HEADER_BYTES = 5;
    private static final int RECV_BUFFER_BYTES = 1024 * 1024;
    private static final long HELLO_BURST_INTERVAL_MS = 50;
    private static final int KIND_HELLO = 1;
    private static final int KIND_AUDIO = 2;
    private static final int KIND_VIDEO_DATA = 3;
    private static final int KIND_VIDEO_FEC = 4;
    private static final long MAX_REORDER_GRACE_MS = 18;
    private static final long MIN_REORDER_GRACE_MS = 5;
    private static final long KEEPALIVE_MS = 2_000;

    record Config(int port, byte[] sessionId, byte[] key) {
        static Config parse(String tokenValue) throws IOException {
            String[] parts = tokenValue.split(":");
            if (parts.length != 3) throw new IOException("UDP設定の形式が無効です");
            int port;
            try { port = Integer.parseInt(parts[0]); }
            catch (NumberFormatException error) { throw new IOException("UDPポートが無効です", error); }
            if (port < 1024 || port > 65535) throw new IOException("UDPポートが無効です");
            String hex = parts[1];
            if (hex.length() != 16 || !hex.matches("[0-9a-fA-F]{16}")) throw new IOException("UDPセッションIDが無効です");
            byte[] sid = Wire.hexBytes(hex);
            byte[] key;
            try {
                // Accept both URL-safe Base64 (v1.3.2+) and standard Base64 (v1.3.0-1.3.1).
                String stdBase64 = parts[2].replace('-', '+').replace('_', '/');
                key = Base64.decode(stdBase64, Base64.NO_WRAP);
            } catch (IllegalArgumentException error) {
                throw new IOException("UDP鍵の形式が無効です", error);
            }
            if (key.length != 32) throw new IOException("UDP鍵の長さが無効です");
            return new Config(port, sid, key);
        }
    }

    private final InetAddress hostAddress;
    private final Config config;
    private final long reorderGraceMs;
    private final SecretKeySpec secretKey;
    private final StreamMedia media;
    private final Supplier<Float> volumeSupplier;
    private final Runnable onPacketLoss;
    private final Consumer<IOException> onFatalError;
    private final AtomicLong receivedBytes = new AtomicLong();
    private final AtomicLong receivedFrames = new AtomicLong();
    private final AtomicLong fecRecovered = new AtomicLong();
    private final boolean traceWifi = Log.isLoggable(StreamStats.WIFI_DIAGNOSTICS, Log.DEBUG);
    private long lastTracedLateFrame = -1;
    private long lastReportedFecRecovered;
    private final long[] seenHostCounters = new long[REPLAY_WINDOW];
    private final TreeMap<Long, VideoFrame> activeFrames = new TreeMap<>();
    private final byte[] audioScratch = new byte[4096];
    private volatile DatagramSocket socket;
    private volatile boolean closed;
    private volatile boolean active;
    private Thread thread;
    private long clientCounter;
    private long maxHostCounter;
    private long lastAudioSeq = -1;
    private long lastDeliveredFrameId = 0;
    private byte[] assembledFrame = new byte[256 * 1024];

    UdpMediaReceiver(String hostIp, Config config, int fps, StreamMedia media,
                     Supplier<Float> volumeSupplier, Runnable onPacketLoss,
                     Consumer<IOException> onFatalError) throws IOException {
        this.hostAddress = InetAddress.getByName(hostIp);
        this.config = config;
        this.reorderGraceMs = Math.max(MIN_REORDER_GRACE_MS, Math.min(MAX_REORDER_GRACE_MS, 600L / Math.max(1, fps)));
        this.secretKey = new SecretKeySpec(config.key(), "AES");
        this.media = media;
        this.volumeSupplier = volumeSupplier;
        this.onPacketLoss = onPacketLoss;
        this.onFatalError = onFatalError;
    }

    void start() {
        thread = new Thread(this::run, "PocketFit UDP media");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    boolean isActive() { return active; }
    long drainBytes() { return receivedBytes.getAndSet(0); }
    long drainFrames() { return receivedFrames.getAndSet(0); }
    long fecRecoveredCount() { return fecRecovered.get(); }

    private void run() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); }
        catch (SecurityException | IllegalArgumentException ignored) { }

        try (var udp = new DatagramSocket()) {
            socket = udp;
            if (closed) return;
            udp.setReceiveBufferSize(RECV_BUFFER_BYTES);
            udp.setSoTimeout((int) reorderGraceMs);

            Cipher encryptCipher = Cipher.getInstance("AES/GCM/NoPadding");
            Cipher decryptCipher = Cipher.getInstance("AES/GCM/NoPadding");

            // Send initial hello burst to open NAT/firewall return path and notify host immediately.
            sendHello(udp, encryptCipher);
            long nextHelloAt = SystemClock.elapsedRealtime() + HELLO_BURST_INTERVAL_MS;
            int burstRemaining = 2;

            byte[] recvBuf = new byte[2048];
            byte[] plainBuf = new byte[2048];
            byte[] nonce = newNonceBuffer();
            var packet = new DatagramPacket(recvBuf, recvBuf.length);

            while (!closed) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextHelloAt) {
                    sendHello(udp, encryptCipher);
                    if (burstRemaining > 0) {
                        burstRemaining--;
                        nextHelloAt = now + HELLO_BURST_INTERVAL_MS;
                    } else {
                        nextHelloAt = now + KEEPALIVE_MS;
                    }
                }

                packet.setLength(recvBuf.length);
                try {
                    udp.receive(packet);
                } catch (SocketTimeoutException timeout) {
                    if (!activeFrames.isEmpty()) drainReadyFrames(SystemClock.elapsedRealtime());
                    continue;
                }

                if (!hostAddress.equals(packet.getAddress())) continue;
                int packetLen = packet.getLength();
                if (packetLen < HEADER_BYTES + 1 + TAG_BYTES) continue;
                if (!matchesSessionId(recvBuf)) continue;

                long counter = readBe64(recvBuf, 8);
                // Host counters must have MSB cleared (> 0) and pass sliding 256-packet replay window.
                if (counter <= 0) continue;
                if (maxHostCounter > REPLAY_WINDOW && counter <= maxHostCounter - REPLAY_WINDOW) continue;
                int slot = (int) (counter & (REPLAY_WINDOW - 1));
                if (seenHostCounters[slot] == counter) continue;

                System.arraycopy(recvBuf, 8, nonce, 4, 8);
                int plainLen;
                try {
                    decryptCipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                    decryptCipher.updateAAD(recvBuf, 0, HEADER_BYTES);
                    plainLen = decryptCipher.doFinal(recvBuf, HEADER_BYTES, packetLen - HEADER_BYTES, plainBuf, 0);
                } catch (Exception authError) {
                    continue;
                }

                seenHostCounters[slot] = counter;
                if (counter > maxHostCounter) maxHostCounter = counter;
                if (!active) {
                    active = true;
                    Log.i(TAG, "UDP media stream active from " + hostAddress.getHostAddress() + ":" + config.port());
                }
                receivedBytes.addAndGet(packetLen);

                int kind = plainBuf[0] & 0xFF;
                try {
                    if (kind == KIND_AUDIO) {
                        handleAudio(plainBuf, plainLen);
                    } else if (kind == KIND_VIDEO_DATA || kind == KIND_VIDEO_FEC) {
                        handleVideo(kind, plainBuf, plainLen, SystemClock.elapsedRealtime());
                    }
                } catch (IOException mediaError) {
                    if (!closed) {
                        Log.w(TAG, "UDP media pipeline failed", mediaError);
                        if (onFatalError != null) onFatalError.accept(mediaError);
                    }
                    break;
                }
            }
        } catch (Exception error) {
            if (!closed) Log.w(TAG, "UDP media receiver stopped", error);
        } finally {
            socket = null;
        }
    }

    private void sendHello(DatagramSocket udp, Cipher encryptCipher) {
        try {
            long counter = 0x8000_0000_0000_0000L | (++clientCounter);
            byte[] out = new byte[HEADER_BYTES + 1 + TAG_BYTES];
            System.arraycopy(config.sessionId(), 0, out, 0, 8);
            writeBe64(out, 8, counter);

            byte[] nonce = newNonceBuffer();
            System.arraycopy(out, 8, nonce, 4, 8);

            encryptCipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            encryptCipher.updateAAD(out, 0, HEADER_BYTES);
            byte[] plain = { (byte) KIND_HELLO };
            encryptCipher.doFinal(plain, 0, 1, out, HEADER_BYTES);

            udp.send(new DatagramPacket(out, out.length, hostAddress, config.port()));
        } catch (Exception error) {
            if (!closed) Log.w(TAG, "UDP hello send failed", error);
        }
    }

    private byte[] newNonceBuffer() {
        byte[] nonce = new byte[12];
        System.arraycopy(config.sessionId(), 0, nonce, 0, 4);
        return nonce;
    }

    private void handleAudio(byte[] plain, int plainLen) throws IOException {
        if (plainLen <= AUDIO_HEADER_BYTES) return;
        long seq = readBe32(plain, 1);
        if (lastAudioSeq >= 0 && seq <= lastAudioSeq && (lastAudioSeq - seq) < 0x8000_0000L) return;
        lastAudioSeq = seq;
        int audioLen = plainLen - AUDIO_HEADER_BYTES;
        if (audioLen > audioScratch.length) return;
        System.arraycopy(plain, AUDIO_HEADER_BYTES, audioScratch, 0, audioLen);
        media.audio(audioScratch, audioLen, volumeSupplier.get());
    }

    private void handleVideo(int kind, byte[] plain, int plainLen, long now) throws IOException {
        if (plainLen < VIDEO_HEADER_BYTES) return;
        long frameId = readBe32(plain, 1);
        int index = readBe16(plain, 5);
        int totalShards = readBe16(plain, 7);
        int fecGroupSize = readBe16(plain, 9);
        int frameTotalLen = (int) readBe32(plain, 11);
        int payloadLen = plainLen - VIDEO_HEADER_BYTES;

        if (totalShards <= 0 || fecGroupSize <= 0 || frameTotalLen <= 0 || frameTotalLen > Wire.MAX_FRAME_BYTES) return;
        int expectedShards = (frameTotalLen + SHARD_PAYLOAD_BYTES - 1) / SHARD_PAYLOAD_BYTES;
        if (totalShards != expectedShards) return;
        if (frameId <= lastDeliveredFrameId && (lastDeliveredFrameId - frameId) < 0x8000_0000L) {
            if (traceWifi && kind == KIND_VIDEO_DATA && frameId < lastDeliveredFrameId && frameId != lastTracedLateFrame) {
                Log.d(StreamStats.WIFI_DIAGNOSTICS, now + ",late_data," + frameId + "," + lastDeliveredFrameId);
                lastTracedLateFrame = frameId;
            }
            return;
        }

        VideoFrame frame = activeFrames.get(frameId);
        if (frame == null) {
            frame = new VideoFrame(frameId, totalShards, fecGroupSize, frameTotalLen, now);
            activeFrames.put(frameId, frame);
        } else if (frame.totalShards != totalShards || frame.fecGroupSize != fecGroupSize || frame.totalLen != frameTotalLen) {
            return;
        }

        int numGroups = (totalShards + fecGroupSize - 1) / fecGroupSize;
        if (kind == KIND_VIDEO_DATA) {
            if (index >= totalShards) return;
            int expectedLen = Math.min(SHARD_PAYLOAD_BYTES, frameTotalLen - index * SHARD_PAYLOAD_BYTES);
            if (payloadLen != expectedLen) return;
            if (frame.putData(index, plain, VIDEO_HEADER_BYTES, payloadLen)) {
                tryRecoverGroup(frame, index % numGroups, numGroups);
            }
        } else {
            if (index >= numGroups || payloadLen != SHARD_PAYLOAD_BYTES) return;
            if (frame.putParity(index, plain, VIDEO_HEADER_BYTES, payloadLen)) {
                tryRecoverGroup(frame, index, numGroups);
            }
        }

        drainReadyFrames(now);
    }

    private void tryRecoverGroup(VideoFrame frame, int groupIdx, int numGroups) {
        byte[] parity = frame.parity[groupIdx];
        if (parity == null) return;
        int missing = -1;
        for (int s = groupIdx; s < frame.totalShards; s += numGroups) {
            if (frame.shards[s] == null) {
                if (missing >= 0) return; // More than 1 missing shard in this interleaved group.
                missing = s;
            }
        }
        if (missing < 0) return;

        int expectedLen = Math.min(SHARD_PAYLOAD_BYTES, frame.totalLen - missing * SHARD_PAYLOAD_BYTES);
        byte[] recovered = Arrays.copyOf(parity, expectedLen);
        for (int s = groupIdx; s < frame.totalShards; s += numGroups) {
            if (s == missing) continue;
            byte[] present = frame.shards[s];
            int limit = Math.min(expectedLen, present.length);
            for (int i = 0; i < limit; i++) {
                recovered[i] ^= present[i];
            }
        }
        frame.shards[missing] = recovered;
        frame.receivedShards++;
        fecRecovered.incrementAndGet();
    }

    private void drainReadyFrames(long now) throws IOException {
        while (!activeFrames.isEmpty()) {
            Map.Entry<Long, VideoFrame> firstEntry = activeFrames.firstEntry();
            if (firstEntry == null) break;
            VideoFrame first = firstEntry.getValue();
            if (first.isComplete()) {
                if (lastDeliveredFrameId > 0 && first.frameId > lastDeliveredFrameId + 1) {
                    // One or more whole frames were completely lost (zero shards arrived).
                    // Wait briefly in case an earlier frame is still in flight; otherwise mark loss so we wait for a clean keyframe.
                    if ((now - first.createdAtMs) < reorderGraceMs && activeFrames.size() <= 2) {
                        break;
                    }
                    if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                            now + ",whole_frame_gap," + (lastDeliveredFrameId + 1) + "," + (first.frameId - 1));
                    notifyPacketLoss();
                }
                activeFrames.pollFirstEntry();
                if (traceWifi) {
                    long recovered = fecRecovered.get();
                    if (recovered != lastReportedFecRecovered) {
                        Log.d(StreamStats.WIFI_DIAGNOSTICS, now + ",fec_total," + recovered);
                        lastReportedFecRecovered = recovered;
                    }
                }
                deliverFrame(first);
                continue;
            }
            // Wait briefly for slight Wi-Fi packet reordering before declaring packet loss.
            boolean hasNewer = activeFrames.size() > 1;
            boolean expired = hasNewer && ((now - first.createdAtMs) >= reorderGraceMs || activeFrames.size() > 3);
            if (!expired) break;
            if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                    now + ",incomplete_frame," + first.frameId + "," + (first.totalShards - first.receivedShards));
            activeFrames.pollFirstEntry();
            lastDeliveredFrameId = first.frameId;
            notifyPacketLoss();
        }
    }

    private void notifyPacketLoss() {
        media.markPacketLoss();
        if (onPacketLoss != null) onPacketLoss.run();
    }

    private void deliverFrame(VideoFrame frame) throws IOException {
        if (assembledFrame.length < frame.totalLen) {
            assembledFrame = new byte[Math.min(Wire.MAX_FRAME_BYTES, Math.max(frame.totalLen, assembledFrame.length * 2))];
        }
        for (int s = 0; s < frame.totalShards; s++) {
            byte[] shard = frame.shards[s];
            System.arraycopy(shard, 0, assembledFrame, s * SHARD_PAYLOAD_BYTES, shard.length);
        }
        lastDeliveredFrameId = frame.frameId;
        receivedFrames.incrementAndGet();
        media.video(assembledFrame, frame.totalLen);
    }

    private boolean matchesSessionId(byte[] buf) {
        byte[] sid = config.sessionId();
        for (int i = 0; i < 8; i++) {
            if (buf[i] != sid[i]) return false;
        }
        return true;
    }

    private static int readBe16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static long readBe32(byte[] buf, int off) {
        return ((buf[off] & 0xFFL) << 24)
                | ((buf[off + 1] & 0xFFL) << 16)
                | ((buf[off + 2] & 0xFFL) << 8)
                | (buf[off + 3] & 0xFFL);
    }

    private static long readBe64(byte[] buf, int off) {
        long value = 0;
        for (int i = 0; i < 8; i++) value = (value << 8) | (buf[off + i] & 0xFFL);
        return value;
    }

    private static void writeBe64(byte[] buf, int off, long value) {
        for (int i = 7; i >= 0; i--) {
            buf[off + i] = (byte) (value & 0xFF);
            value >>>= 8;
        }
    }

    private static final class VideoFrame {
        final long frameId;
        final int totalShards;
        final int fecGroupSize;
        final int totalLen;
        final long createdAtMs;
        final byte[][] shards;
        final byte[][] parity;
        int receivedShards;

        VideoFrame(long frameId, int totalShards, int fecGroupSize, int totalLen, long createdAtMs) {
            this.frameId = frameId;
            this.totalShards = totalShards;
            this.fecGroupSize = fecGroupSize;
            this.totalLen = totalLen;
            this.createdAtMs = createdAtMs;
            this.shards = new byte[totalShards][];
            this.parity = new byte[(totalShards + fecGroupSize - 1) / fecGroupSize][];
        }

        boolean putData(int shardIdx, byte[] src, int off, int len) {
            if (!putSlot(shards, shardIdx, src, off, len)) return false;
            receivedShards++;
            return true;
        }

        boolean putParity(int groupIdx, byte[] src, int off, int len) {
            return putSlot(parity, groupIdx, src, off, len);
        }

        private static boolean putSlot(byte[][] slots, int idx, byte[] src, int off, int len) {
            if (slots[idx] != null) return false;
            byte[] copy = new byte[len];
            System.arraycopy(src, off, copy, 0, len);
            slots[idx] = copy;
            return true;
        }

        boolean isComplete() {
            return receivedShards == totalShards;
        }
    }

    @Override public void close() {
        closed = true;
        DatagramSocket s = socket;
        if (s != null) s.close();
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try { t.join(200); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
    }
}
