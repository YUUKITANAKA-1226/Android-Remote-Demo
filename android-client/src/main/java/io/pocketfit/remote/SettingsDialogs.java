package io.pocketfit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import java.util.EnumMap;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import io.pocketfit.remote.RemotePrefs.TuningSetting;

final class SettingsDialogs {
    interface ConnectionToolsCallbacks {
        void onApplyHostConfig(String ip, String wolMac);
        void onApplyInternetMode(boolean enabled, String tailscaleIp);
        void onOpenWolRelayPicker();
        void onOpenSavedHosts();
        void onOpenManualPair();
        void onOpenHotspotConfig();
        void onBluetoothOsPair();
        void onBluetoothChoosePc();
        void onBluetoothRegisterPc();
        void onBluetoothDisconnect();
    }

    private final UiKit ui;
    private final RemotePrefs prefs;

    SettingsDialogs(UiKit ui, RemotePrefs prefs) {
        this.ui = ui;
        this.prefs = prefs;
    }

    void showOtherConnections(boolean hotspotEnabled, boolean dualEnabled, String statusText,
                              Runnable onHotspot, Runnable onDual, Runnable onFecSplit, Runnable onUsb) {
        var panel = ui.dialogPanel();
        if (statusText != null && !statusText.isEmpty()) {
            panel.addView(ui.label(statusText, 12, UiKit.MUTED));
        }
        var dialogRef = new android.app.AlertDialog[1];

        ui.sectionHeading(panel, "有線接続", 4);
        ui.action(panel, "USB接続（USB-C / adb reverse）", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            onUsb.run();
        }, true);

        ui.sectionHeading(panel, "ホットスポット・2回線接続", 10);
        var hsBtn = ui.action(panel, "ホットスポット単体で接続", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            onHotspot.run();
        }, false);
        var dualBtn = ui.action(panel, "2回線 UDP×2 で接続", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            onDual.run();
        }, false);
        var fecBtn = ui.action(panel, "2回線 FEC分離で接続", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            onFecSplit.run();
        }, false);

        applyOptionEnabled(hsBtn, hotspotEnabled);
        applyOptionEnabled(dualBtn, dualEnabled);
        applyOptionEnabled(fecBtn, dualEnabled);
        if (!hotspotEnabled && !dualEnabled) {
            panel.addView(ui.label("PC側でモバイルホットスポットを有効にして「PCを探す」を実行すると選択できます。", 12, UiKit.MUTED));
        }

        dialogRef[0] = ui.menuDialog().setTitle("その他の接続方法").setView(ui.scroll(panel))
                .setNegativeButton("閉じる", null)
                .show();
    }

    private void applyOptionEnabled(Button btn, boolean enabled) {
        btn.setEnabled(enabled);
        btn.setClickable(enabled);
        btn.setFocusable(enabled);
        btn.setAlpha(enabled ? 1.0f : 0.35f);
    }

    void showMonitorPicker(int currentMonitor, List<String> monitorNames, IntConsumer onSelected) {
        int knownCount = (monitorNames != null && !monitorNames.isEmpty()) ? monitorNames.size() : 2;
        int count = Math.max(knownCount, currentMonitor + 1);
        var labels = new String[count + 1];
        var values = new int[count + 1];
        labels[0] = "PC設定（Windows側で選択中のモニター）";
        values[0] = -1;
        int checked = 0;
        for (int i = 0; i < count; i++) {
            labels[i + 1] = (i + 1) + ": " + RemotePrefs.formatMonitorLabel(i, monitorNames);
            values[i + 1] = i;
            if (currentMonitor == i) checked = i + 1;
        }
        ui.menuDialog()
                .setTitle("配信モニターを選択")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    if (which >= 0 && which < values.length) onSelected.accept(values[which]);
                })
                .setNegativeButton("閉じる", null)
                .show();
    }

    void showConnectionTools(String currentIp, String currentWolMac, String relaySummary, boolean showRegisterRfcomm, ConnectionToolsCallbacks cb) {
        var panel = ui.dialogPanel();
        String pcLabel = prefs.activePcLabel();
        var pcHeader = ui.label(pcLabel.isEmpty()
                ? (currentIp == null || currentIp.isEmpty() ? "対象PC: 未選択" : "対象PC: " + currentIp + "（未登録）")
                : "対象PC: " + pcLabel, 13, UiKit.ACCENT);
        pcHeader.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(pcHeader);

        ui.sectionHeading(panel, "接続先 PC（手動設定）", 6);
        panel.addView(ui.label("通常はホーム画面の自動検出だけで接続できます。自動検出できない場合や手動設定したい場合に使います。", 12, UiKit.MUTED));
        var ipField = ui.field(panel, "PCのIPv4アドレス", currentIp == null ? "" : currentIp,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        var macField = ui.field(panel, "WoL MACアドレス（任意・自動取得 / 例: AA:BB:CC:DD:EE:FF）",
                currentWolMac == null ? "" : currentWolMac,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        final android.app.AlertDialog[] dialogRef = { null };
        var row1 = ui.actions(panel);
        ui.action(row1, "保存済みPC", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            cb.onOpenSavedHosts();
        }, false);
        ui.action(row1, "手動設定（指紋・PIN）", () -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            cb.onOpenManualPair();
        }, false);

        var row2 = ui.actions(panel);
        ui.action(row2, "HS設定（ホットスポット）", cb::onOpenHotspotConfig, false);

        // インターネットモード（設計書 4.）：外出先から Tailscale 経由で接続する。
        // 初回は家庭内 LAN でのペアリングが必須。遠隔接続時は 6桁 PIN も必要。
        ui.sectionHeading(panel, "インターネットモード（外出先・Tailscale）", 10);
        panel.addView(ui.label("外出先から Tailscale 経由で接続します。まず家庭内 LAN でペアリングし、Windows 側でこの端末の遠隔接続を許可しておく必要があります。", 12, UiKit.MUTED));
        var internetToggle = ui.toggle(panel, "インターネットモード（Tailscale 経由で接続）", prefs.internetMode());
        var tailscaleField = ui.field(panel, "ホストの Tailscale IP（例：100.x.x.x）", prefs.tailscaleIp(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        String relayText = (relaySummary == null || relaySummary.isEmpty())
                ? "遠隔起動の中継ホスト（常時起動PC）: 自動 / 未設定"
                : "遠隔起動の中継ホスト: " + relaySummary;
        ui.action(panel, relayText, cb::onOpenWolRelayPicker, false);

        ui.sectionHeading(panel, "Bluetooth 入力管理", 10);
        panel.addView(ui.label("RFCOMM は配信先のPC、またはここで選んだPCに接続します。事前のペアリングは不要ですが、接続時に確認が出る場合があります。", 12, UiKit.MUTED));
        var btRow1 = ui.actions(panel);
        ui.action(btRow1, "OSペアリング", cb::onBluetoothOsPair, false);
        ui.action(btRow1, "PCを選択・再接続", cb::onBluetoothChoosePc, true);

        var btRow2 = ui.actions(panel);
        if (showRegisterRfcomm) {
            ui.action(btRow2, "PCを登録", cb::onBluetoothRegisterPc, false);
        }
        ui.action(btRow2, "Bluetooth切断", cb::onBluetoothDisconnect, false);

        var dialog = ui.menuDialog().setTitle("接続詳細・Bluetooth管理").setView(ui.scroll(panel))
                .setNegativeButton("閉じる", null)
                .setPositiveButton("適用", (d, w) -> {
                    cb.onApplyHostConfig(UiKit.normalized(ipField).trim(), UiKit.normalized(macField).trim());
                    cb.onApplyInternetMode(internetToggle.isChecked(), UiKit.normalized(tailscaleField).trim());
                })
                .create();
        dialogRef[0] = dialog;
        dialog.show();
    }

    void showWolRelayPicker(String currentRelayFp, List<RemotePrefs.RelayCandidate> candidates, Consumer<String> onSelected) {
        if (candidates == null || candidates.isEmpty()) {
            ui.menuDialog().setTitle("遠隔起動の中継ホスト")
                    .setMessage("中継に使えるPCがありません。\n常時起動PC（例: A5）を家庭内LANでペアリングし、接続詳細で Tailscale IP を設定してください。")
                    .setPositiveButton("閉じる", null)
                    .show();
            return;
        }
        var labels = new String[candidates.size() + 1];
        var fps = new String[candidates.size() + 1];
        labels[0] = "自動選択（候補が1台なら自動使用）";
        fps[0] = "";
        int checked = 0;
        String current = Wire.normalizeFingerprint(currentRelayFp);
        for (int i = 0; i < candidates.size(); i++) {
            var c = candidates.get(i);
            labels[i + 1] = c.label();
            fps[i + 1] = c.fingerprintId();
            if (c.fingerprintId().equals(current)) checked = i + 1;
        }
        ui.menuDialog().setTitle("遠隔起動の中継ホスト（常時起動PC）")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    if (which >= 0 && which < fps.length) onSelected.accept(fps[which]);
                })
                .setNegativeButton("閉じる", null)
                .show();
    }

    // インターネットモード（設計書 3.3）：遠隔接続用の 6桁 PIN 入力。
    // PIN はメモリ内でのみ使い、保存しない。6桁の数字以外は受け付けない。
    void showRemotePin(Consumer<char[]> onPin) {
        showRemotePin("遠隔接続用 PIN",
                "外出先からの接続には、Windows 側で設定した 6桁の遠隔接続用 PIN が必要です。PIN はこの端末に保存されません。",
                "接続", onPin);
    }

    void showRemotePin(String title, String message, String positiveLabel, Consumer<char[]> onPin) {
        var panel = ui.dialogPanel();
        panel.addView(ui.label(message, 12, UiKit.MUTED));
        var pinField = ui.field(panel, "6桁のPIN", "",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        var dialog = ui.menuDialog().setTitle(title).setView(ui.scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setPositiveButton(positiveLabel, null)
                .show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pin = UiKit.normalized(pinField).trim();
            if (!pin.matches("[0-9]{6}")) {
                Toast.makeText(ui.context(), "PINは6桁の数字で入力してください", Toast.LENGTH_SHORT).show();
                return;
            }
            char[] pinChars = pin.toCharArray();
            if (pinField.getText() != null) pinField.getText().clear();
            dialog.dismiss();
            onPin.accept(pinChars);
        });
    }

    void showSavedHosts(Consumer<String> onSelected) {
        var hosts = prefs.savedHosts().stream().sorted().toArray(String[]::new);
        if (hosts.length == 0) {
            ui.menuDialog().setTitle("保存済みPC").setMessage("接続に成功したPCをここから選べます")
                    .setPositiveButton("閉じる", null).show();
            return;
        }
        var labels = new String[hosts.length];
        for (int i = 0; i < hosts.length; i++) {
            String fp = prefs.fingerprintForHost(hosts[i]);
            String name = prefs.hostNameForHost(hosts[i], fp);
            labels[i] = name.isEmpty() ? hosts[i] : name + " (" + hosts[i] + ")";
        }
        ui.menuDialog().setTitle("保存済みPC").setItems(labels, (dialog, index) -> onSelected.accept(hosts[index]))
                .setNegativeButton("閉じる", null).show();
    }

    void showManualPair(String currentFingerprint, String currentPin, BiConsumer<String, String> onApply) {
        var panel = ui.dialogPanel();
        panel.addView(ui.label("通常は入力不要です。古いPCホストへ接続する場合や指紋を固定したい場合に使います。", 12, UiKit.MUTED));
        var fpField = ui.field(panel, "SHA-256 指紋（空欄で初回自動取得）", currentFingerprint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        var pinField = ui.field(panel, "6桁のPIN（空欄でPC承認方式）", currentPin,
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        ui.menuDialog().setTitle("手動設定（指紋・PIN）").setView(ui.scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setNeutralButton("クリア", (d, w) -> onApply.accept("", ""))
                .setPositiveButton("適用", (d, w) -> onApply.accept(
                        Wire.normalizeFingerprint(UiKit.normalized(fpField)),
                        UiKit.normalized(pinField).trim()))
                .show();
    }

    void showQuality(boolean currentMiniStats, boolean openDualTab, BiConsumer<Boolean, Integer> onSaved) {
        new QualitySettingsDialog(ui, prefs, this::showAdvancedTuning).show(currentMiniStats, openDualTab, onSaved);
    }

    void showAdvancedTuning() {
        var panel = ui.dialogPanel();
        panel.addView(ui.label("通常は既定値のままで問題ありません。変更は次回のストリーム接続から適用されます。", 12, UiKit.MUTED));
        panel.addView(ui.label("フレーム補間とキーフレームちらつき対策（CQP）は、画質ダイアログのトグルで設定します。ここには出ません。", 12, UiKit.MUTED));
        String pcLabel = prefs.activePcLabel();
        panel.addView(ui.label(pcLabel.isEmpty()
                ? "PC未選択のため既定値を編集中です。"
                : "この調整値は「" + pcLabel + "」用です。", 12, UiKit.MUTED));
        var savedTuning = prefs.effectiveTuningValues();
        var tuningFields = new EnumMap<TuningSetting, EditText>(TuningSetting.class);
        for (var setting : TuningSetting.values()) {
            // フレーム補間と CQP は画質ダイアログのトグルと完全に同じ設定のため、
            // ここには出さない（二重管理になって混乱するため）。
            if (setting == TuningSetting.USE_INTERPOLATION || setting == TuningSetting.LARGE_VBV_BUFFER) continue;
            String label = switch (setting) {
                case DECODE_FIRST_WAIT_US -> "デコーダー初回待ち (µs)";
                case DECODE_RETRY_DEADLINE_FRAMES -> "デコーダー再試行の上限 (フレーム周期の倍率)";
                case DECODE_RETRY_MAX -> "デコーダー再試行回数 (回)";
                case AUDIO_GAP_WAIT_MS -> "音声ギャップ待ち (ms)";
                case AUDIO_MAX_FORWARD_PACKETS -> "音声の最大先行パケット数 (パケット)";
                case KEYFRAME_THROTTLE_MS -> "キーフレーム要求スロットル (ms)";
                case REORDER_GRACE_MS -> "UDP 並び替え猶予 (ms、-1 = 自動)";
                case VIDEO_QUEUE_CAPACITY -> "映像受信キュー容量 (フレーム)";
                case MAX_REFRESH_RATE -> "画面リフレッシュレート最大固定 (0=配信FPS, 1=最大Hz)";
                case USE_AAUDIO -> "AAudio 排他低遅延出力 (0=AudioTrack, 1=AAudio)";
                case USE_GL_RENDER -> "GL アップスケール (0=直接表示, 1=バイキュービック, 2=FSR 1, 3=SGSR 1)";
                case USE_INTERPOLATION, LARGE_VBV_BUFFER -> throw new IllegalStateException("unreachable");
            };
            String defaultValue = setting.format(setting.defaultValue);
            ui.sectionHeading(panel, label + " ／ 既定 " + defaultValue, 6);
            int inputType = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED;
            if (setting.fractional) inputType |= InputType.TYPE_NUMBER_FLAG_DECIMAL;
            var field = ui.field(panel, label, setting.format(setting.read(savedTuning)), inputType);
            tuningFields.put(setting, field);
            ui.action(panel, "既定に戻す", () -> field.setText(defaultValue), false);
        }
        ui.menuDialog().setTitle("詳細調整（開発者向け）").setView(ui.scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setNeutralButton("すべて既定に戻す", (d, w) -> {
                    var defaults = new EnumMap<TuningSetting, String>(TuningSetting.class);
                    for (var s : TuningSetting.values()) defaults.put(s, s.format(s.defaultValue));
                    prefs.saveTuningSettings(defaults);
                    Toast.makeText(ui.context(), "詳細調整をすべて既定に戻しました", Toast.LENGTH_SHORT).show();
                })
                .setPositiveButton("保存", (d, w) -> {
                    var tuning = new EnumMap<TuningSetting, String>(TuningSetting.class);
                    tuningFields.forEach((setting, field) -> tuning.put(setting, field.getText().toString()));
                    prefs.saveTuningSettings(tuning);
                    Toast.makeText(ui.context(), "詳細調整を保存しました", Toast.LENGTH_SHORT).show();
                }).show();
    }

    void showHotspotConfig(String discoveredSsid, Runnable onSaved) {
        var panel = ui.dialogPanel();
        String initialSsid = (discoveredSsid != null && !discoveredSsid.isEmpty())
                ? discoveredSsid : prefs.hotspotSsid();
        String pcLabel = prefs.activePcLabel();
        var pcHeader = ui.label(pcLabel.isEmpty() ? "対象PC: 未選択（既定）" : "対象PC: " + pcLabel, 13, UiKit.ACCENT);
        pcHeader.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(pcHeader);
        panel.addView(ui.label("登録済みPCなら SSID・パスワードは自動同期されます。手動で設定・上書きしたい場合のみ入力してください。", 12, UiKit.MUTED));
        var ssidField = ui.field(panel, "PC ホットスポットの SSID", initialSsid,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        var passField = ui.field(panel, "PC ホットスポットのパスワード", prefs.hotspotPass(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        var wpa3Toggle = ui.toggle(panel, "WPA3 (SAE) を使用（Windows 11 向け）", prefs.hotspotWpa3());
        ui.menuDialog().setTitle("PC ホットスポット接続設定").setView(ui.scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    prefs.saveHotspotConfig(ssidField.getText().toString(), passField.getText().toString(), wpa3Toggle.isChecked());
                    if (ui.context() instanceof Activity activity) {
                        SecondaryWifiLink.requestPermissionIfNeeded(activity);
                    }
                    onSaved.run();
                }).show();
    }

    void showInput(HapticFeedback haptics, PadInput pad) {
        var raw = prefs.raw();
        var panel = ui.dialogPanel();
        var dead = ui.slider(panel, "スティックのデッドゾーン (%)", 0, 45, raw.getInt(RemotePrefs.KEY_DEAD, 15));
        var speed = ui.slider(panel, "マウス速度", 1, 50, raw.getInt(RemotePrefs.KEY_SPEED, 14));
        var accel = ui.slider(panel, "マウス加速カーブ (×0.1)", 10, 35, raw.getInt(RemotePrefs.KEY_ACCEL, 20));
        var chordGrace = ui.slider(panel, "START/SELECT 同時押し猶予 (ms)", 0, RemotePrefs.MAX_MODE_CHORD_GRACE_MS,
                raw.getInt(RemotePrefs.KEY_MODE_CHORD_GRACE_MS, RemotePrefs.DEFAULT_MODE_CHORD_GRACE_MS));
        panel.addView(ui.label("START ＋ SELECT 同時押し時の誤爆を防ぐ待ち時間です（0 で猶予なし）。", 12, UiKit.MUTED));
        var invert = ui.toggle(panel, "スティックの上下を反転", raw.getBoolean(RemotePrefs.KEY_INVERT, false));
        var swap = ui.toggle(panel, "A↔B と X↔Y を入れ替える", raw.getBoolean(RemotePrefs.KEY_SWAP, false));
        var binaryRt = ui.toggle(panel, "RT を二値入力にする（ゲームパッド）", raw.getBoolean(RemotePrefs.KEY_RT_BINARY, false));
        var rtThreshold = ui.slider(panel, "RT 切り替え位置 (%)", 0, RemotePrefs.MAX_RT_THRESHOLD_PERCENT,
                raw.getInt(RemotePrefs.KEY_RT_THRESHOLD_PERCENT, RemotePrefs.DEFAULT_RT_THRESHOLD_PERCENT));
        rtThreshold.setEnabled(binaryRt.isChecked());
        binaryRt.setOnCheckedChangeListener((button, checked) -> rtThreshold.setEnabled(checked));
        panel.addView(ui.label("設定した割合を超えると 255、以下では 0 を送ります。", 12, UiKit.MUTED));
        var rumble = ui.toggle(panel, "コントローラー振動フィードバック（ランブル）", raw.getBoolean(RemotePrefs.KEY_RUMBLE, false));
        var udpInput = ui.toggle(panel, "ポインタ入力を UDP で送る（速いが落ちることがある）", raw.getBoolean(RemotePrefs.KEY_UDP_INPUT, true));
        panel.addView(ui.label("OFF にするとポインタは TCP で送ります。ホストが UDP 入力に対応していない場合も TCP になります。", 12, UiKit.MUTED));
        panel.addView(ui.label("START ＋ SELECT の同時押しでモードを即切り替えます。", 12, UiKit.MUTED));
        ui.menuDialog().setTitle("入力設定").setView(ui.scroll(panel)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    raw.edit()
                            .putInt(RemotePrefs.KEY_DEAD, dead.getProgress())
                            .putInt(RemotePrefs.KEY_SPEED, speed.getProgress())
                            .putInt(RemotePrefs.KEY_ACCEL, accel.getProgress())
                            .putInt(RemotePrefs.KEY_MODE_CHORD_GRACE_MS, chordGrace.getProgress())
                            .putBoolean(RemotePrefs.KEY_INVERT, invert.isChecked())
                            .putBoolean(RemotePrefs.KEY_SWAP, swap.isChecked())
                            .putBoolean(RemotePrefs.KEY_RT_BINARY, binaryRt.isChecked())
                            .putInt(RemotePrefs.KEY_RT_THRESHOLD_PERCENT, rtThreshold.getProgress())
                            .putBoolean(RemotePrefs.KEY_RUMBLE, rumble.isChecked())
                            .putBoolean(RemotePrefs.KEY_UDP_INPUT, udpInput.isChecked())
                            .remove("modeKey")
                            .apply();
                    if (haptics != null) haptics.setEnabled(rumble.isChecked());
                    pad.configure(raw);
                }).show();
    }

    void showSessionLogs() {
        var ctx = ui.context();
        String logs = SessionLogStore.readAll(ctx);
        String body = logs.isEmpty()
                ? "まだ配信ログがありません（3秒以上の配信が終了すると自動で1件記録されます）。"
                : logs;
        var text = ui.label(body, 12, UiKit.TEXT);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        var panel = ui.column();
        panel.setPadding(ui.dp(18), ui.dp(12), ui.dp(18), ui.dp(12));
        panel.addView(text);
        var dialog = ui.menuDialog()
                .setTitle("配信ログ（直近30件・終了時のみ保存）")
                .setView(ui.scroll(panel))
                .setPositiveButton("閉じる", null);
        if (!logs.isEmpty()) {
            dialog.setNeutralButton("コピー", (d, w) -> {
                var cm = ctx.getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("PocketFitRemoteLogs", logs));
                    Toast.makeText(ctx, "配信ログをコピーしました", Toast.LENGTH_SHORT).show();
                }
            });
            dialog.setNegativeButton("履歴クリア", (d, w) -> {
                SessionLogStore.clear(ctx);
                Toast.makeText(ctx, "配信ログをクリアしました", Toast.LENGTH_SHORT).show();
            });
        }
        dialog.show();
    }
}
