package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import java.util.Arrays;

import static android.view.KeyEvent.*;

/** Physical input overlay and guide to the current mouse bindings. */
final class PadHud extends View {
    private static final int ACCENT = 0xff78f5d5;
    private static final int[] KEYS = {
            KEYCODE_BUTTON_A, KEYCODE_BUTTON_B, KEYCODE_BUTTON_X, KEYCODE_BUTTON_Y,
            KEYCODE_BUTTON_L1, KEYCODE_BUTTON_R1, KEYCODE_BUTTON_L2, KEYCODE_BUTTON_R2,
            KEYCODE_BUTTON_THUMBL, KEYCODE_BUTTON_THUMBR, KEYCODE_BUTTON_SELECT, KEYCODE_BUTTON_START,
            KEYCODE_DPAD_UP, KEYCODE_DPAD_RIGHT, KEYCODE_DPAD_DOWN, KEYCODE_DPAD_LEFT
    };
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final long[] flashUntil = new long[KEYS.length];
    private int keys, hat;
    private float lx, ly, rx, ry, lt, rt;

    PadHud(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(GONE);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setStrokeWidth(1.5f);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) { return false; }

    void reset() {
        keys = hat = 0;
        Arrays.fill(flashUntil, 0);
        lx = ly = rx = ry = lt = rt = 0;
        invalidate();
    }

    void key(int code, boolean down) {
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i] != code) continue;
            keys = down ? keys | (1 << i) : keys & ~(1 << i);
            // Keep a tap visible even if down and up arrive between display frames.
            if (down) flashUntil[i] = SystemClock.uptimeMillis() + 60;
            invalidate();
            return;
        }
    }

    void axes(float x, float y, float z, float rz, float left, float right, int hx, int hy) {
        lx = x;
        ly = y;
        rx = z;
        ry = rz;
        lt = left;
        rt = right;
        hat = (hy < 0 ? 1 << 12 : hy > 0 ? 1 << 14 : 0)
                | (hx > 0 ? 1 << 13 : hx < 0 ? 1 << 15 : 0);
        invalidate();
    }

    private void color(int argb, Paint.Style style) {
        paint.setStyle(style);
        paint.setColor(argb);
    }

    private void label(Canvas c, String text, float x, float y, boolean active) {
        color(active ? 0xff0c2827 : 0x88ffffff, Paint.Style.FILL);
        paint.setTextSize(10);
        c.drawText(text, x, y + 3.5f, paint);
    }

    private void button(Canvas c, String text, float x, float y, int code) {
        boolean active = (lit & (1 << code)) != 0;
        color(active ? ACCENT : 0x30000c1c, Paint.Style.FILL);
        c.drawCircle(x, y, 10, paint);
        color(active ? 0xc0ffffff : 0x48ffffff, Paint.Style.STROKE);
        c.drawCircle(x, y, 10, paint);
        label(c, text, x, y, active);
    }

    private void stick(Canvas c, float x, float y, float dx, float dy, int code) {
        boolean pressed = (lit & (1 << code)) != 0;
        color(0x30000c1c, Paint.Style.FILL);
        c.drawCircle(x, y, 25, paint);
        color(pressed ? ACCENT : 0x48ffffff, Paint.Style.STROKE);
        c.drawCircle(x, y, 25, paint);
        float radius = (float) Math.sqrt(dx * dx + dy * dy);
        float scale = 15 / Math.max(1, radius);
        boolean active = pressed || radius > .1f;
        color(pressed ? 0xffffffff : active ? ACCENT : 0x40ffffff, Paint.Style.FILL);
        c.drawCircle(x + dx * scale, y + dy * scale, 10, paint);
        label(c, code == 8 ? "L" : "R", x + dx * scale, y + dy * scale, active);
    }

    private boolean mouse;
    private final String[] hints = new String[KEYS.length];
    private String leftMove, rightMove;

    void configure(boolean mouse, MouseMapping mapping, MouseMapping.Layer layer, boolean swap) {
        this.mouse = mouse;
        if (mouse) {
            boolean wasd = mapping.activeProfile().isWasd();
            leftMove = wasd ? "WASD" : "カーソル";
            rightMove = !wasd || layer == MouseMapping.Layer.RT ? "スクロール" : "カーソル";
            for (int i = 0; i < KEYS.length; i++) {
                MouseMapping.Button button = PadInput.buttonForKeyCode(KEYS[i], swap);
                MouseMapping.Action action = mapping.effective(layer, button);
                String hint = shortName(action);
                if (button == MouseMapping.Button.RT && layer != MouseMapping.Layer.LT) {
                    hint = action == MouseMapping.NONE ? "長押し切替" : hint + "＋切替";
                } else if (button == MouseMapping.Button.LT && wasd && layer != MouseMapping.Layer.RT) {
                    hint = action == MouseMapping.NONE ? "長押し切替" : hint + "／長押し切替";
                }
                hints[i] = hint;
            }
        }
        invalidate();
    }

    private static String shortName(MouseMapping.Action action) {
        return switch (action.kind()) {
            case NONE -> "—";
            case KEY_HOLD_MOD -> "Win+Shift 長押";
            case MOUSE_SPEED_UP -> "加速";
            case MOUSE_SPEED_DOWN -> "減速";
            case MOUSE_WHEEL -> action.value() > 0 ? "スクロール↑" : "スクロール↓";
            case TOGGLE_KEYBOARD -> "キーボード";
            case TOGGLE_MOUSE_PROFILE -> "十字⇄WASD";
            case EXIT_SESSION -> "終了";
            default -> {
                String s = action.label();
                int note = s.indexOf('（');
                if (note >= 0) s = s.substring(0, note);
                yield s.replace(" ", "").replace("(マウスX1)", "").replace("(マウスX2)", "");
            }
        };
    }

    private void caption(Canvas c, String text, float x, float y, float width, int ink) {
        color(ink, Paint.Style.FILL);
        paint.setTextSize(10);
        float measured = paint.measureText(text);
        if (measured > width) paint.setTextSize(10 * width / measured);
        c.drawText(text, x, y + 3.5f, paint);
    }

    // x,y are the centre of the binding. Keep physical labels distinct from the action.
    private void binding(Canvas c, String name, float x, float y, float width, int code, float analog) {
        float level = analog > 0 ? analog : (lit & (1 << code)) != 0 ? 1 : 0;
        float left = x - width / 2, right = x + width / 2;
        color(mouse ? 0x66000c1c : 0x30000c1c, Paint.Style.FILL);
        c.drawRoundRect(left, y - 9, right, y + 9, 6, 6, paint);
        if (level > 0) {
            color(ACCENT, Paint.Style.FILL);
            if (mouse && analog > 0) {
                // A partial fill behind a label makes half its text unreadable.
                c.drawRoundRect(left, y + 6, left + width * level, y + 9, 2, 2, paint);
            } else {
                c.drawRoundRect(left, y - 9, left + width, y + 9, 6, 6, paint);
            }
        }
        color(level > 0 ? ACCENT : 0x48ffffff, Paint.Style.STROKE);
        c.drawRoundRect(left, y - 9, right, y + 9, 6, 6, paint);
        if (!mouse) {
            label(c, name, x, y, level > .5f);
            return;
        }
        boolean filled = level > 0 && analog == 0;
        float keyWidth = name.length() == 5 ? 33 : name.length() > 1 ? 21 : 13;
        caption(c, name, left + keyWidth / 2 + 1, y, keyWidth - 2,
                filled ? 0xff0c2827 : 0xde94dfd3);
        caption(c, hints[code], x + keyWidth / 2, y, width - keyWidth - 5,
                filled ? 0xff0c2827 : 0xcfffffff);
    }

    private void mouseLayout(Canvas c, float r) {
        binding(c, "SEL", 145, 36, 85, 10, 0);
        binding(c, "START", r - 159, 36, 86, 11, 0);
        stick(c, 47, 88, lx, ly, 8);
        stick(c, r - 175, 88, rx, ry, 9);
        color(0x66000c1c, Paint.Style.FILL);
        c.drawRoundRect(14, 114, 80, 129, 5, 5, paint);
        c.drawRoundRect(r - 208, 114, r - 142, 129, 5, 5, paint);
        caption(c, leftMove, 47, 122, 62, 0xddffffff);
        caption(c, rightMove, r - 175, 122, 62, 0xddffffff);
        binding(c, "L3", 47, 141, 78, 8, 0);
        binding(c, "R3", r - 175, 141, 78, 9, 0);
        binding(c, "▲", 149, 83, 58, 12, 0);
        binding(c, "▶", 180, 105, 58, 13, 0);
        binding(c, "▼", 149, 127, 58, 14, 0);
        binding(c, "◀", 118, 105, 58, 15, 0);
        binding(c, "Y", r - 71, 70, 61, 3, 0);
        binding(c, "B", r - 38, 92, 61, 1, 0);
        binding(c, "A", r - 71, 114, 61, 0, 0);
        binding(c, "X", r - 104, 92, 61, 2, 0);
    }

    private int lit;
    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        long next = Long.MAX_VALUE;
        lit = keys | hat;
        for (int i = 0; i < flashUntil.length; i++) {
            if (flashUntil[i] > now && (keys & (1 << i)) == 0) {
                lit |= 1 << i;
                next = Math.min(next, flashUntil[i]);
            }
        }
        if (next != Long.MAX_VALUE) postInvalidateDelayed(next - now);

        float scale = Math.min(getWidth() / (mouse ? 440f : 350f), getHeight() / 430f);
        if (scale <= 0) return;
        c.save();
        c.translate(0, getHeight() - 166 * scale);
        c.scale(scale, scale);
        float r = getWidth() / scale;
        float w = mouse ? 85 : 46;
        binding(c, "LT", 10 + w / 2, 13, w, 6, lt);
        binding(c, "LB", 10 + w / 2, 36, w, 4, 0);
        binding(c, "RT", r - 10 - w / 2, 13, w, 7, rt);
        binding(c, "RB", r - 10 - w / 2, 36, w, 5, 0);
        if (mouse) {
            mouseLayout(c, r);
            c.restore();
            return;
        }
        c.translate(0, 21);
        button(c, "−", 133, 36, 10);
        button(c, "+", r - 133, 36, 11);
        stick(c, 42, 62, lx, ly, 8);
        stick(c, r - 110, 99, rx, ry, 9);
        button(c, "▲", 106, 76, 12);
        button(c, "▶", 126, 96, 13);
        button(c, "▼", 106, 116, 14);
        button(c, "◀", 86, 96, 15);
        button(c, "Y", r - 46, 39, 3);
        button(c, "B", r - 24, 61, 1);
        button(c, "A", r - 46, 83, 0);
        button(c, "X", r - 68, 61, 2);
        c.restore();
    }
}
