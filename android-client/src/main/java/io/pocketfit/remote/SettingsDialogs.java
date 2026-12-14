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
        void onApplyHostConfig(String ip, String wolMac);
        void onApplyInternetMode(boolean enabled, String tailscaleIp);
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

    void showConnectionTools(String currentIp, String currentWolMac, boolean showRegisterRfcomm, ConnectionToolsCallbacks cb) {
        var panel = ui.dialogPanel();
        ui.sectionHeading(panel, "接続先 PC（手動設定）", 0);
        panel.addView(ui.label("通常はホーム画面の自動検出だけで接続できます。自動検出できない場合や手動設定したい場合に使います。", 12, UiKit.MUTED));
        var ipField = ui.field(panel, "PCのIPv4アドレス", currentIp == null ? "" : currentIp,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        var macField = ui.field(panel, "WoL MACアドレス（任意・自動取得 / 例: AA:BB:CC:DD:EE:FF）",
                currentWolMac == null ? "" : currentWolMac,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        var row1 = ui.actions(panel);
        ui.action(row1, "保存済みPC", cb::onOpenSavedHosts, false);
        ui.action(row1, "手動設定（指紋・PIN）", cb::onOpenManualPair, false);

        var row2 = ui.actions(panel);
        ui.action(row2, "HS設定（ホットスポット）", cb::onOpenHotspotConfig, false);

        // インターネットモード（設計書 4.）：外出先から Tailscale 経由で接続する。
        // 初回は家庭内 LAN でのペアリングが必須。遠隔接続時は 6桁 PIN も必要。
        ui.sectionHeading(panel, "インターネットモード（外出先・Tailscale）", 10);
        panel.addView(ui.label("外出先から Tailscale 経由で接続します。まず家庭内 LAN でペアリングし、Windows 側でこの端末の遠隔接続を許可しておく必要があります。", 12, UiKit.MUTED));
        var internetToggle = ui.toggle(panel, "インターネットモード（Tailscale 経由で接続）", prefs.internetMode());
        var tailscaleField = ui.field(panel, "ホストの Tailscale IP（例：100.x.x.x）", prefs.tailscaleIp(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);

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

        ui.menuDialog().setTitle("接続詳細・Bluetooth管理").setView(ui.scroll(panel))
                .setNegativeButton("閉じる", null)
                .setPositiveButton("適用", (d, w) -> {
                    cb.onApplyHostConfig(UiKit.normalized(ipField).trim(), UiKit.normalized(macField).trim());
                    cb.onApplyInternetMode(internetToggle.isChecked(), UiKit.normalized(tailscaleField).trim());
                })
                .show();
    }

    // インターネットモード（設計書 3.3）：遠隔接続用の 6桁 PIN 入力。
    // PIN はメモリ内でのみ使い、保存しない。6桁の数字以外は受け付けない。
    void showRemotePin(Consumer<char[]> onPin) {
        var panel = ui.dialogPanel();
        panel.addView(ui.label("外出先からの接続には、Windows 側で設定した 6桁の遠隔接続用 PIN が必要です。PIN はこの端末に保存されません。", 12, UiKit.MUTED));
        var pinField = ui.field(panel, "6桁のPIN", "",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        var dialog = ui.menuDialog().setTitle("遠隔接続用 PIN").setView(ui.scroll(panel))
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("接続", null)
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
        var panel = ui.dialogPanel();
        String pcLabel = prefs.activePcLabel();
        panel.addView(ui.label(pcLabel.isEmpty()
                ? "PC未選択のため既定の設定を編集中です。PCを選ぶとそのPC用の設定になります。"
                : "この設定は「" + pcLabel + "」用です。PCを切り替えると設定も切り替わります。", 12, UiKit.MUTED));
        final RemotePrefs.QualityProfile[] edits = { prefs.singleProfile(), prefs.dualProfile(), prefs.usbProfile() };
        final int[] activeTab = { openDualTab ? 1 : 0 };
        final boolean[] presetApplied = { false };

        ui.sectionHeading(panel, "編集する回線プロファイル", 0);
        var profileGroup = ui.radioChoices(panel, activeTab[0],
                new int[] {2, 0, 1}, new String[] {"USB", "1回線（Wi-Fi）", "2回線"});
        var profileHint = ui.label("", 12, UiKit.MUTED);
        panel.addView(profileHint);
        Button lowLatencyBtn = ui.action(panel, "低遅延を適用（1080p / 60 FPS / 25 Mbps / Opus 5ms / 35ms）", () -> { }, true);
        panel.addView(ui.label("通常Wi-Fiで実機検証済み。ABR・CQP・FSR・補間をオフにし、サブフレームとAAudioをオンにします。", 12, UiKit.MUTED));
        Button dataSaverBtn = ui.action(panel, "省データを適用（720p / 30 FPS / 2 Mbps / FSR1＋補間 / 約 1.1 GB/h）", () -> { }, false);
        Button ultraSaverBtn = ui.action(panel, "超節約を適用（540p / 30 FPS / 1 Mbps / FSR1＋補間 / 約 0.6 GB/h）", () -> { }, false);
        Button extremeSaverBtn = ui.action(panel, "極限を適用（480p / 30 FPS / 0.5 Mbps / Opus 48k / 約 280 MB/h）", () -> { }, false);
        panel.addView(ui.label("外出先・モバイル回線向け。AV1・Opus・ABR・CQP・FSR 1・30→60fps補間を有効にして通信量を抑えます。", 12, UiKit.MUTED));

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
                new int[] {480, 540, 720, 1080, 1440}, new String[] {"480p", "540p", "720p", "1080p", "1440p"});
        var fpsGroup = ui.radioChoices(panel, initial.fps(),
                new int[] {30, 40, 60, 90, 120}, new String[] {"30", "40", "60", "90", "120"});
        // CQP (キーフレームちらつき対策) がオンのとき、ビットレートは目標値ではなく
        // 上限になります。CQP は品質を固定してビットレートを内容に応じて自動で
        // 変えるため、実際の使用量は上限より低くなります。
        boolean cqpOn = prefs.streamTuning().largeVbvBuffer();
        final Runnable[] updateDataUsageRef = { () -> { } };
        var rate = ui.slider(panel, cqpOn ? "最大ビットレート (Mbps)" : "ビットレート (Mbps)", 1, 50,
                Math.max(1, Math.min(50, initial.bitrate())), () -> updateDataUsageRef[0].run());
        var dataUsageLabel = ui.label("", 12, UiKit.ACCENT);
        panel.addView(dataUsageLabel);
        var rateHint = ui.label(cqpOn
                ? "CQP（ちらつき対策）がオンです。上の値は上限で、実際には内容に応じて自動で変わります。静止画では低く収まります。"
                : "CBR では上のビットレートを常に使います。", 12, UiKit.MUTED);
        panel.addView(rateHint);
        var cqpToggle = ui.toggle(panel, "キーフレームちらつき対策（CQP固定品質）", cqpOn);
        var ultraLowToggle = ui.toggle(panel, "極限省データ（映像 0.5 Mbps＋Opus 48 kbps 音声）", prefs.ultraLow());
        var noAudioToggle = ui.toggle(panel, "音声をオフにする（無音で通信量・バッテリーを節約）", prefs.noAudio());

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
                    isDual || (idx == 0 && udp.isChecked()),
                    adaptive.isChecked(),
                    StreamAudio.clampBufferMs(audioBuf.getProgress()));
        };

        Runnable updateDataUsage = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            boolean isUsb = idx == 2;
            var current = new RemotePrefs.QualityProfile(
                    UiKit.selectedRadioValue(resGroup, edits[idx].height()),
                    UiKit.selectedRadioValue(fpsGroup, edits[idx].fps()),
                    Math.max(1, rate.getProgress()),
                    UiKit.selectedRadioValue(codecGroup, edits[idx].videoCodec()),
                    opus.isChecked(),
                    isDual || (idx == 0 && udp.isChecked()),
                    adaptive.isChecked(),
                    StreamAudio.clampBufferMs(audioBuf.getProgress()));
            boolean variableHint = cqpToggle.isChecked() || adaptive.isChecked();
            boolean fecSplit = isDual && prefs.wifiMode() == RemotePrefs.WIFI_MODE_FEC_SPLIT;
            dataUsageLabel.setText(RemotePrefs.formatDataUsageDetail(
                    current, isUsb, isDual, fecSplit, variableHint, ultraLowToggle.isChecked(), noAudioToggle.isChecked()));
        };

        updateDataUsageRef[0] = updateDataUsage;
        cqpToggle.setOnCheckedChangeListener((button, checked) -> {
            rateHint.setText(checked
                    ? "CQP（ちらつき対策）がオンです。上の値は上限で、実際には内容に応じて自動で変わります。静止画では低く収まります。"
                    : "CBR では上のビットレートを常に使います。");
            updateDataUsage.run();
        });
        ultraLowToggle.setOnCheckedChangeListener((button, checked) -> updateDataUsage.run());
        noAudioToggle.setOnCheckedChangeListener((button, checked) -> updateDataUsage.run());
        opus.setOnCheckedChangeListener((button, checked) -> updateDataUsage.run());
        udp.setOnCheckedChangeListener((button, checked) -> updateDataUsage.run());
        adaptive.setOnCheckedChangeListener((button, checked) -> updateDataUsage.run());

        Runnable loadActive = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            RemotePrefs.QualityProfile p = edits[idx];
            audioBuf.setProgress(p.audioBufferMs());
            UiKit.selectRadioValue(resGroup, p.height());
            UiKit.selectRadioValue(fpsGroup, p.fps());
            rate.setProgress(p.bitrate());
            UiKit.selectRadioValue(codecGroup, p.videoCodec());
            opus.setChecked(p.preferOpus());
            udp.setChecked(isDual || (idx == 0 && p.preferUdp()));
            udp.setEnabled(idx == 0);
            adaptive.setChecked(p.adaptiveBitrate());
            profileHint.setText(idx == 2 ? "USB 直結（TCP）専用・全PC共通です。切断後は同じPCの1回線設定で再接続します。" : isDual
                    ? "UDP×2 と FEC分離で共通の設定です。"
                    : "通常Wi-Fi・ホットスポット単体・USB切断後のWi-Fi接続に使います。");
            updateDataUsage.run();
        };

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
        ui.sectionHeading(panel, "配信モニター", 4);
        var monitorGroup = ui.radioChoices(panel, prefs.monitor(),
                new int[] {-1, 0, 1}, new String[] {"PC設定", "モニター1", "モニター2"});
        var volume = ui.slider(panel, "音量 (%)", 0, 100, prefs.volume());
        var showMini = ui.toggle(panel, "配信中にミニ統計（FPS・遅延）を表示", currentMiniStats);
        ui.action(panel, "詳細チューニング（開発者向け）を開く…", this::showAdvancedTuning, false);

        interface PresetApplier {
            void apply(RemotePrefs.QualityProfile profile, boolean explicitLowLatency,
                       boolean useSubframes, boolean useFsr, boolean useInterp,
                       boolean useCqp, boolean useUltraLow, String toastText);
        }
        PresetApplier applyPreset = (profile, explicitLowLatency, useSubframes, useFsr, useInterp, useCqp, useUltraLow, toastText) -> {
            edits[activeTab[0]] = profile;
            presetApplied[0] = explicitLowLatency;
            subframes.setChecked(useSubframes);
            fsr.setChecked(useFsr);
            interp.setChecked(useInterp);
            cqpToggle.setChecked(useCqp);
            ultraLowToggle.setChecked(useUltraLow);
            loadActive.run();
            Toast.makeText(ui.context(), toastText, Toast.LENGTH_SHORT).show();
        };

        lowLatencyBtn.setOnClickListener(v -> applyPreset.apply(
                RemotePrefs.lowLatencyProfile(), true, true, false, false, false, false,
                "低遅延を適用しました（「保存」で確定）"));
        dataSaverBtn.setOnClickListener(v -> applyPreset.apply(
                RemotePrefs.mobileDataSaverProfile(), false, false, true, true, true, false,
                "省データ（720p30 / 2 Mbps）を適用しました（「保存」で確定）"));
        ultraSaverBtn.setOnClickListener(v -> applyPreset.apply(
                RemotePrefs.ultraDataSaverProfile(), false, false, true, true, true, false,
                "超節約（540p30 / 1 Mbps）を適用しました（「保存」で確定）"));
        extremeSaverBtn.setOnClickListener(v -> applyPreset.apply(
                RemotePrefs.extremeDataSaverProfile(), false, false, true, true, true, true,
                "極限（480p30 / 0.5 Mbps / Opus 48k）を適用しました（「保存」で確定）"));

        if (!pcLabel.isEmpty()) {
            ui.action(panel, "このPCの設定を既定に戻す", () -> {
                prefs.clearPcSettings();
                edits[0] = prefs.singleProfile();
                edits[1] = prefs.dualProfile();
                presetApplied[0] = false;
                loadActive.run();
                UiKit.selectRadioValue(monitorGroup, prefs.monitor());
                subframes.setChecked(prefs.preferSubframes());
                fsr.setChecked(false);
                interp.setChecked(false);
                // clearPcSettings() also clears the per-PC tuning, so the
                // CQP toggle (default off) is reset too.
                cqpToggle.setChecked(false);
                ultraLowToggle.setChecked(false);
                noAudioToggle.setChecked(false);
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
                    // Only explicit preset selection should force advanced bicubic/SGSR back to direct.
                    boolean fsrChanged = presetApplied[0] || fsr.isChecked() != initialFsr[0];
                    boolean interpChanged = interp.isChecked() != initialInterp[0];
                    boolean cqpChecked = cqpToggle.isChecked();
                    if (fsrChanged || interpChanged || cqpChecked != cqpOn) {
                        tuning = new EnumMap<>(TuningSetting.class);
                        if (presetApplied[0]) {
                            tuning.put(TuningSetting.MAX_REFRESH_RATE, "0");
                            tuning.put(TuningSetting.USE_AAUDIO, "1");
                        }
                        if (fsrChanged) tuning.put(TuningSetting.USE_GL_RENDER, fsr.isChecked() ? "2" : "0");
                        if (interpChanged) tuning.put(TuningSetting.USE_INTERPOLATION, interp.isChecked() ? "1" : "0");
                        if (cqpChecked != cqpOn) tuning.put(TuningSetting.LARGE_VBV_BUFFER, cqpChecked ? "1" : "0");
                    }
                    prefs.setUltraLow(ultraLowToggle.isChecked());
                    prefs.setNoAudio(noAudioToggle.isChecked());
                    prefs.saveQualitySettings(edits[0], edits[1], edits[2], monitor, vol, miniEnabled, subframes.isChecked(), tuning);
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
