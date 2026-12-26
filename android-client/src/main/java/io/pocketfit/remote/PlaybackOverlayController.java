package io.pocketfit.remote;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.view.Display;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

final class PlaybackOverlayController {
    static final long AUTO_HIDE_READY_MS = 2_500L;
    static final long AUTO_HIDE_MANUAL_MS = 4_500L;
    private static final long TOAST_MS = 1_400L;

    interface Callbacks {
        void onSurfaceCreated(SurfaceHolder holder);
        void onSurfaceDestroyed();
        void onToggleMode();
        void onToggleKeyboard();
        void onSwitchMonitor();
        void onOpenMapping();
        void onTogglePadHud(boolean enabled);
        void onToggleMiniStats(boolean enabled);
        void onToggleModeBadge(boolean enabled);
        void onStopPlayback();
    }

    private final Activity activity;
    private final UiKit ui;
    private final Handler handler;
    private final PadInput pad;
    private final FrameLayout container;
    private final SurfaceView picture;
    private final LocalCursorView localCursor;
    private final TouchInput touch;
    private final FrameLayout hudHandle;
    private final LinearLayout playbackOverlay;
    private final TextView streamState, miniStats, modeBadge, playbackToast, playbackMode, playbackHid;
    private final Button switchMonitorButton, miniStatsButton, modeBadgeButton, rotateButton;
    private final PadHud padHud;
    private boolean padHudEnabled, keyboardVisible;
    private final Button padHudButton;
    private final Button pinButton;
    private boolean pinRequested, pinnedByPlayback;
    private boolean landscapePlayback = true;
    private final Runnable checkPin = this::refreshPinState;
    private final LinearLayout probeProgress;
    private final ProgressBar probeBar;
    private final TextView probeLabel;

    private int streamWidth, streamHeight;
    private boolean inPlayback, streamReady, hudVisible, miniStatsEnabled, modeBadgeEnabled;
    private MouseMapping.Layer mouseLayer = MouseMapping.Layer.NORMAL;

    private final Runnable hideHudTask = () -> setHudVisible(false);
    private final Runnable hideToastTask = this::hideToast;

    PlaybackOverlayController(Activity activity, UiKit ui, Handler handler, PadInput pad,
                              boolean initialMiniStats, boolean initialModeBadge,
                              boolean initialPadHud, Callbacks callbacks) {
        this.activity = activity;
        this.ui = ui;
        this.handler = handler;
        this.pad = pad;
        this.miniStatsEnabled = initialMiniStats;
        this.modeBadgeEnabled = initialModeBadge;

        container = new FrameLayout(activity);
        container.setBackgroundColor(Color.BLACK);
        container.setVisibility(View.GONE);

        picture = new SurfaceView(activity);
        container.addView(picture, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        localCursor = new LocalCursorView(activity);
        container.addView(localCursor, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        touch = new TouchInput(pad, picture);
        picture.setOnTouchListener(touch);
        picture.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) { callbacks.onSurfaceCreated(holder); }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { }
            @Override public void surfaceDestroyed(SurfaceHolder holder) { callbacks.onSurfaceDestroyed(); }
        });
        container.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            fitPicture();
            if (inPlayback) updateGestureExclusion();
        });

        padHud = new PadHud(activity);
        padHudEnabled = initialPadHud;
        container.addView(padHud, new FrameLayout.LayoutParams(-1, -1));

        miniStats = ui.label("", 11, 0xddeff4f9);
        miniStats.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
        miniStats.setBackground(ui.background(0x77111820, 10));
        miniStats.setVisibility(View.GONE);
        miniStats.setClickable(false);
        miniStats.setFocusable(false);
        var miniParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        miniParams.setMargins(ui.dp(10), ui.dp(8), 0, 0);
        container.addView(miniStats, miniParams);

        modeBadge = ui.label("", 11, 0xcceff4f9);
        modeBadge.setTypeface(Typeface.DEFAULT_BOLD);
        modeBadge.setShadowLayer(2f, 0f, 1f, 0x99000000);
        modeBadge.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3));
        modeBadge.setBackground(ui.background(0x4c111820, 10));
        modeBadge.setVisibility(View.GONE);
        modeBadge.setClickable(false);
        modeBadge.setFocusable(false);
        var badgeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        badgeParams.setMargins(0, ui.dp(8), ui.dp(10), 0);
        container.addView(modeBadge, badgeParams);

        hudHandle = new FrameLayout(activity);
        hudHandle.setContentDescription("配信メニューを開く");
        hudHandle.setVisibility(View.GONE);
        hudHandle.setOnClickListener(v -> showHudTemporarily(AUTO_HIDE_MANUAL_MS));
        var handlePill = ui.label("≡", 13, 0xbbeff4f9);
        handlePill.setGravity(Gravity.CENTER);
        handlePill.setBackground(ui.background(0x661c2732, 10));
        hudHandle.addView(handlePill, new FrameLayout.LayoutParams(ui.dp(44), ui.dp(18), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        var handleParams = new FrameLayout.LayoutParams(ui.dp(72), ui.dp(30), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        handleParams.topMargin = ui.dp(4);
        container.addView(hudHandle, handleParams);

        playbackOverlay = ui.column();
        playbackOverlay.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(6));
        playbackOverlay.setBackground(ui.background(0xe01c2732, 14));
        streamState = ui.label("接続中", 13, UiKit.TEXT);
        streamState.setGravity(Gravity.CENTER_HORIZONTAL);
        playbackOverlay.addView(streamState);

        var statusRow = addScrollableRow(playbackOverlay, 2, false);
        playbackMode = ui.label("マウス(十字)", 12, UiKit.ACCENT);
        playbackMode.setPadding(0, 0, ui.dp(10), 0);
        statusRow.addView(playbackMode);
        playbackHid = ui.label("BT 停止中", 11, UiKit.MUTED);
        statusRow.addView(playbackHid);
        pinButton = ui.toolbarButton(statusRow, "画面固定", this::requestPin);

        var toolbar = addScrollableRow(playbackOverlay, 4, true);
        ui.toolbarButton(toolbar, "モード", () -> { callbacks.onToggleMode(); resetHudAutoHide(); });
        ui.toolbarButton(toolbar, "⌨", () -> { setHudVisible(false); callbacks.onToggleKeyboard(); });
        padHudButton = ui.toolbarButton(toolbar, padHudEnabled ? "パッド表示:ON" : "パッド表示:OFF", () -> {
            togglePadHud();
            callbacks.onTogglePadHud(padHudEnabled);
            resetHudAutoHide();
        });
        rotateButton = ui.toolbarButton(toolbar, "縦画面", () -> {
            landscapePlayback = !landscapePlayback;
            applyPlaybackOrientation();
            resetHudAutoHide();
        });
        switchMonitorButton = ui.toolbarButton(toolbar, "画面切替", callbacks::onSwitchMonitor);
        switchMonitorButton.setVisibility(View.GONE);
        ui.toolbarButton(toolbar, "割当", () -> { cancelHudAutoHide(); callbacks.onOpenMapping(); });
        miniStatsButton = ui.toolbarButton(toolbar, miniStatsEnabled ? "統計:ON" : "統計:OFF", () -> {
            setMiniStatsEnabled(!miniStatsEnabled);
            callbacks.onToggleMiniStats(miniStatsEnabled);
            resetHudAutoHide();
        });
        modeBadgeButton = ui.toolbarButton(toolbar, modeBadgeEnabled ? "モード表示:ON" : "モード表示:OFF", () -> {
            setModeBadgeEnabled(!modeBadgeEnabled);
            callbacks.onToggleModeBadge(modeBadgeEnabled);
            resetHudAutoHide();
        });
        ui.toolbarButton(toolbar, "隠す", () -> setHudVisible(false));
        ui.toolbarButton(toolbar, "終了", callbacks::onStopPlayback);

        var overlayParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        overlayParams.setMargins(ui.dp(8), ui.dp(8), ui.dp(8), 0);
        container.addView(playbackOverlay, overlayParams);

        if (Build.VERSION.SDK_INT >= 30) {
            container.setOnApplyWindowInsetsListener((v, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.displayCutout() | WindowInsets.Type.statusBars());
                int left = safe.left;
                int right = safe.right;
                int top = safe.top;
                var mp = (FrameLayout.LayoutParams) miniStats.getLayoutParams();
                mp.setMargins(ui.dp(10) + left, ui.dp(8) + top, 0, 0);
                miniStats.setLayoutParams(mp);
                var bp = (FrameLayout.LayoutParams) modeBadge.getLayoutParams();
                bp.setMargins(0, ui.dp(8) + top, ui.dp(10) + right, 0);
                modeBadge.setLayoutParams(bp);
                var hp = (FrameLayout.LayoutParams) hudHandle.getLayoutParams();
                hp.topMargin = ui.dp(4) + top;
                hudHandle.setLayoutParams(hp);
                var op = (FrameLayout.LayoutParams) playbackOverlay.getLayoutParams();
                op.setMargins(ui.dp(8) + left, ui.dp(8) + top, ui.dp(8) + right, 0);
                playbackOverlay.setLayoutParams(op);
                return insets;
            });
        }

        playbackToast = ui.label("", 13, UiKit.TEXT);
        playbackToast.setTypeface(Typeface.DEFAULT_BOLD);
        playbackToast.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(6));
        playbackToast.setBackground(ui.background(0xcc1c2732, 16));
        playbackToast.setVisibility(View.GONE);
        playbackToast.setClickable(false);
        playbackToast.setFocusable(false);
        var toastParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        toastParams.topMargin = ui.dp(36);
        container.addView(playbackToast, toastParams);

        // Probe progress: centered label + bar, shown on the black screen while measuring.
        probeProgress = ui.column();
        probeProgress.setPadding(ui.dp(20), ui.dp(16), ui.dp(20), ui.dp(16));
        probeProgress.setBackground(ui.background(0xe01c2732, 14));
        probeLabel = ui.label("回線診断中…", 14, UiKit.TEXT);
        probeLabel.setGravity(Gravity.CENTER_HORIZONTAL);
        probeProgress.addView(probeLabel);
        probeBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        probeBar.setMax(100);
        probeBar.setProgress(0);
        var barParams = new LinearLayout.LayoutParams(ui.dp(240), -2);
        barParams.topMargin = ui.dp(10);
        probeBar.setLayoutParams(barParams);
        probeProgress.addView(probeBar);
        probeProgress.setVisibility(View.GONE);
        var probeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        container.addView(probeProgress, probeParams);
    }

    View view() { return container; }
    SurfaceHolder surfaceHolder() { return picture.getHolder(); }
    TouchInput touch() { return touch; }
    boolean isHudVisible() { return hudVisible; }
    boolean isMiniStatsEnabled() { return miniStatsEnabled; }
    boolean isModeBadgeEnabled() { return modeBadgeEnabled; }

    void enterPlayback(int requestedFps, boolean maxRefreshRate, String statusText) {
        inPlayback = true;
        streamReady = false;
        localCursor.reset();
        mouseLayer = MouseMapping.Layer.NORMAL;
        streamWidth = streamHeight = 0;
        setPreferredRefreshRate(maxRefreshRate ? maxDisplayRefreshRate(requestedFps)
                : playbackRefreshRate(requestedFps));
        streamState.setText(statusText);
        miniStats.setText("");
        miniStats.setVisibility(View.GONE);
        playbackToast.setVisibility(View.GONE);
        switchMonitorButton.setVisibility(View.GONE);
        container.setVisibility(View.VISIBLE);
        if (Build.VERSION.SDK_INT >= 30) container.requestApplyInsets();
        applyPlaybackOrientation();
        updateGestureExclusion();
        setHudVisible(true);
        fitPicture();
        immersive(true);
    }

    private LinearLayout addScrollableRow(LinearLayout parent, int topMarginDp, boolean showScrollBar) {
        var scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(showScrollBar);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setOnTouchListener((v, event) -> { resetHudAutoHide(); return false; });
        var margin = new LinearLayout.LayoutParams(-2, -2);
        margin.topMargin = ui.dp(topMarginDp);
        margin.gravity = Gravity.CENTER_HORIZONTAL;
        parent.addView(scroll, margin);

        var row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(row, new FrameLayout.LayoutParams(-2, -2));
        return row;
    }

    private void applyPlaybackOrientation() {
        rotateButton.setText(landscapePlayback ? "縦画面" : "横画面");
        activity.setRequestedOrientation(landscapePlayback
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    void markStreamReady(int width, int height, int monitorCount, int activeMonitor, String activeMonitorShortName) {
        streamReady = true;
        streamWidth = width;
        streamHeight = height;
        localCursor.setStreamResolution(width, height);
        fitPicture();
        updateMonitorSwitchButton(monitorCount, activeMonitor, activeMonitorShortName);
        showHudTemporarily(AUTO_HIDE_READY_MS);
    }

    void updateMonitorSwitchButton(int monitorCount, int activeMonitor, String activeMonitorShortName) {
        if (monitorCount > 1) {
            String suffix = (activeMonitorShortName != null && !activeMonitorShortName.isEmpty())
                    ? " · " + activeMonitorShortName : "";
            switchMonitorButton.setText("画面 " + (activeMonitor + 1) + "/" + monitorCount + suffix);
            switchMonitorButton.setVisibility(View.VISIBLE);
        } else {
            switchMonitorButton.setVisibility(View.GONE);
        }
    }

    void setLocalCursorActive(boolean active) { localCursor.setActive(active); }
    void updateLocalCursorHost(boolean visible, int x, int y) { localCursor.applyHostState(visible, x, y); }
    void predictLocalCursorAbsolute(int x, int y) { localCursor.predictAbsolute(x, y); }
    void predictLocalCursorRelative(int dx, int dy) { localCursor.predictRelative(dx, dy); }

    void prepareMonitorSwitch(String statusText) {
        streamReady = false;
        localCursor.reset();
        streamState.setText(statusText);
        setHudVisible(true);
    }

    private void requestPin() {
        if (!inPlayback) return;
        ActivityManager tasks = activity.getSystemService(ActivityManager.class);
        if (tasks.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE) {
            refreshPinState();
            return;
        }
        // Never enter managed kiosk mode, which bypasses user confirmation.
        if (activity.getSystemService(android.app.admin.DevicePolicyManager.class)
                .isLockTaskPermitted(activity.getPackageName())) {
            showToast("この端末では通常の画面固定を利用できません");
            return;
        }
        try {
            pinRequested = true;
            activity.startLockTask();
            resetHudAutoHide();
        } catch (IllegalStateException | SecurityException error) {
            pinRequested = false;
            showToast("画面固定を開始できませんでした");
        }
    }

    void onPlaybackFocus() {
        immersive(true);
        // System UI confirms pinning asynchronously, after the prompt closes.
        handler.removeCallbacks(checkPin);
        handler.postDelayed(checkPin, 500);
    }

    private void refreshPinState() {
        int mode = activity.getSystemService(ActivityManager.class).getLockTaskModeState();
        boolean pinned = mode == ActivityManager.LOCK_TASK_MODE_PINNED;
        pinnedByPlayback = pinned && (pinnedByPlayback || pinRequested);
        if (activity.hasWindowFocus()) pinRequested = false;
        pinButton.setText(pinned ? "固定中" : "画面固定");
        pinButton.setEnabled(mode == ActivityManager.LOCK_TASK_MODE_NONE);
    }

    private void updateGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return;
        int width = container.getWidth(), height = container.getHeight();
        if (!inPlayback || width == 0 || height == 0) {
            container.setSystemGestureExclusionRects(java.util.Collections.emptyList());
            return;
        }
        // Reserve the sides for remote touch input. Home remains system-owned.
        int edge = Math.min(ui.dp(48), width / 2);
        container.setSystemGestureExclusionRects(java.util.Arrays.asList(
                new Rect(0, 0, edge, height), new Rect(width - edge, 0, width, height)));
    }

    void exitPlayback() {
        handler.removeCallbacks(checkPin);
        refreshPinState();
        if (pinnedByPlayback) {
            try { activity.stopLockTask(); }
            catch (IllegalStateException | SecurityException error) {
                android.util.Log.w("PocketFitStream", "Could not release screen pinning", error);
            }
        }
        pinnedByPlayback = pinRequested = false;
        handler.removeCallbacks(hideHudTask);
        handler.removeCallbacks(hideToastTask);
        inPlayback = false;
        updatePadHud();
        updateGestureExclusion();
        streamReady = false;
        mouseLayer = MouseMapping.Layer.NORMAL;
        setPreferredRefreshRate(0f);
        touch.stream(null);
        playbackOverlay.animate().cancel();
        playbackToast.animate().cancel();
        probeProgress.setVisibility(View.GONE);
        container.setVisibility(View.GONE);
        hudHandle.setVisibility(View.GONE);
        miniStats.setVisibility(View.GONE);
        modeBadge.setVisibility(View.GONE);
        playbackToast.setVisibility(View.GONE);
        immersive(false);
        activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    void setStreamStatus(String text) {
        streamState.setText(text);
        if (!streamReady) setHudVisible(true);
    }

    void showProbeProgress() {
        probeBar.setProgress(0);
        probeProgress.setVisibility(View.VISIBLE);
    }

    void setProbeProgress(int percent) {
        probeBar.setProgress(Math.max(0, Math.min(100, percent)));
    }

    void hideProbeProgress() {
        probeProgress.setVisibility(View.GONE);
    }

    void setStreamStats(String full, String compact) {
        streamState.setText(full);
        miniStats.setText(compact);
        updateOverlaysVisibility();
    }

    void setModeText(String shortText) {
        playbackMode.setText(shortText);
        updateModeBadge();
    }

    void setInputStateText(String text) {
        playbackHid.setText(text);
    }

    void setMouseLayer(MouseMapping.Layer layer) {
        mouseLayer = layer;
        pad.refreshHud();
        updateModeBadge();
    }

    void setMiniStatsEnabled(boolean enabled) {
        miniStatsEnabled = enabled;
        miniStatsButton.setText(enabled ? "統計:ON" : "統計:OFF");
        updateOverlaysVisibility();
    }

    void setModeBadgeEnabled(boolean enabled) {
        modeBadgeEnabled = enabled;
        modeBadgeButton.setText(enabled ? "モード表示:ON" : "モード表示:OFF");
        updateModeBadge();
    }

    void setHudVisible(boolean visible) {
        if (visible) refreshPinState();
        handler.removeCallbacks(hideHudTask);
        hudVisible = visible;
        if (visible) {
            hudHandle.setVisibility(View.GONE);
            playbackOverlay.animate().cancel();
            playbackOverlay.setVisibility(View.VISIBLE);
            playbackOverlay.animate().alpha(1f).setDuration(140).start();
        } else {
            playbackOverlay.animate().cancel();
            playbackOverlay.animate().alpha(0f).setDuration(180).withEndAction(() -> {
                if (!hudVisible) {
                    playbackOverlay.setVisibility(View.GONE);
                    if (inPlayback && streamReady) hudHandle.setVisibility(View.VISIBLE);
                }
            }).start();
        }
        updateOverlaysVisibility();
    }

    void showHudTemporarily(long durationMs) {
        setHudVisible(true);
        if (inPlayback && streamReady) handler.postDelayed(hideHudTask, durationMs);
    }

    void cancelHudAutoHide() {
        handler.removeCallbacks(hideHudTask);
    }

    void resetHudAutoHide() {
        if (inPlayback && streamReady && hudVisible) {
            handler.removeCallbacks(hideHudTask);
            handler.postDelayed(hideHudTask, AUTO_HIDE_MANUAL_MS);
        }
    }

    void showToast(String text) {
        if (!inPlayback) return;
        handler.removeCallbacks(hideToastTask);
        playbackToast.animate().cancel();
        var params = (FrameLayout.LayoutParams) playbackToast.getLayoutParams();
        int desiredTop = hudVisible ? ui.dp(88) : ui.dp(36);
        if (params.topMargin != desiredTop) {
            params.topMargin = desiredTop;
            playbackToast.setLayoutParams(params);
        }
        playbackToast.setText(text);
        playbackToast.setAlpha(0f);
        playbackToast.setVisibility(View.VISIBLE);
        playbackToast.animate().alpha(1f).setDuration(120).start();
        handler.postDelayed(hideToastTask, TOAST_MS);
    }

    private void hideToast() {
        playbackToast.animate().alpha(0f).setDuration(220)
                .withEndAction(() -> playbackToast.setVisibility(View.GONE)).start();
    }

    private void togglePadHud() {
        padHudEnabled = !padHudEnabled;
        padHudButton.setText(padHudEnabled ? "パッド表示:ON" : "パッド表示:OFF");
        updatePadHud();
    }

    void setKeyboardVisible(boolean visible) {
        keyboardVisible = visible;
        updatePadHud();
    }

    private void updatePadHud() {
        boolean visible = inPlayback && streamReady && padHudEnabled && !keyboardVisible;
        pad.setPadHud(visible ? padHud : null);
        padHud.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void updateOverlaysVisibility() {
        updatePadHud();
        boolean showStats = inPlayback && streamReady && !hudVisible && miniStatsEnabled && miniStats.getText().length() > 0;
        miniStats.setVisibility(showStats ? View.VISIBLE : View.GONE);
        updateModeBadge();
    }

    void updateModeBadge() {
        boolean show = inPlayback && !hudVisible && modeBadgeEnabled;
        if (!show) {
            modeBadge.setVisibility(View.GONE);
            return;
        }
        if (pad.isMouseMode()) {
            String base = pad.activeMouseProfile().shortLabel;
            boolean layerActive = mouseLayer != MouseMapping.Layer.NORMAL;
            modeBadge.setText(layerActive ? base + " +" + mouseLayer.name() : base);
            modeBadge.setTextColor(layerActive ? UiKit.ACCENT : 0xcceff4f9);
        } else {
            modeBadge.setText("コントローラー");
            modeBadge.setTextColor(0xcceff4f9);
        }
        modeBadge.setVisibility(View.VISIBLE);
    }

    void fitPicture() {
        if (container.getWidth() == 0 || container.getHeight() == 0) return;
        double ratio = streamHeight == 0 ? 16.0 / 9 : (double) streamWidth / streamHeight;
        int w = container.getWidth(), h = container.getHeight();
        if (w / (double) h > ratio) w = (int) (h * ratio);
        else h = (int) (w / ratio);
        var params = (FrameLayout.LayoutParams) picture.getLayoutParams();
        if (params.width != w || params.height != h) {
            params.width = w;
            params.height = h;
            picture.setLayoutParams(params);
        }
        var cursorParams = (FrameLayout.LayoutParams) localCursor.getLayoutParams();
        if (cursorParams.width != w || cursorParams.height != h) {
            cursorParams.width = w;
            cursorParams.height = h;
            localCursor.setLayoutParams(cursorParams);
        }
    }

    private float playbackRefreshRate(int fps) {
        // Keep an already active 120 Hz mode for 60 fps. Forcing 60 Hz
        // makes late arrivals wait another full display interval.
        if (fps == 60 && Build.VERSION.SDK_INT >= 30) {
            Display display = activity.getDisplay();
            if (display != null && Math.abs(display.getMode().getRefreshRate() - 120f) < 0.1f) {
                return 120f;
            }
        }
        return fps;
    }

    @SuppressWarnings("deprecation")
    private float maxDisplayRefreshRate(int fallbackFps) {
        try {
            Display display = Build.VERSION.SDK_INT >= 30
                    ? activity.getDisplay()
                    : activity.getWindowManager().getDefaultDisplay();
            if (display == null) return fallbackFps;
            float maxHz = fallbackFps;
            for (Display.Mode mode : display.getSupportedModes()) {
                if (mode.getRefreshRate() > maxHz) maxHz = mode.getRefreshRate();
            }
            return maxHz;
        } catch (RuntimeException ignored) {
            return fallbackFps;
        }
    }

    void setPreferredRefreshRate(float hz) {
        var attrs = activity.getWindow().getAttributes();
        if (attrs.preferredRefreshRate != hz) {
            attrs.preferredRefreshRate = hz;
            activity.getWindow().setAttributes(attrs);
        }
    }

    @SuppressWarnings("deprecation")
    void immersive(boolean enabled) {
        if (Build.VERSION.SDK_INT >= 30) {
            var controller = activity.getWindow().getInsetsController();
            if (controller == null) return;
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (enabled) controller.hide(WindowInsets.Type.systemBars());
            else controller.show(WindowInsets.Type.systemBars());
        } else {
            activity.getWindow().getDecorView().setSystemUiVisibility(enabled
                    ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    : 0);
        }
    }
}
