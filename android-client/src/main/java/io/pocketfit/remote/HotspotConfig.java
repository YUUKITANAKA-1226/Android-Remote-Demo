package io.pocketfit.remote;

record HotspotConfig(String ssid, String passphrase, boolean wpa3) {
    static HotspotConfig parse(String body, boolean preferredWpa3) {
        String[] parts = body.split("\n", -1);
        if (parts.length < 2 || parts.length > 3 || parts[0].trim().isEmpty()
                || parts[1].isEmpty()) return null;
        boolean useWpa3 = preferredWpa3;
        if (parts.length == 3) {
            switch (parts[2]) {
                case "wpa2" -> useWpa3 = false;
                case "wpa3" -> useWpa3 = true;
                case "transition" -> { } // Both accepted; keep the client preference.
                default -> { return null; }
            }
        }
        return new HotspotConfig(parts[0].trim(), parts[1], useWpa3);
    }

    @Override public String toString() { return "HotspotConfig[redacted]"; }
}
