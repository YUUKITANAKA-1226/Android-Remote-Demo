package io.pocketfit.remote;

import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

final class TouchInput implements View.OnTouchListener {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final PadInput pad;
    private final int slop;
    private StreamClient stream;
    private float originX, originY, scrollY, remainder;
    private int x, y;
    private boolean active, dragging, scrolling, rightClicked;

    TouchInput(PadInput pad, View view) {
        this.pad = pad;
        slop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
    }

    void stream(StreamClient stream) { cancel(); this.stream = stream; }

    @Override public boolean onTouch(View view, MotionEvent event) {
        if (stream == null || !stream.ready()) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            originX = event.getX();
            originY = event.getY();
            position(view, originX, originY);
            active = true;
            pad.touchActive(true);
            handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
            return true;
        }
        if (!active) return false;

        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            handler.removeCallbacks(longPress);
            if (dragging) stream.pointer(false, 0, 0, 0, 0);
            dragging = false;
            scrolling = true;
            scrollY = centroid(event);
            remainder = 0;
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (scrolling) {
                if (event.getPointerCount() >= 2) {
                    float recent = centroid(event);
                    remainder += (recent - scrollY) / Math.max(12, 3 * slop);
                    scrollY = recent;
                    int steps = (int) remainder;
                    if (steps != 0) {
                        remainder -= steps;
                        stream.pointer(true, 0, x, y, steps);
                    }
                }
            } else if (!rightClicked) {
                float currentX = event.getX(), currentY = event.getY();
                if (!dragging && Math.hypot(currentX - originX, currentY - originY) >= slop) {
                    handler.removeCallbacks(longPress);
                    stream.pointer(true, 1, x, y, 0);
                    dragging = true;
                }
                if (dragging) {
                    position(view, currentX, currentY);
                    stream.pointer(true, 1, x, y, 0);
                }
            }
        } else if (action == MotionEvent.ACTION_UP) {
            if (!scrolling && !rightClicked) {
                position(view, event.getX(), event.getY());
                if (dragging) stream.pointer(true, 0, x, y, 0);
                else click(1);
                dragging = false;
            }
            cancel();
        } else if (action == MotionEvent.ACTION_CANCEL) cancel();
        return true;
    }

    private final Runnable longPress = () -> { if (active) { click(2); rightClicked = true; } };

    private void click(int button) {
        stream.pointer(true, button, x, y, 0);
        stream.pointer(false, 0, 0, 0, 0);
    }

    void cancel() {
        handler.removeCallbacks(longPress);
        if (dragging && stream != null) stream.pointer(false, 0, 0, 0, 0);
        if (active) pad.touchActive(false);
        active = dragging = scrolling = rightClicked = false;
    }

    private void position(View view, float px, float py) {
        x = normalize(px, view.getWidth());
        y = normalize(py, view.getHeight());
    }

    private static int normalize(float value, int dimension) {
        return Math.round(65_535 * Math.max(0, Math.min(1, value / Math.max(1, dimension - 1))));
    }

    private static float centroid(MotionEvent event) { return (event.getY(0) + event.getY(1)) / 2; }
}
