package io.pocketfit.remote;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import java.util.function.Predicate;

final class ControllerMenuNavigation {
    private final View window;
    private final Predicate<KeyEvent> dispatch;
    private int activeKey;
    private int deviceId;

    ControllerMenuNavigation(View window, Predicate<KeyEvent> dispatch) {
        this.window = window;
        this.dispatch = dispatch;
    }

    boolean handle(MotionEvent event) {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        int nextKey = menuKey(event);
        int eventDevice = event.getDeviceId();
        if (activeKey != 0 && eventDevice != deviceId && nextKey == 0) return false;
        if (eventDevice == deviceId && nextKey == activeKey) return activeKey != 0;

        boolean wasNavigating = activeKey != 0;
        cancel();
        if (nextKey == 0) return wasNavigating;
        deviceId = eventDevice;
        activeKey = nextKey;
        tap(nextKey);
        if (activeKey != 0) window.postDelayed(repeat, ViewConfiguration.getKeyRepeatTimeout());
        return true;
    }

    void cancel() {
        activeKey = 0;
        window.removeCallbacks(repeat);
    }

    private static int menuKey(MotionEvent event) {
        float x = event.getAxisValue(MotionEvent.AXIS_HAT_X);
        float y = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        if (x == 0f && y == 0f) {
            x = event.getAxisValue(MotionEvent.AXIS_X);
            y = event.getAxisValue(MotionEvent.AXIS_Y);
        }
        if (Math.abs(y) >= Math.abs(x) && Math.abs(y) > 0.6f) {
            return y < 0f ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN;
        }
        if (Math.abs(x) > 0.6f) return x < 0f ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        return 0;
    }

    private void tap(int key) {
        if (window.isInTouchMode()) {
            var focused = window.findFocus();
            if (focused != null) focused.requestFocusFromTouch();
            else {
                window.requestFocusFromTouch();
                if (window.findFocus() == null) window.restoreDefaultFocus();
                return;
            }
        }

        long now = SystemClock.uptimeMillis();
        boolean handled = dispatch.test(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0));
        dispatch.test(new KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0));
        if (handled) return;

        var focused = window.findFocus();
        if (focused == null) {
            window.restoreDefaultFocus();
            return;
        }
        int direction = switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT;
            default -> View.FOCUS_RIGHT;
        };
        var next = focused.focusSearch(direction);
        if (next != null && next != focused) next.requestFocus(direction);
    }

    private final Runnable repeat = this::repeatKey;

    private void repeatKey() {
        if (activeKey == 0 || !window.hasWindowFocus() || InputDevice.getDevice(deviceId) == null) {
            cancel();
            return;
        }
        tap(activeKey);
        if (activeKey != 0) window.postDelayed(repeat, ViewConfiguration.getKeyRepeatDelay());
    }
}
