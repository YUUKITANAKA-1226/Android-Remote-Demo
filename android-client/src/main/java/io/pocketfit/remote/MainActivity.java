package io.pocketfit.remote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity implements InputManager.InputDeviceListener {
    private static final int BG = 0xff111820, PANEL = 0xff1c2732, TEXT = 0xffeff4f9, MUTED = 0xffb2c1cf, ACCENT = 0xff82e3c2;
    private static final int BLUETOOTH_PERMISSION = 10, DISCOVERABLE = 11;
    private static final long AUTO_HIDE_INITIAL_MS = 2_500, AUTO_HIDE_MANUAL_MS = 5_000, TOAST_MS = 1_500;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences settings;
    private PadInput pad;
    private TouchInput touch;
    private HapticFeedback haptics;
    private VirtualKeyboardOverlay virtualKeyboard;
    private StreamClient stream;
    private StreamClient.Options pending;
    private FrameLayout root, playback, hudHandle;
    private ScrollView controls;
    private SurfaceView picture;
    private LinearLayout discoveredList, playbackOverlay, controllerOnly;
    private TextView networkState, registrationState, discoveryState, streamState, miniStats, playbackToast;
    private TextView hidState, playbackHid, modeState, playbackMode, controllerOnlyMode, controllerOnlyBt, inputSample, quality;
    private Button miniStatsButton, connectButton, switchMonitorButton;
    private EditText address;
    private String selectedFingerprint = "", manualPin = "";
    private int streamWidth, streamHeight, activeMonitorIndex, activeMonitorCount = 1;
    private boolean inPlayback, inControllerOnly, streamReady, hudVisible, miniStatsEnabled, rfcommInput, scanningHosts, resumed;
    private ControllerMenuNavigation menuNavigation;
    private RfcommClient rfcomm;
    private int rfcommAttempt, rfcommAutoRetries;
    private boolean rfcommConnecting, rfcommUserDisconnected;
    private String rfcommState = "RFCOMM 切断済み";
    private Runnable permissionAction;
    private final Runnable rfcommReconnectTask = () -> {
        if (resumed && rfcommInput && !rfcommUserDisconnected) ensureRfcommConnected(false);
    };

    private final Runnable hideHudTask = () -> setHudVisible(false);
    private final Runnable hideToastTask = () -> {
        if (playbackToast != null) {
            playbackToast.animate().alpha(0f).setDuration(220)
                    .withEndAction(() -> playbackToast.setVisibility(View.GONE)).start();
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        menuNavigation = new ControllerMenuNavigation(getWindow().getDecorView(), super::dispatchKeyEvent);
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        haptics = new HapticFeedback(this);
        haptics.setEnabled(settings.getBoolean("rumble", false));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        pad = new PadInput(settings, this::showMode, () -> {
            if (inPlayback) showControls("配信を停止しました");
            else if (inControllerOnly) exitControllerOnly();
        }, value -> inputSample.setText(value));
        rfcommInput = settings.getBoolean("rfcomm_input", true);
        miniStatsEnabled = settings.getBoolean("mini_stats", false);
        pad.setRfcommMode(rfcommInput);
        pad.setForwardingEnabled(false);
        if (rfcommInput) stopService(new Intent(this, HidService.class));
        buildUi();
        getSystemService(InputManager.class).registerInputDeviceListener(this, handler);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        controls = new ScrollView(this);
        controls.setFillViewport(true);
        if (Build.VERSION.SDK_INT >= 30) controls.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        root.addView(controls, new FrameLayout.LayoutParams(-1, -1));

        var form = column();
        form.setPadding(dp(20), dp(20), dp(20), dp(24));
        controls.addView(form);
        var title = label("Pocket Fit Remote", 29, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        form.addView(title);

        var connection = panel(form, "PC配信");
        networkState = label("未接続", 14, MUTED);
        connection.addView(networkState);

        discoveryState = label("同じLAN内のPCを自動検索します", 12, MUTED);
        var discoveryMargin = new LinearLayout.LayoutParams(-1, -2);
        discoveryMargin.topMargin = dp(6);
        connection.addView(discoveryState, discoveryMargin);

        discoveredList = column();
        connection.addView(discoveredList);

        String last = settings.getString("last_pc", "");
        selectedFingerprint = normalizeFingerprint(settings.getString("pin_for_" + last, ""));
        address = field(connection, "PCのIPv4アドレス（または上のPCをタップ）", last,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                String typedIp = normalized(address).trim();
                selectedFingerprint = normalizeFingerprint(settings.getString("pin_for_" + typedIp, ""));
                manualPin = "";
                refreshRegistrationState();
            }
        });

        registrationState = label("", 13, ACCENT);
        var regParams = new LinearLayout.LayoutParams(-1, -2);
        regParams.bottomMargin = dp(6);
        connection.addView(registrationState, regParams);
        refreshRegistrationState();

        var primaryRow = actions(connection);
        action(primaryRow, "PCを探す", this::scanHosts, false);
        action(primaryRow, "USB接続", this::connectUsb, false);
        connectButton = action(primaryRow, "配信に接続", this::connectStream, true);
        connectButton.setId(View.generateViewId());
        connectButton.setFocusedByDefault(true);
        address.setNextFocusDownId(connectButton.getId());
        address.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                connectButton.requestFocus();
                return true;
            }
            return false;
        });

        var secondaryRow = actions(connection);
        action(secondaryRow, "保存済みPC", this::savedHosts, false);
        action(secondaryRow, "手動設定", this::manualPairDialog, false);

        quality = label("", 14, MUTED);
        var qParams = new LinearLayout.LayoutParams(-1, -2);
        qParams.topMargin = dp(6);
        connection.addView(quality, qParams);
        action(connection, "画質・音量・表示", this::qualityDialog, false);
        showQuality();

        var bluetooth = panel(form, "Bluetooth入力");
        hidState = label(rfcommInput ? rfcommState : "停止中", 14, MUTED);
        bluetooth.addView(hidState);
        var bluetoothActions = actions(bluetooth);
        action(bluetoothActions, "OSペアリング", this::pairThroughSettings, false);
        action(bluetoothActions, "PCを選択・再接続", () -> withBluetooth(() -> chooseBluetooth(false)), true);
        var disconnectActions = actions(bluetooth);
        Button registerPc = action(disconnectActions, "ペアリング済みPCを登録", () -> withBluetooth(() -> chooseBluetooth(true)), false);
        registerPc.setVisibility(rfcommInput ? View.VISIBLE : View.GONE);
        action(disconnectActions, "Bluetooth切断", this::disconnectBluetooth, false);
        var routes = new RadioGroup(this);
        routes.setOrientation(RadioGroup.HORIZONTAL);
        var rfcommOption = addRoute(routes, "RFCOMM");
        var hidOption = addRoute(routes, "Bluetooth HID");
        routes.check(rfcommInput ? rfcommOption.getId() : hidOption.getId());
        bluetooth.addView(routes);
        routes.setOnCheckedChangeListener((view, selected) -> {
            boolean useRfcomm = selected == rfcommOption.getId();
            setRfcommInput(useRfcomm);
            registerPc.setVisibility(useRfcomm ? View.VISIBLE : View.GONE);
        });

        var input = panel(form, "コントローラー");
        modeState = label("マウス", 15, ACCENT);
        input.addView(modeState);
        inputSample = label("入力待ち", 13, MUTED);
        inputSample.setTypeface(Typeface.MONOSPACE);
        input.addView(inputSample);
        var inputActions = actions(input);
        action(inputActions, "モード切替", pad::toggle, false);
        action(inputActions, "入力設定", this::inputDialog, false);
        var inputExtra = actions(input);
        action(inputExtra, "マウスボタン割当", this::mouseMappingDialog, false);
        action(inputExtra, "映像なしでPC操作", this::enterControllerOnly, true);

        buildPlaybackUi();
        buildControllerOnlyUi();
        virtualKeyboard = new VirtualKeyboardOverlay(this,
                (mods, hid, vk) -> pad.sendKeyTap(mods, hid, vk),
                () -> pad.setKeyboardOverlayActive(virtualKeyboard.isVisible()));
        root.addView(virtualKeyboard.view(), new FrameLayout.LayoutParams(-1, -1));
        pad.setKeyboardToggleListener(() -> {
            if (inPlayback || inControllerOnly) {
                if (inPlayback && hudVisible) setHudVisible(false);
                virtualKeyboard.toggle(true);
            }
        });
        setContentView(root);
        if (connectButton != null) connectButton.requestFocus();
    }

    private void buildPlaybackUi() {
        playback = new FrameLayout(this);
        playback.setBackgroundColor(Color.BLACK);
        playback.setVisibility(View.GONE);
        root.addView(playback, new FrameLayout.LayoutParams(-1, -1));

        picture = new SurfaceView(this);
        playback.addView(picture, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        touch = new TouchInput(pad, picture);
        picture.setOnTouchListener(touch);
        picture.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { startStream(holder); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { if (inPlayback) showControls("映像の表示が終了しました"); }
        });
        playback.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitPicture());

        // Optional unobtrusive mini stats badge (off by default, pass-through touches).
        miniStats = label("", 11, 0xddeff4f9);
        miniStats.setPadding(dp(8), dp(3), dp(8), dp(3));
        miniStats.setBackground(background(0x77111820, 10));
        miniStats.setVisibility(View.GONE);
        miniStats.setClickable(false);
        miniStats.setFocusable(false);
        var miniParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        miniParams.setMargins(dp(10), dp(8), 0, 0);
        playback.addView(miniStats, miniParams);

        // Subtle top-center handle shown while the HUD is hidden.
        hudHandle = new FrameLayout(this);
        hudHandle.setContentDescription("配信メニューを開く");
        hudHandle.setVisibility(View.GONE);
        hudHandle.setOnClickListener(v -> showHudTemporarily(AUTO_HIDE_MANUAL_MS));
        var handlePill = label("≡", 13, 0xbbeff4f9);
        handlePill.setGravity(Gravity.CENTER);
        handlePill.setBackground(background(0x661c2732, 10));
        hudHandle.addView(handlePill, new FrameLayout.LayoutParams(dp(44), dp(18), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        var handleParams = new FrameLayout.LayoutParams(dp(72), dp(30), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        handleParams.topMargin = dp(4);
        playback.addView(hudHandle, handleParams);

        // Brief non-blocking pill toast for controller mode switching.
        playbackToast = label("", 13, TEXT);
        playbackToast.setTypeface(Typeface.DEFAULT_BOLD);
        playbackToast.setPadding(dp(14), dp(6), dp(14), dp(6));
        playbackToast.setBackground(background(0xcc1c2732, 16));
        playbackToast.setVisibility(View.GONE);
        playbackToast.setClickable(false);
        playbackToast.setFocusable(false);
        var toastParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        toastParams.topMargin = dp(36);
        playback.addView(playbackToast, toastParams);

        // Floating top HUD bar (auto-hides during playback, never covers Windows taskbar).
        playbackOverlay = column();
        playbackOverlay.setPadding(dp(12), dp(8), dp(12), dp(6));
        playbackOverlay.setBackground(background(0xe01c2732, 14));
        streamState = label("接続中", 13, TEXT);
        streamState.setGravity(Gravity.CENTER_HORIZONTAL);
        playbackOverlay.addView(streamState);

        var toolbar = actions(playbackOverlay);
        var barMargin = new LinearLayout.LayoutParams(-2, -2);
        barMargin.topMargin = dp(4);
        toolbar.setLayoutParams(barMargin);
        playbackMode = label("マウス", 12, ACCENT);
        playbackMode.setPadding(0, 0, dp(10), 0);
        toolbar.addView(playbackMode);
        playbackHid = label("BT 停止中", 11, MUTED);
        playbackHid.setPadding(0, 0, dp(10), 0);
        toolbar.addView(playbackHid);
        toolbarButton(toolbar, "モード", () -> { pad.toggle(); resetHudAutoHide(); });
        toolbarButton(toolbar, "⌨", () -> { setHudVisible(false); virtualKeyboard.toggle(false); });
        switchMonitorButton = toolbarButton(toolbar, "画面切替", this::switchMonitor);
        switchMonitorButton.setVisibility(View.GONE);
        toolbarButton(toolbar, "割当", () -> { handler.removeCallbacks(hideHudTask); mouseMappingDialog(); });
        miniStatsButton = toolbarButton(toolbar, miniStatsEnabled ? "統計:ON" : "統計:OFF", () -> {
            miniStatsEnabled = !miniStatsEnabled;
            settings.edit().putBoolean("mini_stats", miniStatsEnabled).apply();
            miniStatsButton.setText(miniStatsEnabled ? "統計:ON" : "統計:OFF");
            updateMiniStatsVisibility();
            resetHudAutoHide();
        });
        toolbarButton(toolbar, "隠す", () -> setHudVisible(false));
        toolbarButton(toolbar, "終了", () -> showControls("配信を停止しました"));

        var overlayParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        overlayParams.setMargins(dp(12), dp(8), dp(12), 0);
        playback.addView(playbackOverlay, overlayParams);
    }

    private void buildControllerOnlyUi() {
        controllerOnly = column();
        controllerOnly.setBackgroundColor(BG);
        controllerOnly.setGravity(Gravity.CENTER);
        controllerOnly.setPadding(dp(24), dp(24), dp(24), dp(24));
        controllerOnly.setVisibility(View.GONE);
        root.addView(controllerOnly, new FrameLayout.LayoutParams(-1, -1));

        var card = column();
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setBackground(background(PANEL, 16));
        var cardParams = new LinearLayout.LayoutParams(-1, -2);
        cardParams.gravity = Gravity.CENTER_HORIZONTAL;
        controllerOnly.addView(card, cardParams);

        var heading = label("映像なしでPC操作（入力専用）", 20, TEXT);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(heading);

        controllerOnlyMode = label("マウス", 22, ACCENT);
        controllerOnlyMode.setTypeface(Typeface.DEFAULT_BOLD);
        var modeParams = new LinearLayout.LayoutParams(-1, -2);
        modeParams.topMargin = dp(8);
        card.addView(controllerOnlyMode, modeParams);

        controllerOnlyBt = label(rfcommInput ? rfcommState : "停止中", 14, MUTED);
        var btParams = new LinearLayout.LayoutParams(-1, -2);
        btParams.topMargin = dp(4);
        card.addView(controllerOnlyBt, btParams);

        var guide = label(
                "コントローラー入力をPCへ送信中です。\n"
                        + "・START ＋ SELECT 同時長押しでマウス ⇄ ゲームパッド切替\n"
                        + "・START 長押し（マウス時）または 戻る：ホームへ戻る",
                13, MUTED);
        var guideParams = new LinearLayout.LayoutParams(-1, -2);
        guideParams.topMargin = dp(12);
        guideParams.bottomMargin = dp(16);
        card.addView(guide, guideParams);

        var row = actions(card);
        action(row, "モード切替", pad::toggle, false);
        action(row, "ボタン割当", this::mouseMappingDialog, false);
        action(row, "ホームへ戻る", this::exitControllerOnly, true);
    }

    private void enterControllerOnly() {
        menuNavigation.cancel();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        controls.clearFocus();
        inControllerOnly = true;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        controls.setVisibility(View.GONE);
        controllerOnly.setVisibility(View.VISIBLE);
        rfcommUserDisconnected = false;
        ensureRfcommConnected(true);
    }

    private void exitControllerOnly() {
        if (!inControllerOnly) return;
        inControllerOnly = false;
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        controllerOnly.setVisibility(View.GONE);
        controls.setVisibility(View.VISIBLE);
        if (connectButton != null) connectButton.requestFocus();
        if (resumed) scanHosts();
    }

    private void setHudVisible(boolean visible) {
        handler.removeCallbacks(hideHudTask);
        hudVisible = visible;
        if (visible) {
            hudHandle.setVisibility(View.GONE);
            playbackOverlay.animate().cancel();
            playbackOverlay.setVisibility(View.VISIBLE);
            playbackOverlay.animate().alpha(1f).setDuration(140).start();
        } else {
            playbackOverlay.animate().cancel();
            playbackOverlay.animate().alpha(0f).setDuration(180).withEndAction(() -> {
                if (!hudVisible) {
                    playbackOverlay.setVisibility(View.GONE);
                    if (inPlayback && streamReady) hudHandle.setVisibility(View.VISIBLE);
                }
            }).start();
        }
        updateMiniStatsVisibility();
    }

    private void showHudTemporarily(long durationMs) {
        setHudVisible(true);
        if (inPlayback && streamReady) handler.postDelayed(hideHudTask, durationMs);
    }

    private void resetHudAutoHide() {
        if (inPlayback && streamReady && hudVisible) {
            handler.removeCallbacks(hideHudTask);
            handler.postDelayed(hideHudTask, AUTO_HIDE_MANUAL_MS);
        }
    }

    private void updateMiniStatsVisibility() {
        boolean show = inPlayback && streamReady && !hudVisible && miniStatsEnabled && miniStats.getText().length() > 0;
        miniStats.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showPlaybackToast(String text) {
        if (!inPlayback) return;
        handler.removeCallbacks(hideToastTask);
        playbackToast.animate().cancel();
        playbackToast.setText(text);
        playbackToast.setAlpha(0f);
        playbackToast.setVisibility(View.VISIBLE);
        playbackToast.animate().alpha(1f).setDuration(120).start();
        handler.postDelayed(hideToastTask, TOAST_MS);
    }

    private void scanHosts() {
        if (scanningHosts) return;
        scanningHosts = true;
        discoveryState.setText("LAN内のPCを検索中…");
        HostDiscovery.scanAsync(hosts -> handler.post(() -> {
            scanningHosts = false;
            discoveredList.removeAllViews();
            if (hosts.isEmpty()) {
                discoveryState.setText("自動検出なし（PC側で待ち受け開始後「PCを探す」を押すか、IPv4を手入力）");
                return;
            }
            discoveryState.setText("見つかったPC（タップですぐ接続）");
            for (HostDiscovery.FoundHost host : hosts) {
                boolean isReg = registered(host.fingerprintId());
                String tag = isReg ? "登録済み" : "初回はPCで承認";
                var button = new Button(this);
                button.setText(host.name() + " · " + host.address() + " (" + tag + ")");
                button.setTextSize(13);
                button.setAllCaps(false);
                button.setTextColor(TEXT);
                button.setBackground(focusableBackground(isReg ? 0xff244743 : 0xff2b3b4b, ACCENT, 10));
                button.setPadding(dp(12), dp(6), dp(12), dp(6));
                button.setOnClickListener(v -> {
                    settings.edit().putString("pin_for_" + host.address(), host.fingerprintId()).apply();
                    address.setText(host.address());
                    selectedFingerprint = host.fingerprintId();
                    manualPin = "";
                    refreshRegistrationState();
                    connectStream();
                });
                var params = new LinearLayout.LayoutParams(-1, dp(46));
                params.topMargin = dp(4);
                discoveredList.addView(button, params);
            }
        }));
    }

    private void savedHosts() {
        var hosts = settings.getStringSet("hosts", java.util.Collections.emptySet()).stream().sorted().toArray(String[]::new);
        if (hosts.length == 0) {
            menuDialog().setTitle("保存済みPC").setMessage("接続に成功したPCをここから選べます")
                    .setPositiveButton("閉じる", null).show();
            return;
        }
        menuDialog().setTitle("保存済みPC").setItems(hosts, (dialog, index) -> {
            String host = hosts[index];
            address.setText(host);
            selectedFingerprint = normalizeFingerprint(settings.getString("pin_for_" + host, ""));
            manualPin = "";
            refreshRegistrationState();
        }).setNegativeButton("閉じる", null).show();
    }

    private void manualPairDialog() {
        var panel = dialogPanel();
        var note = label("通常は入力不要です。古いPCホストへ接続する場合や指紋を固定したい場合に使います。", 12, MUTED);
        panel.addView(note);
        var fpField = field(panel, "SHA-256 指紋（空欄で初回自動取得）", selectedFingerprint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        var pinField = field(panel, "6桁のPIN（空欄でPC承認方式）", manualPin,
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        menuDialog().setTitle("手動設定（指紋・PIN）").setView(scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setNeutralButton("クリア", (d, w) -> {
                    selectedFingerprint = "";
                    manualPin = "";
                    refreshRegistrationState();
                })
                .setPositiveButton("適用", (d, w) -> {
                    selectedFingerprint = normalizeFingerprint(normalized(fpField));
                    manualPin = normalized(pinField).trim();
                    refreshRegistrationState();
                }).show();
    }

    private void connectStream() {
        String ip = normalized(address).trim();
        if (!validIp(ip)) { address.setError("PCのIPv4アドレスを入力してください"); return; }

        String sha = selectedFingerprint;
        if (!sha.isEmpty() && !sha.matches("[0-9a-f]{64}")) {
            networkState.setText("SHA-256指紋の形式が正しくありません（手動設定を確認してください）");
            return;
        }
        String code = manualPin;
        if (!code.isEmpty() && !code.matches("[0-9]{6}")) {
            networkState.setText("PINは6桁の数字で入力してください");
            return;
        }
        startPlayback(ip, sha, code);
    }

    private void connectUsb() {
        startPlayback("127.0.0.1", "", "");
    }

    private void startPlayback(String ip, String sha, String code) {
        menuNavigation.cancel();
        byte[] hash = sha.isEmpty() ? null : hexBytes(sha);
        boolean isRegistered = !sha.isEmpty() && registered(sha);
        pending = new StreamClient.Options(ip, sha, hash, code, isRegistered,
                settings.getInt("height", 1080), settings.getInt("fps", 60), settings.getInt("bitrate", 20),
                settings.getInt("monitor", -1), currentVideoCodec(),
                settings.getBoolean("adaptive_bitrate", false),
                settings.getBoolean("prefer_opus", true),
                settings.getBoolean("prefer_udp", true),
                settings.getBoolean("rumble", false));

        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        controls.clearFocus();
        inPlayback = true;
        streamReady = false;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        setPreferredRefreshRate(pending.fps());
        streamWidth = streamHeight = 0;
        streamState.setText("127.0.0.1".equals(ip) ? "USB-C で接続中…" : "接続中 · " + ip);
        miniStats.setText("");
        miniStats.setVisibility(View.GONE);
        playbackToast.setVisibility(View.GONE);
        controls.setVisibility(View.GONE);
        playback.setVisibility(View.VISIBLE);
        setHudVisible(true);
        fitPicture();
        immersive(true);
        if (!"127.0.0.1".equals(ip)) {
            rfcommUserDisconnected = false;
            ensureRfcommConnected(true);
        }
        if (picture.getHolder().getSurface().isValid()) startStream(picture.getHolder());
    }

    private void startStream(SurfaceHolder holder) {
        if (!inPlayback || pending == null || stream != null) return;
        var options = pending;
        stream = new StreamClient(options, holder.getSurface(), settings.getInt("volume", 70) / 100f,
                currentAudioBufferMs(), new StreamClient.Listener() {
            @Override public void status(String value) {
                handler.post(() -> {
                    if (pending != options) return;
                    streamState.setText(value);
                    if (!streamReady) setHudVisible(true);
                });
            }
            @Override public void stats(String full, String compact) {
                handler.post(() -> {
                    if (pending != options) return;
                    streamState.setText(full);
                    miniStats.setText(compact);
                    updateMiniStatsVisibility();
                });
            }
            @Override public void registered(String fingerprintId) {
                settings.edit().putBoolean("registered_" + fingerprintId, true).apply();
                rememberHost(options.address(), fingerprintId);
                handler.post(() -> {
                    if (pending == options) {
                        selectedFingerprint = fingerprintId;
                        refreshRegistrationState();
                    }
                });
            }
            @Override public void registrationRequired(String fingerprintId) {
                settings.edit().remove("registered_" + fingerprintId).apply();
                handler.post(() -> { if (pending == options) refreshRegistrationState(); });
            }
            @Override public void ready(int width, int height, String fingerprintId, int monitorCount, int activeMonitor, int videoCodec) {
                handler.post(() -> {
                    if (pending != options) return;
                    streamReady = true;
                    streamWidth = width;
                    streamHeight = height;
                    activeMonitorCount = Math.max(1, monitorCount);
                    activeMonitorIndex = Math.max(0, activeMonitor);
                    if (switchMonitorButton != null) {
                        switchMonitorButton.setVisibility(activeMonitorCount > 1 ? View.VISIBLE : View.GONE);
                        switchMonitorButton.setText("画面 " + (activeMonitorIndex + 1) + "/" + activeMonitorCount);
                    }
                    fitPicture();
                    streamState.setText(width + " × " + height + " · " + StreamMedia.codecName(videoCodec) + " 配信中");
                    selectedFingerprint = fingerprintId;
                    rememberHost(options.address(), fingerprintId);
                    manualPin = "";
                    refreshRegistrationState();
                    showHudTemporarily(AUTO_HIDE_INITIAL_MS);
                });
            }
            @Override public void rumble(int left, int right) {
                if (haptics != null) haptics.rumble(left, right);
            }
            @Override public void closed(String reason) { handler.post(() -> { if (pending == options) showControls(reason); }); }
        });
        touch.stream(stream);
        pad.setStreamClient(stream, stream.isUsb());
        stream.start();
    }

    private void switchMonitor() {
        if (!inPlayback || pending == null) return;
        int next = (activeMonitorIndex + 1) % Math.max(2, activeMonitorCount);
        settings.edit().putInt("monitor", next).apply();
        showQuality();
        var nextOptions = pending.withMonitor(next);
        pending = nextOptions;
        streamReady = false;
        touch.stream(null);
        pad.setStreamClient(null, false);
        if (stream != null) { stream.close(); stream = null; }
        streamState.setText("モニター" + (next + 1) + "へ切替中…");
        setHudVisible(true);
        handler.postDelayed(() -> {
            if (inPlayback && pending == nextOptions && stream == null && picture.getHolder().getSurface().isValid()) {
                startStream(picture.getHolder());
            }
        }, 200);
    }

    private void rememberHost(String ip, String fingerprintId) {
        if ("127.0.0.1".equals(ip)) return;
        var hosts = new HashSet<>(settings.getStringSet("hosts", java.util.Collections.emptySet()));
        hosts.add(ip);
        settings.edit().putString("last_pc", ip).putString("pin_for_" + ip, fingerprintId)
                .putStringSet("hosts", hosts).apply();
    }

    private boolean registered(String id) { return !id.isEmpty() && settings.getBoolean("registered_" + id, false); }

    private static String normalizeFingerprint(String value) {
        return value == null ? "" : value.replaceAll("[\\s:]", "").toLowerCase(Locale.ROOT);
    }

    private static byte[] hexBytes(String hex) {
        byte[] hash = new byte[hex.length() / 2];
        for (int index = 0; index < hash.length; index++) {
            hash[index] = (byte) Integer.parseInt(hex.substring(index * 2, index * 2 + 2), 16);
        }
        return hash;
    }

    private void refreshRegistrationState() {
        if (!manualPin.isEmpty()) {
            registrationState.setText("手動PIN設定済み（" + manualPin.length() + "桁）");
            registrationState.setTextColor(ACCENT);
        } else if (registered(selectedFingerprint)) {
            registrationState.setText("登録済み · PIN不要でワンタップ接続");
            registrationState.setTextColor(ACCENT);
        } else {
            registrationState.setText("初回はPC側で「承認して登録」を押すだけ（PIN不要）");
            registrationState.setTextColor(MUTED);
        }
    }

    private void showControls(String status) {
        handler.removeCallbacks(hideHudTask);
        handler.removeCallbacks(hideToastTask);
        inPlayback = false;
        streamReady = false;
        pending = null;
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        pad.setStreamClient(null, false);
        setPreferredRefreshRate(0f);
        touch.stream(null);
        if (stream != null) { stream.close(); stream = null; }
        playbackOverlay.animate().cancel();
        playbackToast.animate().cancel();
        playback.setVisibility(View.GONE);
        hudHandle.setVisibility(View.GONE);
        miniStats.setVisibility(View.GONE);
        playbackToast.setVisibility(View.GONE);
        controls.setVisibility(View.VISIBLE);
        networkState.setText(status);
        immersive(false);
        if (connectButton != null) connectButton.requestFocus();
        if (resumed) scanHosts();
    }

    private void setPreferredRefreshRate(float hz) {
        var attrs = getWindow().getAttributes();
        if (attrs.preferredRefreshRate != hz) {
            attrs.preferredRefreshRate = hz;
            getWindow().setAttributes(attrs);
        }
    }

    private void fitPicture() {
        if (playback.getWidth() == 0 || playback.getHeight() == 0) return;
        double ratio = streamHeight == 0 ? 16.0 / 9 : (double) streamWidth / streamHeight;
        int w = playback.getWidth(), h = playback.getHeight();
        if (w / (double) h > ratio) w = (int) (h * ratio);
        else h = (int) (w / ratio);
        var params = (FrameLayout.LayoutParams) picture.getLayoutParams();
        if (params.width != w || params.height != h) {
            params.width = w;
            params.height = h;
            picture.setLayoutParams(params);
        }
    }

    private void immersive(boolean enabled) {
        if (Build.VERSION.SDK_INT >= 30) {
            var controller = getWindow().getInsetsController();
            if (controller == null) return;
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (enabled) controller.hide(WindowInsets.Type.systemBars());
            else controller.show(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(enabled ? View.SYSTEM_UI_FLAG_FULLSCREEN |
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : 0);
        }
    }

    private void withBluetooth(Runnable action) {
        if (Build.VERSION.SDK_INT < 31) { action.run(); return; }
        var permissions = new ArrayList<String>();
        for (String permission : rfcommInput ? new String[] {Manifest.permission.BLUETOOTH_CONNECT}
                : new String[] {Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) permissions.add(permission);
        }
        if (!rfcommInput && Build.VERSION.SDK_INT >= 33 && !settings.getBoolean("notification_requested", false)) {
            settings.edit().putBoolean("notification_requested", true).apply();
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (permissions.isEmpty()) action.run();
        else {
            permissionAction = action;
            requestPermissions(permissions.toArray(new String[0]), BLUETOOTH_PERMISSION);
        }
    }

    private void setRfcommInput(boolean enabled) {
        if (rfcommInput == enabled) return;
        if (enabled) stopService(new Intent(this, HidService.class));
        else disconnectRfcomm();
        rfcommInput = enabled;
        settings.edit().putBoolean("rfcomm_input", enabled).apply();
        pad.setRfcommMode(enabled);
    }

    private void pairThroughSettings() {
        if (rfcommInput) startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
        else withBluetooth(this::pairBluetooth);
    }

    private void disconnectBluetooth() {
        if (rfcommInput) {
            rfcommUserDisconnected = true;
            handler.removeCallbacks(rfcommReconnectTask);
            disconnectRfcomm();
        } else hidCommand(HidService.DISCONNECT, null, false);
    }

    private void disconnectRfcomm() {
        rfcommAttempt++;
        rfcommConnecting = false;
        handler.removeCallbacks(rfcommReconnectTask);
        pad.setRfcommClient(null);
        if (rfcomm != null) { rfcomm.close(); rfcomm = null; }
        if (haptics != null) haptics.stop();
        rfcommState = "RFCOMM 切断済み";
    }

    private void connectRfcomm(BluetoothDevice device) {
        disconnectRfcomm();
        rfcommUserDisconnected = false;
        int attempt = rfcommAttempt;
        rfcommConnecting = true;
        rfcommState = "RFCOMM 接続中 · " + HidService.name(device);
        rfcomm = new RfcommClient(device, state -> handler.post(() -> {
            if (attempt != rfcommAttempt) return;
            rfcommState = state;
            if (rfcomm != null && rfcomm.ready()) {
                rfcommConnecting = false;
                rfcommAutoRetries = 0;
            } else if (state.startsWith("RFCOMM 切断")) {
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
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return;
        String lastAddr = settings.getString("rfcomm_last_pc", "");
        if (lastAddr.isEmpty()) return;
        var manager = getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        for (BluetoothDevice bonded : adapter.getBondedDevices()) {
            if (lastAddr.equals(bonded.getAddress())) {
                if (resetRetries) rfcommAutoRetries = 0;
                connectRfcomm(bonded);
                return;
            }
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != BLUETOOTH_PERMISSION) return;
        var action = permissionAction;
        permissionAction = null;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                (rfcommInput || checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED)) {
            if (action != null) action.run();
        } else menuDialog().setMessage("Bluetooth入力を使うには付近のデバイス権限を許可してください")
                .setPositiveButton("閉じる", null).show();
    }

    private BluetoothAdapter bluetoothAdapter() {
        var manager = getSystemService(BluetoothManager.class);
        var adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            menuDialog().setMessage(adapter == null ? "Bluetoothを利用できません" : "設定でBluetoothを有効にしてください")
                    .setPositiveButton("閉じる", null).show();
            return null;
        }
        return adapter;
    }

    private void pairBluetooth() {
        if (bluetoothAdapter() == null) return;
        hidCommand(HidService.PAIR, null, true);
        try {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                    .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120), DISCOVERABLE);
        } catch (RuntimeException error) {
            menuDialog().setMessage("AndroidのBluetooth設定を開き、Windowsからデバイスを追加してください")
                    .setPositiveButton("閉じる", null).show();
            handler.postDelayed(expirePairing, 120_000);
        }
    }

    private final Runnable expirePairing = () -> { if (HidService.current != null) HidService.current.cancelPairing(); };

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == DISCOVERABLE) {
            handler.removeCallbacks(expirePairing);
            if (result > 0) handler.postDelayed(expirePairing, result * 1000L);
            else expirePairing.run();
        }
    }

    private void chooseBluetooth(boolean register) {
        var adapter = bluetoothAdapter();
        if (adapter == null) return;
        List<BluetoothDevice> devices = new ArrayList<>(adapter.getBondedDevices());
        devices.sort(Comparator.comparing(HidService::name));
        if (devices.isEmpty()) {
            menuDialog().setMessage("Windowsとのペアリングを先に行ってください")
                    .setPositiveButton("ペアリング", (d, w) -> pairThroughSettings()).setNegativeButton("閉じる", null).show();
            return;
        }
        var registered = new HashSet<>(settings.getStringSet("rfcomm_pcs", java.util.Collections.emptySet()));
        if (rfcommInput && !register) devices.removeIf(device -> !registered.contains(device.getAddress()));
        if (devices.isEmpty()) {
            menuDialog().setMessage("ペアリング済みのPCをアプリに登録してください")
                    .setPositiveButton("PCを登録", (d, w) -> chooseBluetooth(true)).setNegativeButton("閉じる", null).show();
            return;
        }
        String[] names = new String[devices.size()];
        String last = settings.getString(rfcommInput ? "rfcomm_last_pc" : "bluetooth_pc", "");
        for (int i = 0; i < devices.size(); i++) {
            var device = devices.get(i);
            names[i] = HidService.name(device) + " · " + device.getAddress() + (device.getAddress().equals(last) ? " (前回)" : "");
        }
        menuDialog().setTitle(register ? "ペアリング済みPCを登録" : "Bluetooth接続先").setItems(names,
                (dialog, index) -> {
                    var device = devices.get(index);
                    if (rfcommInput) {
                        registered.add(device.getAddress());
                        settings.edit().putStringSet("rfcomm_pcs", registered).putString("rfcomm_last_pc", device.getAddress()).apply();
                        connectRfcomm(device);
                    } else hidCommand(HidService.CONNECT, device.getAddress(), true);
                })
                .setNegativeButton("閉じる", null).show();
    }

    private void hidCommand(String command, String device, boolean start) {
        if (!start && HidService.current == null) return;
        var intent = new Intent(this, HidService.class).setAction(command).putExtra("device", device);
        if (start) startForegroundService(intent);
        else startService(intent);
    }

    private int currentVideoCodec() {
        if (settings.contains("video_codec")) {
            int saved = settings.getInt("video_codec", StreamMedia.CODEC_AV1);
            if (saved == StreamMedia.CODEC_AV1 || saved == StreamMedia.CODEC_HEVC || saved == StreamMedia.CODEC_H264) {
                return saved;
            }
        }
        if (settings.getBoolean("prefer_hevc", false)) return StreamMedia.CODEC_HEVC;
        return StreamMedia.findAv1Decoder(1920, 1080, 60) != null ? StreamMedia.CODEC_AV1 : StreamMedia.CODEC_H264;
    }

    private int currentAudioBufferMs() {
        int saved = settings.getInt("audio_buffer_ms", -1);
        if (saved > 0) return StreamAudio.clampBufferMs(saved);
        return settings.getBoolean("prefer_audio", false)
                ? StreamAudio.DEFAULT_AUDIO_PRIORITY_MS
                : StreamAudio.DEFAULT_VIDEO_PRIORITY_MS;
    }

    private void qualityDialog() {
        var panel = dialogPanel();
        int initialAudioMs = currentAudioBufferMs();
        panel.addView(label("音声バッファ（遅延 ↔ 音切れ耐性）", 14, TEXT));
        var presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        var audioBuf = slider(panel, "開始バッファ (ms)", StreamAudio.MIN_BUFFER_MS, StreamAudio.MAX_BUFFER_MS, initialAudioMs);
        // Move preset buttons right above the slider for quick one-tap selection.
        panel.removeView(audioBuf);
        var sliderLabel = panel.getChildAt(panel.getChildCount() - 1);
        panel.removeView(sliderLabel);
        action(presetRow, "映像優先 35ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_VIDEO_PRIORITY_MS), false);
        action(presetRow, "バランス 60ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_BALANCED_MS), false);
        action(presetRow, "音声優先 100ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_AUDIO_PRIORITY_MS), false);
        panel.addView(presetRow);
        panel.addView(sliderLabel);
        panel.addView(audioBuf);
        panel.addView(label("小さいほど音の遅延が減り映像と揃います。音切れが出る場合は統計の「切」を見ながら少しずつ上げてください。", 12, MUTED));

        var resHeading = label("解像度", 14, TEXT);
        var resHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        resHeadingParams.topMargin = dp(8);
        panel.addView(resHeading, resHeadingParams);
        var resGroup = qualityChoices(panel, "height", 1080,
                new int[] {720, 1080, 1440}, new String[] {"720p", "1080p", "1440p"});
        panel.addView(label("1440pは2560×1440モニターでCPU縮小を省くゼロコピー配信になり低遅延です。", 12, MUTED));

        var fpsHeading = label("フレームレート (FPS)", 14, TEXT);
        var fpsHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        fpsHeadingParams.topMargin = dp(6);
        panel.addView(fpsHeading, fpsHeadingParams);
        var fpsGroup = qualityChoices(panel, "fps", 60,
                new int[] {30, 60, 90, 120}, new String[] {"30", "60", "90", "120"});
        var rate = slider(panel, "ビットレート (Mbps)", 10, 50, Math.min(50, settings.getInt("bitrate", 20)));
        var codecHeading = label("映像コーデック（非対応時は自動フォールバック）", 14, TEXT);
        var codecHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        codecHeadingParams.topMargin = dp(6);
        panel.addView(codecHeading, codecHeadingParams);
        var codecGroup = qualityChoicesWithCurrent(panel, currentVideoCodec(),
                new int[] {StreamMedia.CODEC_AV1, StreamMedia.CODEC_HEVC, StreamMedia.CODEC_H264},
                new String[] {"AV1優先", "HEVC優先", "H.264"});
        var opus = toggle(panel, "Opus 音声圧縮（Wi-Fi 帯域を約90%節約）", settings.getBoolean("prefer_opus", true));
        var udp = toggle(panel, "Wi-Fi 低遅延 UDP 転送（FEC パケット補正）", settings.getBoolean("prefer_udp", true));
        var adaptive = toggle(panel, "回線に合わせてビットレートを調整", settings.getBoolean("adaptive_bitrate", false));
        var monitorHeading = label("配信モニター", 14, TEXT);
        var monitorHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        monitorHeadingParams.topMargin = dp(6);
        panel.addView(monitorHeading, monitorHeadingParams);
        var monitorGroup = qualityChoices(panel, "monitor", -1,
                new int[] {-1, 0, 1}, new String[] {"PC設定", "モニター1", "モニター2"});
        var volume = slider(panel, "音量 (%)", 0, 100, settings.getInt("volume", 70));
        var showMini = toggle(panel, "配信中にミニ統計（FPS・遅延）を表示", miniStatsEnabled);
        menuDialog().setTitle("画質・音量・表示").setView(scroll(panel)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    int selectedAudioMs = StreamAudio.clampBufferMs(audioBuf.getProgress());
                    int selectedCodec = selectedQuality(codecGroup, currentVideoCodec());
                    miniStatsEnabled = showMini.isChecked();
                    settings.edit().putInt("height", selectedQuality(resGroup, 1080))
                            .putInt("fps", selectedQuality(fpsGroup, 60))
                            .putInt("bitrate", rate.getProgress()).putInt("monitor", selectedQuality(monitorGroup, -1))
                            .putInt("video_codec", selectedCodec)
                            .putBoolean("prefer_hevc", selectedCodec == StreamMedia.CODEC_HEVC)
                            .putBoolean("prefer_opus", opus.isChecked())
                            .putBoolean("prefer_udp", udp.isChecked())
                            .putBoolean("adaptive_bitrate", adaptive.isChecked())
                            .putInt("volume", volume.getProgress())
                            .putInt("audio_buffer_ms", selectedAudioMs)
                            .putBoolean("prefer_audio", selectedAudioMs >= 75)
                            .putBoolean("mini_stats", miniStatsEnabled).apply();
                    if (miniStatsButton != null) miniStatsButton.setText(miniStatsEnabled ? "統計:ON" : "統計:OFF");
                    if (stream != null) stream.volume(volume.getProgress() / 100f);
                    updateMiniStatsVisibility();
                    showQuality();
                }).show();
    }

    private void inputDialog() {
        var panel = dialogPanel();
        var dead = slider(panel, "スティックのデッドゾーン (%)", 0, 45, settings.getInt("dead", 15));
        var speed = slider(panel, "マウス速度", 1, 50, settings.getInt("speed", 14));
        var accel = slider(panel, "マウス加速カーブ (×0.1)", 10, 35, settings.getInt("accel", 20));
        var invert = toggle(panel, "スティックの上下を反転", settings.getBoolean("invert", false));
        var swap = toggle(panel, "A↔B と X↔Y を入れ替える", settings.getBoolean("swap", false));
        var rumble = toggle(panel, "コントローラー振動フィードバック（ランブル）", settings.getBoolean("rumble", false));
        panel.addView(label("START ＋ SELECT の同時長押しでモードを切り替えます。", 12, MUTED));
        menuDialog().setTitle("入力設定").setView(scroll(panel)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    settings.edit().putInt("dead", dead.getProgress()).putInt("speed", speed.getProgress())
                            .putInt("accel", accel.getProgress()).putBoolean("invert", invert.isChecked()).putBoolean("swap", swap.isChecked())
                            .putBoolean("rumble", rumble.isChecked())
                            .remove("modeKey").apply();
                    if (haptics != null) haptics.setEnabled(rumble.isChecked());
                    pad.configure(settings);
                }).show();
    }

    private void mouseMappingDialog() {
        var panel = dialogPanel();
        var note = label("マウスモード時の各ボタンにマウス操作・キー・ショートカットを割り当てられます。"
                + "\n※ Bluetooth HID でキーボードを使う場合は初回のみ OS ペアリングし直しが必要です（RFCOMM はそのまま利用可）。", 12, MUTED);
        panel.addView(note);

        var dpadHeading = label("十字キー一括切替", 13, TEXT);
        var dpadHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        dpadHeadingParams.topMargin = dp(8);
        panel.addView(dpadHeading, dpadHeadingParams);
        var dpadRow = actions(panel);
        var dpadArrowsBtn = new Button(this);
        var dpadWasdBtn = new Button(this);

        var buttons = MouseMapping.Button.values();
        var rows = new Button[buttons.length];
        Runnable refresh = () -> {
            var current = new MouseMapping(settings);
            boolean arrowsActive = current.isDpadPreset(false);
            boolean wasdActive = current.isDpadPreset(true);
            dpadArrowsBtn.setTextColor(arrowsActive ? BG : TEXT);
            dpadArrowsBtn.setBackgroundTintList(ColorStateList.valueOf(arrowsActive ? ACCENT : 0xff334353));
            dpadWasdBtn.setTextColor(wasdActive ? BG : TEXT);
            dpadWasdBtn.setBackgroundTintList(ColorStateList.valueOf(wasdActive ? ACCENT : 0xff334353));
            for (int i = 0; i < buttons.length; i++) {
                rows[i].setText(buttons[i].label + "  →  " + current.get(buttons[i]).label());
            }
        };

        setupDpadPresetButton(dpadRow, dpadArrowsBtn, "↑↓←→（矢印）", () -> {
            MouseMapping.applyDpadPreset(settings, false);
            pad.configure(settings);
            refresh.run();
        });
        setupDpadPresetButton(dpadRow, dpadWasdBtn, "WASD", () -> {
            MouseMapping.applyDpadPreset(settings, true);
            pad.configure(settings);
            refresh.run();
        });

        for (int i = 0; i < buttons.length; i++) {
            final MouseMapping.Button target = buttons[i];
            var rowButton = new Button(this);
            rowButton.setTextSize(13);
            rowButton.setAllCaps(false);
            rowButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            rowButton.setPadding(dp(12), dp(6), dp(12), dp(6));
            rowButton.setTextColor(TEXT);
            rowButton.setBackgroundTintList(ColorStateList.valueOf(0xff2b3b4b));
            rowButton.setOnClickListener(v -> chooseMappingCategory(target, refresh));
            var params = new LinearLayout.LayoutParams(-1, dp(46));
            params.topMargin = dp(4);
            panel.addView(rowButton, params);
            rows[i] = rowButton;
        }
        refresh.run();

        var dialog = menuDialog()
                .setTitle("マウスモードのボタン割当")
                .setView(scroll(panel))
                .setNeutralButton("初期設定に戻す", (d, w) -> {
                    MouseMapping.resetDefaults(settings);
                    pad.configure(settings);
                    mouseMappingDialog();
                })
                .setPositiveButton("閉じる", null)
                .create();
        dialog.setOnDismissListener(d -> {
            if (inPlayback) {
                immersive(true);
                resetHudAutoHide();
            }
        });
        dialog.show();
    }

    private void setupDpadPresetButton(LinearLayout row, Button button, String text, Runnable click) {
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setOnClickListener(v -> click.run());
        var params = new LinearLayout.LayoutParams(0, dp(44), 1);
        params.rightMargin = dp(4);
        params.bottomMargin = dp(6);
        row.addView(button, params);
    }

    private void chooseMappingCategory(MouseMapping.Button target, Runnable onChanged) {
        var categories = MouseMapping.categories();
        String[] titles = new String[categories.size()];
        for (int i = 0; i < categories.size(); i++) titles[i] = categories.get(i).title();
        menuDialog().setTitle(target.label + " の割当カテゴリ")
                .setItems(titles, (d, index) -> chooseMappingAction(target, categories.get(index), onChanged))
                .setNegativeButton("戻る", null)
                .show();
    }

    private void chooseMappingAction(MouseMapping.Button target, MouseMapping.Category category, Runnable onChanged) {
        var actions = category.actions();
        String[] labels = new String[actions.size()];
        for (int i = 0; i < actions.size(); i++) labels[i] = actions.get(i).label();
        menuDialog().setTitle(target.label + " · " + category.title())
                .setItems(labels, (d, index) -> {
                    MouseMapping.save(settings, target, actions.get(index));
                    pad.configure(settings);
                    onChanged.run();
                })
                .setNegativeButton("戻る", null)
                .show();
    }

    private void showQuality() {
        int mon = settings.getInt("monitor", -1);
        String monLabel = mon < 0 ? "" : " · モニター" + (mon + 1);
        int codecVal = currentVideoCodec();
        String codec = " · " + StreamMedia.codecName(codecVal) + (codecVal == StreamMedia.CODEC_H264 ? "" : "優先");
        String audioTag = settings.getBoolean("prefer_opus", true) ? "Opus" : "PCM";
        String udpTag = settings.getBoolean("prefer_udp", true) ? "/UDP" : "";
        quality.setText(settings.getInt("height", 1080) + "p / " + settings.getInt("fps", 60) + " FPS / "
                + settings.getInt("bitrate", 20) + " Mbps" + codec + " · " + audioTag + udpTag
                + " " + currentAudioBufferMs() + "ms" + monLabel);
    }

    private void showMode(String mode) {
        modeState.setText(mode);
        playbackMode.setText(mode);
        if (controllerOnlyMode != null) controllerOnlyMode.setText(mode);
        if (inPlayback && !hudVisible) showPlaybackToast(mode + "モード");
    }

    private final Runnable showBluetooth = new Runnable() {
        @Override public void run() {
            var hid = HidService.current;
            String stateText = rfcommInput ? rfcommState : hid == null ? "停止中" : hid.state();
            hidState.setText(stateText);
            if (controllerOnlyBt != null) controllerOnlyBt.setText(stateText);
            if (stream != null && stream.ready() && stream.isUsb()) {
                playbackHid.setText("USB-C 入力");
            } else if (rfcommInput) {
                boolean btOk = rfcomm != null && rfcomm.ready();
                playbackHid.setText(btOk ? "RFCOMM 接続済み" : (stream != null && stream.ready() ? "Wi-Fi 入力" : "RFCOMM 未接続"));
            } else {
                boolean btOk = hid != null && hid.connected();
                playbackHid.setText(btOk ? "BT 接続済み" : (stream != null && stream.ready() ? "Wi-Fi 入力" : (hid == null ? "BT 停止中" : "BT 未接続")));
            }
            handler.postDelayed(this, 350);
        }
    };

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        pad.start();
        handler.post(showBluetooth);
        if (!inPlayback && !inControllerOnly) scanHosts();
        if (!rfcommUserDisconnected) ensureRfcommConnected(true);
    }

    @Override protected void onPause() {
        resumed = false;
        menuNavigation.cancel();
        handler.removeCallbacks(rfcommReconnectTask);
        pad.stop();
        touch.cancel();
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        handler.removeCallbacks(showBluetooth);
        if (inPlayback) showControls("アプリがバックグラウンドに移ったため配信を停止しました");
        if (inControllerOnly) exitControllerOnly();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (haptics != null) haptics.stop();
        disconnectRfcomm();
        getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) {
            if (menuNavigation != null) menuNavigation.cancel();
            if (pad != null) { pad.release(); touch.cancel(); }
        }
    }

    @Override public void onBackPressed() {
        if (virtualKeyboard != null && virtualKeyboard.isVisible()) {
            virtualKeyboard.hide();
            return;
        }
        if (inPlayback) {
            if (streamReady && !hudVisible) showHudTemporarily(AUTO_HIDE_MANUAL_MS);
            else showControls("配信を停止しました");
        } else if (inControllerOnly) {
            exitControllerOnly();
        } else super.onBackPressed();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (virtualKeyboard != null && virtualKeyboard.handleKeyEvent(event)) return true;
        if (pad.key(event)) return true;
        if (!inPlayback && !inControllerOnly && event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.getAction() == KeyEvent.ACTION_UP) onBackPressed();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (virtualKeyboard != null && virtualKeyboard.handleMotionEvent(event)) return true;
        if (pad.motion(event)) return true;
        if (!inPlayback && !inControllerOnly && menuNavigation.handle(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }
    @Override public void onInputDeviceAdded(int id) { }
    @Override public void onInputDeviceChanged(int id) { pad.deviceRemoved(id); }
    @Override public void onInputDeviceRemoved(int id) { pad.deviceRemoved(id); }

    private static boolean validIp(String value) {
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }

    private static String normalized(EditText field) {
        return Normalizer.normalize(field.getText(), Normalizer.Form.NFKC);
    }

    private LinearLayout panel(LinearLayout parent, String heading) {
        var view = column();
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
        var layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(16);
        view.setBackground(background(PANEL, 15));
        parent.addView(view, layout);
        var text = label(heading, 19, TEXT);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        view.addView(text);
        return view;
    }

    private LinearLayout column() { var result = new LinearLayout(this); result.setOrientation(LinearLayout.VERTICAL); return result; }
    private LinearLayout actions(LinearLayout parent) { var row = new LinearLayout(this); row.setGravity(Gravity.CENTER_VERTICAL); parent.addView(row); return row; }
    private LinearLayout dialogPanel() { var view = column(); view.setPadding(dp(20), dp(10), dp(20), dp(14)); return view; }
    private ScrollView scroll(LinearLayout panel) { var view = new ScrollView(this); view.addView(panel); return view; }

    private AlertDialog.Builder menuDialog() {
        return new AlertDialog.Builder(this) {
            @Override public AlertDialog create() {
                var dialog = super.create();
                dialog.setOnShowListener(ignored -> {
                    var window = dialog.getWindow();
                    if (window == null) return;
                    var decor = window.getDecorView();
                    var navigation = new ControllerMenuNavigation(decor, dialog::dispatchKeyEvent);
                    decor.setOnGenericMotionListener((view, event) -> navigation.handle(event));
                });
                return dialog;
            }
        };
    }

    private RadioButton addRoute(RadioGroup group, String name) {
        var option = new RadioButton(this);
        option.setId(View.generateViewId());
        option.setText(name);
        option.setMinHeight(dp(48));
        group.addView(option, new RadioGroup.LayoutParams(0, -2, 1));
        return option;
    }

    private RadioGroup qualityChoices(LinearLayout panel, String key, int defaultValue, int[] values, String[] labels) {
        return qualityChoicesWithCurrent(panel, settings.getInt(key, defaultValue), values, labels);
    }

    private RadioGroup qualityChoicesWithCurrent(LinearLayout panel, int saved, int[] values, String[] labels) {
        var group = new RadioGroup(this);
        group.setOrientation(RadioGroup.HORIZONTAL);
        int checkedId = View.NO_ID, fallbackId = View.NO_ID;
        for (int i = 0; i < values.length; i++) {
            var button = addRoute(group, labels[i]);
            button.setTag(values[i]);
            if (values[i] == saved) checkedId = button.getId();
            if (fallbackId == View.NO_ID) fallbackId = button.getId();
        }
        group.check(checkedId == View.NO_ID ? fallbackId : checkedId);
        panel.addView(group);
        return group;
    }

    private static int selectedQuality(RadioGroup group, int defaultValue) {
        var selected = group.findViewById(group.getCheckedRadioButtonId());
        return selected != null && selected.getTag() instanceof Integer value ? value : defaultValue;
    }

    private TextView label(String text, int size, int color) {
        var view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private EditText field(LinearLayout parent, String hint, String value, int type) {
        var view = new EditText(this);
        view.setSingleLine(true);
        view.setInputType(type);
        view.setTextSize(15);
        view.setText(value);
        view.setHint(hint);
        view.setContentDescription(hint);
        view.setTextColor(TEXT);
        view.setHintTextColor(MUTED);
        view.setBackgroundTintList(ColorStateList.valueOf(0xff526375));
        parent.addView(view, new LinearLayout.LayoutParams(-1, dp(48)));
        return view;
    }

    private Button toolbarButton(LinearLayout parent, String text, Runnable click) {
        var button = new Button(this);
        button.setText(text);
        button.setTextSize(11);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setBackgroundTintList(ColorStateList.valueOf(0xff334353));
        button.setMinimumWidth(dp(44));
        button.setMinimumHeight(dp(36));
        button.setPadding(dp(8), dp(2), dp(8), dp(2));
        button.setOnClickListener(v -> click.run());
        var params = new LinearLayout.LayoutParams(-2, dp(36));
        params.leftMargin = dp(4);
        parent.addView(button, params);
        return button;
    }

    private Button action(LinearLayout parent, String text, Runnable click, boolean primary) {
        var button = new Button(this);
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTextColor(primary ? BG : TEXT);
        button.setBackground(focusableBackground(primary ? ACCENT : 0xff334353, primary ? 0xffffffff : ACCENT, 10));
        button.setPadding(dp(10), dp(6), dp(10), dp(6));
        button.setOnClickListener(v -> click.run());
        var layout = new LinearLayout.LayoutParams(parent.getOrientation() == LinearLayout.HORIZONTAL ? 0 : -1, dp(48), 1);
        layout.rightMargin = dp(6);
        layout.topMargin = dp(4);
        layout.bottomMargin = dp(4);
        parent.addView(button, layout);
        return button;
    }

    private StateListDrawable focusableBackground(int fillColor, int focusStrokeColor, int radius) {
        var focused = background(fillColor, radius);
        focused.setStroke(dp(3), focusStrokeColor);
        var pressed = background(fillColor & 0xccffffff, radius);
        var normal = background(fillColor, radius);
        var states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_pressed}, pressed);
        states.addState(new int[] {android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    private Switch toggle(LinearLayout layout, String text, boolean checked) {
        var control = new Switch(this);
        control.setText(text);
        control.setChecked(checked);
        control.setMinHeight(dp(48));
        layout.addView(control);
        return control;
    }

    private SeekBar slider(LinearLayout layout, String title, int min, int max, int value) {
        var text = label(title + " · " + value, 15, TEXT);
        layout.addView(text);
        var bar = new SeekBar(this);
        bar.setMin(min);
        bar.setMax(max);
        bar.setProgress(value);
        bar.setContentDescription(title);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int progress, boolean user) { text.setText(title + " · " + progress); }
            @Override public void onStartTrackingTouch(SeekBar view) { }
            @Override public void onStopTrackingTouch(SeekBar view) { }
        });
        layout.addView(bar, new LinearLayout.LayoutParams(-1, dp(42)));
        return bar;
    }

    private GradientDrawable background(int color, int radius) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
