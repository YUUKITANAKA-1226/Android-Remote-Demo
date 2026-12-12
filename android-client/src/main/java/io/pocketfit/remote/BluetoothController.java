package io.pocketfit.remote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.provider.Settings;
import android.text.InputType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class BluetoothController {
    private static final int BLUETOOTH_PERMISSION = 1;
    private static final int DISCOVERABLE = 2;
    private static final int DISCOVERY_PERMISSION = 3;

    private final Activity activity;
    private final UiKit ui;
    private final RemotePrefs prefs;
    private final Handler handler;
    private final PadInput pad;
    private final HapticFeedback haptics;

    private boolean rfcommInput;
    private boolean resumed;
    private RfcommClient rfcomm;
    // History is for the picker only. Only a user choice or the current
    // authenticated stream can supply a target for automatic retries.
    private String selectedRfcommAddress;
    private boolean selectedByStream;
    private int rfcommAttempt, rfcommAutoRetries;
    private boolean rfcommConnecting, rfcommUserDisconnected;
    private String rfcommState = "RFCOMM 切断済み";
    private Runnable permissionAction;

    // RFCOMM discovery (unpaired PCs): found devices, receiver, and the pending
    // register flag / permission state for the discovery permission request.
    private BroadcastReceiver discoveryReceiver;
    private final List<BluetoothDevice> discoveredDevices = new ArrayList<>();
    private boolean discovering, discoveryRegister, discoveryPermissionRequested;
    private AlertDialog searchingDialog;
    private final Runnable discoveryTimeout = () -> { if (discovering) finishDiscovery(discoveryRegister); };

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

    void enterControllerOnly() {
        if (!rfcommInput) return;
        rfcommUserDisconnected = false;
        if (selectedRfcommAddress == null) chooseDevice(false);
        else ensureRfcommConnected(true);
    }

    void clearRfcommSelection() {
        selectedRfcommAddress = null;
        selectedByStream = false;
        if (rfcommInput) permissionAction = null;
        cancelDiscovery();
        disconnectRfcomm();
    }

    void endStream() {
        if (selectedByStream) clearRfcommSelection();
    }

    void setLanPreferred(boolean enabled) {
        prefs.setPreferLanInput(enabled);
        if (enabled) {
            rfcommUserDisconnected = true;
            handler.removeCallbacks(rfcommReconnectTask);
            clearRfcommSelection();
            activity.stopService(new Intent(activity, HidService.class));
        } else {
            rfcommUserDisconnected = false;
            if (rfcommInput && resumed) ensureRfcommConnected(true);
        }
    }

    void setRfcommInput(boolean enabled) {
        if (rfcommInput == enabled) return;
        if (enabled) activity.stopService(new Intent(activity, HidService.class));
        else clearRfcommSelection();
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
            clearRfcommSelection();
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
        if (request == DISCOVERY_PERMISSION) {
            // Discovery permission result: only retry the scan when it was granted.
            // A denial just leaves the user free to tap search again; no auto-retry.
            if (rfcommInput && discoveryPermissionRequested
                    && activity.checkSelfPermission(discoveryPermission()) == PackageManager.PERMISSION_GRANTED) {
                startRfcommDiscovery(discoveryRegister);
            }
            return;
        }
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

    private void selectRfcommDevice(BluetoothDevice device) {
        if (!rfcommInput) return;
        selectedRfcommAddress = device.getAddress();
        selectedByStream = false;
        rfcommAutoRetries = 0;
        prefs.rememberRfcommPc(selectedRfcommAddress);
        connectRfcomm(device);
    }

    private void connectRfcomm(BluetoothDevice device) {
        if (!rfcommInput || !device.getAddress().equals(selectedRfcommAddress)) return;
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
        if (!rfcommInput || selectedRfcommAddress == null) return;
        if (rfcomm != null && (rfcomm.ready() || rfcommConnecting)) return;
        if (Build.VERSION.SDK_INT >= 31
                && activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        var manager = activity.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            if (!resetRetries) scheduleRfcommReconnect();
            return;
        }
        // The secure socket can request pairing when connecting.
        try {
            if (resetRetries) rfcommAutoRetries = 0;
            connectRfcomm(adapter.getRemoteDevice(selectedRfcommAddress));
        } catch (IllegalArgumentException ignored) { }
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
        List<BluetoothDevice> devices = new ArrayList<>();
        if (rfcommInput && !register) {
            // Registration survives removal of an OS bond. Listing an address
            // does not authorize a connection until the user selects it.
            for (String address : prefs.savedRfcommPcs()) {
                if (BluetoothAdapter.checkBluetoothAddress(address))
                    devices.add(adapter.getRemoteDevice(address));
            }
        } else {
            devices.addAll(adapter.getBondedDevices());
        }
        devices.sort(Comparator.comparing(HidService::name));
        if (!rfcommInput) {
            // BT HID: pairing is still required by the HID profile, bonded devices only.
            if (devices.isEmpty()) {
                ui.menuDialog().setMessage("Windowsとのペアリングを先に行ってください")
                        .setPositiveButton("ペアリング", (d, w) -> pairThroughSettings())
                        .setNegativeButton("閉じる", null).show();
                return;
            }
            showBluetoothDeviceList(devices, "Bluetooth接続先", prefs.bluetoothPc(),
                    device -> hidCommand(HidService.CONNECT, device.getAddress(), true));
            return;
        }
        showRfcommDeviceList(devices, register);
    }

    // Bonded-device list for BT HID (unchanged behaviour).
    private void showBluetoothDeviceList(List<BluetoothDevice> devices, String title, String last,
                                         java.util.function.Consumer<BluetoothDevice> onSelect) {
        String[] names = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            var device = devices.get(i);
            names[i] = HidService.name(device) + " · " + device.getAddress() + (device.getAddress().equals(last) ? " (前回)" : "");
        }
        ui.menuDialog().setTitle(title).setItems(names,
                (dialog, index) -> onSelect.accept(devices.get(index)))
                .setNegativeButton("閉じる", null).show();
    }

    // RFCOMM device list, plus discovery and manual entry.
    private void showRfcommDeviceList(List<BluetoothDevice> devices, boolean register) {
        String last = prefs.lastRfcommPc();
        String[] names = new String[devices.size() + 2];
        for (int i = 0; i < devices.size(); i++) {
            var device = devices.get(i);
            String name = HidService.name(device);
            names[i] = (name.equals(device.getAddress()) ? name : name + " · " + device.getAddress())
                    + (device.getAddress().equals(last) ? " (前回)" : "");
        }
        names[devices.size()] = "近くを検索する";
        names[devices.size() + 1] = "アドレスを入力";
        ui.menuDialog().setTitle(register ? "PCを登録" : "Bluetooth接続先").setItems(names,
                (dialog, index) -> {
                    if (index >= devices.size()) {
                        if (index == devices.size()) startRfcommDiscovery(register);
                        else showManualRfcommAddress();
                        return;
                    }
                    selectRfcommDevice(devices.get(index));
                })
                .setNegativeButton("閉じる", null).show();
    }

    private String discoveryPermission() {
        return Build.VERSION.SDK_INT >= 31 ? Manifest.permission.BLUETOOTH_SCAN
                : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    // Find unpaired PCs nearby. The PC must be discoverable (on Windows, open the
    // Bluetooth settings page) and have Pocket Fit Remote running. If discovery
    // cannot find it, "アドレスを入力" in the device list works instead.
    private void startRfcommDiscovery(boolean register) {
        var adapter = bluetoothAdapter();
        if (adapter == null) return;
        String needed = discoveryPermission();
        if (activity.checkSelfPermission(needed) != PackageManager.PERMISSION_GRANTED) {
            if (discoveryPermissionRequested && !activity.shouldShowRequestPermissionRationale(needed)) {
                ui.menuDialog().setMessage("近くのPCを検索するには、設定で付近のデバイスの検索権限を許可してください")
                        .setPositiveButton("設定を開く", (d, w) -> activity.startActivity(new Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + activity.getPackageName()))))
                        .setNegativeButton("閉じる", null).show();
                return;
            }
            discoveryPermissionRequested = true;
            discoveryRegister = register;
            activity.requestPermissions(new String[] { needed }, DISCOVERY_PERMISSION);
            return;
        }
        discoveryPermissionRequested = false;
        discoveryRegister = register;
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        discoveredDevices.clear();
        discovering = true;
        discoveryReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) {
                    BluetoothDevice found = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (found != null && found.getAddress() != null
                            && discoveredDevices.stream().noneMatch(d -> d.getAddress().equals(found.getAddress()))) {
                        discoveredDevices.add(found);
                    }
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(intent.getAction())) {
                    finishDiscovery(register);
                }
            }
        };
        var filter = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        activity.registerReceiver(discoveryReceiver, filter);
        if (!adapter.startDiscovery()) {
            finishDiscovery(register);
            return;
        }
        handler.postDelayed(discoveryTimeout, 15_000);
        searchingDialog = ui.menuDialog().setTitle("近くを検索中…")
                .setMessage("PCのBluetoothがオンで、Pocket Fit Remote が起動していることを確認してください")
                .setOnCancelListener(d -> cancelDiscovery())
                .setNegativeButton("キャンセル", (d, w) -> cancelDiscovery()).show();
    }

    private void finishDiscovery(boolean register) {
        if (!discovering) return;
        cancelDiscovery();
        if (!activity.isFinishing() && !activity.isDestroyed()) showDiscoveredDevices(register);
    }

    private void cancelDiscovery() {
        discoveryPermissionRequested = false;
        if (!discovering) return;
        discovering = false;
        handler.removeCallbacks(discoveryTimeout);
        if (searchingDialog != null) {
            searchingDialog.dismiss();
            searchingDialog = null;
        }
        var manager = activity.getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        try {
            if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (SecurityException ignored) { } // Permission revoked during scan.
        if (discoveryReceiver != null) {
            try { activity.unregisterReceiver(discoveryReceiver); }
            catch (IllegalArgumentException ignored) { }
            discoveryReceiver = null;
        }
    }

    private void showDiscoveredDevices(boolean register) {
        List<BluetoothDevice> devices = new ArrayList<>(discoveredDevices);
        if (!register) {
            var saved = prefs.savedRfcommPcs();
            devices.removeIf(device -> !saved.contains(device.getAddress()));
        }
        devices.sort(Comparator.comparing(HidService::name));
        if (devices.isEmpty()) {
            ui.menuDialog().setTitle("近くを検索")
                    .setMessage("近くにPCが見つかりませんでした。PCのBluetoothがオンで、Pocket Fit Remote が起動していることを確認してください。見つからない場合は「アドレスを入力」から直接指定できます。")
                    .setPositiveButton("もう一度検索", (d, w) -> startRfcommDiscovery(register))
                    .setNegativeButton("閉じる", null).show();
            return;
        }
        showRfcommDeviceList(devices, register);
    }

    private void showManualRfcommAddress() {
        var panel = ui.dialogPanel();
        panel.addView(ui.label("PCのBluetoothアドレス（XX:XX:XX:XX:XX:XX）を入力してください。接続時にペアリングを求められる場合があります。", 12, UiKit.MUTED));
        var field = ui.field(panel, "Bluetoothアドレス", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ui.menuDialog().setTitle("アドレスを入力").setView(ui.scroll(panel))
                .setPositiveButton("接続", (d, w) -> {
                    String address = UiKit.normalized(field).trim().toUpperCase(Locale.ROOT);
                    if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                        ui.menuDialog().setMessage("Bluetoothアドレスの形式が正しくありません（例：AA:BB:CC:DD:EE:FF）")
                                .setPositiveButton("閉じる", null).show();
                        return;
                    }
                    var adapter = bluetoothAdapter();
                    if (adapter == null) return;
                    try {
                        selectRfcommDevice(adapter.getRemoteDevice(address));
                    } catch (IllegalArgumentException ignored) { }
                })
                .setNegativeButton("閉じる", null).show();
    }

    // Host BT address received over the LAN session (Issue #34): remember the PC
    // and connect RFCOMM directly with getRemoteDevice, no manual pairing setup.
    void onHostBluetoothAddress(String address) {
        if (!rfcommInput || address == null || address.isEmpty()) return;
        if (!address.equals(selectedRfcommAddress)) clearRfcommSelection();
        selectedRfcommAddress = address;
        selectedByStream = true;
        prefs.rememberRfcommPc(address);
        if (!rfcommUserDisconnected && !prefs.preferLanInput()) {
            withBluetooth(() -> {
                if (address.equals(selectedRfcommAddress) && resumed && !rfcommUserDisconnected
                        && !prefs.preferLanInput()) ensureRfcommConnected(true);
            });
        }
    }

    private void hidCommand(String command, String device, boolean start) {
        if (!start && HidService.current == null) return;
        // Issue #34: HID and RFCOMM are exclusive; never start HID while RFCOMM is in use.
        if (start && rfcommInput) return;
        var intent = new Intent(activity, HidService.class).setAction(command).putExtra("device", device);
        if (start) activity.startForegroundService(intent);
        else activity.startService(intent);
    }
}
