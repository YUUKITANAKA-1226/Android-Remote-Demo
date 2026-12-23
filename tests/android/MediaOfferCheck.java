package io.pocketfit.remote;

import java.io.IOException;

public final class MediaOfferCheck {
    private static final String BASE = "1920\n1080\n48000\n2\n60";

    private static void reject(MediaOffer offer, String response) {
        try {
            offer.parseReady(response, false);
            throw new AssertionError("unexpected READY accepted");
        } catch (IOException expected) { }
    }

    public static void main(String[] args) throws Exception {
        var options = new StreamClient.Options("", "", null, "", false, 1080, 60, 25,
                -1, StreamMedia.CODEC_AV1, true, true, true, true, true,
                RemotePrefs.WIFI_MODE_FEC_SPLIT, false, "", "", "", false, StreamClient.PROBE_MODE_OFF, 0, 0,
                false, new char[0]);
        var attempts = new MediaOffer.Attempts(options, true, true, true, true, true, true, false, false, true);
        var legacy = attempts.offer(true);
        if (!legacy.hello(options).equals(new MediaOffer.Hello("1080\n60\n25", false))
                || legacy.parseReady(BASE, false).videoCodec() != StreamMedia.CODEC_H264)
            throw new AssertionError("legacy HELLO/READY");
        reject(legacy, BASE + "\n2\n1\nh264\nopus");

        var offer = attempts.offer(false);
        String expected = "1080\n60\n25\n-1\nav1+abr+opus+opus5+udp+dualudp+fecsplit+rumble+subframe+vbvbig+localcursor";
        if (!offer.hello(options).equals(new MediaOffer.Hello(expected, true)))
            throw new AssertionError("HELLO feature order");
        String ready = BASE + "\n2\n1\nav1\nabr+opus+opus5";
        var parsed = offer.parseReady(ready + "\nbtaddr=02:00:00:00:00:01\nwolmac=02:11:22:33:44:AA", false);
        if (!parsed.opus5() || !parsed.adaptive() || parsed.activeMonitor() != 1
                || !"02:00:00:00:00:01".equals(parsed.bluetoothAddress())
                || !"02:11:22:33:44:AA".equals(parsed.wolMacAddress()))
            throw new AssertionError("READY fields");
        if (offer.parseReady(ready + "\nbtaddr=invalid\nwolmac=invalid", false).bluetoothAddress() != null
                || offer.parseReady(ready + "\nbtaddr=invalid\nwolmac=invalid", false).wolMacAddress() != null)
            throw new AssertionError("invalid optional Bluetooth/WoL address");
        var wolOnly = offer.parseReady(ready + "\nwolmac=02-11-22-33-44-aa", false);
        if (wolOnly.bluetoothAddress() != null || !"02:11:22:33:44:AA".equals(wolOnly.wolMacAddress())
                || !wolOnly.monitorNames().isEmpty())
            throw new AssertionError("wolmac without btaddr");
        var withMonitors = offer.parseReady(ready + "\nmonitors=LG 27GR · NVIDIA · 2560×1440（メイン）|内蔵ディスプレイ · AMD · 2560×1600", false);
        if (withMonitors.monitorNames().size() != 2
                || !withMonitors.monitorNames().get(0).startsWith("LG 27GR")
                || !withMonitors.monitorNames().get(1).startsWith("内蔵ディスプレイ"))
            throw new AssertionError("READY monitor names");
        String udp = "+altudp=192.168.1.1+fecsplit+udp=47990:0123456789abcdef:"
                + "+AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        if (!offer.parseReady(ready + udp, false).fecSplit()) throw new AssertionError("UDP key");
        reject(offer, ready + "+fecsplit");
        reject(offer, ready + "+udppcm");
        reject(offer, BASE + "\n1\n0\nhevc");
        if (offer.parseReady(BASE + "\n1\n0\nhevc", true).videoCodec() != StreamMedia.CODEC_HEVC)
            throw new AssertionError("HEVC fallback");
        for (String token : new String[] { "+fecsplit", "+localcursor", "+vbvbig", "+opus5", "+subframe", "+dualudp" }) {
            expected = expected.replace(token, "");
            if (attempts.fallback() != MediaOffer.Fallback.OPTIONAL
                    || !attempts.offer(false).hello(options).quality().equals(expected))
                throw new AssertionError("fallback order " + token);
        }
        if (attempts.fallback() != MediaOffer.Fallback.COMPATIBLE
                || !attempts.offer(false).hello(options).quality().endsWith("hevc+abr")
                || attempts.fallback() != MediaOffer.Fallback.FIXED_RATE
                || !attempts.offer(false).hello(options).quality().endsWith("hevc")
                || attempts.fallback() != MediaOffer.Fallback.H264
                || !attempts.offer(false).equals(legacy)
                || attempts.fallback() != MediaOffer.Fallback.EXHAUSTED)
            throw new AssertionError("codec fallback sequence");
        if (offer.parseReady("1280\n720\n48000\n2\n15\n1\n0\nh264\nlocalcursor", false).fps() != 15)
            throw new AssertionError("low FPS and localcursor READY");
        System.out.println("MediaOfferCheck passed");
    }
}
