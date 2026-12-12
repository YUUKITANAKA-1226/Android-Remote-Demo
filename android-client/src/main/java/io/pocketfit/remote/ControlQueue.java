package io.pocketfit.remote;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

// The transport locks this queue while checking readiness, enqueuing, or waiting for input.
final class ControlQueue {
    private static final int MAX_URGENT_EVENTS = 64;
    private record Queued(byte[] frame, long queuedNs) {}
    private long count, totalNs, maxNs;
    private final ArrayDeque<Queued> urgent = new ArrayDeque<>();
    private byte[] pendingGamepad;
    private long pendingGamepadNs, polledGamepadNs;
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
            pendingGamepadNs = System.nanoTime();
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
        if (!urgent.isEmpty()) {
            Queued item = urgent.removeFirst();
            long wait = System.nanoTime() - item.queuedNs();
            count++;
            totalNs += wait;
            maxNs = Math.max(maxNs, wait);
            if (item.frame()[0] == Wire.GAMEPAD) polledGamepadNs = item.queuedNs();
            return item.frame();
        }
        if (pendingMove) return takeMove();
        if (pendingGamepad == null) return null;
        byte[] frame = Wire.frame(Wire.GAMEPAD, pendingGamepad);
        polledGamepadNs = pendingGamepadNs;
        pendingGamepad = null;
        return frame;
    }

    // Read under the transport lock immediately after polling a GAMEPAD.
    long polledGamepadNs() { return polledGamepadNs; }

    private void addUrgent(byte[] frame) {
        if (urgent.size() >= MAX_URGENT_EVENTS) urgent.pollFirst();
        urgent.addLast(new Queued(frame, System.nanoTime()));
    }

    synchronized String waitSummary() {
        return "urgent reports=" + count + " queueUs(avg/max)="
                + totalNs / Math.max(1, count) / 1000 + "/" + maxNs / 1000;
    }

    private byte[] takeMove() {
        byte[] frame = pointerFrame(2, heldButtons, dx, dy, wheel);
        dx = dy = wheel = 0;
        pendingMove = false;
        return frame;
    }

    static byte[] pointerFrame(int mode, int buttons, int x, int y, int wheel) {
        byte[] payload = ByteBuffer.allocate(8).put((byte) mode).put((byte) buttons)
                .putShort((short) x).putShort((short) y).putShort((short) wheel).array();
        return Wire.frame(Wire.POINTER, payload);
    }

    private static int clampShort(int value) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }
}
