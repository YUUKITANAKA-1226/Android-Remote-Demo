package io.pocketfit.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.Arrays;

public final class HidService extends Service {
    static final String TAG = "PocketFitHid";
    static final String CONNECT = "connect", PAIR = "pair", DISCONNECT = "disconnect", STOP = "stop";
    static final int GAMEPAD = 1, MOUSE = 2, KEYBOARD = 3;
    static final byte[] NEUTRAL = {0, 0, 8, 0, 0, 0, 0, 0, 0};
    private static final byte[] EMPTY_KEYBOARD = new byte[8];
    private static final byte[] DESCRIPTOR = Wire.hexBytes(
            // Gamepad: 16 buttons, null-state eight-way hat, four signed axes, two unsigned triggers.
            "05 01 09 05 A1 01 85 01 05 09 19 01 29 10 15 00 25 01 75 01 95 10 81 02 " +
            "05 01 09 39 15 00 25 07 35 00 46 3B 01 65 14 75 04 95 01 81 42 65 00 45 00 75 04 81 03 " +
            "09 30 09 31 09 33 09 34 15 81 25 7F 75 08 95 04 81 02 " +
            "09 32 09 35 15 00 26 FF 00 75 08 95 02 81 02 C0 " +
            // Relative mouse: five buttons (left/right/middle/back/forward), X/Y and vertical wheel.
            "05 01 09 02 A1 01 85 02 09 01 A1 00 05 09 19 01 29 05 15 00 25 01 95 05 75 01 81 02 " +
            "95 01 75 03 81 03 05 01 09 30 09 31 09 38 15 81 25 7F 75 08 95 03 81 06 C0 C0 " +
            // Keyboard: 8 modifier bits, 1 reserved byte, 6-key rollover array (Usage 0x00..0x65).
            "05 01 09 06 A1 01 85 03 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 " +
            "95 01 75 08 81 03 95 06 75 08 15 00 25 65 05 07 19 00 29 65 81 00 C0");

    static volatile HidService current;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object reportLock = new Object();
    private BluetoothAdapter adapter;
    private volatile BluetoothHidDevice profile;
    private volatile BluetoothDevice connected;
    private BluetoothDevice connecting;
    private volatile boolean registered;
    private boolean registering, pairing, opened, closing;
    private String target;
    private volatile String state = "Bluetooth HID を準備中";
    private byte[] gamepad = NEUTRAL.clone();
    private byte mouseButtons;
    private final byte[] mouseReportScratch = new byte[4];
    private byte[] keyboard = EMPTY_KEYBOARD.clone();
    private final Runnable expirePairing = this::cancelPairing;

    private final BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int type, BluetoothProfile proxy) {
            handler.post(() -> {
                if (closing) { adapter.closeProfileProxy(type, proxy); return; }
                profile = (BluetoothHidDevice) proxy;
                Log.i(TAG, "HID profile acquired");
                register();
            });
        }

        @Override public void onServiceDisconnected(int type) {
            handler.post(() -> {
                if (closing) return;
                handler.removeCallbacksAndMessages(null);
                profile = null;
                connected = connecting = null;
                registered = registering = false;
                resetReports();
                status("Bluetooth HID が停止しました。Bluetooth を確認してください");
            });
        }
    };

    private final BluetoothHidDevice.Callback callback = new BluetoothHidDevice.Callback() {
        @Override public void onAppStatusChanged(BluetoothDevice plugged, boolean ready) {
            if (closing) return;
            registered = ready;
            registering = false;
            Log.i(TAG, ready ? "HID app registered" : "HID app unregistered");
            if (ready) {
                connectIfReady();
            } else {
                connected = connecting = null;
                resetReports();
                status("HID を登録できません。端末の対応状況を確認してください");
            }
        }

        @Override public void onConnectionStateChanged(BluetoothDevice device, int newState) {
            if (closing || profile == null) return;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if ((!pairing && !device.getAddress().equals(target)) || (connected != null && !connected.equals(device))) {
                    profile.disconnect(device);
                    return;
                }
                target = device.getAddress();
                connected = device;
                connecting = null;
                pairing = false;
                getSharedPreferences(RemotePrefs.PREFS_NAME, MODE_PRIVATE)
                        .edit().putString(RemotePrefs.KEY_BLUETOOTH_PC, target).apply();
                release();
                status("Bluetooth 接続済み · " + name(device));
                Log.i(TAG, "HID connected");
            } else if (newState == BluetoothProfile.STATE_CONNECTING && (pairing || device.getAddress().equals(target))) {
                status("Bluetooth 接続中 · " + name(device));
                Log.i(TAG, "HID connecting");
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED &&
                    (device.equals(connected) || device.equals(connecting))) {
                if (device.equals(connected)) connected = null;
                if (device.equals(connecting)) connecting = null;
                resetReports();
                if (target != null && !device.getAddress().equals(target)) connectIfReady();
                else status("Bluetooth 切断済み · 再接続待ち");
                Log.i(TAG, "HID disconnected; registration=" + registered);
            }
        }

        @Override public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            if (profile == null || !device.equals(connected)) return;
            if (type != BluetoothHidDevice.REPORT_TYPE_INPUT || (id != GAMEPAD && id != MOUSE && id != KEYBOARD)) {
                profile.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
                return;
            }
            byte[] report;
            synchronized (reportLock) {
                report = id == GAMEPAD ? gamepad.clone()
                        : id == MOUSE ? new byte[] {mouseButtons, 0, 0, 0}
                        : keyboard.clone();
            }
            profile.replyReport(device, type, id, bufferSize > 0 && bufferSize < report.length
                    ? Arrays.copyOf(report, bufferSize) : report);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        current = this;
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(
                TAG, "Bluetooth HID", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, notification());
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        try {
            if (STOP.equals(action)) {
                stopSelf();
            } else if (DISCONNECT.equals(action)) {
                disconnect();
            } else if (adapter == null || !adapter.isEnabled()) {
                status("Bluetooth を有効にしてください");
            } else if (PAIR.equals(action) || CONNECT.equals(action)) {
                pairing = PAIR.equals(action);
                handler.removeCallbacks(expirePairing);
                if (pairing) handler.postDelayed(expirePairing, 125_000);
                target = pairing ? null : intent.getStringExtra("device");
                openProfile();
                if (registered) connectIfReady();
                else register();
            }
        } catch (SecurityException error) {
            status("Bluetooth 権限が必要です");
        }
        return START_NOT_STICKY;
    }

    private void openProfile() {
        if (opened) return;
        opened = adapter.getProfileProxy(this, listener, BluetoothProfile.HID_DEVICE);
        if (!opened) status("この端末で Bluetooth HID Device を利用できません");
    }

    private void register() {
        if (profile == null || registered || registering) return;
        var sdp = new BluetoothHidDeviceAppSdpSettings("Pocket Fit Remote", "Gamepad, mouse and keyboard",
                "Pocket Fit Remote", (byte) (BluetoothHidDevice.SUBCLASS1_COMBO | BluetoothHidDevice.SUBCLASS2_GAMEPAD), DESCRIPTOR);
        status("Bluetooth HID を登録中");
        registering = profile.registerApp(sdp, null, null, getMainExecutor(), callback);
        if (!registering) status("Bluetooth HID の登録要求が拒否されました");
    }

    boolean ready() { return registered && profile != null; }
    boolean connected() { return connected != null && ready(); }
    String state() { return state; }

    void cancelPairing() {
        handler.removeCallbacks(expirePairing);
        pairing = false;
        if (!connected() && ready() && target == null) status("Bluetooth HID 登録済み · PC を選択してください");
    }

    private void connectIfReady() {
        if (!ready()) return;
        if (target == null) {
            status(pairing ? "Windows の Bluetooth 設定でこの端末を追加してください" : "Bluetooth HID 登録済み");
            return;
        }
        if (connected != null) {
            if (connected.getAddress().equals(target)) status("Bluetooth 接続済み · " + name(connected));
            else { release(); profile.disconnect(connected); }
            return;
        }
        if (connecting != null) return;
        var device = adapter.getRemoteDevice(target);
        status("Bluetooth 接続要求 · " + name(device));
        Log.i(TAG, "HID connection requested");
        if (profile.connect(device)) {
            connecting = device;
            handler.postDelayed(() -> {
                if (device.equals(connecting)) {
                    connecting = null;
                    if (profile != null) profile.disconnect(device);
                    status("Bluetooth 接続がタイムアウトしました · 再接続できます");
                }
            }, 12_000);
        } else status("Bluetooth 接続要求が拒否されました · PC 側の設定を確認してください");
    }

    void gamepad(byte[] report) {
        synchronized (reportLock) {
            if (!connected() || Arrays.equals(report, gamepad)) return;
            if (profile.sendReport(connected, GAMEPAD, report)) gamepad = report.clone();
        }
    }

    void mouse(byte buttons, int x, int y, int wheel) {
        synchronized (reportLock) {
            if (!connected() || (buttons == mouseButtons && x == 0 && y == 0 && wheel == 0)) return;
            do {
                int stepX = Math.max(-127, Math.min(127, x));
                int stepY = Math.max(-127, Math.min(127, y));
                int stepW = Math.max(-127, Math.min(127, wheel));
                mouseReportScratch[0] = buttons;
                mouseReportScratch[1] = (byte) stepX;
                mouseReportScratch[2] = (byte) stepY;
                mouseReportScratch[3] = (byte) stepW;
                if (!profile.sendReport(connected, MOUSE, mouseReportScratch)) break;
                mouseButtons = buttons;
                x -= stepX;
                y -= stepY;
                wheel -= stepW;
            } while (x != 0 || y != 0 || wheel != 0);
        }
    }

    void keyboard(byte modifiers, byte[] hidUsages) {
        byte[] report = new byte[8];
        report[0] = modifiers;
        if (hidUsages != null) System.arraycopy(hidUsages, 0, report, 2, Math.min(6, hidUsages.length));
        synchronized (reportLock) {
            if (!connected() || Arrays.equals(report, keyboard)) return;
            // When adding modifiers + keys together (e.g. Ctrl+C), press modifiers first; when releasing, release keys first.
            boolean hadKeys = hasKeys(keyboard);
            boolean hasNewKeys = hasKeys(report);
            if (!hadKeys && hasNewKeys && report[0] != 0 && keyboard[0] != report[0]) {
                profile.sendReport(connected, KEYBOARD, new byte[] {report[0], 0, 0, 0, 0, 0, 0, 0});
            } else if (hadKeys && !hasNewKeys && keyboard[0] != 0 && report[0] == 0) {
                profile.sendReport(connected, KEYBOARD, new byte[] {keyboard[0], 0, 0, 0, 0, 0, 0, 0});
            }
            if (profile.sendReport(connected, KEYBOARD, report)) keyboard = report;
        }
    }

    private static boolean hasKeys(byte[] report) {
        for (int i = 2; i < report.length; i++) if (report[i] != 0) return true;
        return false;
    }

    private void resetReports() {
        synchronized (reportLock) {
            resetReportsLocked();
        }
    }

    private void resetReportsLocked() {
        gamepad = NEUTRAL.clone();
        mouseButtons = 0;
        keyboard = EMPTY_KEYBOARD.clone();
    }

    void release() {
        synchronized (reportLock) {
            if (connected()) {
                profile.sendReport(connected, GAMEPAD, NEUTRAL);
                profile.sendReport(connected, MOUSE, new byte[4]);
                profile.sendReport(connected, KEYBOARD, EMPTY_KEYBOARD);
            }
            resetReportsLocked();
        }
    }

    private void disconnect() {
        release();
        target = null;
        cancelPairing();
        if (profile != null) {
            if (connecting != null) profile.disconnect(connecting);
            if (connected != null) profile.disconnect(connected);
        }
        connecting = connected = null;
        status("Bluetooth 切断済み · PC を選択すると再接続できます");
    }

    @Override public void onDestroy() {
        closing = true;
        handler.removeCallbacksAndMessages(null);
        try {
            disconnect();
            if (profile != null) {
                profile.unregisterApp();
                adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, profile);
            }
        } catch (SecurityException ignored) { }
        current = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void status(String value) {
        state = value;
        if (!closing) getSystemService(NotificationManager.class).notify(1, notification());
    }

    private Notification notification() {
        var open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        var stop = PendingIntent.getService(this, 1, new Intent(this, HidService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, TAG).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("Pocket Fit Remote").setContentText(state).setOngoing(true)
                .setContentIntent(open).addAction(new Notification.Action.Builder(null, "終了", stop).build()).build();
    }

    static String name(BluetoothDevice device) {
        String name = device.getName();
        return name == null ? device.getAddress() : name;
    }
}
