package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

final class VirtualKeyboardOverlay {
    interface KeySender {
        void sendKeyTap(byte modifiers, byte hidUsage, byte windowsVk);
    }

    private static final int BG_PANEL = 0x30101820;
    private static final int KEY_BG = 0x42182430;
    private static final int KEY_SPECIAL_BG = 0x52223242;
    private static final int KEY_ACTIVE_BG = 0x883b6b61;
    private static final int KEY_FOCUS_BG = 0xb882e3c2;
    private static final int KEY_BORDER = 0x44ffffff;
    private static final int TEXT_LIGHT = 0xfff4f8fc;
    private static final int TEXT_MUTED = 0xe6d6e2ee;
    private static final int TEXT_RT_HINT = 0xff82e3c2;
    private static final int TEXT_DARK = 0xff111820;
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

    private enum KeyRole { CHAR, MOD_SHIFT, MOD_CTRL, MOD_ALT, CLOSE }

    private record KeyDef(String normalLabel, String shiftedLabel, int hidUsage, int windowsVk,
                          float weight, KeyRole role) {
        static KeyDef ch(String normal, String shifted, int hid, int vk) {
            return new KeyDef(normal, shifted, hid, vk, 1f, KeyRole.CHAR);
        }
        // 幅指定つき文字キー（行の重み合計をそろえるための端キー用）。
        static KeyDef chw(String normal, String shifted, int hid, int vk, float weight) {
            return new KeyDef(normal, shifted, hid, vk, weight, KeyRole.CHAR);
        }
        static KeyDef special(String label, int hid, int vk, float weight) {
            return new KeyDef(label, label, hid, vk, weight, KeyRole.CHAR);
        }
        static KeyDef mod(String label, KeyRole role, float weight) {
            return new KeyDef(label, label, 0, 0, weight, role);
        }
        static KeyDef closeBtn(String label, float weight) {
            return new KeyDef(label, label, 0, 0, weight, KeyRole.CLOSE);
        }
    }

    // 全行の重み合計を 15.0 にそろえてある。スマホのキーボードのように
    // キーが縦にきれいに並び、十字キーで真上のキーに移動できるようにするため。
    // (各行の幅が違うと、同じ列でもX位置がずれて思ったキーに飛ばない)
    private static final KeyDef[][] LAYOUT = {
            // Row 0: JIS numbers & top symbols + BackSpace
            {
                    KeyDef.ch("1", "!", 0x1E, 0x31), KeyDef.ch("2", "\"", 0x1F, 0x32), KeyDef.ch("3", "#", 0x20, 0x33),
                    KeyDef.ch("4", "$", 0x21, 0x34), KeyDef.ch("5", "%", 0x22, 0x35), KeyDef.ch("6", "&", 0x23, 0x36),
                    KeyDef.ch("7", "'", 0x24, 0x37), KeyDef.ch("8", "(", 0x25, 0x38), KeyDef.ch("9", ")", 0x26, 0x39),
                    KeyDef.ch("0", "0", 0x27, 0x30), KeyDef.ch("-", "=", 0x2D, 0xBD), KeyDef.ch("^", "~", 0x2E, 0xDE),
                    KeyDef.ch("¥", "|", 0x89, 0xDC), KeyDef.special("BS", 0x2A, 0x08, 2.0f)
            },
            // Row 1: Q-P + JIS @ [ ]
            {
                    KeyDef.chw("q", "Q", 0x14, 0x51, 2.0f), KeyDef.ch("w", "W", 0x1A, 0x57), KeyDef.ch("e", "E", 0x08, 0x45),
                    KeyDef.ch("r", "R", 0x15, 0x52), KeyDef.ch("t", "T", 0x17, 0x54), KeyDef.ch("y", "Y", 0x1C, 0x59),
                    KeyDef.ch("u", "U", 0x18, 0x55), KeyDef.ch("i", "I", 0x0C, 0x49), KeyDef.ch("o", "O", 0x12, 0x4F),
                    KeyDef.ch("p", "P", 0x13, 0x50), KeyDef.ch("@", "`", 0x2F, 0xC0), KeyDef.ch("[", "{", 0x30, 0xDB),
                    KeyDef.chw("]", "}", 0x31, 0xDD, 2.0f)
            },
            // Row 2: A-L + JIS ; : + Enter
            {
                    KeyDef.chw("a", "A", 0x04, 0x41, 2.0f), KeyDef.ch("s", "S", 0x16, 0x53), KeyDef.ch("d", "D", 0x07, 0x44),
                    KeyDef.ch("f", "F", 0x09, 0x46), KeyDef.ch("g", "G", 0x0A, 0x47), KeyDef.ch("h", "H", 0x0B, 0x48),
                    KeyDef.ch("j", "J", 0x0D, 0x4A), KeyDef.ch("k", "K", 0x0E, 0x4B), KeyDef.ch("l", "L", 0x0F, 0x4C),
                    KeyDef.ch(";", "+", 0x33, 0xBB), KeyDef.ch(":", "*", 0x34, 0xBA), KeyDef.special("Enter", 0x28, 0x0D, 3.0f)
            },
            // Row 3: Shift + Z-M + , . / \ + Up
            {
                    KeyDef.mod("Shift", KeyRole.MOD_SHIFT, 2.0f),
                    KeyDef.ch("z", "Z", 0x1D, 0x5A), KeyDef.ch("x", "X", 0x1B, 0x58), KeyDef.ch("c", "C", 0x06, 0x43),
                    KeyDef.ch("v", "V", 0x19, 0x56), KeyDef.ch("b", "B", 0x05, 0x42), KeyDef.ch("n", "N", 0x11, 0x4E),
                    KeyDef.ch("m", "M", 0x10, 0x4D), KeyDef.ch(",", "<", 0x36, 0xBC), KeyDef.ch(".", ">", 0x37, 0xBE),
                    KeyDef.ch("/", "?", 0x38, 0xBF), KeyDef.ch("\\", "_", 0x87, 0xE2), KeyDef.special("↑", 0x52, 0x26, 2.0f)
            },
            // Row 4: IME, modifiers, Tab, Muhenkan, Space, Henkan, Esc, arrows, Close
            {
                    KeyDef.special("あ/A", 0x35, 0xF3, 1.2f),
                    KeyDef.mod("Ctrl", KeyRole.MOD_CTRL, 1.1f),
                    KeyDef.mod("Alt", KeyRole.MOD_ALT, 1.0f),
                    KeyDef.special("Tab", 0x2B, 0x09, 1.0f),
                    KeyDef.special("無変", 0x8B, 0x1D, 1.2f),
                    KeyDef.special("Space", 0x2C, 0x20, 3.0f),
                    KeyDef.special("変換", 0x8A, 0x1C, 1.3f),
                    KeyDef.special("Esc", 0x29, 0x1B, 1.0f),
                    KeyDef.special("←", 0x50, 0x25, 0.95f),
                    KeyDef.special("↓", 0x51, 0x28, 0.95f),
                    KeyDef.special("→", 0x4F, 0x27, 0.95f),
                    KeyDef.closeBtn("閉じる", 1.35f)
            }
    };

    private final Context context;
    private final KeySender sender;
    private final Runnable onVisibilityChanged;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final FrameLayout container;
    private final List<TextView[]> keyViews = new ArrayList<>();
    private final List<GradientDrawable[]> keyBackgrounds = new ArrayList<>();
    private final TextView statusBar;
    private boolean visible;
    private int focusRow = 2;
    private int focusCol = 4; // 'g' (center)
    private boolean shiftOn, ctrlOn, altOn;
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
        this.sender = sender;
        this.onVisibilityChanged = onVisibilityChanged;

        container = new FrameLayout(context);
        container.setVisibility(View.GONE);
        container.setClickable(false);

        var panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(6), dp(8), dp(8));
        panel.setBackground(roundRect(BG_PANEL, 14, 0x4482e3c2));
        panel.setClickable(true); // absorb touches on the keyboard area

        statusBar = new TextView(context);
        statusBar.setTextSize(11);
        statusBar.setTextColor(TEXT_MUTED);
        statusBar.setShadowLayer(2f, 0f, 1f, 0xcc000000);
        statusBar.setGravity(Gravity.CENTER_HORIZONTAL);
        statusBar.setPadding(dp(4), 0, dp(4), dp(4));
        panel.addView(statusBar, new LinearLayout.LayoutParams(-1, -2));

        for (int r = 0; r < LAYOUT.length; r++) {
            var rowLayout = new LinearLayout(context);
            rowLayout.setOrientation(LinearLayout.HORIZONTAL);
            KeyDef[] defs = LAYOUT[r];
            TextView[] views = new TextView[defs.length];
            GradientDrawable[] bgs = new GradientDrawable[defs.length];
            for (int c = 0; c < defs.length; c++) {
                final int row = r, col = c;
                var keyView = new TextView(context);
                keyView.setGravity(Gravity.CENTER);
                keyView.setTextSize(defs[c].normalLabel.length() > 2 ? 12 : 14);
                keyView.setTypeface(Typeface.DEFAULT_BOLD);
                keyView.setSingleLine(true);
                var keyBg = roundRect(KEY_BG, 7, KEY_BORDER, 1);
                keyView.setBackground(keyBg);
                keyView.setOnClickListener(v -> {
                    focusRow = row;
                    focusCol = col;
                    activateKey(LAYOUT[row][col]);
                    refreshVisuals();
                });
                var lp = new LinearLayout.LayoutParams(0, dp(40), defs[c].weight);
                lp.setMargins(dp(2), dp(2), dp(2), dp(2));
                rowLayout.addView(keyView, lp);
                views[c] = keyView;
                bgs[c] = keyBg;
            }
            keyViews.add(views);
            keyBackgrounds.add(bgs);
            panel.addView(rowLayout, new LinearLayout.LayoutParams(-1, -2));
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
        shiftOn = ctrlOn = altOn = false;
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
                    else activateKey(LAYOUT[focusRow][focusCol]);
                }
                return true;
            }
            case KeyEvent.KEYCODE_BACK -> {
                if (down && event.getRepeatCount() == 0) hide();
                return true;
            }
            case KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X -> {
                if (down) {
                    if (rt) sendDirect(HID_DEL, VK_DEL);
                    else sendDirect(HID_BS, VK_BS);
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
                boolean wasHeld = ltDigitalHeld || ltAnalogHeld;
                ltDigitalHeld = down;
                if (down && !wasHeld) { shiftOn = !shiftOn; refreshVisuals(); }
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
                if (down && event.getRepeatCount() == 0) sendDirect(HID_ESC, VK_ESC);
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
            boolean wasHeld = ltDigitalHeld;
            ltAnalogHeld = true;
            if (!wasHeld) { shiftOn = !shiftOn; refreshVisuals(); }
        } else if (ltAnalogHeld && lt < 0.20f) {
            ltAnalogHeld = false;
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
        if (dy != 0) {
            // 縦移動はキーの中心X位置で合わせる。行ごとにキーの幅・個数が違うため、
            // 列番号の比率では真上のキーに飛ばない。スマホのキーボードのように、
            // 中心が一番近いキーを選ぶ。
            float centerX = keyCenterX(focusRow, focusCol);
            focusRow = (focusRow + dy + LAYOUT.length) % LAYOUT.length;
            focusCol = nearestKeyByCenterX(focusRow, centerX);
        }
        if (dx != 0) {
            int cols = LAYOUT[focusRow].length;
            focusCol = (focusCol + dx + cols) % cols;
        }
        refreshVisuals();
    }

    // 指定キーの中心X位置（行幅に対する割合 0〜1）。
    private float keyCenterX(int row, int col) {
        float total = 0f;
        for (var d : LAYOUT[row]) total += d.weight;
        float before = 0f;
        for (int i = 0; i < col; i++) before += LAYOUT[row][i].weight;
        return (before + LAYOUT[row][col].weight / 2f) / total;
    }

    // 指定行で、中心Xが target に一番近いキーの列番号。
    private int nearestKeyByCenterX(int row, float target) {
        int best = 0;
        float bestDist = Float.MAX_VALUE;
        for (int c = 0; c < LAYOUT[row].length; c++) {
            float dist = Math.abs(keyCenterX(row, c) - target);
            if (dist < bestDist) {
                bestDist = dist;
                best = c;
            }
        }
        return best;
    }

    private void activateKey(KeyDef key) {
        switch (key.role) {
            case CLOSE -> hide();
            case MOD_SHIFT -> { shiftOn = !shiftOn; refreshVisuals(); }
            case MOD_CTRL -> { ctrlOn = !ctrlOn; refreshVisuals(); }
            case MOD_ALT -> { altOn = !altOn; refreshVisuals(); }
            case CHAR -> sendDirect(key.hidUsage, key.windowsVk);
        }
    }

    private void sendDirect(int hidUsage, int windowsVk) {
        byte mods = 0;
        if (ctrlOn) mods |= MouseMapping.MOD_CTRL;
        if (shiftOn) mods |= MouseMapping.MOD_SHIFT;
        if (altOn) mods |= MouseMapping.MOD_ALT;
        sender.sendKeyTap(mods, (byte) hidUsage, (byte) windowsVk);
        if (shiftOn || ctrlOn || altOn) {
            shiftOn = ctrlOn = altOn = false;
            refreshVisuals();
        }
    }

    private void refreshVisuals() {
        StringBuilder mods = new StringBuilder();
        if (shiftOn) mods.append(" [SHIFT]");
        if (ctrlOn) mods.append(" [CTRL]");
        if (altOn) mods.append(" [ALT]");
        if (isRtHeld()) {
            statusBar.setTextColor(TEXT_RT_HINT);
            statusBar.setText("[RT] 十字/L:矢印↑↓←→  RB:Enter  LB:あ/A  B/X:Del  Y:Tab  SEL:無変  A:Home  START:End" + mods);
        } else {
            statusBar.setTextColor(TEXT_MUTED);
            statusBar.setText("[十字/L]移動 [A]入力 [B/X]BS [Y]Space [LB/RB]←→ [LT]Shift [SEL]変換 [RT長押]拡張 [L3]閉" + mods);
        }

        for (int r = 0; r < LAYOUT.length; r++) {
            KeyDef[] defs = LAYOUT[r];
            TextView[] views = keyViews.get(r);
            GradientDrawable[] bgs = keyBackgrounds.get(r);
            for (int c = 0; c < defs.length; c++) {
                KeyDef def = defs[c];
                TextView view = views[c];
                view.setText(shiftOn ? def.shiftedLabel : def.normalLabel);
                boolean focused = r == focusRow && c == focusCol;
                boolean modActive = (def.role == KeyRole.MOD_SHIFT && shiftOn)
                        || (def.role == KeyRole.MOD_CTRL && ctrlOn)
                        || (def.role == KeyRole.MOD_ALT && altOn);
                int bg = focused ? KEY_FOCUS_BG
                        : modActive ? KEY_ACTIVE_BG
                        : (def.weight > 1.05f || def.role != KeyRole.CHAR) ? KEY_SPECIAL_BG : KEY_BG;
                int fg = focused ? TEXT_DARK : TEXT_LIGHT;
                view.setTextColor(fg);
                view.setShadowLayer(focused ? 0f : 3f, 0f, 1f, focused ? 0 : 0xe8000000);
                GradientDrawable keyBg = bgs[c];
                keyBg.setColor(bg);
                keyBg.setStroke(dp(focused ? 2 : 1), focused ? 0xffffffff : KEY_BORDER);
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
