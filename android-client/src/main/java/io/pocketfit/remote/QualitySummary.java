package io.pocketfit.remote;

import java.util.Locale;

/**
 * Pure bandwidth/data-usage estimation and human-readable summary formatting
 * for quality profiles (extracted from RemotePrefs).
 */
final class QualitySummary {
    private QualitySummary() { }

    static double estimateTotalMbps(RemotePrefs.QualityProfile p, boolean isUsb, boolean isDual,
                                    boolean fecSplit, boolean noAudio, int opusBitrateKbps) {
        double videoMbps = p.bitrateKbps() / 1000.0;
        double opusMbps = Math.max(24, Math.min(256, opusBitrateKbps)) / 1000.0;
        double audioMbps = noAudio ? 0.0 : (p.preferOpus() ? opusMbps : 1.536);
        double overhead = (isUsb || !p.preferUdp()) ? 1.04
                : (isDual && !fecSplit) ? 2.25
                : 1.15;
        return (videoMbps + audioMbps) * overhead;
    }

    static String formatDataUsageCompact(RemotePrefs.QualityProfile p, boolean isUsb, boolean isDual,
                                         boolean fecSplit, boolean noAudio, int opusBitrateKbps) {
        double gbPerHour = estimateTotalMbps(p, isUsb, isDual, fecSplit, noAudio, opusBitrateKbps) * 0.45;
        if (gbPerHour < 1.0) {
            return String.format(Locale.US, "約 %d MB/h", Math.round(gbPerHour * 1000.0));
        }
        return String.format(Locale.US, "約 %.1f GB/h", gbPerHour);
    }

    static String formatProfileLine(String label, RemotePrefs.QualityProfile p, boolean dual,
                                    boolean noAudio, int opusKbps) {
        String codec = StreamMedia.codecName(p.videoCodec())
                + (p.videoCodec() == StreamMedia.CODEC_H264 ? "" : "優先");
        String rateTag = RemotePrefs.formatBitrateMbps(p.bitrateKbps());
        String audioTag = noAudio ? "無音"
                : (p.preferOpus()
                        ? (opusKbps != RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS ? "Opus " + opusKbps + "k" : "Opus")
                        : "PCM");
        String udpTag = dual ? "/UDP×2・FEC分離" : (p.preferUdp() ? "/UDP" : "");
        String abrTag = p.adaptiveBitrate() ? " ABR" : "";
        String bufTag = noAudio ? "" : (" " + p.audioBufferMs() + "ms");
        return label + ": " + p.height() + "p / " + p.fps() + " FPS / " + rateTag
                + " · " + codec + " · " + audioTag + udpTag + abrTag + bufTag;
    }

    static String formatAllProfiles(RemotePrefs prefs) {
        var single = prefs.singleProfile();
        boolean mute = prefs.noAudio();
        int opusKbps = prefs.opusBitrateKbps();
        return formatProfileLine("USB", prefs.usbProfile(), false, mute, opusKbps) + "\n"
                + formatProfileLine("1回線", single, false, mute, opusKbps)
                + " · " + formatDataUsageCompact(single, false, false, false, mute, opusKbps) + "\n"
                + formatProfileLine("2回線", prefs.dualProfile(), true, mute, opusKbps);
    }
}
