package io.pocketfit.remote;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

// The transport locks this queue while checking readiness, enqueuing, or waiting for input.
final class ControlQueue {
    private static final int MAX_URGENT_EVENTS = 64;
    private final ArrayDeque<byte[]> urgent = new ArrayDeque<>();
    private byte[] pendingGamepad;
    private int lastGamepadDigital = -1;
    private int dx, dy, wheel, heldButtons;
    private boolean pendingMove;

    void pointer(boolean move, int buttons, int x, int y, int wheel) {
        addUrgent(pointerFrame(move ? 1 : 0, buttons, x, y, wheel));
    }

    boolean relativePointer(int buttons, int x, int y, int scroll) {
        if (buttons != heldButtons) {
            if (pendingMove) addUrgent(takeMove());
            addUrgent(pointerFrame(2, buttons, clampShort(x), clampShort(y), clampShort(scroll)));
            heldButtons = buttons;
        } else if (x != 0 || y != 0 || scroll != 0) {
            dx = clampShort(dx + x);
            dy = clampShort(dy + y);
            wheel = clampShort(wheel + scroll);
            pendingMove = true;
        } else {
            return false;
        }
        return true;
    }

    void gamepad(byte[] report) {
        int digital = report.length >= 9
                ? (report[0] & 0xFF) | ((report[1] & 0xFF) << 8) | ((report[2] & 0xFF) << 16)
                        | triggerBands(report[7] & 0xFF, 24) | triggerBands(report[8] & 0xFF, 27)
                : (report.length >= 3
                        ? (report[0] & 0xFF) | ((report[1] & 0xFF) << 8) | ((report[2] & 0xFF) << 16)
                        : -1);
        if (digital != lastGamepadDigital) {
            // Preserve rapid button/D-pad/trigger transitions instead of coalescing them away.
            lastGamepadDigital = digital;
            pendingGamepad = null;
            addUrgent(Wire.frame(Wire.GAMEPAD, report));
        } else {
            pendingGamepad = report.clone();
        }
    }

    private static int triggerBands(int value, int shift) {
        int bits = 0;
        if (value > 0) bits |= 1;
        if (value >= 30) bits |= 2;
        if (value >= 128) bits |= 4;
        return bits << shift;
    }

    void keyboard(byte modifiers, byte[] windowsVks) {
        byte[] payload = new byte[7];
        payload[0] = (byte) (modifiers & 0x0F);
        if (windowsVks != null) {
            System.arraycopy(windowsVks, 0, payload, 1, Math.min(6, windowsVks.length));
        }
        addUrgent(Wire.frame(Wire.KEYBOARD, payload));
    }

    byte[] poll() {
        if (!urgent.isEmpty()) return urgent.pollFirst();
        if (pendingMove) return takeMove();
        if (pendingGamepad == null) return null;
        byte[] frame = Wire.frame(Wire.GAMEPAD, pendingGamepad);
        pendingGamepad = null;
        return frame;
    }

    private void addUrgent(byte[] frame) {
        if (urgent.size() >= MAX_URGENT_EVENTS) urgent.pollFirst();
        urgent.addLast(frame);
    }

    private byte[] takeMove() {
        byte[] frame = pointerFrame(2, heldButtons, dx, dy, wheel);
        dx = dy = wheel = 0;
        pendingMove = false;
        return frame;
    }

    private static byte[] pointerFrame(int mode, int buttons, int x, int y, int wheel) {
        byte[] payload = ByteBuffer.allocate(8).put((byte) mode).put((byte) buttons)
                .putShort((short) x).putShort((short) y).putShort((short) wheel).array();
        return Wire.frame(Wire.POINTER, payload);
    }

    private static int clampShort(int value) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }
}
