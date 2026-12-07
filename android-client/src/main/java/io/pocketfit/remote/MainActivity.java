package io.pocketfit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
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
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

public final class MainActivity extends Activity implements InputManager.InputDeviceListener {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private RemotePrefs prefs;
    private UiKit ui;
    private SettingsDialogs dialogs;
    private PadInput pad;
    private HapticFeedback haptics;
    private BluetoothController bluetooth;
    private PlaybackOverlayController playbackUi;
    private VirtualKeyboardOverlay virtualKeyboard;
    private ControllerMenuNavigation menuNavigation;
    private WifiManager.WifiLock wifiLock;

    private StreamClient stream;
    private AlertDialog lanInputDialog;
    private boolean lanInputOffered;
    private StreamClient.Options pending;
    private FrameLayout root;
    private ScrollView controls;
    private LinearLayout discoveredList, controllerOnly;
    private TextView networkState, registrationState, discoveryState, hidState;
    private TextView modeState, controllerOnlyMode, controllerOnlyBt, inputSample, quality;
    private Button connectButton;
    private EditText address;

    private String selectedFingerprint = "", manualPin = "";
    private int activeMonitorIndex, activeMonitorCount = 1;
    private boolean inPlayback, inControllerOnly, streamReady, scanningHosts, resumed;

    private final Runnable showBluetooth = new Runnable() {
        @Override public void run() {
            String stateText = bluetooth.currentStateText();
            hidState.setText(stateText);
            if (controllerOnlyBt != null) controllerOnlyBt.setText(stateText);
            boolean usingLanInput = pad.usingLanInput();
            checkLanInputFallback(usingLanInput);
            playbackUi.setInputStateText(bluetooth.playbackInputText(stream, usingLanInput));
            handler.postDelayed(this, 350);
        }
    };

    private void checkLanInputFallback(boolean usingLanInput) {
        if (!inPlayback || !streamReady || stream == null || !stream.ready() || stream.isUsb()
                || bluetooth.inputConnected()) {
            resetLanInputPrompt();
            return;
        }
        if (usingLanInput || lanInputOffered || bluetooth.inputConnecting() || !hasWindowFocus()) return;
        lanInputOffered = true;
        var candidate = stream;
        lanInputDialog = ui.menuDialog()
                .setTitle("LAN 経由で操作しますか？")
                .setMessage("Bluetooth が未接続です。コントローラー入力を配信先の PC に送れます。")
                .setNegativeButton("送らない", null)
                .setPositiveButton("LAN で操作", (dialog, which) -> {
                    if (inPlayback && stream == candidate) pad.allowLanInput(candidate);
                }).create();
        lanInputDialog.setOnDismissListener(dialog -> {
            if (lanInputDialog == dialog) lanInputDialog = null;
            if (inPlayback && resumed) playbackUi.immersive(true);
        });
        lanInputDialog.show();
    }

    private void resetLanInputPrompt() {
        lanInputOffered = false;
        if (lanInputDialog != null) lanInputDialog.dismiss();
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = new RemotePrefs(this);
        ui = new UiKit(this);
        dialogs = new SettingsDialogs(ui, prefs);
        menuNavigation = new ControllerMenuNavigation(getWindow().getDecorView(), super::dispatchKeyEvent);
        haptics = new HapticFeedback(this);
        haptics.setEnabled(prefs.rumble());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        pad = new PadInput(prefs.raw(), this::onModeChanged, () -> {
            if (inPlayback) showControls("配信を停止しました");
            else if (inControllerOnly) exitControllerOnly();
        }, value -> inputSample.setText(value));
        pad.setForwardingEnabled(false);
        bluetooth = new BluetoothController(this, ui, prefs, handler, pad, haptics);

        buildUi();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBackAction);
        }
        getSystemService(InputManager.class).registerInputDeviceListener(this, handler);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(UiKit.BG);
        controls = new ScrollView(this);
        controls.setFillViewport(true);
        if (Build.VERSION.SDK_INT >= 30) {
            controls.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        root.addView(controls, new FrameLayout.LayoutParams(-1, -1));

        var form = ui.column();
        form.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(24));
        controls.addView(form);

        var titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.BOTTOM);
        var title = ui.label("Pocket Fit Remote", 29, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title);
        String ver = appVersionName();
        if (!ver.isEmpty()) {
            var versionView = ui.label("v" + ver, 14, UiKit.MUTED);
            var versionParams = new LinearLayout.LayoutParams(-2, -2);
            versionParams.leftMargin = ui.dp(10);
            versionParams.bottomMargin = ui.dp(4);
            titleRow.addView(versionView, versionParams);
        }
        form.addView(titleRow);

        buildConnectionPanel(form);
        buildBluetoothPanel(form);
        buildControllerPanel(form);

        playbackUi = new PlaybackOverlayController(this, ui, handler, pad, prefs.miniStats(),
                new PlaybackOverlayController.Callbacks() {
                    @Override public void onSurfaceCreated(SurfaceHolder holder) { startStream(holder); }
                    @Override public void onSurfaceDestroyed() { if (inPlayback) showControls("映像の表示が終了しました"); }
                    @Override public void onToggleMode() { pad.toggle(); }
                    @Override public void onToggleKeyboard() { virtualKeyboard.toggle(); }
                    @Override public void onSwitchMonitor() { switchMonitor(); }
                    @Override public void onOpenMapping() { openMouseMappingDialog(); }
                    @Override public void onToggleMiniStats(boolean enabled) { prefs.setMiniStats(enabled); }
                    @Override public void onStopPlayback() { showControls("配信を停止しました"); }
                });
        root.addView(playbackUi.view(), new FrameLayout.LayoutParams(-1, -1));
        buildControllerOnlyUi();

        virtualKeyboard = new VirtualKeyboardOverlay(this,
                (mods, hid, vk) -> pad.sendKeyTap(mods, hid, vk),
                () -> pad.setKeyboardOverlayActive(virtualKeyboard.isVisible()));
        root.addView(virtualKeyboard.view(), new FrameLayout.LayoutParams(-1, -1));
        pad.setKeyboardToggleListener(() -> {
            if (inPlayback || inControllerOnly) {
                if (inPlayback && playbackUi.isHudVisible()) playbackUi.setHudVisible(false);
                virtualKeyboard.toggle();
            }
        });
        pad.setMouseProfileToggleListener(() -> {
            if (inPlayback || inControllerOnly) toggleMouseProfile();
        });
        pad.setMouseLayerListener(playbackUi::setMouseLayer);
        refreshModeLabels();
        setContentView(root);
        if (connectButton != null) connectButton.requestFocus();
    }

    private void buildConnectionPanel(LinearLayout form) {
        var connection = ui.panel(form, "PC配信");
        networkState = ui.label("未接続", 14, UiKit.MUTED);
        connection.addView(networkState);

        discoveryState = ui.label("同じLAN内のPCを自動検索します", 12, UiKit.MUTED);
        var discoveryMargin = new LinearLayout.LayoutParams(-1, -2);
        discoveryMargin.topMargin = ui.dp(6);
        connection.addView(discoveryState, discoveryMargin);

        discoveredList = ui.column();
        connection.addView(discoveredList);

        String last = prefs.lastPc();
        selectedFingerprint = prefs.fingerprintForHost(last);
        address = ui.field(connection, "PCのIPv4アドレス（または上のPCをタップ）", last,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                selectedFingerprint = prefs.fingerprintForHost(UiKit.normalized(address).trim());
                manualPin = "";
                refreshRegistrationState();
            }
        });

        registrationState = ui.label("", 13, UiKit.ACCENT);
        var regParams = new LinearLayout.LayoutParams(-1, -2);
        regParams.bottomMargin = ui.dp(6);
        connection.addView(registrationState, regParams);
        refreshRegistrationState();

        var primaryRow = ui.actions(connection);
        ui.action(primaryRow, "PCを探す", this::scanHosts, false);
        ui.action(primaryRow, "USB接続", () -> startPlayback(Wire.USB_LOOPBACK_HOST, "", ""), false);
        connectButton = ui.action(primaryRow, "配信に接続", this::connectStream, true);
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

        var secondaryRow = ui.actions(connection);
        ui.action(secondaryRow, "保存済みPC", () -> dialogs.showSavedHosts(host -> {
            address.setText(host);
            selectedFingerprint = prefs.fingerprintForHost(host);
            manualPin = "";
            refreshRegistrationState();
        }), false);
        ui.action(secondaryRow, "手動設定", () -> dialogs.showManualPair(selectedFingerprint, manualPin, (fp, pin) -> {
            selectedFingerprint = fp;
            manualPin = pin;
            refreshRegistrationState();
        }), false);
        ui.action(secondaryRow, "配信ログ", dialogs::showSessionLogs, false);

        quality = ui.label("", 14, UiKit.MUTED);
        var qParams = new LinearLayout.LayoutParams(-1, -2);
        qParams.topMargin = ui.dp(6);
        connection.addView(quality, qParams);
        ui.action(connection, "画質・音量・表示", () -> dialogs.showQuality(playbackUi.isMiniStatsEnabled(), (miniEnabled, vol) -> {
            playbackUi.setMiniStatsEnabled(miniEnabled);
            if (stream != null) stream.volume(vol / 100f);
            showQuality();
        }), false);
        showQuality();
    }

    private void buildBluetoothPanel(LinearLayout form) {
        var btPanel = ui.panel(form, "Bluetooth入力");
        hidState = ui.label(bluetooth.currentStateText(), 14, UiKit.MUTED);
        btPanel.addView(hidState);
        var bluetoothActions = ui.actions(btPanel);
        ui.action(bluetoothActions, "OSペアリング", bluetooth::pairThroughSettings, false);
        ui.action(bluetoothActions, "PCを選択・再接続", () -> bluetooth.chooseDevice(false), true);
        var disconnectActions = ui.actions(btPanel);
        Button registerPc = ui.action(disconnectActions, "ペアリング済みPCを登録", () -> bluetooth.chooseDevice(true), false);
        registerPc.setVisibility(bluetooth.isRfcommInput() ? View.VISIBLE : View.GONE);
        ui.action(disconnectActions, "Bluetooth切断", bluetooth::disconnect, false);
        var routes = new RadioGroup(this);
        routes.setOrientation(RadioGroup.HORIZONTAL);
        var rfcommOption = ui.addRoute(routes, "RFCOMM");
        var hidOption = ui.addRoute(routes, "Bluetooth HID");
        routes.check(bluetooth.isRfcommInput() ? rfcommOption.getId() : hidOption.getId());
        btPanel.addView(routes);
        routes.setOnCheckedChangeListener((view, selected) -> {
            boolean useRfcomm = selected == rfcommOption.getId();
            bluetooth.setRfcommInput(useRfcomm);
            registerPc.setVisibility(useRfcomm ? View.VISIBLE : View.GONE);
        });
    }

    private void buildControllerPanel(LinearLayout form) {
        var input = ui.panel(form, "コントローラー");
        modeState = ui.label("マウス(十字)", 15, UiKit.ACCENT);
        input.addView(modeState);
        inputSample = ui.label("入力待ち", 13, UiKit.MUTED);
        inputSample.setTypeface(Typeface.MONOSPACE);
        input.addView(inputSample);
        var inputActions = ui.actions(input);
        ui.action(inputActions, "モード切替", pad::toggle, false);
        ui.action(inputActions, "入力設定", () -> dialogs.showInput(haptics, pad), false);
        var inputExtra = ui.actions(input);
        ui.action(inputExtra, "マウスボタン割当", this::openMouseMappingDialog, false);
        ui.action(inputExtra, "映像なしでPC操作", this::enterControllerOnly, true);
    }

    private void buildControllerOnlyUi() {
        controllerOnly = ui.column();
        controllerOnly.setBackgroundColor(UiKit.BG);
        controllerOnly.setGravity(Gravity.CENTER);
        controllerOnly.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        controllerOnly.setVisibility(View.GONE);
        root.addView(controllerOnly, new FrameLayout.LayoutParams(-1, -1));

        var card = ui.column();
        card.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(18));
        card.setBackground(ui.background(UiKit.PANEL, 16));
        var cardParams = new LinearLayout.LayoutParams(-1, -2);
        cardParams.gravity = Gravity.CENTER_HORIZONTAL;
        controllerOnly.addView(card, cardParams);

        var heading = ui.label("映像なしでPC操作（入力専用）", 20, UiKit.TEXT);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(heading);

        controllerOnlyMode = ui.label("マウス(十字)", 22, UiKit.ACCENT);
        controllerOnlyMode.setTypeface(Typeface.DEFAULT_BOLD);
        var modeParams = new LinearLayout.LayoutParams(-1, -2);
        modeParams.topMargin = ui.dp(8);
        card.addView(controllerOnlyMode, modeParams);

        controllerOnlyBt = ui.label(bluetooth.currentStateText(), 14, UiKit.MUTED);
        var btParams = new LinearLayout.LayoutParams(-1, -2);
        btParams.topMargin = ui.dp(4);
        card.addView(controllerOnlyBt, btParams);

        var guide = ui.label(
                "コントローラー入力をPCへ送信中です。\n"
                        + "・START ＋ SELECT 同時長押しでマウス ⇄ ゲームパッド切替\n"
                        + "・RT ＋ START（初期設定）または 戻る：ホームへ戻る",
                13, UiKit.MUTED);
        var guideParams = new LinearLayout.LayoutParams(-1, -2);
        guideParams.topMargin = ui.dp(12);
        guideParams.bottomMargin = ui.dp(16);
        card.addView(guide, guideParams);

        var row = ui.actions(card);
        ui.action(row, "モード切替", pad::toggle, false);
        ui.action(row, "ボタン割当", this::openMouseMappingDialog, false);
        ui.action(row, "ホームへ戻る", this::exitControllerOnly, true);
    }

    private void openMouseMappingDialog() {
        new MouseMappingDialog(ui, prefs.raw(), pad, this::refreshModeLabels, () -> {
            if (inPlayback) {
                playbackUi.immersive(true);
                playbackUi.resetHudAutoHide();
            }
        }).show();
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
        bluetooth.reconnectIfNeededForSession();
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
                boolean isReg = prefs.isRegistered(host.fingerprintId());
                String tag = isReg ? "登録済み" : "初回はPCで承認";
                var button = new Button(this);
                button.setText(host.name() + " · " + host.address() + " (" + tag + ")");
                button.setTextSize(13);
                button.setAllCaps(false);
                button.setTextColor(UiKit.TEXT);
                button.setBackground(ui.focusableBackground(isReg ? 0xff244743 : 0xff2b3b4b, UiKit.ACCENT, 10));
                button.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
                button.setOnClickListener(v -> {
                    prefs.raw().edit().putString("pin_for_" + host.address(), host.fingerprintId()).apply();
                    address.setText(host.address());
                    selectedFingerprint = host.fingerprintId();
                    manualPin = "";
                    refreshRegistrationState();
                    connectStream();
                });
                var params = new LinearLayout.LayoutParams(-1, ui.dp(46));
                params.topMargin = ui.dp(4);
                discoveredList.addView(button, params);
            }
        }));
    }

    private void connectStream() {
        String ip = UiKit.normalized(address).trim();
        if (!Wire.validIp(ip)) { address.setError("PCのIPv4アドレスを入力してください"); return; }
        if (!selectedFingerprint.isEmpty() && !selectedFingerprint.matches("[0-9a-f]{64}")) {
            networkState.setText("SHA-256指紋の形式が正しくありません（手動設定を確認してください）");
            return;
        }
        if (!manualPin.isEmpty() && !manualPin.matches("[0-9]{6}")) {
            networkState.setText("PINは6桁の数字で入力してください");
            return;
        }
        startPlayback(ip, selectedFingerprint, manualPin);
    }

    private void startPlayback(String ip, String sha, String code) {
        menuNavigation.cancel();
        pending = prefs.buildStreamOptions(ip, sha, code);
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        controls.clearFocus();
        inPlayback = true;
        streamReady = false;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        controls.setVisibility(View.GONE);
        String initialStatus = Wire.USB_LOOPBACK_HOST.equals(ip) ? "USB-C で接続中…" : "接続中 · " + ip;
        playbackUi.enterPlayback(pending.fps(), initialStatus);
        if (!Wire.USB_LOOPBACK_HOST.equals(ip)) bluetooth.reconnectIfNeededForSession();
        if (playbackUi.surfaceHolder().getSurface().isValid()) startStream(playbackUi.surfaceHolder());
    }

    private void startStream(SurfaceHolder holder) {
        if (!inPlayback || pending == null || stream != null) return;
        var options = pending;
        stream = new StreamClient(options, holder.getSurface(), prefs.volume() / 100f,
                prefs.audioBufferMs(), new StreamClient.Listener() {
            @Override public void status(String value) {
                handler.post(() -> { if (pending == options) playbackUi.setStreamStatus(value); });
            }
            @Override public void stats(String full, String compact) {
                handler.post(() -> { if (pending == options) playbackUi.setStreamStats(full, compact); });
            }
            @Override public void registered(String fingerprintId) {
                prefs.markRegistered(fingerprintId);
                prefs.rememberHost(options.address(), fingerprintId);
                handler.post(() -> {
                    if (pending == options) {
                        selectedFingerprint = fingerprintId;
                        refreshRegistrationState();
                    }
                });
            }
            @Override public void registrationRequired(String fingerprintId) {
                prefs.clearRegistered(fingerprintId);
                handler.post(() -> { if (pending == options) refreshRegistrationState(); });
            }
            @Override public void ready(int width, int height, String fingerprintId, int monitorCount, int activeMonitor, int videoCodec) {
                handler.post(() -> {
                    if (pending != options) return;
                    streamReady = true;
                    activeMonitorCount = Math.max(1, monitorCount);
                    activeMonitorIndex = Math.max(0, activeMonitor);
                    playbackUi.markStreamReady(width, height, activeMonitorCount, activeMonitorIndex);
                    playbackUi.setStreamStatus(width + " × " + height + " · " + StreamMedia.codecName(videoCodec) + " 配信中");
                    selectedFingerprint = fingerprintId;
                    prefs.rememberHost(options.address(), fingerprintId);
                    manualPin = "";
                    refreshRegistrationState();
                });
            }
            @Override public void rumble(int left, int right) {
                if (haptics != null) haptics.rumble(left, right);
            }
            @Override public void sessionSummary(String summary) {
                SessionLogStore.append(MainActivity.this, summary);
            }
            @Override public void closed(String reason) {
                handler.post(() -> { if (pending == options) showControls(reason); });
            }
        });
        playbackUi.touch().stream(stream);
        pad.setStreamClient(stream, stream.isUsb());
        acquireWifiLowLatencyLock();
        stream.start();
    }

    @SuppressWarnings("deprecation")
    private void acquireWifiLowLatencyLock() {
        try {
            if (wifiLock == null) {
                var wm = getApplicationContext().getSystemService(WifiManager.class);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= 29
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "PocketFitRemote:LowLatency");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (RuntimeException ignored) { }
    }

    private void releaseWifiLowLatencyLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (RuntimeException ignored) { }
    }

    private void switchMonitor() {
        if (!inPlayback || pending == null) return;
        int next = (activeMonitorIndex + 1) % Math.max(2, activeMonitorCount);
        prefs.setMonitor(next);
        showQuality();
        var nextOptions = pending.withMonitor(next);
        pending = nextOptions;
        streamReady = false;
        resetLanInputPrompt();
        playbackUi.touch().stream(null);
        pad.setStreamClient(null, false);
        if (stream != null) { stream.close(); stream = null; }
        playbackUi.prepareMonitorSwitch("モニター" + (next + 1) + "へ切替中…");
        handler.postDelayed(() -> {
            if (inPlayback && pending == nextOptions && stream == null
                    && playbackUi.surfaceHolder().getSurface().isValid()) {
                startStream(playbackUi.surfaceHolder());
            }
        }, 200);
    }

    private void showControls(String status) {
        releaseWifiLowLatencyLock();
        inPlayback = false;
        resetLanInputPrompt();
        streamReady = false;
        pending = null;
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        pad.setStreamClient(null, false);
        if (stream != null) { stream.close(); stream = null; }
        playbackUi.exitPlayback();
        controls.setVisibility(View.VISIBLE);
        networkState.setText(status);
        if (connectButton != null) connectButton.requestFocus();
        if (resumed) scanHosts();
    }

    private void refreshRegistrationState() {
        if (!manualPin.isEmpty()) {
            registrationState.setText("手動PIN設定済み（" + manualPin.length() + "桁）");
            registrationState.setTextColor(UiKit.ACCENT);
        } else if (prefs.isRegistered(selectedFingerprint)) {
            registrationState.setText("登録済み · PIN不要でワンタップ接続");
            registrationState.setTextColor(UiKit.ACCENT);
        } else {
            registrationState.setText("初回はPC側で「承認して登録」を押すだけ（PIN不要）");
            registrationState.setTextColor(UiKit.MUTED);
        }
    }

    private void showQuality() {
        quality.setText(prefs.formatQualitySummary());
    }

    private void toggleMouseProfile() {
        MouseMapping.Profile current = MouseMapping.loadActiveProfile(prefs.raw());
        MouseMapping.Profile next = current.isWasd()
                ? MouseMapping.Profile.ARROWS : MouseMapping.loadWasdPreset(prefs.raw());
        MouseMapping.saveActiveProfile(prefs.raw(), next);
        pad.configure(prefs.raw());
        refreshModeLabels();
        if (inPlayback) playbackUi.showToast(next.toastLabel);
        else Toast.makeText(this, next.toastLabel, Toast.LENGTH_SHORT).show();
    }

    private void refreshModeLabels() {
        String shortText = pad.isMouseMode() ? pad.activeMouseProfile().shortLabel : "コントローラー";
        if (modeState != null) modeState.setText(shortText);
        if (playbackUi != null) playbackUi.setModeText(shortText);
        if (controllerOnlyMode != null) controllerOnlyMode.setText(shortText);
    }

    private void onModeChanged() {
        refreshModeLabels();
        if (inPlayback) {
            String toastText = pad.isMouseMode()
                    ? pad.activeMouseProfile().toastLabel : "コントローラーモード";
            playbackUi.showToast(toastText);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        bluetooth.onRequestPermissionsResult(request);
    }

    @SuppressWarnings("deprecation")
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        bluetooth.onActivityResult(request, result);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        pad.start();
        handler.post(showBluetooth);
        if (!inPlayback && !inControllerOnly) scanHosts();
        bluetooth.setResumed(true);
    }

    @Override protected void onPause() {
        resumed = false;
        menuNavigation.cancel();
        bluetooth.setResumed(false);
        pad.stop();
        playbackUi.touch().cancel();
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        handler.removeCallbacks(showBluetooth);
        if (inPlayback) showControls("アプリがバックグラウンドに移ったため配信を停止しました");
        if (inControllerOnly) exitControllerOnly();
        super.onPause();
    }

    @Override protected void onDestroy() {
        releaseWifiLowLatencyLock();
        if (haptics != null) haptics.stop();
        bluetooth.disconnectRfcomm();
        getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) {
            if (menuNavigation != null) menuNavigation.cancel();
            if (pad != null) { pad.release(); playbackUi.touch().cancel(); }
        }
    }

    private void handleBackAction() {
        if (virtualKeyboard != null && virtualKeyboard.isVisible()) {
            virtualKeyboard.hide();
            return;
        }
        if (inPlayback) {
            if (streamReady && !playbackUi.isHudVisible()) {
                playbackUi.showHudTemporarily(PlaybackOverlayController.AUTO_HIDE_MANUAL_MS);
            } else {
                showControls("配信を停止しました");
            }
        } else if (inControllerOnly) {
            exitControllerOnly();
        } else {
            finish();
        }
    }

    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        handleBackAction();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (virtualKeyboard != null && virtualKeyboard.handleKeyEvent(event)) return true;
        if (pad.key(event)) return true;
        if (!inPlayback && !inControllerOnly && event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.getAction() == KeyEvent.ACTION_UP) handleBackAction();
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

    @SuppressWarnings("deprecation")
    private String appVersionName() {
        try {
            var pm = getPackageManager();
            var info = Build.VERSION.SDK_INT >= 33
                    ? pm.getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0))
                    : pm.getPackageInfo(getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (PackageManager.NameNotFoundException ignored) {
            return "";
        }
    }
}
