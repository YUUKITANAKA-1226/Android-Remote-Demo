package io.pocketfit.remote;

import android.content.Context;
import android.content.SharedPreferences;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class RemotePrefs {
    private static final String PREFS_NAME = "settings";
    private static final String KEY_BLUETOOTH_PC = "bluetooth_pc";
    private static final String KEY_RFCOMM_LAST_PC = "rfcomm_last_pc";
    private static final String KEY_RFCOMM_PCS = "rfcomm_pcs";
    static final String KEY_RFCOMM_INPUT = "rfcomm_input";
    static final String KEY_PREFER_LAN_INPUT = "prefer_lan_input";
    static final String KEY_MINI_STATS = "mini_stats";
    static final String KEY_MODE_BADGE = "mode_badge";
    static final String KEY_LAST_PC = "last_pc";
    static final String KEY_HOSTS = "hosts";
    static final String KEY_HEIGHT = "height";
    static final String KEY_FPS = "fps";
    static final String KEY_BITRATE = "bitrate";
    static final String KEY_VOLUME = "volume";
    static final String KEY_MONITOR = "monitor";
    static final String KEY_VIDEO_CODEC = "video_codec";
    static final String KEY_PREFER_HEVC_LEGACY = "prefer_hevc";
    static final String KEY_ADAPTIVE_BITRATE = "adaptive_bitrate";
    static final String KEY_PREFER_OPUS = "prefer_opus";
    static final String KEY_PREFER_UDP = "prefer_udp";
    static final String KEY_PREFER_SUBFRAMES = "prefer_subframes";
    static final String KEY_LOCAL_CURSOR = "local_cursor";
    static final String KEY_DUAL_HEIGHT = "dual_height";
    static final String KEY_DUAL_FPS = "dual_fps";
    static final String KEY_DUAL_BITRATE = "dual_bitrate";
    static final String KEY_DUAL_VIDEO_CODEC = "dual_video_codec";
    static final String KEY_DUAL_PREFER_OPUS = "dual_prefer_opus";
    static final String KEY_DUAL_ADAPTIVE_BITRATE = "dual_adaptive_bitrate";
    static final String KEY_DUAL_AUDIO_BUFFER_MS = "dual_audio_buffer_ms";
    static final String KEY_WIFI_MODE = "wifi_mode";
    static final String KEY_DUAL_WIFI_LEGACY = "dual_wifi";
    static final String KEY_HOTSPOT_SSID = "hotspot_ssid";
    static final String KEY_HOTSPOT_PASS = "hotspot_pass";
    static final String KEY_HOTSPOT_WPA3 = "hotspot_wpa3";
    // インターネットモード（設計書 4.）：PC ごとの設定。tailscale_ip はホストの Tailscale IP。
    static final String KEY_INTERNET_MODE = "internet_mode";
    static final String KEY_TAILSCALE_IP = "tailscale_ip";
    private static final String KEY_WOL_RELAY_FP = "wol_relay_fp";
    static final String KEY_ULTRA_LOW = "ultra_low";
    static final String KEY_NO_AUDIO = "no_audio";
    static final int WIFI_MODE_NORMAL = 0;
    static final int WIFI_MODE_HOTSPOT_ONLY = 1;
    static final int WIFI_MODE_DUAL = 2;
    static final int WIFI_MODE_FEC_SPLIT = 3;

    static boolean isDualWifiMode(int mode) {
        return mode == WIFI_MODE_DUAL || mode == WIFI_MODE_FEC_SPLIT;
    }
    static final String KEY_AUDIO_BUFFER_MS = "audio_buffer_ms";
    static final String KEY_PREFER_AUDIO_LEGACY = "prefer_audio";
    static final String KEY_RUMBLE = "rumble";
    static final String KEY_UDP_INPUT = "udp_input";
    static final String KEY_SPEED = "speed";
    static final String KEY_ACCEL = "accel";
    static final String KEY_DEAD = "dead";
    static final String KEY_INVERT = "invert";
    static final String KEY_SWAP = "swap";
    static final String KEY_MODE_CHORD_GRACE_MS = "mode_chord_grace_ms";
    static final int DEFAULT_MODE_CHORD_GRACE_MS = 45;
    static final int MAX_MODE_CHORD_GRACE_MS = 150;
    static final String KEY_RT_BINARY = "rt_binary";
    static final String KEY_RT_THRESHOLD_PERCENT = "rt_threshold_percent";
    static final int DEFAULT_RT_THRESHOLD_PERCENT = 60;
    static final int MAX_RT_THRESHOLD_PERCENT = 99;

    enum TuningSetting {
        DECODE_FIRST_WAIT_US("decode_first_wait_us", 2_000, 0, 10_000),
        DECODE_RETRY_DEADLINE_FRAMES("decode_retry_deadline_frames", 1, 0, 2, true),
        DECODE_RETRY_MAX("decode_retry_max", 1, 0, 3),
        AUDIO_GAP_WAIT_MS("audio_gap_wait_ms", 4, 0, 20),
        AUDIO_MAX_FORWARD_PACKETS("audio_max_forward_packets", 3, 1, 8),
        KEYFRAME_THROTTLE_MS("keyframe_throttle_ms", 1_500, 250, 10_000),
        REORDER_GRACE_MS("reorder_grace_ms", -1, 1, 50),
        VIDEO_QUEUE_CAPACITY("video_queue_capacity", 2, 1, 4),
        MAX_REFRESH_RATE("max_refresh_rate", 1, 0, 1),
        USE_AAUDIO("use_aaudio", 1, 0, 1),
        // GL upscale mode (Issue #35, GlVideoRenderer): 0 = direct display,
        // 1 = bicubic, 2 = FSR 1, 3 = SGSR 1. Default is direct; the dynamic
        // resolution path auto-enables FSR 1 for the session when the
        // resolution drops and this is still direct (step 4).
        USE_GL_RENDER("use_gl_render", 0, 0, 3),
        USE_INTERPOLATION("use_interpolation", 0, 0, 1),
        LARGE_VBV_BUFFER("large_vbv_buffer", 0, 0, 1);

        final String key;
        final int defaultValue, min, max;
        final boolean fractional;

        TuningSetting(String key, int defaultValue, int min, int max) {
            this(key, defaultValue, min, max, false);
        }

        TuningSetting(String key, int defaultValue, int min, int max, boolean fractional) {
            this.key = key;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
            this.fractional = fractional;
        }

        private double clamp(double value) {
            if (!Double.isFinite(value) || (!fractional && value != Math.rint(value))) return defaultValue;
            if (this == REORDER_GRACE_MS && value == -1) return -1;
            return Math.max(min, Math.min(max, value));
        }

        double read(Map<String, ?> values) {
            return values.get(key) instanceof Number number ? clamp(number.doubleValue()) : defaultValue;
        }

        String format(double value) {
            return fractional ? Float.toString((float) value) : Integer.toString((int) value);
        }

        void write(SharedPreferences.Editor editor, String text) {
            write(editor, text, key);
        }

        void write(SharedPreferences.Editor editor, String text, String targetKey) {
            double value = defaultValue;
            try {
                var input = fractional ? new BigDecimal(text.trim().replace(',', '.'))
                        : new BigDecimal(new BigInteger(text.trim()));
                value = this == REORDER_GRACE_MS && input.compareTo(BigDecimal.valueOf(-1)) == 0
                        ? -1 : input.max(BigDecimal.valueOf(min)).min(BigDecimal.valueOf(max)).doubleValue();
            } catch (NumberFormatException ignored) { }
            if (fractional) editor.putFloat(targetKey, (float) value);
            else editor.putInt(targetKey, (int) value);
        }
    }

    record StreamTuning(int decodeFirstWaitUs, double decodeRetryDeadlineFrames, int decodeRetryMax,
                        int audioGapWaitMs, int audioMaxForwardPackets, int keyframeThrottleMs,
                        int reorderGraceMs, int videoQueueCapacity, boolean maxRefreshRate, boolean useAAudio,
                        int glUpscaleMode, boolean useInterpolation, boolean largeVbvBuffer) { }

    StreamTuning streamTuning() {
        var values = effectiveTuningValues();
        return new StreamTuning(
                (int) TuningSetting.DECODE_FIRST_WAIT_US.read(values),
                TuningSetting.DECODE_RETRY_DEADLINE_FRAMES.read(values),
                (int) TuningSetting.DECODE_RETRY_MAX.read(values),
                (int) TuningSetting.AUDIO_GAP_WAIT_MS.read(values),
                (int) TuningSetting.AUDIO_MAX_FORWARD_PACKETS.read(values),
                (int) TuningSetting.KEYFRAME_THROTTLE_MS.read(values),
                (int) TuningSetting.REORDER_GRACE_MS.read(values),
                (int) TuningSetting.VIDEO_QUEUE_CAPACITY.read(values),
                ((int) TuningSetting.MAX_REFRESH_RATE.read(values)) != 0,
                ((int) TuningSetting.USE_AAUDIO.read(values)) != 0,
                (int) TuningSetting.USE_GL_RENDER.read(values),
                ((int) TuningSetting.USE_INTERPOLATION.read(values)) != 0,
                ((int) TuningSetting.LARGE_VBV_BUFFER.read(values)) != 0);
    }

    private final SharedPreferences prefs;

    // Per-PC settings: when a registered host is active, the quality profiles, monitor,
    // Wi-Fi mode, hotspot config and tuning values are stored under fingerprint-suffixed
    // keys and fall back to the global keys. Input settings, volume and subframe
    // preference stay global. The active fingerprint is in-memory only and is set by
    // MainActivity whenever the selected host changes.
    private String activeFingerprint = "";

    void setActiveHostFingerprint(String fingerprint) {
        activeFingerprint = Wire.normalizeFingerprint(fingerprint);
    }

    private String pcSuffix() {
        if (activeFingerprint.isEmpty() || !isRegistered(activeFingerprint)) return null;
        return "_" + activeFingerprint.substring(0, Math.min(16, activeFingerprint.length()));
    }

    private String pcKey(String base) {
        String suffix = pcSuffix();
        return suffix == null ? null : base + suffix;
    }

    private boolean containsPc(String key) {
        String pk = pcKey(key);
        return (pk != null && prefs.contains(pk)) || prefs.contains(key);
    }

    private int getIntPc(String key, int def) {
        String pk = pcKey(key);
        if (pk != null && prefs.contains(pk)) return prefs.getInt(pk, def);
        return prefs.getInt(key, def);
    }

    private boolean getBoolPc(String key, boolean def) {
        String pk = pcKey(key);
        if (pk != null && prefs.contains(pk)) return prefs.getBoolean(pk, def);
        return prefs.getBoolean(key, def);
    }

    private String getStringPc(String key, String def) {
        String pk = pcKey(key);
        if (pk != null && prefs.contains(pk)) return prefs.getString(pk, def);
        return prefs.getString(key, def);
    }

    private void putIntPc(SharedPreferences.Editor editor, String key, int value) {
        String pk = pcKey(key);
        editor.putInt(pk != null ? pk : key, value);
    }

    private void putBoolPc(SharedPreferences.Editor editor, String key, boolean value) {
        String pk = pcKey(key);
        editor.putBoolean(pk != null ? pk : key, value);
    }

    private void putStringPc(SharedPreferences.Editor editor, String key, String value) {
        String pk = pcKey(key);
        editor.putString(pk != null ? pk : key, value);
    }

    String tuningKey(TuningSetting setting) {
        String pk = pcKey(setting.key);
        return pk != null ? pk : setting.key;
    }

    Map<String, ?> effectiveTuningValues() {
        var all = prefs.getAll();
        var values = new HashMap<String, Object>(all);
        for (var setting : TuningSetting.values()) {
            String pk = pcKey(setting.key);
            if (pk != null && all.containsKey(pk)) values.put(setting.key, all.get(pk));
        }
        return values;
    }

    String activePcLabel() {
        if (pcSuffix() == null) return "";
        for (String ip : savedHosts()) {
            if (activeFingerprint.equals(fingerprintForHost(ip))) return ip;
        }
        return "指紋 " + activeFingerprint.substring(0, Math.min(8, activeFingerprint.length())) + "…";
    }

    private static final String[] PC_SCOPED_KEYS = {
            KEY_HEIGHT, KEY_FPS, KEY_BITRATE, KEY_VIDEO_CODEC, KEY_PREFER_HEVC_LEGACY,
            KEY_PREFER_OPUS, KEY_PREFER_UDP, KEY_ADAPTIVE_BITRATE, KEY_AUDIO_BUFFER_MS,
            KEY_PREFER_AUDIO_LEGACY, KEY_DUAL_HEIGHT, KEY_DUAL_FPS, KEY_DUAL_BITRATE,
            KEY_DUAL_VIDEO_CODEC, KEY_DUAL_PREFER_OPUS, KEY_DUAL_ADAPTIVE_BITRATE,
            KEY_DUAL_AUDIO_BUFFER_MS, KEY_MONITOR, KEY_WIFI_MODE, KEY_DUAL_WIFI_LEGACY,
            KEY_HOTSPOT_SSID, KEY_HOTSPOT_PASS, KEY_HOTSPOT_WPA3,
            KEY_INTERNET_MODE, KEY_TAILSCALE_IP, KEY_ULTRA_LOW, KEY_NO_AUDIO,
    };

    boolean hasPcSettings() {
        String suffix = pcSuffix();
        if (suffix == null) return false;
        for (String base : PC_SCOPED_KEYS) if (prefs.contains(base + suffix)) return true;
        for (var setting : TuningSetting.values()) if (prefs.contains(setting.key + suffix)) return true;
        return false;
    }

    void clearPcSettings() {
        String suffix = pcSuffix();
        if (suffix == null) return;
        var editor = prefs.edit();
        for (String base : PC_SCOPED_KEYS) editor.remove(base + suffix);
        for (var setting : TuningSetting.values()) editor.remove(setting.key + suffix);
        editor.apply();
    }

    RemotePrefs(Context context) {
        this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
    }

    private RemotePrefs(SharedPreferences prefs) { this.prefs = prefs; }

    SharedPreferences raw() { return prefs; }

    String bluetoothPc() { return prefs.getString(KEY_BLUETOOTH_PC, ""); }
    void setBluetoothPc(String address) { prefs.edit().putString(KEY_BLUETOOTH_PC, address).apply(); }

    String lastRfcommPc() { return prefs.getString(KEY_RFCOMM_LAST_PC, ""); }

    Set<String> savedRfcommPcs() {
        return new HashSet<>(prefs.getStringSet(KEY_RFCOMM_PCS, Collections.emptySet()));
    }

    void rememberRfcommPc(String address) {
        var savedPcs = savedRfcommPcs();
        savedPcs.add(address);
        prefs.edit().putStringSet(KEY_RFCOMM_PCS, savedPcs).putString(KEY_RFCOMM_LAST_PC, address).apply();
    }

    boolean rfcommInput() { return prefs.getBoolean(KEY_RFCOMM_INPUT, true); }
    void setRfcommInput(boolean enabled) { prefs.edit().putBoolean(KEY_RFCOMM_INPUT, enabled).apply(); }

    boolean preferLanInput() { return prefs.getBoolean(KEY_PREFER_LAN_INPUT, false); }
    void setPreferLanInput(boolean enabled) { prefs.edit().putBoolean(KEY_PREFER_LAN_INPUT, enabled).apply(); }

    boolean miniStats() { return prefs.getBoolean(KEY_MINI_STATS, false); }
    void setMiniStats(boolean enabled) { prefs.edit().putBoolean(KEY_MINI_STATS, enabled).apply(); }
    boolean modeBadge() { return prefs.getBoolean(KEY_MODE_BADGE, true); }
    void setModeBadge(boolean enabled) { prefs.edit().putBoolean(KEY_MODE_BADGE, enabled).apply(); }

    boolean rumble() { return prefs.getBoolean(KEY_RUMBLE, false); }

    boolean udpInput() { return prefs.getBoolean(KEY_UDP_INPUT, true); }

    String lastPc() { return prefs.getString(KEY_LAST_PC, ""); }
    String fingerprintForHost(String ip) { return Wire.normalizeFingerprint(prefs.getString("pin_for_" + ip, "")); }

    Set<String> savedHosts() {
        return new HashSet<>(prefs.getStringSet(KEY_HOSTS, Collections.emptySet()));
    }

    boolean isRegistered(String fingerprintId) {
        return fingerprintId != null && !fingerprintId.isEmpty() && prefs.getBoolean("registered_" + fingerprintId, false);
    }

    void markRegistered(String fingerprintId) {
        prefs.edit().putBoolean("registered_" + fingerprintId, true).apply();
    }

    void clearRegistered(String fingerprintId) {
        prefs.edit().remove("registered_" + fingerprintId).apply();
    }

    void rememberHost(String ip, String fingerprintId) {
        if (Wire.USB_LOOPBACK_HOST.equals(ip)) return;
        var hosts = savedHosts();
        hosts.add(ip);
        prefs.edit()
                .putString(KEY_LAST_PC, ip)
                .putString("pin_for_" + ip, fingerprintId)
                .putStringSet(KEY_HOSTS, hosts)
                .apply();
    }

    String wolMacForHost(String ip, String fingerprintId) {
        String fp = Wire.normalizeFingerprint(fingerprintId);
        if (!fp.isEmpty()) {
            String byFp = WakeOnLan.normalizeMac(prefs.getString("wol_mac_fp_" + fp, ""));
            if (!byFp.isEmpty()) return byFp;
        }
        if (ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip)) {
            return WakeOnLan.normalizeMac(prefs.getString("wol_mac_ip_" + ip, ""));
        }
        return "";
    }

    void saveWolMac(String ip, String fingerprintId, String rawMac) {
        String normalized = WakeOnLan.normalizeMac(rawMac);
        String fp = Wire.normalizeFingerprint(fingerprintId);
        boolean hasIp = ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip);
        var editor = prefs.edit();
        if (normalized.isEmpty()) {
            if (!fp.isEmpty()) editor.remove("wol_mac_fp_" + fp);
            if (hasIp) editor.remove("wol_mac_ip_" + ip);
        } else {
            if (!fp.isEmpty()) editor.putString("wol_mac_fp_" + fp, normalized);
            if (hasIp) editor.putString("wol_mac_ip_" + ip, normalized);
        }
        editor.apply();
    }

    String hostNameForHost(String ip, String fingerprintId) {
        String fp = Wire.normalizeFingerprint(fingerprintId);
        if (!fp.isEmpty()) {
            String byFp = prefs.getString("host_name_fp_" + fp, "").trim();
            if (!byFp.isEmpty()) return byFp;
        }
        if (ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip)) {
            return prefs.getString("host_name_ip_" + ip, "").trim();
        }
        return "";
    }

    void saveHostName(String ip, String fingerprintId, String hostName) {
        if (hostName == null) return;
        String clean = hostName.replaceAll("[\\p{Cntrl}]", "").trim();
        if (clean.isEmpty()) return;
        String fp = Wire.normalizeFingerprint(fingerprintId);
        boolean hasIp = ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip);
        var editor = prefs.edit();
        if (!fp.isEmpty()) editor.putString("host_name_fp_" + fp, clean);
        if (hasIp) editor.putString("host_name_ip_" + ip, clean);
        editor.apply();
    }

    List<String> monitorNamesForHost(String ip, String fingerprintId) {
        String fp = Wire.normalizeFingerprint(fingerprintId);
        if (!fp.isEmpty()) {
            String byFp = prefs.getString("host_monitors_fp_" + fp, "");
            if (!byFp.isEmpty()) return MediaOffer.parseMonitorList(byFp);
        }
        if (ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip)) {
            String byIp = prefs.getString("host_monitors_ip_" + ip, "");
            if (!byIp.isEmpty()) return MediaOffer.parseMonitorList(byIp);
        }
        return Collections.emptyList();
    }

    void saveMonitorNames(String ip, String fingerprintId, List<String> names) {
        if (names == null || names.isEmpty()) return;
        String joined = String.join("|", names);
        if (joined.isEmpty()) return;
        String fp = Wire.normalizeFingerprint(fingerprintId);
        boolean hasIp = ip != null && !ip.isEmpty() && !Wire.USB_LOOPBACK_HOST.equals(ip);
        var editor = prefs.edit();
        if (!fp.isEmpty()) editor.putString("host_monitors_fp_" + fp, joined);
        if (hasIp) editor.putString("host_monitors_ip_" + ip, joined);
        editor.apply();
    }

    static String formatMonitorLabel(int index, List<String> names) {
        if (index < 0) return "PC設定";
        if (names != null && index < names.size()) {
            String name = names.get(index);
            if (name != null && !name.isEmpty()) return name;
        }
        return "モニター" + (index + 1);
    }

    static String formatMonitorShortName(int index, List<String> names) {
        String full = formatMonitorLabel(index, names);
        int sep = full.indexOf(" · ");
        String base = sep > 0 ? full.substring(0, sep).trim() : full;
        return base.length() > 14 ? base.substring(0, 14) + "…" : base;
    }

    static final int MIN_BITRATE_KBPS = 500;
    static final int MAX_BITRATE_KBPS = 50_000;
    static final int BITRATE_STEP_KBPS = 500;

    static int clampBitrateKbps(int kbps) {
        int clamped = Math.max(MIN_BITRATE_KBPS, Math.min(MAX_BITRATE_KBPS, kbps));
        int stepped = ((clamped + BITRATE_STEP_KBPS / 2) / BITRATE_STEP_KBPS) * BITRATE_STEP_KBPS;
        return Math.max(MIN_BITRATE_KBPS, Math.min(MAX_BITRATE_KBPS, stepped));
    }

    // Stored values 1..50 are legacy integer Mbps; 500..50000 are integer kbps (Issue #59).
    static int normalizeStoredBitrateKbps(int stored, int defaultKbps) {
        if (stored >= 1 && stored <= 50) return stored * 1000;
        if (stored >= MIN_BITRATE_KBPS && stored <= MAX_BITRATE_KBPS) return clampBitrateKbps(stored);
        return clampBitrateKbps(defaultKbps);
    }

    static String formatBitrateMbps(int kbps) {
        int norm = clampBitrateKbps(kbps);
        if (norm % 1000 == 0) return (norm / 1000) + " Mbps";
        return String.format(java.util.Locale.US, "%.1f Mbps", norm / 1000.0);
    }

    static int vbrMaxBitrateKbps(int avgKbps) {
        return Math.min(MAX_BITRATE_KBPS, Math.max(avgKbps * 3, avgKbps + 1000));
    }

    record QualityProfile(int height, int fps, int bitrateKbps, int videoCodec,
                          boolean preferOpus, boolean preferUdp, boolean adaptiveBitrate, int audioBufferMs) {
        QualityProfile {
            bitrateKbps = normalizeStoredBitrateKbps(bitrateKbps, 20_000);
        }

        int bitrate() {
            return Math.max(1, Math.min(50, (bitrateKbps + 500) / 1000));
        }

        QualityProfile withQuality(int height, int fps, int bitrateMbps) {
            int kbps = bitrateMbps <= 50 ? bitrateMbps * 1000 : bitrateMbps;
            return new QualityProfile(height, fps, kbps, videoCodec, preferOpus, preferUdp, adaptiveBitrate, audioBufferMs);
        }
    }

    static QualityProfile lowLatencyProfile() {
        return new QualityProfile(
                1080, 60, 25_000, defaultVideoCodec(),
                true, true, false, StreamAudio.DEFAULT_VIDEO_PRIORITY_MS);
    }

    static QualityProfile mobileDataSaverProfile() {
        return new QualityProfile(
                720, 30, 2_000, defaultVideoCodec(),
                true, true, true, StreamAudio.DEFAULT_BALANCED_MS);
    }

    static QualityProfile ultraDataSaverProfile() {
        return new QualityProfile(
                540, 30, 1_000, defaultVideoCodec(),
                true, true, true, StreamAudio.DEFAULT_BALANCED_MS);
    }

    static QualityProfile extremeDataSaverProfile() {
        return new QualityProfile(
                480, 30, 500, defaultVideoCodec(),
                true, true, true, StreamAudio.DEFAULT_BALANCED_MS);
    }

    static double estimateTotalMbps(QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                                    boolean ultraLow, boolean noAudio) {
        return estimateTotalMbps(p, isUsb, isDual, fecSplit, ultraLow, noAudio,
                ultraLow ? 48 : DEFAULT_OPUS_BITRATE_KBPS);
    }

    static double estimateTotalMbps(QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                                    boolean ultraLow, boolean noAudio, int opusBitrateKbps) {
        double videoMbps = (!isUsb && ultraLow) ? 0.5 : (p.bitrateKbps() / 1000.0);
        double opusMbps = Math.max(24, Math.min(256, opusBitrateKbps)) / 1000.0;
        double audioMbps = noAudio ? 0.0 : (p.preferOpus() ? ((!isUsb && ultraLow) ? 0.048 : opusMbps) : 1.536);
        double overhead = (isUsb || !p.preferUdp()) ? 1.04
                : (isDual && !fecSplit) ? 2.25
                : 1.15;
        return (videoMbps + audioMbps) * overhead;
    }

    static String formatDataUsageCompact(QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                                         boolean ultraLow, boolean noAudio) {
        return formatDataUsageCompact(p, isUsb, isDual, fecSplit, ultraLow, noAudio,
                ultraLow ? 48 : DEFAULT_OPUS_BITRATE_KBPS);
    }

    static String formatDataUsageCompact(QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                                         boolean ultraLow, boolean noAudio, int opusBitrateKbps) {
        double gbPerHour = estimateTotalMbps(p, isUsb, isDual, fecSplit, ultraLow, noAudio, opusBitrateKbps) * 0.45;
        if (gbPerHour < 1.0) {
            return String.format(java.util.Locale.US, "約 %d MB/h", Math.round(gbPerHour * 1000.0));
        }
        return String.format(java.util.Locale.US, "約 %.1f GB/h", gbPerHour);
    }

    static String formatDataUsageDetail(QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                                        boolean variableHint, boolean ultraLow, boolean noAudio) {
        double mbps = estimateTotalMbps(p, isUsb, isDual, fecSplit, ultraLow, noAudio);
        long mbPer10Min = Math.round(mbps * 75.0);
        double gbPerHour = mbps * 0.45;
        String perHour = gbPerHour < 1.0
                ? String.format(java.util.Locale.US, "約 %d MB", Math.round(gbPerHour * 1000.0))
                : String.format(java.util.Locale.US, "約 %.1f GB", gbPerHour);
        String modeNote = (!isUsb && ultraLow)
                ? (noAudio ? "［極限 0.5Mbps・無音］" : "［極限 0.5Mbps＋Opus 48k］")
                : (noAudio ? "［無音］" : "");
        String suffix = variableHint ? "（CQP/ABR有効時は上限目安・静止画ではさらに減ります）" : "";
        return String.format(java.util.Locale.US, "通信量目安%s：10分 約 %d MB ／ 1時間 %s%s", modeNote, mbPer10Min, perHour, suffix);
    }

    static QualityProfile recommendedDualProfile() {
        return new QualityProfile(
                1080, 90, 30_000, defaultVideoCodec(),
                true, true, false, StreamAudio.DEFAULT_VIDEO_PRIORITY_MS);
    }

    private static int defaultVideoCodec() {
        return StreamMedia.findAv1Decoder(1920, 1080, 60) != null ? StreamMedia.CODEC_AV1 : StreamMedia.CODEC_H264;
    }

    private static int validCodecOr(int candidate, int fallback) {
        return (candidate == StreamMedia.CODEC_AV1 || candidate == StreamMedia.CODEC_HEVC || candidate == StreamMedia.CODEC_H264)
                ? candidate : fallback;
    }

    int monitor() { return getIntPc(KEY_MONITOR, -1); }
    void setMonitor(int index) {
        var editor = prefs.edit();
        putIntPc(editor, KEY_MONITOR, index);
        editor.apply();
    }

    int height() { return getIntPc(KEY_HEIGHT, 1080); }
    int fps() { return getIntPc(KEY_FPS, 60); }
    int bitrateKbps() { return normalizeStoredBitrateKbps(getIntPc(KEY_BITRATE, 20_000), 20_000); }
    int bitrate() { return Math.max(1, Math.min(50, (bitrateKbps() + 500) / 1000)); }
    int volume() { return prefs.getInt(KEY_VOLUME, 70); }
    boolean adaptiveBitrate() { return getBoolPc(KEY_ADAPTIVE_BITRATE, false); }
    boolean preferOpus() { return getBoolPc(KEY_PREFER_OPUS, true); }
    boolean preferUdp() { return getBoolPc(KEY_PREFER_UDP, true); }
    boolean preferSubframes() { return prefs.getBoolean(KEY_PREFER_SUBFRAMES, false); }
    boolean localCursor() { return prefs.getBoolean(KEY_LOCAL_CURSOR, false); }
    void setLocalCursor(boolean enabled) { prefs.edit().putBoolean(KEY_LOCAL_CURSOR, enabled).apply(); }

    QualityProfile singleProfile() {
        return new QualityProfile(height(), fps(), bitrateKbps(), videoCodec(),
                preferOpus(), preferUdp(), adaptiveBitrate(), audioBufferMs());
    }

    QualityProfile dualProfile() {
        var rec = recommendedDualProfile();
        int codec = containsPc(KEY_DUAL_VIDEO_CODEC)
                ? validCodecOr(getIntPc(KEY_DUAL_VIDEO_CODEC, rec.videoCodec()), rec.videoCodec())
                : rec.videoCodec();
        int audioMs = containsPc(KEY_DUAL_AUDIO_BUFFER_MS)
                ? StreamAudio.clampBufferMs(getIntPc(KEY_DUAL_AUDIO_BUFFER_MS, rec.audioBufferMs()))
                : rec.audioBufferMs();
        return new QualityProfile(
                getIntPc(KEY_DUAL_HEIGHT, rec.height()),
                getIntPc(KEY_DUAL_FPS, rec.fps()),
                normalizeStoredBitrateKbps(getIntPc(KEY_DUAL_BITRATE, rec.bitrateKbps()), rec.bitrateKbps()),
                codec,
                getBoolPc(KEY_DUAL_PREFER_OPUS, rec.preferOpus()),
                true,
                getBoolPc(KEY_DUAL_ADAPTIVE_BITRATE, rec.adaptiveBitrate()),
                audioMs);
    }

    QualityProfile profileForMode(int wifiMode) {
        return isDualWifiMode(wifiMode) ? dualProfile() : singleProfile();
    }

    // USB negotiates before the peer is known. Older builds used the global single profile.
    QualityProfile usbProfile() {
        var old = new RemotePrefs(prefs).singleProfile();
        return new QualityProfile(prefs.getInt("usb_height", old.height()),
                prefs.getInt("usb_fps", old.fps()),
                normalizeStoredBitrateKbps(prefs.getInt("usb_bitrate", old.bitrateKbps()), old.bitrateKbps()),
                validCodecOr(prefs.getInt("usb_video_codec", old.videoCodec()), old.videoCodec()),
                prefs.getBoolean("usb_opus", old.preferOpus()), false,
                prefs.getBoolean("usb_abr", old.adaptiveBitrate()),
                StreamAudio.clampBufferMs(prefs.getInt("usb_audio_buffer_ms", old.audioBufferMs())));
    }

    void saveQualitySettings(QualityProfile single, QualityProfile dual, QualityProfile usb,
                             int volume, boolean miniStats,
                             boolean preferSubframes, Map<TuningSetting, String> tuning) {
        int sAudio = StreamAudio.clampBufferMs(single.audioBufferMs());
        int dAudio = StreamAudio.clampBufferMs(dual.audioBufferMs());
        var editor = prefs.edit();
        putIntPc(editor, KEY_HEIGHT, single.height());
        putIntPc(editor, KEY_FPS, single.fps());
        putIntPc(editor, KEY_BITRATE, single.bitrateKbps());
        putIntPc(editor, KEY_VIDEO_CODEC, single.videoCodec());
        putBoolPc(editor, KEY_PREFER_HEVC_LEGACY, single.videoCodec() == StreamMedia.CODEC_HEVC);
        putBoolPc(editor, KEY_PREFER_OPUS, single.preferOpus());
        putBoolPc(editor, KEY_PREFER_UDP, single.preferUdp());
        putBoolPc(editor, KEY_ADAPTIVE_BITRATE, single.adaptiveBitrate());
        putIntPc(editor, KEY_AUDIO_BUFFER_MS, sAudio);
        putBoolPc(editor, KEY_PREFER_AUDIO_LEGACY, sAudio >= 75);
        putIntPc(editor, KEY_DUAL_HEIGHT, dual.height());
        putIntPc(editor, KEY_DUAL_FPS, dual.fps());
        putIntPc(editor, KEY_DUAL_BITRATE, dual.bitrateKbps());
        putIntPc(editor, KEY_DUAL_VIDEO_CODEC, dual.videoCodec());
        putBoolPc(editor, KEY_DUAL_PREFER_OPUS, dual.preferOpus());
        putBoolPc(editor, KEY_DUAL_ADAPTIVE_BITRATE, dual.adaptiveBitrate());
        putIntPc(editor, KEY_DUAL_AUDIO_BUFFER_MS, dAudio);
        editor.putInt("usb_height", usb.height()).putInt("usb_fps", usb.fps())
                .putInt("usb_bitrate", usb.bitrateKbps()).putInt("usb_video_codec", usb.videoCodec())
                .putBoolean("usb_opus", usb.preferOpus()).putBoolean("usb_abr", usb.adaptiveBitrate())
                .putInt("usb_audio_buffer_ms", StreamAudio.clampBufferMs(usb.audioBufferMs()));
        editor.putInt(KEY_VOLUME, volume)
                .putBoolean(KEY_MINI_STATS, miniStats)
                .putBoolean(KEY_PREFER_SUBFRAMES, preferSubframes);
        if (tuning != null) tuning.forEach((setting, input) -> setting.write(editor, input, tuningKey(setting)));
        editor.apply();
    }

    void saveTuningSettings(Map<TuningSetting, String> tuning) {
        var editor = prefs.edit();
        tuning.forEach((setting, input) -> setting.write(editor, input, tuningKey(setting)));
        editor.apply();
    }
    int wifiMode() {
        if (containsPc(KEY_WIFI_MODE)) {
            int saved = getIntPc(KEY_WIFI_MODE, WIFI_MODE_NORMAL);
            if (saved == WIFI_MODE_NORMAL || saved == WIFI_MODE_HOTSPOT_ONLY || isDualWifiMode(saved)) return saved;
        }
        return getBoolPc(KEY_DUAL_WIFI_LEGACY, false) ? WIFI_MODE_DUAL : WIFI_MODE_NORMAL;
    }
    void setWifiMode(int mode) {
        var editor = prefs.edit();
        putIntPc(editor, KEY_WIFI_MODE, mode);
        editor.apply();
    }
    String hotspotSsid() { return getStringPc(KEY_HOTSPOT_SSID, ""); }
    void setHotspotSsid(String ssid) {
        var editor = prefs.edit();
        putStringPc(editor, KEY_HOTSPOT_SSID, ssid == null ? "" : ssid.trim());
        editor.apply();
    }

    // インターネットモード（設計書 4.）：PC ごとの設定。ON の場合、制御はホストの
    // Tailscale IP に接続し、LAN 探索・ホットスポット・2回線は使わない。
    boolean internetMode() { return getBoolPc(KEY_INTERNET_MODE, false); }
    void setInternetMode(boolean enabled) {
        var editor = prefs.edit();
        putBoolPc(editor, KEY_INTERNET_MODE, enabled);
        editor.apply();
    }
    String tailscaleIp() { return getStringPc(KEY_TAILSCALE_IP, ""); }
    void setTailscaleIp(String ip) {
        var editor = prefs.edit();
        putStringPc(editor, KEY_TAILSCALE_IP, ip == null ? "" : ip.trim());
        editor.apply();
    }

    String tailscaleIpForFingerprint(String fingerprintId) {
        String fp = Wire.normalizeFingerprint(fingerprintId);
        if (fp.isEmpty() || !isRegistered(fp)) return "";
        String suffix = "_" + fp.substring(0, Math.min(16, fp.length()));
        return prefs.getString(KEY_TAILSCALE_IP + suffix, "").trim();
    }

    String wolRelayFingerprint() { return Wire.normalizeFingerprint(prefs.getString(KEY_WOL_RELAY_FP, "")); }
    void setWolRelayFingerprint(String fingerprintId) {
        prefs.edit().putString(KEY_WOL_RELAY_FP, Wire.normalizeFingerprint(fingerprintId)).apply();
    }

    record RelayCandidate(String fingerprintId, String label, String tailscaleIp) { }

    List<RelayCandidate> wolRelayCandidates(String excludeFingerprint) {
        String excluded = Wire.normalizeFingerprint(excludeFingerprint);
        var byFp = new LinkedHashMap<String, RelayCandidate>();
        for (String ip : savedHosts()) {
            String fp = fingerprintForHost(ip);
            if (fp.isEmpty() || fp.equals(excluded) || !isRegistered(fp) || byFp.containsKey(fp)) continue;
            String tsIp = tailscaleIpForFingerprint(fp);
            if (!Wire.validIp(tsIp)) continue;
            String name = hostNameForHost(ip, fp);
            String label = name.isEmpty() ? tsIp : name + " (" + tsIp + ")";
            byFp.put(fp, new RelayCandidate(fp, label, tsIp));
        }
        return new ArrayList<>(byFp.values());
    }

    RelayCandidate resolveWolRelay(String excludeFingerprint) {
        var candidates = wolRelayCandidates(excludeFingerprint);
        if (candidates.isEmpty()) return null;
        String configured = wolRelayFingerprint();
        if (!configured.isEmpty()) {
            for (var c : candidates) {
                if (c.fingerprintId().equals(configured)) return c;
            }
        }
        return candidates.size() == 1 ? candidates.get(0) : null;
    }
    String hotspotPass() { return getStringPc(KEY_HOTSPOT_PASS, ""); }
    boolean hotspotWpa3() { return getBoolPc(KEY_HOTSPOT_WPA3, true); }
    void saveHotspotConfig(String ssid, String pass, boolean wpa3) {
        var editor = prefs.edit();
        putStringPc(editor, KEY_HOTSPOT_SSID, ssid == null ? "" : ssid.trim());
        putStringPc(editor, KEY_HOTSPOT_PASS, pass == null ? "" : pass);
        putBoolPc(editor, KEY_HOTSPOT_WPA3, wpa3);
        editor.apply();
    }

    static final int CENTER_FOCUS_OFF = 0;
    static final int CENTER_FOCUS_STRONG = 1;
    static final int CENTER_FOCUS_CHROMA = 2;
    static final int DEFAULT_OPUS_BITRATE_KBPS = 128;
    static final int DEFAULT_KEYFRAME_INTERVAL_MS = 1000;
    static final int DEFAULT_GAMEPAD_HOLD_SEC = 60;
    static final int RATE_CONTROL_CBR = 0;
    static final int RATE_CONTROL_CQP = 1;
    static final int RATE_CONTROL_VBR = 2;
    static final int ENCODE_QUALITY_FAST = 0;
    static final int ENCODE_QUALITY_HIGH = 1;
    static final int ENCODE_QUALITY_LOOKAHEAD = 2;
    private static final String KEY_CENTER_FOCUS = "center_focus_mode";
    private static final String KEY_OPUS_BITRATE_KBPS = "opus_bitrate_kbps";
    private static final String KEY_KEYFRAME_INTERVAL_MS = "keyframe_interval_ms";
    private static final String KEY_GAMEPAD_HOLD_SEC = "gamepad_hold_sec";
    private static final String KEY_RATE_CONTROL = "rate_control_mode";
    private static final String KEY_ENCODE_QUALITY = "encode_quality_mode";

    boolean ultraLow() { return getBoolPc(KEY_ULTRA_LOW, false); }
    void setUltraLow(boolean enabled) {
        var editor = prefs.edit();
        putBoolPc(editor, KEY_ULTRA_LOW, enabled);
        editor.apply();
    }
    int centerFocus() {
        int saved = getIntPc(KEY_CENTER_FOCUS, CENTER_FOCUS_OFF);
        return (saved == CENTER_FOCUS_STRONG || saved == CENTER_FOCUS_CHROMA) ? saved : CENTER_FOCUS_OFF;
    }
    void setCenterFocus(int mode) {
        int norm = (mode == CENTER_FOCUS_STRONG || mode == CENTER_FOCUS_CHROMA) ? mode : CENTER_FOCUS_OFF;
        var editor = prefs.edit();
        putIntPc(editor, KEY_CENTER_FOCUS, norm);
        editor.apply();
    }
    int opusBitrateKbps() {
        int saved = getIntPc(KEY_OPUS_BITRATE_KBPS, DEFAULT_OPUS_BITRATE_KBPS);
        return (saved >= 24 && saved <= 256) ? saved : DEFAULT_OPUS_BITRATE_KBPS;
    }
    void setOpusBitrateKbps(int kbps) {
        int norm = (kbps >= 24 && kbps <= 256) ? kbps : DEFAULT_OPUS_BITRATE_KBPS;
        var editor = prefs.edit();
        putIntPc(editor, KEY_OPUS_BITRATE_KBPS, norm);
        editor.apply();
    }
    int keyframeIntervalMs() {
        int saved = getIntPc(KEY_KEYFRAME_INTERVAL_MS, DEFAULT_KEYFRAME_INTERVAL_MS);
        return (saved >= 500 && saved <= 10_000) ? saved : DEFAULT_KEYFRAME_INTERVAL_MS;
    }
    void setKeyframeIntervalMs(int ms) {
        int norm = (ms >= 500 && ms <= 10_000) ? ms : DEFAULT_KEYFRAME_INTERVAL_MS;
        var editor = prefs.edit();
        putIntPc(editor, KEY_KEYFRAME_INTERVAL_MS, norm);
        editor.apply();
    }
    int gamepadHoldSec() {
        int saved = getIntPc(KEY_GAMEPAD_HOLD_SEC, DEFAULT_GAMEPAD_HOLD_SEC);
        return (saved == -1 || (saved >= 1 && saved <= 3600)) ? saved : DEFAULT_GAMEPAD_HOLD_SEC;
    }
    void setGamepadHoldSec(int sec) {
        int norm = (sec == -1 || (sec >= 1 && sec <= 3600)) ? sec : DEFAULT_GAMEPAD_HOLD_SEC;
        var editor = prefs.edit();
        putIntPc(editor, KEY_GAMEPAD_HOLD_SEC, norm);
        editor.apply();
    }
    int rateControl() {
        if (containsPc(KEY_RATE_CONTROL)) {
            int saved = getIntPc(KEY_RATE_CONTROL, RATE_CONTROL_CBR);
            if (saved == RATE_CONTROL_CBR || saved == RATE_CONTROL_CQP || saved == RATE_CONTROL_VBR) return saved;
        }
        return streamTuning().largeVbvBuffer() ? RATE_CONTROL_CQP : RATE_CONTROL_CBR;
    }
    void setRateControl(int mode) {
        int norm = (mode == RATE_CONTROL_CQP || mode == RATE_CONTROL_VBR) ? mode : RATE_CONTROL_CBR;
        var editor = prefs.edit();
        putIntPc(editor, KEY_RATE_CONTROL, norm);
        editor.apply();
    }
    int encodeQuality() {
        int saved = getIntPc(KEY_ENCODE_QUALITY, ENCODE_QUALITY_FAST);
        return (saved == ENCODE_QUALITY_HIGH || saved == ENCODE_QUALITY_LOOKAHEAD) ? saved : ENCODE_QUALITY_FAST;
    }
    void setEncodeQuality(int mode) {
        int norm = (mode == ENCODE_QUALITY_HIGH || mode == ENCODE_QUALITY_LOOKAHEAD) ? mode : ENCODE_QUALITY_FAST;
        var editor = prefs.edit();
        putIntPc(editor, KEY_ENCODE_QUALITY, norm);
        editor.apply();
    }
    boolean noAudio() { return getBoolPc(KEY_NO_AUDIO, false); }
    void setNoAudio(boolean enabled) {
        var editor = prefs.edit();
        putBoolPc(editor, KEY_NO_AUDIO, enabled);
        editor.apply();
    }

    int videoCodec() {
        String pk = pcKey(KEY_VIDEO_CODEC);
        if (pk != null && prefs.contains(pk)) {
            int saved = prefs.getInt(pk, StreamMedia.CODEC_AV1);
            if (saved == StreamMedia.CODEC_AV1 || saved == StreamMedia.CODEC_HEVC || saved == StreamMedia.CODEC_H264) {
                return saved;
            }
        }
        if (prefs.contains(KEY_VIDEO_CODEC)) {
            int saved = prefs.getInt(KEY_VIDEO_CODEC, StreamMedia.CODEC_AV1);
            if (saved == StreamMedia.CODEC_AV1 || saved == StreamMedia.CODEC_HEVC || saved == StreamMedia.CODEC_H264) {
                return saved;
            }
        }
        if (getBoolPc(KEY_PREFER_HEVC_LEGACY, false)) return StreamMedia.CODEC_HEVC;
        return defaultVideoCodec();
    }

    int audioBufferMs() {
        int saved = getIntPc(KEY_AUDIO_BUFFER_MS, -1);
        if (saved > 0) return StreamAudio.clampBufferMs(saved);
        return getBoolPc(KEY_PREFER_AUDIO_LEGACY, false)
                ? StreamAudio.DEFAULT_AUDIO_PRIORITY_MS
                : StreamAudio.DEFAULT_VIDEO_PRIORITY_MS;
    }

    QualityProfile connectionProfile(String address, int wifiMode) {
        return Wire.USB_LOOPBACK_HOST.equals(address) ? usbProfile() : profileForMode(wifiMode);
    }

    private static String formatProfileLine(String label, QualityProfile p, boolean dual, boolean ultraLow, boolean noAudio, int opusKbps) {
        String codec = StreamMedia.codecName(p.videoCodec()) + (p.videoCodec() == StreamMedia.CODEC_H264 ? "" : "優先");
        String rateTag = ultraLow ? "0.5 Mbps（極限）" : formatBitrateMbps(p.bitrateKbps());
        int effOpus = ultraLow ? 48 : opusKbps;
        String audioTag = noAudio ? "無音" : (p.preferOpus() ? (effOpus != DEFAULT_OPUS_BITRATE_KBPS ? "Opus " + effOpus + "k" : "Opus") : "PCM");
        String udpTag = dual ? "/UDP×2・FEC分離" : (p.preferUdp() ? "/UDP" : "");
        String abrTag = p.adaptiveBitrate() ? " ABR" : "";
        String bufTag = noAudio ? "" : (" " + p.audioBufferMs() + "ms");
        return label + ": " + p.height() + "p / " + p.fps() + " FPS / " + rateTag
                + " · " + codec + " · " + audioTag + udpTag + abrTag + bufTag;
    }

    String formatQualitySummary() {
        var single = singleProfile();
        boolean ultra = ultraLow();
        boolean mute = noAudio();
        int opusKbps = opusBitrateKbps();
        return formatProfileLine("USB", usbProfile(), false, false, mute, opusKbps) + "\n"
                + formatProfileLine("1回線", single, false, ultra, mute, opusKbps)
                + " · " + formatDataUsageCompact(single, false, false, false, ultra, mute, opusKbps) + "\n"
                + formatProfileLine("2回線", dualProfile(), true, ultra, mute, opusKbps);
    }

    StreamClient.Options buildStreamOptions(String ip, String sha, String code,
                                            int wifiMode, boolean onHotspotSelf, String hotspotIp, String effectiveSsid,
                                            boolean internetMode, char[] remotePin) {
        return buildStreamOptions(ip, sha, code, wifiMode, onHotspotSelf, hotspotIp, effectiveSsid,
                StreamClient.PROBE_MODE_OFF, null, internetMode, remotePin);
    }

    StreamClient.Options buildStreamOptions(String ip, String sha, String code,
                                            int wifiMode, boolean onHotspotSelf, String hotspotIp, String effectiveSsid,
                                            int probeMode, QualityProfile override,
                                            boolean internetMode, char[] remotePin) {
        byte[] hash = sha.isEmpty() ? null : Wire.hexBytes(sha);
        boolean registered = !sha.isEmpty() && isRegistered(sha);
        String ssid = (effectiveSsid != null && !effectiveSsid.trim().isEmpty())
                ? effectiveSsid.trim() : hotspotSsid().trim();
        var configured = connectionProfile(ip, wifiMode);
        var profile = override != null ? override : configured;
        // Dynamic FPS ceiling: the user-specified FPS before any diagnosis
        // override, so the host may step back up to it on recovery. When
        // there is no override, the ceiling is the session FPS itself.
        // Dynamic resolution ceiling (step 3): same idea for the height —
        // the user-specified height before any diagnosis override.
        int maxFps = configured.fps();
        int maxHeight = configured.height();
        return new StreamClient.Options(
                ip, sha, hash, code, registered,
                profile.height(), profile.fps(), profile.bitrateKbps(), monitor(), profile.videoCodec(),
                profile.adaptiveBitrate(), profile.preferOpus(), profile.preferUdp(), rumble(), preferSubframes(),
                wifiMode, onHotspotSelf, hotspotIp == null ? "" : hotspotIp.trim(),
                ssid, hotspotPass(), hotspotWpa3(), probeMode, maxFps, maxHeight,
                internetMode, remotePin == null ? new char[0] : remotePin);
    }

    // Last probe result per host, as a compact reference for the next connection.
    // Past results do not guarantee current line quality.
    private static final String KEY_PROBE_PREFIX = "probe_result_";

    void saveProbeResult(String hostKey, NetworkProbe.Result result) {
        if (hostKey == null || hostKey.isEmpty()) return;
        String value = result.stableBandwidthKbps() + "," + result.avgRttMs() + "," + result.lossPct() + ","
                + result.jitterMs() + "," + result.quality() + "," + result.height() + ","
                + result.fps() + "," + result.bitrateMbps() + "," + System.currentTimeMillis();
        prefs.edit().putString(KEY_PROBE_PREFIX + hostKey, value).apply();
    }

    String lastProbeResult(String hostKey) {
        if (hostKey == null || hostKey.isEmpty()) return null;
        return prefs.getString(KEY_PROBE_PREFIX + hostKey, null);
    }
}
