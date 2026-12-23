package io.pocketfit.remote;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.EnumMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import io.pocketfit.remote.RemotePrefs.TuningSetting;

/**
 * Game-style quality and audio settings dialog with a pinned impact gauge header,
 * uniform label/picker rows, controller focus highlights, and a contextual footer guide.
 */
final class QualitySettingsDialog {
    private final UiKit ui;
    private final RemotePrefs prefs;
    private final Runnable openAdvancedTuning;

    QualitySettingsDialog(UiKit ui, RemotePrefs prefs, Runnable openAdvancedTuning) {
        this.ui = ui;
        this.prefs = prefs;
        this.openAdvancedTuning = openAdvancedTuning;
    }

    void show(boolean currentMiniStats, boolean openDualTab, BiConsumer<Boolean, Integer> onSaved) {
        var panel = new LinearLayout(ui.context());
        panel.setOrientation(LinearLayout.VERTICAL);
        int sidePad = ui.dp(12);
        panel.setPadding(sidePad, ui.dp(4), sidePad, ui.dp(8));

        String pcLabel = prefs.activePcLabel();
        panel.addView(ui.label(pcLabel.isEmpty()
                ? "対象: 既定の設定（PC未選択）"
                : "対象PC: " + pcLabel, 11, UiKit.MUTED));

        final RemotePrefs.QualityProfile[] edits = { prefs.singleProfile(), prefs.dualProfile(), prefs.usbProfile() };
        final int[] activeTab = { openDualTab ? 1 : 0 };
        final boolean[] presetApplied = { false };
        final boolean[] loading = { true };

        var impactPanel = new QualityImpactPanel(ui);

        var descBox = new LinearLayout(ui.context());
        descBox.setOrientation(LinearLayout.VERTICAL);
        descBox.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        descBox.setBackground(ui.background(0xff15202b, 8));
        descBox.setMinimumHeight(ui.dp(50));
        var descTitle = ui.label("設定ガイド", 11, UiKit.ACCENT);
        descTitle.setTypeface(Typeface.DEFAULT_BOLD);
        var descBody = ui.label("項目をタップすると、ここに説明が表示されます。", 11, UiKit.TEXT);
        descBody.setMaxLines(3);
        descBox.addView(descTitle);
        descBox.addView(descBody);

        BiConsumer<String, String> showHelp = (title, body) -> {
            descTitle.setText(title);
            descBody.setText(body);
        };

        final Runnable[] refreshImpactRef = { () -> { } };

        // ---- Profile & Presets ----
        addGroupHeader(panel, "プロファイル・プリセット");
        var profileSelect = addSelectRow(panel, "回線プロファイル",
                new int[] {2, 0, 1}, new String[] {"USB 直結", "1回線 (Wi-Fi)", "2回線"},
                activeTab[0],
                "編集する接続方式を切り替えます。USB直結は全PC共通、1回線・2回線はPCごとに保存されます。",
                showHelp, value -> { });

        var presetSelect = addSelectRow(panel, "プリセット適用",
                new int[] {0, 1, 2, 3, 4},
                new String[] {"選択して適用", "低遅延 (1080p60)", "省データ (720p30)", "超節約 (540p30)", "極限 (480p30)"},
                0,
                "用途別のおすすめ設定を一括適用します。適用後に「保存」で確定します。",
                showHelp, value -> { });

        // ---- Video ----
        RemotePrefs.QualityProfile initial = edits[activeTab[0]];
        addGroupHeader(panel, "映像");
        var resSelect = addSelectRow(panel, "解像度",
                new int[] {480, 540, 720, 1080, 1440},
                new String[] {"480p", "540p", "720p", "1080p", "1440p"},
                initial.height(),
                "高いほど文字や細かいUIが鮮明になりますが、PC・端末の負荷と必要な通信量が増えます。",
                showHelp, v -> refreshImpactRef[0].run());

        var fpsSelect = addSelectRow(panel, "フレームレート",
                new int[] {15, 20, 24, 30, 40, 60, 90, 120},
                new String[] {"15 FPS", "20 FPS", "24 FPS", "30 FPS", "40 FPS", "60 FPS", "90 FPS", "120 FPS"},
                initial.fps(),
                "高いほど動きが滑らかで低遅延になります。テキスト作業なら15〜24 FPSで省電力・高視認性になります。",
                showHelp, v -> refreshImpactRef[0].run());

        var codecSelect = addSelectRow(panel, "映像コーデック",
                new int[] {StreamMedia.CODEC_AV1, StreamMedia.CODEC_HEVC, StreamMedia.CODEC_H264},
                new String[] {"AV1 優先", "HEVC 優先", "H.264"},
                initial.videoCodec(),
                "AV1は最少データで高画質（負荷やや高）、HEVCは高効率、H.264は最も低負荷で互換性が高い方式です。",
                showHelp, v -> refreshImpactRef[0].run());

        boolean cqpOn = prefs.streamTuning().largeVbvBuffer();
        var rateRow = addSliderRow(panel, cqpOn ? "最大ビットレート" : "ビットレート", "Mbps",
                1, 50, Math.max(1, Math.min(50, initial.bitrate())),
                "高いほどブロックノイズが減り画質が上がりますが、通信量が増えます。CQPオン時は上限値になります。",
                showHelp, () -> refreshImpactRef[0].run());
        SeekBar rate = rateRow.seekBar;

        var cqpToggle = addSwitchRow(panel, "CQP 固定品質", cqpOn,
                "静止画や動きの少ない画面で通信量を自動で抑え、キーフレーム時のちらつきを防ぎます。",
                showHelp, checked -> {
                    rateRow.titleView.setText(checked ? "最大ビットレート" : "ビットレート");
                    refreshImpactRef[0].run();
                });

        var adaptive = addSwitchRow(panel, "自動ビットレート (ABR)", initial.adaptiveBitrate(),
                "回線が混雑したときにビットレートや解像度・FPSを自動で下げ、途切れにくくします。",
                showHelp, checked -> refreshImpactRef[0].run());

        var ultraLowToggle = addSwitchRow(panel, "極限省データ", prefs.ultraLow(),
                "映像を 0.5 Mbps・音声を Opus 48 kbps に固定し、モバイル回線での通信量を最小限に抑えます。",
                showHelp, checked -> refreshImpactRef[0].run());

        // ---- Audio & Transport ----
        addGroupHeader(panel, "音声・転送");
        var opus = addSwitchRow(panel, "Opus 5ms 音声圧縮", initial.preferOpus(),
                "ONで音声を低遅延圧縮して通信量を削減。OFFにすると非圧縮PCM（最低遅延・通信量増）になります。",
                showHelp, checked -> refreshImpactRef[0].run());

        var noAudioToggle = addSwitchRow(panel, "音声をオフ", prefs.noAudio(),
                "音声の送受信を完全に止め、通信量とバッテリー消費をさらに節約します。",
                showHelp, checked -> refreshImpactRef[0].run());

        var audioBufRow = addSliderRow(panel, "音声開始バッファ", "ms",
                StreamAudio.MIN_BUFFER_MS, StreamAudio.MAX_BUFFER_MS, initial.audioBufferMs(),
                "小さいほど音の遅延が減ります（最小5ms）。音切れが出る場合は35〜100msへ上げてください。",
                showHelp, () -> refreshImpactRef[0].run());
        SeekBar audioBuf = audioBufRow.seekBar;

        var udp = addSwitchRow(panel, "Wi-Fi 低遅延 UDP", initial.preferUdp(),
                "Wi-Fi接続時にUDP＋FEC補正を使い、TCPより低遅延で配信します（USB直結時は無効）。",
                showHelp, checked -> refreshImpactRef[0].run());

        // ---- Common ----
        addGroupHeader(panel, "共通機能");
        var subframes = addSwitchRow(panel, "サブフレーム転送", prefs.preferSubframes(),
                "NVIDIA NVENCでフレームを分割送信し、映像遅延を短縮します（対応GPUのみ有効）。",
                showHelp, checked -> refreshImpactRef[0].run());

        var localCursorToggle = addSwitchRow(panel, "ローカルカーソル", prefs.localCursor(),
                "端末側でカーソルを直接描画します。15〜30 FPSの低FPS時に操作感を大幅改善（高FPS時はOFF推奨）。",
                showHelp, checked -> refreshImpactRef[0].run());

        int initialGlMode = prefs.streamTuning().glUpscaleMode();
        final boolean[] initialFsr = { initialGlMode == GlVideoRenderer.MODE_FSR1 };
        var fsr = addSwitchRow(panel, "FSR 1 アップスケール", initialFsr[0],
                "720pなどの低解像度映像を端末GPUでシャープに拡大します。画質が上がりますがGPU負荷が増えます。",
                showHelp, checked -> refreshImpactRef[0].run());

        final boolean[] initialInterp = { prefs.streamTuning().useInterpolation() };
        var interp = addSwitchRow(panel, "フレーム補間", initialInterp[0],
                "30 FPSを60 FPS相当に補間して滑らかに見せます。遅延が約33ms増えGPU負荷も上がります（30 FPS未満は自動オフ）。",
                showHelp, checked -> refreshImpactRef[0].run());

        var volumeRow = addSliderRow(panel, "音量", "%", 0, 100, prefs.volume(),
                "端末側で再生するPC音声の音量を調整します。",
                showHelp, () -> { });
        SeekBar volume = volumeRow.seekBar;

        var showMini = addSwitchRow(panel, "配信中のミニ統計", currentMiniStats,
                "配信画面の左上に現在のFPS・遅延・欠損数を小さく常時表示します。",
                showHelp, checked -> { });

        // ---- State synchronization ----
        Supplier<RemotePrefs.QualityProfile> buildCurrentProfile = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            return new RemotePrefs.QualityProfile(
                    resSelect.selectedValue(),
                    fpsSelect.selectedValue(),
                    Math.max(1, rate.getProgress()),
                    codecSelect.selectedValue(),
                    opus.isChecked(),
                    isDual || (idx == 0 && udp.isChecked()),
                    adaptive.isChecked(),
                    StreamAudio.clampBufferMs(audioBuf.getProgress()));
        };

        Runnable captureCurrent = () -> edits[activeTab[0]] = buildCurrentProfile.get();

        Runnable refreshImpact = () -> {
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            boolean isUsb = idx == 2;
            boolean fecSplit = isDual && prefs.wifiMode() == RemotePrefs.WIFI_MODE_FEC_SPLIT;
            impactPanel.update(buildCurrentProfile.get(), isUsb, isDual, fecSplit,
                    cqpToggle.isChecked(), ultraLowToggle.isChecked(), noAudioToggle.isChecked(),
                    subframes.isChecked(), localCursorToggle.isChecked(), fsr.isChecked(), interp.isChecked());
        };
        refreshImpactRef[0] = refreshImpact;

        Runnable loadActive = () -> {
            loading[0] = true;
            int idx = activeTab[0];
            boolean isDual = idx == 1;
            RemotePrefs.QualityProfile p = edits[idx];
            audioBuf.setProgress(p.audioBufferMs());
            resSelect.selectValue(p.height());
            fpsSelect.selectValue(p.fps());
            rate.setProgress(p.bitrate());
            codecSelect.selectValue(p.videoCodec());
            opus.setChecked(p.preferOpus());
            udp.setChecked(isDual || (idx == 0 && p.preferUdp()));
            udp.setEnabled(idx == 0);
            adaptive.setChecked(p.adaptiveBitrate());
            loading[0] = false;
            refreshImpact.run();
        };

        profileSelect.setOnValueSelected(value -> {
            if (loading[0] || value == activeTab[0]) return;
            captureCurrent.run();
            activeTab[0] = value;
            loadActive.run();
        });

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

        presetSelect.setOnValueSelected(value -> {
            if (loading[0] || value == 0) return;
            switch (value) {
                case 1 -> applyPreset.apply(RemotePrefs.lowLatencyProfile(), true, true, false, false, false, false,
                        "低遅延を適用しました（「保存」で確定）");
                case 2 -> applyPreset.apply(RemotePrefs.mobileDataSaverProfile(), false, false, true, true, true, false,
                        "省データ（720p30 / 2 Mbps）を適用しました（「保存」で確定）");
                case 3 -> applyPreset.apply(RemotePrefs.ultraDataSaverProfile(), false, false, true, true, true, false,
                        "超節約（540p30 / 1 Mbps）を適用しました（「保存」で確定）");
                case 4 -> applyPreset.apply(RemotePrefs.extremeDataSaverProfile(), false, false, true, true, true, true,
                        "極限（480p30 / 0.5 Mbps）を適用しました（「保存」で確定）");
            }
            presetSelect.selectValue(0);
        });

        loadActive.run();

        // ---- Footer actions inside scroll ----
        addGroupHeader(panel, "その他");
        ui.action(panel, "詳細チューニング（開発者向け）を開く…", openAdvancedTuning, false);
        if (!pcLabel.isEmpty()) {
            ui.action(panel, "このPCの設定を既定に戻す", () -> {
                prefs.clearPcSettings();
                edits[0] = prefs.singleProfile();
                edits[1] = prefs.dualProfile();
                presetApplied[0] = false;
                subframes.setChecked(prefs.preferSubframes());
                localCursorToggle.setChecked(false);
                fsr.setChecked(false);
                interp.setChecked(false);
                cqpToggle.setChecked(false);
                ultraLowToggle.setChecked(false);
                noAudioToggle.setChecked(false);
                loadActive.run();
                Toast.makeText(ui.context(), "このPCの設定を既定に戻しました", Toast.LENGTH_SHORT).show();
            }, false);
        }

        var dialogRoot = new LinearLayout(ui.context());
        dialogRoot.setOrientation(LinearLayout.VERTICAL);
        int margin = ui.dp(10);
        var gaugeParams = new LinearLayout.LayoutParams(-1, -2);
        gaugeParams.setMargins(margin, ui.dp(6), margin, ui.dp(4));
        dialogRoot.addView(impactPanel.view(), gaugeParams);

        dialogRoot.addView(ui.scroll(panel), new LinearLayout.LayoutParams(-1, 0, 1f));

        var descParams = new LinearLayout.LayoutParams(-1, -2);
        descParams.setMargins(margin, ui.dp(4), margin, ui.dp(4));
        dialogRoot.addView(descBox, descParams);

        var dialog = ui.menuDialog().setTitle("画質・音声設定").setView(dialogRoot).setNegativeButton("キャンセル", null)
                .setPositiveButton("保存", (d, w) -> {
                    captureCurrent.run();
                    boolean miniEnabled = showMini.isChecked();
                    int vol = volume.getProgress();
                    EnumMap<TuningSetting, String> tuning = null;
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
                    prefs.setLocalCursor(localCursorToggle.isChecked());
                    prefs.saveQualitySettings(edits[0], edits[1], edits[2], vol, miniEnabled, subframes.isChecked(), tuning);
                    onSaved.accept(miniEnabled, vol);
                }).create();
        dialog.show();
        profileSelect.button.post(profileSelect.button::requestFocus);
    }

    private void addGroupHeader(LinearLayout panel, String title) {
        var heading = ui.label(title, 11, UiKit.ACCENT);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = ui.dp(10);
        params.bottomMargin = ui.dp(2);
        panel.addView(heading, params);
    }

    private void addRowDivider(LinearLayout panel) {
        var line = new View(ui.context());
        line.setBackgroundColor(0xff253442);
        panel.addView(line, new LinearLayout.LayoutParams(-1, 1));
    }

    private GradientDrawable focusedRowBackground() {
        var bg = ui.background(0xff1f2f3e, 8);
        bg.setStroke(ui.dp(2), UiKit.ACCENT);
        return bg;
    }

    private void bindFocusHighlight(View row, View focusTarget, String title, String helpText,
                                    BiConsumer<String, String> showHelp) {
        row.setFocusable(false);
        focusTarget.setFocusable(true);
        focusTarget.setOnFocusChangeListener((v, hasFocus) -> {
            row.setBackground(hasFocus ? focusedRowBackground() : null);
            if (hasFocus) showHelp.accept(title, helpText);
        });
    }

    private static final class SelectRow {
        private final int[] values;
        private final String[] labels;
        final Button button;
        private int selectedIndex;
        private IntConsumer onValueSelected;

        SelectRow(int[] values, String[] labels, Button button) {
            this.values = values;
            this.labels = labels;
            this.button = button;
        }

        int selectedValue() {
            return selectedIndex >= 0 && selectedIndex < values.length ? values[selectedIndex] : values[0];
        }

        void selectValue(int value) {
            for (int i = 0; i < values.length; i++) {
                if (values[i] == value) {
                    selectedIndex = i;
                    button.setText(labels[i] + "  ▾");
                    return;
                }
            }
        }

        void setOnValueSelected(IntConsumer listener) {
            this.onValueSelected = listener;
        }
    }

    private SelectRow addSelectRow(LinearLayout panel, String title, int[] values, String[] labels,
                                   int initialValue, String helpText, BiConsumer<String, String> showHelp,
                                   IntConsumer onChanged) {
        var row = new LinearLayout(ui.context());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(46));
        row.setPadding(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(3));

        var label = ui.label(title, 13, UiKit.TEXT);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

        var button = new Button(ui.context());
        button.setAllCaps(false);
        button.setTextSize(12);
        button.setTextColor(UiKit.TEXT);
        button.setGravity(Gravity.CENTER);
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        button.setBackground(ui.focusableBackground(0xff243444, UiKit.ACCENT, 8));

        var selectRow = new SelectRow(values, labels, button);
        selectRow.setOnValueSelected(onChanged);
        selectRow.selectValue(initialValue);

        button.setOnClickListener(v -> {
            showHelp.accept(title, helpText);
            showOptionPicker(title, helpText, values, labels, selectRow.selectedValue(), chosen -> {
                selectRow.selectValue(chosen);
                if (selectRow.onValueSelected != null) selectRow.onValueSelected.accept(chosen);
            });
        });

        row.setOnClickListener(v -> showHelp.accept(title, helpText));
        bindFocusHighlight(row, button, title, helpText, showHelp);
        var btnParams = new LinearLayout.LayoutParams(ui.dp(142), ui.dp(34));
        btnParams.leftMargin = ui.dp(8);
        row.addView(button, btnParams);

        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        addRowDivider(panel);
        return selectRow;
    }

    private void showOptionPicker(String title, String helpText, int[] values, String[] labels,
                                  int currentValue, IntConsumer onChosen) {
        var listPanel = ui.dialogPanel();
        var hint = ui.label(helpText, 12, UiKit.MUTED);
        var hintParams = new LinearLayout.LayoutParams(-1, -2);
        hintParams.bottomMargin = ui.dp(8);
        listPanel.addView(hint, hintParams);

        final AlertDialog[] dialogRef = { null };
        Button initialFocus = null;
        for (int i = 0; i < values.length; i++) {
            int value = values[i];
            boolean selected = value == currentValue;
            String text = (selected ? "✓  " : "     ") + labels[i];
            var item = new Button(ui.context());
            item.setAllCaps(false);
            item.setText(text);
            item.setTextSize(14);
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            item.setTextColor(selected ? UiKit.ACCENT : UiKit.TEXT);
            item.setBackground(ui.focusableBackground(selected ? 0xff223847 : 0xff263442, UiKit.ACCENT, 8));
            item.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
            item.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                onChosen.accept(value);
            });
            var itemParams = new LinearLayout.LayoutParams(-1, ui.dp(44));
            itemParams.bottomMargin = ui.dp(6);
            listPanel.addView(item, itemParams);
            if (selected) initialFocus = item;
        }
        var dialog = ui.menuDialog().setTitle(title).setView(ui.scroll(listPanel))
                .setNegativeButton("キャンセル", null).create();
        dialogRef[0] = dialog;
        dialog.show();
        if (initialFocus != null) {
            Button focusTarget = initialFocus;
            focusTarget.post(focusTarget::requestFocus);
        }
    }

    private Switch addSwitchRow(LinearLayout panel, String title, boolean initialValue,
                                String helpText, BiConsumer<String, String> showHelp,
                                Consumer<Boolean> onChanged) {
        var row = new LinearLayout(ui.context());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(46));
        row.setPadding(ui.dp(6), ui.dp(3), ui.dp(6), ui.dp(3));

        var label = ui.label(title, 13, UiKit.TEXT);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

        var control = new Switch(ui.context());
        control.setChecked(initialValue);
        control.setOnCheckedChangeListener((button, checked) -> {
            if (button.isPressed()) showHelp.accept(title, helpText);
            onChanged.accept(checked);
        });
        row.setOnClickListener(v -> showHelp.accept(title, helpText));
        bindFocusHighlight(row, control, title, helpText, showHelp);

        var swParams = new LinearLayout.LayoutParams(-2, -2);
        swParams.leftMargin = ui.dp(8);
        row.addView(control, swParams);

        panel.addView(row, new LinearLayout.LayoutParams(-1, -2));
        addRowDivider(panel);
        return control;
    }

    private record SliderRow(TextView titleView, SeekBar seekBar) { }

    private SliderRow addSliderRow(LinearLayout panel, String title, String unit,
                                   int min, int max, int initialValue,
                                   String helpText, BiConsumer<String, String> showHelp,
                                   Runnable onChanged) {
        var container = new LinearLayout(ui.context());
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(4));

        var header = new LinearLayout(ui.context());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        var titleView = ui.label(title, 13, UiKit.TEXT);
        var valueView = ui.label(initialValue + " " + unit, 12, UiKit.ACCENT);
        header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
        header.addView(valueView, new LinearLayout.LayoutParams(-2, -2));

        var bar = new SeekBar(ui.context());
        bar.setMin(min);
        bar.setMax(max);
        bar.setProgress(initialValue);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                valueView.setText(progress + " " + unit);
                if (fromUser) showHelp.accept(titleView.getText().toString(), helpText);
                onChanged.run();
            }
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                showHelp.accept(titleView.getText().toString(), helpText);
            }
            @Override
            public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        container.setOnClickListener(v -> showHelp.accept(titleView.getText().toString(), helpText));
        bindFocusHighlight(container, bar, title, helpText, showHelp);

        container.addView(header, new LinearLayout.LayoutParams(-1, -2));
        container.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        panel.addView(container, new LinearLayout.LayoutParams(-1, -2));
        addRowDivider(panel);
        return new SliderRow(titleView, bar);
    }
}
