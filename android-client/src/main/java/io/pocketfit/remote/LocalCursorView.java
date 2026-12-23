package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;

/**
 * Lightweight local mouse cursor overlay rendered at display refresh rate.
 * Uses client-side prediction on pointer/stick input for 0 ms visual response
 * and reconciles with host cursor coordinates once local input settles.
 */
final class LocalCursorView extends View {
    private static final long PREDICT_HOLD_MS = 120L;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private final float density;

    private boolean active;
    private boolean visible;
    private float nx = 0.5f;
    private float ny = 0.5f;
    private int streamWidth = 1920;
    private int streamHeight = 1080;

    private long lastLocalMoveMs;
    private boolean hasPendingHost;
    private boolean pendingHostVisible;
    private float pendingHostNx;
    private float pendingHostNy;

    private final Runnable reconcileHost = () -> {
        if (!active || !hasPendingHost) return;
        if (SystemClock.elapsedRealtime() - lastLocalMoveMs < PREDICT_HOLD_MS) {
            postDelayed(this.reconcileHost, PREDICT_HOLD_MS);
            return;
        }
        hasPendingHost = false;
        visible = pendingHostVisible;
        nx = pendingHostNx;
        ny = pendingHostNy;
        invalidate();
    };

    LocalCursorView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(0xffffffff);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setColor(0xff000000);
        strokePaint.setStrokeWidth(Math.max(1.5f, 1.5f * density));
        strokePaint.setStrokeJoin(Paint.Join.ROUND);

        // Classic arrow cursor with hotspot at (0, 0).
        float s = density;
        arrowPath.moveTo(0f, 0f);
        arrowPath.lineTo(0f, 18f * s);
        arrowPath.lineTo(4.6f * s, 14.0f * s);
        arrowPath.lineTo(7.8f * s, 20.4f * s);
        arrowPath.lineTo(10.4f * s, 19.1f * s);
        arrowPath.lineTo(7.3f * s, 12.8f * s);
        arrowPath.lineTo(13.0f * s, 12.8f * s);
        arrowPath.close();
        setVisibility(GONE);
    }

    void reset() {
        removeCallbacks(reconcileHost);
        active = false;
        visible = false;
        hasPendingHost = false;
        setVisibility(GONE);
    }

    void setActive(boolean enabled) {
        post(() -> {
            removeCallbacks(reconcileHost);
            active = enabled;
            visible = false;
            hasPendingHost = false;
            setVisibility(enabled ? VISIBLE : GONE);
            invalidate();
        });
    }

    void setStreamResolution(int width, int height) {
        if (width > 0 && height > 0) {
            streamWidth = width;
            streamHeight = height;
        }
    }

    void applyHostState(boolean hostVisible, int normX, int normY) {
        float hx = clamp01(normX / 65535f);
        float hy = clamp01(normY / 65535f);
        post(() -> {
            if (!active) return;
            if (!hostVisible) {
                removeCallbacks(reconcileHost);
                hasPendingHost = false;
                visible = false;
                invalidate();
                return;
            }
            long sinceMove = SystemClock.elapsedRealtime() - lastLocalMoveMs;
            if (sinceMove < PREDICT_HOLD_MS) {
                // Keep locally predicted position while input is active,
                // then snap to host's authoritative coordinates once settled.
                hasPendingHost = true;
                pendingHostVisible = true;
                pendingHostNx = hx;
                pendingHostNy = hy;
                removeCallbacks(reconcileHost);
                postDelayed(reconcileHost, PREDICT_HOLD_MS - sinceMove + 10L);
                return;
            }
            hasPendingHost = false;
            visible = true;
            nx = hx;
            ny = hy;
            invalidate();
        });
    }

    void predictAbsolute(int normX, int normY) {
        float px = clamp01(normX / 65535f);
        float py = clamp01(normY / 65535f);
        post(() -> {
            if (!active) return;
            lastLocalMoveMs = SystemClock.elapsedRealtime();
            visible = true;
            nx = px;
            ny = py;
            invalidate();
        });
    }

    void predictRelative(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        post(() -> {
            if (!active) return;
            lastLocalMoveMs = SystemClock.elapsedRealtime();
            visible = true;
            nx = clamp01(nx + dx / (float) Math.max(1, streamWidth));
            ny = clamp01(ny + dy / (float) Math.max(1, streamHeight));
            invalidate();
        });
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!active || !visible) return;
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;
        float px = nx * w;
        float py = ny * h;
        canvas.save();
        canvas.translate(px, py);
        canvas.drawPath(arrowPath, fillPaint);
        canvas.drawPath(arrowPath, strokePaint);
        canvas.restore();
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }
}
