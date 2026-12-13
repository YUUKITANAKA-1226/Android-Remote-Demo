package io.pocketfit.remote;

import java.util.function.Function;

final class UsbFallback {
    private UsbFallback() { }

    // The USB TLS peer, never the highlighted LAN entry, supplies the trusted identity.
    static String target(String peer, String selected, String last, Iterable<String> candidates,
                         Function<String, String> fingerprint) {
        if (peer == null || !peer.matches("[0-9a-f]{64}")) return null;
        if (matches(selected, peer, fingerprint)) return selected;
        if (matches(last, peer, fingerprint)) return last;
        for (String ip : candidates) if (matches(ip, peer, fingerprint)) return ip;
        return null;
    }

    private static boolean matches(String ip, String peer, Function<String, String> fingerprint) {
        return Wire.validIp(ip) && !ip.startsWith("127.") && peer.equals(fingerprint.apply(ip));
    }
}
