package io.pocketfit.remote;

public final class HotspotConfigCheck {
    public static void main(String[] args) {
        for (boolean preference : new boolean[]{false, true}) {
            for (String suffix : new String[]{"", "\nwpa2", "\nwpa3", "\ntransition"}) {
                var config = HotspotConfig.parse("PC\n pass phrase " + suffix, preference);
                boolean expected = suffix.equals("\nwpa3") || (!suffix.equals("\nwpa2") && preference);
                if (config == null || !config.passphrase().equals(" pass phrase ")
                        || config.wpa3() != expected || config.toString().contains("phrase"))
                    throw new AssertionError(suffix);
            }
        }
        for (String body : new String[]{"PC", "\nkey", "PC\n", "PC\nkey\nunknown", "PC\nkey\nwpa3\nextra"})
            if (HotspotConfig.parse(body, false) != null) throw new AssertionError("invalid config");
    }
}
