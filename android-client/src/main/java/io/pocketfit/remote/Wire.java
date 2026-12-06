package io.pocketfit.remote;

import java.nio.ByteBuffer;

final class Wire {
    static final int HELLO = 1, READY = 2, ERROR = 3, VIDEO = 4, AUDIO = 5;
    static final int POINTER = 6, PING = 7, PONG = 8, GAMEPAD = 9;
    static final int CHALLENGE = 10, PROOF = 11, PAIRING_REQUIRED = 12, PAIRED = 13, KEYBOARD = 14;
    static final int NETWORK_FEEDBACK = 15, VIDEO_RATE = 16, RUMBLE = 17, KEYFRAME_REQUEST = 18;

    private Wire() { }

    static byte[] frame(int kind, byte[] payload) {
        return ByteBuffer.allocate(5 + payload.length).put((byte) kind).putInt(payload.length).put(payload).array();
    }
}
