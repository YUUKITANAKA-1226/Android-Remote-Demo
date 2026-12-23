package io.pocketfit.remote;

import java.nio.ByteBuffer;
import java.util.Locale;

final class Wire {
    static final int STREAM_PORT = 47990;
    static final String USB_LOOPBACK_HOST = "127.0.0.1";
    static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;

    static final int HELLO = 1, READY = 2, ERROR = 3, VIDEO = 4, AUDIO = 5;
    static final int POINTER = 6, PING = 7, PONG = 8, GAMEPAD = 9;
    static final int CHALLENGE = 10, PROOF = 11, PAIRING_REQUIRED = 12, PAIRED = 13, KEYBOARD = 14;
    static final int NETWORK_FEEDBACK = 15, VIDEO_RATE = 16, RUMBLE = 17, KEYFRAME_REQUEST = 18, HOTSPOT_CONFIG = 19;
    // インターネットモード（設計書 3.3）：遠隔接続時の PIN 認証とセッショントークン。
    static final int PIN_REQUIRED = 20, PIN_RESPONSE = 21, PIN_OK = 22, SESSION_TOKEN = 23;
    static final int PROBE_REQUEST = 24, PROBE_START = 25, PROBE_END = 26;
    static final int RETRANSMIT_REQUEST = 27;
    // VideoFormat: the host changed the video format mid-session (dynamic FPS
    // / dynamic resolution). Payload: width(2B BE) + height(2B BE) + fps(1B) +
    // bitrateMbps(2B BE). Sent before the new format's first keyframe.
    static final int VIDEO_FORMAT = 28;
    // Issue #48: response to an authenticated Wake-on-LAN relay request.
    static final int WAKE_RESULT = 29;
    // Local cursor state: visible(1B: 0/1) + x(2B BE: 0..65535) + y(2B BE: 0..65535).
    static final int CURSOR_STATE = 30;

    private Wire() { }

    static byte[] frame(int kind, byte[] payload) {
        return ByteBuffer.allocate(5 + payload.length).put((byte) kind).putInt(payload.length).put(payload).array();
    }

    static boolean validIp(String value) {
        if (value == null || !value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    static String normalizeFingerprint(String value) {
        return value == null ? "" : value.replaceAll("[\\s:]", "").toLowerCase(Locale.ROOT);
    }

    static byte[] hexBytes(String hex) {
        String clean = hex.replaceAll("\\s+", "");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }
}
