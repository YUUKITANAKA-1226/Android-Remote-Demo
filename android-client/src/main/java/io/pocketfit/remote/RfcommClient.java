package io.pocketfit.remote;

import static io.pocketfit.remote.Wire.*;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.SystemClock;
import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BiConsumer;

final class RfcommClient implements AutoCloseable {
    enum State { CONNECTING, CONNECTED, DISCONNECTED }

    private static final UUID SERVICE = UUID.fromString("76513d1a-238f-4a30-a3fe-2c31619d285d");
    private final BluetoothDevice device;
    private final BiConsumer<State, String> status;
    private final BiConsumer<Integer, Integer> onRumble;
    private final ControlQueue controls = new ControlQueue();
    private volatile BluetoothSocket socket;
    private volatile boolean connected, closed, gamepadSupported, keyboardSupported;
    private boolean reportsGamepadReadiness;

    RfcommClient(BluetoothDevice device, BiConsumer<State, String> status, BiConsumer<Integer, Integer> onRumble) {
        this.device = device;
        this.status = status;
        this.onRumble = onRumble;
    }

    void start() { new Thread(this::connect, "PocketFit RFCOMM").start(); }
    boolean ready() { return connected && !closed; }

    String gamepadStateText() {
        if (!gamepadSupported) return " · Xbox パッド未準備";
        return reportsGamepadReadiness ? " · Xbox パッド使用可能" : " · Xbox パッド準備状態不明";
    }

    private void connect() {
        String message = "RFCOMM 切断済み";
        try {
            for (int version = 4; version >= 1 && !closed; version--) {
                if (connectSession(version)) break;
            }
        } catch (IOException | SecurityException error) {
            if (!closed) {
                Log.w("PocketFitRfcomm", "Connection closed: " + error.getMessage());
                message = "RFCOMM 切断 · PCホストの待ち受けを確認してください";
            }
        } finally {
            close();
            status.accept(State.DISCONNECTED, message);
        }
    }

    private boolean connectSession(int version) throws IOException {
        Thread sender = null;
        try (var peer = device.createRfcommSocketToServiceRecord(SERVICE)) {
            socket = peer;
            if (closed) return true;
            peer.connect();
            OutputStream output = peer.getOutputStream();
            var input = new DataInputStream(peer.getInputStream());
            String helloStr = "PFR-RFCOMM" + version;
            output.write(frame(HELLO, helloStr.getBytes(StandardCharsets.US_ASCII)));
            output.flush();
            byte[] reply;
            try {
                reply = read(input, READY, 24);
            } catch (IOException handshakeFailure) {
                if (version > 1 && !closed) return false;
                throw handshakeFailure;
            }
            String features = new String(reply, StandardCharsets.US_ASCII);
            if (!features.equals("XINPUT") && !features.equals("MOUSE")
                    && !features.equals("XINPUT+KB") && !features.equals("MOUSE+KB")) {
                throw new IOException("対応するPCホストが必要です");
            }
            gamepadSupported = features.startsWith("XINPUT");
            keyboardSupported = features.endsWith("+KB");
            reportsGamepadReadiness = version >= 4;
            connected = true;
            if (closed) return true;
            Log.i("PocketFitRfcomm", "Connected (v" + version + "): " + features);
            status.accept(State.CONNECTED, "RFCOMM 接続済み · " + HidService.name(device));
            sender = new Thread(() -> send(output), "PocketFit RFCOMM input");
            sender.setPriority(Thread.MAX_PRIORITY - 2);
            sender.start();
            while (!closed) {
                int kind = input.readUnsignedByte(), size = input.readInt();
                if (kind == PONG) {
                    if (reportsGamepadReadiness && size == 1) {
                        gamepadSupported = input.readUnsignedByte() == 1;
                        continue;
                    }
                    if (!reportsGamepadReadiness && size == 0) continue;
                }
                if (kind == RUMBLE && size == 2) {
                    int left = input.readUnsignedByte();
                    int right = input.readUnsignedByte();
                    if (onRumble != null) onRumble.accept(left, right);
                    continue;
                }
                throw new IOException("RFCOMM応答が無効です");
            }
            return true;
        } finally {
            connected = false;
            if (onRumble != null) onRumble.accept(0, 0);
            synchronized (controls) { controls.notifyAll(); }
            if (sender != null) {
                sender.interrupt();
                try { sender.join(200); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
    }

    void gamepad(byte[] report) {
        if (!gamepadSupported || !ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            controls.gamepad(report);
            controls.notifyAll();
        }
    }

    void keyboard(byte modifiers, byte[] windowsVks) {
        if (!keyboardSupported || !ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            controls.keyboard(modifiers, windowsVks);
            controls.notifyAll();
        }
    }

    void relativePointer(int buttons, int x, int y, int wheel) {
        if (!ready()) return;
        int maskedButtons = keyboardSupported ? buttons & 0x1F : buttons & 0x03;
        synchronized (controls) {
            if (ready() && controls.relativePointer(maskedButtons, x, y, wheel)) controls.notifyAll();
        }
    }

    private void send(OutputStream output) {
        long nextPing = 0;
        try {
            while (!closed && connected) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextPing) {
                    output.write(frame(PING, new byte[0]));
                    output.flush();
                    nextPing = now + 500;
                }
                byte[] report;
                synchronized (controls) {
                    report = controls.poll();
                    if (report == null && !closed && connected) {
                        long waitMs = Math.max(1, nextPing - SystemClock.elapsedRealtime());
                        controls.wait(waitMs);
                        report = controls.poll();
                    }
                }
                if (report != null) {
                    output.write(report);
                    output.flush();
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) { close(); }
    }

    private static byte[] read(DataInputStream input, int expected, int limit) throws IOException {
        int kind = input.readUnsignedByte(), size = input.readInt();
        if (kind != expected || size < 0 || size > limit) throw new IOException("RFCOMM応答が無効です");
        byte[] payload = new byte[size];
        input.readFully(payload);
        return payload;
    }

    @Override public void close() {
        closed = true;
        connected = false;
        synchronized (controls) { controls.notifyAll(); }
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }
}
