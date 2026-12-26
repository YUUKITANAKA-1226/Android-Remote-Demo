package io.pocketfit.remote;

import android.bluetooth.BluetoothAdapter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// The same offer drives HELLO serialization and READY validation. Each retry
// builds a fresh offer after the caller has removed unsupported features.
record MediaOffer(int requestedCodec, boolean requestAdaptive, boolean requestOpus,
                  boolean requestOpus5, boolean requestUdp, boolean requestUdpPcm,
                  boolean requestDualUdp, boolean requestFecSplit, boolean requestRumble,
                  boolean requestSubframes, boolean requestLargeVbv, boolean requestUltraLow,
                  boolean requestNoAudio, boolean requestLocalCursor, int requestCenterFocus,
                  int requestOpusBitrateKbps, int requestKeyframeIntervalMs, int requestGamepadHoldSec,
                  boolean requestVbr, int requestEncodeQuality) {
    MediaOffer(int requestedCodec, boolean requestAdaptive, boolean requestOpus,
               boolean requestOpus5, boolean requestUdp, boolean requestUdpPcm,
               boolean requestDualUdp, boolean requestFecSplit, boolean requestRumble,
               boolean requestSubframes, boolean requestLargeVbv, boolean requestUltraLow,
               boolean requestNoAudio, boolean requestLocalCursor) {
        this(requestedCodec, requestAdaptive, requestOpus, requestOpus5, requestUdp, requestUdpPcm,
                requestDualUdp, requestFecSplit, requestRumble, requestSubframes, requestLargeVbv,
                requestUltraLow, requestNoAudio, requestLocalCursor, RemotePrefs.CENTER_FOCUS_OFF,
                RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS, RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS, 0, false,
                RemotePrefs.ENCODE_QUALITY_FAST);
    }
    record SessionTuning(int rateControl, int encodeQuality, int centerFocus,
                         int opusBitrateKbps, int keyframeIntervalMs, int gamepadHoldSec,
                         boolean noAudio, boolean localCursor) { }

    enum Fallback { OPTIONAL, COMPATIBLE, FIXED_RATE, H264, EXHAUSTED }

    // State is local to one connection. Authentication retries reuse it;
    // only an explicit rejection of optional features advances the fallback.
    static final class Attempts {
        private final boolean hasHevc;
        private int codec;
        private boolean adaptive, opus, udp, dualUdp, fecSplit, rumble, subframes, largeVbv, ultraLow, noAudio, localCursor, vbr;
        private int centerFocus;
        private int opusBitrateKbps;
        private int keyframeIntervalMs;
        private int gamepadHoldSec;
        private int encodeQuality;
        private boolean sendGamepadHold;
        private boolean lowLatencyAudio = true;

        // Legacy 10-argument constructor retained for MediaOfferCheck.
        Attempts(StreamClient.Options options, boolean hasAv1, boolean hasHevc,
                 boolean opus, boolean udp, boolean dualUdp, boolean largeVbv, boolean ultraLow, boolean noAudio,
                 boolean localCursor) {
            this(options, hasAv1, hasHevc, opus, udp, dualUdp,
                    new SessionTuning(
                            largeVbv ? RemotePrefs.RATE_CONTROL_CQP : RemotePrefs.RATE_CONTROL_CBR,
                            RemotePrefs.ENCODE_QUALITY_FAST, RemotePrefs.CENTER_FOCUS_OFF,
                            RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS, RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS,
                            RemotePrefs.DEFAULT_GAMEPAD_HOLD_SEC, noAudio, localCursor),
                    ultraLow);
        }

        Attempts(StreamClient.Options options, boolean hasAv1, boolean hasHevc,
                 boolean opus, boolean udp, boolean dualUdp, SessionTuning tuning) {
            this(options, hasAv1, hasHevc, opus, udp, dualUdp, tuning, false);
        }

        private Attempts(StreamClient.Options options, boolean hasAv1, boolean hasHevc,
                         boolean opus, boolean udp, boolean dualUdp, SessionTuning tuning, boolean legacyUltraLow) {
            this.hasHevc = hasHevc;
            codec = options.videoCodec() == StreamMedia.CODEC_AV1 && hasAv1 ? StreamMedia.CODEC_AV1
                    : options.videoCodec() >= StreamMedia.CODEC_HEVC && hasHevc ? StreamMedia.CODEC_HEVC
                    : StreamMedia.CODEC_H264;
            adaptive = options.adaptiveBitrate();
            this.opus = opus;
            this.udp = udp;
            this.dualUdp = dualUdp;
            fecSplit = dualUdp && options.wifiMode() == RemotePrefs.WIFI_MODE_FEC_SPLIT;
            rumble = options.enableRumble();
            subframes = options.preferSubframes();
            this.largeVbv = tuning.rateControl() == RemotePrefs.RATE_CONTROL_CQP;
            this.vbr = tuning.rateControl() == RemotePrefs.RATE_CONTROL_VBR;
            this.ultraLow = legacyUltraLow;
            this.noAudio = tuning.noAudio();
            this.localCursor = tuning.localCursor();
            this.centerFocus = tuning.centerFocus();
            this.opusBitrateKbps = tuning.opusBitrateKbps();
            this.keyframeIntervalMs = tuning.keyframeIntervalMs();
            this.gamepadHoldSec = tuning.gamepadHoldSec();
            this.sendGamepadHold = true;
            this.encodeQuality = tuning.encodeQuality();
        }

        MediaOffer offer(boolean legacy) {
            boolean sendOpus = opus && !legacy && !noAudio;
            boolean sendUdp = udp && !legacy;
            boolean dual = dualUdp && sendUdp;
            return new MediaOffer(legacy ? StreamMedia.CODEC_H264 : codec, adaptive && !legacy,
                    sendOpus, sendOpus && lowLatencyAudio, sendUdp, !sendOpus && !noAudio && sendUdp && lowLatencyAudio,
                    dual, dual && fecSplit, rumble && !legacy, subframes && !legacy, largeVbv && !legacy,
                    ultraLow && !legacy, noAudio && !legacy, localCursor && !legacy,
                    legacy ? RemotePrefs.CENTER_FOCUS_OFF : centerFocus,
                    legacy ? RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS : opusBitrateKbps,
                    legacy ? RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS : keyframeIntervalMs,
                    (!legacy && sendGamepadHold) ? gamepadHoldSec : 0,
                    vbr && !legacy,
                    legacy ? RemotePrefs.ENCODE_QUALITY_FAST : encodeQuality);
        }

        Fallback fallback() {
            if (encodeQuality != RemotePrefs.ENCODE_QUALITY_FAST) encodeQuality = RemotePrefs.ENCODE_QUALITY_FAST;
            else if (vbr) vbr = false;
            else if (sendGamepadHold) sendGamepadHold = false;
            else if (opusBitrateKbps != RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS) opusBitrateKbps = RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS;
            else if (keyframeIntervalMs != RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS) keyframeIntervalMs = RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS;
            else if (centerFocus != RemotePrefs.CENTER_FOCUS_OFF) centerFocus = RemotePrefs.CENTER_FOCUS_OFF;
            else if (fecSplit) fecSplit = false;
            else if (localCursor) localCursor = false;
            else if (noAudio) noAudio = false;
            else if (ultraLow) ultraLow = false;
            else if (largeVbv) largeVbv = false;
            else if (lowLatencyAudio && (opus || udp)) lowLatencyAudio = false;
            else if (subframes) subframes = false;
            else if (dualUdp) dualUdp = false;
            else if (opus || udp || rumble || codec == StreamMedia.CODEC_AV1) {
                opus = udp = rumble = false;
                if (codec == StreamMedia.CODEC_AV1)
                    codec = hasHevc ? StreamMedia.CODEC_HEVC : StreamMedia.CODEC_H264;
                return Fallback.COMPATIBLE;
            } else if (adaptive) {
                adaptive = false;
                return Fallback.FIXED_RATE;
            } else if (codec == StreamMedia.CODEC_HEVC) {
                codec = StreamMedia.CODEC_H264;
                return Fallback.H264;
            } else return Fallback.EXHAUSTED;
            return Fallback.OPTIONAL;
        }
    }

    // A probe runs no video capture. Do not negotiate the playback preset or
    // drop UDP on compatibility retries: the host rejects "probe" without UDP.
    static MediaOffer probe(boolean dual, boolean split, boolean noAudio) {
        return new MediaOffer(StreamMedia.CODEC_H264, false, false, false, true, false,
                dual, dual && split, false, false, false, false, noAudio, false);
    }

    record Hello(String quality, boolean hasFeatures) {}

    Hello hello(StreamClient.Options options) {
        if (options.probeMode() != StreamClient.PROBE_MODE_OFF) {
            String path = requestDualUdp ? (requestFecSplit ? "+dualudp+fecsplit" : "+dualudp") : "";
            return new Hello("720\n30\n1\n-1\nudp+probe" + path + (requestNoAudio ? "+noaudio" : ""), true);
        }
        var features = new ArrayList<String>();
        if (requestedCodec == StreamMedia.CODEC_AV1) features.add("av1");
        else if (requestedCodec == StreamMedia.CODEC_HEVC) features.add("hevc");
        if (requestAdaptive) features.add("abr");
        if (requestOpus) features.add("opus");
        if (requestOpus5) features.add("opus5");
        if (requestUdp) features.add("udp");
        if (requestUdpPcm) features.add("udppcm");
        if (requestDualUdp) features.add("dualudp");
        if (requestFecSplit) features.add("fecsplit");
        if (requestRumble) features.add("rumble");
        if (requestSubframes) features.add("subframe");
        // Dynamic FPS ceiling: tell the host the user-specified FPS before a
        // diagnosis override, so it may step back up to it on recovery.
        // Only sent when it differs from the session FPS.
        if (options.maxFps() != 0 && options.maxFps() != options.fps()) features.add("maxfps" + options.maxFps());
        if (options.maxHeight() != 0 && options.maxHeight() != options.height()) features.add("maxh" + options.maxHeight());
        if (requestLargeVbv) features.add("vbvbig");
        if (requestVbr) features.add("vbr");
        if (requestEncodeQuality == RemotePrefs.ENCODE_QUALITY_HIGH) features.add("eqhigh");
        else if (requestEncodeQuality == RemotePrefs.ENCODE_QUALITY_LOOKAHEAD) features.add("eqlook");
        if (requestUltraLow) features.add("ultralow");
        if (requestNoAudio) features.add("noaudio");
        if (requestLocalCursor) features.add("localcursor");
        if (requestCenterFocus == RemotePrefs.CENTER_FOCUS_STRONG) features.add("cfstrong");
        else if (requestCenterFocus == RemotePrefs.CENTER_FOCUS_CHROMA) features.add("cfchroma");
        if (requestOpus && requestOpusBitrateKbps != RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS)
            features.add("opuskb" + requestOpusBitrateKbps);
        if (requestKeyframeIntervalMs != RemotePrefs.DEFAULT_KEYFRAME_INTERVAL_MS)
            features.add("kfms" + requestKeyframeIntervalMs);
        if (requestGamepadHoldSec == -1) features.add("padholdinf");
        else if (requestGamepadHoldSec > 0) features.add("padhold" + requestGamepadHoldSec);
        if (!requestUltraLow && options.requiresFractionalBitrate()) features.add("kbps" + options.bitrateKbps());

        String quality = options.height() + "\n" + options.fps() + "\n" + options.legacyBitrateMbps();
        if (!features.isEmpty() || options.monitor() >= 0) quality += "\n" + options.monitor();
        if (!features.isEmpty()) quality += "\n" + String.join("+", features);
        return new Hello(quality, !features.isEmpty());
    }

    record Ready(int width, int height, int audioRate, int fps, int monitorCount,
                 int activeMonitor, int videoCodec, boolean adaptive, boolean opus, boolean opus5,
                 boolean udpPcm, boolean subframes, boolean localCursor,
                 UdpMediaReceiver.Config udpConfig, String altUdpHost, boolean fecSplit,
                 boolean adaptiveFec, boolean udpInput, String bluetoothAddress, String wolMacAddress,
                 List<String> monitorNames) {
        void requireHevcSupport(boolean available) throws IOException {
            if (videoCodec == StreamMedia.CODEC_HEVC && !available)
                throw new IOException("HEVC " + width + "×" + height + " @" + fps
                        + " のデコーダーが見つかりません。H.264を試してください");
        }
    }

    static List<String> parseMonitorList(String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        var result = new ArrayList<String>();
        for (String part : raw.split("\\|", -1)) {
            String clean = part.replaceAll("[\\p{Cntrl}]", "").trim();
            if (!clean.isEmpty()) result.add(clean);
            if (result.size() >= 8) break;
        }
        return result.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(result);
    }

    Ready parseReady(String response, boolean hasHevcDecoder) throws IOException {
        Ready settings = parseSettings(response);
        settings.requireHevcSupport(hasHevcDecoder);
        return settings;
    }

    Ready parseSettings(String response) throws IOException {
        String[] fields = response.split("\n");
        if (fields.length != 5 && fields.length < 7) throw new IOException("配信設定が無効です");
        int width, height, audioRate, channels, fps;
        try {
            width = Integer.parseInt(fields[0]);
            height = Integer.parseInt(fields[1]);
            audioRate = Integer.parseInt(fields[2]);
            channels = Integer.parseInt(fields[3]);
            fps = Integer.parseInt(fields[4]);
        } catch (NumberFormatException error) {
            throw new IOException("配信設定の数値が無効です", error);
        }
        int videoCodec = StreamMedia.CODEC_H264;
        if (fields.length >= 8) {
            switch (fields[7]) {
                case "av1" -> videoCodec = StreamMedia.CODEC_AV1;
                case "hevc" -> videoCodec = StreamMedia.CODEC_HEVC;
                case "h264" -> videoCodec = StreamMedia.CODEC_H264;
                default -> throw new IOException("未知の映像コーデックです");
            }
        }

        boolean adaptive = false, opus = false, opus5 = false, udpPcm = false, rumble = false, subframes = false, localCursor = false;
        UdpMediaReceiver.Config udpConfig = null;
        String altUdpHost = null;
        boolean fecSplit = false;
        boolean adaptiveFec = false;
        boolean udpInput = false;
        if (fields.length >= 9 && !fields[8].isEmpty()) {
            String featureLine = fields[8];
            // Extract trailing udp=... token first so legacy standard-Base64 keys containing '+' cannot split it.
            int udpIdx = featureLine.startsWith("udp=") ? 0 : featureLine.indexOf("+udp=");
            if (udpIdx >= 0) {
                int valueStart = udpIdx == 0 ? 4 : udpIdx + 5;
                udpConfig = UdpMediaReceiver.Config.parse(featureLine.substring(valueStart));
                featureLine = udpIdx == 0 ? "" : featureLine.substring(0, udpIdx);
            }
            if (!featureLine.isEmpty()) {
                for (String token : featureLine.split("\\+")) {
                    if (token.equals("abr")) adaptive = true;
                    else if (token.equals("opus")) opus = true;
                    else if (token.equals("opus5")) { opus = true; opus5 = true; }
                    else if (token.equals("udppcm")) udpPcm = true;
                    else if (token.equals("rumble")) rumble = true;
                    else if (token.equals("subframe")) subframes = true;
                    else if (token.equals("localcursor")) localCursor = true;
                    else if (token.equals("fecsplit")) fecSplit = true;
                    else if (token.equals("adfec")) adaptiveFec = true;
                    else if (token.equals("udpinput")) udpInput = true;
                    else if (token.startsWith("altudp=")) {
                        String candidate = token.substring("altudp=".length());
                        if (!Wire.validIp(candidate)) throw new IOException("副経路のIPv4が無効です");
                        altUdpHost = candidate;
                    }
                    else if (!token.isEmpty()) throw new IOException("配信オプションが無効です");
                }
            }
        }

        boolean codecAllowed = videoCodec == StreamMedia.CODEC_H264
                || (videoCodec == StreamMedia.CODEC_AV1 && requestedCodec == StreamMedia.CODEC_AV1)
                || (videoCodec == StreamMedia.CODEC_HEVC && (requestedCodec == StreamMedia.CODEC_HEVC
                        || requestedCodec == StreamMedia.CODEC_AV1));

        if (width < 2 || width > 2560 || height < 2 || height > 1440 ||
                !isValidFps(fps) ||
                !codecAllowed ||
                (adaptive && !requestAdaptive) ||
                (opus && !requestOpus) ||
                (opus5 && !requestOpus5) ||
                (udpPcm && (!requestUdpPcm || opus)) ||
                (udpConfig != null && !requestUdp) ||
                (altUdpHost != null && !requestDualUdp) ||
                (fecSplit && (!requestFecSplit || altUdpHost == null || udpConfig == null)) ||
                (rumble && !requestRumble) ||
                (subframes && !requestSubframes) ||
                (localCursor && !requestLocalCursor) ||
                !((audioRate == 0 && channels == 0) || (audioRate == 48000 && channels == 2)))
            throw new IOException("配信設定が無効です");
        int monitorCount, activeMonitor;
        try {
            monitorCount = fields.length >= 7 ? Math.max(1, Integer.parseInt(fields[5])) : 1;
            activeMonitor = fields.length >= 7 ? Math.max(0, Integer.parseInt(fields[6])) : 0;
        } catch (NumberFormatException error) {
            throw new IOException("モニター情報が無効です", error);
        }
        // Issue #34 & #46: optional key=value trailing lines starting at field 9.
        // Old hosts never send them; malformed values are ignored, never fatal.
        String bluetoothAddress = null;
        String wolMacAddress = null;
        List<String> monitorNames = Collections.emptyList();
        for (int i = 9; i < fields.length; i++) {
            if (fields[i].startsWith("btaddr=")) {
                String candidate = fields[i].substring("btaddr=".length());
                if (BluetoothAdapter.checkBluetoothAddress(candidate)) bluetoothAddress = candidate;
            } else if (fields[i].startsWith("wolmac=")) {
                String candidate = WakeOnLan.normalizeMac(fields[i].substring("wolmac=".length()));
                if (!candidate.isEmpty()) wolMacAddress = candidate;
            } else if (fields[i].startsWith("monitors=")) {
                monitorNames = parseMonitorList(fields[i].substring("monitors=".length()));
            }
        }
        return new Ready(width, height, audioRate, fps, monitorCount, activeMonitor,
                videoCodec, adaptive, opus, opus5, udpPcm, subframes, localCursor, udpConfig, altUdpHost, fecSplit, adaptiveFec, udpInput,
                bluetoothAddress, wolMacAddress, monitorNames);
    }

    static boolean isValidFps(int fps) {
        return fps == 15 || fps == 20 || fps == 24 || fps == 30
                || fps == 40 || fps == 60 || fps == 90 || fps == 120;
    }
}
