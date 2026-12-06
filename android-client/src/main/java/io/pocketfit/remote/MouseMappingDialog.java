package io.pocketfit.remote;

import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import io.pocketfit.remote.MouseMapping.Layer;

import java.util.EnumMap;

final class MouseMappingDialog {
    private record LayerSection(LinearLayout panel, TextView heading,
                                EnumMap<MouseMapping.Button, Button> rows) { }

    private final UiKit ui;
    private final SharedPreferences settings;
    private final PadInput pad;
    private final Runnable onModeChanged;
    private final Runnable onDismissed;

    MouseMappingDialog(UiKit ui, SharedPreferences settings, PadInput pad,
                       Runnable onModeChanged, Runnable onDismissed) {
        this.ui = ui;
        this.settings = settings;
        this.pad = pad;
        this.onModeChanged = onModeChanged;
        this.onDismissed = onDismissed;
    }

    void show() {
        var panel = ui.dialogPanel();
        panel.addView(ui.label(
                "プレイ中は RT + RB（初期設定）で十字と WASD を切り替えます。WASD は最後に選んだプリセットを使います（初期設定は WASD 1）。",
                12, UiKit.MUTED));

        var profileHeading = ui.label("編集・使用するマウスモード", 13, UiKit.TEXT);
        var profileHeadingParams = new LinearLayout.LayoutParams(-1, -2);
        profileHeadingParams.topMargin = ui.dp(8);
        panel.addView(profileHeading, profileHeadingParams);
        var profileRow = ui.actions(panel);
        var profileButtons = new EnumMap<MouseMapping.Profile, Button>(MouseMapping.Profile.class);

        final MouseMapping.Profile[] editing = { MouseMapping.loadActiveProfile(settings) };
        var sections = new EnumMap<Layer, LayerSection>(Layer.class);

        Runnable refresh = () -> {
            var current = new MouseMapping(settings);
            MouseMapping.Profile selected = editing[0];
            profileButtons.forEach((profile, button) -> {
                boolean active = profile == selected;
                button.setTextColor(active ? UiKit.BG : UiKit.TEXT);
                button.setBackgroundTintList(ColorStateList.valueOf(active ? UiKit.ACCENT : 0xff334353));
            });
            sections.forEach((layer, section) -> {
                section.panel().setVisibility(layer.supports(selected) ? LinearLayout.VISIBLE : LinearLayout.GONE);
                section.heading().setText(layer.label + "（" + selected.label + "）");
                section.rows().forEach((target, row) -> {
                    boolean fixed = selected.isFixed(layer, target);
                    row.setEnabled(!fixed);
                    row.setTextColor(fixed ? UiKit.MUTED : UiKit.TEXT);
                    int color = layer == Layer.NORMAL ? 0xff2b3b4b : 0xff243844;
                    row.setBackgroundTintList(ColorStateList.valueOf(fixed ? 0xff202d3a : color));
                    var action = current.get(selected, layer, target);
                    String label = actionLabel(selected, layer, target, action);
                    row.setText(layer.buttonPrefix + target.label + "  →  " + label + (fixed ? "（固定）" : ""));
                });
            });
        };

        for (MouseMapping.Profile profile : MouseMapping.Profile.values()) {
            var button = new Button(ui.context());
            profileButtons.put(profile, button);
            setupProfileButton(profileRow, button, profile.label, () -> {
                editing[0] = profile;
                MouseMapping.saveActiveProfile(settings, profile);
                pad.configure(settings);
                onModeChanged.run();
                refresh.run();
            });
        }

        for (Layer layer : Layer.values()) {
            var layerPanel = ui.column();
            var layerParams = new LinearLayout.LayoutParams(-1, -2);
            layerParams.topMargin = ui.dp(layer == Layer.NORMAL ? 6 : 14);
            panel.addView(layerPanel, layerParams);
            var heading = ui.label("", 13, layer == Layer.NORMAL ? UiKit.TEXT : UiKit.ACCENT);
            layerPanel.addView(heading);
            var layerRows = new EnumMap<MouseMapping.Button, Button>(MouseMapping.Button.class);
            for (MouseMapping.Button target : MouseMapping.Button.values()) {
                if (!layer.includes(target)) continue;
                var row = new Button(ui.context());
                row.setTextSize(13);
                row.setAllCaps(false);
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                row.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6));
                row.setOnClickListener(v -> chooseMappingCategory(editing[0], target, layer, refresh));
                var params = new LinearLayout.LayoutParams(-1, ui.dp(46));
                params.topMargin = ui.dp(4);
                layerPanel.addView(row, params);
                layerRows.put(target, row);
            }
            sections.put(layer, new LayerSection(layerPanel, heading, layerRows));
        }
        refresh.run();

        var dialog = ui.menuDialog()
                .setTitle("マウスモードのボタン割当")
                .setView(ui.scroll(panel))
                .setNeutralButton("初期設定に戻す", null)
                .setPositiveButton("閉じる", null)
                .create();
        dialog.setOnDismissListener(d -> onDismissed.run());
        dialog.show();
        // Reset in place without dismissing and recreating the dialog.
        Button resetBtn = dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL);
        if (resetBtn != null) {
            resetBtn.setOnClickListener(v -> {
                MouseMapping.resetDefaults(settings);
                editing[0] = MouseMapping.loadActiveProfile(settings);
                pad.configure(settings);
                onModeChanged.run();
                refresh.run();
            });
        }
    }

    private static String actionLabel(MouseMapping.Profile profile, Layer layer, MouseMapping.Button button,
                                      MouseMapping.Action action) {
        if (layer == Layer.NORMAL && button == MouseMapping.Button.RT) {
            return profile.isWasd() ? "トリガー2・右スティックでスクロール" : "マウス速度アップ＋RT レイヤー";
        }
        if (layer == Layer.NORMAL && profile.isWasd() && button == MouseMapping.Button.LT) {
            return action.kind() == MouseMapping.Kind.NONE ? "トリガー1"
                    : "トリガー1・短押しで Alt + Tab";
        }
        if (action.kind() == MouseMapping.Kind.NONE && layer != Layer.NORMAL) {
            return profile.isWasd() && layer.isTriggerChord(button) ? "未割当（入力なし）" : "未割当（通常動作）";
        }
        return action.label();
    }

    private void setupProfileButton(LinearLayout row, Button button, String text, Runnable click) {
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setOnClickListener(v -> click.run());
        var params = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
        params.rightMargin = ui.dp(4);
        params.bottomMargin = ui.dp(6);
        row.addView(button, params);
    }

    private void chooseMappingCategory(MouseMapping.Profile profile, MouseMapping.Button target,
                                       Layer layer, Runnable onChanged) {
        var categories = MouseMapping.categories();
        String[] titles = new String[categories.size()];
        for (int i = 0; i < categories.size(); i++) titles[i] = categories.get(i).title();
        String title = "[" + profile.shortLabel + "] " + layer.buttonPrefix + target.label + " の割当カテゴリ";
        ui.menuDialog().setTitle(title)
                .setItems(titles, (d, index) -> chooseMappingAction(profile, target, layer, categories.get(index), onChanged))
                .setNegativeButton("戻る", null)
                .show();
    }

    private void chooseMappingAction(MouseMapping.Profile profile, MouseMapping.Button target,
                                     Layer layer, MouseMapping.Category category, Runnable onChanged) {
        var actions = category.actions();
        String[] labels = new String[actions.size()];
        for (int i = 0; i < actions.size(); i++) labels[i] = actions.get(i).label();
        String title = "[" + profile.shortLabel + "] " + layer.buttonPrefix + target.label + " · " + category.title();
        ui.menuDialog().setTitle(title)
                .setItems(labels, (d, index) -> {
                    MouseMapping.save(settings, profile, layer, target, actions.get(index));
                    pad.configure(settings);
                    onChanged.run();
                })
                .setNegativeButton("戻る", null)
                .show();
    }
}
