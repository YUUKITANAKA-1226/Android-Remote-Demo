package io.pocketfit.remote;

import java.util.List;
import java.util.Map;

public final class UsbFallbackCheck {
    public static void main(String[] args) {
        String peer = "a".repeat(64), other = "b".repeat(64);
        String first = "192.168.0.1", second = "192.168.0.2", wrong = "192.168.0.3";
        var pins = Map.of(first, peer, second, peer, wrong, other, Wire.USB_LOOPBACK_HOST, peer);
        var candidates = List.of(Wire.USB_LOOPBACK_HOST, wrong, second);
        if (!first.equals(UsbFallback.target(peer, first, second, candidates, pins::get)))
            throw new AssertionError("selected host");
        if (!first.equals(UsbFallback.target(peer, wrong, first, candidates, pins::get)))
            throw new AssertionError("last host");
        if (!second.equals(UsbFallback.target(peer, wrong, "", candidates, pins::get)))
            throw new AssertionError("discovered peer");
        if (UsbFallback.target(peer, wrong, "", List.of(Wire.USB_LOOPBACK_HOST), pins::get) != null)
            throw new AssertionError("unrelated PC or loopback");
        if (UsbFallback.target("", first, second, candidates, ip -> "") != null)
            throw new AssertionError("missing fingerprint");
    }
}
