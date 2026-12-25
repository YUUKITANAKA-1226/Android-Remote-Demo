package io.pocketfit.remote;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

public final class UdpTailResendCheck {
    private static final int SHARD_PAYLOAD_BYTES = 1280;
    private static final int VIDEO_HEADER_BYTES = 15;
    private static final byte KIND_VIDEO_DATA = 3;
    private static final byte KIND_VIDEO_FEC = 4;

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static byte[] pattern(int len, int seed) {
        byte[] out = new byte[len];
        new Random(seed).nextBytes(out);
        return out;
    }

    private static byte[] makeDataPacket(long frameId, int index, int totalShards, int fecGroupSize, byte[] frame) {
        int off = index * SHARD_PAYLOAD_BYTES;
        int len = Math.min(SHARD_PAYLOAD_BYTES, frame.length - off);
        byte[] pkt = new byte[VIDEO_HEADER_BYTES + len];
        ByteBuffer bb = ByteBuffer.wrap(pkt);
        bb.put(KIND_VIDEO_DATA);
        bb.putInt((int) frameId);
        bb.putShort((short) index);
        bb.putShort((short) totalShards);
        bb.putShort((short) fecGroupSize);
        bb.putInt(frame.length);
        System.arraycopy(frame, off, pkt, VIDEO_HEADER_BYTES, len);
        return pkt;
    }

    private static byte[] makeParityPacket(long frameId, int groupIdx, int totalShards, int fecGroupSize, byte[] frame) {
        int numGroups = (totalShards + fecGroupSize - 1) / fecGroupSize;
        byte[] pkt = new byte[VIDEO_HEADER_BYTES + SHARD_PAYLOAD_BYTES];
        ByteBuffer bb = ByteBuffer.wrap(pkt);
        bb.put(KIND_VIDEO_FEC);
        bb.putInt((int) frameId);
        bb.putShort((short) groupIdx);
        bb.putShort((short) totalShards);
        bb.putShort((short) fecGroupSize);
        bb.putInt(frame.length);
        for (int s = groupIdx; s < totalShards; s += numGroups) {
            int off = s * SHARD_PAYLOAD_BYTES;
            int len = Math.min(SHARD_PAYLOAD_BYTES, frame.length - off);
            for (int i = 0; i < len; i++) {
                pkt[VIDEO_HEADER_BYTES + i] ^= frame[off + i];
            }
        }
        return pkt;
    }

    private static final class Harness {
        final UdpMediaReceiver receiver;
        final Method handleVideo;
        final Method drainReadyFrames;
        final List<byte[]> delivered = new ArrayList<>();
        final List<Long> deliveredIds = new ArrayList<>();
        final List<String> requests = new ArrayList<>();
        int losses;

        Harness() throws Exception {
            UdpMediaReceiver.Config cfg = new UdpMediaReceiver.Config(47990, new byte[8], new byte[32]);
            StreamMedia media = new StreamMedia((data, len, frameId, firstMs) -> {
                delivered.add(Arrays.copyOf(data, len));
                deliveredIds.add(frameId);
            });
            receiver = new UdpMediaReceiver(null, "127.0.0.1", cfg, 60, true, 10, media,
                    () -> 1.0f, () -> losses++, err -> { throw new AssertionError(err); },
                    (fid, shards) -> requests.add(fid + ":" + Arrays.toString(shards)));
            handleVideo = UdpMediaReceiver.class.getDeclaredMethod("handleVideo", int.class, byte[].class, int.class, long.class);
            handleVideo.setAccessible(true);
            drainReadyFrames = UdpMediaReceiver.class.getDeclaredMethod("drainReadyFrames", long.class);
            drainReadyFrames.setAccessible(true);
        }

        void feed(byte[] pkt, long nowMs) throws Exception {
            handleVideo.invoke(receiver, pkt[0] & 0xff, pkt, pkt.length, nowMs);
        }

        void drain(long nowMs) throws Exception {
            drainReadyFrames.invoke(receiver, nowMs);
        }
    }

    private static void sendCompleteSingleShard(Harness h, long frameId, byte[] frame, long nowMs) throws Exception {
        h.feed(makeDataPacket(frameId, 0, 1, 8, frame), nowMs);
    }

    public static void main(String[] args) throws Exception {
        // 1) Resend succeeds for short/full tail lengths (1, 37, 1280):
        //    2 data shards dropped, only XOR parity arrives -> requests index [1] -> recovers full frame.
        for (int tailLen : new int[] {1, 37, SHARD_PAYLOAD_BYTES}) {
            Harness h = new Harness();
            byte[] f1 = pattern(SHARD_PAYLOAD_BYTES + tailLen, 100 + tailLen);
            byte[] f2 = pattern(300, 200 + tailLen);
            h.feed(makeParityPacket(1, 0, 2, 8, f1), 1000);
            sendCompleteSingleShard(h, 2, f2, 1001);
            check(h.requests.isEmpty() && h.delivered.isEmpty(), "should wait reorder grace first");

            // After reorderGraceMs (10 ms), requests only tail shard [1].
            h.drain(1010);
            check(h.requests.size() == 1 && h.requests.get(0).equals("1:[1]"),
                    "expected single tail request 1:[1], got " + h.requests);
            check(h.delivered.isEmpty() && h.losses == 0, "should hold until resend arrives");

            // Resent shard 1 arrives within deadline -> XOR recovers shard 0, both f1 and f2 delivered.
            h.feed(makeDataPacket(1, 1, 2, 8, f1), 1015);
            check(h.deliveredIds.equals(List.of(1L, 2L)), "expected frames 1 and 2 delivered, got " + h.deliveredIds);
            check(Arrays.equals(h.delivered.get(0), f1), "recovered bytes mismatch for tailLen=" + tailLen);
            check(Arrays.equals(h.delivered.get(1), f2), "following frame bytes mismatch");
            check(h.losses == 0 && h.requests.size() == 1, "unexpected loss or duplicate request");

            // Duplicate resend after delivery is ignored cleanly.
            h.feed(makeDataPacket(1, 1, 2, 8, f1), 1016);
            check(h.delivered.size() == 2 && h.losses == 0, "duplicate resend should be ignored");
        }

        // 2) Resend lost or too late: single request limit, drops after deadline, releases following frame.
        {
            Harness h = new Harness();
            byte[] f1 = pattern(SHARD_PAYLOAD_BYTES + 123, 301);
            byte[] f2 = pattern(250, 302);
            h.feed(makeParityPacket(1, 0, 2, 8, f1), 2000);
            sendCompleteSingleShard(h, 2, f2, 2001);
            h.drain(2010);
            check(h.requests.equals(List.of("1:[1]")), "expected 1:[1]");
            // Still before repairDeadline (2020): must not issue a second request.
            h.drain(2015);
            check(h.requests.size() == 1 && h.delivered.isEmpty(), "must not re-request");
            // At/past repairDeadline (2020): drops frame 1, notifies loss, delivers frame 2.
            h.drain(2020);
            check(h.losses == 1 && h.deliveredIds.equals(List.of(2L)), "should drop 1 and deliver 2");
            // Late resend after drop is ignored.
            h.feed(makeDataPacket(1, 1, 2, 8, f1), 2025);
            check(h.deliveredIds.equals(List.of(2L)) && h.losses == 1, "late resend must be ignored");
        }

        // 3) Original shard 0 arrives late:
        //    (a) Within reorder grace -> recovers immediately with 0 retransmit requests.
        {
            Harness h = new Harness();
            byte[] f1 = pattern(SHARD_PAYLOAD_BYTES + 400, 401);
            byte[] f2 = pattern(200, 402);
            h.feed(makeParityPacket(1, 0, 2, 8, f1), 3000);
            sendCompleteSingleShard(h, 2, f2, 3001);
            h.feed(makeDataPacket(1, 0, 2, 8, f1), 3004);
            check(h.requests.isEmpty() && h.losses == 0, "late original within grace should need no resend");
            check(h.deliveredIds.equals(List.of(1L, 2L)) && Arrays.equals(h.delivered.get(0), f1), "late original recovery mismatch");
        }
        //    (b) After request for [1] was sent, original shard 0 arrives first -> recovers, then resend [1] ignored.
        {
            Harness h = new Harness();
            byte[] f1 = pattern(SHARD_PAYLOAD_BYTES + 401, 403);
            byte[] f2 = pattern(200, 404);
            h.feed(makeParityPacket(1, 0, 2, 8, f1), 4000);
            sendCompleteSingleShard(h, 2, f2, 4001);
            h.drain(4010);
            check(h.requests.equals(List.of("1:[1]")), "expected 1:[1]");
            h.feed(makeDataPacket(1, 0, 2, 8, f1), 4013);
            check(h.deliveredIds.equals(List.of(1L, 2L)) && Arrays.equals(h.delivered.get(0), f1), "original 0 should recover via XOR");
            h.feed(makeDataPacket(1, 1, 2, 8, f1), 4016);
            check(h.deliveredIds.equals(List.of(1L, 2L)) && h.losses == 0, "subsequent resend 1 must be ignored");
        }

        // 4) Normal delivery, total loss, and >=3 data shards with parity-only must not issue extra requests.
        {
            Harness h = new Harness();
            byte[] f1 = pattern(SHARD_PAYLOAD_BYTES + 50, 501);
            h.feed(makeDataPacket(1, 0, 2, 8, f1), 5000);
            h.feed(makeDataPacket(1, 1, 2, 8, f1), 5000);
            check(h.deliveredIds.equals(List.of(1L)) && h.requests.isEmpty() && h.losses == 0, "normal delivery");

            // Frame 2 completely lost (no shards at all), frame 3 arrives -> whole-frame gap, no retransmit request.
            byte[] f3 = pattern(200, 503);
            sendCompleteSingleShard(h, 3, f3, 5005);
            h.drain(5020);
            check(h.requests.isEmpty() && h.losses == 1 && h.deliveredIds.equals(List.of(1L, 3L)), "total loss should not request");

            // Frame 4 has 3 data shards, only XOR parity arrives (0 data received) -> must NOT request.
            byte[] f4 = pattern(SHARD_PAYLOAD_BYTES * 2 + 50, 504);
            byte[] f5 = pattern(200, 505);
            h.feed(makeParityPacket(4, 0, 3, 8, f4), 5030);
            sendCompleteSingleShard(h, 5, f5, 5031);
            h.drain(5040);
            check(h.requests.isEmpty() && h.losses == 2 && h.deliveredIds.equals(List.of(1L, 3L, 5L)),
                    "3-shard parity-only must not request");
        }

        System.out.println("UDP tail-shard resend checks passed");
    }
}
