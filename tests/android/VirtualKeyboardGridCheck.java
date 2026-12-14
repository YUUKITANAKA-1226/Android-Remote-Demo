package io.pocketfit.remote;

public final class VirtualKeyboardGridCheck {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    public static void main(String[] args) {
        // Every row spans exactly 14 contiguous columns.
        check(VirtualKeyboardGrid.LAYOUT.length == 6, "6 rows");
        for (int r = 0; r < VirtualKeyboardGrid.ROWS; r++) {
            int col = 0;
            for (var key : VirtualKeyboardGrid.LAYOUT[r]) {
                check(key.startCol() == col, "contiguous row " + r + " at " + key.normalLabel());
                check(key.colSpan() >= 1, "positive span");
                col += key.colSpan();
            }
            check(col == 14, "row " + r + " spans 14 cols");
        }

        // Column alignment requirements for 14-column grid.
        check("Esc".equals(VirtualKeyboardGrid.keyAtCol(0, 0).normalLabel()), "Esc at col 0");
        check("1".equals(VirtualKeyboardGrid.keyAtCol(1, 0).normalLabel()), "1 at col 0");
        check("q".equals(VirtualKeyboardGrid.keyAtCol(2, 1).normalLabel()), "q at col 1");
        check("a".equals(VirtualKeyboardGrid.keyAtCol(3, 1).normalLabel()), "a below q");
        check("s".equals(VirtualKeyboardGrid.keyAtCol(3, 2).normalLabel()), "s at col 2");
        check("z".equals(VirtualKeyboardGrid.keyAtCol(4, 2).normalLabel()), "z below s");
        check("Del".equals(VirtualKeyboardGrid.keyAtCol(0, 13).normalLabel()), "Del at right edge");
        check("BS".equals(VirtualKeyboardGrid.keyAtCol(1, 13).normalLabel()), "BS at right edge");
        check("]".equals(VirtualKeyboardGrid.keyAtCol(2, 13).normalLabel()), "] at right edge");
        check("Enter".equals(VirtualKeyboardGrid.keyAtCol(3, 13).normalLabel()), "Enter at right edge");
        check("Shift".equals(VirtualKeyboardGrid.keyAtCol(4, 13).normalLabel()), "right Shift at right edge");
        check("閉じる".equals(VirtualKeyboardGrid.keyAtCol(5, 13).normalLabel()), "Close at right edge");

        // Added keys check (F1-F12, Del, あ/A, right Shift, Win).
        for (int i = 0; i < 12; i++) {
            var fk = VirtualKeyboardGrid.keyAtCol(0, 1 + i);
            check(("F" + (i + 1)).equals(fk.normalLabel()), "F" + (i + 1) + " label");
            check(fk.hidUsage() == 0x3A + i && fk.windowsVk() == 0x70 + i, "F" + (i + 1) + " codes");
        }
        check(VirtualKeyboardGrid.keyAtCol(0, 13).hidUsage() == 0x4C, "Del HID");
        check(VirtualKeyboardGrid.keyAtCol(3, 0).hidUsage() == 0x35, "あ/A HID");
        check(VirtualKeyboardGrid.keyAtCol(4, 13).role() == VirtualKeyboardGrid.KeyRole.MOD_SHIFT, "right Shift role");
        check(VirtualKeyboardGrid.keyAtCol(5, 2).role() == VirtualKeyboardGrid.KeyRole.MOD_WIN, "Win role");

        // Vertical round-trip across wide keys preserves column and returns to the exact original key.
        var grid = new VirtualKeyboardGrid();
        // 2 (col 1) -> down -> q (col 1) -> up -> 2 (col 1)
        grid.focusKey(1, 1); // '2' at col 1
        check("2".equals(grid.focusedKey().normalLabel()), "start at 2");
        grid.move(0, 1);
        check("q".equals(grid.focusedKey().normalLabel()), "down to q");
        grid.move(0, -1);
        check("2".equals(grid.focusedKey().normalLabel()), "up back to 2");

        // Passing through wide Shift(2) and Ctrl(2) preserves column across multiple rows.
        grid.focusKey(1, 1); // '2' at col 1
        grid.move(0, 1); check("q".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 1, "2->q col 1");
        grid.move(0, 1); check("a".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 1, "q->a col 1");
        grid.move(0, 1); check("Shift".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 1, "a->Shift col 1");
        grid.move(0, 1); check("Ctrl".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 1, "Shift->Ctrl col 1");
        grid.move(0, -1); grid.move(0, -1); grid.move(0, -1); grid.move(0, -1);
        check("2".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 1, "round-trip back to 2");

        // Every key returns to itself after any vertical round-trip.
        for (int r = 0; r < VirtualKeyboardGrid.ROWS; r++) {
            var defs = VirtualKeyboardGrid.LAYOUT[r];
            for (int i = 0; i < defs.length; i++) {
                grid.focusKey(r, i);
                var original = grid.focusedKey();
                int originalCol = grid.focusCol();
                for (int step = 0; step < 3; step++) grid.move(0, 1);
                for (int step = 0; step < 3; step++) grid.move(0, -1);
                check(grid.focusedKey().equals(original) && grid.focusCol() == originalCol,
                        "vertical round-trip failed for " + original.normalLabel());
            }
        }

        // Horizontal movement steps to adjacent key and updates focusCol to representative column.
        grid.focusKey(5, 3); // 無変 (col 4)
        grid.move(1, 0);
        check("Space".equals(grid.focusedKey().normalLabel()), "無変 -> right -> Space");
        check(grid.focusCol() == 6, "Space representative col");
        grid.move(1, 0);
        check("変換".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 8, "Space -> right -> 変換");
        grid.move(-1, 0);
        check("Space".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 6, "変換 -> left -> Space");
        // Wrap around left from col 0
        grid.focusKey(5, 0); // Ctrl
        grid.move(-1, 0);
        check("閉じる".equals(grid.focusedKey().normalLabel()) && grid.focusCol() == 13, "wrap left to Close");
    }
}
