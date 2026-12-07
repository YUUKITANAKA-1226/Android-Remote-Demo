package io.pocketfit.remote;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class RemotePrefs {
    static final String PREFS_NAME = "settings";
    static final String KEY_BLUETOOTH_PC = "bluetooth_pc";
    static final String KEY_RFCOMM_INPUT = "rfcomm_input";
    static final String KEY_MINI_STATS = "mini_stats";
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
    static final String KEY_WIFI_MODE = "wifi_mode";
    static final String KEY_DUAL_WIFI_LEGACY = "dual_wifi";
    static final String KEY_HOTSPOT_SSID = "hotspot_ssid";
    static final String KEY_HOTSPOT_PASS = "hotspot_pass";
    static final String KEY_HOTSPOT_WPA3 = "hotspot_wpa3";
    static final int WIFI_MODE_NORMAL = 0;
    static final int WIFI_MODE_HOTSPOT_ONLY = 1;
    static final int WIFI_MODE_DUAL = 2;
    static final String KEY_AUDIO_BUFFER_MS = "audio_buffer_ms";
    static final String KEY_PREFER_AUDIO_LEGACY = "prefer_audio";
    static final String KEY_RUMBLE = "rumble";
    static final String KEY_SPEED = "speed";
    static final String KEY_ACCEL = "accel";
    static final String KEY_DEAD = "dead";
    static final String KEY_INVERT = "invert";
    static final String KEY_SWAP = "swap";
    static final String KEY_MODE_CHORD_GRACE_MS = "mode_chord_grace_ms";
    static final int DEFAULT_MODE_CHORD_GRACE_MS = 150;
    static final int MAX_MODE_CHORD_GRACE_MS = 300;

    private final SharedPreferences prefs;

    RemotePrefs(Context context) {
        this.prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    SharedPreferences raw() { return prefs; }

    String bluetoothPc() { return prefs.getString(KEY_BLUETOOTH_PC, ""); }
    void setBluetoothPc(String address) { prefs.edit().putString(KEY_BLUETOOTH_PC, address).apply(); }

    boolean rfcommInput() { return prefs.getBoolean(KEY_RFCOMM_INPUT, true); }
    void setRfcommInput(boolean enabled) { prefs.edit().putBoolean(KEY_RFCOMM_INPUT, enabled).apply(); }

    boolean miniStats() { return prefs.getBoolean(KEY_MINI_STATS, false); }
    void setMiniStats(boolean enabled) { prefs.edit().putBoolean(KEY_MINI_STATS, enabled).apply(); }

    boolean rumble() { return prefs.getBoolean(KEY_RUMBLE, false); }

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

    int monitor() { return prefs.getInt(KEY_MONITOR, -1); }
    void setMonitor(int index) { prefs.edit().putInt(KEY_MONITOR, index).apply(); }

    int height() { return prefs.getInt(KEY_HEIGHT, 1080); }
    int fps() { return prefs.getInt(KEY_FPS, 60); }
    int bitrate() { return prefs.getInt(KEY_BITRATE, 20); }
    int volume() { return prefs.getInt(KEY_VOLUME, 70); }
    boolean adaptiveBitrate() { return prefs.getBoolean(KEY_ADAPTIVE_BITRATE, false); }
    boolean preferOpus() { return prefs.getBoolean(KEY_PREFER_OPUS, true); }
    boolean preferUdp() { return prefs.getBoolean(KEY_PREFER_UDP, true); }
    int wifiMode() {
        if (prefs.contains(KEY_WIFI_MODE)) {
            int saved = prefs.getInt(KEY_WIFI_MODE, WIFI_MODE_NORMAL);
            if (saved == WIFI_MODE_NORMAL || saved == WIFI_MODE_HOTSPOT_ONLY || saved == WIFI_MODE_DUAL) return saved;
        }
        return prefs.getBoolean(KEY_DUAL_WIFI_LEGACY, false) ? WIFI_MODE_DUAL : WIFI_MODE_NORMAL;
    }
    void setWifiMode(int mode) {
        prefs.edit().putInt(KEY_WIFI_MODE, mode).apply();
    }
    String hotspotSsid() { return prefs.getString(KEY_HOTSPOT_SSID, ""); }
    void setHotspotSsid(String ssid) { prefs.edit().putString(KEY_HOTSPOT_SSID, ssid == null ? "" : ssid.trim()).apply(); }
    String hotspotPass() { return prefs.getString(KEY_HOTSPOT_PASS, ""); }
    boolean hotspotWpa3() { return prefs.getBoolean(KEY_HOTSPOT_WPA3, true); }
    void saveHotspotConfig(String ssid, String pass, boolean wpa3) {
        prefs.edit()
                .putString(KEY_HOTSPOT_SSID, ssid == null ? "" : ssid.trim())
                .putString(KEY_HOTSPOT_PASS, pass == null ? "" : pass)
                .putBoolean(KEY_HOTSPOT_WPA3, wpa3)
                .apply();
    }

    int videoCodec() {
        if (prefs.contains(KEY_VIDEO_CODEC)) {
            int saved = prefs.getInt(KEY_VIDEO_CODEC, StreamMedia.CODEC_AV1);
            if (saved == StreamMedia.CODEC_AV1 || saved == StreamMedia.CODEC_HEVC || saved == StreamMedia.CODEC_H264) {
                return saved;
            }
        }
        if (prefs.getBoolean(KEY_PREFER_HEVC_LEGACY, false)) return StreamMedia.CODEC_HEVC;
        return StreamMedia.findAv1Decoder(1920, 1080, 60) != null ? StreamMedia.CODEC_AV1 : StreamMedia.CODEC_H264;
    }

    int audioBufferMs() {
        int saved = prefs.getInt(KEY_AUDIO_BUFFER_MS, -1);
        if (saved > 0) return StreamAudio.clampBufferMs(saved);
        return prefs.getBoolean(KEY_PREFER_AUDIO_LEGACY, false)
                ? StreamAudio.DEFAULT_AUDIO_PRIORITY_MS
                : StreamAudio.DEFAULT_VIDEO_PRIORITY_MS;
    }

    String formatQualitySummary() {
        int mon = monitor();
        String monLabel = mon < 0 ? "" : " · モニター" + (mon + 1);
        int codecVal = videoCodec();
        String codec = " · " + StreamMedia.codecName(codecVal) + (codecVal == StreamMedia.CODEC_H264 ? "" : "優先");
        String audioTag = preferOpus() ? "Opus" : "PCM";
        String udpTag = preferUdp() ? "/UDP" : "";
        return height() + "p / " + fps() + " FPS / " + bitrate() + " Mbps"
                + codec + " · " + audioTag + udpTag + " " + audioBufferMs() + "ms" + monLabel;
    }

    StreamClient.Options buildStreamOptions(String ip, String sha, String code,
                                            int wifiMode, boolean onHotspotSelf, String hotspotIp, String effectiveSsid) {
        byte[] hash = sha.isEmpty() ? null : Wire.hexBytes(sha);
        boolean registered = !sha.isEmpty() && isRegistered(sha);
        String ssid = (effectiveSsid != null && !effectiveSsid.trim().isEmpty())
                ? effectiveSsid.trim() : hotspotSsid().trim();
        return new StreamClient.Options(
                ip, sha, hash, code, registered,
                height(), fps(), bitrate(), monitor(), videoCodec(),
                adaptiveBitrate(), preferOpus(), preferUdp(), rumble(),
                wifiMode, onHotspotSelf, hotspotIp == null ? "" : hotspotIp.trim(),
                ssid, hotspotPass(), hotspotWpa3());
    }
}
