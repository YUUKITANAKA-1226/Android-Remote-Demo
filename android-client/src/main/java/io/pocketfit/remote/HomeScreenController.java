package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

final class HomeScreenController {
    interface Callbacks {
        void onConnectWifiMode(int mode);
        void onWakeHost();
        void onConnectUsb();
        void onProbeNetwork();
        void onScanHosts();
        void onSelectDiscoveredHost(HostDiscovery.FoundHost host);
        void onOpenQuality();
        void onOpenTuning();
        void onOpenLogs();
        void onOpenConnectionTools();
        void onSelectInputRoute(boolean useLan, boolean useRfcomm);
        void onToggleMode();
        void onOpenInputSettings();
        void onOpenMouseMapping();
        void onEnterControllerOnly();
    }

    private final Context context;
    private final UiKit ui;
    private final Callbacks callbacks;
    private final ScrollView scrollRoot;
    private final TextView networkState;
    private final TextView discoveryState;
    private final LinearLayout discoveredList;
    private final TextView selectedHostSummary;
    private final Button wakeHostBtn;
    private final TextView wifiModeState;
    private final TextView qualitySummary;
    private final TextView hidState;
    private final TextView modeState;
    private final TextView inputSample;
    private final Button modeNormalBtn;
    private final Button modeHotspotBtn;
    private final Button modeDualBtn;
    private final Button modeFecSplitBtn;
    private final RadioGroup routeGroup;
    private final RadioButton rfcommOption;
    private final RadioButton hidOption;
    private final RadioButton lanOption;

    HomeScreenController(Context context, UiKit ui, String versionName, boolean preferLanInput,
                         boolean rfcommInput, String initialBtState, Callbacks callbacks) {
        this.context = context;
        this.ui = ui;
        this.callbacks = callbacks;

        scrollRoot = new ScrollView(context);
        scrollRoot.setFillViewport(true);
        scrollRoot.setClipToPadding(false);
        if (Build.VERSION.SDK_INT >= 30) {
            scrollRoot.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
            scrollRoot.post(scrollRoot::requestApplyInsets);
        }

        boolean wide = context.getResources().getConfiguration().screenWidthDp >= 600;
        var root = ui.column();
        root.setPadding(ui.dp(wide ? 14 : 14), ui.dp(wide ? 6 : 14), ui.dp(wide ? 14 : 14), ui.dp(wide ? 8 : 14));
        scrollRoot.addView(root);

        // Compact top header bar
        var topBar = new LinearLayout(context);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        var titleCol = ui.column();
        var titleRow = new LinearLayout(context);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.BOTTOM);
        var title = ui.label("Pocket Fit Remote", wide ? 19 : 18, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        titleRow.addView(title);
        if (!versionName.isEmpty()) {
            var verView = ui.label("v" + versionName, 11, UiKit.MUTED);
            verView.setSingleLine(true);
            var vp = new LinearLayout.LayoutParams(-2, -2);
            vp.leftMargin = ui.dp(6);
            vp.bottomMargin = ui.dp(1);
            titleRow.addView(verView, vp);
        }
        titleCol.addView(titleRow);
        networkState = ui.label("未接続", 11, UiKit.MUTED);
        titleCol.addView(networkState);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));

        var headerActions = new LinearLayout(context);
        headerActions.setOrientation(LinearLayout.HORIZONTAL);
        headerActions.setGravity(Gravity.CENTER_VERTICAL);
        addCompactHeaderButton(headerActions, "配信ログ", callbacks::onOpenLogs);
        addCompactHeaderButton(headerActions, "接続詳細・BT", callbacks::onOpenConnectionTools);
        topBar.addView(headerActions, new LinearLayout.LayoutParams(-2, -2));

        var topParams = new LinearLayout.LayoutParams(-1, -2);
        topParams.bottomMargin = ui.dp(wide ? 6 : 12);
        root.addView(topBar, topParams);

        // Main content: 2 columns on landscape/tablet, 1 column on portrait phone
        var body = new LinearLayout(context);
        body.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        root.addView(body, new LinearLayout.LayoutParams(-1, -2));

        var leftCol = ui.column();
        var rightCol = ui.column();
        if (wide) {
            var leftParams = new LinearLayout.LayoutParams(0, -2, 1.02f);
            leftParams.rightMargin = ui.dp(10);
            body.addView(leftCol, leftParams);
            body.addView(rightCol, new LinearLayout.LayoutParams(0, -2, 0.98f));
        } else {
            body.addView(leftCol, new LinearLayout.LayoutParams(-1, -2));
            body.addView(rightCol, new LinearLayout.LayoutParams(-1, -2));
        }

        // Left card: PC Connection
        var connCard = createCard(leftCol, 0, wide);
        var connHead = new LinearLayout(context);
        connHead.setOrientation(LinearLayout.HORIZONTAL);
        connHead.setGravity(Gravity.CENTER_VERTICAL);
        var connTitle = ui.label("PC配信（接続）", wide ? 15 : 16, UiKit.TEXT);
        connTitle.setTypeface(Typeface.DEFAULT_BOLD);
        connHead.addView(connTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        addCompactHeaderButton(connHead, "PCを探す", callbacks::onScanHosts);
        connCard.addView(connHead);

        discoveryState = ui.label("同じLAN内のPCを自動検索します", 11, UiKit.MUTED);
        var dsParams = new LinearLayout.LayoutParams(-1, -2);
        dsParams.topMargin = ui.dp(3);
        connCard.addView(discoveryState, dsParams);

        discoveredList = ui.column();
        connCard.addView(discoveredList);

        selectedHostSummary = ui.label("対象PC: 未選択（「PCを探す」または「接続詳細・BT」から設定）", 12, UiKit.ACCENT);
        selectedHostSummary.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        selectedHostSummary.setBackground(ui.background(0xff141d26, 8));
        var selParams = new LinearLayout.LayoutParams(-1, -2);
        selParams.topMargin = ui.dp(6);
        connCard.addView(selectedHostSummary, selParams);

        wakeHostBtn = new Button(context);
        wakeHostBtn.setText("PCを起こす (Wake-on-LAN)");
        wakeHostBtn.setTextSize(wide ? 12.5f : 13f);
        wakeHostBtn.setAllCaps(false);
        wakeHostBtn.setTypeface(Typeface.DEFAULT_BOLD);
        wakeHostBtn.setTextColor(0xff0b1318);
        wakeHostBtn.setBackground(ui.focusableBackground(UiKit.ACCENT, 0xffffffff, 10));
        wakeHostBtn.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
        wakeHostBtn.setOnClickListener(v -> callbacks.onWakeHost());
        wakeHostBtn.setVisibility(View.GONE);
        var wakeParams = new LinearLayout.LayoutParams(-1, ui.dp(wide ? 40 : 44));
        wakeParams.topMargin = ui.dp(6);
        connCard.addView(wakeHostBtn, wakeParams);

        wifiModeState = ui.label("", 11, UiKit.MUTED);
        var wmParams = new LinearLayout.LayoutParams(-1, -2);
        wmParams.topMargin = ui.dp(5);
        connCard.addView(wifiModeState, wmParams);

        var wifiModeRow = ui.actions(connCard);
        modeNormalBtn = addHomeAction(wifiModeRow, "通常Wi-Fi", () -> callbacks.onConnectWifiMode(RemotePrefs.WIFI_MODE_NORMAL), true, wide);
        modeNormalBtn.setId(View.generateViewId());
        modeNormalBtn.setFocusedByDefault(true);
        modeHotspotBtn = addHomeAction(wifiModeRow, "ホットスポット", () -> callbacks.onConnectWifiMode(RemotePrefs.WIFI_MODE_HOTSPOT_ONLY), false, wide);

        var dualModeRow = ui.actions(connCard);
        modeDualBtn = addHomeAction(dualModeRow, "2回線 UDP×2",
                () -> callbacks.onConnectWifiMode(RemotePrefs.WIFI_MODE_DUAL), false, wide);
        modeFecSplitBtn = addHomeAction(dualModeRow, "2回線 FEC分離",
                () -> callbacks.onConnectWifiMode(RemotePrefs.WIFI_MODE_FEC_SPLIT), false, wide);

        var subConnRow = ui.actions(connCard);
        addHomeAction(subConnRow, "USB接続", callbacks::onConnectUsb, false, wide);
        addHomeAction(subConnRow, "回線診断", callbacks::onProbeNetwork, false, wide);
        addHomeAction(subConnRow, "接続詳細", callbacks::onOpenConnectionTools, false, wide);

        // Right top card: Quality & Audio
        var qualityCard = createCard(rightCol, wide ? 0 : 12, wide);
        var qualityTitle = ui.label("画質・音声", wide ? 15 : 16, UiKit.TEXT);
        qualityTitle.setTypeface(Typeface.DEFAULT_BOLD);
        qualityCard.addView(qualityTitle);

        qualitySummary = ui.label("", wide ? 11 : 12, UiKit.MUTED);
        var qsParams = new LinearLayout.LayoutParams(-1, -2);
        qsParams.topMargin = ui.dp(3);
        qualityCard.addView(qualitySummary, qsParams);

        var qualityRow = ui.actions(qualityCard);
        addHomeAction(qualityRow, "画質・プリセット", callbacks::onOpenQuality, true, wide);
        addHomeAction(qualityRow, "詳細調整", callbacks::onOpenTuning, false, wide);

        // Right bottom card: Controller & Input
        var inputCard = createCard(rightCol, wide ? 8 : 10, wide);
        var inputHead = new LinearLayout(context);
        inputHead.setOrientation(LinearLayout.HORIZONTAL);
        inputHead.setGravity(Gravity.CENTER_VERTICAL);
        var inputTitle = ui.label("コントローラー・入力", wide ? 15 : 16, UiKit.TEXT);
        inputTitle.setTypeface(Typeface.DEFAULT_BOLD);
        inputHead.addView(inputTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        modeState = ui.label("マウス(十字)", wide ? 12 : 13, UiKit.ACCENT);
        modeState.setTypeface(Typeface.DEFAULT_BOLD);
        inputHead.addView(modeState);
        inputCard.addView(inputHead);

        routeGroup = new RadioGroup(context);
        routeGroup.setOrientation(RadioGroup.HORIZONTAL);
        lanOption = ui.addRoute(routeGroup, "LAN (Wi-Fi)");
        rfcommOption = ui.addRoute(routeGroup, "RFCOMM");
        hidOption = ui.addRoute(routeGroup, "BT HID");
        if (wide) {
            for (RadioButton rb : new RadioButton[] {lanOption, rfcommOption, hidOption}) {
                rb.setMinHeight(ui.dp(34));
                rb.setTextSize(12);
            }
        }
        routeGroup.check(preferLanInput ? lanOption.getId()
                : rfcommInput ? rfcommOption.getId() : hidOption.getId());
        inputCard.addView(routeGroup);

        hidState = ui.label(initialBtState, 11, UiKit.MUTED);
        inputCard.addView(hidState);

        inputSample = ui.label("入力待ち", 11, UiKit.MUTED);
        inputSample.setTypeface(Typeface.MONOSPACE);
        var sampleParams = new LinearLayout.LayoutParams(-1, -2);
        sampleParams.topMargin = ui.dp(2);
        inputCard.addView(inputSample, sampleParams);

        routeGroup.setOnCheckedChangeListener((group, selected) -> {
            boolean useLan = selected == lanOption.getId();
            boolean useRfcomm = selected == rfcommOption.getId();
            callbacks.onSelectInputRoute(useLan, useRfcomm);
        });

        var inputRow1 = ui.actions(inputCard);
        addHomeAction(inputRow1, "モード切替", callbacks::onToggleMode, false, wide);
        addHomeAction(inputRow1, "マウスボタン割当", callbacks::onOpenMouseMapping, false, wide);

        var inputRow2 = ui.actions(inputCard);
        addHomeAction(inputRow2, "入力設定", callbacks::onOpenInputSettings, false, wide);
        addHomeAction(inputRow2, "映像なしでPC操作", callbacks::onEnterControllerOnly, false, wide);
    }

    private Button addHomeAction(LinearLayout parent, String text, Runnable click, boolean primary, boolean compact) {
        var btn = ui.action(parent, text, click, primary);
        if (compact) {
            var lp = (LinearLayout.LayoutParams) btn.getLayoutParams();
            lp.height = ui.dp(40);
            lp.topMargin = ui.dp(3);
            lp.bottomMargin = ui.dp(3);
            btn.setLayoutParams(lp);
            btn.setTextSize(12.5f);
            btn.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        }
        return btn;
    }

    private LinearLayout createCard(LinearLayout parent, int topMarginDp, boolean compact) {
        var card = ui.column();
        card.setPadding(ui.dp(12), ui.dp(compact ? 9 : 12), ui.dp(12), ui.dp(compact ? 9 : 12));
        card.setBackground(ui.background(UiKit.PANEL, 14));
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = ui.dp(topMarginDp);
        parent.addView(card, params);
        return card;
    }

    private void addCompactHeaderButton(LinearLayout parent, String text, Runnable action) {
        var btn = new Button(context);
        btn.setText(text);
        btn.setTextSize(12);
        btn.setAllCaps(false);
        btn.setTextColor(UiKit.TEXT);
        btn.setBackground(ui.focusableBackground(0xff263442, UiKit.ACCENT, 9));
        btn.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
        btn.setMinHeight(0);
        btn.setMinimumHeight(ui.dp(34));
        btn.setMinWidth(0);
        btn.setMinimumWidth(0);
        btn.setOnClickListener(v -> action.run());
        var params = new LinearLayout.LayoutParams(-2, ui.dp(34));
        params.leftMargin = ui.dp(6);
        parent.addView(btn, params);
    }

    View view() { return scrollRoot; }

    void setVisible(boolean visible) {
        scrollRoot.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) scrollRoot.requestApplyInsets();
    }

    void clearFocus() {
        scrollRoot.clearFocus();
    }

    void setNetworkState(String text) { networkState.setText(text); }
    void setDiscoveryState(String text) { discoveryState.setText(text); }
    void setQualitySummary(String text) { qualitySummary.setText(text); }
    void setHidState(String text) { hidState.setText(text); }
    void setModeText(String text) { modeState.setText(text); }
    void setInputSample(String text) { inputSample.setText(text); }

    void selectRfcommRoute() {
        routeGroup.check(rfcommOption.getId());
    }

    void updateSelectedHostSummary(String ip, String hostName, boolean registered, String manualPin) {
        if (ip == null || ip.isEmpty()) {
            selectedHostSummary.setText("対象PC: 未設定（「PCを探す」または「接続詳細・IP入力」から設定）");
            selectedHostSummary.setTextColor(UiKit.MUTED);
            return;
        }
        String namePrefix = (hostName != null && !hostName.isEmpty()) ? hostName + " (" + ip + ")" : ip;
        String authNote = !manualPin.isEmpty() ? "手動PIN (" + manualPin.length() + "桁)"
                : registered ? "登録済み · ワンタップ接続"
                : "初回はPCで「承認して登録」";
        selectedHostSummary.setText("対象PC: " + namePrefix + " · " + authNote);
        selectedHostSummary.setTextColor(registered || !manualPin.isEmpty() ? UiKit.ACCENT : UiKit.TEXT);
    }

    void renderDiscoveredHosts(List<HostDiscovery.FoundHost> hosts, RemotePrefs prefs) {
        discoveredList.removeAllViews();
        if (hosts.isEmpty()) {
            discoveryState.setText("自動検出なし（PC側で待ち受け開始後「PCを探す」を押すか、接続詳細からIP入力）");
            return;
        }
        discoveryState.setText("見つかったPC（タップで選択）");
        for (HostDiscovery.FoundHost host : hosts) {
            boolean isReg = prefs.isRegistered(host.fingerprintId());
            String regTag = isReg ? "登録済み" : "初回承認";
            String hsTag = host.onHotspotSelf() ? " · HS直結"
                    : host.hotspotActive() ? " · HS ON"
                    : (host.supportsV2() ? " · HS OFF" : "");
            var button = new Button(context);
            button.setText(host.name() + " · " + host.address() + " (" + regTag + hsTag + ")");
            button.setTextSize(12);
            button.setAllCaps(false);
            button.setTextColor(UiKit.TEXT);
            button.setBackground(ui.focusableBackground(isReg ? 0xff214440 : 0xff283848, UiKit.ACCENT, 9));
            button.setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4));
            button.setOnClickListener(v -> callbacks.onSelectDiscoveredHost(host));
            var params = new LinearLayout.LayoutParams(-1, ui.dp(40));
            params.topMargin = ui.dp(4);
            discoveredList.addView(button, params);
        }
    }

    void updateWifiModeButtons(int effectiveWifiMode, boolean normalEnabled, boolean hotspotEnabled,
                               boolean dualEnabled, String statusText, boolean accent) {
        styleModeButton(modeNormalBtn, normalEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_NORMAL);
        styleModeButton(modeHotspotBtn, hotspotEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY);
        styleModeButton(modeDualBtn, dualEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_DUAL);
        styleModeButton(modeFecSplitBtn, dualEnabled, effectiveWifiMode == RemotePrefs.WIFI_MODE_FEC_SPLIT);
        wifiModeState.setText(statusText);
        wifiModeState.setTextColor(accent ? UiKit.ACCENT : UiKit.MUTED);
    }

    void setWakeButtonVisible(boolean visible, String hostName) {
        wakeHostBtn.setText(hostName != null && !hostName.isEmpty()
                ? hostName + " を起こす (Wake-on-LAN)"
                : "PCを起こす (Wake-on-LAN)");
        wakeHostBtn.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void focusPreferredConnectButton(int effectiveWifiMode) {
        if (wakeHostBtn.getVisibility() == View.VISIBLE && wakeHostBtn.isEnabled()) {
            wakeHostBtn.requestFocus();
            return;
        }
        Button target = switch (effectiveWifiMode) {
            case RemotePrefs.WIFI_MODE_DUAL -> modeDualBtn;
            case RemotePrefs.WIFI_MODE_FEC_SPLIT -> modeFecSplitBtn;
            case RemotePrefs.WIFI_MODE_HOTSPOT_ONLY -> modeHotspotBtn;
            default -> modeNormalBtn;
        };
        if (!target.isEnabled()) target = modeNormalBtn.isEnabled() ? modeNormalBtn : modeHotspotBtn;
        if (target.isEnabled()) target.requestFocus();
    }

    private void styleModeButton(Button btn, boolean enabled, boolean highlight) {
        btn.setEnabled(enabled);
        btn.setClickable(enabled);
        btn.setFocusable(enabled);
        btn.setAlpha(enabled ? 1.0f : 0.35f);
        if (!enabled) {
            btn.setTextColor(0xff7a8896);
            btn.setBackground(ui.background(0xff1e2730, 10));
        } else if (highlight) {
            btn.setTextColor(0xff0b1318);
            btn.setBackground(ui.focusableBackground(UiKit.ACCENT, 0xffffffff, 10));
        } else {
            btn.setTextColor(UiKit.TEXT);
            btn.setBackground(ui.focusableBackground(0xff2c4658, UiKit.ACCENT, 10));
        }
    }
}
