package io.pocketfit.remote;

import android.net.Network;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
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
    private static final int REPLAY_WINDOW = 512;
    private static final long PRIMARY_CLIENT_FLAG = 0x8000_0000_0000_0000L;
    private static final long SECONDARY_CLIENT_FLAG = 0xC000_0000_0000_0000L;
    private static final long DUAL_ACTIVE_WINDOW_MS = 4_000;
    private static final int VIDEO_HEADER_BYTES = 15;
    private static final int AUDIO_HEADER_BYTES = 5;
    private static final int RECV_BUFFER_BYTES = 1024 * 1024;
    private static final long HELLO_BURST_INTERVAL_MS = 50;
    private static final int KIND_HELLO = 1;
    private static final int KIND_AUDIO = 2;
    private static final int KIND_VIDEO_DATA = 3;
    private static final int KIND_VIDEO_FEC = 4;
    private static final int KIND_INPUT = 5;
    private static final int KIND_PROBE = 6;
    private static final int MAX_FREE_VIDEO_BUFFERS = 4;
    private static final int MAX_FREE_VIDEO_BYTES = 2 * 1024 * 1024;
    private static final long MAX_REORDER_GRACE_MS = 50;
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

    private final Network primaryNetwork;
    private final InetAddress hostAddress;
    private final Config config;
    // Adaptive jitter buffer: the reorder grace follows measured packet jitter.
    // Longer grace tolerates late/out-of-order packets; shorter grace lowers latency.
    private static final long ADJUST_INTERVAL_MS = 2000;
    private volatile long reorderGraceMs;
    private record RttSample(long at, long ms) {}
    private volatile RttSample internetRtt;
    private volatile int currentFps;
    void noteInternetRtt(long now, long rtt) { internetRtt = new RttSample(now, rtt); }
    void noteFps(int fps) { currentFps = fps; }
    private long lastVideoArrivalMs = -1;
    private long prevGapMs = -1;
    private double jitterEwmaMs;
    private long lastAdjustMs;
    private final int unitsPerPicture;
    private final SecretKeySpec secretKey;
    private final StreamMedia media;
    private final Supplier<Float> volumeSupplier;
    private final Runnable onPacketLoss;
    private final BiConsumer<Long, int[]> onRetransmitRequest;
    private final Consumer<IOException> onFatalError;
    private final AtomicLong receivedBytes = new AtomicLong();
    private final AtomicLong receivedFrames = new AtomicLong();
    private final AtomicLong fecRecovered = new AtomicLong();
    private final AtomicLong lostFrames = new AtomicLong();
    private final AtomicLong primaryWins = new AtomicLong();
    private final AtomicLong secondaryWins = new AtomicLong();
    private final Object frameLock = new Object();
    private final boolean traceWifi = Log.isLoggable(StreamStats.WIFI_DIAGNOSTICS, Log.DEBUG);
    private volatile Consumer<ProbePacket> probeListener;

    // Pre-flight probe packet: step(1B) + seq(4B), padded to video-like size.
    record ProbePacket(int step, int seq, long arrivedAtMs) { }

    void setProbeListener(Consumer<ProbePacket> listener) {
        probeListener = listener;
    }
    private long lastTracedLateFrame = -1;
    private long lastReportedFecRecovered;
    private final long[] seenHostCounters = new long[REPLAY_WINDOW];
    private final TreeMap<Long, VideoFrame> activeFrames = new TreeMap<>();
    private final ArrayDeque<byte[]> freeVideoBuffers = new ArrayDeque<>();
    private int freeVideoBytes;
    private volatile DatagramSocket socket;
    private volatile DatagramSocket secondarySocket;
    private volatile boolean closed;
    private volatile boolean secondaryClosed;
    private volatile boolean active;
    private volatile long lastPrimaryPacketMs;
    private volatile long lastSecondaryPacketMs;
    private Thread thread;
    private Thread secondaryThread;
    private final AtomicLong clientCounter = new AtomicLong();
    private long secondaryClientCounter;
    private long maxHostCounter;
    private long lastDeliveredFrameId = 0;

    UdpMediaReceiver(Network primaryNetwork, String hostIp, Config config, int fps, boolean subframes, int reorderGraceMs, StreamMedia media,
                     Supplier<Float> volumeSupplier, Runnable onPacketLoss,
                     Consumer<IOException> onFatalError, BiConsumer<Long, int[]> onRetransmitRequest) throws IOException {
        this.primaryNetwork = primaryNetwork;
        this.hostAddress = InetAddress.getByName(hostIp);
        this.config = config;
        currentFps = fps;
        this.reorderGraceMs = reorderGraceMs == -1
                ? Math.max(MIN_REORDER_GRACE_MS, Math.min(MAX_REORDER_GRACE_MS, 600L / Math.max(1, fps)))
                : reorderGraceMs;
        // Keep the queue limits in pictures when one picture can occupy several FEC units.
        unitsPerPicture = subframes ? H264Subframes.MAX_PARTS : 1;
        this.secretKey = new SecretKeySpec(config.key(), "AES");
        this.media = media;
        this.volumeSupplier = volumeSupplier;
        this.onPacketLoss = onPacketLoss;
        this.onFatalError = onFatalError;
        this.onRetransmitRequest = onRetransmitRequest;
        this.lastAdjustMs = SystemClock.elapsedRealtime();
    }

    void start() {
        thread = new Thread(this::run, "PocketFit UDP media");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.start();
    }

    boolean isActive() { return active; }
    boolean isDualActive(boolean fecSplit) {
        long now = SystemClock.elapsedRealtime();
        long lastAlt = lastSecondaryPacketMs;
        long lastPrimary = lastPrimaryPacketMs;
        return lastAlt > 0 && now - lastAlt <= DUAL_ACTIVE_WINDOW_MS
                && (!fecSplit || (lastPrimary > 0 && now - lastPrimary <= DUAL_ACTIVE_WINDOW_MS));
    }
    long drainBytes() { return receivedBytes.getAndSet(0); }
    long drainFrames() { return receivedFrames.getAndSet(0); }
    long fecRecoveredCount() { return fecRecovered.get(); }
    long drainLostFrames() { return lostFrames.getAndSet(0); }
    long reorderGraceMs() { return reorderGraceMs; }
    long primaryWinCount() { return primaryWins.get(); }
    long secondaryWinCount() { return secondaryWins.get(); }

    void attachSecondary(Network network, InetAddress altHost) {
        if (closed || network == null || altHost == null) return;
        detachSecondary();
        secondaryClosed = false;
        secondaryThread = new Thread(() -> runPath(network, altHost, true), "PocketFit UDP alt");
        secondaryThread.setPriority(Thread.MAX_PRIORITY - 1);
        secondaryThread.start();
    }

    void detachSecondary() {
        secondaryClosed = true;
        DatagramSocket s = secondarySocket;
        if (s != null) s.close();
        Thread t = secondaryThread;
        secondaryThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(200); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
    }

    private void run() {
        runPath(primaryNetwork, hostAddress, false);
    }

    private void runPath(Network boundNetwork, InetAddress targetHost, boolean secondary) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); }
        catch (SecurityException | IllegalArgumentException ignored) { }

        try (var udp = new DatagramSocket()) {
            if (secondary) {
                secondarySocket = udp;
                if (closed || secondaryClosed) return;
                boundNetwork.bindSocket(udp);
            } else {
                socket = udp;
                if (closed) return;
                if (boundNetwork != null) boundNetwork.bindSocket(udp);
            }
            udp.setReceiveBufferSize(RECV_BUFFER_BYTES);
            udp.setSoTimeout((int) reorderGraceMs);

            Cipher encryptCipher = Cipher.getInstance("AES/GCM/NoPadding");
            Cipher decryptCipher = Cipher.getInstance("AES/GCM/NoPadding");

            // Send initial hello burst to open NAT/firewall return path and notify host immediately.
            sendHello(udp, encryptCipher, targetHost, secondary);
            long nextHelloAt = SystemClock.elapsedRealtime() + HELLO_BURST_INTERVAL_MS;
            int burstRemaining = 2;

            byte[] recvBuf = new byte[2048];
            byte[] plainBuf = new byte[2048];
            byte[] nonce = newNonceBuffer();
            var packet = new DatagramPacket(recvBuf, recvBuf.length);
            boolean[] loggedSecondaryActive = { false };

            while (!closed && (!secondary || !secondaryClosed)) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextHelloAt) {
                    sendHello(udp, encryptCipher, targetHost, secondary);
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
                    if (!secondary) {
                        synchronized (frameLock) {
                            if (!activeFrames.isEmpty()) drainReadyFrames(SystemClock.elapsedRealtime());
                        }
                    }
                    continue;
                }

                if (!targetHost.equals(packet.getAddress())) continue;
                int packetLen = packet.getLength();
                if (packetLen < HEADER_BYTES + 1 + TAG_BYTES) continue;
                if (!matchesSessionId(recvBuf)) continue;

                long counter = readBe64(recvBuf, 8);
                if (counter <= 0) continue;

                // Fast-path dedupe BEFORE AES-GCM decrypt: if the other Wi-Fi path already delivered this shard, drop immediately.
                synchronized (frameLock) {
                    if (isCounterOldOrSeenLocked(counter)) {
                        if (secondary) noteSecondaryActive(SystemClock.elapsedRealtime(), targetHost, loggedSecondaryActive);
                        continue;
                    }
                }

                System.arraycopy(recvBuf, 8, nonce, 4, 8);
                int plainLen;
                try {
                    decryptCipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
                    decryptCipher.updateAAD(recvBuf, 0, HEADER_BYTES);
                    plainLen = decryptCipher.doFinal(recvBuf, HEADER_BYTES, packetLen - HEADER_BYTES, plainBuf, 0);
                } catch (Exception authError) {
                    continue;
                }

                long arrivedAt = SystemClock.elapsedRealtime();
                int kind = plainBuf[0] & 0xFF;
                synchronized (frameLock) {
                    if (isCounterOldOrSeenLocked(counter)) {
                        if (secondary) noteSecondaryActive(arrivedAt, targetHost, loggedSecondaryActive);
                        continue;
                    }
                    int slot = (int) (counter & (REPLAY_WINDOW - 1));
                    seenHostCounters[slot] = counter;
                    if (counter > maxHostCounter) maxHostCounter = counter;
                    if (!active) {
                        active = true;
                        Log.i(TAG, "UDP media stream active from " + targetHost.getHostAddress() + ":" + config.port());
                    }
                    if (secondary) {
                        secondaryWins.incrementAndGet();
                        noteSecondaryActive(arrivedAt, targetHost, loggedSecondaryActive);
                    } else {
                        lastPrimaryPacketMs = arrivedAt;
                        primaryWins.incrementAndGet();
                    }
                    receivedBytes.addAndGet(packetLen);

                    try {
                        if (kind == KIND_VIDEO_DATA || kind == KIND_VIDEO_FEC) {
                            handleVideo(kind, plainBuf, plainLen, arrivedAt);
                            noteVideoArrival(arrivedAt);
                        }
                    } catch (IOException mediaError) {
                        reportMediaError(mediaError);
                        break;
                    }
                }

                if (kind == KIND_AUDIO) {
                    try {
                        handleAudio(plainBuf, plainLen);
                    } catch (IOException mediaError) {
                        reportMediaError(mediaError);
                        break;
                    }
                }

                if (kind == KIND_PROBE && plainLen >= 6) {
                    Consumer<ProbePacket> listener = probeListener;
                    if (listener != null) {
                        int step = plainBuf[1] & 0xFF;
                        int seq = ((plainBuf[2] & 0xFF) << 24) | ((plainBuf[3] & 0xFF) << 16)
                                | ((plainBuf[4] & 0xFF) << 8) | (plainBuf[5] & 0xFF);
                        listener.accept(new ProbePacket(step, seq, arrivedAt));
                    }
                }
            }
        } catch (Exception error) {
            if (!closed && (!secondary || !secondaryClosed)) {
                Log.w(TAG, secondary ? "UDP secondary receiver stopped" : "UDP media receiver stopped", error);
            }
        } finally {
            if (secondary) secondarySocket = null;
            else socket = null;
        }
    }

    private void reportMediaError(IOException mediaError) {
        if (!closed) {
            Log.w(TAG, "UDP media pipeline failed", mediaError);
            if (onFatalError != null) onFatalError.accept(mediaError);
        }
    }

    private void noteSecondaryActive(long nowMs, InetAddress targetHost, boolean[] logged) {
        lastSecondaryPacketMs = nowMs;
        if (!logged[0]) {
            logged[0] = true;
            Log.i(TAG, "UDP dual-path hotspot active from " + targetHost.getHostAddress() + ":" + config.port());
        }
    }

    private boolean isCounterOldOrSeenLocked(long counter) {
        if (maxHostCounter > REPLAY_WINDOW && counter <= maxHostCounter - REPLAY_WINDOW) return true;
        int slot = (int) (counter & (REPLAY_WINDOW - 1));
        return seenHostCounters[slot] == counter;
    }

    private void sendHello(DatagramSocket udp, Cipher encryptCipher, InetAddress targetHost, boolean secondary) {
        try {
            long counter = secondary
                    ? (SECONDARY_CLIENT_FLAG | (++secondaryClientCounter))
                    : (PRIMARY_CLIENT_FLAG | clientCounter.incrementAndGet());
            byte[] out = new byte[HEADER_BYTES + 1 + TAG_BYTES];
            System.arraycopy(config.sessionId(), 0, out, 0, 8);
            writeBe64(out, 8, counter);

            byte[] nonce = newNonceBuffer();
            System.arraycopy(out, 8, nonce, 4, 8);

            encryptCipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            encryptCipher.updateAAD(out, 0, HEADER_BYTES);
            byte[] plain = { (byte) KIND_HELLO };
            encryptCipher.doFinal(plain, 0, 1, out, HEADER_BYTES);

            udp.send(new DatagramPacket(out, out.length, targetHost, config.port()));
        } catch (Exception error) {
            if (!closed && (!secondary || !secondaryClosed)) Log.w(TAG, "UDP hello send failed", error);
        }
    }

    // Send a Wire-framed input message over UDP (KindInput). Thread-safe: uses its
    // own Cipher and the atomic client counter, so it can be called from the UI
    // thread. Returns false when the UDP socket is not ready; the caller then
    // falls back to TCP. Only absolute pointer input is sent this way.
    boolean sendInput(byte[] wireFrame) {
        DatagramSocket udp = socket;
        if (udp == null || closed || wireFrame == null || wireFrame.length == 0) return false;
        try {
            long counter = PRIMARY_CLIENT_FLAG | clientCounter.incrementAndGet();
            byte[] out = new byte[HEADER_BYTES + 1 + wireFrame.length + TAG_BYTES];
            System.arraycopy(config.sessionId(), 0, out, 0, 8);
            writeBe64(out, 8, counter);
            byte[] nonce = newNonceBuffer();
            System.arraycopy(out, 8, nonce, 4, 8);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(out, 0, HEADER_BYTES);
            byte[] plain = new byte[1 + wireFrame.length];
            plain[0] = (byte) KIND_INPUT;
            System.arraycopy(wireFrame, 0, plain, 1, wireFrame.length);
            cipher.doFinal(plain, 0, plain.length, out, HEADER_BYTES);
            udp.send(new DatagramPacket(out, out.length, hostAddress, config.port()));
            return true;
        } catch (Exception error) {
            return false;
        }
    }

    private byte[] newNonceBuffer() {
        byte[] nonce = new byte[12];
        System.arraycopy(config.sessionId(), 0, nonce, 0, 4);
        return nonce;
    }

    private void handleAudio(byte[] plain, int plainLen) throws IOException {
        if (plainLen <= AUDIO_HEADER_BYTES) return;
        media.udpAudio((int) readBe32(plain, 1), plain, AUDIO_HEADER_BYTES,
                plainLen - AUDIO_HEADER_BYTES, volumeSupplier.get());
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

        int numGroups = (totalShards + fecGroupSize - 1) / fecGroupSize;
        if (kind == KIND_VIDEO_DATA) {
            if (index >= totalShards || payloadLen != shardLength(frameTotalLen, index)) return;
        } else if (index >= numGroups || payloadLen != SHARD_PAYLOAD_BYTES) {
            return;
        }

        VideoFrame frame = activeFrames.get(frameId);
        if (frame == null) {
            frame = new VideoFrame(frameId, totalShards, fecGroupSize, frameTotalLen, now, borrowVideoBuffer(frameTotalLen));
            activeFrames.put(frameId, frame);
        } else if (frame.totalShards != totalShards || frame.fecGroupSize != fecGroupSize || frame.totalLen != frameTotalLen) {
            return;
        }

        if (kind == KIND_VIDEO_DATA) {
            if (frame.putData(index, plain, VIDEO_HEADER_BYTES, payloadLen)) {
                tryRecoverGroup(frame, index % numGroups, numGroups);
            }
        } else {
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
            if (!frame.present[s]) {
                if (missing >= 0) return; // More than 1 missing shard in this interleaved group.
                missing = s;
            }
        }
        if (missing < 0) return;

        int expectedLen = shardLength(frame.totalLen, missing);
        int missingOffset = missing * SHARD_PAYLOAD_BYTES;
        System.arraycopy(parity, 0, frame.data, missingOffset, expectedLen);
        for (int s = groupIdx; s < frame.totalShards; s += numGroups) {
            if (s == missing) continue;
            int presentOffset = s * SHARD_PAYLOAD_BYTES;
            int limit = Math.min(expectedLen, shardLength(frame.totalLen, s));
            for (int i = 0; i < limit; i++) {
                frame.data[missingOffset + i] ^= frame.data[presentOffset + i];
            }
        }
        frame.present[missing] = true;
        frame.receivedShards++;
        fecRecovered.incrementAndGet();
    }

    // Adaptive jitter buffer: track video packet inter-arrival variation and move
    // the reorder grace toward it. Jitter is the EWMA of the absolute change in
    // consecutive inter-arrival gaps, so it captures variation regardless of rate.
    private void noteVideoArrival(long arrivedAt) {
        if (lastVideoArrivalMs >= 0) {
            long gap = arrivedAt - lastVideoArrivalMs;
            if (gap >= 0 && gap < 1000) {
                if (prevGapMs >= 0) {
                    double deviation = Math.abs(gap - prevGapMs);
                    jitterEwmaMs = jitterEwmaMs == 0 ? deviation : jitterEwmaMs * 0.875 + deviation * 0.125;
                }
                prevGapMs = gap;
            }
        }
        lastVideoArrivalMs = arrivedAt;
        if (arrivedAt - lastAdjustMs < ADJUST_INTERVAL_MS) return;
        lastAdjustMs = arrivedAt;
        long grace = reorderGraceMs;
        long next = grace;
        if (jitterEwmaMs > grace * 0.5) next = Math.min(MAX_REORDER_GRACE_MS, grace + 2);
        else if (jitterEwmaMs < grace * 0.15) next = Math.max(MIN_REORDER_GRACE_MS, grace - 2);
        if (next == grace) return;
        reorderGraceMs = next;
        try {
            DatagramSocket s = socket;
            if (s != null) s.setSoTimeout((int) next);
        } catch (SocketException ignored) {
        }
        if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS, arrivedAt + ",jitter_grace," + next + "," + (long) jitterEwmaMs);
    }

    private void drainReadyFrames(long now) throws IOException {
        while (!activeFrames.isEmpty()) {
            Map.Entry<Long, VideoFrame> firstEntry = activeFrames.firstEntry();
            if (firstEntry == null) break;
            VideoFrame first = firstEntry.getValue();
            if (first.isComplete()) {
                if (lastDeliveredFrameId > 0 && first.frameId > lastDeliveredFrameId + 1) {
                    // No shards arrived for one or more units. Allow reordering before requesting a keyframe.
                    if ((now - first.createdAtMs) < Math.min(FrameTiming.BUDGET_MS, reorderGraceMs) && activeFrames.size() <= 2 * unitsPerPicture) {
                        break;
                    }
                    if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                            now + ",whole_frame_gap," + (lastDeliveredFrameId + 1) + "," + (first.frameId - 1));
                    notifyPacketLoss(true);
                }
                activeFrames.pollFirstEntry();
                if (traceWifi) {
                    long recovered = fecRecovered.get();
                    if (recovered != lastReportedFecRecovered) {
                        Log.d(StreamStats.WIFI_DIAGNOSTICS, now + ",fec_total," + recovered);
                        lastReportedFecRecovered = recovered;
                    }
                }
                if (first.retransmitUntilMs != 0) media.noteRepairCompleted(first.extended);
                deliverFrame(first);
                continue;
            }
            // Wait briefly for slight Wi-Fi packet reordering before declaring packet loss.
            boolean hasNewer = activeFrames.size() > 1;
            boolean pastBudget = now - first.createdAtMs >= FrameTiming.BUDGET_MS;
            boolean expired = pastBudget || (hasNewer && ((now - first.createdAtMs) >= reorderGraceMs
                    || activeFrames.size() > 3 * unitsPerPicture));
            if (!expired) break;
            // Selective retransmission: instead of dropping an incomplete frame at once,
            // ask the host once for missing shards. The normal reorder
            // window never changes, including on frames with no repair.
            if (!pastBudget && activeFrames.size() <= 3 * unitsPerPicture && first.retransmitUntilMs == 0
                    && onRetransmitRequest != null) {
                int[] missing = first.repairRequest();
                if (missing.length > 0) {
                    long grace = reorderGraceMs;
                    long original = FrameTiming.repairDeadline(first.createdAtMs, now, grace);
                    RttSample rtt = internetRtt;
                    first.retransmitUntilMs = rtt == null || first.totalShards - first.receivedShards > 8
                            ? original : FrameTiming.internetRepairDeadline(first.createdAtMs, now, grace,
                                    currentFps, rtt.ms(), rtt.at());
                    first.extended = first.retransmitUntilMs > original;
                    media.noteRepairRequested(first.extended);
                    if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                            now + ",repair_request," + first.frameId + "," + missing.length + "," + first.retransmitUntilMs);
                    onRetransmitRequest.accept(first.frameId, missing);
                    break;
                }
            }
            if (first.retransmitUntilMs != 0 && now < first.retransmitUntilMs) break;
            if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS,
                    now + ",incomplete_frame," + first.frameId + "," + (first.totalShards - first.receivedShards));
            activeFrames.pollFirstEntry();
            recycleVideoBuffer(first.data);
            lastDeliveredFrameId = first.frameId;
            notifyPacketLoss(false);
        }
    }

    private void notifyPacketLoss(boolean wholeGap) {
        lostFrames.incrementAndGet();
        media.markPacketLoss(wholeGap);
        if (onPacketLoss != null) onPacketLoss.run();
    }

    private void deliverFrame(VideoFrame frame) throws IOException {
        lastDeliveredFrameId = frame.frameId;
        try {
            if (traceWifi) Log.d(StreamStats.WIFI_DIAGNOSTICS, SystemClock.elapsedRealtime()
                    + ",assembled," + frame.frameId + "," + frame.createdAtMs + "," + (frame.retransmitUntilMs != 0));
            if (media.video(frame.data, frame.totalLen, frame.frameId, frame.createdAtMs)) receivedFrames.incrementAndGet();
        } finally {
            // StreamMedia copies the bytes into its own queue or subframe buffer before returning.
            recycleVideoBuffer(frame.data);
        }
    }

    private byte[] borrowVideoBuffer(int length) {
        int capacity = Math.max(4096, Integer.highestOneBit(length - 1) << 1);
        byte[] best = null;
        for (byte[] buffer : freeVideoBuffers) {
            if (buffer.length < capacity) continue;
            if (best == null || buffer.length < best.length) best = buffer;
            if (buffer.length == capacity) break;
        }
        if (best == null) return new byte[capacity];
        freeVideoBuffers.remove(best);
        freeVideoBytes -= best.length;
        return best;
    }

    private void recycleVideoBuffer(byte[] buffer) {
        if (buffer.length > MAX_FREE_VIDEO_BYTES) return;
        while (freeVideoBuffers.size() >= MAX_FREE_VIDEO_BUFFERS
                || freeVideoBytes + buffer.length > MAX_FREE_VIDEO_BYTES) {
            freeVideoBytes -= freeVideoBuffers.removeFirst().length;
        }
        freeVideoBuffers.addLast(buffer);
        freeVideoBytes += buffer.length;
    }

    private static int shardLength(int totalLen, int index) {
        return Math.min(SHARD_PAYLOAD_BYTES, totalLen - index * SHARD_PAYLOAD_BYTES);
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
        final byte[] data;
        final boolean[] present;
        final byte[][] parity;
        int receivedShards;
        // Extended deadline while waiting for a selective retransmission (0 = not requested).
        long retransmitUntilMs;
        boolean extended;

        VideoFrame(long frameId, int totalShards, int fecGroupSize, int totalLen, long createdAtMs, byte[] data) {
            this.frameId = frameId;
            this.totalShards = totalShards;
            this.fecGroupSize = fecGroupSize;
            this.totalLen = totalLen;
            this.createdAtMs = createdAtMs;
            this.data = data;
            this.present = new boolean[totalShards];
            this.parity = new byte[(totalShards + fecGroupSize - 1) / fecGroupSize][];
        }

        boolean putData(int shardIdx, byte[] src, int off, int len) {
            if (present[shardIdx]) return false;
            System.arraycopy(src, off, data, shardIdx * SHARD_PAYLOAD_BYTES, len);
            present[shardIdx] = true;
            receivedShards++;
            return true;
        }

        boolean putParity(int groupIdx, byte[] src, int off, int len) {
            if (parity[groupIdx] != null) return false;
            parity[groupIdx] = Arrays.copyOfRange(src, off, off + len);
            return true;
        }

        boolean isComplete() {
            return receivedShards == totalShards;
        }

        int[] repairRequest() {
            if (receivedShards > 0) return missingShards(8);
            // With one XOR parity and two missing data shards, the short tail suffices.
            if (totalShards == 2 && parity.length == 1 && parity[0] != null) return new int[]{1};
            return new int[0];
        }

        // Missing data shard indices, up to maxCount. Used for selective retransmission.
        int[] missingShards(int maxCount) {
            int[] missing = new int[Math.min(maxCount, totalShards - receivedShards)];
            int n = 0;
            for (int i = 0; i < totalShards && n < missing.length; i++) {
                if (!present[i]) missing[n++] = i;
            }
            return n == missing.length ? missing : Arrays.copyOf(missing, n);
        }
    }

    @Override public void close() {
        closed = true;
        detachSecondary();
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
