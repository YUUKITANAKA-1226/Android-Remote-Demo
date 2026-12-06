package io.pocketfit.remote;

import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.Arrays;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

final class PadInput {
    private static final long TICK_NS = 8_000_000L; // 125 Hz smooth cursor pacing
    private static final long WHEEL_REPEAT_INITIAL_NS = 240_000_000L;
    private static final long WHEEL_REPEAT_STEP_NS = 85_000_000L;
    private static final long TAP_HOLD_KEY_RELEASE_NS = 120_000_000L; // Release Tab after 120 ms while keeping Alt held
    private static final long HOLD_MOD_DELAY_NS = 250_000_000L;       // Activate Win+Shift only on deliberate hold (>=250 ms)
    private static final byte[] EMPTY_KEYS = new byte[6];
    private static final int START_HELD = 1;
    private static final int SELECT_HELD = 2;
    private static final int MODE_BUTTONS_HELD = START_HELD | SELECT_HELD;
    private static final long MODE_HOLD_MS = 550;
    private static final long EXIT_HOLD_MS = 700;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object stateLock = new Object();
    private final Consumer<String> modeChanged;
    private final Runnable exitRequested;
    private final Consumer<String> sample;
    private final byte[] report = HidService.NEUTRAL.clone();
    private final MouseMapping mapping;

    private int buttons, dpadKeys, deviceId = -1;
    private int modeButtonsHeld;
    private int hatX, hatY;
    private float leftX, leftY, rightX, rightY, leftTrigger, rightTrigger;
    private float rawLeftX, rawLeftY, rawRightY, leftFlat, rightFlat;
    private float deadZone, speed, acceleration;
    private float remainingX, remainingY, remainingWheel;
    private boolean mouse = true, touch, modeChordConsumed, pendingExitKey, invertY, swap, digitalLeft, digitalRight;
    private long modeChordConsumedAt;
    private boolean ltDigitalActive, rtDigitalActive;
    private int activeWheelDir;
    private long nextWheelRepeatNs;
    private final long[] buttonPressedAtNs = new long[MouseMapping.Button.values().length];
    private volatile boolean resumed, samplingEnabled = true, playbackActive, forwardingEnabled, keyboardOverlayActive;
    private Runnable keyboardToggleRequested;
    private Runnable pendingVirtualKeyRelease;
    private boolean rfcommMode;
    private RfcommClient rfcommClient;
    private StreamClient streamClient;
    private boolean preferStreamInput;
    private final byte[] lastRfcommReport = HidService.NEUTRAL.clone();
    private long lastRfcommSend;
    private byte lastRfcommButtons;
    private byte lastSentKeyMods;
    private final byte[] lastSentHidKeys = new byte[6];
    private final byte[] lastSentWinKeys = new byte[6];
    private Thread ticker;
    private Runnable pendingTapRelease;

    PadInput(SharedPreferences settings, Consumer<String> modeChanged, Runnable exitRequested, Consumer<String> sample) {
        this.modeChanged = modeChanged;
        this.exitRequested = exitRequested;
        this.sample = sample;
        this.mapping = new MouseMapping(settings);
        configure(settings);
    }

    void configure(SharedPreferences settings) {
        release();
        synchronized (stateLock) {
            deadZone = settings.getInt("dead", 15) / 100f;
            speed = settings.getInt("speed", 14);
            acceleration = settings.getInt("accel", 20) / 10f;
            invertY = settings.getBoolean("invert", false);
            swap = settings.getBoolean("swap", false);
            mapping.reload(settings);
        }
    }

    void setPlaybackActive(boolean active) {
        playbackActive = active;
        samplingEnabled = !active;
        if (!active) {
            handler.removeCallbacks(exitLongPress);
            pendingExitKey = false;
        }
    }

    void setForwardingEnabled(boolean enabled) {
        if (forwardingEnabled == enabled) return;
        forwardingEnabled = enabled;
        if (!enabled) release();
    }

    void setKeyboardToggleListener(Runnable listener) {
        keyboardToggleRequested = listener;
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
            sendKeyboard((byte) 0, EMPTY_KEYS, EMPTY_KEYS);
        }
        byte[] hid = new byte[6];
        byte[] win = new byte[6];
        hid[0] = hidUsage;
        win[0] = windowsVk;
        sendKeyboard(modifiers, hid, win);
        Runnable releaseTask = () -> {
            pendingVirtualKeyRelease = null;
            sendKeyboard((byte) 0, EMPTY_KEYS, EMPTY_KEYS);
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
        synchronized (stateLock) {
            if (enabled == rfcommMode) return;
        }
        release();
        synchronized (stateLock) {
            rfcommMode = enabled;
        }
    }

    void setRfcommClient(RfcommClient client) {
        boolean hadClient;
        synchronized (stateLock) { hadClient = rfcommClient != null; }
        if (hadClient) release();
        synchronized (stateLock) {
            rfcommClient = client;
            lastRfcommSend = 0;
            lastRfcommButtons = 0;
            lastSentKeyMods = 0;
            Arrays.fill(lastSentHidKeys, (byte) 0);
            Arrays.fill(lastSentWinKeys, (byte) 0);
        }
    }

    void setStreamClient(StreamClient client, boolean prefer) {
        boolean hadClient;
        synchronized (stateLock) { hadClient = streamClient != null; }
        if (hadClient) release();
        synchronized (stateLock) {
            streamClient = client;
            preferStreamInput = prefer;
            lastRfcommSend = 0;
            lastRfcommButtons = 0;
            lastSentKeyMods = 0;
            Arrays.fill(lastSentHidKeys, (byte) 0);
            Arrays.fill(lastSentWinKeys, (byte) 0);
        }
    }

    private StreamClient activeStreamLocked() {
        if (streamClient == null || !streamClient.ready()) return null;
        if (preferStreamInput) return streamClient;
        boolean btReady = rfcommMode
                ? (rfcommClient != null && rfcommClient.ready())
                : (HidService.current != null && HidService.current.connected());
        return btReady ? null : streamClient;
    }

    private void useDevice(int id) {
        if (deviceId != id) { release(); deviceId = id; }
    }

    boolean key(KeyEvent event) {
        if (!resumed || !forwardingEnabled || keyboardOverlayActive || event.getDeviceId() < 0 || event.getDevice() == null || event.getDevice().isVirtual()) return false;
        int key = event.getKeyCode();
        int source = event.getSource();
        boolean gameSource = (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (event.getDevice().getSources() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!gameSource && !KeyEvent.isGamepadButton(key)) return false;
        if (event.getAction() != KeyEvent.ACTION_DOWN && event.getAction() != KeyEvent.ACTION_UP) return false;
        useDevice(event.getDeviceId());
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (event.getRepeatCount() > 0) return true;
        if (isMouseMode() && handleToggleKeyboardKey(key, down)) return true;
        if ((key == KeyEvent.KEYCODE_BUTTON_START || key == KeyEvent.KEYCODE_BUTTON_SELECT)
                && handleModeButtons(key, down)) return true;
        if (!setKey(key, down)) return false;
        publish();
        return true;
    }

    private boolean handleToggleKeyboardKey(int keyCode, boolean down) {
        MouseMapping.Button mappedButton = buttonForKeyCode(keyCode);
        if (mappedButton == null) return false;
        boolean isToggle;
        synchronized (stateLock) {
            isToggle = mapping.get(mappedButton).kind() == MouseMapping.Kind.TOGGLE_KEYBOARD;
        }
        if (!isToggle) return false;
        if (down && keyboardToggleRequested != null) {
            handler.post(keyboardToggleRequested);
        }
        return true;
    }

    private static MouseMapping.Button buttonForKeyCode(int keyCode) {
        return switch (keyCode) {
            case KeyEvent.KEYCODE_BUTTON_A -> MouseMapping.Button.A;
            case KeyEvent.KEYCODE_BUTTON_B -> MouseMapping.Button.B;
            case KeyEvent.KEYCODE_BUTTON_X -> MouseMapping.Button.X;
            case KeyEvent.KEYCODE_BUTTON_Y -> MouseMapping.Button.Y;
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
        if (modeButtonsHeld != previous) {
            handler.removeCallbacks(modeLongPress);
            if (modeButtonsHeld == MODE_BUTTONS_HELD) {
                handler.removeCallbacks(exitLongPress);
                handler.postDelayed(modeLongPress, MODE_HOLD_MS);
            }
        }
        if (start && playbackActive && isMouseMode()) {
            if (down) {
                cancelPendingTap();
                pendingExitKey = true;
                handler.removeCallbacks(exitLongPress);
                if (modeButtonsHeld == START_HELD) handler.postDelayed(exitLongPress, EXIT_HOLD_MS);
            } else if (pendingExitKey) {
                handler.removeCallbacks(exitLongPress);
                pendingExitKey = false;
                tapKey(key);
            }
            return true;
        }
        return false;
    }

    private void tapKey(int key) {
        setKey(key, true);
        publish();
        Runnable releaseTap = () -> {
            pendingTapRelease = null;
            if (setKey(key, false)) publish();
        };
        pendingTapRelease = releaseTap;
        handler.postDelayed(releaseTap, 45);
    }

    private void cancelPendingTap() {
        if (pendingTapRelease != null) {
            handler.removeCallbacks(pendingTapRelease);
            pendingTapRelease = null;
        }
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

    boolean motion(MotionEvent event) {
        if (!resumed || !forwardingEnabled || keyboardOverlayActive || !event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.getDevice() == null ||
                event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        useDevice(event.getDeviceId());
        synchronized (stateLock) {
            float ySign = invertY ? -1f : 1f;
            rawLeftX = rawAxis(event, MotionEvent.AXIS_X);
            rawLeftY = rawAxis(event, MotionEvent.AXIS_Y) * ySign;
            rawRightY = rawAxis(event, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY) * ySign;
            leftFlat = Math.max(axisFlat(event, MotionEvent.AXIS_X), axisFlat(event, MotionEvent.AXIS_Y));
            rightFlat = axisFlat(event, MotionEvent.AXIS_RZ, MotionEvent.AXIS_RY);

            leftX = applyDeadZone(rawLeftX, axisFlat(event, MotionEvent.AXIS_X));
            leftY = applyDeadZone(rawLeftY, axisFlat(event, MotionEvent.AXIS_Y));
            rightX = axis(event, MotionEvent.AXIS_Z, false, MotionEvent.AXIS_RX);
            rightY = applyDeadZone(rawRightY, rightFlat);
            leftTrigger = axis(event, MotionEvent.AXIS_LTRIGGER, true, MotionEvent.AXIS_BRAKE);
            rightTrigger = axis(event, MotionEvent.AXIS_RTRIGGER, true, MotionEvent.AXIS_GAS);
            hatX = direction(event.getAxisValue(MotionEvent.AXIS_HAT_X));
            hatY = direction(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
        }
        publish();
        return true;
    }

    private InputDevice.MotionRange findRange(MotionEvent event, int id, int... alternatives) {
        var range = event.getDevice().getMotionRange(id, event.getSource());
        for (int alternative : alternatives) {
            if (range != null) break;
            range = event.getDevice().getMotionRange(alternative, event.getSource());
        }
        return range;
    }

    private float rawAxis(MotionEvent event, int id, int... alternatives) {
        var range = event.getDevice().getMotionRange(id, event.getSource());
        int chosen = id;
        for (int alternative : alternatives) {
            if (range != null) break;
            chosen = alternative;
            range = event.getDevice().getMotionRange(chosen, event.getSource());
        }
        if (range == null) return 0f;
        float value = event.getAxisValue(chosen);
        float max = value < 0 ? -range.getMin() : range.getMax();
        return clamp(value / Math.max(0.001f, max), -1f, 1f);
    }

    private float axisFlat(MotionEvent event, int id, int... alternatives) {
        var range = findRange(event, id, alternatives);
        if (range == null) return 0f;
        float max = Math.max(Math.abs(range.getMin()), Math.abs(range.getMax()));
        return range.getFlat() / Math.max(0.001f, max);
    }

    private float applyDeadZone(float raw, float flat) {
        float zone = Math.max(deadZone, flat);
        float normalized = clamp((Math.abs(raw) - zone) / Math.max(0.001f, 1f - zone), 0f, 1f);
        return Math.copySign(normalized, raw);
    }

    private float axis(MotionEvent event, int id, boolean trigger, int... alternatives) {
        var range = event.getDevice().getMotionRange(id, event.getSource());
        int chosen = id;
        for (int alternative : alternatives) {
            if (range != null) break;
            chosen = alternative;
            range = event.getDevice().getMotionRange(chosen, event.getSource());
        }
        if (range == null) return 0f;
        float value = event.getAxisValue(chosen);
        if (trigger) return clamp((value - range.getMin()) / Math.max(0.001f, range.getRange()), 0f, 1f);
        float max = value < 0 ? -range.getMin() : range.getMax();
        float flat = range.getFlat() / Math.max(0.001f, max);
        return applyDeadZone(clamp(value / Math.max(0.001f, max), -1f, 1f), flat);
    }

    private void publish() {
        boolean isMouse;
        boolean isTouch;
        byte mButtons = 0;
        int immediateWheel = 0;
        byte keyMods = 0;
        byte[] hidKeys = null;
        byte[] winKeys = null;

        synchronized (stateLock) {
            report[0] = (byte) buttons;
            report[1] = (byte) (buttons >> 8);
            int x = hatX == 0 ? ((dpadKeys >> 1) & 1) - ((dpadKeys >> 3) & 1) : hatX;
            int y = hatY == 0 ? ((dpadKeys >> 2) & 1) - (dpadKeys & 1) : hatY;
            int[][] hats = {{7, 0, 1}, {6, 8, 2}, {5, 4, 3}};
            report[2] = (byte) hats[y + 1][x + 1];
            report[3] = (byte) Math.round(leftX * 127);
            report[4] = (byte) Math.round(leftY * 127);
            report[5] = (byte) Math.round(rightX * 127);
            report[6] = (byte) Math.round(rightY * 127);
            // Several controllers emit both an analog axis and a digital event for each trigger.
            report[7] = (byte) Math.round(255 * (leftTrigger > 0 ? leftTrigger : digitalLeft ? 1 : 0));
            report[8] = (byte) Math.round(255 * (rightTrigger > 0 ? rightTrigger : digitalRight ? 1 : 0));
            isMouse = mouse;
            isTouch = touch;
            if (isMouse && !isTouch) {
                var eval = evaluateMouseStateLocked(SystemClock.elapsedRealtimeNanos());
                mButtons = eval.mouseButtons;
                immediateWheel = eval.immediateWheel;
                keyMods = eval.keyModifiers;
                hidKeys = eval.hidKeys;
                winKeys = eval.winKeys;
            }
        }
        if (!isMouse) sendGamepad();
        if (isMouse && !isTouch) {
            sendMouse(mButtons, 0, 0, immediateWheel);
            sendKeyboard(keyMods, hidKeys, winKeys);
        }
    }

    void toggle() {
        release();
        boolean nowMouse;
        synchronized (stateLock) {
            mouse = !mouse;
            nowMouse = mouse;
        }
        modeChanged.accept(nowMouse ? "マウス" : "ゲームパッド");
    }

    boolean isMouseMode() {
        synchronized (stateLock) { return mouse; }
    }

    private final Runnable modeLongPress = () -> {
        if (modeButtonsHeld != MODE_BUTTONS_HELD) return;
        toggle();
        // Keep the chord consumed until both physical buttons are released (or a fresh press arrives).
        modeButtonsHeld = MODE_BUTTONS_HELD;
        modeChordConsumed = true;
        modeChordConsumedAt = SystemClock.elapsedRealtime();
    };

    private final Runnable exitLongPress = this::onExitLongPress;

    private void onExitLongPress() {
        release();
        exitRequested.run();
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
        handler.removeCallbacks(modeLongPress);
        handler.removeCallbacks(exitLongPress);
        cancelPendingTap();
        if (pendingVirtualKeyRelease != null) {
            handler.removeCallbacks(pendingVirtualKeyRelease);
            pendingVirtualKeyRelease = null;
        }
        modeButtonsHeld = 0;
        modeChordConsumed = false;
        modeChordConsumedAt = 0;
        pendingExitKey = false;
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (stateLock) {
            buttons = dpadKeys = hatX = hatY = 0;
            leftX = leftY = rightX = rightY = leftTrigger = rightTrigger = 0;
            rawLeftX = rawLeftY = rawRightY = 0;
            remainingX = remainingY = remainingWheel = 0;
            digitalLeft = digitalRight = ltDigitalActive = rtDigitalActive = false;
            activeWheelDir = 0;
            nextWheelRepeatNs = 0;
            Arrays.fill(buttonPressedAtNs, 0L);
            System.arraycopy(HidService.NEUTRAL, 0, report, 0, report.length);
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
            lastRfcommSend = 0;
            lastRfcommButtons = 0;
            lastSentKeyMods = 0;
            Arrays.fill(lastSentHidKeys, (byte) 0);
            Arrays.fill(lastSentWinKeys, (byte) 0);
        }
        if (stream != null) {
            stream.gamepad(HidService.NEUTRAL);
            stream.relativePointer(0, 0, 0, 0);
            stream.keyboard((byte) 0, EMPTY_KEYS);
        }
        if (useRfcomm) {
            if (client != null) {
                client.gamepad(HidService.NEUTRAL);
                client.relativePointer(0, 0, 0, 0);
                client.keyboard((byte) 0, EMPTY_KEYS);
            }
        } else if (HidService.current != null) HidService.current.release();
    }

    private static final class MouseEval {
        byte mouseButtons;
        float speedUp;
        float speedDown;
        int immediateWheel;
        byte keyModifiers;
        final byte[] hidKeys = new byte[6];
        final byte[] winKeys = new byte[6];
    }

    private MouseEval evaluateMouseStateLocked(long nowNs) {
        var eval = new MouseEval();
        float ltAnalog = triggerAmount(leftTrigger, digitalLeft);
        float rtAnalog = triggerAmount(rightTrigger, digitalRight);
        ltDigitalActive = updateTriggerHysteresis(ltDigitalActive, leftTrigger, digitalLeft);
        rtDigitalActive = updateTriggerHysteresis(rtDigitalActive, rightTrigger, digitalRight);

        int wheelDir = 0;
        int keyCount = 0;
        for (MouseMapping.Button button : MouseMapping.Button.values()) {
            boolean pressed = isButtonPressedLocked(button);
            int idx = button.ordinal();
            if (pressed) {
                if (buttonPressedAtNs[idx] == 0L) buttonPressedAtNs[idx] = nowNs;
            } else {
                buttonPressedAtNs[idx] = 0L;
            }
            long heldNs = pressed ? Math.max(0L, nowNs - buttonPressedAtNs[idx]) : 0L;
            float analog = button == MouseMapping.Button.LT ? ltAnalog
                    : button == MouseMapping.Button.RT ? rtAnalog
                    : (pressed ? 1f : 0f);
            MouseMapping.Action action = mapping.get(button);
            switch (action.kind()) {
                case NONE -> { }
                case MOUSE_BUTTON -> { if (pressed) eval.mouseButtons |= (byte) action.value(); }
                case MOUSE_SPEED_UP -> { if (analog > eval.speedUp) eval.speedUp = analog; }
                case MOUSE_SPEED_DOWN -> { if (analog > eval.speedDown) eval.speedDown = analog; }
                case MOUSE_WHEEL -> { if (pressed) wheelDir += action.value(); }
                case KEY -> {
                    if (pressed) {
                        eval.keyModifiers |= (byte) action.modifiers();
                        if (action.hidUsage() != 0 && keyCount < 6 && !containsByte(eval.hidKeys, keyCount, (byte) action.hidUsage())) {
                            eval.hidKeys[keyCount] = (byte) action.hidUsage();
                            eval.winKeys[keyCount] = (byte) action.windowsVk();
                            keyCount++;
                        }
                    }
                }
                case KEY_TAP_HOLD_MOD -> {
                    if (pressed) {
                        eval.keyModifiers |= (byte) action.modifiers();
                        if (heldNs < TAP_HOLD_KEY_RELEASE_NS && action.hidUsage() != 0 && keyCount < 6
                                && !containsByte(eval.hidKeys, keyCount, (byte) action.hidUsage())) {
                            eval.hidKeys[keyCount] = (byte) action.hidUsage();
                            eval.winKeys[keyCount] = (byte) action.windowsVk();
                            keyCount++;
                        }
                    }
                }
                case KEY_HOLD_MOD -> {
                    if (pressed && heldNs >= HOLD_MOD_DELAY_NS) {
                        eval.keyModifiers |= (byte) action.modifiers();
                    }
                }
                case TOGGLE_KEYBOARD -> { }
            }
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
        return active ? analog >= 0.25f : analog >= 0.45f;
    }

    private static boolean containsByte(byte[] array, int count, byte value) {
        for (int i = 0; i < count; i++) if (array[i] == value) return true;
        return false;
    }

    private static float triggerAmount(float analog, boolean digital) {
        float raw = analog > 0f ? analog : (digital ? 1f : 0f);
        if (raw <= 0.08f) return 0f;
        return clamp((raw - 0.08f) / 0.92f, 0f, 1f);
    }

    private void sendGamepad() {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        byte[] snapshot;
        synchronized (stateLock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
            snapshot = report.clone();
        }
        if (stream == null) {
            if (!useRfcomm) {
                if (HidService.current != null) HidService.current.gamepad(snapshot);
                return;
            }
            if (client == null || !client.ready()) return;
        }
        long now = SystemClock.elapsedRealtime();
        synchronized (stateLock) {
            if (now - lastRfcommSend < 200 && Arrays.equals(snapshot, lastRfcommReport)) return;
            lastRfcommSend = now;
            System.arraycopy(snapshot, 0, lastRfcommReport, 0, snapshot.length);
        }
        if (stream != null) stream.gamepad(snapshot);
        else client.gamepad(snapshot);
    }

    private void sendMouse(byte buttons, int x, int y, int wheel) {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (stateLock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream == null) {
            if (!useRfcomm) {
                if (HidService.current != null) HidService.current.mouse(buttons, x, y, wheel);
                return;
            }
            if (client == null || !client.ready()) return;
        }
        synchronized (stateLock) {
            if (buttons == lastRfcommButtons && x == 0 && y == 0 && wheel == 0) return;
            lastRfcommButtons = buttons;
        }
        if (stream != null) stream.relativePointer(buttons, x, y, wheel);
        else client.relativePointer(buttons, x, y, wheel);
    }

    private void sendKeyboard(byte modifiers, byte[] hidKeys, byte[] winKeys) {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        boolean changed;
        synchronized (stateLock) {
            changed = modifiers != lastSentKeyMods
                    || !Arrays.equals(hidKeys, lastSentHidKeys)
                    || !Arrays.equals(winKeys, lastSentWinKeys);
            if (!changed) return;
            lastSentKeyMods = modifiers;
            System.arraycopy(hidKeys, 0, lastSentHidKeys, 0, 6);
            System.arraycopy(winKeys, 0, lastSentWinKeys, 0, 6);
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream != null) {
            stream.keyboard(modifiers, winKeys);
        } else if (useRfcomm) {
            if (client != null && client.ready()) client.keyboard(modifiers, winKeys);
        } else if (HidService.current != null) {
            HidService.current.keyboard(modifiers, hidKeys);
        }
    }

    private boolean linkReady() {
        boolean useRfcomm;
        RfcommClient client;
        StreamClient stream;
        synchronized (stateLock) {
            useRfcomm = rfcommMode;
            client = rfcommClient;
            stream = activeStreamLocked();
        }
        if (stream != null) return true;
        if (useRfcomm) return client != null && client.ready();
        return HidService.current != null && HidService.current.connected();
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
        boolean isMouse;
        boolean isTouch;
        byte mButtons = 0;
        int dx = 0, dy = 0, wheel = 0;
        byte keyMods = 0;
        byte[] hidKeys = null;
        byte[] winKeys = null;
        boolean sendMove = false;
        String sampleText = null;

        synchronized (stateLock) {
            isMouse = mouse;
            isTouch = touch;
            if (forwardingEnabled && !keyboardOverlayActive && isMouse && !isTouch) {
                var eval = evaluateMouseStateLocked(nowNs);
                float frameScale = dtSec * 60f;
                float rx = rawLeftX, ry = rawLeftY;
                float mag = (float) Math.hypot(rx, ry);
                float zone = Math.max(deadZone, leftFlat);
                if (mag > zone) {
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

                float rZone = Math.max(deadZone, rightFlat);
                float rMag = Math.abs(rawRightY);
                if (rMag > rZone) {
                    float rNorm = clamp((rMag - rZone) / Math.max(0.001f, 1f - rZone), 0f, 1f);
                    remainingWheel -= Math.copySign(rNorm, rawRightY) * 0.7f * frameScale;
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
            }
            if (samplingEnabled && ticks % 16 == 0) sampleText = "入力 " + Arrays.toString(report);
        }

        if (forwardingEnabled && sendMove && linkReady()) {
            sendMouse(mButtons, dx, dy, wheel);
            sendKeyboard(keyMods, hidKeys, winKeys);
        } else if (forwardingEnabled && !keyboardOverlayActive && !isMouse && (ticks & 1) == 0) {
            sendGamepad();
        }

        if (sampleText != null) {
            String text = sampleText;
            handler.post(() -> { if (resumed && samplingEnabled) sample.accept(text); });
        }
    }

    private static int direction(float value) { return value > 0.5f ? 1 : value < -0.5f ? -1 : 0; }
    private static float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }
}
