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

/** Passive mirror of physical input, before mapping, inversion or transport. */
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

    private void shoulder(Canvas c, String text, float x, int code, float analog) {
        float level = analog > 0 ? analog : (lit & (1 << code)) != 0 ? 1 : 0;
        color(0x30000c1c, Paint.Style.FILL);
        c.drawRoundRect(x, 4, x + 46, 22, 6, 6, paint);
        if (level > 0) {
            color(ACCENT, Paint.Style.FILL);
            c.drawRoundRect(x, 4, x + 46 * level, 22, 6, 6, paint);
        }
        color(level > 0 ? ACCENT : 0x48ffffff, Paint.Style.STROKE);
        c.drawRoundRect(x, 4, x + 46, 22, 6, 6, paint);
        label(c, text, x + 23, 13, level > .5f);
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

        float scale = Math.min(getWidth() / 350f, getHeight() / 430f);
        if (scale <= 0) return;
        c.save();
        c.translate(0, getHeight() - 145 * scale);
        c.scale(scale, scale);
        float r = getWidth() / scale;
        shoulder(c, "LT", 13, 6, lt);
        shoulder(c, "LB", 65, 4, 0);
        shoulder(c, "RB", r - 111, 5, 0);
        shoulder(c, "RT", r - 59, 7, rt);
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
