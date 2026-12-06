package io.pocketfit.remote;

import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class MouseMapping {
    static final int MOD_CTRL = 1, MOD_SHIFT = 2, MOD_ALT = 4, MOD_WIN = 8;

    enum Button {
        A("A ボタン", "mouse:left"),
        B("B ボタン", "key:0:ESC"),
        X("X ボタン", "key:0:ENTER"),
        Y("Y ボタン", "key:0:TAB"),
        LB("LB", "mouse:left"),
        RB("RB", "mouse:right"),
        LT("LT（左トリガー）", "key:" + MOD_ALT + ":TAB"),
        RT("RT（右トリガー）", "mouse:speed_up"),
        L3("L3（左スティック押込）", "ui:keyboard"),
        R3("R3（右スティック押込）", "key:" + (MOD_WIN | MOD_SHIFT) + ":HOLD"),
        DPAD_UP("十字キー 上", "key:0:UP"),
        DPAD_DOWN("十字キー 下", "key:0:DOWN"),
        DPAD_LEFT("十字キー 左", "key:0:LEFT"),
        DPAD_RIGHT("十字キー 右", "key:0:RIGHT"),
        START("START", "mouse:middle"),
        SELECT("SELECT", "mouse:speed_down");

        final String label;
        final String defaultId;

        Button(String label, String defaultId) {
            this.label = label;
            this.defaultId = defaultId;
        }

        String prefKey() { return "map_" + name(); }
    }

    enum Kind { NONE, MOUSE_BUTTON, MOUSE_SPEED_UP, MOUSE_SPEED_DOWN, MOUSE_WHEEL, KEY, KEY_TAP_HOLD_MOD, KEY_HOLD_MOD, TOGGLE_KEYBOARD }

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

    static List<Category> categories() { return CATEGORIES; }

    static Action byId(String id) {
        Action found = id == null ? null : BY_ID.get(id);
        return found != null ? found : NONE;
    }

    private final EnumMap<Button, Action> bindings = new EnumMap<>(Button.class);

    MouseMapping(SharedPreferences settings) {
        reload(settings);
    }

    void reload(SharedPreferences settings) {
        for (Button button : Button.values()) {
            String saved = settings.getString(button.prefKey(), button.defaultId);
            bindings.put(button, byId(saved));
        }
    }

    Action get(Button button) {
        Action action = bindings.get(button);
        return action != null ? action : NONE;
    }

    static void save(SharedPreferences settings, Button button, Action action) {
        settings.edit().putString(button.prefKey(), action.id()).apply();
    }

    static void applyDpadPreset(SharedPreferences settings, boolean wasd) {
        settings.edit()
                .putString(Button.DPAD_UP.prefKey(), wasd ? "key:0:W" : "key:0:UP")
                .putString(Button.DPAD_DOWN.prefKey(), wasd ? "key:0:S" : "key:0:DOWN")
                .putString(Button.DPAD_LEFT.prefKey(), wasd ? "key:0:A" : "key:0:LEFT")
                .putString(Button.DPAD_RIGHT.prefKey(), wasd ? "key:0:D" : "key:0:RIGHT")
                .apply();
    }

    boolean isDpadPreset(boolean wasd) {
        return get(Button.DPAD_UP).id().equals(wasd ? "key:0:W" : "key:0:UP")
                && get(Button.DPAD_DOWN).id().equals(wasd ? "key:0:S" : "key:0:DOWN")
                && get(Button.DPAD_LEFT).id().equals(wasd ? "key:0:A" : "key:0:LEFT")
                && get(Button.DPAD_RIGHT).id().equals(wasd ? "key:0:D" : "key:0:RIGHT");
    }

    static void resetDefaults(SharedPreferences settings) {
        var editor = settings.edit();
        for (Button button : Button.values()) editor.remove(button.prefKey());
        editor.apply();
    }
}
