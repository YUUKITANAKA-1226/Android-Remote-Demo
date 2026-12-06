package io.pocketfit.remote;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

final class HapticFeedback {
    private static final long PULSE_DURATION_MS = 450;
    private static final long MIN_UPDATE_INTERVAL_MS = 20;
    private final Vibrator vibrator;
    private volatile boolean enabled;
    private int lastAmplitude = -1;
    private long lastUpdateAt;

    HapticFeedback(Context context) {
        Vibrator resolved = null;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                var manager = context.getSystemService(VibratorManager.class);
                if (manager != null) resolved = manager.getDefaultVibrator();
            } else {
                resolved = context.getSystemService(Vibrator.class);
            }
            if (resolved != null && !resolved.hasVibrator()) resolved = null;
        } catch (RuntimeException ignored) {
            resolved = null;
        }
        this.vibrator = resolved;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) stop();
    }

    synchronized void rumble(int leftMotor, int rightMotor) {
        if (vibrator == null || !enabled) return;
        int left = Math.max(0, Math.min(255, leftMotor));
        int right = Math.max(0, Math.min(255, rightMotor));
        int amplitude = Math.min(255, Math.max(left, (int) Math.round(right * 0.85)) + Math.min(left, right) / 4);
        long now = SystemClock.elapsedRealtime();

        if (amplitude == 0) {
            if (lastAmplitude != 0) {
                try { vibrator.cancel(); }
                catch (RuntimeException ignored) { }
                lastAmplitude = 0;
                lastUpdateAt = now;
            }
            return;
        }

        if (amplitude == lastAmplitude && now - lastUpdateAt < PULSE_DURATION_MS - 120) return;
        if (Math.abs(amplitude - lastAmplitude) < 8 && now - lastUpdateAt < MIN_UPDATE_INTERVAL_MS) return;

        try {
            int safeAmp = Math.max(1, Math.min(255, amplitude));
            if (vibrator.hasAmplitudeControl()) {
                vibrator.vibrate(VibrationEffect.createOneShot(PULSE_DURATION_MS, safeAmp));
            } else {
                vibrator.vibrate(VibrationEffect.createOneShot(PULSE_DURATION_MS, VibrationEffect.DEFAULT_AMPLITUDE));
            }
            lastAmplitude = amplitude;
            lastUpdateAt = now;
        } catch (RuntimeException ignored) { }
    }

    synchronized void stop() {
        if (vibrator == null) return;
        if (lastAmplitude != 0) {
            try { vibrator.cancel(); }
            catch (RuntimeException ignored) { }
            lastAmplitude = 0;
        }
    }
}
