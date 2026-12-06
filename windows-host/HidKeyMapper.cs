namespace PocketFit.Hosting;

internal static class HidKeyMapper
{
    public static byte[] MapWindowsVksToHid(ReadOnlySpan<byte> vks)
    {
        Span<byte> result = stackalloc byte[6];
        int count = 0;
        for (int i = 0; i < vks.Length && count < result.Length; i++)
        {
            byte hid = WindowsVkToHid(vks[i]);
            if (hid == 0) continue;
            bool dup = false;
            for (int j = 0; j < count; j++) if (result[j] == hid) { dup = true; break; }
            if (!dup) result[count++] = hid;
        }
        return count == 0 ? [] : result[..count].ToArray();
    }

    public static byte WindowsVkToHid(byte vk) => vk switch
    {
        >= 0x41 and <= 0x5A => (byte)(0x04 + (vk - 0x41)), // A-Z
        >= 0x31 and <= 0x39 => (byte)(0x1E + (vk - 0x31)), // 1-9
        0x30 => 0x27,                                       // 0
        >= 0x70 and <= 0x7B => (byte)(0x3A + (vk - 0x70)), // F1-F12
        0x0D => 0x28, // Enter
        0x1B => 0x29, // Escape
        0x08 => 0x2A, // Backspace
        0x09 => 0x2B, // Tab
        0x20 => 0x2C, // Space
        0x2D => 0x49, // Insert
        0x24 => 0x4A, // Home
        0x21 => 0x4B, // PageUp
        0x2E => 0x4C, // Delete
        0x23 => 0x4D, // End
        0x22 => 0x4E, // PageDown
        0x27 => 0x4F, // Right
        0x25 => 0x50, // Left
        0x28 => 0x51, // Down
        0x26 => 0x52, // Up
        0xBD => 0x2D, // -  (VK_OEM_MINUS)
        0xDE => 0x2E, // ^  (VK_OEM_7 on JIS)
        0xDC => 0x89, // ¥  (VK_OEM_5 / Int3 on JIS)
        0xC0 => 0x2F, // @  (VK_OEM_3 on JIS)
        0xDB => 0x30, // [  (VK_OEM_4 on JIS)
        0xDD => 0x31, // ]  (VK_OEM_6 on JIS)
        0xBB => 0x33, // ;  (VK_OEM_PLUS on JIS)
        0xBA => 0x34, // :  (VK_OEM_1 on JIS)
        0xF3 or 0xF4 => 0x35, // 半角/全角 (Hankaku/Zenkaku)
        0x1C => 0x8A, // 変換 (VK_CONVERT / Int4)
        0x1D => 0x8B, // 無変換 (VK_NONCONVERT / Int5)
        0xBC => 0x36, // ,  (VK_OEM_COMMA)
        0xBE => 0x37, // .  (VK_OEM_PERIOD)
        0xBF => 0x38, // /  (VK_OEM_2)
        0xE2 => 0x87, // _ / \ (VK_OEM_102 / Int1 on JIS)
        _ => 0
    };
}
