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

import java.util.HashMap;
import java.util.Map;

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
    private TextView networkState, registrationState, discoveryState, wifiModeState, hidState;
    private TextView modeState, controllerOnlyMode, controllerOnlyBt, inputSample, quality;
    private Button modeNormalBtn, modeHotspotBtn, modeDualBtn;
    private EditText address;

    private final Map<String, HostDiscovery.FoundHost> discoveredByIp = new HashMap<>();
    private String selectedFingerprint = "", manualPin = "";
    private int effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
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
                || prefs.preferLanInput() || bluetooth.inputConnected()) {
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
        focusDefaultConnectButton();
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
                refreshWifiModeUi();
            }
        });

        registrationState = ui.label("", 13, UiKit.ACCENT);
        var regParams = new LinearLayout.LayoutParams(-1, -2);
        regParams.bottomMargin = ui.dp(6);
        connection.addView(registrationState, regParams);
        refreshRegistrationState();

        wifiModeState = ui.label("", 12, UiKit.MUTED);
        var modeStateParams = new LinearLayout.LayoutParams(-1, -2);
        modeStateParams.topMargin = ui.dp(2);
        connection.addView(wifiModeState, modeStateParams);

        var wifiModeRow = ui.actions(connection);
        modeNormalBtn = ui.action(wifiModeRow, "通常Wi-Fi", () -> connectWithMode(RemotePrefs.WIFI_MODE_NORMAL), true);
        modeNormalBtn.setId(View.generateViewId());
        modeNormalBtn.setFocusedByDefault(true);
        modeHotspotBtn = ui.action(wifiModeRow, "ホットスポット", () -> connectWithMode(RemotePrefs.WIFI_MODE_HOTSPOT_ONLY), false);
        modeDualBtn = ui.action(wifiModeRow, "2回線 UDP×2", () -> connectWithMode(RemotePrefs.WIFI_MODE_DUAL), false);

        address.setNextFocusDownId(modeNormalBtn.getId());
        address.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusDefaultConnectButton();
                return true;
            }
            return false;
        });

        var primaryRow = ui.actions(connection);
        ui.action(primaryRow, "PCを探す", this::scanHosts, false);
        ui.action(primaryRow, "USB接続", () -> startPlayback(Wire.USB_LOOPBACK_HOST, "", "", RemotePrefs.WIFI_MODE_NORMAL), false);
        ui.action(primaryRow, "配信ログ", dialogs::showSessionLogs, false);

        var secondaryRow = ui.actions(connection);
        ui.action(secondaryRow, "保存済みPC", () -> dialogs.showSavedHosts(host -> {
            address.setText(host);
            selectedFingerprint = prefs.fingerprintForHost(host);
            manualPin = "";
            refreshRegistrationState();
            refreshWifiModeUi();
        }), false);
        ui.action(secondaryRow, "手動設定", () -> dialogs.showManualPair(selectedFingerprint, manualPin, (fp, pin) -> {
            selectedFingerprint = fp;
            manualPin = pin;
            refreshRegistrationState();
        }), false);
        ui.action(secondaryRow, "HS設定", this::openHotspotConfigDialog, false);

        quality = ui.label("", 13, UiKit.MUTED);
        var qParams = new LinearLayout.LayoutParams(-1, -2);
        qParams.topMargin = ui.dp(6);
        connection.addView(quality, qParams);
        ui.action(connection, "画質・音量・表示", () -> dialogs.showQuality(
                playbackUi.isMiniStatsEnabled(), effectiveWifiMode == RemotePrefs.WIFI_MODE_DUAL, (miniEnabled, vol) -> {
            playbackUi.setMiniStatsEnabled(miniEnabled);
            if (stream != null) stream.volume(vol / 100f);
            showQuality();
            refreshWifiModeUi();
        }), false);
        showQuality();
        refreshWifiModeUi();
    }

    private void buildBluetoothPanel(LinearLayout form) {
        var btPanel = ui.panel(form, "入力方式（Bluetooth / LAN）");
        hidState = ui.label(bluetooth.currentStateText(), 14, UiKit.MUTED);
        btPanel.addView(hidState);
        var routes = new RadioGroup(this);
        routes.setOrientation(RadioGroup.HORIZONTAL);
        var rfcommOption = ui.addRoute(routes, "RFCOMM");
        var hidOption = ui.addRoute(routes, "BT HID");
        var lanOption = ui.addRoute(routes, "LAN (Wi-Fi)");
        routes.check(prefs.preferLanInput() ? lanOption.getId()
                : bluetooth.isRfcommInput() ? rfcommOption.getId() : hidOption.getId());
        btPanel.addView(routes);
        var bluetoothActions = ui.actions(btPanel);
        ui.action(bluetoothActions, "OSペアリング", bluetooth::pairThroughSettings, false);
        ui.action(bluetoothActions, "PCを選択・再接続", () -> {
            if (prefs.preferLanInput()) routes.check(rfcommOption.getId());
            bluetooth.chooseDevice(false);
        }, true);
        var disconnectActions = ui.actions(btPanel);
        Button registerPc = ui.action(disconnectActions, "ペアリング済みPCを登録", () -> bluetooth.chooseDevice(true), false);
        registerPc.setVisibility(!prefs.preferLanInput() && bluetooth.isRfcommInput() ? View.VISIBLE : View.GONE);
        ui.action(disconnectActions, "Bluetooth切断", bluetooth::disconnect, false);
        routes.setOnCheckedChangeListener((view, selected) -> {
            boolean useLan = selected == lanOption.getId();
            if (useLan) {
                bluetooth.setLanPreferred(true);
                registerPc.setVisibility(View.GONE);
            } else {
                boolean useRfcomm = selected == rfcommOption.getId();
                bluetooth.setRfcommInput(useRfcomm);
                bluetooth.setLanPreferred(false);
                registerPc.setVisibility(useRfcomm ? View.VISIBLE : View.GONE);
            }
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
                        + "・START ＋ SELECT 同時押しでマウス ⇄ ゲームパッド切替\n"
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
        bluetooth.reconnectIfNeededForSession(true);
    }

    private void exitControllerOnly() {
        if (!inControllerOnly) return;
        inControllerOnly = false;
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        if (prefs.preferLanInput()) bluetooth.disconnect();
        controllerOnly.setVisibility(View.GONE);
        controls.setVisibility(View.VISIBLE);
        focusDefaultConnectButton();
        if (resumed) scanHosts();
    }

    private void scanHosts() {
        if (scanningHosts) return;
        scanningHosts = true;
        discoveryState.setText("LAN内のPCを検索中…");
        HostDiscovery.scanAsync(hosts -> handler.post(() -> {
            scanningHosts = false;
            discoveredList.removeAllViews();
            discoveredByIp.clear();
            if (hosts.isEmpty()) {
                discoveryState.setText("自動検出なし（PC側で待ち受け開始後「PCを探す」を押すか、IPv4を手入力）");
                refreshWifiModeUi();
                return;
            }
            discoveryState.setText("見つかったPC（タップで対象PCを選択）");
            for (HostDiscovery.FoundHost host : hosts) {
                discoveredByIp.put(host.address(), host);
                if (!host.hotspotSsid().isEmpty() && prefs.hotspotSsid().isEmpty()) {
                    prefs.setHotspotSsid(host.hotspotSsid());
                }
                boolean isReg = prefs.isRegistered(host.fingerprintId());
                String regTag = isReg ? "登録済み" : "初回はPCで承認";
                String hsTag = host.onHotspotSelf() ? " · ホットスポット直結"
                        : host.hotspotActive() ? " · ホットスポットON"
                        : (host.supportsV2() ? " · ホットスポットOFF" : "");
                var button = new Button(this);
                button.setText(host.name() + " · " + host.address() + " (" + regTag + hsTag + ")");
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
                    refreshWifiModeUi();
                    focusDefaultConnectButton();
                });
                var params = new LinearLayout.LayoutParams(-1, ui.dp(46));
                params.topMargin = ui.dp(4);
                discoveredList.addView(button, params);
            }
            refreshWifiModeUi();
        }));
    }

    private void focusDefaultConnectButton() {
        Button target = effectiveWifiMode == RemotePrefs.WIFI_MODE_DUAL && modeDualBtn != null && modeDualBtn.isEnabled()
                ? modeDualBtn
                : effectiveWifiMode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY && modeHotspotBtn != null && modeHotspotBtn.isEnabled()
                ? modeHotspotBtn
                : modeNormalBtn != null && modeNormalBtn.isEnabled()
                ? modeNormalBtn
                : modeHotspotBtn;
        if (target != null && target.isEnabled()) target.requestFocus();
    }

    private HostDiscovery.FoundHost currentDiscoveredHost() {
        if (address == null) return null;
        return discoveredByIp.get(UiKit.normalized(address).trim());
    }

    private String effectiveHotspotSsid(HostDiscovery.FoundHost host) {
        if (host != null && !host.hotspotSsid().isEmpty()) return host.hotspotSsid();
        return prefs.hotspotSsid();
    }

    private void openHotspotConfigDialog() {
        var host = currentDiscoveredHost();
        dialogs.showHotspotConfig(host == null ? "" : host.hotspotSsid(), this::refreshWifiModeUi);
    }

    private void refreshWifiModeUi() {
        if (wifiModeState == null || modeNormalBtn == null || modeHotspotBtn == null || modeDualBtn == null) return;
        var host = currentDiscoveredHost();
        boolean staConcurrency = SecondaryWifiLink.isSupported(this);
        boolean normalEnabled = host == null || !host.onHotspotSelf();
        boolean hotspotEnabled = host != null && host.hotspotActive() && (host.onHotspotSelf() || staConcurrency);
        boolean dualEnabled = host != null && host.hotspotActive() && !host.onHotspotSelf() && staConcurrency;

        int preferred = prefs.wifiMode();
        if (preferred == RemotePrefs.WIFI_MODE_DUAL && dualEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_DUAL;
        } else if (preferred == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY && hotspotEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_HOTSPOT_ONLY;
        } else if (normalEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
        } else if (hotspotEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_HOTSPOT_ONLY;
        } else {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
        }

        styleModeButton(modeNormalBtn, normalEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_NORMAL);
        styleModeButton(modeHotspotBtn, hotspotEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY);
        styleModeButton(modeDualBtn, dualEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_DUAL);

        String ssid = effectiveHotspotSsid(host);
        if (host == null) {
            wifiModeState.setText("配信に接続（タップで開始） · PC未検出（「PCを探す」でホットスポット状態を取得）");
            wifiModeState.setTextColor(UiKit.MUTED);
        } else if (host.onHotspotSelf()) {
            wifiModeState.setText("配信に接続（タップで開始） · PCホットスポット直結中（" + host.address() + "）");
            wifiModeState.setTextColor(UiKit.ACCENT);
        } else if (host.hotspotActive()) {
            String ssidText = ssid.isEmpty() ? host.hotspotIp() : ssid + " / " + host.hotspotIp();
            boolean canAutoSync = !selectedFingerprint.isEmpty() && prefs.isRegistered(selectedFingerprint);
            String passHint = prefs.hotspotPass().isEmpty()
                    ? (canAutoSync ? " · 自動同期可" : " · 初回パスワード未入力")
                    : "";
            wifiModeState.setText("配信に接続（タップで開始） · PCホットスポットON（" + ssidText + "）" + passHint);
            wifiModeState.setTextColor(UiKit.ACCENT);
        } else if (host.supportsV2()) {
            wifiModeState.setText("配信に接続（タップで開始） · PCホットスポットOFF（通常Wi-Fiのみ利用可）");
            wifiModeState.setTextColor(UiKit.MUTED);
        } else {
            wifiModeState.setText("配信に接続（タップで開始） · 通常Wi-Fi（PCホストが旧版のためホットスポット状態不明）");
            wifiModeState.setTextColor(UiKit.MUTED);
        }
    }

    private void styleModeButton(Button btn, boolean enabled, boolean highlight) {
        btn.setEnabled(enabled);
        btn.setClickable(enabled);
        btn.setFocusable(enabled);
        btn.setAlpha(enabled ? 1.0f : 0.35f);
        if (!enabled) {
            btn.setTextColor(0xff7a8896);
            btn.setBackground(ui.background(0xff1e2730, 10));
        } else if (highlight) {
            btn.setTextColor(0xff0b1318);
            btn.setBackground(ui.focusableBackground(UiKit.ACCENT, 0xffffffff, 10));
        } else {
            btn.setTextColor(UiKit.TEXT);
            btn.setBackground(ui.focusableBackground(0xff2c4658, UiKit.ACCENT, 10));
        }
    }

    private void connectWithMode(int mode) {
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
        prefs.setWifiMode(mode);
        refreshWifiModeUi();
        var host = currentDiscoveredHost();
        boolean needsHotspotCreds = (mode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY
                || mode == RemotePrefs.WIFI_MODE_DUAL)
                && (host == null || !host.onHotspotSelf());
        boolean canAutoSync = !selectedFingerprint.isEmpty() && prefs.isRegistered(selectedFingerprint);
        if (needsHotspotCreds && !canAutoSync && (effectiveHotspotSsid(host).isEmpty() || prefs.hotspotPass().isEmpty())) {
            dialogs.showHotspotConfig(host == null ? "" : host.hotspotSsid(), () -> {
                refreshWifiModeUi();
                if (!effectiveHotspotSsid(currentDiscoveredHost()).isEmpty() && !prefs.hotspotPass().isEmpty()) {
                    startPlayback(ip, selectedFingerprint, manualPin, mode);
                }
            });
            return;
        }
        if (needsHotspotCreds && !SecondaryWifiLink.hasPermission(this)) {
            SecondaryWifiLink.requestPermissionIfNeeded(this);
            networkState.setText("付近のWi-Fiデバイス権限を許可してから再度接続してください");
            return;
        }
        startPlayback(ip, selectedFingerprint, manualPin, mode);
    }

    private void startPlayback(String ip, String sha, String code, int requestedMode) {
        menuNavigation.cancel();
        boolean isUsb = Wire.USB_LOOPBACK_HOST.equals(ip);
        var host = isUsb ? null : discoveredByIp.get(ip);
        int mode = isUsb ? RemotePrefs.WIFI_MODE_NORMAL : requestedMode;
        boolean onHotspotSelf = host != null && host.onHotspotSelf();
        String hotspotIp = host != null ? host.hotspotIp() : "";
        String hotspotSsid = effectiveHotspotSsid(host);
        pending = prefs.buildStreamOptions(ip, sha, code, mode, onHotspotSelf, hotspotIp, hotspotSsid);
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        controls.clearFocus();
        inPlayback = true;
        streamReady = false;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        controls.setVisibility(View.GONE);
        String initialStatus = Wire.USB_LOOPBACK_HOST.equals(ip) ? "USB-C で接続中…" : "接続中 · " + ip;
        playbackUi.enterPlayback(pending.fps(), initialStatus);
        if (!Wire.USB_LOOPBACK_HOST.equals(ip)) bluetooth.reconnectIfNeededForSession(false);
        if (playbackUi.surfaceHolder().getSurface().isValid()) startStream(playbackUi.surfaceHolder());
    }

    private void startStream(SurfaceHolder holder) {
        if (!inPlayback || pending == null || stream != null) return;
        var options = pending;
        stream = new StreamClient(getApplicationContext(), options, holder.getSurface(), prefs.volume() / 100f,
                prefs.audioBufferMs(options.wifiMode()), new StreamClient.Listener() {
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
            @Override public void wifiScanActive(boolean scanning) {
                runOnUiThread(() -> {
                    if (stream == null || !inPlayback) return;
                    if (scanning) releaseWifiLowLatencyLock();
                    else acquireWifiLowLatencyLock();
                });
            }
            @Override public void hotspotCredentialsSynced(String ssid, String passphrase) {
                prefs.saveHotspotConfig(ssid, passphrase, prefs.hotspotWpa3());
                handler.post(MainActivity.this::refreshWifiModeUi);
            }
            @Override public void sessionSummary(String summary) {
                SessionLogStore.append(MainActivity.this, summary);
            }
            @Override public void closed(String reason) {
                handler.post(() -> { if (pending == options) showControls(reason); });
            }
        });
        playbackUi.touch().stream(stream);
        pad.setStreamClient(stream, stream.isUsb() || prefs.preferLanInput());
        if (!options.needsSecondaryWifi()) acquireWifiLowLatencyLock();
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
        focusDefaultConnectButton();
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
