package io.pocketfit.remote;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

final class BluetoothController {
    private static final int BLUETOOTH_PERMISSION = 1;
    private static final int DISCOVERABLE = 2;

    private final Activity activity;
    private final UiKit ui;
    private final RemotePrefs prefs;
    private final Handler handler;
    private final PadInput pad;
    private final HapticFeedback haptics;

    private boolean rfcommInput;
    private boolean resumed;
    private RfcommClient rfcomm;
    private int rfcommAttempt, rfcommAutoRetries;
    private boolean rfcommConnecting, rfcommUserDisconnected;
    private String rfcommState = "RFCOMM 切断済み";
    private Runnable permissionAction;

    private final Runnable rfcommReconnectTask = () -> {
        if (resumed && rfcommInput && !rfcommUserDisconnected) ensureRfcommConnected(false);
    };

    private final Runnable expirePairing = () -> {
        if (HidService.current != null) HidService.current.cancelPairing();
    };

    BluetoothController(Activity activity, UiKit ui, RemotePrefs prefs, Handler handler,
                        PadInput pad, HapticFeedback haptics) {
        this.activity = activity;
        this.ui = ui;
        this.prefs = prefs;
        this.handler = handler;
        this.pad = pad;
        this.haptics = haptics;
        this.rfcommInput = prefs.rfcommInput();
        pad.setRfcommMode(rfcommInput);
        if (rfcommInput) activity.stopService(new Intent(activity, HidService.class));
    }

    boolean isRfcommInput() { return rfcommInput; }

    void setResumed(boolean resumed) {
        this.resumed = resumed;
        if (!resumed) handler.removeCallbacks(rfcommReconnectTask);
        else if (!rfcommUserDisconnected && !prefs.preferLanInput()) ensureRfcommConnected(true);
    }

    void reconnectIfNeededForSession(boolean force) {
        if (!force && (rfcommUserDisconnected || prefs.preferLanInput())) return;
        rfcommUserDisconnected = false;
        ensureRfcommConnected(true);
    }

    void setLanPreferred(boolean enabled) {
        prefs.setPreferLanInput(enabled);
        if (enabled) {
            rfcommUserDisconnected = true;
            handler.removeCallbacks(rfcommReconnectTask);
            disconnectRfcomm();
            activity.stopService(new Intent(activity, HidService.class));
        } else {
            rfcommUserDisconnected = false;
            if (rfcommInput && resumed) ensureRfcommConnected(true);
        }
    }

    void setRfcommInput(boolean enabled) {
        if (rfcommInput == enabled) return;
        if (enabled) activity.stopService(new Intent(activity, HidService.class));
        else disconnectRfcomm();
        rfcommInput = enabled;
        prefs.setRfcommInput(enabled);
        pad.setRfcommMode(enabled);
    }

    void pairThroughSettings() {
        if (rfcommInput) activity.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        else withBluetooth(this::pairBluetooth);
    }

    void chooseDevice(boolean register) {
        withBluetooth(() -> chooseBluetooth(register));
    }

    void disconnect() {
        if (rfcommInput) {
            rfcommUserDisconnected = true;
            handler.removeCallbacks(rfcommReconnectTask);
            disconnectRfcomm();
        } else {
            hidCommand(HidService.DISCONNECT, null, false);
        }
    }

    void disconnectRfcomm() {
        rfcommAttempt++;
        rfcommConnecting = false;
        handler.removeCallbacks(rfcommReconnectTask);
        pad.setRfcommClient(null);
        if (rfcomm != null) { rfcomm.close(); rfcomm = null; }
        if (haptics != null) haptics.stop();
        rfcommState = "RFCOMM 切断済み";
    }

    String currentStateText() {
        if (prefs.preferLanInput()) return "LAN (Wi-Fi) 優先 · Bluetooth オフ";
        var hid = HidService.current;
        return rfcommInput ? rfcommState + (inputConnected() ? rfcomm.gamepadStateText() : "")
                : (hid == null ? "停止中" : hid.state());
    }

    boolean inputConnected() {
        if (rfcommInput) return rfcomm != null && rfcomm.ready();
        var hid = HidService.current;
        return hid != null && hid.connected();
    }

    boolean inputConnecting() { return rfcommInput && rfcommConnecting; }

    String playbackInputText(StreamClient stream, boolean usingLanInput) {
        if (stream != null && stream.ready() && stream.isUsb()) return "USB-C 入力";
        if (usingLanInput) return "LAN 入力";
        if (rfcommInput) return inputConnected() ? "RFCOMM 接続済み" + rfcomm.gamepadStateText() : "RFCOMM 未接続";
        return inputConnected() ? "BT 接続済み" : "BT 未接続";
    }

    void onRequestPermissionsResult(int request) {
        if (request != BLUETOOTH_PERMISSION) return;
        var action = permissionAction;
        permissionAction = null;
        if (activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                (rfcommInput || activity.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED)) {
            if (action != null) action.run();
        } else {
            ui.menuDialog().setMessage("Bluetooth入力を使うには付近のデバイス権限を許可してください")
                    .setPositiveButton("閉じる", null).show();
        }
    }

    void onActivityResult(int request, int result) {
        if (request == DISCOVERABLE) {
            handler.removeCallbacks(expirePairing);
            if (result > 0) handler.postDelayed(expirePairing, result * 1000L);
            else expirePairing.run();
        }
    }

    private void withBluetooth(Runnable action) {
        if (Build.VERSION.SDK_INT < 31) { action.run(); return; }
        var permissions = new ArrayList<String>();
        for (String permission : rfcommInput ? new String[] {Manifest.permission.BLUETOOTH_CONNECT}
                : new String[] {Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}) {
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(permission);
            }
        }
        if (!rfcommInput && Build.VERSION.SDK_INT >= 33 && !prefs.raw().getBoolean("notification_requested", false)) {
            prefs.raw().edit().putBoolean("notification_requested", true).apply();
            if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (permissions.isEmpty()) action.run();
        else {
            permissionAction = action;
            activity.requestPermissions(permissions.toArray(new String[0]), BLUETOOTH_PERMISSION);
        }
    }

    private void connectRfcomm(BluetoothDevice device) {
        disconnectRfcomm();
        rfcommUserDisconnected = false;
        int attempt = rfcommAttempt;
        rfcommConnecting = true;
        rfcommState = "RFCOMM 接続中 · " + HidService.name(device);
        rfcomm = new RfcommClient(device, (state, message) -> handler.post(() -> {
            if (attempt != rfcommAttempt) return;
            rfcommState = message;
            if (state == RfcommClient.State.CONNECTED && rfcomm != null && rfcomm.ready()) {
                rfcommConnecting = false;
                rfcommAutoRetries = 0;
            } else if (state == RfcommClient.State.DISCONNECTED) {
                rfcommConnecting = false;
                scheduleRfcommReconnect();
            }
        }), (left, right) -> {
            if (haptics != null) haptics.rumble(left, right);
        });
        pad.setRfcommClient(rfcomm);
        rfcomm.start();
        handler.postDelayed(() -> {
            if (attempt != rfcommAttempt || rfcomm == null || rfcomm.ready()) return;
            disconnectRfcomm();
            rfcommState = "RFCOMM 接続がタイムアウトしました";
            scheduleRfcommReconnect();
        }, 12_000);
    }

    private void scheduleRfcommReconnect() {
        if (!resumed || !rfcommInput || rfcommUserDisconnected || rfcommAutoRetries >= 3) return;
        long delayMs = ++rfcommAutoRetries * 2_000L;
        handler.removeCallbacks(rfcommReconnectTask);
        handler.postDelayed(rfcommReconnectTask, delayMs);
    }

    private void ensureRfcommConnected(boolean resetRetries) {
        if (!rfcommInput) return;
        if (rfcomm != null && (rfcomm.ready() || rfcommConnecting)) return;
        if (Build.VERSION.SDK_INT >= 31
                && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        String lastAddr = prefs.raw().getString("rfcomm_last_pc", "");
        if (lastAddr.isEmpty()) return;
        var manager = activity.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            if (!resetRetries) scheduleRfcommReconnect();
            return;
        }
        for (BluetoothDevice bonded : adapter.getBondedDevices()) {
            if (lastAddr.equals(bonded.getAddress())) {
                if (resetRetries) rfcommAutoRetries = 0;
                connectRfcomm(bonded);
                return;
            }
        }
    }

    private BluetoothAdapter bluetoothAdapter() {
        var manager = activity.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            ui.menuDialog().setMessage(adapter == null ? "Bluetoothを利用できません" : "設定でBluetoothを有効にしてください")
                    .setPositiveButton("閉じる", null).show();
            return null;
        }
        return adapter;
    }

    @SuppressWarnings("deprecation")
    private void pairBluetooth() {
        if (bluetoothAdapter() == null) return;
        hidCommand(HidService.PAIR, null, true);
        try {
            activity.startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120), DISCOVERABLE);
        } catch (RuntimeException error) {
            ui.menuDialog().setMessage("AndroidのBluetooth設定を開き、Windowsからデバイスを追加してください")
                    .setPositiveButton("閉じる", null).show();
            handler.postDelayed(expirePairing, 120_000);
        }
    }

    private void chooseBluetooth(boolean register) {
        var adapter = bluetoothAdapter();
        if (adapter == null) return;
        List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
        devices.sort(Comparator.comparing(HidService::name));
        if (devices.isEmpty()) {
            ui.menuDialog().setMessage("Windowsとのペアリングを先に行ってください")
                    .setPositiveButton("ペアリング", (d, w) -> pairThroughSettings())
                    .setNegativeButton("閉じる", null).show();
            return;
        }
        var registered = new HashSet<>(prefs.raw().getStringSet("rfcomm_pcs", Collections.emptySet()));
        if (rfcommInput && !register) devices.removeIf(device -> !registered.contains(device.getAddress()));
        if (devices.isEmpty()) {
            ui.menuDialog().setMessage("ペアリング済みのPCをアプリに登録してください")
                    .setPositiveButton("PCを登録", (d, w) -> chooseBluetooth(true))
                    .setNegativeButton("閉じる", null).show();
            return;
        }
        String[] names = new String[devices.size()];
        String last = prefs.raw().getString(rfcommInput ? "rfcomm_last_pc" : RemotePrefs.KEY_BLUETOOTH_PC, "");
        for (int i = 0; i < devices.size(); i++) {
            var device = devices.get(i);
            names[i] = HidService.name(device) + " · " + device.getAddress() + (device.getAddress().equals(last) ? " (前回)" : "");
        }
        ui.menuDialog().setTitle(register ? "ペアリング済みPCを登録" : "Bluetooth接続先").setItems(names,
                (dialog, index) -> {
                    var device = devices.get(index);
                    if (rfcommInput) {
                        registered.add(device.getAddress());
                        prefs.raw().edit().putStringSet("rfcomm_pcs", registered)
                                .putString("rfcomm_last_pc", device.getAddress()).apply();
                        connectRfcomm(device);
                    } else {
                        hidCommand(HidService.CONNECT, device.getAddress(), true);
                    }
                })
                .setNegativeButton("閉じる", null).show();
    }

    private void hidCommand(String command, String device, boolean start) {
        if (!start && HidService.current == null) return;
        var intent = new Intent(activity, HidService.class).setAction(command).putExtra("device", device);
        if (start) activity.startForegroundService(intent);
        else activity.startService(intent);
    }
}
