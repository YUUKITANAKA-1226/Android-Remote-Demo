package io.pocketfit.remote;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class MouseMapping {
    static final int MOD_CTRL = 1, MOD_SHIFT = 2, MOD_ALT = 4, MOD_WIN = 8;

    private static final String PREF_PROFILE_WASD = "mouse_profile_wasd";
    private static final String PREF_WASD_PRESET_1 = "mouse_wasd_preset_2";

    enum Layer {
        NORMAL("通常ボタン", "", ""),
        RT("RT 長押し", "RT + ", "rt_"),
        LT("LT 長押し", "LT + ", "lt_");

        final String label;
        final String buttonPrefix;
        final String prefPrefix;

        Layer(String label, String buttonPrefix, String prefPrefix) {
            this.label = label;
            this.buttonPrefix = buttonPrefix;
            this.prefPrefix = prefPrefix;
        }

        boolean supports(Profile profile) { return this != LT || profile.isWasd(); }

        boolean includes(Button button) {
            return (this != RT || button != Button.RT) && (this != LT || button != Button.LT);
        }

        boolean isTriggerChord(Button button) {
            return (this == RT && button == Button.LT) || (this == LT && button == Button.RT);
        }
    }

    enum Profile {
        ARROWS("十字", "map_"),
        // Keep each preset's existing preference keys after reordering them.
        WASD_1("WASD 1", "map_wasd2_"),
        WASD_2("WASD 2", "map_wasd_");

        final String label;
        final String shortLabel;
        final String toastLabel;
        private final String prefPrefix;

        Profile(String label, String prefPrefix) {
            this.label = label;
            this.shortLabel = "マウス(" + label + ")";
            this.toastLabel = "マウスモード（" + label + "）";
            this.prefPrefix = prefPrefix;
        }

        boolean isWasd() { return this != ARROWS; }

        String prefKey(Layer layer, Button button) {
            return prefPrefix + layer.prefPrefix + button.name();
        }

        boolean isFixed(Layer layer, Button button) {
            return layer == Layer.NORMAL && (button == Button.RT || (isWasd() && button == Button.LT));
        }

        String defaultId(Layer layer, Button button) {
            if (this == WASD_1) return wasd1DefaultId(layer, button);
            return switch (layer) {
                case NORMAL -> defaultNormalId(button);
                case RT -> defaultRtId(button);
                case LT -> switch (button) {
                    case X -> "mouse:right";
                    case RT -> "key:" + MOD_SHIFT + ":NONE";
                    default -> "none";
                };
            };
        }

        private String wasd1DefaultId(Layer layer, Button button) {
            return switch (layer) {
                case NORMAL -> switch (button) {
                    case A -> "key:0:SPACE";
                    case B -> "key:0:R";
                    case X -> "mouse:left";
                    case Y -> "key:0:E";
                    case LB -> "mouse:right";
                    case RB -> "key:" + MOD_SHIFT + ":NONE";
                    case LT, RT, R3 -> "none";
                    case L3 -> "key:0:TAB";
                    case DPAD_UP -> "key:0:1";
                    case DPAD_DOWN -> "key:0:3";
                    case DPAD_LEFT -> "key:0:Q";
                    case DPAD_RIGHT -> "key:0:2";
                    case START -> "key:0:ESC";
                    case SELECT -> button.defaultId;
                };
                case RT -> switch (button) {
                    case A -> "key:" + MOD_CTRL + ":NONE";
                    case B -> "key:0:T";
                    case X -> "key:0:F";
                    case Y -> "key:0:Z";
                    case LT -> "key:0:Q";
                    case L3 -> "key:0:TAB";
                    case RB, START -> button.defaultRtId;
                    default -> "none";
                };
                case LT -> switch (button) {
                    case A, B, X, Y, L3 -> wasd1DefaultId(Layer.NORMAL, button);
                    case LB, RT -> "key:" + MOD_SHIFT + ":NONE";
                    case RB -> "key:0:G";
                    case DPAD_UP -> "mouse:wheel_up";
                    case DPAD_DOWN -> "mouse:wheel_down";
                    default -> "none";
                };
            };
        }

        private String defaultNormalId(Button button) {
            if (isWasd()) {
                return switch (button) {
                    case A -> "key:" + MOD_SHIFT + ":NONE";
                    case DPAD_UP -> "key:0:W";
                    case DPAD_DOWN -> "key:0:S";
                    case DPAD_LEFT -> "key:0:A";
                    case DPAD_RIGHT -> "key:0:D";
                    case LB -> "mouse:right";
                    case RB -> "mouse:left";
                    case START -> "key:0:ESC";
                    default -> button.defaultId;
                };
            }
            return button.defaultId;
        }

        private String defaultRtId(Button button) {
            if (isWasd()) {
                return switch (button) {
                    case A -> "key:0:SPACE";
                    case B -> "key:" + MOD_SHIFT + ":NONE";
                    case LT -> "key:0:Q";
                    case LB -> "key:" + MOD_CTRL + ":NONE";
                    default -> button.defaultRtId;
                };
            }
            return button.defaultRtId;
        }
    }

    enum Button {
        A("A ボタン", "mouse:left"),
        B("B ボタン", "key:0:ESC"),
        X("X ボタン", "key:0:ENTER"),
        Y("Y ボタン", "key:0:TAB"),
        LB("LB", "mouse:left"),
        RB("RB", "mouse:right", "ui:toggle_dpad"),
        LT("LT（左トリガー）", "key:" + MOD_ALT + ":TAB"),
        RT("RT（右トリガー）", "mouse:speed_up"),
        L3("L3（左スティック押込）", "ui:keyboard"),
        R3("R3（右スティック押込）", "key:" + (MOD_WIN | MOD_SHIFT) + ":HOLD"),
        DPAD_UP("十字キー 上", "key:0:UP"),
        DPAD_DOWN("十字キー 下", "key:0:DOWN"),
        DPAD_LEFT("十字キー 左", "key:0:LEFT"),
        DPAD_RIGHT("十字キー 右", "key:0:RIGHT"),
        START("START", "mouse:middle", "ui:exit"),
        SELECT("SELECT", "key:" + (MOD_WIN | MOD_SHIFT) + ":S");

        final String label;
        final String defaultId;
        final String defaultRtId;

        Button(String label, String defaultId) {
            this(label, defaultId, "none");
        }

        Button(String label, String defaultId, String defaultRtId) {
            this.label = label;
            this.defaultId = defaultId;
            this.defaultRtId = defaultRtId;
        }

    }

    enum Kind { NONE, MOUSE_BUTTON, MOUSE_SPEED_UP, MOUSE_SPEED_DOWN, MOUSE_WHEEL, KEY, KEY_TAP_HOLD_MOD, KEY_HOLD_MOD, TOGGLE_KEYBOARD, EXIT_SESSION, TOGGLE_MOUSE_PROFILE }

    record Action(String id, String label, Kind kind, int value, int modifiers, int hidUsage, int windowsVk) { }
    record Category(String title, List<Action> actions) { }

    private static final Map<String, Action> BY_ID = new LinkedHashMap<>();
    private static final List<Category> CATEGORIES = new ArrayList<>();
    static final Action NONE = register("none", "なし（未割当）", Kind.NONE, 0, 0, 0, 0);

    static {
        var mouse = new ArrayList<Action>();
        mouse.add(NONE);
        mouse.add(register("mouse:left", "左クリック", Kind.MOUSE_BUTTON, 0x01, 0, 0, 0));
        mouse.add(register("mouse:right", "右クリック", Kind.MOUSE_BUTTON, 0x02, 0, 0, 0));
        mouse.add(register("mouse:middle", "中クリック", Kind.MOUSE_BUTTON, 0x04, 0, 0, 0));
        mouse.add(register("mouse:x1", "戻る (マウスX1)", Kind.MOUSE_BUTTON, 0x08, 0, 0, 0));
        mouse.add(register("mouse:x2", "進む (マウスX2)", Kind.MOUSE_BUTTON, 0x10, 0, 0, 0));
        mouse.add(register("mouse:speed_up", "マウス速度アップ（押している間）", Kind.MOUSE_SPEED_UP, 0, 0, 0, 0));
        mouse.add(register("mouse:speed_down", "マウス速度ダウン（押している間）", Kind.MOUSE_SPEED_DOWN, 0, 0, 0, 0));
        mouse.add(register("mouse:wheel_up", "スクロール上（バックログ等）", Kind.MOUSE_WHEEL, 1, 0, 0, 0));
        mouse.add(register("mouse:wheel_down", "スクロール下", Kind.MOUSE_WHEEL, -1, 0, 0, 0));
        mouse.add(register("ui:keyboard", "キーボード表示 / 閉じる", Kind.TOGGLE_KEYBOARD, 0, 0, 0, 0));
        mouse.add(register("ui:toggle_dpad", "マウスモード切替（十字 ⇄ WASD）", Kind.TOGGLE_MOUSE_PROFILE, 0, 0, 0, 0));
        mouse.add(register("ui:exit", "配信・操作画面を終了（ホームへ戻る）", Kind.EXIT_SESSION, 0, 0, 0, 0));
        CATEGORIES.add(new Category("マウス操作", mouse));

        var common = new ArrayList<Action>();
        common.add(registerKey("ENTER", "Enter", 0, 0x28, 0x0D));
        common.add(registerKey("ESC", "Esc", 0, 0x29, 0x1B));
        common.add(registerKey("SPACE", "Space", 0, 0x2C, 0x20));
        common.add(registerKey("TAB", "Tab", 0, 0x2B, 0x09));
        common.add(registerKey("BACKSPACE", "Backspace", 0, 0x2A, 0x08));
        common.add(registerKey("DELETE", "Delete", 0, 0x4C, 0x2E));
        common.add(registerKey("UP", "↑（上矢印）", 0, 0x52, 0x26));
        common.add(registerKey("DOWN", "↓（下矢印）", 0, 0x51, 0x28));
        common.add(registerKey("LEFT", "←（左矢印）", 0, 0x50, 0x25));
        common.add(registerKey("RIGHT", "→（右矢印）", 0, 0x4F, 0x27));
        common.add(registerKey("PAGE_UP", "PageUp", 0, 0x4B, 0x21));
        common.add(registerKey("PAGE_DOWN", "PageDown", 0, 0x4E, 0x22));
        common.add(registerKey("HOME", "Home", 0, 0x4A, 0x24));
        common.add(registerKey("END", "End", 0, 0x4D, 0x23));
        common.add(register("key:" + MOD_CTRL + ":NONE", "Ctrl（長押しスキップ等）", Kind.KEY, 0, MOD_CTRL, 0, 0));
        common.add(register("key:" + MOD_SHIFT + ":NONE", "Shift", Kind.KEY, 0, MOD_SHIFT, 0, 0));
        common.add(register("key:" + MOD_ALT + ":NONE", "Alt", Kind.KEY, 0, MOD_ALT, 0, 0));
        common.add(register("key:" + MOD_WIN + ":NONE", "Win", Kind.KEY, 0, MOD_WIN, 0, 0));
        common.add(register("key:" + (MOD_WIN | MOD_SHIFT) + ":HOLD", "Win + Shift（長押し）", Kind.KEY_HOLD_MOD, 0, MOD_WIN | MOD_SHIFT, 0, 0));
        CATEGORIES.add(new Category("よく使うキー", common));

        var shortcuts = new ArrayList<Action>();
        shortcuts.add(register("key:" + MOD_ALT + ":TAB", "Alt + Tab（長押しでAlt保持）", Kind.KEY_TAP_HOLD_MOD, 0, MOD_ALT, 0x2B, 0x09));
        shortcuts.add(registerKey("D", "Win + D（デスクトップ表示）", MOD_WIN, 0x07, 0x44));
        shortcuts.add(registerKey("TAB", "Win + Tab（タスクビュー）", MOD_WIN, 0x2B, 0x09));
        shortcuts.add(registerKey("C", "Ctrl + C（コピー）", MOD_CTRL, 0x06, 0x43));
        shortcuts.add(registerKey("V", "Ctrl + V（貼り付け）", MOD_CTRL, 0x19, 0x56));
        shortcuts.add(registerKey("X", "Ctrl + X（切り取り）", MOD_CTRL, 0x1B, 0x58));
        shortcuts.add(registerKey("Z", "Ctrl + Z（元に戻す）", MOD_CTRL, 0x1D, 0x5A));
        shortcuts.add(registerKey("W", "Ctrl + W（タブを閉じる）", MOD_CTRL, 0x1A, 0x57));
        shortcuts.add(registerKey("T", "Ctrl + T（新しいタブ）", MOD_CTRL, 0x17, 0x54));
        shortcuts.add(registerKey("F4", "Alt + F4（ウィンドウを閉じる）", MOD_ALT, 0x3D, 0x73));
        shortcuts.add(registerKey("O", "Win + Ctrl + O（スクリーンキーボード）", MOD_WIN | MOD_CTRL, 0x12, 0x4F));
        shortcuts.add(registerKey("S", "Win + Shift + S（スクリーンショット）", MOD_WIN | MOD_SHIFT, 0x16, 0x53));
        CATEGORIES.add(new Category("ショートカット", shortcuts));

        var letters = new ArrayList<Action>();
        for (char ch = 'A'; ch <= 'Z'; ch++) {
            String name = String.valueOf(ch);
            letters.add(registerKey(name, name, 0, 0x04 + (ch - 'A'), 0x41 + (ch - 'A')));
        }
        CATEGORIES.add(new Category("英字（A〜Z）", letters));

        var numbersAndF = new ArrayList<Action>();
        for (char digit = '1'; digit <= '9'; digit++) {
            String name = String.valueOf(digit);
            numbersAndF.add(registerKey(name, name, 0, 0x1E + (digit - '1'), 0x31 + (digit - '1')));
        }
        numbersAndF.add(registerKey("0", "0", 0, 0x27, 0x30));
        for (int n = 1; n <= 12; n++) {
            String name = "F" + n;
            numbersAndF.add(registerKey(name, name, 0, 0x3A + (n - 1), 0x70 + (n - 1)));
        }
        CATEGORIES.add(new Category("数字・Fキー（0〜9 / F1〜F12）", numbersAndF));
    }

    private static Action register(String id, String label, Kind kind, int value, int modifiers, int hidUsage, int windowsVk) {
        var action = new Action(id, label, kind, value, modifiers, hidUsage, windowsVk);
        BY_ID.put(id, action);
        return action;
    }

    private static Action registerKey(String keyName, String label, int modifiers, int hidUsage, int windowsVk) {
        return register("key:" + modifiers + ":" + keyName, label, Kind.KEY, 0, modifiers, hidUsage, windowsVk);
    }

    static List<Category> categories() { return Collections.unmodifiableList(CATEGORIES); }

    static Action byId(String id) {
        Action found = id == null ? null : BY_ID.get(id);
        return found != null ? found : NONE;
    }

    private record Bindings(Action normal, Action rt, Action lt) {
        Action get(Layer layer) {
            return switch (layer) {
                case NORMAL -> normal;
                case RT -> rt;
                case LT -> lt;
            };
        }
    }

    private Profile activeProfile = Profile.ARROWS;
    private final EnumMap<Profile, EnumMap<Button, Bindings>> bindings = new EnumMap<>(Profile.class);

    MouseMapping(SharedPreferences settings) {
        for (Profile p : Profile.values()) {
            bindings.put(p, new EnumMap<>(Button.class));
        }
        reload(settings);
    }

    static Profile loadActiveProfile(SharedPreferences settings) {
        return settings.getBoolean(PREF_PROFILE_WASD, false) ? loadWasdPreset(settings) : Profile.ARROWS;
    }

    static Profile loadWasdPreset(SharedPreferences settings) {
        return settings.getBoolean(PREF_WASD_PRESET_1, true) ? Profile.WASD_1 : Profile.WASD_2;
    }

    static void saveActiveProfile(SharedPreferences settings, Profile profile) {
        var editor = settings.edit().putBoolean(PREF_PROFILE_WASD, profile.isWasd());
        if (profile.isWasd()) editor.putBoolean(PREF_WASD_PRESET_1, profile == Profile.WASD_1);
        editor.apply();
    }

    Profile activeProfile() {
        return activeProfile;
    }

    void reload(SharedPreferences settings) {
        activeProfile = loadActiveProfile(settings);
        for (Profile profile : Profile.values()) {
            var buttons = bindings.get(profile);
            for (Button button : Button.values()) {
                buttons.put(button, new Bindings(loadBinding(settings, profile, Layer.NORMAL, button),
                        loadBinding(settings, profile, Layer.RT, button),
                        loadBinding(settings, profile, Layer.LT, button)));
            }
        }
    }

    private static Action loadBinding(SharedPreferences settings, Profile profile, Layer layer, Button button) {
        if (!layer.supports(profile) || !layer.includes(button)) return NONE;
        String defaultId = profile.defaultId(layer, button);
        return byId(profile.isFixed(layer, button) ? defaultId
                : settings.getString(profile.prefKey(layer, button), defaultId));
    }

    // Unassigned modifier bindings inherit the normal action, except LT+RT in WASD.
    Action effective(Layer layer, Button button) {
        Action action = get(layer, button);
        if (action == NONE && !(activeProfile.isWasd() && layer.isTriggerChord(button))) {
            return get(Layer.NORMAL, button);
        }
        return action;
    }

    Action get(Layer layer, Button button) {
        return get(activeProfile, layer, button);
    }

    Action get(Profile profile, Layer layer, Button button) {
        return bindings.get(profile).get(button).get(layer);
    }

    static void save(SharedPreferences settings, Profile profile, Layer layer, Button button, Action action) {
        if (!layer.supports(profile) || !layer.includes(button) || profile.isFixed(layer, button)) return;
        settings.edit().putString(profile.prefKey(layer, button), action.id()).apply();
    }

    static void resetDefaults(SharedPreferences settings) {
        var editor = settings.edit();
        editor.remove(PREF_PROFILE_WASD);
        editor.remove(PREF_WASD_PRESET_1);
        for (Profile profile : Profile.values()) {
            for (Layer layer : Layer.values()) {
                for (Button button : Button.values()) editor.remove(profile.prefKey(layer, button));
            }
        }
        editor.apply();
    }
}
