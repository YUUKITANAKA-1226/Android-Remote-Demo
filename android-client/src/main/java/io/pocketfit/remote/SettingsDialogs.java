package io.pocketfit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.text.InputType;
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
    interface ConnectionToolsCallbacks {
        void onApplyIp(String ip);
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

    void showConnectionTools(String currentIp, boolean showRegisterRfcomm, ConnectionToolsCallbacks cb) {
        var panel = ui.dialogPanel();
        ui.sectionHeading(panel, "接続先 PC（手動設定）", 0);
        panel.addView(ui.label("通常はホーム画面の自動検出だけで接続できます。自動検出できない場合や手動設定したい場合に使います。", 12, UiKit.MUTED));
        var ipField = ui.field(panel, "PCのIPv4アドレス", currentIp == null ? "" : currentIp,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

        var row1 = ui.actions(panel);
        ui.action(row1, "保存済みPC", cb::onOpenSavedHosts, false);
        ui.action(row1, "手動設定（指紋・PIN）", cb::onOpenManualPair, false);

        var row2 = ui.actions(panel);
        ui.action(row2, "HS設定（ホットスポット）", cb::onOpenHotspotConfig, false);

        ui.sectionHeading(panel, "Bluetooth 入力管理", 10);
        panel.addView(ui.label("RFCOMM / BT HID のペアリングや接続先PCを切り替えたい場合に使います。", 12, UiKit.MUTED));
        var btRow1 = ui.actions(panel);
        ui.action(btRow1, "OSペアリング", cb::onBluetoothOsPair, false);
        ui.action(btRow1, "PCを選択・再接続", cb::onBluetoothChoosePc, true);

        var btRow2 = ui.actions(panel);
        if (showRegisterRfcomm) {
            ui.action(btRow2, "ペアリング済みPCを登録", cb::onBluetoothRegisterPc, false);
        }
        ui.action(btRow2, "Bluetooth切断", cb::onBluetoothDisconnect, false);

        ui.menuDialog().setTitle("接続詳細・Bluetooth管理").setView(ui.scroll(panel))
                .setNegativeButton("閉じる", null)
                .setPositiveButton("IPを適用", (d, w) -> cb.onApplyIp(UiKit.normalized(ipField).trim()))
                .show();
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
        String pcLabel = prefs.activePcLabel();
        panel.addView(ui.label(pcLabel.isEmpty()
                ? "PC未選択のため既定の設定を編集中です。PCを選ぶとそのPC用の設定になります。"
                : "この設定は「" + pcLabel + "」用です。PCを切り替えると設定も切り替わります。", 12, UiKit.MUTED));
        final RemotePrefs.QualityProfile[] edits = { prefs.singleProfile(), prefs.dualProfile() };
        final int[] activeTab = { openDualTab ? 1 : 0 };
        final Integer[] presetMaxRefresh = { null };
        final Boolean[] presetUseAAudio = { null };

        ui.sectionHeading(panel, "編集する回線プロファイル", 0);
        var profileGroup = ui.radioChoices(panel, activeTab[0],
                new int[] {0, 1}, new String[] {"1回線（通常/HS/USB）", "2回線"});
        var profileHint = ui.label("", 12, UiKit.MUTED);
        panel.addView(profileHint);
        Button actionGameBtn = ui.action(panel, "アクションゲーム向けを適用（1080p / 90 FPS / 35 Mbps / PCM5 / 25ms / FPS同期）", () -> { }, true);
        Button ultraLowBtn = ui.action(panel, "超低遅延・音ゲー向けを適用（1080p / 90 FPS / 30 Mbps / PCM5 / 18ms / 最大Hz）", () -> { }, false);
        Button resetProfileBtn = ui.action(panel, "安定推奨を適用（1080p / 90 FPS / 30 Mbps / Opus5 / 35ms / ABR OFF）", () -> { }, false);
        Button fullWirelessDualBtn = ui.action(panel, "完全無線・2回線向けを適用（1080p / 60 FPS / 20 Mbps / PCM5 / 35ms）", () -> { }, false);
        Button upscaleBtn = ui.action(panel, "アップスケール向けを適用（720p / 60 FPS / 10 Mbps / Opus5 / 35ms）", () -> { }, false);
        Button interpBtn = ui.action(panel, "フレーム補間向けを適用（1080p / 30 FPS / 20 Mbps / Opus5 / 35ms）", () -> { }, false);

        RemotePrefs.QualityProfile initial = edits[activeTab[0]];
        ui.sectionHeading(panel, "音声バッファ（遅延 ↔ 音切れ耐性）", 8);
        var presetRow = new LinearLayout(ui.context());
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        panel.addView(presetRow);
        SeekBar audioBuf = ui.slider(panel, "開始バッファ (ms)", StreamAudio.MIN_BUFFER_MS, StreamAudio.MAX_BUFFER_MS, initial.audioBufferMs());
        ui.action(presetRow, "超低 18ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_ULTRA_LOW_MS), false);
        ui.action(presetRow, "映像 35ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_VIDEO_PRIORITY_MS), false);
        ui.action(presetRow, "標準 60ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_BALANCED_MS), false);
        ui.action(presetRow, "音声 100ms", () -> audioBuf.setProgress(StreamAudio.DEFAULT_AUDIO_PRIORITY_MS), false);
        panel.addView(ui.label("小さいほど音の遅延が減ります（最小 5ms）。統計の「切」を見ながら音切れ 0 の最小値に合わせてください。", 12, UiKit.MUTED));

        ui.sectionHeading(panel, "解像度・FPS・ビットレート", 8);
        var resGroup = ui.radioChoices(panel, initial.height(),
                new int[] {720, 1080, 1440}, new String[] {"720p", "1080p", "1440p"});
        var fpsGroup = ui.radioChoices(panel, initial.fps(),
                new int[] {30, 40, 60, 90, 120}, new String[] {"30", "40", "60", "90", "120"});
        // CQP (キーフレームちらつき対策) がオンのとき、ビットレートは目標値ではなく
        // 上限になります。CQP は品質を固定してビットレートを内容に応じて自動で
        // 変えるため、実際の使用量は上限より低くなります。
        boolean cqpOn = prefs.streamTuning().largeVbvBuffer();
        var rate = ui.slider(panel, cqpOn ? "最大ビットレート (Mbps)" : "ビットレート (Mbps)", 10, 50, Math.min(50, initial.bitrate()));
        var rateHint = ui.label(cqpOn
                ? "CQP（ちらつき対策）がオンです。上の値は上限で、実際には内容に応じて自動で変わります。静止画では低く収まります。"
                : "CBR では上のビットレートを常に使います。", 12, UiKit.MUTED);
        panel.addView(rateHint);
        var cqpToggle = ui.toggle(panel, "キーフレームちらつき対策（CQP固定品質）", cqpOn);
        cqpToggle.setOnCheckedChangeListener((button, checked) -> {
            rateHint.setText(checked
                    ? "CQP（ちらつき対策）がオンです。上の値は上限で、実際には内容に応じて自動で変わります。静止画では低く収まります。"
                    : "CBR では上のビットレートを常に使います。");
        });

        ui.sectionHeading(panel, "映像・音声方式", 6);
        var codecGroup = ui.radioChoices(panel, initial.videoCodec(),
                new int[] {StreamMedia.CODEC_AV1, StreamMedia.CODEC_HEVC, StreamMedia.CODEC_H264},
                new String[] {"AV1優先", "HEVC優先", "H.264"});
        var opus = ui.toggle(panel, "Opus 5ms 音声圧縮（OFF＝5ms 非圧縮 PCM / UDP×2 対応で最低遅延）", initial.preferOpus());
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
            actionGameBtn.setText(isDual
                    ? "アクションゲーム向けを適用（1080p / 90 FPS / 35 Mbps / PCM5 / 25ms / FPS同期）"
                    : "アクションゲーム向けを適用（1080p / 60 FPS / 25 Mbps / Opus5 / 35ms / FPS同期）");
            ultraLowBtn.setText(isDual
                    ? "超低遅延・音ゲー向けを適用（1080p / 90 FPS / 30 Mbps / PCM5 / 18ms / 最大Hz）"
                    : "超低遅延・音ゲー向けを適用（1080p / 90 FPS / 30 Mbps / PCM5 / 18ms / 最大Hz）");
            resetProfileBtn.setText(isDual
                    ? "2回線の安定推奨を適用（1080p / 90 FPS / 30 Mbps / Opus5 / 35ms / ABR OFF）"
                    : "1回線の標準設定を適用（1080p / 60 FPS / 20 Mbps / Opus5 / 35ms / ABR OFF）");
            fullWirelessDualBtn.setText(isDual
                    ? "完全無線・2回線向けを適用（1080p / 60 FPS / 20 Mbps / PCM5 / 35ms）"
                    : "完全無線向けは2回線プロファイルで選択できます");
            fullWirelessDualBtn.setEnabled(isDual);
            profileHint.setText(isDual
                    ? "UDP×2 と FEC分離で共通の設定です。完全無線で同じチャネルを共有する場合は、低負荷プリセットから始めてください。"
                    : "通常Wi-Fi・ホットスポット単体・USB接続時に使われる設定です。");
        };

        resetProfileBtn.setOnClickListener(v -> {
            int idx = activeTab[0];
            edits[idx] = idx == 1 ? RemotePrefs.recommendedDualProfile() : RemotePrefs.recommendedSingleProfile();
            presetMaxRefresh[0] = 0;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "安定推奨プリセットを適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });
        profileGroup.setOnCheckedChangeListener((group, checkedId) -> {
            captureCurrent.run();
            activeTab[0] = UiKit.selectedRadioValue(profileGroup, 0);
            loadActive.run();
        });
        loadActive.run();

        ui.sectionHeading(panel, "共通設定（全モード共通）", 10);
        var subframes = ui.toggle(panel, "サブフレーム転送（NVIDIA NVENC 低遅延）", prefs.preferSubframes());
        int initialGlMode = prefs.streamTuning().glUpscaleMode();
        final boolean[] initialFsr = { initialGlMode == GlVideoRenderer.MODE_FSR1 };
        var fsr = ui.toggle(panel, "FSR 1 アップスケール（表示解像度へ拡大・シャープ化）", initialFsr[0]);
        final boolean[] initialInterp = { prefs.streamTuning().useInterpolation() };
        var interp = ui.toggle(panel, "フレーム補間（30fps → 60fps相当に補間・場面転換では補間を止める）", initialInterp[0]);
        // FSR and interpolation are independent (they combine, like DLSS
        // super-resolution + frame generation), so no mutual exclusion.
        fullWirelessDualBtn.setOnClickListener(v -> {
            if (activeTab[0] != 1) return;
            edits[1] = RemotePrefs.fullWirelessDualProfile();
            subframes.setChecked(true);
            presetMaxRefresh[0] = 0;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "完全無線・2回線向けプリセットを適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });
        upscaleBtn.setOnClickListener(v -> {
            int idx = activeTab[0];
            edits[idx] = RemotePrefs.upscaleProfile();
            fsr.setChecked(true);
            interp.setChecked(false);
            presetMaxRefresh[0] = 0;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "アップスケール向けプリセットを適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });
        interpBtn.setOnClickListener(v -> {
            int idx = activeTab[0];
            edits[idx] = RemotePrefs.interpProfile();
            interp.setChecked(true);
            fsr.setChecked(false);
            presetMaxRefresh[0] = 0;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "フレーム補間向けプリセットを適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });
        ui.sectionHeading(panel, "配信モニター", 4);
        var monitorGroup = ui.radioChoices(panel, prefs.monitor(),
                new int[] {-1, 0, 1}, new String[] {"PC設定", "モニター1", "モニター2"});
        var volume = ui.slider(panel, "音量 (%)", 0, 100, prefs.volume());
        var showMini = ui.toggle(panel, "配信中にミニ統計（FPS・遅延）を表示", currentMiniStats);
        ui.action(panel, "詳細チューニング（開発者向け）を開く…", this::showAdvancedTuning, false);

        actionGameBtn.setOnClickListener(v -> {
            int idx = activeTab[0];
            edits[idx] = RemotePrefs.actionGameProfile(idx == 1);
            subframes.setChecked(true);
            presetMaxRefresh[0] = 0;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "アクションゲーム向け（滑らかFPS同期・AAudio）を適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });

        ultraLowBtn.setOnClickListener(v -> {
            int idx = activeTab[0];
            edits[idx] = RemotePrefs.ultraLowLatencyProfile();
            subframes.setChecked(true);
            presetMaxRefresh[0] = 1;
            presetUseAAudio[0] = true;
            loadActive.run();
            Toast.makeText(ui.context(), "超低遅延・音ゲー向け（最大Hz固定・AAudio）を適用しました（下の「保存」で確定）", Toast.LENGTH_SHORT).show();
        });

        if (!pcLabel.isEmpty()) {
            ui.action(panel, "このPCの設定を既定に戻す", () -> {
                prefs.clearPcSettings();
                edits[0] = prefs.singleProfile();
                edits[1] = prefs.dualProfile();
                presetMaxRefresh[0] = null;
                presetUseAAudio[0] = null;
                loadActive.run();
                UiKit.selectRadioValue(monitorGroup, prefs.monitor());
                subframes.setChecked(prefs.preferSubframes());
                fsr.setChecked(false);
                interp.setChecked(false);
                // clearPcSettings() also clears the per-PC tuning, so the
                // CQP toggle (default off) is reset too.
                cqpToggle.setChecked(false);
                Toast.makeText(ui.context(), "このPCの設定を既定に戻しました", Toast.LENGTH_SHORT).show();
            }, false);
        }

        ui.menuDialog().setTitle("画質・プリセット・音声").setView(ui.scroll(panel)).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    captureCurrent.run();
                    boolean miniEnabled = showMini.isChecked();
                    int vol = volume.getProgress();
                    int monitor = UiKit.selectedRadioValue(monitorGroup, -1);
                    EnumMap<TuningSetting, String> tuning = null;
                    // FSR and interpolation are independent settings; write
                    // each only when its toggle actually changed, so a
                    // bicubic/SGSR mode set in advanced tuning is never
                    // clobbered by opening this dialog. The CQP toggle is
                    // likewise written only when changed.
                    boolean fsrChanged = fsr.isChecked() != initialFsr[0];
                    boolean interpChanged = interp.isChecked() != initialInterp[0];
                    boolean cqpChecked = cqpToggle.isChecked();
                    if (presetMaxRefresh[0] != null || presetUseAAudio[0] != null || fsrChanged || interpChanged || cqpChecked != cqpOn) {
                        tuning = new EnumMap<>(TuningSetting.class);
                        if (presetMaxRefresh[0] != null) tuning.put(TuningSetting.MAX_REFRESH_RATE, String.valueOf(presetMaxRefresh[0]));
                        if (presetUseAAudio[0] != null) tuning.put(TuningSetting.USE_AAUDIO, presetUseAAudio[0] ? "1" : "0");
                        if (fsrChanged) tuning.put(TuningSetting.USE_GL_RENDER, fsr.isChecked() ? "2" : "0");
                        if (interpChanged) tuning.put(TuningSetting.USE_INTERPOLATION, interp.isChecked() ? "1" : "0");
                        if (cqpChecked != cqpOn) tuning.put(TuningSetting.LARGE_VBV_BUFFER, cqpChecked ? "1" : "0");
                    }
                    prefs.saveQualitySettings(edits[0], edits[1], monitor, vol, miniEnabled, subframes.isChecked(), tuning);
                    onSaved.accept(miniEnabled, vol);
                }).show();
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
                case USE_GL_RENDER -> "GLアップスケール (0=直接表示, 1=バイキュービック, 2=FSR1, 3=SGSR1) ※画質ダイアログの FSR トグルと同じ設定";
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
        panel.addView(ui.label(pcLabel.isEmpty()
                ? "登録済みPCなら SSID・パスワードは自動同期されます。手動で設定・上書きしたい場合のみ入力してください。"
                : "登録済みPCなら SSID・パスワードは自動同期されます（「" + pcLabel + "」用に保存します）。手動で設定・上書きしたい場合のみ入力してください。", 12, UiKit.MUTED));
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
