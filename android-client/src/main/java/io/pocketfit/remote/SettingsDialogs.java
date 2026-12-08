package io.pocketfit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Toast;

import java.util.EnumMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import io.pocketfit.remote.RemotePrefs.TuningSetting;

final class SettingsDialogs {
    private final UiKit ui;
    private final RemotePrefs prefs;

    SettingsDialogs(UiKit ui, RemotePrefs prefs) {
        this.ui = ui;
        this.prefs = prefs;
    }

    void showSavedHosts(Consumer<String> onSelected) {
        var hosts = prefs.savedHosts().stream().sorted().toArray(String[]::new);
        if (hosts.length == 0) {
            ui.menuDialog().setTitle("保存済みPC").setMessage("接続に成功したPCをここから選べます")
                    .setPositiveButton("閉じる", null).show();
            return;
        }
        ui.menuDialog().setTitle("保存済みPC").setItems(hosts, (dialog, index) -> onSelected.accept(hosts[index]))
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
        var panel = ui.dialogPanel();
        final RemotePrefs.QualityProfile[] edits = { prefs.singleProfile(), prefs.dualProfile() };
        final int[] activeTab = { openDualTab ? 1 : 0 };

        ui.sectionHeading(panel, "編集する回線プロファイル", 0);
        var profileGroup = ui.radioChoices(panel, activeTab[0],
                new int[] {0, 1}, new String[] {"1回線（通常/HS/USB）", "2回線（UDP×2）"});
        var profileHint = ui.label("", 12, UiKit.MUTED);
        panel.addView(profileHint);
        Button resetDualBtn = ui.action(panel, "2回線の推奨設定を適用（1080p / 90 FPS / 30 Mbps / 35ms / ABR OFF）", () -> { }, false);

        RemotePrefs.QualityProfile initial = edits[activeTab[0]];
        panel.addView(ui.label("音声バッファ（遅延 ↔ 音切れ耐性）", 14, UiKit.TEXT));
        var presetRow = new LinearLayout(ui.context());
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(presetRow);
        SeekBar audioBuf = ui.slider(panel, "開始バッファ (ms)", StreamAudio.MIN_BUFFER_MS, StreamAudio.MAX_BUFFER_MS, initial.audioBufferMs());
        ui.action(presetRow, "映像優先 35ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_VIDEO_PRIORITY_MS), false);
        ui.action(presetRow, "バランス 60ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_BALANCED_MS), false);
        ui.action(presetRow, "音声優先 100ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_AUDIO_PRIORITY_MS), false);
        panel.addView(ui.label("小さいほど音の遅延が減り映像と揃います。音切れが出る場合は統計の「切」を見ながら少しずつ上げてください。", 12, UiKit.MUTED));

        ui.sectionHeading(panel, "解像度", 8);
        var resGroup = ui.radioChoices(panel, initial.height(),
                new int[] {720, 1080, 1440}, new String[] {"720p", "1080p", "1440p"});
        panel.addView(ui.label("1440pは2560×1440モニターでCPU縮小を省くゼロコピー配信になり低遅延です。", 12, UiKit.MUTED));

        ui.sectionHeading(panel, "フレームレート (FPS)", 6);
        var fpsGroup = ui.radioChoices(panel, initial.fps(),
                new int[] {30, 60, 90, 120}, new String[] {"30", "60", "90", "120"});
        var rate = ui.slider(panel, "ビットレート (Mbps)", 10, 50, Math.min(50, initial.bitrate()));

        ui.sectionHeading(panel, "映像コーデック（非対応時は自動フォールバック）", 6);
        var codecGroup = ui.radioChoices(panel, initial.videoCodec(),
                new int[] {StreamMedia.CODEC_AV1, StreamMedia.CODEC_HEVC, StreamMedia.CODEC_H264},
                new String[] {"AV1優先", "HEVC優先", "H.264"});
        var opus = ui.toggle(panel, "Opus 音声圧縮（Wi-Fi 帯域節約・UDP×2 音声対応）", initial.preferOpus());
        var udp = ui.toggle(panel, "Wi-Fi 低遅延 UDP 転送（FEC パケット補正）", initial.preferUdp());
        var adaptive = ui.toggle(panel, "回線に合わせてビットレートを調整（ABR）", initial.adaptiveBitrate());

        Runnable captureCurrent = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            edits[idx] = new RemotePrefs.QualityProfile(
                    UiKit.selectedRadioValue(resGroup, edits[idx].height()),
                    UiKit.selectedRadioValue(fpsGroup, edits[idx].fps()),
                    rate.getProgress(),
                    UiKit.selectedRadioValue(codecGroup, edits[idx].videoCodec()),
                    opus.isChecked(),
                    isDual || udp.isChecked(),
                    adaptive.isChecked(),
                    StreamAudio.clampBufferMs(audioBuf.getProgress()));
        };

        Runnable loadActive = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            RemotePrefs.QualityProfile p = edits[idx];
            audioBuf.setProgress(p.audioBufferMs());
            UiKit.selectRadioValue(resGroup, p.height());
            UiKit.selectRadioValue(fpsGroup, p.fps());
            rate.setProgress(Math.min(50, Math.max(10, p.bitrate())));
            UiKit.selectRadioValue(codecGroup, p.videoCodec());
            opus.setChecked(p.preferOpus());
            udp.setChecked(isDual || p.preferUdp());
            udp.setEnabled(!isDual);
            adaptive.setChecked(p.adaptiveBitrate());
            resetDualBtn.setVisibility(isDual ? View.VISIBLE : View.GONE);
            profileHint.setText(isDual
                    ? "2回線（UDP×2）接続時に使われる設定です。UDP は常に有効で、固定ビットレート（ABR OFF）が安定します。"
                    : "通常Wi-Fi・ホットスポット単体・USB接続時に使われる設定です。");
        };

        resetDualBtn.setOnClickListener(v -> {
            edits[1] = RemotePrefs.recommendedDualProfile();
            loadActive.run();
        });
        profileGroup.setOnCheckedChangeListener((group, checkedId) -> {
            captureCurrent.run();
            activeTab[0] = UiKit.selectedRadioValue(profileGroup, 0);
            loadActive.run();
        });
        loadActive.run();

        ui.sectionHeading(panel, "共通設定（全モード共通）", 10);
        var subframes = ui.toggle(panel, "サブフレーム転送（試験的）", prefs.preferSubframes());
        panel.addView(ui.label("対応する NVIDIA NVENC ホストで H.264 / HEVC / AV1 の先行送信を行います（非対応時は自動切替）。", 12, UiKit.MUTED));
        ui.sectionHeading(panel, "配信モニター", 4);
        var monitorGroup = ui.radioChoices(panel, prefs.monitor(),
                new int[] {-1, 0, 1}, new String[] {"PC設定", "モニター1", "モニター2"});
        var volume = ui.slider(panel, "音量 (%)", 0, 100, prefs.volume());
        var showMini = ui.toggle(panel, "配信中にミニ統計（FPS・遅延）を表示", currentMiniStats);

        ui.sectionHeading(panel, "詳細調整", 10);
        panel.addView(ui.label("変更は次回のストリーム接続から適用されます。", 12, UiKit.MUTED));
        var savedTuning = prefs.raw().getAll();
        var tuningFields = new EnumMap<TuningSetting, EditText>(TuningSetting.class);
        for (var setting : TuningSetting.values()) {
            String label = switch (setting) {
                case DECODE_FIRST_WAIT_US -> "デコーダー初回待ち (µs)";
                case DECODE_RETRY_DEADLINE_FRAMES -> "デコーダー再試行の上限 (フレーム周期の倍率)";
                case DECODE_RETRY_MAX -> "デコーダー再試行回数 (回)";
                case AUDIO_GAP_WAIT_MS -> "音声ギャップ待ち (ms)";
                case AUDIO_MAX_FORWARD_PACKETS -> "音声の最大先行パケット数 (パケット)";
                case KEYFRAME_THROTTLE_MS -> "キーフレーム要求スロットル (ms)";
                case REORDER_GRACE_MS -> "UDP 並び替え猶予 (ms、-1 = 自動)";
                case VIDEO_QUEUE_CAPACITY -> "映像受信キュー容量 (フレーム)";
            };
            String defaultValue = setting.format(setting.defaultValue);
            ui.sectionHeading(panel, label + " ／ 既定 " + defaultValue, 6);
            int inputType = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED;
            if (setting.fractional) inputType |= InputType.TYPE_NUMBER_FLAG_DECIMAL;
            var field = ui.field(panel, label, setting.format(setting.read(savedTuning)), inputType);
            tuningFields.put(setting, field);
            ui.action(panel, "既定に戻す", () -> field.setText(defaultValue), false);
        }

        ui.menuDialog().setTitle("画質・音量・表示").setView(ui.scroll(panel)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    captureCurrent.run();
                    boolean miniEnabled = showMini.isChecked();
                    int vol = volume.getProgress();
                    int monitor = UiKit.selectedRadioValue(monitorGroup, -1);
                    var tuning = new EnumMap<TuningSetting, String>(TuningSetting.class);
                    tuningFields.forEach((setting, field) -> tuning.put(setting, field.getText().toString()));
                    prefs.saveQualitySettings(edits[0], edits[1], monitor, vol, miniEnabled, subframes.isChecked(), tuning);
                    onSaved.accept(miniEnabled, vol);
                }).show();
    }

    void showHotspotConfig(String discoveredSsid, Runnable onSaved) {
        var panel = ui.dialogPanel();
        String initialSsid = (discoveredSsid != null && !discoveredSsid.isEmpty())
                ? discoveredSsid : prefs.hotspotSsid();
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
