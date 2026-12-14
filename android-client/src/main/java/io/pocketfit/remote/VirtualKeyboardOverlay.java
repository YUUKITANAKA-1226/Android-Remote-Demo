package io.pocketfit.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import io.pocketfit.remote.VirtualKeyboardGrid.KeyDef;
import io.pocketfit.remote.VirtualKeyboardGrid.KeyRole;

final class VirtualKeyboardOverlay {
    interface KeySender {
        void sendKeyTap(byte modifiers, byte hidUsage, byte windowsVk);
    }

    private static final String PREFS_NAME = "settings";
    private static final String KEY_OPACITY_LEVEL = "vk_opacity_level";

    private record OpacityPreset(String label, int panelBg, int panelBorder, int keyBg, int specialBg,
                                 int activeBg, int focusBg, int keyBorder, int focusBorder,
                                 int textLight, int textMuted, int textRtHint, int textDark,
                                 int keyShadow, int statusShadow) { }

    private static final OpacityPreset[] OPACITY_PRESETS = {
            new OpacityPreset("薄", 0x1e101820, 0x2e82e3c2, 0x28182430, 0x36223242,
                    0x663b6b61, 0x8c82e3c2, 0x2cffffff, 0xc8ffffff,
                    0xa8f4f8fc, 0xa0d6e2ee, 0xc882e3c2, 0xd8111820, 0x88000000, 0x78000000),
            new OpacityPreset("中", 0x66101820, 0x6682e3c2, 0x88182430, 0x99223242,
                    0xbb3b6b61, 0xd882e3c2, 0x55ffffff, 0xf0ffffff,
                    0xe8f4f8fc, 0xd8d6e2ee, 0xee82e3c2, 0xf5111820, 0xc0000000, 0xa8000000),
            new OpacityPreset("濃", 0xd0101820, 0xa082e3c2, 0xe6182430, 0xee223242,
                    0xf23b6b61, 0xff82e3c2, 0x77ffffff, 0xffffffff,
                    0xfff4f8fc, 0xffe6eef6, 0xff82e3c2, 0xff111820, 0xe8000000, 0xcc000000),
    };
    private static final long REPEAT_INITIAL_MS = 260;
    private static final long REPEAT_STEP_MS = 95;
    private static final int HID_ENTER = 0x28, VK_ENTER = 0x0D;
    private static final int HID_ESC = 0x29, VK_ESC = 0x1B;
    private static final int HID_BS = 0x2A, VK_BS = 0x08;
    private static final int HID_TAB = 0x2B, VK_TAB = 0x09;
    private static final int HID_SPACE = 0x2C, VK_SPACE = 0x20;
    private static final int HID_IME = 0x35, VK_IME = 0xF3;
    private static final int HID_HOME = 0x4A, VK_HOME = 0x24;
    private static final int HID_DEL = 0x4C, VK_DEL = 0x2E;
    private static final int HID_END = 0x4D, VK_END = 0x23;
    private static final int HID_RIGHT = 0x4F, VK_RIGHT = 0x27;
    private static final int HID_LEFT = 0x50, VK_LEFT = 0x25;
    private static final int HID_DOWN = 0x51, VK_DOWN = 0x28;
    private static final int HID_UP = 0x52, VK_UP = 0x26;
    private static final int HID_HENKAN = 0x8A, VK_HENKAN = 0x1C;
    private static final int HID_MUHENKAN = 0x8B, VK_MUHENKAN = 0x1D;
    private static final int ROW_HEIGHT_DP = 46;
    private static final int TOP_ROW_HEIGHT_DP = 32;
    private static final int KEY_GAP_DP = 2;

    private final Context context;
    private final SharedPreferences prefs;
    private final KeySender sender;
    private final Runnable onVisibilityChanged;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final FrameLayout container;
    private final GradientDrawable panelBg;
    private final List<TextView[]> keyViews = new ArrayList<>();
    private final List<GradientDrawable[]> keyBackgrounds = new ArrayList<>();
    private final TextView statusBar;
    private final VirtualKeyboardGrid grid = new VirtualKeyboardGrid();
    private int opacityLevel;
    private boolean visible;
    private boolean shiftOn, ctrlOn, altOn, winOn;
    private boolean ltDigitalHeld, ltAnalogHeld, rtDigitalHeld, rtAnalogHeld;
    private int repeatDx, repeatDy;
    private int stickDirX, stickDirY, hatDirX, hatDirY;

    private final Runnable repeatMoveTask = new Runnable() {
        @Override public void run() {
            if (!visible || (repeatDx == 0 && repeatDy == 0)) return;
            applyDirection(repeatDx, repeatDy);
            handler.postDelayed(this, REPEAT_STEP_MS);
        }
    };

    VirtualKeyboardOverlay(Context context, KeySender sender, Runnable onVisibilityChanged) {
        this.context = context;
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.opacityLevel = Math.floorMod(prefs.getInt(KEY_OPACITY_LEVEL, 0), OPACITY_PRESETS.length);
        this.sender = sender;
        this.onVisibilityChanged = onVisibilityChanged;

        container = new FrameLayout(context);
        container.setVisibility(View.GONE);
        container.setClickable(false);

        OpacityPreset initialPreset = currentOpacity();
        var panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(6), dp(8), dp(8));
        panelBg = roundRect(initialPreset.panelBg(), 14, initialPreset.panelBorder());
        panel.setBackground(panelBg);
        panel.setClickable(true); // absorb touches on the keyboard area

        statusBar = new TextView(context);
        statusBar.setTextSize(11);
        statusBar.setTextColor(initialPreset.textMuted());
        statusBar.setShadowLayer(2f, 0f, 1f, initialPreset.statusShadow());
        statusBar.setGravity(Gravity.CENTER_HORIZONTAL);
        statusBar.setPadding(dp(4), 0, dp(4), dp(4));
        panel.addView(statusBar, new LinearLayout.LayoutParams(-1, -2));

        int keyGapPx = dp(KEY_GAP_DP);
        for (int r = 0; r < VirtualKeyboardGrid.LAYOUT.length; r++) {
            KeyDef[] defs = VirtualKeyboardGrid.LAYOUT[r];
            int rowHeightPx = dp(r == 0 ? TOP_ROW_HEIGHT_DP : ROW_HEIGHT_DP);
            var rowLayout = new KeyRowLayout(context, defs, rowHeightPx, keyGapPx);
            TextView[] views = new TextView[defs.length];
            GradientDrawable[] bgs = new GradientDrawable[defs.length];
            for (int i = 0; i < defs.length; i++) {
                final int row = r, keyIdx = i;
                KeyDef def = defs[i];
                var keyView = new TextView(context);
                keyView.setGravity(Gravity.CENTER);
                keyView.setTextSize(labelTextSizeSp(r, def));
                keyView.setTypeface(Typeface.DEFAULT_BOLD);
                keyView.setSingleLine(true);
                keyView.setIncludeFontPadding(false);
                var keyBg = roundRect(initialPreset.keyBg(), 6, initialPreset.keyBorder(), 1);
                keyView.setBackground(keyBg);
                keyView.setOnClickListener(v -> {
                    grid.focusKey(row, keyIdx);
                    activateKey(def);
                    refreshVisuals();
                });
                rowLayout.addView(keyView);
                views[i] = keyView;
                bgs[i] = keyBg;
            }
            keyViews.add(views);
            keyBackgrounds.add(bgs);
            panel.addView(rowLayout, new LinearLayout.LayoutParams(-1, rowHeightPx));
        }

        var panelParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        panelParams.setMargins(dp(18), 0, dp(18), dp(12));
        container.addView(panel, panelParams);
        refreshVisuals();
    }

    View view() { return container; }
    boolean isVisible() { return visible; }

    void show() {
        if (visible) return;
        visible = true;
        ltDigitalHeld = ltAnalogHeld = rtDigitalHeld = rtAnalogHeld = false;
        stickDirX = stickDirY = hatDirX = hatDirY = 0;
        stopRepeat();
        container.setVisibility(View.VISIBLE);
        refreshVisuals();
        onVisibilityChanged.run();
    }

    void hide() {
        if (!visible) return;
        visible = false;
        shiftOn = ctrlOn = altOn = winOn = false;
        ltDigitalHeld = ltAnalogHeld = rtDigitalHeld = rtAnalogHeld = false;
        stickDirX = stickDirY = hatDirX = hatDirY = 0;
        stopRepeat();
        container.setVisibility(View.GONE);
        onVisibilityChanged.run();
    }

    void toggle() {
        if (visible) hide();
        else show();
    }

    boolean handleKeyEvent(KeyEvent event) {
        if (!visible) return false;
        int code = event.getKeyCode();
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        boolean down = action == KeyEvent.ACTION_DOWN;

        if (code == KeyEvent.KEYCODE_BUTTON_THUMBL) {
            if (down && event.getRepeatCount() == 0) hide();
            return true;
        }

        boolean rt = isRtHeld();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT -> { handleDirectionKey(-1, 0, down, event.getRepeatCount()); return true; }
            case KeyEvent.KEYCODE_DPAD_RIGHT -> { handleDirectionKey(1, 0, down, event.getRepeatCount()); return true; }
            case KeyEvent.KEYCODE_DPAD_UP -> { handleDirectionKey(0, -1, down, event.getRepeatCount()); return true; }
            case KeyEvent.KEYCODE_DPAD_DOWN -> { handleDirectionKey(0, 1, down, event.getRepeatCount()); return true; }
            case KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER -> {
                if (down && event.getRepeatCount() == 0) {
                    if (rt) sendDirect(HID_HOME, VK_HOME);
                    else activateKey(grid.focusedKey());
                }
                return true;
            }
            case KeyEvent.KEYCODE_BACK -> {
                if (down && event.getRepeatCount() == 0) hide();
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_B -> {
                if (down) {
                    if (rt) sendDirect(HID_DEL, VK_DEL);
                    else sendDirect(HID_BS, VK_BS);
                }
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_X -> {
                if (down) {
                    if (rt) {
                        if (event.getRepeatCount() == 0) sendDirect(HID_ENTER, VK_ENTER);
                    } else {
                        sendDirect(HID_BS, VK_BS);
                    }
                }
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_Y -> {
                if (down) {
                    if (rt) sendDirect(HID_TAB, VK_TAB);
                    else sendDirect(HID_SPACE, VK_SPACE);
                }
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_L1 -> {
                if (down) {
                    if (rt) {
                        if (event.getRepeatCount() == 0) sendDirect(HID_IME, VK_IME);
                    } else {
                        sendDirect(HID_LEFT, VK_LEFT);
                    }
                }
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_R1 -> {
                if (down) {
                    if (rt) {
                        if (event.getRepeatCount() == 0) sendDirect(HID_ENTER, VK_ENTER);
                    } else {
                        sendDirect(HID_RIGHT, VK_RIGHT);
                    }
                }
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_L2 -> {
                boolean wasHeld = isLtHeld();
                ltDigitalHeld = down;
                onLtHeldChanged(wasHeld);
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_R2 -> {
                boolean wasHeld = isRtHeld();
                rtDigitalHeld = down;
                onRtHeldChanged(wasHeld);
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_START -> {
                if (down && event.getRepeatCount() == 0 && rt) sendDirect(HID_END, VK_END);
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_THUMBR -> {
                if (down && event.getRepeatCount() == 0) cycleOpacity();
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_SELECT -> {
                if (down) {
                    if (rt) sendDirect(HID_MUHENKAN, VK_MUHENKAN);
                    else sendDirect(HID_HENKAN, VK_HENKAN);
                }
                return true;
            }
            default -> {
                return KeyEvent.isGamepadButton(code);
            }
        }
    }

    boolean handleMotionEvent(MotionEvent event) {
        if (!visible) return false;
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.getActionMasked() != MotionEvent.ACTION_MOVE) {
            return false;
        }
        float lx = event.getAxisValue(MotionEvent.AXIS_X);
        float ly = event.getAxisValue(MotionEvent.AXIS_Y);
        int newStickX = Math.abs(lx) >= 0.55f ? (lx > 0 ? 1 : -1) : (Math.abs(lx) < 0.30f ? 0 : stickDirX);
        int newStickY = Math.abs(ly) >= 0.55f ? (ly > 0 ? 1 : -1) : (Math.abs(ly) < 0.30f ? 0 : stickDirY);

        float hx = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        int newHatX = Math.abs(hx) >= 0.5f ? (hx > 0 ? 1 : -1) : 0;
        int newHatY = Math.abs(hy) >= 0.5f ? (hy > 0 ? 1 : -1) : 0;

        if (newStickX != stickDirX || newStickY != stickDirY || newHatX != hatDirX || newHatY != hatDirY) {
            stickDirX = newStickX;
            stickDirY = newStickY;
            hatDirX = newHatX;
            hatDirY = newHatY;
            int dx = hatDirX != 0 ? hatDirX : stickDirX;
            int dy = hatDirY != 0 ? hatDirY : stickDirY;
            if (dx != 0 && dy != 0) {
                if (Math.abs(lx) >= Math.abs(ly)) dy = 0; else dx = 0;
            }
            if (dx != 0 || dy != 0) startRepeat(dx, dy);
            else stopRepeat();
        }

        float lt = Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE));
        if (!ltAnalogHeld && lt >= 0.50f) {
            boolean wasHeld = isLtHeld();
            ltAnalogHeld = true;
            onLtHeldChanged(wasHeld);
        } else if (ltAnalogHeld && lt < 0.20f) {
            boolean wasHeld = isLtHeld();
            ltAnalogHeld = false;
            onLtHeldChanged(wasHeld);
        }

        float rt = Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS));
        if (!rtAnalogHeld && rt >= 0.50f) {
            boolean wasHeld = isRtHeld();
            rtAnalogHeld = true;
            onRtHeldChanged(wasHeld);
        } else if (rtAnalogHeld && rt < 0.20f) {
            boolean wasHeld = isRtHeld();
            rtAnalogHeld = false;
            onRtHeldChanged(wasHeld);
        }
        return true;
    }

    private boolean isLtHeld() {
        return ltDigitalHeld || ltAnalogHeld;
    }

    private boolean isShiftActive() {
        return shiftOn || isLtHeld();
    }

    private void onLtHeldChanged(boolean wasHeld) {
        if (wasHeld != isLtHeld()) {
            refreshVisuals();
        }
    }

    private boolean isRtHeld() {
        return rtDigitalHeld || rtAnalogHeld;
    }

    private void onRtHeldChanged(boolean wasHeld) {
        if (wasHeld != isRtHeld()) {
            stopRepeat();
            refreshVisuals();
        }
    }

    private void handleDirectionKey(int dx, int dy, boolean down, int repeatCount) {
        if (down) {
            if (repeatCount == 0) startRepeat(dx, dy);
        } else if (repeatDx == dx && repeatDy == dy) {
            stopRepeat();
        }
    }

    private void startRepeat(int dx, int dy) {
        stopRepeat();
        repeatDx = dx;
        repeatDy = dy;
        applyDirection(dx, dy);
        handler.postDelayed(repeatMoveTask, REPEAT_INITIAL_MS);
    }

    private void applyDirection(int dx, int dy) {
        if (isRtHeld()) {
            if (dx < 0) sendDirect(HID_LEFT, VK_LEFT);
            else if (dx > 0) sendDirect(HID_RIGHT, VK_RIGHT);
            else if (dy < 0) sendDirect(HID_UP, VK_UP);
            else if (dy > 0) sendDirect(HID_DOWN, VK_DOWN);
        } else {
            moveFocus(dx, dy);
        }
    }

    private void stopRepeat() {
        repeatDx = 0;
        repeatDy = 0;
        handler.removeCallbacks(repeatMoveTask);
    }

    private void moveFocus(int dx, int dy) {
        grid.move(dx, dy);
        refreshVisuals();
    }

    private void activateKey(KeyDef key) {
        switch (key.role()) {
            case CLOSE -> hide();
            case MOD_SHIFT -> { shiftOn = !shiftOn; refreshVisuals(); }
            case MOD_CTRL -> { ctrlOn = !ctrlOn; refreshVisuals(); }
            case MOD_ALT -> { altOn = !altOn; refreshVisuals(); }
            case MOD_WIN -> { winOn = !winOn; refreshVisuals(); }
            case CHAR -> sendDirect(key.hidUsage(), key.windowsVk());
        }
    }

    private void sendDirect(int hidUsage, int windowsVk) {
        byte mods = 0;
        if (ctrlOn) mods |= MouseMapping.MOD_CTRL;
        if (isShiftActive()) mods |= MouseMapping.MOD_SHIFT;
        if (altOn) mods |= MouseMapping.MOD_ALT;
        if (winOn) mods |= MouseMapping.MOD_WIN;
        sender.sendKeyTap(mods, (byte) hidUsage, (byte) windowsVk);
        if (shiftOn || ctrlOn || altOn || winOn) {
            shiftOn = ctrlOn = altOn = winOn = false;
            refreshVisuals();
        }
    }

    private OpacityPreset currentOpacity() {
        return OPACITY_PRESETS[opacityLevel];
    }

    private void cycleOpacity() {
        opacityLevel = (opacityLevel + 1) % OPACITY_PRESETS.length;
        prefs.edit().putInt(KEY_OPACITY_LEVEL, opacityLevel).apply();
        refreshVisuals();
    }

    private void refreshVisuals() {
        OpacityPreset preset = currentOpacity();
        panelBg.setColor(preset.panelBg());
        panelBg.setStroke(dp(2), preset.panelBorder());
        statusBar.setShadowLayer(2f, 0f, 1f, preset.statusShadow());

        boolean shiftActive = isShiftActive();
        StringBuilder mods = new StringBuilder();
        if (shiftActive) mods.append(" [SHIFT]");
        if (ctrlOn) mods.append(" [CTRL]");
        if (altOn) mods.append(" [ALT]");
        if (winOn) mods.append(" [WIN]");
        if (isRtHeld()) {
            statusBar.setTextColor(preset.textRtHint());
            statusBar.setText("[RT] 十字/L:矢印↑↓←→  X/RB:Enter  LB:あ/A  B:Del  Y:Tab  SEL:無変  A:Home  START:End" + mods);
        } else {
            statusBar.setTextColor(preset.textMuted());
            statusBar.setText("[十字/L]移動 [A]入力 [B/X]BS [Y]Space [LB/RB]←→ [LT長押]Shift [R3]透過:"
                    + preset.label() + " [RT長押]拡張 [L3]閉" + mods);
        }

        int focusedRow = grid.focusRow();
        int focusedIdx = grid.focusedKeyIndex();
        for (int r = 0; r < VirtualKeyboardGrid.LAYOUT.length; r++) {
            KeyDef[] defs = VirtualKeyboardGrid.LAYOUT[r];
            TextView[] views = keyViews.get(r);
            GradientDrawable[] bgs = keyBackgrounds.get(r);
            for (int c = 0; c < defs.length; c++) {
                KeyDef def = defs[c];
                TextView view = views[c];
                view.setText(shiftActive ? def.shiftedLabel() : def.normalLabel());
                boolean focused = r == focusedRow && c == focusedIdx;
                boolean modActive = (def.role() == KeyRole.MOD_SHIFT && shiftActive)
                        || (def.role() == KeyRole.MOD_CTRL && ctrlOn)
                        || (def.role() == KeyRole.MOD_ALT && altOn)
                        || (def.role() == KeyRole.MOD_WIN && winOn);
                int bg = focused ? preset.focusBg()
                        : modActive ? preset.activeBg()
                        : def.special() ? preset.specialBg() : preset.keyBg();
                int fg = focused ? preset.textDark() : preset.textLight();
                view.setTextColor(fg);
                view.setShadowLayer(focused ? 0f : 2.5f, 0f, 1f, focused ? 0 : preset.keyShadow());
                GradientDrawable keyBg = bgs[c];
                keyBg.setColor(bg);
                keyBg.setStroke(dp(focused ? 2 : 1), focused ? preset.focusBorder() : preset.keyBorder());
            }
        }
    }

    private static float labelTextSizeSp(int row, KeyDef def) {
        if (row == 0) return 11.5f;
        int len = def.normalLabel().length();
        if (def.colSpan() == 1 && len >= 3) return 11f;
        if (len >= 2) return 12.5f;
        return 15f;
    }

    // Lays out keys on an exact 15-column grid where every column has the same
    // width (including inter-key gap), so column borders align across all rows
    // regardless of how many wide keys each row contains.
    private static final class KeyRowLayout extends ViewGroup {
        private final KeyDef[] defs;
        private final int rowHeightPx;
        private final int gapPx;

        KeyRowLayout(Context context, KeyDef[] defs, int rowHeightPx, int gapPx) {
            super(context);
            this.defs = defs;
            this.rowHeightPx = rowHeightPx;
            this.gapPx = gapPx;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int totalWidth = MeasureSpec.getSize(widthMeasureSpec);
            int childHeight = Math.max(0, rowHeightPx - gapPx * 2);
            int childHeightSpec = MeasureSpec.makeMeasureSpec(childHeight, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                KeyDef def = defs[i];
                int left = Math.round(def.startCol() * (float) totalWidth / VirtualKeyboardGrid.COLS) + gapPx;
                int right = Math.round(def.endColExclusive() * (float) totalWidth / VirtualKeyboardGrid.COLS) - gapPx;
                int childWidth = Math.max(0, right - left);
                getChildAt(i).measure(
                        MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY),
                        childHeightSpec);
            }
            setMeasuredDimension(totalWidth, rowHeightPx);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int totalWidth = r - l;
            int top = gapPx;
            int bottom = Math.max(top, (b - t) - gapPx);
            for (int i = 0; i < getChildCount(); i++) {
                KeyDef def = defs[i];
                int left = Math.round(def.startCol() * (float) totalWidth / VirtualKeyboardGrid.COLS) + gapPx;
                int right = Math.round(def.endColExclusive() * (float) totalWidth / VirtualKeyboardGrid.COLS) - gapPx;
                getChildAt(i).layout(left, top, Math.max(left, right), bottom);
            }
        }
    }

    private GradientDrawable roundRect(int fill, int radiusDp, int strokeColor) {
        return roundRect(fill, radiusDp, strokeColor, 2);
    }

    private GradientDrawable roundRect(int fill, int radiusDp, int strokeColor, int strokeDp) {
        var d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
