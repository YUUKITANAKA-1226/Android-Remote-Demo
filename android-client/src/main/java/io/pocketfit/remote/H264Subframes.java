package io.pocketfit.remote;

import java.util.Arrays;

final class H264Subframes {
    static final int MARKER = 0xff;
    private static final int HEADER_BYTES = 7;
    private static final int FIRST = 1;
    private static final int LAST = 2;
    static final int MAX_PARTS = 4;

    private byte[] buffer = new byte[128 * 1024];
    private int picture, nextPart, length;
    private boolean seenPicture, lost;

    byte[] buffer() { return buffer; }
    boolean lostPacket() { return lost; }

    boolean discardPartial() {
        boolean partial = nextPart != 0;
        nextPart = length = 0;
        return partial;
    }

    int append(byte[] packet, int size) {
        lost = false;
        if (size <= HEADER_BYTES) return drop();
        int flags = packet[1] & 0xff;
        int part = packet[2] & 0xff;
        int id = ((packet[3] & 0xff) << 24) | ((packet[4] & 0xff) << 16)
                | ((packet[5] & 0xff) << 8) | (packet[6] & 0xff);
        boolean first = (flags & FIRST) != 0, last = (flags & LAST) != 0;
        if ((flags & ~7) != 0 || first != (part == 0) || part >= MAX_PARTS || (!last && part == MAX_PARTS - 1))
            return drop();

        // Signed subtraction compares the 32-bit sequence across wraparound for nearby pictures.
        int delta = id - picture;
        if (seenPicture && (delta < 0 || (delta == 0 && (first || nextPart == 0)))) return 0;
        if (!seenPicture || delta > 0) {
            lost = discardPartial();
            seenPicture = true;
            picture = id;
            if (!first) return drop();
        }
        if (part != nextPart) return drop();
        int payload = size - HEADER_BYTES;
        int total = length + payload;
        if (total > Wire.MAX_FRAME_BYTES) return drop();
        if (total > buffer.length)
            buffer = Arrays.copyOf(buffer, Math.min(Wire.MAX_FRAME_BYTES, Math.max(total, buffer.length * 2)));
        System.arraycopy(packet, HEADER_BYTES, buffer, length, payload);
        if (last) {
            discardPartial();
            return total;
        }
        length = total;
        nextPart++;
        return 0;
    }

    private int drop() {
        discardPartial();
        lost = true;
        return 0;
    }
}
