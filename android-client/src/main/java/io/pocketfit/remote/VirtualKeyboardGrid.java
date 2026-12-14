package io.pocketfit.remote;

// Pure-Java 6-row x 14-column virtual keyboard layout and column-based focus
// navigation (Issue #47). Separated from Android Views so layout invariants
// and focus round-trips can be unit-tested on the JVM.
final class VirtualKeyboardGrid {
    static final int COLS = 14;
    static final int ROWS = 6;
    static final int DEFAULT_FOCUS_ROW = 3; // 'g'
    static final int DEFAULT_FOCUS_COL = 5;

    enum KeyRole { CHAR, MOD_SHIFT, MOD_CTRL, MOD_ALT, MOD_WIN, CLOSE }

    record KeyDef(String normalLabel, String shiftedLabel, int hidUsage, int windowsVk,
                  int startCol, int colSpan, KeyRole role, boolean special) {
        int endColExclusive() { return startCol + colSpan; }
        int representativeCol() { return startCol + (colSpan - 1) / 2; }
        boolean containsCol(int col) { return col >= startCol && col < endColExclusive(); }
    }

    private record Spec(String normalLabel, String shiftedLabel, int hidUsage, int windowsVk,
                        int colSpan, KeyRole role, boolean special) {
        static Spec ch(String normal, String shifted, int hid, int vk) {
            return new Spec(normal, shifted, hid, vk, 1, KeyRole.CHAR, false);
        }
        static Spec fn(String label, int hid, int vk, int span) {
            return new Spec(label, label, hid, vk, span, KeyRole.CHAR, true);
        }
        static Spec mod(String label, KeyRole role, int span) {
            return new Spec(label, label, 0, 0, span, role, true);
        }
        static Spec closeBtn(String label, int span) {
            return new Spec(label, label, 0, 0, span, KeyRole.CLOSE, true);
        }
    }

    static final KeyDef[][] LAYOUT = buildLayout(new Spec[][] {
            // Row 0 (height ~0.7): Esc, F1-F12, Del = 14 cols
            {
                    Spec.fn("Esc", 0x29, 0x1B, 1),
                    Spec.fn("F1", 0x3A, 0x70, 1), Spec.fn("F2", 0x3B, 0x71, 1), Spec.fn("F3", 0x3C, 0x72, 1),
                    Spec.fn("F4", 0x3D, 0x73, 1), Spec.fn("F5", 0x3E, 0x74, 1), Spec.fn("F6", 0x3F, 0x75, 1),
                    Spec.fn("F7", 0x40, 0x76, 1), Spec.fn("F8", 0x41, 0x77, 1), Spec.fn("F9", 0x42, 0x78, 1),
                    Spec.fn("F10", 0x43, 0x79, 1), Spec.fn("F11", 0x44, 0x7A, 1), Spec.fn("F12", 0x45, 0x7B, 1),
                    Spec.fn("Del", 0x4C, 0x2E, 1)
            },
            // Row 1: 1-0, -, ^, ¥, BS = 14 cols
            {
                    Spec.ch("1", "!", 0x1E, 0x31), Spec.ch("2", "\"", 0x1F, 0x32), Spec.ch("3", "#", 0x20, 0x33),
                    Spec.ch("4", "$", 0x21, 0x34), Spec.ch("5", "%", 0x22, 0x35), Spec.ch("6", "&", 0x23, 0x36),
                    Spec.ch("7", "'", 0x24, 0x37), Spec.ch("8", "(", 0x25, 0x38), Spec.ch("9", ")", 0x26, 0x39),
                    Spec.ch("0", "0", 0x27, 0x30), Spec.ch("-", "=", 0x2D, 0xBD), Spec.ch("^", "~", 0x2E, 0xDE),
                    Spec.ch("¥", "|", 0x89, 0xDC), Spec.fn("BS", 0x2A, 0x08, 1)
            },
            // Row 2: Tab, q-p, @, [, ] = 14 cols
            {
                    Spec.fn("Tab", 0x2B, 0x09, 1),
                    Spec.ch("q", "Q", 0x14, 0x51), Spec.ch("w", "W", 0x1A, 0x57), Spec.ch("e", "E", 0x08, 0x45),
                    Spec.ch("r", "R", 0x15, 0x52), Spec.ch("t", "T", 0x17, 0x54), Spec.ch("y", "Y", 0x1C, 0x59),
                    Spec.ch("u", "U", 0x18, 0x55), Spec.ch("i", "I", 0x0C, 0x49), Spec.ch("o", "O", 0x12, 0x4F),
                    Spec.ch("p", "P", 0x13, 0x50), Spec.ch("@", "`", 0x2F, 0xC0), Spec.ch("[", "{", 0x30, 0xDB),
                    Spec.ch("]", "}", 0x31, 0xDD)
            },
            // Row 3: あ/A, a-l, ;, :, Enter(2) = 14 cols
            {
                    Spec.fn("あ/A", 0x35, 0xF3, 1),
                    Spec.ch("a", "A", 0x04, 0x41), Spec.ch("s", "S", 0x16, 0x53), Spec.ch("d", "D", 0x07, 0x44),
                    Spec.ch("f", "F", 0x09, 0x46), Spec.ch("g", "G", 0x0A, 0x47), Spec.ch("h", "H", 0x0B, 0x48),
                    Spec.ch("j", "J", 0x0D, 0x4A), Spec.ch("k", "K", 0x0E, 0x4B), Spec.ch("l", "L", 0x0F, 0x4C),
                    Spec.ch(";", "+", 0x33, 0xBB), Spec.ch(":", "*", 0x34, 0xBA), Spec.fn("Enter", 0x28, 0x0D, 2)
            },
            // Row 4: Shift(2), z-m, ,, ., /, \, Shift(1) = 14 cols
            {
                    Spec.mod("Shift", KeyRole.MOD_SHIFT, 2),
                    Spec.ch("z", "Z", 0x1D, 0x5A), Spec.ch("x", "X", 0x1B, 0x58), Spec.ch("c", "C", 0x06, 0x43),
                    Spec.ch("v", "V", 0x19, 0x56), Spec.ch("b", "B", 0x05, 0x42), Spec.ch("n", "N", 0x11, 0x4E),
                    Spec.ch("m", "M", 0x10, 0x4D), Spec.ch(",", "<", 0x36, 0xBC), Spec.ch(".", ">", 0x37, 0xBE),
                    Spec.ch("/", "?", 0x38, 0xBF), Spec.ch("\\", "_", 0x87, 0xE2),
                    Spec.mod("Shift", KeyRole.MOD_SHIFT, 1)
            },
            // Row 5: Ctrl(2), Win, Alt, 無変, Space(3), 変換, ←, ↓, ↑, →, 閉じる = 14 cols
            {
                    Spec.mod("Ctrl", KeyRole.MOD_CTRL, 2),
                    Spec.mod("Win", KeyRole.MOD_WIN, 1),
                    Spec.mod("Alt", KeyRole.MOD_ALT, 1),
                    Spec.fn("無変", 0x8B, 0x1D, 1),
                    Spec.fn("Space", 0x2C, 0x20, 3),
                    Spec.fn("変換", 0x8A, 0x1C, 1),
                    Spec.fn("←", 0x50, 0x25, 1),
                    Spec.fn("↓", 0x51, 0x28, 1),
                    Spec.fn("↑", 0x52, 0x26, 1),
                    Spec.fn("→", 0x4F, 0x27, 1),
                    Spec.closeBtn("閉じる", 1)
            }
    });

    private int focusRow = DEFAULT_FOCUS_ROW;
    private int focusCol = DEFAULT_FOCUS_COL;

    int focusRow() { return focusRow; }
    int focusCol() { return focusCol; }

    KeyDef focusedKey() {
        return keyAtCol(focusRow, focusCol);
    }

    int focusedKeyIndex() {
        return keyIndexAtCol(focusRow, focusCol);
    }

    void focusKey(int row, int keyIndex) {
        if (row < 0 || row >= LAYOUT.length) return;
        KeyDef[] defs = LAYOUT[row];
        if (keyIndex < 0 || keyIndex >= defs.length) return;
        focusRow = row;
        focusCol = defs[keyIndex].representativeCol();
    }

    void move(int dx, int dy) {
        if (dy != 0) {
            focusRow = Math.floorMod(focusRow + dy, LAYOUT.length);
        }
        if (dx != 0) {
            KeyDef[] defs = LAYOUT[focusRow];
            int currentIdx = keyIndexAtCol(focusRow, focusCol);
            int nextIdx = Math.floorMod(currentIdx + dx, defs.length);
            focusCol = defs[nextIdx].representativeCol();
        }
    }

    static KeyDef keyAtCol(int row, int col) {
        return LAYOUT[row][keyIndexAtCol(row, col)];
    }

    static int keyIndexAtCol(int row, int col) {
        KeyDef[] defs = LAYOUT[row];
        int clamped = Math.max(0, Math.min(COLS - 1, col));
        for (int i = 0; i < defs.length; i++) {
            if (defs[i].containsCol(clamped)) return i;
        }
        return defs.length - 1;
    }

    private static KeyDef[][] buildLayout(Spec[][] specs) {
        if (specs.length != ROWS) throw new IllegalStateException("Expected " + ROWS + " rows");
        KeyDef[][] out = new KeyDef[specs.length][];
        for (int r = 0; r < specs.length; r++) {
            Spec[] row = specs[r];
            KeyDef[] defs = new KeyDef[row.length];
            int col = 0;
            for (int i = 0; i < row.length; i++) {
                Spec s = row[i];
                defs[i] = new KeyDef(s.normalLabel, s.shiftedLabel, s.hidUsage, s.windowsVk,
                        col, s.colSpan, s.role, s.special);
                col += s.colSpan;
            }
            if (col != COLS) {
                throw new IllegalStateException("Row " + r + " has " + col + " cols, expected " + COLS);
            }
            out[r] = defs;
        }
        return out;
    }
}
