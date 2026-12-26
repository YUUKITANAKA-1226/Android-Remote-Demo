package io.pocketfit.remote;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.widget.Button;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Coordinates pre-flight network probe UI: method selection dialog,
 * live progress ticker, result dialog, and handoff to post-probe connection.
 */
final class ProbeFlowController {
    interface HostCallbacks {
        void onRequireHostSelection();
        void onStartProbe(int probeMode);
        void onConnectWithProbeResult(NetworkProbe.Result result);
        void onConnectFallbackTcp();
        void onCloseToHome();
    }

    private final Context context;
    private final RemotePrefs prefs;
    private final PlaybackOverlayController playbackUi;
    private final Handler handler;
    private final HostCallbacks callbacks;

    private boolean resultShown;
    private long progressStartMs;
    private long progressTotalMs;
    private final Runnable progressTask = new Runnable() {
        @Override public void run() {
            long elapsed = System.currentTimeMillis() - progressStartMs;
            int percent = progressTotalMs > 0
                    ? (int) Math.min(100, elapsed * 100 / progressTotalMs) : 0;
            playbackUi.setProbeProgress(percent);
            if (percent < 100) handler.postDelayed(this, 100);
        }
    };

    ProbeFlowController(Context context, RemotePrefs prefs, PlaybackOverlayController playbackUi,
                        Handler handler, HostCallbacks callbacks) {
        this.context = context;
        this.prefs = prefs;
        this.playbackUi = playbackUi;
        this.handler = handler;
        this.callbacks = callbacks;
    }

    boolean isResultShown() {
        return resultShown;
    }

    void resetResultShown() {
        resultShown = false;
    }

    void startProgress(long totalMs) {
        progressStartMs = System.currentTimeMillis();
        progressTotalMs = totalMs;
        playbackUi.showProbeProgress();
        handler.removeCallbacks(progressTask);
        handler.post(progressTask);
    }

    void stopProgress() {
        handler.removeCallbacks(progressTask);
        playbackUi.hideProbeProgress();
    }

    private String target(String ip) {
        String name = prefs.hostNameForHost(ip, prefs.fingerprintForHost(ip));
        return name.isEmpty() ? ip : name;
    }

    void openMethodDialog(String selectedIp) {
        String ip = selectedIp == null ? "" : selectedIp.trim();
        if (!Wire.validIp(ip)) {
            callbacks.onRequireHostSelection();
            return;
        }
        String last = prefs.lastProbeResult(ip);
        String message = "対象PC：" + target(ip) + "\n配信経路を約18秒間測定します。高遅延時は接続前に結果を表示します。";
        if (last != null) message += "\n\n前回の測定：" + formatProbeSummary(last);
        AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle("回線診断")
                .setMessage(message)
                .setPositiveButton("診断して接続", (d, w) -> callbacks.onStartProbe(StreamClient.PROBE_MODE_DIAGNOSE_AND_CONNECT))
                .setNeutralButton("回線診断のみ", (d, w) -> callbacks.onStartProbe(StreamClient.PROBE_MODE_DIAGNOSE))
                .setNegativeButton("キャンセル", null);
        String previous = prefs.lastProbeDetails(ip);
        if (previous != null) {
            Button button = new Button(context);
            button.setText("前回の詳細を見る・コピー");
            button.setOnClickListener(v -> new AlertDialog.Builder(context)
                    .setTitle("前回の回線診断")
                    .setMessage(previous)
                    .setPositiveButton("閉じる", null)
                    .setNeutralButton("コピー", (d, w) -> copyReport(previous))
                    .show());
            builder.setView(button);
        }
        builder.show();
    }

    void showFailure(String reason) {
        new AlertDialog.Builder(context)
                .setTitle("回線診断が中断されました")
                .setMessage(reason)
                .setPositiveButton("閉じる", null)
                .setNeutralButton("コピー", (d, w) -> copyReport(reason))
                .show();
    }

    private void copyReport(String report) {
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("PocketFitProbe", report));
            Toast.makeText(context, "回線診断をコピーしました", Toast.LENGTH_SHORT).show();
        }
    }

    void showResult(String selectedIp, NetworkProbe.Result result, int probeMode) {
        stopProgress();
        String ip = selectedIp == null ? "" : selectedIp.trim();
        String header = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date())
                + (prefs.internetMode() ? " インターネット" : " ローカル") + "　対象PC：" + target(ip) + "\n";
        resultShown = true;
        if (!result.udpOk()) {
            prefs.saveProbeResult(ip, result, header + result.details());
            new AlertDialog.Builder(context)
                    .setTitle("回線診断")
                    .setMessage("UDP 経路が使えませんでした。TCP フォールバックのみで接続します。")
                    .setPositiveButton("接続する", (d, w) -> callbacks.onConnectFallbackTcp())
                    .setNegativeButton("閉じる", (d, w) -> callbacks.onCloseToHome())
                    .setOnDismissListener(d -> resultShown = false)
                    .show();
            return;
        }
        int effectiveMode = prefs.internetMode() ? RemotePrefs.WIFI_MODE_NORMAL : prefs.wifiMode();
        String codecLabel = StreamMedia.codecName(prefs.profileForMode(effectiveMode).videoCodec());
        String text = "回線状態：" + result.quality() + "\n"
                + "受信速度・欠落基準の帯域：" + (result.stableBandwidthKbps() / 1000.0) + " Mbps\n"
                + "平均RTT：" + (result.avgRttMs() < 0 ? "-" : result.avgRttMs() + " ms") + "\n"
                + "パケットロス：" + String.format(Locale.ROOT, "%.1f", result.lossPct()) + "%\n"
                + "ジッター：" + String.format(Locale.ROOT, "%.1f", result.jitterMs()) + " ms\n\n"
                + (result.highLatency() ? "帯域のみからの参考設定：" : "推奨設定：") + result.height() + "p" + result.fps() + "fps " + result.bitrateMbps() + "Mbps（" + codecLabel + "）";
        String report = header + text + "\n\n" + result.details();
        prefs.saveProbeResult(ip, result, report);
        if (probeMode == StreamClient.PROBE_MODE_DIAGNOSE_AND_CONNECT && !result.highLatency()) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show();
            callbacks.onConnectWithProbeResult(result);
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("回線診断結果")
                .setOnCancelListener(d -> callbacks.onCloseToHome())
                .setMessage(report)
                .setNeutralButton("コピー", null)
                .setPositiveButton("この設定で接続", (d, w) -> callbacks.onConnectWithProbeResult(result))
                .setNegativeButton("閉じる", (d, w) -> callbacks.onCloseToHome())
                .setOnDismissListener(d -> resultShown = false)
                .show();
        // Keep the connection action available after copying.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> copyReport(report));
    }

    static String formatProbeSummary(String saved) {
        String[] parts = saved.split(",");
        if (parts.length < 9) return saved;
        String rtt = "-1".equals(parts[1]) ? "-" : parts[1] + "ms";
        return parts[4] + " · " + parts[0] + "kbps · RTT " + rtt + " · 帯域目安 "
                + parts[5] + "p" + parts[6] + "fps " + parts[7] + "Mbps";
    }
}
