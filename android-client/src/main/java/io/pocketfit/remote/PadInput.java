package io.pocketfit.remote;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import io.pocketfit.remote.MouseMapping.Layer;

import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

final class PadInput {
    private static final long TICK_NS = 8_000_000L; // 125 Hz smooth cursor pacing
    private static final long WHEEL_REPEAT_INITIAL_NS = 240_000_000L;
    private static final long WHEEL_REPEAT_STEP_NS = 85_000_000L;
    private static final long TAP_HOLD_KEY_RELEASE_NS = 120_000_000L; // Release Tab after 120 ms while keeping Alt held
    private static final long HOLD_MOD_DELAY_NS = 250_000_000L;       // Activate Win+Shift only on deliberate hold (>=250 ms)
    private static final float TRIGGER_ON_THRESHOLD = 0.45f;
    private static final float TRIGGER_OFF_THRESHOLD = 0.25f;
    private static final float TRIGGER_DEAD_ZONE = 0.08f;
    private static final float STICK_MOVE_ON_THRESHOLD = 0.35f;
    private static final float STICK_MOVE_OFF_THRESHOLD = 0.25f;
    private static final int START_HELD = 1;
    private static final int SELECT_HELD = 2;
    private static final int MODE_BUTTONS_HELD = START_HELD | SELECT_HELD;
    private static final long DEFERRED_TAP_RELEASE_MS = 55;
    private static final long LT_TAP_MAX_NS = 250_000_000L;
    private static final long LT_TAP_PULSE_NS = 55_000_000L;
    private static final int[][] HATS = {{7, 0, 1}, {6, 8, 2}, {5, 4, 3}};
    private static final MouseMapping.Button[] MOUSE_BUTTONS = MouseMapping.Button.values();

    private final Handler handler = new Handler(Looper.getMainLooper());
    // Keep snapshots and their output in order without holding stateLock during transport calls.
    private final Object outputLock = new Object();
    private final Object stateLock = new Object();
    private final InputTransport transport = new InputTransport();
    private final MouseEval mouseEval = new MouseEval();
    private final Runnable modeChanged;
    private final Runnable exitRequested;
    private final Consumer<String> sample;
    private final byte[] report = HidService.NEUTRAL.clone();
    private final MouseMapping mapping;

    private int buttons, dpadKeys, deviceId = -1;
    private int modeButtonsHeld;
    private int hatX, hatY;
    private int stickMoveX, stickMoveY;
    private float leftX, leftY, rightX, rightY, leftTrigger, rightTrigger;
    private float rawLeftX, rawLeftY, rawRightX, rawRightY, leftFlat, rightFlat;
    private float deadZone, speed, acceleration;
    private float remainingX, remainingY, remainingWheel;
    private boolean mouse = true, touch, modeChordConsumed, invertY, swap, digitalLeft, digitalRight;
    private boolean binaryRt, hasRightTriggerAxis;
    private float rtThreshold;
    private long modeChordConsumedAt;
    private volatile int modeChordGraceMs = RemotePrefs.DEFAULT_MODE_CHORD_GRACE_MS;
    private int deferredModeKey;
    private int tapReleaseKey;
    private boolean ltDigitalActive, rtDigitalActive;
    private long ltLayerPressedAtNs, ltTapUntilNs;
    private boolean ltChordUsed;
    private int activeWheelDir;
    private long nextWheelRepeatNs;
    private final long[] buttonPressedAtNs = new long[MOUSE_BUTTONS.length];
    private final MouseMapping.Action[] buttonActions = new MouseMapping.Action[MOUSE_BUTTONS.length];
    private final boolean[] uiActionLatched = new boolean[MOUSE_BUTTONS.length];
    private volatile boolean resumed, samplingEnabled = true, forwardingEnabled, keyboardOverlayActive;
    private Runnable keyboardToggleRequested;
    private Runnable mouseProfileToggleRequested;
    private Consumer<Layer> mouseLayerChanged;
    private Layer lastReportedLayer = Layer.NORMAL;
    private Runnable pendingVirtualKeyRelease;
    private Thread ticker;

    PadInput(SharedPreferences settings, Runnable modeChanged, Runnable exitRequested, Consumer<String> sample) {
        this.modeChanged = modeChanged;
        this.exitRequested = exitRequested;
        this.sample = sample;
        this.mapping = new MouseMapping(settings);
        configure(settings);
    }

    void configure(SharedPreferences settings) {
        release();
        synchronized (stateLock) {
            deadZone = settings.getInt(RemotePrefs.KEY_DEAD, 15) / 100f;
            speed = settings.getInt(RemotePrefs.KEY_SPEED, 14);
            acceleration = settings.getInt(RemotePrefs.KEY_ACCEL, 20) / 10f;
            modeChordGraceMs = Math.max(0, Math.min(RemotePrefs.MAX_MODE_CHORD_GRACE_MS,
                    settings.getInt(RemotePrefs.KEY_MODE_CHORD_GRACE_MS, RemotePrefs.DEFAULT_MODE_CHORD_GRACE_MS)));
            invertY = settings.getBoolean(RemotePrefs.KEY_INVERT, false);
            swap = settings.getBoolean(RemotePrefs.KEY_SWAP, false);
            binaryRt = settings.getBoolean(RemotePrefs.KEY_RT_BINARY, false);
            int thresholdPercent = settings.getInt(RemotePrefs.KEY_RT_THRESHOLD_PERCENT, RemotePrefs.DEFAULT_RT_THRESHOLD_PERCENT);
            rtThreshold = Math.max(0, Math.min(RemotePrefs.MAX_RT_THRESHOLD_PERCENT, thresholdPercent)) / 100f;
            mapping.reload(settings);
        }
    }

    void setPlaybackActive(boolean active) {
        samplingEnabled = !active;
    }

    void setForwardingEnabled(boolean enabled) {
        if (forwardingEnabled == enabled) return;
        forwardingEnabled = enabled;
        if (!enabled) release();
    }

    void setKeyboardToggleListener(Runnable listener) {
        keyboardToggleRequested = listener;
    }

    void setMouseProfileToggleListener(Runnable listener) {
        mouseProfileToggleRequested = listener;
    }

    void setMouseLayerListener(Consumer<Layer> listener) {
        mouseLayerChanged = listener;
    }

    MouseMapping.Profile activeMouseProfile() {
        synchronized (stateLock) { return mapping.activeProfile(); }
    }

    private PadHud hud;

    void setPadHud(PadHud view) {
        if (hud == view) return;
        if (hud != null) hud.reset();
        hud = view;
    }

    void setKeyboardOverlayActive(boolean active) {
        if (keyboardOverlayActive == active) return;
        keyboardOverlayActive = active;
        if (active) release();
    }

    void sendKeyTap(byte modifiers, byte hidUsage, byte windowsVk) {
        if (!forwardingEnabled) return;
        if (pendingVirtualKeyRelease != null) {
            handler.removeCallbacks(pendingVirtualKeyRelease);
            pendingVirtualKeyRelease = null;
            transport.sendKeyboard((byte) 0, InputTransport.EMPTY_KEYS, InputTransport.EMPTY_KEYS);
        }
        byte[] hid = new byte[6];
        byte[] win = new byte[6];
        hid[0] = hidUsage;
        win[0] = windowsVk;
        transport.sendKeyboard(modifiers, hid, win);
        Runnable releaseTask = () -> {
            pendingVirtualKeyRelease = null;
            transport.sendKeyboard((byte) 0, InputTransport.EMPTY_KEYS, InputTransport.EMPTY_KEYS);
        };
        pendingVirtualKeyRelease = releaseTask;
        handler.postDelayed(releaseTask, 38);
    }

    void start() {
        resumed = true;
        synchronized (stateLock) {
            if (ticker != null && ticker.isAlive()) return;
            ticker = new Thread(this::runLoop, "PocketFit mouse");
            ticker.setPriority(Thread.MAX_PRIORITY - 2);
            ticker.start();
        }
    }

    void stop() {
        resumed = false;
        Thread current;
        synchronized (stateLock) {
            current = ticker;
            ticker = null;
        }
        if (current != null) {
            LockSupport.unpark(current);
            current.interrupt();
        }
        release();
    }

    void deviceRemoved(int id) { if (id == deviceId) { release(); deviceId = -1; } }

    void setRfcommMode(boolean enabled) {
        synchronized (outputLock) {
            if (transport.setRfcommMode(enabled)) releaseInputs();
        }
    }

    void setRfcommClient(RfcommClient client) {
        synchronized (outputLock) {
            if (transport.hasRfcommClient()) releaseInputs();
            transport.setRfcommClient(client);
        }
    }

    void setStreamClient(StreamClient client, boolean prefer) {
        synchronized (outputLock) {
            if (transport.hasStreamClient()) releaseInputs();
            transport.setStreamClient(client, prefer);
        }
    }

    void allowLanInput(StreamClient client) {
        synchronized (outputLock) { transport.allowLanInput(client); }
    }

    boolean usingLanInput() { return transport.usingLanInput(); }

    private void useDevice(InputDevice device) {
        if (deviceId == device.getId()) return;
        release();
        deviceId = device.getId();
        synchronized (stateLock) {
            hasRightTriggerAxis = device.getMotionRange(MotionEvent.AXIS_RTRIGGER) != null
                    || device.getMotionRange(MotionEvent.AXIS_GAS) != null;
        }
    }

    boolean key(KeyEvent event) {
        if (!resumed || !forwardingEnabled || keyboardOverlayActive || event.getDeviceId() < 0 || event.getDevice() == null || event.getDevice().isVirtual()) return false;
        int key = event.getKeyCode();
        int source = event.getSource();
        boolean gameSource = (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (event.getDevice().getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!gameSource && !KeyEvent.isGamepadButton(key)) return false;
        if (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP) return false;
        useDevice(event.getDevice());
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (event.getRepeatCount() > 0) return true;
        if (hud != null) hud.key(key, down);
        if (android.util.Log.isLoggable("PocketFitInput", android.util.Log.DEBUG))
            android.util.Log.d("PocketFitInput", "button deliveryMs=" + (SystemClock.uptimeMillis() - event.getEventTime())
                    + " key=" + key + " down=" + down + " eventMs=" + event.getEventTime()
                    + " appNs=" + System.nanoTime());
        if (isMouseMode() && handleUiActionKey(key, down)) return true;
        if ((key == KeyEvent.KEYCODE_BUTTON_START || key == KeyEvent.KEYCODE_BUTTON_SELECT)
                && shouldHandleModeButtons(key, down) && handleModeButtons(key, down)) return true;
        if (!setKey(key, down)) return false;
        publish();
        return true;
    }

    private boolean isRtActiveLocked() {
        return rtDigitalActive || digitalRight || rightTrigger >= TRIGGER_ON_THRESHOLD;
    }

    private Layer activeLayerLocked() {
        if (ltLayerPressedAtNs != 0) return Layer.LT;
        return isRtActiveLocked() ? Layer.RT : Layer.NORMAL;
    }

    private MouseMapping.Action effectiveActionLocked(Layer layer, MouseMapping.Button button) {
        var action = mapping.get(layer, button);
        if (action == MouseMapping.NONE && !(mapping.activeProfile().isWasd() && layer.isTriggerChord(button))) {
            return mapping.get(Layer.NORMAL, button);
        }
        return action;
    }

    private boolean shouldHandleModeButtons(int keyCode, boolean down) {
        if (!isMouseMode() || !down) return true;
        if (modeButtonsHeld != 0) return true; // Keep START+SELECT mode-toggle chord working normally
        synchronized (stateLock) {
            MouseMapping.Button mapped = buttonForKeyCode(keyCode, swap);
            if (mapped == null) return true;
            Layer layer = activeLayerLocked();
            return layer == Layer.NORMAL || mapping.get(layer, mapped).kind() == MouseMapping.Kind.NONE;
        }
    }

    private boolean handleUiActionKey(int keyCode, boolean down) {
        MouseMapping.Kind matchedKind = MouseMapping.Kind.NONE;
        synchronized (stateLock) {
            MouseMapping.Button mappedButton = buttonForKeyCode(keyCode, swap);
            if (mappedButton == null || mappedButton == MouseMapping.Button.RT) return false;
            if (mappedButton == MouseMapping.Button.LT && mapping.activeProfile().isWasd()) return false;
            int idx = mappedButton.ordinal();
            if (!down) {
                if (uiActionLatched[idx]) {
                    uiActionLatched[idx] = false;
                    return true;
                }
                return false;
            }
            Layer layer = activeLayerLocked();
            MouseMapping.Action effective = effectiveActionLocked(layer, mappedButton);
            if (isUiAction(effective.kind())) {
                matchedKind = effective.kind();
                uiActionLatched[idx] = true;
                if (layer == Layer.LT) ltChordUsed = true;
            }
        }
        if (matchedKind == MouseMapping.Kind.NONE) return false;
        postUiAction(matchedKind);
        return true;
    }

    private static boolean isUiAction(MouseMapping.Kind kind) {
        return kind == MouseMapping.Kind.TOGGLE_KEYBOARD || kind == MouseMapping.Kind.TOGGLE_MOUSE_PROFILE
                || kind == MouseMapping.Kind.EXIT_SESSION;
    }

    private void postUiAction(MouseMapping.Kind kind) {
        Runnable request = switch (kind) {
            case TOGGLE_KEYBOARD -> keyboardToggleRequested;
            case TOGGLE_MOUSE_PROFILE -> mouseProfileToggleRequested;
            case EXIT_SESSION -> () -> {
                release();
                exitRequested.run();
            };
            default -> null;
        };
        if (request != null) handler.post(request);
    }

    private static MouseMapping.Button buttonForKeyCode(int keyCode, boolean swapped) {
        return switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A -> swapped ? MouseMapping.Button.B : MouseMapping.Button.A;
            case KeyEvent.KEYCODE_BUTTON_B -> swapped ? MouseMapping.Button.A : MouseMapping.Button.B;
            case KeyEvent.KEYCODE_BUTTON_X -> swapped ? MouseMapping.Button.Y : MouseMapping.Button.X;
            case KeyEvent.KEYCODE_BUTTON_Y -> swapped ? MouseMapping.Button.X : MouseMapping.Button.Y;
            case KeyEvent.KEYCODE_BUTTON_L1 -> MouseMapping.Button.LB;
            case KeyEvent.KEYCODE_BUTTON_R1 -> MouseMapping.Button.RB;
            case KeyEvent.KEYCODE_BUTTON_L2 -> MouseMapping.Button.LT;
            case KeyEvent.KEYCODE_BUTTON_R2 -> MouseMapping.Button.RT;
            case KeyEvent.KEYCODE_BUTTON_THUMBL -> MouseMapping.Button.L3;
            case KeyEvent.KEYCODE_BUTTON_THUMBR -> MouseMapping.Button.R3;
            case KeyEvent.KEYCODE_DPAD_UP -> MouseMapping.Button.DPAD_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN -> MouseMapping.Button.DPAD_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT -> MouseMapping.Button.DPAD_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> MouseMapping.Button.DPAD_RIGHT;
            case KeyEvent.KEYCODE_BUTTON_START -> MouseMapping.Button.START;
            case KeyEvent.KEYCODE_BUTTON_SELECT -> MouseMapping.Button.SELECT;
            default -> null;
        };
    }

    private boolean handleModeButtons(int key, boolean down) {
        boolean start = key == KeyEvent.KEYCODE_BUTTON_START;
        int button = start ? START_HELD : SELECT_HELD;
        if (modeChordConsumed) {
            boolean expired = SystemClock.elapsedRealtime() - modeChordConsumedAt > 2_500L;
            if (down || expired) {
                // Recover immediately if a previous ACTION_UP was dropped so START/SELECT/mode-toggle can never jam.
                modeChordConsumed = false;
                modeChordConsumedAt = 0;
                modeButtonsHeld = 0;
            } else {
                modeButtonsHeld &= ~button;
                if (modeButtonsHeld == 0) {
                    modeChordConsumed = false;
                    modeChordConsumedAt = 0;
                }
                return true;
            }
        }
        int previous = modeButtonsHeld;
        modeButtonsHeld = down ? previous | button : previous & ~button;
        if (modeButtonsHeld == MODE_BUTTONS_HELD && previous != MODE_BUTTONS_HELD) {
            cancelDeferredModeKey();
            toggle();
            // Keep the chord consumed until both physical buttons are released (or a fresh press arrives).
            modeButtonsHeld = MODE_BUTTONS_HELD;
            modeChordConsumed = true;
            modeChordConsumedAt = SystemClock.elapsedRealtime();
            return true;
        }
        int graceMs = modeChordGraceMs;
        if (graceMs > 0) {
            if (down && previous == 0) {
                if (tapReleaseKey == key) {
                    handler.removeCallbacks(releaseDeferredTap);
                    tapReleaseKey = 0;
                    setKey(key, false);
                    publish();
                }
                deferredModeKey = key;
                handler.removeCallbacks(commitDeferredModeKey);
                handler.postDelayed(commitDeferredModeKey, graceMs);
                return true;
            }
            if (!down && deferredModeKey == key) {
                cancelDeferredModeKey();
                sendDeferredModeTap(key);
                return true;
            }
        }
        return false;
    }

    private final Runnable commitDeferredModeKey = () -> {
        int key = deferredModeKey;
        deferredModeKey = 0;
        if (key == 0 || !forwardingEnabled || keyboardOverlayActive || modeButtonsHeld == MODE_BUTTONS_HELD) return;
        if (setKey(key, true)) publish();
    };

    private final Runnable releaseDeferredTap = () -> {
        int key = tapReleaseKey;
        tapReleaseKey = 0;
        if (key != 0 && setKey(key, false)) publish();
    };

    private void sendDeferredModeTap(int key) {
        if (tapReleaseKey != 0 && tapReleaseKey != key) {
            handler.removeCallbacks(releaseDeferredTap);
            int prev = tapReleaseKey;
            tapReleaseKey = 0;
            if (setKey(prev, false)) publish();
        }
        handler.removeCallbacks(releaseDeferredTap);
        if (setKey(key, true)) publish();
        tapReleaseKey = key;
        handler.postDelayed(releaseDeferredTap, DEFERRED_TAP_RELEASE_MS);
    }

    private void cancelDeferredModeKey() {
        deferredModeKey = 0;
        handler.removeCallbacks(commitDeferredModeKey);
    }

    private void cancelDeferredTap() {
        tapReleaseKey = 0;
        handler.removeCallbacks(releaseDeferredTap);
    }

    private boolean setKey(int key, boolean down) {
        synchronized (stateLock) {
            int button = switch (key) {
                case KeyEvent.KEYCODE_BUTTON_A -> swap ? 1 : 0;
                case KeyEvent.KEYCODE_BUTTON_B -> swap ? 0 : 1;
                case KeyEvent.KEYCODE_BUTTON_X -> swap ? 3 : 2;
                case KeyEvent.KEYCODE_BUTTON_Y -> swap ? 2 : 3;
                case KeyEvent.KEYCODE_BUTTON_L1 -> 4;
                case KeyEvent.KEYCODE_BUTTON_R1 -> 5;
                case KeyEvent.KEYCODE_BUTTON_SELECT -> 6;
                case KeyEvent.KEYCODE_BUTTON_START -> 7;
                case KeyEvent.KEYCODE_BUTTON_THUMBL -> 8;
                case KeyEvent.KEYCODE_BUTTON_THUMBR -> 9;
                default -> -1;
            };
            int direction = switch (key) {
                case KeyEvent.KEYCODE_DPAD_UP -> 1;
                case KeyEvent.KEYCODE_DPAD_RIGHT -> 2;
                case KeyEvent.KEYCODE_DPAD_DOWN -> 4;
                case KeyEvent.KEYCODE_DPAD_LEFT -> 8;
                default -> 0;
            };
            if (button >= 0) buttons = down ? buttons | (1 << button) : buttons & ~(1 << button);
            else if (direction != 0) dpadKeys = down ? dpadKeys | direction : dpadKeys & ~direction;
            else if (key == KeyEvent.KEYCODE_BUTTON_L2) digitalLeft = down;
            else if (key == KeyEvent.KEYCODE_BUTTON_R2) digitalRight = down;
            else return false;
            return true;
        }
    }

    private void trackLtLayerLocked(boolean wasLtActive, long nowNs) {
        if (ltDigitalActive && !wasLtActive) {
            ltTapUntilNs = 0;
            // RT wins when both triggers cross the threshold in one motion sample.
            if (!rtDigitalActive) {
                ltLayerPressedAtNs = nowNs;
                ltChordUsed = false;
            }
        } else if (!ltDigitalActive && ltLayerPressedAtNs != 0) {
            if (!ltChordUsed && mapping.get(Layer.NORMAL, MouseMapping.Button.LT) != MouseMapping.NONE
                    && nowNs - ltLayerPressedAtNs < LT_TAP_MAX_NS) {
                ltTapUntilNs = nowNs + LT_TAP_PULSE_NS;
            }
            ltLayerPressedAtNs = 0;
        }
    }

    boolean motion(MotionEvent event) {
        if (!resumed || !forwardingEnabled || keyboardOverlayActive || !event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.getDevice() == null ||
                event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        useDevice(event.getDevice());
        float ySign;
        synchronized (stateLock) {
            ySign = invertY ? -1f : 1f;
            float leftFlatX = axisFlat(event, MotionEvent.AXIS_X);
            float leftFlatY = axisFlat(event, MotionEvent.AXIS_Y);
            float rightFlatX = axisFlat(event, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX);
            float rightFlatY = axisFlat(event, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY);
            rawLeftX = rawAxis(event, MotionEvent.AXIS_X);
            rawLeftY = rawAxis(event, MotionEvent.AXIS_Y) * ySign;
            rawRightX = rawAxis(event, MotionEvent.AXIS_Z, MotionEvent.AXIS_RX);
            rawRightY = rawAxis(event, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY) * ySign;
            leftFlat = Math.max(leftFlatX, leftFlatY);
            rightFlat = Math.max(rightFlatX, rightFlatY);

            leftX = applyDeadZone(rawLeftX, leftFlatX);
            leftY = applyDeadZone(rawLeftY, leftFlatY);
            rightX = applyDeadZone(rawRightX, rightFlatX);
            rightY = applyDeadZone(rawRightY, rightFlatY);
            leftTrigger = axis(event, MotionEvent.AXIS_LTRIGGER, true, MotionEvent.AXIS_BRAKE);
            rightTrigger = axis(event, MotionEvent.AXIS_RTRIGGER, true, MotionEvent.AXIS_GAS);
            hatX = direction(event.getAxisValue(MotionEvent.AXIS_HAT_X));
            hatY = direction(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
        }
        publish();
        if (hud != null) hud.axes(rawLeftX, rawLeftY * ySign, rawRightX, rawRightY * ySign,
                leftTrigger, rightTrigger, hatX, hatY);
        return true;
    }

    private record ResolvedRange(int axis, InputDevice.MotionRange range) { }

    private static ResolvedRange resolveRange(MotionEvent event, int id, int... alternatives) {
        var range = event.getDevice().getMotionRange(id, event.getSource());
        if (range != null) return new ResolvedRange(id, range);
        for (int alternative : alternatives) {
            range = event.getDevice().getMotionRange(alternative, event.getSource());
            if (range != null) return new ResolvedRange(alternative, range);
        }
        return null;
    }

    private float rawAxis(MotionEvent event, int id, int... alternatives) {
        var resolved = resolveRange(event, id, alternatives);
        if (resolved == null) return 0f;
        float value = event.getAxisValue(resolved.axis());
        float max = value < 0 ? -resolved.range().getMin() : resolved.range().getMax();
        return clamp(value / Math.max(0.001f, max), -1f, 1f);
    }

    private float axisFlat(MotionEvent event, int id, int... alternatives) {
        var resolved = resolveRange(event, id, alternatives);
        if (resolved == null) return 0f;
        var range = resolved.range();
        float max = Math.max(Math.abs(range.getMin()), Math.abs(range.getMax()));
        return range.getFlat() / Math.max(0.001f, max);
    }

    private float applyDeadZone(float raw, float flat) {
        float zone = Math.max(deadZone, flat);
        float normalized = clamp((Math.abs(raw) - zone) / Math.max(0.001f, 1f - zone), 0f, 1f);
        return Math.copySign(normalized, raw);
    }

    private float axis(MotionEvent event, int id, boolean trigger, int... alternatives) {
        var resolved = resolveRange(event, id, alternatives);
        if (resolved == null) return 0f;
        var range = resolved.range();
        float value = event.getAxisValue(resolved.axis());
        if (trigger) return clamp((value - range.getMin()) / Math.max(0.001f, range.getRange()), 0f, 1f);
        float max = value < 0 ? -range.getMin() : range.getMax();
        float flat = range.getFlat() / Math.max(0.001f, max);
        return applyDeadZone(clamp(value / Math.max(0.001f, max), -1f, 1f), flat);
    }

    private void publish() {
        synchronized (outputLock) { publishState(); }
    }

    private void publishState() {
        boolean isMouse;
        boolean isTouch;
        byte mButtons = 0;
        int immediateWheel = 0;
        byte keyMods = 0;
        byte[] hidKeys = null;
        byte[] winKeys = null;

        byte[] gamepadSnapshot = null;
        synchronized (stateLock) {
            report[0] = (byte) buttons;
            report[1] = (byte) (buttons >> 8);
            int x = hatX == 0 ? ((dpadKeys >> 1) & 1) - ((dpadKeys >> 3) & 1) : hatX;
            int y = hatY == 0 ? ((dpadKeys >> 2) & 1) - (dpadKeys & 1) : hatY;
            report[2] = (byte) HATS[y + 1][x + 1];
            report[3] = (byte) Math.round(leftX * 127);
            report[4] = (byte) Math.round(leftY * 127);
            report[5] = (byte) Math.round(rightX * 127);
            report[6] = (byte) Math.round(rightY * 127);
            // Several controllers emit both an analog axis and a digital event for each trigger.
            report[7] = (byte) Math.round(255 * (leftTrigger > 0 ? leftTrigger : digitalLeft ? 1 : 0));
            isMouse = mouse;
            report[8] = gamepadRtValue(rightTrigger, digitalRight, hasRightTriggerAxis, binaryRt && !isMouse, rtThreshold);
            isTouch = touch;
            if (!isMouse) {
                gamepadSnapshot = report;
            } else if (!isTouch) {
                var eval = evaluateMouseStateLocked(SystemClock.elapsedRealtimeNanos());
                mButtons = eval.mouseButtons;
                immediateWheel = eval.immediateWheel;
                keyMods = eval.keyModifiers;
                hidKeys = eval.hidKeys;
                winKeys = eval.winKeys;
            }
        }
        if (gamepadSnapshot != null) transport.sendGamepad(gamepadSnapshot);
        if (isMouse && !isTouch) {
            transport.sendMouse(mButtons, 0, 0, immediateWheel);
            transport.sendKeyboard(keyMods, hidKeys, winKeys);
        }
    }

    private static byte gamepadRtValue(float analog, boolean pressed, boolean hasAxis, boolean binary, float threshold) {
        if (binary) {
            boolean active = hasAxis ? analog > threshold : pressed;
            return active ? (byte) 255 : 0;
        }
        float level = analog > 0f ? analog : (pressed ? 1f : 0f);
        return (byte) Math.round(level * 255);
    }

    void toggle() {
        synchronized (outputLock) {
            releaseInputs();
            synchronized (stateLock) { mouse = !mouse; }
        }
        modeChanged.run();
    }

    boolean isMouseMode() {
        synchronized (stateLock) { return mouse; }
    }

    void touchActive(boolean active) {
        boolean shouldRelease;
        synchronized (stateLock) {
            if (touch == active) return;
            touch = active;
            shouldRelease = mouse;
        }
        if (shouldRelease) release();
    }

    void release() {
        if (hud != null) hud.reset();
        synchronized (outputLock) { releaseInputs(); }
    }

    private void releaseInputs() {
        cancelDeferredModeKey();
        cancelDeferredTap();
        if (pendingVirtualKeyRelease != null) {
            handler.removeCallbacks(pendingVirtualKeyRelease);
            pendingVirtualKeyRelease = null;
        }
        modeButtonsHeld = 0;
        modeChordConsumed = false;
        modeChordConsumedAt = 0;
        boolean layerWasActive;
        synchronized (stateLock) {
            buttons = dpadKeys = hatX = hatY = 0;
            stickMoveX = stickMoveY = 0;
            leftX = leftY = rightX = rightY = leftTrigger = rightTrigger = 0;
            rawLeftX = rawLeftY = rawRightX = rawRightY = 0;
            remainingX = remainingY = remainingWheel = 0;
            digitalLeft = digitalRight = ltDigitalActive = rtDigitalActive = false;
            ltLayerPressedAtNs = ltTapUntilNs = 0;
            ltChordUsed = false;
            layerWasActive = lastReportedLayer != Layer.NORMAL;
            lastReportedLayer = Layer.NORMAL;
            activeWheelDir = 0;
            nextWheelRepeatNs = 0;
            Arrays.fill(buttonPressedAtNs, 0L);
            Arrays.fill(buttonActions, null);
            Arrays.fill(uiActionLatched, false);
            System.arraycopy(HidService.NEUTRAL, 0, report, 0, report.length);
        }
        if (layerWasActive && mouseLayerChanged != null) {
            handler.post(() -> mouseLayerChanged.accept(Layer.NORMAL));
        }
        transport.releaseAll();
    }

    private static final class MouseEval {
        Layer layer;
        byte mouseButtons;
        float speedUp;
        float speedDown;
        int immediateWheel;
        byte keyModifiers;
        final byte[] hidKeys = new byte[6];
        final byte[] winKeys = new byte[6];
        int keyCount;

        void reset() {
            mouseButtons = keyModifiers = 0;
            speedUp = speedDown = 0f;
            immediateWheel = keyCount = 0;
            Arrays.fill(hidKeys, (byte) 0);
            Arrays.fill(winKeys, (byte) 0);
        }

        void pressKey(MouseMapping.Action action) {
            keyModifiers |= (byte) action.modifiers();
            addKey(action);
        }

        void addKey(MouseMapping.Action action) {
            if (action.hidUsage() == 0 || keyCount >= 6) return;
            byte hid = (byte) action.hidUsage();
            for (int i = 0; i < keyCount; i++) if (hidKeys[i] == hid) return;
            hidKeys[keyCount] = hid;
            winKeys[keyCount] = (byte) action.windowsVk();
            keyCount++;
        }
    }

    private MouseEval evaluateMouseStateLocked(long nowNs) {
        var eval = mouseEval;
        eval.reset();
        float ltAnalog = triggerAmount(leftTrigger, digitalLeft);
        float rtAnalog = triggerAmount(rightTrigger, digitalRight);
        boolean wasd = mapping.activeProfile().isWasd();
        boolean wasLtActive = ltDigitalActive;
        ltDigitalActive = updateTriggerHysteresis(ltDigitalActive, leftTrigger, digitalLeft);
        rtDigitalActive = updateTriggerHysteresis(rtDigitalActive, rightTrigger, digitalRight);
        if (wasd) trackLtLayerLocked(wasLtActive, nowNs);
        Layer layer = activeLayerLocked();
        if (layer != lastReportedLayer) {
            lastReportedLayer = layer;
            if (mouseLayerChanged != null) handler.post(() -> mouseLayerChanged.accept(layer));
        }
        eval.layer = layer;
        if (layer != Layer.LT && mapping.get(Layer.NORMAL, MouseMapping.Button.RT).kind() == MouseMapping.Kind.MOUSE_SPEED_UP) {
            eval.speedUp = rtAnalog;
        }
        if (wasd && nowNs < ltTapUntilNs) {
            eval.pressKey(mapping.get(Layer.NORMAL, MouseMapping.Button.LT));
        }

        int wheelDir = 0;
        for (MouseMapping.Button button : MOUSE_BUTTONS) {
            if (layer == Layer.LT && button == MouseMapping.Button.LT) continue;
            boolean triggerChord = wasd && layer.isTriggerChord(button);
            boolean pressed = (button != MouseMapping.Button.RT || triggerChord) && isButtonPressedLocked(button);
            int idx = button.ordinal();
            if (pressed) {
                if (buttonPressedAtNs[idx] == 0L) {
                    buttonPressedAtNs[idx] = nowNs;
                    buttonActions[idx] = effectiveActionLocked(layer, button);
                    if (layer == Layer.LT) ltChordUsed = true;
                    if (triggerChord && isUiAction(buttonActions[idx].kind())) postUiAction(buttonActions[idx].kind());
                }
            } else {
                buttonPressedAtNs[idx] = 0L;
                buttonActions[idx] = null;
            }
            long heldNs = pressed ? Math.max(0L, nowNs - buttonPressedAtNs[idx]) : 0L;
            float analog = button == MouseMapping.Button.LT ? ltAnalog
                    : (pressed ? 1f : 0f);
            MouseMapping.Action action = pressed ? buttonActions[idx]
                    : button == MouseMapping.Button.RT ? MouseMapping.NONE : mapping.get(Layer.NORMAL, button);
            switch (action.kind()) {
                case NONE -> { }
                case MOUSE_BUTTON -> { if (pressed) eval.mouseButtons |= (byte) action.value(); }
                case MOUSE_SPEED_UP -> { if (analog > eval.speedUp) eval.speedUp = analog; }
                case MOUSE_SPEED_DOWN -> { if (analog > eval.speedDown) eval.speedDown = analog; }
                case MOUSE_WHEEL -> { if (pressed) wheelDir += action.value(); }
                case KEY -> { if (pressed) eval.pressKey(action); }
                case KEY_TAP_HOLD_MOD -> {
                    if (pressed) {
                        eval.keyModifiers |= (byte) action.modifiers();
                        if (heldNs < TAP_HOLD_KEY_RELEASE_NS) eval.addKey(action);
                    }
                }
                case KEY_HOLD_MOD -> {
                    if (pressed && heldNs >= HOLD_MOD_DELAY_NS) {
                        eval.keyModifiers |= (byte) action.modifiers();
                    }
                }
                case TOGGLE_KEYBOARD, EXIT_SESSION, TOGGLE_MOUSE_PROFILE -> { }
            }
        }

        if (wasd) {
            stickMoveX = stickMoveDirection(leftX, stickMoveX);
            // Use the physical up/down direction for movement keys.
            stickMoveY = stickMoveDirection(invertY ? -leftY : leftY, stickMoveY);
            if (stickMoveX != 0) eval.addKey(MouseMapping.byId(stickMoveX < 0 ? "key:0:A" : "key:0:D"));
            if (stickMoveY != 0) eval.addKey(MouseMapping.byId(stickMoveY < 0 ? "key:0:W" : "key:0:S"));
        } else {
            stickMoveX = stickMoveY = 0;
        }

        int clampedWheelDir = Integer.compare(wheelDir, 0);
        if (clampedWheelDir == 0) {
            activeWheelDir = 0;
            nextWheelRepeatNs = 0;
        } else if (clampedWheelDir != activeWheelDir) {
            activeWheelDir = clampedWheelDir;
            eval.immediateWheel = clampedWheelDir;
            nextWheelRepeatNs = nowNs + WHEEL_REPEAT_INITIAL_NS;
        } else if (nowNs >= nextWheelRepeatNs) {
            eval.immediateWheel = clampedWheelDir;
            nextWheelRepeatNs = nowNs + WHEEL_REPEAT_STEP_NS;
        }
        return eval;
    }

    private boolean isButtonPressedLocked(MouseMapping.Button button) {
        return switch (button) {
            case A -> (buttons & (1 << 0)) != 0;
            case B -> (buttons & (1 << 1)) != 0;
            case X -> (buttons & (1 << 2)) != 0;
            case Y -> (buttons & (1 << 3)) != 0;
            case LB -> (buttons & (1 << 4)) != 0;
            case RB -> (buttons & (1 << 5)) != 0;
            case SELECT -> (buttons & (1 << 6)) != 0;
            case START -> (buttons & (1 << 7)) != 0;
            case L3 -> (buttons & (1 << 8)) != 0;
            case R3 -> (buttons & (1 << 9)) != 0;
            case LT -> ltDigitalActive;
            case RT -> rtDigitalActive;
            case DPAD_UP -> hatY < 0 || (dpadKeys & 1) != 0;
            case DPAD_RIGHT -> hatX > 0 || (dpadKeys & 2) != 0;
            case DPAD_DOWN -> hatY > 0 || (dpadKeys & 4) != 0;
            case DPAD_LEFT -> hatX < 0 || (dpadKeys & 8) != 0;
        };
    }

    private static boolean updateTriggerHysteresis(boolean active, float analog, boolean digital) {
        if (digital) return true;
        return active ? analog >= TRIGGER_OFF_THRESHOLD : analog >= TRIGGER_ON_THRESHOLD;
    }

    private static float triggerAmount(float analog, boolean digital) {
        float raw = analog > 0f ? analog : (digital ? 1f : 0f);
        if (raw <= TRIGGER_DEAD_ZONE) return 0f;
        return clamp((raw - TRIGGER_DEAD_ZONE) / (1f - TRIGGER_DEAD_ZONE), 0f, 1f);
    }

    private void runLoop() {
        long lastNs = SystemClock.elapsedRealtimeNanos();
        long nextNs = lastNs + TICK_NS;
        int ticks = 0;
        while (resumed && !Thread.currentThread().isInterrupted()) {
            long nowNs = SystemClock.elapsedRealtimeNanos();
            long waitNs = nextNs - nowNs;
            if (waitNs > 500_000L) {
                LockSupport.parkNanos(waitNs);
                continue;
            }
            if (!resumed || Thread.currentThread().isInterrupted()) break;
            nowNs = SystemClock.elapsedRealtimeNanos();
            float dtSec = clamp((nowNs - lastNs) / 1_000_000_000f, 0.001f, 0.05f);
            lastNs = nowNs;
            nextNs = nowNs + TICK_NS;

            step(nowNs, dtSec, ++ticks);
        }
    }

    private void step(long nowNs, float dtSec, int ticks) {
        synchronized (outputLock) { sendTick(nowNs, dtSec, ticks); }
    }

    private void sendTick(long nowNs, float dtSec, int ticks) {
        boolean isMouse;
        boolean isTouch;
        byte mButtons = 0;
        int dx = 0, dy = 0, wheel = 0;
        byte keyMods = 0;
        byte[] hidKeys = null;
        byte[] winKeys = null;
        boolean sendMove = false;
        String sampleText = null;

        byte[] gamepadSnapshot = null;
        synchronized (stateLock) {
            isMouse = mouse;
            isTouch = touch;
            if (forwardingEnabled && !keyboardOverlayActive && isMouse && !isTouch) {
                var eval = evaluateMouseStateLocked(nowNs);
                float frameScale = dtSec * 60f;
                MouseMapping.Profile profile = mapping.activeProfile();
                boolean wasdProfile = profile.isWasd();
                boolean rightStickScroll = wasdProfile && eval.layer == Layer.RT;
                float rx = wasdProfile ? rawRightX : rawLeftX;
                float ry = wasdProfile ? rawRightY : rawLeftY;
                float mag = (float) Math.hypot(rx, ry);
                float zone = Math.max(deadZone, wasdProfile ? rightFlat : leftFlat);
                if (!rightStickScroll && mag > zone) {
                    float norm = clamp((mag - zone) / Math.max(0.001f, 1f - zone), 0f, 1f);
                    float curved = (float) Math.pow(norm, acceleration);
                    float boost = 1f + eval.speedUp * 1.25f;
                    float slow = 1f - eval.speedDown * 0.70f;
                    float delta = curved * speed * boost * slow * frameScale;
                    remainingX += (rx / mag) * delta;
                    remainingY += (ry / mag) * delta;
                } else {
                    remainingX = 0f;
                    remainingY = 0f;
                }

                float scrollY = rawRightY;
                float rZone = Math.max(deadZone, rightFlat);
                float rMag = Math.abs(scrollY);
                boolean scrollEnabled = !wasdProfile || rightStickScroll;
                if (scrollEnabled && rMag > rZone) {
                    float rNorm = clamp((rMag - rZone) / Math.max(0.001f, 1f - rZone), 0f, 1f);
                    remainingWheel -= Math.copySign(rNorm, scrollY) * 0.7f * frameScale;
                } else {
                    remainingWheel = 0f;
                }

                dx = (int) remainingX;
                dy = (int) remainingY;
                wheel = (int) remainingWheel + eval.immediateWheel;
                remainingX -= dx;
                remainingY -= dy;
                remainingWheel -= (int) remainingWheel;
                mButtons = eval.mouseButtons;
                keyMods = eval.keyModifiers;
                hidKeys = eval.hidKeys;
                winKeys = eval.winKeys;
                sendMove = true;
            } else if (forwardingEnabled && !keyboardOverlayActive && !isMouse && (ticks & 1) == 0) {
                gamepadSnapshot = report;
            }
            if (samplingEnabled && ticks % 16 == 0) sampleText = "入力 " + Arrays.toString(report);
        }

        if (forwardingEnabled && sendMove && transport.linkReady()) {
            transport.sendMouse(mButtons, dx, dy, wheel);
            transport.sendKeyboard(keyMods, hidKeys, winKeys);
        } else if (gamepadSnapshot != null) {
            transport.sendGamepad(gamepadSnapshot);
        }

        if (sampleText != null) {
            String text = sampleText;
            handler.post(() -> { if (resumed && samplingEnabled) sample.accept(text); });
        }
    }

    private static int stickMoveDirection(float value, int previous) {
        float positiveThreshold = previous > 0 ? STICK_MOVE_OFF_THRESHOLD : STICK_MOVE_ON_THRESHOLD;
        float negativeThreshold = previous < 0 ? STICK_MOVE_OFF_THRESHOLD : STICK_MOVE_ON_THRESHOLD;
        if (value >= positiveThreshold) return 1;
        if (value <= -negativeThreshold) return -1;
        return 0;
    }

    private static int direction(float value) { return value > 0.5f ? 1 : value < -0.5f ? -1 : 0; }
    private static float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }
}
