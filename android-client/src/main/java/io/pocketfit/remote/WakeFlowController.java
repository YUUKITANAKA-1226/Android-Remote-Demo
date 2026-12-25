package io.pocketfit.remote;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;
import android.widget.Toast;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * Coordinates local Wake-on-LAN and Internet-mode relay WoL flows,
 * including progress dialogs, polling, cancellation, and handoff to connect.
 */
final class WakeFlowController {
    private static final long WOL_WAIT_TIMEOUT_MS = 60_000L;
    private static final long WOL_POLL_INTERVAL_MS = 1_500L;

    interface HostCallbacks {
        boolean isAlive();
        boolean isResumed();
        boolean hasLocalWifi();
        void setNetworkState(String message);
        void refreshWakeUi();
        void onLocalWakeFound(List<HostDiscovery.FoundHost> hosts, HostDiscovery.FoundHost matched);
        void onRelayWakeReady(String targetLabel);
    }

    private final Context context;
    private final UiKit ui;
    private final RemotePrefs prefs;
    private final SettingsDialogs dialogs;
    private final Handler handler;
    private final HostCallbacks callbacks;

    private volatile boolean cancelled;
    private AlertDialog dialog;
    private Thread worker;

    WakeFlowController(Context context, UiKit ui, RemotePrefs prefs, SettingsDialogs dialogs,
                       Handler handler, HostCallbacks callbacks) {
        this.context = context;
        this.ui = ui;
        this.prefs = prefs;
        this.dialogs = dialogs;
        this.handler = handler;
        this.callbacks = callbacks;
    }

    void startWake(String targetIp, String targetFp) {
        if (worker != null) return;
        String mac = prefs.wolMacForHost(targetIp, targetFp);
        if (mac.isEmpty()) {
            callbacks.refreshWakeUi();
            return;
        }
        if (prefs.internetMode()) {
            startRelayWake(targetIp, targetFp, mac);
            return;
        }
        if (!callbacks.hasLocalWifi()) {
            callbacks.setNetworkState("ローカルWi-Fiに接続してから「PCを起こす」を実行してください");
            Toast.makeText(context, "ローカルWi-Fiに接続していません", Toast.LENGTH_SHORT).show();
            return;
        }

        String targetName = prefs.hostNameForHost(targetIp, targetFp);
        String targetLabel = targetName.isEmpty() ? mac : targetName + " (" + mac + ")";
        cancelled = false;
        dialog = ui.menuDialog()
                .setTitle("PCを起動中 (Wake-on-LAN)")
                .setMessage("マジックパケットを送信しています…\n対象: " + targetLabel)
                .setNegativeButton("キャンセル", (d, w) -> cancel("PCの起動待機をキャンセルしました"))
                .setOnCancelListener(d -> cancel("PCの起動待機をキャンセルしました"))
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        callbacks.setNetworkState("マジックパケット送信中… (" + targetLabel + ")");

        Thread t = new Thread(() -> runLocalWakeLoop(targetIp, targetFp, mac, targetLabel), "PocketFit WoL");
        worker = t;
        t.start();
    }

    void cancel(String statusMessage) {
        cancelled = true;
        Thread active = worker;
        dismissState();
        if (active != null) active.interrupt();
        if (statusMessage != null) callbacks.setNetworkState(statusMessage);
    }

    private void startRelayWake(String targetIp, String targetFp, String mac) {
        String targetTailscaleIp = prefs.tailscaleIp().trim();
        if (!Wire.validIp(targetTailscaleIp)) {
            callbacks.setNetworkState("対象PCの Tailscale IP を「接続詳細」で設定してください");
            return;
        }
        var candidates = prefs.wolRelayCandidates(targetFp);
        if (candidates.isEmpty()) {
            callbacks.setNetworkState("遠隔起動の中継ホスト（常時起動PC）がありません。接続詳細で Tailscale IP を設定してください");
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
        if (worker != null) {
            if (relayPin != null) Arrays.fill(relayPin, '\0');
            return;
        }
        String targetName = prefs.hostNameForHost(targetIp, targetFp);
        String targetLabel = targetName.isEmpty() ? targetTailscaleIp : targetName + " (" + targetTailscaleIp + ")";
        cancelled = false;
        dialog = ui.menuDialog()
                .setTitle("PCを遠隔起動中 (中継WoL)")
                .setMessage("中継ホストへ起動を依頼しています…\n中継: " + relay.label() + "\n対象: " + targetLabel)
                .setNegativeButton("キャンセル", (d, w) -> cancel("PCの遠隔起動待機をキャンセルしました"))
                .setOnCancelListener(d -> cancel("PCの遠隔起動待機をキャンセルしました"))
                .create();
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();
        callbacks.setNetworkState("中継ホストへ起動依頼中… (" + relay.label() + ")");

        Thread t = new Thread(() -> runRelayWakeLoop(relay, targetIp, targetFp, targetTailscaleIp, mac, targetLabel, relayPin),
                "PocketFit RelayWoL");
        worker = t;
        t.start();
    }

    private void runRelayWakeLoop(RemotePrefs.RelayCandidate relay, String targetIp, String targetFp,
                                  String targetTailscaleIp, String mac, String targetLabel, char[] relayPin) {
        try {
            WakeRelayClient.requestWake(relay.tailscaleIp(), relay.fingerprintId(), mac, relayPin);
        } catch (WakeRelayClient.PinRequiredException needPin) {
            handler.post(() -> {
                if (cancelled || !callbacks.isAlive()) return;
                dismissState();
                dialogs.showRemotePin(
                        "中継ホストの遠隔接続用 PIN",
                        "中継ホスト「" + relay.label() + "」のセッションが期限切れのため、6桁の遠隔接続用 PIN を再入力してください。",
                        "起動を依頼",
                        pin -> launchRelayWakeThread(relay, targetIp, targetFp, targetTailscaleIp, mac, pin));
            });
            return;
        } catch (IOException error) {
            handler.post(() -> finishWithFailure("中継ホスト（" + relay.label() + "）へ起動依頼を送れませんでした: " + error.getMessage()));
            return;
        }

        long startedAt = SystemClock.elapsedRealtime();
        long deadline = startedAt + WOL_WAIT_TIMEOUT_MS;
        while (!cancelled && SystemClock.elapsedRealtime() < deadline) {
            long elapsedSec = Math.max(0, (SystemClock.elapsedRealtime() - startedAt) / 1000L);
            long totalSec = WOL_WAIT_TIMEOUT_MS / 1000L;
            handler.post(() -> updateDialogMessage("中継ホストからマジックパケットを送信しました。\n対象PCの起動を待っています…（"
                    + elapsedSec + " / " + totalSec + "秒）\n対象: " + targetLabel));

            if (WakeRelayClient.isHostPortReachable(targetTailscaleIp, 2_000)) {
                handler.post(() -> {
                    if (cancelled || !callbacks.isAlive()) return;
                    dismissState();
                    callbacks.onRelayWakeReady(targetLabel);
                });
                return;
            }
            if (!sleepUntil(deadline)) return;
        }

        if (!cancelled) {
            handler.post(() -> finishWithFailure(
                    "対象PC（" + targetLabel + "）が起動しませんでした（" + (WOL_WAIT_TIMEOUT_MS / 1000L)
                            + "秒タイムアウト）。PCのWake-on-LAN設定やTailscaleの自動起動を確認してください。"));
        }
    }

    private void runLocalWakeLoop(String targetIp, String targetFp, String mac, String targetLabel) {
        try {
            WakeOnLan.sendBurst(mac, WakeOnLan.DEFAULT_BURST_COUNT, WakeOnLan.DEFAULT_BURST_INTERVAL_MS);
        } catch (IOException error) {
            handler.post(() -> finishWithFailure("マジックパケットを送信できませんでした: " + error.getMessage()));
            return;
        }

        long startedAt = SystemClock.elapsedRealtime();
        long deadline = startedAt + WOL_WAIT_TIMEOUT_MS;
        int pollCount = 0;

        while (!cancelled && SystemClock.elapsedRealtime() < deadline) {
            long elapsedSec = Math.max(0, (SystemClock.elapsedRealtime() - startedAt) / 1000L);
            long totalSec = WOL_WAIT_TIMEOUT_MS / 1000L;
            handler.post(() -> updateDialogMessage("マジックパケットを送信しました。\nPCの起動を待っています…（"
                    + elapsedSec + " / " + totalSec + "秒）\n対象: " + targetLabel));

            if (pollCount == 2 || pollCount == 4) {
                try { WakeOnLan.sendBurst(mac, 1, 0); }
                catch (IOException ignored) { }
            }
            pollCount++;

            List<HostDiscovery.FoundHost> hosts = HostDiscovery.scan();
            if (cancelled) return;
            HostDiscovery.FoundHost matched = findMatchingHost(hosts, targetIp, targetFp);
            if (matched != null) {
                handler.post(() -> {
                    if (cancelled || !callbacks.isAlive()) return;
                    dismissState();
                    callbacks.onLocalWakeFound(hosts, matched);
                });
                return;
            }
            if (!sleepUntil(deadline)) return;
        }

        if (!cancelled) {
            handler.post(() -> finishWithFailure(
                    "PCが起動しませんでした（" + (WOL_WAIT_TIMEOUT_MS / 1000L)
                            + "秒タイムアウト）。有線LAN接続やPCのBIOS・NICのWake-on-LAN設定を確認してください。"));
        }
    }

    private boolean sleepUntil(long deadline) {
        if (cancelled) return false;
        long remaining = deadline - SystemClock.elapsedRealtime();
        if (remaining <= 0) return false;
        try {
            Thread.sleep(Math.min(WOL_POLL_INTERVAL_MS, remaining));
            return true;
        } catch (InterruptedException interrupted) {
            return false;
        }
    }

    private void updateDialogMessage(String message) {
        if (dialog != null && dialog.isShowing() && !cancelled) {
            dialog.setMessage(message);
        }
    }

    private void finishWithFailure(String message) {
        if (cancelled || !callbacks.isAlive()) return;
        dismissState();
        callbacks.setNetworkState(message);
        callbacks.refreshWakeUi();
        if (callbacks.isResumed()) {
            ui.menuDialog()
                    .setTitle("PCを起動できませんでした")
                    .setMessage(message)
                    .setPositiveButton("閉じる", null)
                    .show();
        }
    }

    private void dismissState() {
        worker = null;
        if (dialog != null) {
            try { dialog.dismiss(); }
            catch (RuntimeException ignored) { }
            dialog = null;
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
}
