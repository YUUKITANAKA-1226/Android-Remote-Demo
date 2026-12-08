package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

final class ControllerOnlyOverlay {
    interface Callbacks {
        void onToggleMode();
        void onOpenMapping();
        void onExit();
    }

    private final LinearLayout root;
    private final TextView modeLabel;
    private final TextView bluetoothLabel;

    ControllerOnlyOverlay(Context context, UiKit ui, String initialBtState, Callbacks callbacks) {
        root = ui.column();
        root.setBackgroundColor(UiKit.BG);
        root.setGravity(Gravity.CENTER);
        root.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        root.setVisibility(View.GONE);

        var card = ui.column();
        card.setPadding(ui.dp(22), ui.dp(18), ui.dp(22), ui.dp(18));
        card.setBackground(ui.background(UiKit.PANEL, 16));
        var cardParams = new LinearLayout.LayoutParams(ui.dp(520), -2);
        cardParams.gravity = Gravity.CENTER_HORIZONTAL;
        if (context.getResources().getConfiguration().screenWidthDp < 580) {
            cardParams.width = FrameLayout.LayoutParams.MATCH_PARENT;
        }
        root.addView(card, cardParams);

        var heading = ui.label("映像なしでPC操作（入力専用）", 19, UiKit.TEXT);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(heading);

        modeLabel = ui.label("マウス(十字)", 22, UiKit.ACCENT);
        modeLabel.setTypeface(Typeface.DEFAULT_BOLD);
        var modeParams = new LinearLayout.LayoutParams(-1, -2);
        modeParams.topMargin = ui.dp(8);
        card.addView(modeLabel, modeParams);

        bluetoothLabel = ui.label(initialBtState, 13, UiKit.MUTED);
        var btParams = new LinearLayout.LayoutParams(-1, -2);
        btParams.topMargin = ui.dp(4);
        card.addView(bluetoothLabel, btParams);

        var guide = ui.label(
                "コントローラー入力をPCへ送信中です。\n"
                        + "・START ＋ SELECT 同時押しでマウス ⇄ ゲームパッド切替\n"
                        + "・RT ＋ START（初期設定）または 戻る：ホームへ戻る",
                12, UiKit.MUTED);
        var guideParams = new LinearLayout.LayoutParams(-1, -2);
        guideParams.topMargin = ui.dp(12);
        guideParams.bottomMargin = ui.dp(14);
        card.addView(guide, guideParams);

        var row = ui.actions(card);
        ui.action(row, "モード切替", callbacks::onToggleMode, false);
        ui.action(row, "ボタン割当", callbacks::onOpenMapping, false);
        ui.action(row, "ホームへ戻る", callbacks::onExit, true);
    }

    View view() { return root; }

    void setVisible(boolean visible) {
        root.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void setModeText(String text) {
        modeLabel.setText(text);
    }

    void setBluetoothText(String text) {
        bluetoothLabel.setText(text);
    }
}
