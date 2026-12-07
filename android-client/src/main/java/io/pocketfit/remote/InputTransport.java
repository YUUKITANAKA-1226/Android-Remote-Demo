package io.pocketfit.remote;

import android.os.SystemClock;

import java.util.Arrays;

final class InputTransport {
    static final byte[] EMPTY_KEYS = new byte[6];
    private static final long GAMEPAD_HEARTBEAT_MS = 200L;

    private final Object lock = new Object();
    private boolean rfcommMode;
    private RfcommClient rfcommClient;
    private StreamClient streamClient;
    private boolean preferStreamInput;
    private boolean lanInputAllowed;
    private final byte[] lastSentGamepad = HidService.NEUTRAL.clone();
    private long lastGamepadSendMs;
    private byte lastSentMouseButtons;
    private byte lastSentKeyMods;
    private final byte[] lastSentHidKeys = new byte[6];
    private final byte[] lastSentWinKeys = new byte[6];

    boolean setRfcommMode(boolean enabled) {
        synchronized (lock) {
            if (enabled == rfcommMode) return false;
            rfcommMode = enabled;
            return true;
        }
    }

    boolean hasRfcommClient() {
        synchronized (lock) { return rfcommClient != null; }
    }

    void setRfcommClient(RfcommClient client) {
        synchronized (lock) {
            rfcommClient = client;
            if (!lanInputAllowed && !preferStreamInput) resetCachesLocked();
        }
    }

    boolean hasStreamClient() {
        synchronized (lock) { return streamClient != null; }
    }

    void setStreamClient(StreamClient client, boolean prefer) {
        synchronized (lock) {
            streamClient = client;
            preferStreamInput = prefer;
            lanInputAllowed = false;
            resetCachesLocked();
        }
    }

    void allowLanInput(StreamClient client) {
        synchronized (lock) {
            if (streamClient == client && client.ready() && !preferStreamInput && !bluetoothReadyLocked()) {
                lanInputAllowed = true;
                resetCachesLocked();
            }
        }
    }

    boolean usingLanInput() {
        synchronized (lock) {
            var stream = activeStreamLocked();
            return stream != null && !stream.isUsb();
        }
    }

    void resetCaches() {
        synchronized (lock) { resetCachesLocked(); }
    }

    private void resetCachesLocked() {
        lastGamepadSendMs = 0;
        lastSentMouseButtons = 0;
        lastSentKeyMods = 0;
        Arrays.fill(lastSentHidKeys, (byte) 0);
        Arrays.fill(lastSentWinKeys, (byte) 0);
    }

    private StreamClient activeStreamLocked() {
        if (streamClient == null || !streamClient.ready()) return null;
        if (preferStreamInput) return streamClient;
        if (lanInputAllowed && bluetoothReadyLocked()) {
            releaseStream(streamClient);
            lanInputAllowed = false;
            resetCachesLocked();
        }
        return lanInputAllowed ? streamClient : null;
    }

    private boolean bluetoothReadyLocked() {
        var hid = HidService.current;
        return rfcommMode
                ? (rfcommClient != null && rfcommClient.ready())
                : (hid != null && hid.connected());
    }

    boolean linkReady() {
        synchronized (lock) { return activeStreamLocked() != null || bluetoothReadyLocked(); }
    }

    void sendGamepad(byte[] snapshot) {
        synchronized (lock) {
            var stream = activeStreamLocked();
            if (stream == null && !rfcommMode) {
                var hid = HidService.current;
                if (hid != null) hid.gamepad(snapshot);
                return;
            }
            if (stream == null && (rfcommClient == null || !rfcommClient.ready())) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastGamepadSendMs < GAMEPAD_HEARTBEAT_MS && Arrays.equals(snapshot, lastSentGamepad)) return;
            lastGamepadSendMs = now;
            System.arraycopy(snapshot, 0, lastSentGamepad, 0, snapshot.length);
            if (stream != null) stream.gamepad(snapshot);
            else rfcommClient.gamepad(snapshot);
        }
    }

    void sendMouse(byte buttons, int x, int y, int wheel) {
        synchronized (lock) {
            var stream = activeStreamLocked();
            if (stream == null && !rfcommMode) {
                var hid = HidService.current;
                if (hid != null) hid.mouse(buttons, x, y, wheel);
                return;
            }
            if (stream == null && (rfcommClient == null || !rfcommClient.ready())) return;
            if (buttons == lastSentMouseButtons && x == 0 && y == 0 && wheel == 0) return;
            lastSentMouseButtons = buttons;
            if (stream != null) stream.relativePointer(buttons, x, y, wheel);
            else rfcommClient.relativePointer(buttons, x, y, wheel);
        }
    }

    void sendKeyboard(byte modifiers, byte[] hidKeys, byte[] winKeys) {
        synchronized (lock) {
            var stream = activeStreamLocked();
            if (stream == null && !bluetoothReadyLocked()) return;
            boolean changed = modifiers != lastSentKeyMods
                    || !Arrays.equals(hidKeys, lastSentHidKeys)
                    || !Arrays.equals(winKeys, lastSentWinKeys);
            if (!changed) return;
            lastSentKeyMods = modifiers;
            System.arraycopy(hidKeys, 0, lastSentHidKeys, 0, 6);
            System.arraycopy(winKeys, 0, lastSentWinKeys, 0, 6);
            if (stream != null) stream.keyboard(modifiers, winKeys);
            else if (rfcommMode) rfcommClient.keyboard(modifiers, winKeys);
            else {
                var hid = HidService.current;
                if (hid != null) hid.keyboard(modifiers, hidKeys);
            }
        }
    }

    void releaseAll() {
        synchronized (lock) {
            var stream = activeStreamLocked();
            resetCachesLocked();
            if (stream != null) releaseStream(stream);
            if (rfcommMode) {
                if (rfcommClient != null) {
                    rfcommClient.gamepad(HidService.NEUTRAL);
                    rfcommClient.relativePointer(0, 0, 0, 0);
                    rfcommClient.keyboard((byte) 0, EMPTY_KEYS);
                }
            } else {
                var hid = HidService.current;
                if (hid != null) hid.release();
            }
        }
    }

    private static void releaseStream(StreamClient stream) {
        stream.gamepad(HidService.NEUTRAL);
        stream.relativePointer(0, 0, 0, 0);
        stream.keyboard((byte) 0, EMPTY_KEYS);
    }
}
