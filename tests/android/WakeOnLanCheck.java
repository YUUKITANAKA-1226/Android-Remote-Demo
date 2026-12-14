package io.pocketfit.remote;

public final class WakeOnLanCheck {
    public static void main(String[] args) {
        if (!"02:11:22:33:44:AA".equals(WakeOnLan.normalizeMac("02:11:22:33:44:aa")))
            throw new AssertionError("colon mac");
        if (!"02:11:22:33:44:AA".equals(WakeOnLan.normalizeMac(" 02-11-22-33-44-aa ")))
            throw new AssertionError("hyphen mac");
        if (!"02:11:22:33:44:AA".equals(WakeOnLan.normalizeMac("0211223344aa")))
            throw new AssertionError("compact mac");
        if (!"".equals(WakeOnLan.normalizeMac(null))
                || !"".equals(WakeOnLan.normalizeMac(""))
                || !"".equals(WakeOnLan.normalizeMac("00:00:00:00:00:00"))
                || !"".equals(WakeOnLan.normalizeMac("FF:FF:FF:FF:FF:FF"))
                || !"".equals(WakeOnLan.normalizeMac("01:00:5E:00:00:01"))
                || !"".equals(WakeOnLan.normalizeMac("02:11:22:33:44"))
                || !"".equals(WakeOnLan.normalizeMac("02:11:22:33:44:GG")))
            throw new AssertionError("invalid mac accepted");

        byte[] packet = WakeOnLan.buildMagicPacket("02-11-22-33-44-aa");
        if (packet.length != 102) throw new AssertionError("magic packet length");
        for (int i = 0; i < 6; i++) {
            if ((packet[i] & 0xff) != 0xff) throw new AssertionError("sync header byte " + i);
        }
        byte[] expectedMac = { 0x02, 0x11, 0x22, 0x33, 0x44, (byte) 0xaa };
        for (int rep = 0; rep < 16; rep++) {
            for (int j = 0; j < 6; j++) {
                if (packet[6 + rep * 6 + j] != expectedMac[j])
                    throw new AssertionError("mac repeat " + rep + " byte " + j);
            }
        }
        try {
            WakeOnLan.buildMagicPacket("invalid");
            throw new AssertionError("invalid mac built packet");
        } catch (IllegalArgumentException expected) { }
    }
}
