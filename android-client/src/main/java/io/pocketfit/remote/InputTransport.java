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
            resetCachesLocked();
        }
    }

    boolean hasStreamClient() {
        synchronized (lock) { return streamClient != null; }
    }

    void setStreamClient(StreamClient client, boolean prefer) {
        synchronized (lock) {
            streamClient = client;
            preferStreamInput = prefer;
            resetCachesLocked();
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
        boolean btReady = rfcommMode
                ? (rfcommClient != null && rfcommClient.ready())
                : (HidService.current != null && HidService.current.connected());
        return btReady ? null : streamClient;
    }

    boolean linkReady() {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (lock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream != null) return true;
        if (useRfcomm) return client != null && client.ready();
        return HidService.current != null && HidService.current.connected();
    }

    void sendGamepad(byte[] snapshot) {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (lock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream == null) {
            if (!useRfcomm) {
                if (HidService.current != null) HidService.current.gamepad(snapshot);
                return;
            }
            if (client == null || !client.ready()) return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (now - lastGamepadSendMs < GAMEPAD_HEARTBEAT_MS && Arrays.equals(snapshot, lastSentGamepad)) return;
            lastGamepadSendMs = now;
            System.arraycopy(snapshot, 0, lastSentGamepad, 0, snapshot.length);
        }
        if (stream != null) stream.gamepad(snapshot);
        else client.gamepad(snapshot);
    }

    void sendMouse(byte buttons, int x, int y, int wheel) {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (lock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream == null) {
            if (!useRfcomm) {
                if (HidService.current != null) HidService.current.mouse(buttons, x, y, wheel);
                return;
            }
            if (client == null || !client.ready()) return;
        }
        synchronized (lock) {
            if (buttons == lastSentMouseButtons && x == 0 && y == 0 && wheel == 0) return;
            lastSentMouseButtons = buttons;
        }
        if (stream != null) stream.relativePointer(buttons, x, y, wheel);
        else client.relativePointer(buttons, x, y, wheel);
    }

    void sendKeyboard(byte modifiers, byte[] hidKeys, byte[] winKeys) {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (lock) {
            boolean changed = modifiers != lastSentKeyMods
                    || !Arrays.equals(hidKeys, lastSentHidKeys)
                    || !Arrays.equals(winKeys, lastSentWinKeys);
            if (!changed) return;
            lastSentKeyMods = modifiers;
            System.arraycopy(hidKeys, 0, lastSentHidKeys, 0, 6);
            System.arraycopy(winKeys, 0, lastSentWinKeys, 0, 6);
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream != null) {
            stream.keyboard(modifiers, winKeys);
        } else if (useRfcomm) {
            if (client != null && client.ready()) client.keyboard(modifiers, winKeys);
        } else if (HidService.current != null) {
            HidService.current.keyboard(modifiers, hidKeys);
        }
    }

    void releaseAll() {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (lock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
            resetCachesLocked();
        }
        if (stream != null) {
            stream.gamepad(HidService.NEUTRAL);
            stream.relativePointer(0, 0, 0, 0);
            stream.keyboard((byte) 0, EMPTY_KEYS);
        }
        if (useRfcomm) {
            if (client != null) {
                client.gamepad(HidService.NEUTRAL);
                client.relativePointer(0, 0, 0, 0);
                client.keyboard((byte) 0, EMPTY_KEYS);
            }
        } else if (HidService.current != null) {
            HidService.current.release();
        }
    }
}
