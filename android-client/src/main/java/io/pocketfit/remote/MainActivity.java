package io.pocketfit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.input.InputManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class MainActivity extends Activity implements InputManager.InputDeviceListener {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private RemotePrefs prefs;
    private UiKit ui;
    private SettingsDialogs dialogs;
    private PadInput pad;
    private HapticFeedback haptics;
    private BluetoothController bluetooth;
    private HomeScreenController homeUi;
    private PlaybackOverlayController playbackUi;
    private ControllerOnlyOverlay controllerOnlyUi;
    private VirtualKeyboardOverlay virtualKeyboard;
    private ControllerMenuNavigation menuNavigation;
    private WifiManager.WifiLock wifiLock;

    private StreamClient stream;
    private AlertDialog lanInputDialog;
    private boolean lanInputOffered;
    private StreamClient.Options pending;

    private final Map<String, HostDiscovery.FoundHost> discoveredByIp = new HashMap<>();
    private String selectedIp = "";
    private String selectedFingerprint = "", manualPin = "";
    private int effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
    private boolean hotspotConnectEnabled, dualConnectEnabled;
    private String lastWifiModeStatus = "";
    private int activeMonitorIndex, activeMonitorCount = 1;
    private boolean inPlayback, inControllerOnly, streamReady, scanningHosts, resumed;
    // Wake-on-LAN state: bounded wait for an offline host to appear on LAN.
    private static final long WOL_WAIT_TIMEOUT_MS = 60_000L;
    private static final long WOL_POLL_INTERVAL_MS = 1_500L;
    private volatile boolean wakeCancelled;
    private AlertDialog wakeDialog;
    private Thread wakeThread;
    // Auto-reconnect: retry an unexpected disconnect up to 5 times with backoff.
    private static final int MAX_RECONNECT_ATTEMPTS = 5;
    private int reconnectAttempts;
    // True while a probe result dialog is on screen. The probe session ends
    // right after the result arrives, so the closed callback must not hide
    // the dialog by returning to the home screen.
    private boolean probeResultShown;
    private long probeProgressStartMs, probeProgressTotalMs;
    private final Runnable probeProgressTask = new Runnable() {
        @Override public void run() {
            long elapsed = System.currentTimeMillis() - probeProgressStartMs;
            int percent = probeProgressTotalMs > 0
                    ? (int) Math.min(100, elapsed * 100 / probeProgressTotalMs) : 0;
            playbackUi.setProbeProgress(percent);
            if (percent < 100) handler.postDelayed(this, 100);
        }
    };

    private void startProbeProgress(long totalMs) {
        probeProgressStartMs = System.currentTimeMillis();
        probeProgressTotalMs = totalMs;
        playbackUi.showProbeProgress();
        handler.removeCallbacks(probeProgressTask);
        handler.post(probeProgressTask);
    }

    private void stopProbeProgress() {
        handler.removeCallbacks(probeProgressTask);
        playbackUi.hideProbeProgress();
    }

    private final Runnable showBluetooth = new Runnable() {
        @Override public void run() {
            String stateText = bluetooth.currentStateText();
            homeUi.setHidState(stateText);
            controllerOnlyUi.setBluetoothText(stateText);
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
        }, value -> { if (homeUi != null) homeUi.setInputSample(value); });
        pad.setForwardingEnabled(false);
        bluetooth = new BluetoothController(this, ui, prefs, handler, pad, haptics);

        selectedIp = prefs.lastPc();
        selectedFingerprint = prefs.fingerprintForHost(selectedIp);
        prefs.setActiveHostFingerprint(selectedFingerprint);

        buildUi();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBackAction);
        }
        getSystemService(InputManager.class).registerInputDeviceListener(this, handler);
    }

    private void buildUi() {
        var root = new FrameLayout(this);
        root.setBackgroundColor(UiKit.BG);

        homeUi = new HomeScreenController(this, ui, appVersionName(),
                prefs.preferLanInput(), bluetooth.isRfcommInput(), bluetooth.currentStateText(),
                new HomeScreenController.Callbacks() {
                    @Override public void onConnectWifiMode(int mode) { connectWithMode(mode); }
                    @Override public void onWakeHost() { wakeSelectedHost(); }
                    @Override public void onOpenOtherConnections() { openOtherConnectionsDialog(); }
                    @Override public void onOpenMonitorPicker() { openMonitorPickerDialog(); }
                    @Override public void onProbeNetwork() { openProbeMethodDialog(); }
                    @Override public void onScanHosts() { scanHosts(); }
                    @Override public void onSelectDiscoveredHost(HostDiscovery.FoundHost host) { selectDiscoveredHost(host); }
                    @Override public void onOpenQuality() { openQualityDialog(); }
                    @Override public void onOpenTuning() { dialogs.showAdvancedTuning(); }
                    @Override public void onOpenLogs() { dialogs.showSessionLogs(); }
                    @Override public void onOpenConnectionTools() { openConnectionToolsDialog(); }
                    @Override public void onSelectInputRoute(boolean useLan, boolean useRfcomm) {
                        if (useLan) {
                            bluetooth.setLanPreferred(true);
                        } else {
                            bluetooth.setRfcommInput(useRfcomm);
                            bluetooth.setLanPreferred(false);
                        }
                    }
                    @Override public void onToggleMode() { pad.toggle(); }
                    @Override public void onOpenInputSettings() { dialogs.showInput(haptics, pad); }
                    @Override public void onOpenMouseMapping() { openMouseMappingDialog(); }
                    @Override public void onEnterControllerOnly() { enterControllerOnly(); }
                });
        root.addView(homeUi.view(), new FrameLayout.LayoutParams(-1, -1));

        playbackUi = new PlaybackOverlayController(this, ui, handler, pad, prefs.miniStats(), prefs.modeBadge(),
                new PlaybackOverlayController.Callbacks() {
                    @Override public void onSurfaceCreated(SurfaceHolder holder) { startStream(holder); }
                    @Override public void onSurfaceDestroyed() { if (inPlayback) showControls("映像の表示が終了しました"); }
                    @Override public void onToggleMode() { pad.toggle(); }
                    @Override public void onToggleKeyboard() { virtualKeyboard.toggle(); }
                    @Override public void onSwitchMonitor() { switchMonitor(); }
                    @Override public void onOpenMapping() { openMouseMappingDialog(); }
                    @Override public void onToggleMiniStats(boolean enabled) { prefs.setMiniStats(enabled); }
                    @Override public void onToggleModeBadge(boolean enabled) { prefs.setModeBadge(enabled); }
                    @Override public void onStopPlayback() { showControls("配信を停止しました"); }
                });
        root.addView(playbackUi.view(), new FrameLayout.LayoutParams(-1, -1));

        controllerOnlyUi = new ControllerOnlyOverlay(this, ui, bluetooth.currentStateText(),
                new ControllerOnlyOverlay.Callbacks() {
                    @Override public void onToggleMode() { pad.toggle(); }
                    @Override public void onOpenMapping() { openMouseMappingDialog(); }
                    @Override public void onExit() { exitControllerOnly(); }
                });
        root.addView(controllerOnlyUi.view(), new FrameLayout.LayoutParams(-1, -1));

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

        showQuality();
        refreshSelectionAndWifiUi();
        refreshModeLabels();
        setContentView(root);
        focusDefaultConnectButton();
    }

    private void selectDiscoveredHost(HostDiscovery.FoundHost host) {
        // A manually selected Bluetooth PC need not match the highlighted LAN PC.
        bluetooth.clearRfcommSelection();
        prefs.raw().edit().putString("pin_for_" + host.address(), host.fingerprintId()).apply();
        prefs.saveHostName(host.address(), host.fingerprintId(), host.name());
        if (!host.monitorNames().isEmpty()) {
            prefs.saveMonitorNames(host.address(), host.fingerprintId(), host.monitorNames());
        }
        selectedIp = host.address();
        selectedFingerprint = host.fingerprintId();
        prefs.setActiveHostFingerprint(selectedFingerprint);
        manualPin = "";
        refreshSelectionAndWifiUi();
        focusDefaultConnectButton();
    }

    private void applySelectedIp(String ip) {
        bluetooth.clearRfcommSelection();
        selectedIp = ip == null ? "" : ip.trim();
        selectedFingerprint = prefs.fingerprintForHost(selectedIp);
        prefs.setActiveHostFingerprint(selectedFingerprint);
        manualPin = "";
        refreshSelectionAndWifiUi();
    }

    private void openQualityDialog() {
        dialogs.showQuality(playbackUi.isMiniStatsEnabled(), RemotePrefs.isDualWifiMode(effectiveWifiMode),
                (miniEnabled, vol) -> {
                    playbackUi.setMiniStatsEnabled(miniEnabled);
                    if (stream != null) stream.volume(vol / 100f);
                    showQuality();
                    refreshWifiModeUi();
                });
    }

    private void openConnectionToolsDialog() {
        boolean showRegister = !prefs.preferLanInput() && bluetooth.isRfcommInput();
        String currentMac = prefs.wolMacForHost(selectedIp, selectedFingerprint);
        var resolvedRelay = prefs.resolveWolRelay(selectedFingerprint);
        String relaySummary = resolvedRelay != null ? resolvedRelay.label() : "";
        dialogs.showConnectionTools(selectedIp, currentMac, relaySummary, showRegister, new SettingsDialogs.ConnectionToolsCallbacks() {
            @Override public void onApplyHostConfig(String ip, String wolMac) {
                applySelectedIp(ip);
                if (!selectedIp.isEmpty() && !Wire.validIp(selectedIp)) {
                    homeUi.setNetworkState("IPv4アドレスの形式が正しくありません");
                    return;
                }
                if (wolMac.isEmpty()) {
                    if (!selectedIp.isEmpty() || !selectedFingerprint.isEmpty()) {
                        prefs.saveWolMac(selectedIp, selectedFingerprint, "");
                    }
                } else {
                    String normalized = WakeOnLan.normalizeMac(wolMac);
                    if (normalized.isEmpty()) {
                        homeUi.setNetworkState("MACアドレスの形式が正しくありません（例: AA:BB:CC:DD:EE:FF）");
                        return;
                    }
                    prefs.saveWolMac(selectedIp, selectedFingerprint, normalized);
                }
                refreshSelectionAndWifiUi();
            }
            @Override public void onApplyInternetMode(boolean enabled, String tailscaleIp) {
                prefs.setInternetMode(enabled);
                prefs.setTailscaleIp(tailscaleIp);
                refreshSelectionAndWifiUi();
            }
            @Override public void onOpenWolRelayPicker() {
                dialogs.showWolRelayPicker(prefs.wolRelayFingerprint(), prefs.wolRelayCandidates(selectedFingerprint), fp -> {
                    prefs.setWolRelayFingerprint(fp);
                    refreshWakeUi();
                });
            }
            @Override public void onOpenSavedHosts() {
                dialogs.showSavedHosts(MainActivity.this::applySelectedIp);
            }
            @Override public void onOpenManualPair() {
                dialogs.showManualPair(selectedFingerprint, manualPin, (fp, pin) -> {
                    if (!fp.equals(selectedFingerprint)) bluetooth.clearRfcommSelection();
                    selectedFingerprint = fp;
                    prefs.setActiveHostFingerprint(selectedFingerprint);
                    manualPin = pin;
                    refreshRegistrationState();
                    showQuality();
                });
            }
            @Override public void onOpenHotspotConfig() { openHotspotConfigDialog(); }
            @Override public void onBluetoothOsPair() { bluetooth.pairThroughSettings(); }
            @Override public void onBluetoothChoosePc() {
                if (prefs.preferLanInput()) homeUi.selectRfcommRoute();
                bluetooth.chooseDevice(false);
            }
            @Override public void onBluetoothRegisterPc() { bluetooth.chooseDevice(true); }
            @Override public void onBluetoothDisconnect() { bluetooth.disconnect(); }
        });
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
        homeUi.clearFocus();
        inControllerOnly = true;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        homeUi.setVisible(false);
        controllerOnlyUi.setVisible(true);
        bluetooth.enterControllerOnly();
    }

    private void exitControllerOnly() {
        if (!inControllerOnly) return;
        inControllerOnly = false;
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        if (prefs.preferLanInput()) bluetooth.disconnect();
        controllerOnlyUi.setVisible(false);
        homeUi.setVisible(true);
        focusDefaultConnectButton();
        if (resumed) scanHosts();
    }

    private void scanHosts() {
        if (scanningHosts) return;
        scanningHosts = true;
        homeUi.setDiscoveryState("LAN内のPCを検索中…");
        HostDiscovery.scanAsync(hosts -> handler.post(() -> {
            scanningHosts = false;
            discoveredByIp.clear();
            for (HostDiscovery.FoundHost host : hosts) {
                discoveredByIp.put(host.address(), host);
                prefs.saveHostName(host.address(), host.fingerprintId(), host.name());
                if (!host.hotspotSsid().isEmpty() && prefs.hotspotSsid().isEmpty()) {
                    prefs.setHotspotSsid(host.hotspotSsid());
                }
                if (!host.monitorNames().isEmpty()) {
                    prefs.saveMonitorNames(host.address(), host.fingerprintId(), host.monitorNames());
                }
            }
            if (selectedIp.isEmpty() && !hosts.isEmpty()) {
                var first = hosts.get(0);
                selectedIp = first.address();
                selectedFingerprint = first.fingerprintId();
                prefs.setActiveHostFingerprint(selectedFingerprint);
            }
            homeUi.renderDiscoveredHosts(hosts, prefs);
            refreshSelectionAndWifiUi();
        }));
    }

    private void focusDefaultConnectButton() {
        homeUi.focusPreferredConnectButton();
    }

    private HostDiscovery.FoundHost currentDiscoveredHost() {
        return selectedIp.isEmpty() ? null : discoveredByIp.get(selectedIp);
    }

    private HostDiscovery.FoundHost findOnlineSelectedHost() {
        var direct = currentDiscoveredHost();
        if (direct != null) return direct;
        if (!selectedFingerprint.isEmpty()) {
            for (var host : discoveredByIp.values()) {
                if (selectedFingerprint.equals(host.fingerprintId())) return host;
            }
        }
        return null;
    }

    private boolean hasLocalWifi() {
        var cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        NetworkCapabilities activeCaps = active != null ? cm.getNetworkCapabilities(active) : null;
        if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        for (Network network : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true;
        }
        return false;
    }

    private void refreshWakeUi() {
        String hostName = prefs.hostNameForHost(selectedIp, selectedFingerprint);
        boolean hasMac = !prefs.wolMacForHost(selectedIp, selectedFingerprint).isEmpty();
        if (prefs.internetMode()) {
            boolean canRelayWake = !selectedIp.isEmpty()
                    && hasMac
                    && Wire.validIp(prefs.tailscaleIp().trim())
                    && !prefs.wolRelayCandidates(selectedFingerprint).isEmpty();
            homeUi.setWakeButtonVisible(canRelayWake, hostName, true);
            return;
        }
        boolean canWake = !selectedIp.isEmpty()
                && !scanningHosts
                && findOnlineSelectedHost() == null
                && hasMac;
        homeUi.setWakeButtonVisible(canWake, hostName, false);
    }

    private void wakeSelectedHost() {
        if (wakeThread != null) return;
        String targetIp = selectedIp.trim();
        String targetFp = selectedFingerprint;
        String mac = prefs.wolMacForHost(targetIp, targetFp);
        if (mac.isEmpty()) {
            refreshWakeUi();
            return;
        }
        if (prefs.internetMode()) {
            wakeSelectedHostViaRelay(targetIp, targetFp, mac);
            return;
        }
        if (!hasLocalWifi()) {
            String msg = "ローカルWi-Fiに接続してから「PCを起こす」を実行してください";
            homeUi.setNetworkState(msg);
            Toast.makeText(this, "ローカルWi-Fiに接続していません", Toast.LENGTH_SHORT).show();
            return;
        }

        String targetName = prefs.hostNameForHost(targetIp, targetFp);
        String targetLabel = targetName.isEmpty() ? mac : targetName + " (" + mac + ")";
        wakeCancelled = false;
        wakeDialog = ui.menuDialog()
                .setTitle("PCを起動中 (Wake-on-LAN)")
                .setMessage("マジックパケットを送信しています…\n対象: " + targetLabel)
                .setNegativeButton("キャンセル", (d, w) -> cancelWakeHost("PCの起動待機をキャンセルしました"))
                .setOnCancelListener(d -> cancelWakeHost("PCの起動待機をキャンセルしました"))
                .create();
        wakeDialog.setCanceledOnTouchOutside(false);
        wakeDialog.show();
        homeUi.setNetworkState("マジックパケット送信中… (" + targetLabel + ")");

        Thread worker = new Thread(() -> runWakeLoop(targetIp, targetFp, mac, targetLabel), "PocketFit WoL");
        wakeThread = worker;
        worker.start();
    }

    private void wakeSelectedHostViaRelay(String targetIp, String targetFp, String mac) {
        String targetTailscaleIp = prefs.tailscaleIp().trim();
        if (!Wire.validIp(targetTailscaleIp)) {
            homeUi.setNetworkState("対象PCの Tailscale IP を「接続詳細」で設定してください");
            return;
        }
        var candidates = prefs.wolRelayCandidates(targetFp);
        if (candidates.isEmpty()) {
            homeUi.setNetworkState("遠隔起動の中継ホスト（常時起動PC）がありません。接続詳細で Tailscale IP を設定してください");
            return;
        }
        var resolved = prefs.resolveWolRelay(targetFp);
        if (resolved != null) {
            beginRelayWakeWithAuth(resolved, targetIp, targetFp, targetTailscaleIp, mac);
            return;
        }
        dialogs.showWolRelayPicker(prefs.wolRelayFingerprint(), candidates, chosenFp -> {
            if (chosenFp == null || chosenFp.isEmpty()) return;
            prefs.setWolRelayFingerprint(chosenFp);
            for (var c : candidates) {
                if (c.fingerprintId().equals(chosenFp)) {
                    beginRelayWakeWithAuth(c, targetIp, targetFp, targetTailscaleIp, mac);
                    return;
                }
            }
        });
    }

    private void beginRelayWakeWithAuth(RemotePrefs.RelayCandidate relay, String targetIp, String targetFp,
                                        String targetTailscaleIp, String mac) {
        if (RemoteSessionTokenStore.get(relay.fingerprintId()) != null) {
            launchRelayWakeThread(relay, targetIp, targetFp, targetTailscaleIp, mac, null);
            return;
        }
        dialogs.showRemotePin(
                "中継ホストの遠隔接続用 PIN",
                "中継ホスト「" + relay.label() + "」へ起動依頼を送るため、中継ホスト側で設定した 6桁の遠隔接続用 PIN を入力してください。",
                "起動を依頼",
                pin -> launchRelayWakeThread(relay, targetIp, targetFp, targetTailscaleIp, mac, pin));
    }

    private void launchRelayWakeThread(RemotePrefs.RelayCandidate relay, String targetIp, String targetFp,
                                       String targetTailscaleIp, String mac, char[] relayPin) {
        if (wakeThread != null) {
            if (relayPin != null) java.util.Arrays.fill(relayPin, '\0');
            return;
        }
        String targetName = prefs.hostNameForHost(targetIp, targetFp);
        String targetLabel = targetName.isEmpty() ? targetTailscaleIp : targetName + " (" + targetTailscaleIp + ")";
        wakeCancelled = false;
        wakeDialog = ui.menuDialog()
                .setTitle("PCを遠隔起動中 (中継WoL)")
                .setMessage("中継ホストへ起動を依頼しています…\n中継: " + relay.label() + "\n対象: " + targetLabel)
                .setNegativeButton("キャンセル", (d, w) -> cancelWakeHost("PCの遠隔起動待機をキャンセルしました"))
                .setOnCancelListener(d -> cancelWakeHost("PCの遠隔起動待機をキャンセルしました"))
                .create();
        wakeDialog.setCanceledOnTouchOutside(false);
        wakeDialog.show();
        homeUi.setNetworkState("中継ホストへ起動依頼中… (" + relay.label() + ")");

        Thread worker = new Thread(() -> runRelayWakeLoop(relay, targetIp, targetFp, targetTailscaleIp, mac, targetLabel, relayPin),
                "PocketFit RelayWoL");
        wakeThread = worker;
        worker.start();
    }

    private void runRelayWakeLoop(RemotePrefs.RelayCandidate relay, String targetIp, String targetFp,
                                  String targetTailscaleIp, String mac, String targetLabel, char[] relayPin) {
        try {
            WakeRelayClient.requestWake(relay.tailscaleIp(), relay.fingerprintId(), mac, relayPin);
        } catch (WakeRelayClient.PinRequiredException needPin) {
            handler.post(() -> {
                if (wakeCancelled || isDestroyed()) return;
                dismissWakeState();
                dialogs.showRemotePin(
                        "中継ホストの遠隔接続用 PIN",
                        "中継ホスト「" + relay.label() + "」のセッションが期限切れのため、6桁の遠隔接続用 PIN を再入力してください。",
                        "起動を依頼",
                        pin -> launchRelayWakeThread(relay, targetIp, targetFp, targetTailscaleIp, mac, pin));
            });
            return;
        } catch (IOException error) {
            handler.post(() -> finishWakeWithFailure("中継ホスト（" + relay.label() + "）へ起動依頼を送れませんでした: " + error.getMessage()));
            return;
        }

        long startedAt = SystemClock.elapsedRealtime();
        long deadline = startedAt + WOL_WAIT_TIMEOUT_MS;
        while (!wakeCancelled && SystemClock.elapsedRealtime() < deadline) {
            long elapsedSec = Math.max(0, (SystemClock.elapsedRealtime() - startedAt) / 1000L);
            long totalSec = WOL_WAIT_TIMEOUT_MS / 1000L;
            handler.post(() -> {
                if (wakeDialog != null && wakeDialog.isShowing() && !wakeCancelled) {
                    wakeDialog.setMessage("中継ホストからマジックパケットを送信しました。\n対象PCの起動を待っています…（"
                            + elapsedSec + " / " + totalSec + "秒）\n対象: " + targetLabel);
                }
            });

            if (WakeRelayClient.isHostPortReachable(targetTailscaleIp, 2_000)) {
                handler.post(() -> onRelayWakeHostReady(targetLabel));
                return;
            }
            if (wakeCancelled) return;

            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            try {
                Thread.sleep(Math.min(WOL_POLL_INTERVAL_MS, remaining));
            } catch (InterruptedException interrupted) {
                return;
            }
        }

        if (!wakeCancelled) {
            handler.post(() -> finishWakeWithFailure(
                    "対象PC（" + targetLabel + "）が起動しませんでした（" + (WOL_WAIT_TIMEOUT_MS / 1000L)
                            + "秒タイムアウト）。PCのWake-on-LAN設定やTailscaleの自動起動を確認してください。"));
        }
    }

    private void onRelayWakeHostReady(String targetLabel) {
        if (wakeCancelled || isDestroyed()) return;
        dismissWakeState();
        homeUi.setNetworkState(targetLabel + " の起動を確認しました。接続します…");
        if (resumed && !inPlayback && !inControllerOnly) {
            connectWithMode(RemotePrefs.WIFI_MODE_NORMAL);
        }
    }

    private void runWakeLoop(String targetIp, String targetFp, String mac, String targetLabel) {
        try {
            WakeOnLan.sendBurst(mac, WakeOnLan.DEFAULT_BURST_COUNT, WakeOnLan.DEFAULT_BURST_INTERVAL_MS);
        } catch (IOException error) {
            handler.post(() -> finishWakeWithFailure("マジックパケットを送信できませんでした: " + error.getMessage()));
            return;
        }

        long startedAt = SystemClock.elapsedRealtime();
        long deadline = startedAt + WOL_WAIT_TIMEOUT_MS;
        int pollCount = 0;

        while (!wakeCancelled && SystemClock.elapsedRealtime() < deadline) {
            long elapsedSec = Math.max(0, (SystemClock.elapsedRealtime() - startedAt) / 1000L);
            long totalSec = WOL_WAIT_TIMEOUT_MS / 1000L;
            handler.post(() -> {
                if (wakeDialog != null && wakeDialog.isShowing() && !wakeCancelled) {
                    wakeDialog.setMessage("マジックパケットを送信しました。\nPCの起動を待っています…（"
                            + elapsedSec + " / " + totalSec + "秒）\n対象: " + targetLabel);
                }
            });

            if (pollCount == 2 || pollCount == 4) {
                try { WakeOnLan.sendBurst(mac, 1, 0); }
                catch (IOException ignored) { }
            }
            pollCount++;

            List<HostDiscovery.FoundHost> hosts = HostDiscovery.scan();
            if (wakeCancelled) return;
            HostDiscovery.FoundHost matched = findMatchingHost(hosts, targetIp, targetFp);
            if (matched != null) {
                handler.post(() -> onWakeHostFound(hosts, matched));
                return;
            }

            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) break;
            try {
                Thread.sleep(Math.min(WOL_POLL_INTERVAL_MS, remaining));
            } catch (InterruptedException interrupted) {
                return;
            }
        }

        if (!wakeCancelled) {
            handler.post(() -> finishWakeWithFailure(
                    "PCが起動しませんでした（" + (WOL_WAIT_TIMEOUT_MS / 1000L)
                            + "秒タイムアウト）。有線LAN接続やPCのBIOS・NICのWake-on-LAN設定を確認してください。"));
        }
    }

    private static HostDiscovery.FoundHost findMatchingHost(List<HostDiscovery.FoundHost> hosts,
                                                            String targetIp, String targetFp) {
        if (targetFp != null && !targetFp.isEmpty()) {
            for (HostDiscovery.FoundHost host : hosts) {
                if (targetFp.equals(host.fingerprintId())) return host;
            }
        }
        if (targetIp != null && !targetIp.isEmpty()) {
            for (HostDiscovery.FoundHost host : hosts) {
                if (targetIp.equals(host.address())) return host;
            }
        }
        return null;
    }

    private void onWakeHostFound(List<HostDiscovery.FoundHost> hosts, HostDiscovery.FoundHost matched) {
        if (wakeCancelled || isDestroyed()) return;
        dismissWakeState();
        discoveredByIp.clear();
        for (HostDiscovery.FoundHost host : hosts) {
            discoveredByIp.put(host.address(), host);
            prefs.saveHostName(host.address(), host.fingerprintId(), host.name());
            if (!host.hotspotSsid().isEmpty() && prefs.hotspotSsid().isEmpty()) {
                prefs.setHotspotSsid(host.hotspotSsid());
            }
        }
        selectedIp = matched.address();
        selectedFingerprint = matched.fingerprintId();
        prefs.setActiveHostFingerprint(selectedFingerprint);
        prefs.raw().edit().putString("pin_for_" + matched.address(), matched.fingerprintId()).apply();
        homeUi.renderDiscoveredHosts(hosts, prefs);
        refreshSelectionAndWifiUi();
        homeUi.setNetworkState("PCの起動を確認しました。接続します…");
        if (resumed && !inPlayback && !inControllerOnly) {
            connectWithMode(effectiveWifiMode);
        }
    }

    private void finishWakeWithFailure(String message) {
        if (wakeCancelled || isDestroyed()) return;
        dismissWakeState();
        homeUi.setNetworkState(message);
        refreshWakeUi();
        if (resumed) {
            ui.menuDialog()
                    .setTitle("PCを起動できませんでした")
                    .setMessage(message)
                    .setPositiveButton("閉じる", null)
                    .show();
        }
    }

    private void cancelWakeHost(String statusMessage) {
        wakeCancelled = true;
        Thread worker = wakeThread;
        dismissWakeState();
        if (worker != null) worker.interrupt();
        if (statusMessage != null && homeUi != null) {
            homeUi.setNetworkState(statusMessage);
        }
    }

    private void dismissWakeState() {
        wakeThread = null;
        if (wakeDialog != null) {
            try { wakeDialog.dismiss(); }
            catch (RuntimeException ignored) { }
            wakeDialog = null;
        }
    }

    private String effectiveHotspotSsid(HostDiscovery.FoundHost host) {
        if (host != null && !host.hotspotSsid().isEmpty()) return host.hotspotSsid();
        return prefs.hotspotSsid();
    }

    private void openHotspotConfigDialog() {
        var host = currentDiscoveredHost();
        dialogs.showHotspotConfig(host == null ? "" : host.hotspotSsid(), this::refreshWifiModeUi);
    }

    private void refreshSelectionAndWifiUi() {
        refreshRegistrationState();
        refreshMonitorUi();
        refreshWifiModeUi();
        refreshWakeUi();
        showQuality();
    }

    private List<String> currentMonitorNames() {
        var host = findOnlineSelectedHost();
        if (host != null && !host.monitorNames().isEmpty()) return host.monitorNames();
        return prefs.monitorNamesForHost(selectedIp, selectedFingerprint);
    }

    private void refreshMonitorUi() {
        if (homeUi == null) return;
        homeUi.updateMonitorButton(RemotePrefs.formatMonitorLabel(prefs.monitor(), currentMonitorNames()));
    }

    private void openMonitorPickerDialog() {
        dialogs.showMonitorPicker(prefs.monitor(), currentMonitorNames(), selected -> {
            prefs.setMonitor(selected);
            refreshMonitorUi();
            showQuality();
        });
    }

    private void openOtherConnectionsDialog() {
        dialogs.showOtherConnections(
                hotspotConnectEnabled,
                dualConnectEnabled,
                lastWifiModeStatus,
                () -> connectWithMode(RemotePrefs.WIFI_MODE_HOTSPOT_ONLY),
                () -> connectWithMode(RemotePrefs.WIFI_MODE_DUAL),
                () -> connectWithMode(RemotePrefs.WIFI_MODE_FEC_SPLIT),
                () -> startPlayback(Wire.USB_LOOPBACK_HOST, "", "", RemotePrefs.WIFI_MODE_NORMAL, false, null));
    }

    private void refreshRegistrationState() {
        var host = findOnlineSelectedHost();
        String hostName = host != null ? host.name() : prefs.hostNameForHost(selectedIp, selectedFingerprint);
        boolean registered = prefs.isRegistered(selectedFingerprint);
        homeUi.updateSelectedHostSummary(selectedIp, hostName, registered, manualPin);
    }

    private void refreshWifiModeUi() {
        var host = currentDiscoveredHost();
        boolean staConcurrency = SecondaryWifiLink.isSupported(this);
        boolean normalEnabled = host == null || !host.onHotspotSelf();
        boolean hotspotEnabled = host != null && host.hotspotActive() && (host.onHotspotSelf() || staConcurrency);
        boolean dualEnabled = host != null && host.hotspotActive() && !host.onHotspotSelf() && staConcurrency;

        int preferred = prefs.wifiMode();
        if (RemotePrefs.isDualWifiMode(preferred) && dualEnabled) {
            effectiveWifiMode = preferred;
        } else if (preferred == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY && hotspotEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_HOTSPOT_ONLY;
        } else if (normalEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
        } else if (hotspotEnabled) {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_HOTSPOT_ONLY;
        } else {
            effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
        }

        String ssid = effectiveHotspotSsid(host);
        String text;
        boolean accent = false;
        if (prefs.internetMode()) {
            String tsIp = prefs.tailscaleIp().trim();
            text = tsIp.isEmpty()
                    ? "インターネットモード ON（Tailscale IP 未設定）"
                    : "インターネットモード（Tailscale: " + tsIp + "）";
            accent = true;
            effectiveWifiMode = RemotePrefs.WIFI_MODE_NORMAL;
            normalEnabled = true;
            hotspotEnabled = false;
            dualEnabled = false;
        } else if (host == null) {
            text = "PC未検出（「PCを探す」でホットスポット状態を取得）";
        } else if (host.onHotspotSelf()) {
            text = "PCホットスポット直結中（" + host.address() + "）";
            accent = true;
        } else if (host.hotspotActive()) {
            String ssidText = ssid.isEmpty() ? host.hotspotIp() : ssid + " / " + host.hotspotIp();
            boolean canAutoSync = !selectedFingerprint.isEmpty() && prefs.isRegistered(selectedFingerprint);
            String passHint = prefs.hotspotPass().isEmpty()
                    ? (canAutoSync ? " · 自動同期可" : " · 初回パスワード未入力")
                    : "";
            text = "ホットスポットON（" + ssidText + "）" + passHint;
            accent = true;
        } else if (host.supportsV2()) {
            text = "ホットスポットOFF（通常Wi-Fiのみ利用可）";
        } else {
            text = "通常Wi-Fi（PCホスト旧版のためホットスポット状態不明）";
        }
        hotspotConnectEnabled = hotspotEnabled;
        dualConnectEnabled = dualEnabled;
        lastWifiModeStatus = text;
        homeUi.updateWifiModeButtons(normalEnabled, text, accent);
    }

    private boolean validManualCredentials() {
        if (!selectedFingerprint.isEmpty() && !selectedFingerprint.matches("[0-9a-f]{64}")) {
            homeUi.setNetworkState("SHA-256指紋の形式が正しくありません（手動設定を確認してください）");
            return false;
        }
        if (!manualPin.isEmpty() && !manualPin.matches("[0-9]{6}")) {
            homeUi.setNetworkState("PINは6桁の数字で入力してください");
            return false;
        }
        return true;
    }

    private void connectWithMode(int mode) {
        launchWithMode(mode, StreamClient.PROBE_MODE_OFF, null, true);
    }

    private void launchWithMode(int mode, int probeMode, RemotePrefs.QualityProfile overrideProfile, boolean saveWifiMode) {
        String ip = selectedIp.trim();
        if (!Wire.validIp(ip)) {
            homeUi.setNetworkState("接続先PCが未選択です（「PCを探す」または「接続詳細」から設定）");
            openConnectionToolsDialog();
            return;
        }
        if (!validManualCredentials()) return;
        prefs.setActiveHostFingerprint(selectedFingerprint);
        // インターネットモード（設計書 4.）：Tailscale IP に接続する。LAN 探索・ホットスポットは使わない。
        if (prefs.internetMode()) {
            String tailscaleIp = prefs.tailscaleIp().trim();
            if (!Wire.validIp(tailscaleIp)) {
                homeUi.setNetworkState("Tailscale IP が未設定です（「接続詳細」から設定）");
                openConnectionToolsDialog();
                return;
            }
            if (selectedFingerprint.isEmpty() || !prefs.isRegistered(selectedFingerprint)) {
                homeUi.setNetworkState("インターネットモードで接続するには、まず家庭内LANでペアリングしてください");
                return;
            }
            // セッショントークンが有効なら PIN 入力を省略する（設計書 3.3）。
            // インターネットモードでは LAN ペアリング用の manualPin を伝播させない。
            if (RemoteSessionTokenStore.get(selectedFingerprint) != null) {
                startPlayback(tailscaleIp, selectedFingerprint, "", RemotePrefs.WIFI_MODE_NORMAL,
                        probeMode, overrideProfile, true, null);
                return;
            }
            dialogs.showRemotePin(pin -> startPlayback(tailscaleIp, selectedFingerprint, "",
                    RemotePrefs.WIFI_MODE_NORMAL, probeMode, overrideProfile, true, pin));
            return;
        }
        if (saveWifiMode) {
            prefs.setWifiMode(mode);
            refreshWifiModeUi();
        }
        var host = currentDiscoveredHost();
        boolean needsHotspotCreds = (mode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY
                || RemotePrefs.isDualWifiMode(mode))
                && (host == null || !host.onHotspotSelf());
        boolean canAutoSync = !selectedFingerprint.isEmpty() && prefs.isRegistered(selectedFingerprint);
        if (needsHotspotCreds && !canAutoSync && (effectiveHotspotSsid(host).isEmpty() || prefs.hotspotPass().isEmpty())) {
            dialogs.showHotspotConfig(host == null ? "" : host.hotspotSsid(), () -> {
                refreshWifiModeUi();
                if (!effectiveHotspotSsid(currentDiscoveredHost()).isEmpty() && !prefs.hotspotPass().isEmpty()) {
                    startPlayback(ip, selectedFingerprint, manualPin, mode, probeMode, overrideProfile, false, null);
                }
            });
            return;
        }
        if (needsHotspotCreds && !SecondaryWifiLink.hasPermission(this)) {
            SecondaryWifiLink.requestPermissionIfNeeded(this);
            homeUi.setNetworkState("付近のWi-Fiデバイス権限を許可してから再度接続してください");
            return;
        }
        startPlayback(ip, selectedFingerprint, manualPin, mode, probeMode, overrideProfile, false, null);
    }

    private void startPlayback(String ip, String sha, String code, int requestedMode) {
        startPlayback(ip, sha, code, requestedMode, StreamClient.PROBE_MODE_OFF, null, false, null);
    }

    private void startPlayback(String ip, String sha, String code, int requestedMode, boolean internetMode, char[] remotePin) {
        startPlayback(ip, sha, code, requestedMode, StreamClient.PROBE_MODE_OFF, null, internetMode, remotePin);
    }

    private void startPlayback(String ip, String sha, String code, int requestedMode, int probeMode,
                               RemotePrefs.QualityProfile overrideProfile) {
        startPlayback(ip, sha, code, requestedMode, probeMode, overrideProfile, false, null);
    }

    private void startPlayback(String ip, String sha, String code, int requestedMode, int probeMode,
                               RemotePrefs.QualityProfile overrideProfile, boolean internetMode, char[] remotePin) {
        menuNavigation.cancel();
        boolean isUsb = Wire.USB_LOOPBACK_HOST.equals(ip);
        if (isUsb || !ip.equals(selectedIp) || !sha.equals(selectedFingerprint))
            bluetooth.clearRfcommSelection();
        var host = isUsb ? null : discoveredByIp.get(ip);
        int mode = isUsb ? RemotePrefs.WIFI_MODE_NORMAL : requestedMode;
        boolean onHotspotSelf = host != null && host.onHotspotSelf();
        String hotspotIp = host != null ? host.hotspotIp() : "";
        String hotspotSsid = effectiveHotspotSsid(host);
        prefs.setActiveHostFingerprint(sha);
        if (pending != null) pending.clearRemotePin();
        probeResultShown = false;
        pending = prefs.buildStreamOptions(ip, sha, code, mode, onHotspotSelf, hotspotIp, hotspotSsid,
                probeMode, overrideProfile, internetMode, remotePin);
        homeUi.clearFocus();
        inPlayback = true;
        streamReady = false;
        pad.setPlaybackActive(true);
        pad.setForwardingEnabled(true);
        homeUi.setVisible(false);
        String initialStatus = isUsb ? "USB-C で接続中…" : "接続中 · " + ip;
        playbackUi.enterPlayback(pending.fps(), prefs.streamTuning().maxRefreshRate(), initialStatus);
        if (playbackUi.surfaceHolder().getSurface().isValid()) startStream(playbackUi.surfaceHolder());
    }

    private void openProbeMethodDialog() {
        String ip = selectedIp.trim();
        if (!Wire.validIp(ip)) {
            homeUi.setNetworkState("接続先PCが未選択です（「PCを探す」または「接続詳細」から設定）");
            openConnectionToolsDialog();
            return;
        }
        String last = prefs.lastProbeResult(ip);
        String message = "自宅PCとの実際の配信経路を約18秒かけて測定し、推奨設定を表示します。";
        if (last != null) message += "\n\n前回の測定：" + formatProbeSummary(last);
        new AlertDialog.Builder(this)
                .setTitle("回線診断")
                .setMessage(message)
                .setPositiveButton("診断して接続", (d, w) -> startProbe(StreamClient.PROBE_MODE_DIAGNOSE_AND_CONNECT))
                .setNeutralButton("回線診断のみ", (d, w) -> startProbe(StreamClient.PROBE_MODE_DIAGNOSE))
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void startProbe(int probeMode) {
        launchWithMode(prefs.wifiMode(), probeMode, null, false);
    }

    private static String formatProbeSummary(String saved) {
        String[] parts = saved.split(",");
        if (parts.length < 9) return saved;
        String rtt = "-1".equals(parts[1]) ? "-" : parts[1] + "ms";
        return parts[4] + " · " + parts[0] + "kbps · RTT " + rtt + " · 推奨 "
                + parts[5] + "p" + parts[6] + "fps " + parts[7] + "Mbps";
    }

    private void connectAfterProbe(NetworkProbe.Result result) {
        int mode = prefs.internetMode() ? RemotePrefs.WIFI_MODE_NORMAL : prefs.wifiMode();
        var profile = prefs.profileForMode(mode)
                .withQuality(result.height(), result.fps(), result.bitrateMbps());
        stream = null; // Old probe client already closed; allow the new connection to start.
        launchWithMode(mode, StreamClient.PROBE_MODE_OFF, profile, false);
    }

    private void showProbeResult(NetworkProbe.Result result, int probeMode) {
        stopProbeProgress();
        String ip = selectedIp.trim();
        prefs.saveProbeResult(ip, result);
        probeResultShown = true;
        if (!result.udpOk()) {
            new AlertDialog.Builder(this)
                    .setTitle("回線診断")
                    .setMessage("UDP 経路が使えませんでした。TCP フォールバックのみで接続します。")
                    .setPositiveButton("接続する", (d, w) -> {
                        stream = null; // Old probe client already closed; allow the new connection to start.
                        int mode = prefs.internetMode() ? RemotePrefs.WIFI_MODE_NORMAL : prefs.wifiMode();
                        launchWithMode(mode, StreamClient.PROBE_MODE_OFF, null, false);
                    })
                    .setNegativeButton("閉じる", (d, w) -> showControls(""))
                    .setOnDismissListener(d -> probeResultShown = false)
                    .show();
            return;
        }
        int effectiveMode = prefs.internetMode() ? RemotePrefs.WIFI_MODE_NORMAL : prefs.wifiMode();
        String codecLabel = StreamMedia.codecName(prefs.profileForMode(effectiveMode).videoCodec());
        String text = "回線状態：" + result.quality() + "\n"
                + "安定通信帯域：" + (result.stableBandwidthKbps() / 1000.0) + " Mbps\n"
                + "平均RTT：" + (result.avgRttMs() < 0 ? "-" : result.avgRttMs() + " ms") + "\n"
                + "パケットロス：" + String.format(java.util.Locale.ROOT, "%.1f", result.lossPct()) + "%\n"
                + "ジッター：" + String.format(java.util.Locale.ROOT, "%.1f", result.jitterMs()) + " ms\n\n"
                + "推奨設定：" + result.height() + "p" + result.fps() + "fps " + result.bitrateMbps() + "Mbps（" + codecLabel + "）";
        if (probeMode == StreamClient.PROBE_MODE_DIAGNOSE_AND_CONNECT) {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            connectAfterProbe(result);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("回線診断結果")
                .setMessage(text)
                .setPositiveButton("この設定で接続", (d, w) -> connectAfterProbe(result))
                .setNegativeButton("閉じる", (d, w) -> showControls(""))
                .setOnDismissListener(d -> probeResultShown = false)
                .show();
    }

    private void startStream(SurfaceHolder holder) {
        if (!inPlayback || pending == null || stream != null) return;
        var options = pending;
        stream = new StreamClient(getApplicationContext(), options, holder.getSurface(), prefs.volume() / 100f,
                prefs.connectionProfile(options.address(), options.wifiMode()).audioBufferMs(), new StreamClient.Listener() {
            private String usbPeer;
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
                    if (Wire.USB_LOOPBACK_HOST.equals(options.address())) usbPeer = fingerprintId;
                    reconnectAttempts = 0;
                    activeMonitorCount = Math.max(1, monitorCount);
                    activeMonitorIndex = Math.max(0, activeMonitor);
                    var monNames = prefs.monitorNamesForHost(options.address(), fingerprintId);
                    playbackUi.markStreamReady(width, height, activeMonitorCount, activeMonitorIndex,
                            RemotePrefs.formatMonitorShortName(activeMonitorIndex, monNames));
                    playbackUi.setStreamStatus(width + " × " + height + " · " + StreamMedia.codecName(videoCodec) + " 配信中");
                    selectedFingerprint = fingerprintId;
                    prefs.setActiveHostFingerprint(selectedFingerprint);
                    if (!options.internetMode()) {
                        prefs.rememberHost(options.address(), fingerprintId);
                    }
                    manualPin = "";
                    refreshRegistrationState();
                    refreshMonitorUi();
                });
            }
            @Override public void rumble(int left, int right) {
                if (haptics != null) haptics.rumble(left, right);
            }
            @Override public void localCursorActive(boolean active) {
                playbackUi.setLocalCursorActive(active);
            }
            @Override public void cursorState(boolean visible, int x, int y) {
                playbackUi.updateLocalCursorHost(visible, x, y);
            }
            @Override public void localCursorPredictAbsolute(int x, int y) {
                playbackUi.predictLocalCursorAbsolute(x, y);
            }
            @Override public void localCursorPredictRelative(int dx, int dy) {
                playbackUi.predictLocalCursorRelative(dx, dy);
            }
            @Override public void hostBluetoothAddress(String address) {
                // Issue #34: host BT address arrived over the LAN session; hand it to
                // the Bluetooth controller so RFCOMM can connect without manual pairing.
                if (options.probeMode() != StreamClient.PROBE_MODE_OFF
                        || Wire.USB_LOOPBACK_HOST.equals(options.address())) return;
                handler.post(() -> {
                    if (pending == options && streamReady && !isDestroyed())
                        bluetooth.onHostBluetoothAddress(address);
                });
            }
            @Override public void hostWolMacAddress(String macAddress, String fingerprintId) {
                // Issue #46: save host wired LAN MAC address alongside the host
                // so Wake-on-LAN is available when the host is offline.
                prefs.saveWolMac(options.address(), fingerprintId, macAddress);
            }
            @Override public void hostMonitorNames(List<String> monitorNames, String fingerprintId) {
                prefs.saveMonitorNames(options.address(), fingerprintId, monitorNames);
                handler.post(() -> {
                    if (isDestroyed()) return;
                    if (pending == options && streamReady) {
                        playbackUi.updateMonitorSwitchButton(activeMonitorCount, activeMonitorIndex,
                                RemotePrefs.formatMonitorShortName(activeMonitorIndex, monitorNames));
                    }
                    refreshMonitorUi();
                });
            }
            @Override public void probeResult(NetworkProbe.Result result, int probeMode) {
                handler.post(() -> { if (pending == options) showProbeResult(result, probeMode); });
            }
            @Override public void probeStarted(int stepCount, int stepDurationMs) {
                handler.post(() -> {
                    if (pending == options) startProbeProgress((long) stepCount * stepDurationMs);
                });
            }
            @Override public void wifiScanActive(boolean scanning) {
                runOnUiThread(() -> {
                    if (stream == null || !inPlayback) return;
                    if (scanning) releaseWifiLowLatencyLock();
                    else acquireWifiLowLatencyLock();
                });
            }
            @Override public void hotspotCredentialsSynced(String ssid, String passphrase, boolean wpa3) {
                handler.post(() -> {
                    if (pending != options) return;
                    prefs.saveHotspotConfig(ssid, passphrase, wpa3);
                    refreshWifiModeUi();
                });
            }
            @Override public void sessionSummary(String summary) {
                SessionLogStore.append(MainActivity.this, summary);
            }
            @Override public void closed(String reason) {
                handler.post(() -> {
                    if (pending != options) return;
                    // Probe sessions end on purpose; return home without an error message.
                    // But if the probe result dialog is on screen, leave it alone so
                    // the user can read it (its buttons return home when dismissed).
                    // If the probe ended without a result, say so instead of going
                    // home silently. Probe sessions never auto-reconnect.
                    if (options.probeMode() != StreamClient.PROBE_MODE_OFF) {
                        if (probeResultShown) return;
                        showControls("回線診断が完了しませんでした（結果が届きませんでした）");
                        return;
                    }
                    if (usbPeer != null && switchToSingleWifi(usbPeer)) return;
                    if (reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                        reconnectAttempts++;
                        long delayMs = Math.min(2000L * reconnectAttempts, 10000L);
                        playbackUi.setStreamStatus("再接続中…（" + reconnectAttempts + "/" + MAX_RECONNECT_ATTEMPTS + "）");
                        if (stream != null) { stream.close(); stream = null; }
                        handler.postDelayed(() -> {
                            if (inPlayback && pending == options && stream == null
                                    && playbackUi.surfaceHolder().getSurface().isValid()) {
                                startStream(playbackUi.surfaceHolder());
                            }
                        }, delayMs);
                        return;
                    }
                    showControls(reason);
                });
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

    private boolean switchToSingleWifi(String peer) {
        if (!prefs.isRegistered(peer)) return false;
        var candidates = new java.util.LinkedHashSet<>(discoveredByIp.keySet());
        candidates.addAll(prefs.savedHosts());
        String ip = UsbFallback.target(peer, selectedIp, prefs.lastPc(), candidates, address -> {
            var host = discoveredByIp.get(address);
            return host == null ? prefs.fingerprintForHost(address) : host.fingerprintId();
        });
        if (ip == null) return false;
        prefs.setActiveHostFingerprint(peer);
        var nextOptions = prefs.buildStreamOptions(ip, peer, "", RemotePrefs.WIFI_MODE_NORMAL,
                false, "", "", false, null);
        selectedIp = ip;
        restartPlayback(nextOptions, "USB 切断 · Wi-Fi 1回線へ切替中…");
        return true;
    }

    private void switchMonitor() {
        if (!inPlayback || pending == null) return;
        int next = (activeMonitorIndex + 1) % Math.max(2, activeMonitorCount);
        prefs.setMonitor(next);
        refreshMonitorUi();
        showQuality();
        String targetLabel = RemotePrefs.formatMonitorLabel(next, currentMonitorNames());
        restartPlayback(pending.withMonitor(next), targetLabel + " へ切替中…");
    }

    private void restartPlayback(StreamClient.Options nextOptions, String status) {
        pending = nextOptions;
        streamReady = false;
        resetLanInputPrompt();
        playbackUi.touch().stream(null);
        pad.setStreamClient(null, false);
        if (stream != null) { stream.close(); stream = null; }
        playbackUi.prepareMonitorSwitch(status);
        handler.postDelayed(() -> {
            if (inPlayback && pending == nextOptions && stream == null
                    && playbackUi.surfaceHolder().getSurface().isValid()) {
                startStream(playbackUi.surfaceHolder());
            }
        }, 200);
    }

    private void showControls(String status) {
        stopProbeProgress();
        releaseWifiLowLatencyLock();
        inPlayback = false;
        reconnectAttempts = 0;
        resetLanInputPrompt();
        streamReady = false;
        if (pending != null) {
            pending.clearRemotePin();
            pending = null;
        }
        bluetooth.endStream();
        if (virtualKeyboard != null) virtualKeyboard.hide();
        if (haptics != null) haptics.stop();
        pad.setPlaybackActive(false);
        pad.setForwardingEnabled(false);
        pad.setStreamClient(null, false);
        if (stream != null) { stream.close(); stream = null; }
        playbackUi.exitPlayback();
        homeUi.setVisible(true);
        homeUi.setNetworkState(status);
        if (status != null && status.startsWith("配信切断")) {
            Toast.makeText(this, status, Toast.LENGTH_LONG).show();
        }
        focusDefaultConnectButton();
        if (resumed && !prefs.internetMode()) scanHosts();
    }

    private void showQuality() {
        homeUi.setQualitySummary(prefs.formatQualitySummary());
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
        if (homeUi != null) homeUi.setModeText(shortText);
        if (playbackUi != null) playbackUi.setModeText(shortText);
        if (controllerOnlyUi != null) controllerOnlyUi.setModeText(shortText);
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
        cancelWakeHost(null);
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
        cancelWakeHost(null);
        releaseWifiLowLatencyLock();
        if (haptics != null) haptics.stop();
        bluetooth.clearRfcommSelection();
        getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        super.onDestroy();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) {
            if (menuNavigation != null) menuNavigation.cancel();
            if (pad != null) { pad.release(); playbackUi.touch().cancel(); }
        } else if (inPlayback && resumed) {
            playbackUi.onPlaybackFocus();
        }
    }

    private void handleBackAction() {
        if (virtualKeyboard != null && virtualKeyboard.isVisible()) {
            virtualKeyboard.hide();
            return;
        }
        // Android can still deliver Back outside the granted gesture exclusion
        // area. Only the explicit exit control should stop playback here.
        if (inPlayback) return;
        if (inControllerOnly) {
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
