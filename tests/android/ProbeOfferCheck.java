package io.pocketfit.remote;

public final class ProbeOfferCheck {
    public static void main(String[] args) throws Exception {
        // Even a TCP playback preset with AV1, ABR and a fractional rate must
        // negotiate UDP for diagnostics, without changing the stored preset.
        var options = new StreamClient.Options("", "", null, "", true, 480, 30, 500,
                1, StreamMedia.CODEC_AV1, true, true, false, true, true,
                RemotePrefs.WIFI_MODE_NORMAL, false, "", "", "", false,
                StreamClient.PROBE_MODE_DIAGNOSE, 60, 1080, true, new char[0]);
        var probe = MediaOffer.probe(false, false, true);
        String prefix = "720\n30\n1\n-1\nudp+probe";
        if (!probe.requestUdp() || !probe.hello(options).quality().equals(prefix + "+noaudio"))
            throw new AssertionError("probe depends on stream settings");
        if (!MediaOffer.probe(false, true, false).hello(options).quality().equals(prefix))
            throw new AssertionError("fallback removed UDP or enabled a second path");
        if (!MediaOffer.probe(true, true, true).hello(options).quality().equals(prefix + "+dualudp+fecsplit+noaudio"))
            throw new AssertionError("split probe");
        if (probe.parseReady("1280\n720\n0\n0\n30\n1\n0\nh264", false).udpConfig() != null)
            throw new AssertionError("missing UDP config");
        System.out.println("ProbeOfferCheck passed");
    }
}
