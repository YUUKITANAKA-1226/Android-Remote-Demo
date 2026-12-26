package io.pocketfit.remote;

import static io.pocketfit.remote.Wire.*;

import android.content.Context;
import android.net.Network;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

final class StreamClient implements AutoCloseable {
    // Probe mode: 0 = normal connect, 1 = diagnose only, 2 = diagnose and connect.
    static final int PROBE_MODE_OFF = 0;
    static final int PROBE_MODE_DIAGNOSE = 1;
    static final int PROBE_MODE_DIAGNOSE_AND_CONNECT = 2;

    record Options(String address, String fingerprintId, byte[] fingerprint, String pin, boolean registered,
                   int height, int fps, int bitrate, int monitor, int videoCodec, boolean adaptiveBitrate,
                   boolean preferOpus, boolean preferUdp, boolean enableRumble, boolean preferSubframes,
                   int wifiMode, boolean onHotspotSelf, String hotspotIp,
                   String hotspotSsid, String hotspotPass, boolean hotspotWpa3, int probeMode,
                   // Step-up ceiling for dynamic FPS: the user-specified FPS
                   // before any pre-flight diagnosis override. 0 = same as fps.
                   int maxFps,
                   // Step-up ceiling for dynamic resolution (step 3): the
                   // user-specified height before any diagnosis override.
                   // 0 = same as height.
                   int maxHeight,
                   boolean internetMode, char[] remotePin) {
        int bitrateKbps() {
            return RemotePrefs.normalizeStoredBitrateKbps(bitrate, 20_000);
        }
        int legacyBitrateMbps() {
            return Math.max(1, Math.min(50, (bitrateKbps() + 500) / 1000));
        }
        boolean requiresFractionalBitrate() {
            return bitrateKbps() % 1000 != 0;
        }
        boolean needsSecondaryWifi() {
            // インターネットモード（設計書 4.）：Tailscale 経由の単一路線。ホットスポット・2回線は使わない。
            if (internetMode) return false;
            if (USB_LOOPBACK_HOST.equals(address)) return false;
            if (RemotePrefs.isDualWifiMode(wifiMode)) return !onHotspotSelf && (!hotspotSsid.isEmpty() || registered);
            if (wifiMode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY) return !onHotspotSelf && !hotspotIp.isEmpty() && (!hotspotSsid.isEmpty() || registered);
            return false;
        }
        boolean hasRemotePin() {
            if (remotePin == null || remotePin.length == 0) return false;
            for (char c : remotePin) if (c != '\0') return true;
            return false;
        }
        void clearRemotePin() {
            if (remotePin != null) Arrays.fill(remotePin, '\0');
        }
        Options withMonitor(int index) {
            return new Options(address, fingerprintId, fingerprint, pin, registered, height, fps, bitrate,
                    index, videoCodec, adaptiveBitrate, preferOpus, preferUdp, enableRumble, preferSubframes,
                    wifiMode, onHotspotSelf, hotspotIp, hotspotSsid, hotspotPass, hotspotWpa3, probeMode, maxFps, maxHeight, internetMode, new char[0]);
        }
    }

    interface Listener {
        void status(String value);
        void stats(String full, String compact);
        void registered(String fingerprintId);
        void registrationRequired(String fingerprintId);
        void ready(int width, int height, String fingerprintId, int monitorCount, int activeMonitor, int videoCodec);
        void rumble(int left, int right);
        default void probeResult(NetworkProbe.Result result, int probeMode) { }
        default void probeStarted(int stepCount, int stepDurationMs) { }
        // Issue #34: host Bluetooth address from the READY response (btaddr=...).
        // The app uses it to connect RFCOMM directly, no manual pairing setup.
        default void hostBluetoothAddress(String address) { }
        // Issue #46: host wired LAN MAC address from the READY response (wolmac=...).
        // Saved alongside the host so the app can send Wake-on-LAN magic packets.
        default void hostWolMacAddress(String macAddress, String fingerprintId) { }
        default void hostMonitorNames(List<String> monitorNames, String fingerprintId) { }
        default void wifiScanActive(boolean scanning) { }
        default void localCursorActive(boolean active) { }
        default void cursorState(boolean visible, int x, int y) { }
        default void localCursorPredictAbsolute(int x, int y) { }
        default void localCursorPredictRelative(int dx, int dy) { }
        default void hotspotCredentialsSynced(String ssid, String passphrase, boolean wpa3) { }
        default void sessionSummary(String summary) { }
        void closed(String reason);
    }

    private final Context appContext;
    private final Options options;
    private final Surface surface;
    private final Listener listener;
    private final int audioBufferMs;
    // Tuning is re-read at the start of every session (not just once in the
    // constructor): a reconnect that reuses this StreamClient must pick up
    // tuning changes saved after the connection was created (e.g. use_gl_render).
    private volatile RemotePrefs.StreamTuning tuning;
    private final boolean udpInputEnabled;
    private final ControlQueue controls = new ControlQueue();
    private final boolean traceInput = Log.isLoggable("PocketFitInput", Log.DEBUG);
    private final AtomicLong lastKeyframeRequestAt = new AtomicLong();
    private final AtomicReference<StreamMedia> activeMedia = new AtomicReference<>();
    private final AtomicReference<UdpMediaReceiver> activeUdpReceiverField = new AtomicReference<>();
    private byte[] pendingFeedback;
    private byte[] pendingKeyframeRequest;
    private byte[] pendingRetransmitRequest;
    private byte[] pendingProbeRequest;
    private final AtomicReference<String> endReason = new AtomicReference<>();
    private String pendingSummary;
    private volatile boolean videoStarted;

    void stopFromUi(String reason) {
        endReason.compareAndSet(null, reason);
        close();
    }

    private void recordFailure(String stage, Throwable failure) {
        if (endReason.get() == null) endReason.compareAndSet(null, PlaybackTrace.failure(stage, failure));
    }

    boolean videoStarted() { return videoStarted; }
    private String negotiatedCodec = "";
    private String startupState = "受信準備中";

    private String videoStatus(StreamMedia media) {
        return media.hasReceivedPicture() ? "映像受信済み・初回表示前" : "映像フレーム未受信";
    }

    private volatile NetworkProbe probe;
    private String sessionStage = "接続準備";
    private volatile IOException controlSendFailure;
    private volatile Socket socket;
    private volatile IOException mediaFailure;
    private volatile boolean closed, ready;
    private volatile boolean udpInput;
    private volatile boolean localCursorActive;
    private volatile float volume;

    StreamClient(Context appContext, Options options, Surface surface, float volume, int audioBufferMs, Listener listener) {
        this.appContext = appContext;
        this.options = options;
        this.surface = surface;
        this.volume = volume;
        this.audioBufferMs = audioBufferMs;
        this.tuning = readTuning();
        this.udpInputEnabled = new RemotePrefs(appContext).udpInput();
        this.listener = listener;
    }

    // Read tuning for the PC this stream connects to. The active fingerprint
    // is in-memory only on MainActivity's RemotePrefs instance, so a fresh
    // RemotePrefs here would otherwise see no per-PC override and always
    // fall back to the global values (use_gl_render included).
    private RemotePrefs.StreamTuning readTuning() {
        var prefs = new RemotePrefs(appContext);
        if (options.fingerprintId() != null && !options.fingerprintId().isEmpty()) {
            prefs.setActiveHostFingerprint(options.fingerprintId());
        }
        return prefs.streamTuning();
    }

    void start() { new Thread(this::run, "PocketFit stream").start(); }
    void volume(float newVolume) { volume = newVolume; }
    boolean ready() { return ready && !closed; }
    boolean isUsb() { return USB_LOOPBACK_HOST.equals(options.address()); }

    void pointer(boolean move, int buttons, int x, int y, int wheel) {
        if (!ready()) return;
        if (localCursorActive && move) listener.localCursorPredictAbsolute(x, y);
        // UDP input: absolute pointer (mode 0/1) goes over UDP for lower latency.
        // If the UDP send fails, fall through to the TCP control queue.
        if (udpInput) {
            UdpMediaReceiver receiver = activeUdpReceiverField.get();
            if (receiver != null && receiver.sendInput(ControlQueue.pointerFrame(move ? 1 : 0, buttons, x, y, wheel))) return;
        }
        synchronized (controls) {
            if (!ready()) return;
            controls.pointer(move, buttons, x, y, wheel);
            controls.notifyAll();
        }
    }

    void relativePointer(int buttons, int x, int y, int wheel) {
        if (!ready()) return;
        if (localCursorActive && (x != 0 || y != 0)) listener.localCursorPredictRelative(x, y);
        synchronized (controls) {
            if (ready() && controls.relativePointer(buttons & 0x1F, x, y, wheel)) controls.notifyAll();
        }
    }

    void gamepad(byte[] report) {
        if (!ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            controls.gamepad(report);
            controls.notifyAll();
        }
    }

    void keyboard(byte modifiers, byte[] windowsVks) {
        if (!ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            controls.keyboard(modifiers, windowsVks);
            controls.notifyAll();
        }
    }

    private void requestKeyframe() { requestKeyframe(false); }

    private void requestKeyframe(boolean retry) {
        long now = SystemClock.elapsedRealtime();
        long prev = lastKeyframeRequestAt.get();
        if (now - prev < (retry ? Math.max(1500, tuning.keyframeThrottleMs()) : tuning.keyframeThrottleMs()) || !lastKeyframeRequestAt.compareAndSet(prev, now)) return;
        if (!ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            pendingKeyframeRequest = frame(KEYFRAME_REQUEST, new byte[0]);
            StreamMedia media = activeMedia.get();
            if (media != null) {
                media.noteKeyframeRequested();
                if (retry) media.noteExtraRequest();
            }
            controls.notifyAll();
        }
    }

    // Selective retransmission: ask the host to resend the missing shards of a frame.
    // Payload: frameId(4) + shardCount(1) + shardIndex(2) each.
    private void requestRetransmit(Long frameId, int[] shardIndices) {
        if (!ready() || shardIndices == null || shardIndices.length == 0) return;
        ByteBuffer buf = ByteBuffer.allocate(5 + shardIndices.length * 2);
        buf.putInt(frameId.intValue()).put((byte) shardIndices.length);
        for (int idx : shardIndices) buf.putShort((short) idx);
        synchronized (controls) {
            if (!ready()) return;
            pendingRetransmitRequest = frame(RETRANSMIT_REQUEST, buf.array());
            controls.notifyAll();
        }
    }

    private void requestProbe() {
        if (!ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            pendingProbeRequest = frame(PROBE_REQUEST, new byte[0]);
            controls.notifyAll();
        }
    }

    private void run() {
        String error = "配信を停止しました";
        SecondaryWifiLink secondaryWifi = null;
        var secondaryNetwork = new AtomicReference<Network>();
        var activeUdpReceiver = new AtomicReference<UdpMediaReceiver>();
        try {
            boolean forceApproveRequest = !options.registered() && options.pin().isEmpty();
            boolean legacy = false;
            boolean diagnosing = options.probeMode() != PROBE_MODE_OFF;
            if (diagnosing && isUsb()) throw new IOException("回線診断にはネットワーク接続が必要です");
            boolean opus = !diagnosing && options.preferOpus() && StreamAudio.supportsOpus();
            boolean udp = (diagnosing || options.preferUdp()) && !isUsb();
            // インターネットモード（設計書 4.）：Tailscale 経由の単一路線。ホットスポット・2回線は使わない。
            // また、登録済みでないホストには接続しない（初回登録は家庭内 LAN でのみ）。
            // サーバー認証は TLS ハンドシェイク時のホスト証明書指紋検証で行う（設計書 3.）ため、
            // 指紋が未知のホストにはそもそも接続しない。
            boolean internetMode = options.internetMode();
            if (internetMode && (!options.registered() || options.fingerprint() == null || options.fingerprint().length != 32)) {
                throw new IOException("インターネットモードで接続するには、まず家庭内LANでペアリングしてください");
            }
            boolean hotspotOnlyViaSecondary = !internetMode && !isUsb()
                    && options.wifiMode() == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY
                    && !options.onHotspotSelf()
                    && !options.hotspotIp().isEmpty();
            boolean wantDualWifi = !internetMode && udp && RemotePrefs.isDualWifiMode(options.wifiMode()) && !options.onHotspotSelf();
            boolean wantSecondaryWifi = (hotspotOnlyViaSecondary || wantDualWifi)
                    && SecondaryWifiLink.isSupported(appContext)
                    && SecondaryWifiLink.hasPermission(appContext);
            boolean largeVbv = tuning.largeVbvBuffer();

            String effectiveSsid = options.hotspotSsid() == null ? "" : options.hotspotSsid().trim();
            String effectivePass = options.hotspotPass() == null ? "" : options.hotspotPass();
            boolean effectiveWpa3 = options.hotspotWpa3();
            // A cached SSID and password can still have the wrong authentication mode.
            if (wantSecondaryWifi && options.registered()) {
                listener.status("PC からホットスポット設定を暗号化同期中...");
                HotspotConfig synced = fetchHotspotCredentials();
                if (closed) return;
                if (synced != null) {
                    effectiveSsid = synced.ssid();
                    effectivePass = synced.passphrase();
                    effectiveWpa3 = synced.wpa3();
                    listener.hotspotCredentialsSynced(effectiveSsid, effectivePass, effectiveWpa3);
                }
            }

            boolean needSecondaryWifi = wantSecondaryWifi && !effectiveSsid.isEmpty();

            if (needSecondaryWifi) {
                listener.wifiScanActive(true);
                listener.status(hotspotOnlyViaSecondary
                        ? "PC ホットスポットへ接続中..."
                        : "2回線接続中（PC ホットスポット）...");
                secondaryWifi = connectSecondaryWifi(effectiveSsid, effectivePass, effectiveWpa3,
                        secondaryNetwork, activeUdpReceiver);
                if (secondaryNetwork.get() == null && hotspotOnlyViaSecondary) {
                    throw new IOException("PC ホットスポットに接続できませんでした（SSID・パスワードを確認してください）");
                }
            } else if (hotspotOnlyViaSecondary) {
                throw new IOException("PC ホットスポットに接続できません（権限または SSID・パスワードを確認してください）");
            }
            listener.wifiScanActive(false);
            if (closed) return;

            String connectAddress = hotspotOnlyViaSecondary ? options.hotspotIp() : options.address();
            Network primaryNetwork = hotspotOnlyViaSecondary ? secondaryNetwork.get() : null;
            boolean dualUdp = wantDualWifi && secondaryNetwork.get() != null;

            int widthGuess = (options.height() * 16 / 9) & ~1;
            String av1Decoder = !diagnosing && options.videoCodec() == StreamMedia.CODEC_AV1
                    ? StreamMedia.findAv1Decoder(widthGuess, options.height(), options.fps()) : null;
            String hevcDecoder = !diagnosing && options.videoCodec() >= StreamMedia.CODEC_HEVC
                    ? StreamMedia.findHevcDecoder(widthGuess, options.height(), options.fps()) : null;
            var sessionPrefs = new RemotePrefs(appContext);
            sessionPrefs.setActiveHostFingerprint(options.fingerprintId());
            var attempts = new MediaOffer.Attempts(options, av1Decoder != null, hevcDecoder != null,
                    opus, udp, dualUdp, sessionPrefs.sessionTuning());
            boolean silentProbe = true;
            while (!closed) {
                try {
                    var offer = diagnosing ? MediaOffer.probe(dualUdp,
                            options.wifiMode() == RemotePrefs.WIFI_MODE_FEC_SPLIT, silentProbe)
                            : attempts.offer(legacy);
                    session(connectAddress, primaryNetwork, legacy, forceApproveRequest, offer,
                            av1Decoder, secondaryNetwork, activeUdpReceiver);
                    break;
                } catch (PairingRequired retry) {
                    if (forceApproveRequest) throw retry;
                    forceApproveRequest = true;
                } catch (LegacyHost retry) {
                    if (legacy) throw retry;
                    legacy = true;
                } catch (OptionalHelloRejected retry) {
                    if (diagnosing) {
                        if (!silentProbe) throw new IOException("ホストがUDP回線診断の接続設定を拒否しました");
                        silentProbe = false;
                        continue;
                    }
                    switch (attempts.fallback()) {
                        case OPTIONAL -> { } // Retry silently, as for older hosts.
                        case COMPATIBLE -> listener.status("互換モードで接続し直しています");
                        case FIXED_RATE -> listener.status("固定ビットレートで接続し直しています");
                        case H264 -> listener.status("H.264で接続し直しています");
                        case EXHAUSTED -> {
                            if (options.requiresFractionalBitrate()) {
                                throw new IOException("ホストが 0.5 Mbps 刻みのビットレート（"
                                        + RemotePrefs.formatBitrateMbps(options.bitrateKbps())
                                        + "）に対応していません。ホストを更新するか整数 Mbps を選んでください");
                            }
                            throw retry;
                        }
                    }
                }
            }
        } catch (Exception failure) {
            recordFailure(sessionStage, failure);
            if (mediaFailure != null) {
                error = "配信切断 · " + errorDetail(mediaFailure);
            } else if (!closed) {
                if (isUsb() && failure instanceof java.net.ConnectException) {
                    error = "USB未接続（PCとUSB-Cでつなぎ、Windows側が待ち受け中か確認してください）";
                } else {
                    error = "配信切断 · " + errorDetail(failure);
                }
            }
            Log.w("PocketFitStream", error);
        } finally {
            options.clearRemotePin();
            activeUdpReceiver.set(null);
            if (secondaryWifi != null) secondaryWifi.close();
            if (localCursorActive) {
                localCursorActive = false;
                listener.localCursorActive(false);
            }
            listener.rumble(0, 0);
            close();
            Log.i("PocketFitInput", "Stream " + controls.waitSummary());
            if (controlSendFailure != null && mediaFailure == null)
                error = "制御送信失敗 · " + errorDetail(controlSendFailure);
            if (options.probeMode() != PROBE_MODE_OFF) {
                error = sessionStage + " · " + error;
            }
            if (options.probeMode() == PROBE_MODE_OFF && !videoStarted && !negotiatedCodec.isEmpty())
                error = negotiatedCodec + " · " + startupState + " · " + error;
            if (options.probeMode() == PROBE_MODE_OFF) {
                String summary = pendingSummary;
                if (summary == null) summary = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                        .format(new java.util.Date()) + " 配信開始前";
                String reason = endReason.get();
                String state = videoStarted ? "表示あり" : negotiatedCodec.isEmpty() ? "接続準備中"
                        : negotiatedCodec + " · " + startupState;
                listener.sessionSummary(summary + "\n  終了 " + (reason == null ? "端末側で終了" : reason) + " / " + state);
            }
            listener.closed(error);
        }
    }

    private SecondaryWifiLink connectSecondaryWifi(String ssid, String pass, boolean wpa3,
                                                   AtomicReference<Network> secondaryNetwork,
                                                   AtomicReference<UdpMediaReceiver> activeUdpReceiver) {
        var latch = new CountDownLatch(1);
        var link = new SecondaryWifiLink(appContext);
        link.start(ssid, pass, wpa3,
                net -> {
                    secondaryNetwork.set(net);
                    latch.countDown();
                },
                () -> {
                    secondaryNetwork.set(null);
                    UdpMediaReceiver r = activeUdpReceiver.get();
                    if (r != null) r.detachSecondary();
                },
                latch::countDown);
        try { latch.await(26, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        if (secondaryNetwork.get() == null) {
            link.close();
            return null;
        }
        return link;
    }

    private SSLSocket openTlsSocket(Socket raw, String host, int connectTimeoutMs, int readTimeoutMs,
                                    AtomicReference<byte[]> peerCertHash) throws Exception {
        raw.setTcpNoDelay(true);
        raw.connect(new InetSocketAddress(host, STREAM_PORT), connectTimeoutMs);
        raw.setSoTimeout(readTimeoutMs);
        var ssl = (SSLSocket) tls(options.fingerprint(), peerCertHash).getSocketFactory()
                .createSocket(raw, host, STREAM_PORT, true);
        ssl.setEnabledProtocols(Build.VERSION.SDK_INT >= 29
                ? new String[] {"TLSv1.3", "TLSv1.2"} : new String[] {"TLSv1.2"});
        ssl.startHandshake();
        return ssl;
    }

    private static String sanitizedDeviceName() {
        String device = Build.MODEL.replaceAll("[\\p{Cntrl}]", "").trim();
        if (device.isEmpty()) device = "Android";
        return device.substring(0, Math.min(device.length(), 48));
    }

    private HotspotConfig fetchHotspotCredentials() {
        for (String method : new String[]{"HSYNC2", "HSYNC"}) {
            var peerCertHash = new AtomicReference<byte[]>();
            try (Socket raw = new Socket()) {
                socket = raw;
                if (closed) return null;
                try (SSLSocket ssl = openTlsSocket(raw, options.address(), 3_000, 4_000, peerCertHash)) {
                    byte[] certHash = peerCertHash.get();
                    if (certHash == null || certHash.length != 32) return null;
                    String certHexLower = DeviceKeys.toHexUpper(certHash).toLowerCase(Locale.ROOT);
                    DeviceKeys keys = DeviceKeys.open(certHexLower, false);
                    if (keys == null) return null;

                    var in = new DataInputStream(new BufferedInputStream(ssl.getInputStream(), 8 * 1024));
                    var out = new DataOutputStream(ssl.getOutputStream());
                    String hello = "PFR2\n" + sanitizedDeviceName() + "\n" + method + "\n-\n" + keys.publicKey();
                    write(out, HELLO, hello.getBytes(StandardCharsets.UTF_8));

                    int kind = in.readUnsignedByte();
                    byte[] payload = read(in, 512);
                    // Old hosts reject HSYNC2 before sending the challenge.
                    if (kind == ERROR && method.equals("HSYNC2")) continue;
                    if (kind != CHALLENGE || payload.length != 32) return null;
                    write(out, PROOF, keys.sign(payload));

                    kind = in.readUnsignedByte();
                    payload = read(in, 512);
                    if (kind != HOTSPOT_CONFIG) return null;
                    return HotspotConfig.parse(new String(payload, StandardCharsets.UTF_8), options.hotspotWpa3());
                }
            } catch (Exception error) {
                Log.w("PocketFitDualWifi", "Hotspot credential TLS sync skipped: " + error.getMessage());
                return null;
            } finally {
                socket = null;
            }
        }
        return null;
    }

    private void session(String connectAddress, Network primaryNetwork,
                         boolean legacy, boolean requestApproval, MediaOffer offer,
                         String av1Decoder,
                         AtomicReference<Network> secondaryNetwork,
                         AtomicReference<UdpMediaReceiver> activeUdpReceiver) throws Exception {
        // Re-read tuning for this session so changes saved after the
        // StreamClient was created (e.g. use_gl_render) take effect on reconnect.
        // Keep the negotiated offer independent of reloaded tuning on fallback retries.
        tuning = readTuning();
        Thread sender = null;
        var peerCertHash = new AtomicReference<byte[]>();
        try (Socket raw = primaryNetwork != null ? primaryNetwork.getSocketFactory().createSocket() : new Socket()) {
            socket = raw;
            if (closed) return;
            sessionStage = "PC接続・TLS";
            try (SSLSocket ssl = openTlsSocket(raw, connectAddress, 5_000, 7_000, peerCertHash)) {
                byte[] certHash = peerCertHash.get();
                if (certHash == null || certHash.length != 32) throw new IOException("ホスト証明書を確認できませんでした");
                String certHexUpper = DeviceKeys.toHexUpper(certHash);
                String certHexLower = certHexUpper.toLowerCase(Locale.ROOT);

                var in = new DataInputStream(new BufferedInputStream(ssl.getInputStream(), 64 * 1024));
                var out = new DataOutputStream(ssl.getOutputStream());
                String device = sanitizedDeviceName();
                boolean alreadyPairedCert = options.fingerprint() == null && DeviceKeys.open(certHexLower, false) != null;
                boolean needApproval = requestApproval || (options.fingerprint() == null && !alreadyPairedCert);
                sessionStage = "端末認証・接続設定";
                String response = authenticate(in, out, ssl, device,
                        certHexLower, certHexUpper, legacy, needApproval, offer.hello(options));
                sessionStage = "ホスト応答確認";
                var settings = offer.parseSettings(response);
                // A host without AV1 may select HEVC. Validate the actual negotiated size.
                String hevcDecoder = settings.videoCodec() == StreamMedia.CODEC_HEVC
                        ? StreamMedia.findHevcDecoder(settings.width(), settings.height(), settings.fps()) : null;
                settings.requireHevcSupport(hevcDecoder != null);
                negotiatedCodec = StreamMedia.codecName(settings.videoCodec());
                if (options.probeMode() != PROBE_MODE_OFF && settings.udpConfig() == null) {
                    listener.probeResult(NetworkProbe.withDefaults().finish(-1, false), options.probeMode());
                    return;
                }
                sessionStage = "UDP準備";
                // Allow delayed control replies while the UDP test saturates the path.
                ssl.setSoTimeout(options.probeMode() != PROBE_MODE_OFF ? 60_000 : 5_000);
                ready = true;
                localCursorActive = settings.localCursor();
                listener.ready(settings.width(), settings.height(), certHexLower,
                        settings.monitorCount(), settings.activeMonitor(), settings.videoCodec());
                listener.localCursorActive(localCursorActive);
                if (settings.bluetoothAddress() != null) listener.hostBluetoothAddress(settings.bluetoothAddress());
                if (settings.wolMacAddress() != null) listener.hostWolMacAddress(settings.wolMacAddress(), certHexLower);
                if (!settings.monitorNames().isEmpty()) listener.hostMonitorNames(settings.monitorNames(), certHexLower);
                sender = new Thread(() -> sendControls(out), "PocketFit controls");
                sender.setPriority(Thread.MAX_PRIORITY - 2);
                sender.start();

                String decoderName = settings.videoCodec() == StreamMedia.CODEC_AV1 ? av1Decoder
                        : settings.videoCodec() == StreamMedia.CODEC_HEVC ? hevcDecoder : null;
                int audioPacketMs = settings.opus() ? (settings.opus5() ? 5 : 10) : 5;
                try (var media = new StreamMedia(settings.width(), settings.height(), settings.fps(), surface,
                        settings.audioRate(), audioBufferMs, settings.videoCodec(), decoderName,
                        settings.opus(), settings.udpPcm(), audioPacketMs, settings.subframes(), tuning, isUsb(),
                        this::requestKeyframe, err -> { recordFailure("映像・音声処理", err); mediaFailure = err; close(); });
                     var udpReceiver = settings.udpConfig() != null
                             ? new UdpMediaReceiver(primaryNetwork, connectAddress, settings.udpConfig(), settings.fps(),
                                     settings.subframes(), tuning.reorderGraceMs(), media, () -> volume,
                                     this::requestKeyframe, err -> { recordFailure("UDP受信", err); mediaFailure = err; close(); },
                                     this::requestRetransmit)
                             : null) {
                    media.trace().initial(settings.width(), settings.height(), settings.fps(), options.bitrateKbps());
                    activeMedia.set(media);
                    activeUdpReceiver.set(udpReceiver);
                    activeUdpReceiverField.set(udpReceiver);
                    udpInput = settings.udpInput() && udpReceiver != null && udpInputEnabled;
                    if (udpReceiver != null) {
                        udpReceiver.start();
                        Network secNet = secondaryNetwork.get();
                        if (offer.requestDualUdp() && secNet != null && settings.altUdpHost() != null) {
                            udpReceiver.attachSecondary(secNet, InetAddress.getByName(settings.altUdpHost()));
                        }
                        if (options.probeMode() != PROBE_MODE_OFF) {
                            probe = NetworkProbe.withDefaults();
                            NetworkProbe measurer = probe;
                            udpReceiver.setProbeListener(packet ->
                                    measurer.onProbePacket(packet.step(), packet.seq(), packet.arrivedAtMs()));
                            listener.status("回線診断中です");
                            sessionStage = "負荷前RTT測定中";
                        }
                    }
                    try (UsbQuickAck quickAck = isUsb() ? UsbQuickAck.open(raw) : null) {
                        receive(in, media, udpReceiver, settings.adaptive(), settings.fecSplit(),
                                settings.adaptiveFec(), quickAck);
                    }
                } finally {
                    activeMedia.set(null);
                    activeUdpReceiverField.set(null);
                    udpInput = false;
                    activeUdpReceiver.set(null);
                }
                if (mediaFailure != null) throw mediaFailure;
            }
        } finally {
            listener.rumble(0, 0);
            if (sender != null) {
                sender.interrupt();
                try { sender.join(200); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private static String formatSessionBytes(long bytes) {
        double mb = bytes / 1_000_000.0;
        if (mb < 1000.0) return String.format(Locale.US, "%.1fMB", mb);
        return String.format(Locale.US, "%.2fGB", mb / 1000.0);
    }

    private static String errorDetail(Throwable error) {
        String detail = error.getMessage();
        return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
    }

    private String authenticate(DataInputStream in, DataOutputStream out, SSLSocket ssl, String device,
                                String certHexLower, String certHexUpper, boolean legacy, boolean requestApproval,
                                MediaOffer.Hello offerHello) throws Exception {
        boolean pinPairing = !options.pin().isEmpty();
        boolean approvePairing = !pinPairing && requestApproval;
        String quality = offerHello.quality();
        if (legacy) {
            write(out, HELLO, ("PFR1\n" + device + "\n" + options.pin() + "\n" + quality).getBytes(StandardCharsets.UTF_8));
            listener.status("Windowsホストで配信を承認してください");
            ssl.setSoTimeout(66_000);
            return expectReady(in, certHexLower);
        }

        DeviceKeys keys = DeviceKeys.open(certHexLower, pinPairing || approvePairing);
        if (keys == null) {
            listener.registrationRequired(certHexLower);
            throw new PairingRequired();
        }
        String mode = pinPairing ? ("\nPAIR\n" + options.pin()) : approvePairing ? "\nREQUEST\n-" : "\nDEVICE\n-";
        String hello = "PFR2\n" + device + mode + "\n" + keys.publicKey() + "\n" + quality;
        write(out, HELLO, hello.getBytes(StandardCharsets.UTF_8));

        int kind = in.readUnsignedByte();
        byte[] payload = read(in, 512);
        if (kind == ERROR) {
            String reason = new String(payload, StandardCharsets.UTF_8);
            if (offerHello.hasFeatures() && (reason.equals("配信の接続設定を確認してください。") ||
                    reason.equals("接続設定またはPINを確認してください。"))) throw new OptionalHelloRejected();
            // Older hosts reject the unknown PFR2 greeting before they consume the PIN.
            if (pinPairing && reason.equals("接続設定またはPINを確認してください。")) throw new LegacyHost();
            if (approvePairing && reason.equals("配信の接続設定を確認してください。")) {
                throw new IOException("古いWindowsホストです。ホストを更新するか、手動設定からPINを入力してください");
            }
            throw new IOException(reason);
        }
        if (kind != CHALLENGE || payload.length != 32) throw new IOException("端末認証の応答が無効です");
        write(out, PROOF, keys.sign(payload));
        if (!pinPairing && !approvePairing) {
            // インターネットモード（設計書 3.3）：端末認証の後にホストが PIN を要求する。
            // サーバー認証は TLS ハンドシェイク時のホスト証明書指紋検証で完了済み（設計書 3.）。
            if (options.internetMode()) return expectReadyOrPin(in, out, certHexLower);
            return expectReady(in, certHexLower);
        }

        if (approvePairing) {
            String code = confirmationCode(certHexUpper, keys.keyId(), payload);
            listener.status("PC側で「承認して登録」を押してください · 確認コード " + code);
        } else {
            listener.status("Windowsで「承認して登録」を押してください");
        }
        ssl.setSoTimeout(66_000);
        kind = in.readUnsignedByte();
        payload = read(in, 512);
        if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
        if (kind != PAIRED || payload.length != 0) throw new IOException("端末登録の応答が無効です");
        listener.registered(certHexLower);
        return expectReady(in, certHexLower);
    }

    private String expectReady(DataInputStream in, String certHexLower) throws IOException {
        int kind = in.readUnsignedByte();
        byte[] payload = read(in, 512);
        if (kind == PAIRING_REQUIRED) {
            listener.registrationRequired(certHexLower);
            throw new PairingRequired();
        }
        String response = new String(payload, StandardCharsets.UTF_8);
        if (kind == ERROR) throw new IOException(response);
        if (kind != READY) throw new IOException("ホストの応答形式が異なります");
        return response;
    }

    // インターネットモード（設計書 3.3）：PIN 認証つきの READY 待ち。
    // ホストは端末認証の後に PIN_REQUIRED を送る。セッショントークンがあれば
    // それで応答し、なければ PIN（メモリ内のみ、保存しない）で応答する。
    // PIN_OK のペイロードに新しいセッショントークンが入っていれば、メモリ内に保管する。
    private String expectReadyOrPin(DataInputStream in, DataOutputStream out, String certHexLower) throws Exception {
        try {
            int kind = in.readUnsignedByte();
            byte[] payload = read(in, 512);
            if (kind == PAIRING_REQUIRED) {
                listener.registrationRequired(certHexLower);
                throw new PairingRequired();
            }
            if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
            if (kind == READY) return new String(payload, StandardCharsets.UTF_8);
            if (kind != PIN_REQUIRED) throw new IOException("ホストの応答形式が異なります");

            String token = RemoteSessionTokenStore.get(certHexLower);
            if (token != null) {
                write(out, SESSION_TOKEN, token.getBytes(StandardCharsets.UTF_8));
            } else if (options.hasRemotePin()) {
                writeRemotePin(out, options.remotePin());
            } else {
                throw new IOException("遠隔接続用のPINを入力してください");
            }
            kind = in.readUnsignedByte();
            payload = read(in, 512);
            if (kind == PIN_REQUIRED) {
                // トークンが拒否された → PIN で応答し直す（1回のみ）。
                RemoteSessionTokenStore.clear(certHexLower);
                if (!options.hasRemotePin()) {
                    throw new IOException("遠隔接続用のPINを入力してください");
                }
                writeRemotePin(out, options.remotePin());
                kind = in.readUnsignedByte();
                payload = read(in, 512);
            }
            if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
            if (kind != PIN_OK) throw new IOException("PIN認証の応答が無効です");
            if (payload.length > 0) {
                RemoteSessionTokenStore.put(certHexLower, new String(payload, StandardCharsets.UTF_8));
            }
            return expectReady(in, certHexLower);
        } finally {
            // 認証完了・失敗を問わず、メモリ上の平文 PIN を即座に破棄する。
            options.clearRemotePin();
        }
    }

    private static void writeRemotePin(DataOutputStream out, char[] pinChars) throws IOException {
        byte[] pinBytes = new byte[pinChars.length];
        byte[] message = null;
        try {
            for (int i = 0; i < pinChars.length; i++) {
                pinBytes[i] = (byte) (pinChars[i] & 0x7F);
            }
            message = frame(PIN_RESPONSE, pinBytes);
            out.write(message);
            out.flush();
        } finally {
            Arrays.fill(pinBytes, (byte) 0);
            if (message != null) Arrays.fill(message, (byte) 0);
        }
    }

    private static String confirmationCode(String certHexUpper, String keyIdUpper, byte[] challenge) throws Exception {
        byte[] prefix = (certHexUpper + ":" + keyIdUpper + ":").getBytes(StandardCharsets.UTF_8);
        byte[] input = new byte[prefix.length + challenge.length];
        System.arraycopy(prefix, 0, input, 0, prefix.length);
        System.arraycopy(challenge, 0, input, prefix.length, challenge.length);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
        long value = ((digest[0] & 0xFFL) << 24) | ((digest[1] & 0xFFL) << 16)
                | ((digest[2] & 0xFFL) << 8) | (digest[3] & 0xFFL);
        return String.format(Locale.US, "%04d", value % 10_000L);
    }

    private static final class LegacyHost extends IOException { }
    private static final class PairingRequired extends IOException { }
    private static final class OptionalHelloRejected extends IOException { }

    private void receive(DataInputStream in, StreamMedia media, UdpMediaReceiver udpReceiver, boolean adaptive,
                         boolean fecSplit, boolean adaptiveFec, UsbQuickAck quickAck) throws IOException {
        long updated = SystemClock.elapsedRealtime();
        boolean awaitingBaseline = probe != null;
        long startedAt = updated;
        long rtt = -1, bytes = 0;
        long lastPong = 0;
        long lastFecCount = 0;
        long rttSum = 0, rttSamples = 0, rttMax = 0;
        long totalReceivedFrames = 0;
        long sessionTotalBytes = 0;
        boolean everUdpActive = false;
        int receivedFrames = 0, targetRateKbps = options.bitrateKbps();
        byte[] packetBuffer = new byte[128 * 1024];
        boolean traceReads = Log.isLoggable(StreamStats.WIFI_DIAGNOSTICS, Log.DEBUG);
        try {
            while (!closed) {
                long readStartNs = traceReads ? SystemClock.elapsedRealtimeNanos() : 0;
                if (probe == null) sessionStage = "制御受信";
                int kind = in.readUnsignedByte();
                if (probe == null) sessionStage = switch (kind) {
                    case VIDEO_RATE -> "ビットレート変更通知";
                    case VIDEO_FORMAT -> "映像形式変更通知";
                    case ERROR -> "ホストエラー通知";
                    case VIDEO -> "TCP映像受信";
                    case AUDIO -> "TCP音声受信";
                    default -> "制御データ受信";
                };
                int size = in.readInt();
                if (size < 0 || size > MAX_FRAME_BYTES) throw new IOException("配信データのサイズが無効です");
                if (size > packetBuffer.length) {
                    packetBuffer = new byte[Math.min(MAX_FRAME_BYTES, Math.max(size, packetBuffer.length * 2))];
                }
                in.readFully(packetBuffer, 0, size);
                if (quickAck != null) quickAck.afterRead();
                long readEndNs = traceReads && kind == VIDEO ? SystemClock.elapsedRealtimeNanos() : 0;
                long now = SystemClock.elapsedRealtime();
                bytes += size + 5;
                switch (kind) {
                    case VIDEO -> {
                        if (media.tcpVideo(packetBuffer, size, readStartNs, readEndNs)) {
                            receivedFrames++;
                            totalReceivedFrames++;
                        }
                    }
                    case AUDIO -> media.audio(packetBuffer, size, volume);
                    case PONG -> {
                        if (size != 8) throw new IOException("RTT応答の形式が無効です");
                        rtt = now - ByteBuffer.wrap(packetBuffer, 0, 8).getLong();
                        lastPong = now;
                        if (options.internetMode() && udpReceiver != null && probe == null)
                            udpReceiver.noteInternetRtt(now, rtt);
                        if (traceInput) Log.d("PocketFitInput", "rttMs=" + rtt + " pingMs=" + (now - rtt));
                        if (rtt >= 0 && awaitingBaseline) {
                            awaitingBaseline = false;
                            probe.baseline(rtt);
                            sessionStage = "診断開始待ち";
                            requestProbe();
                            break;
                        }
                        if (probe != null) probe.notePing(now - rtt, rtt);
                        if (rtt >= 0 && (probe != null || rtt <= 5_000)) {
                            rttSum += rtt;
                            rttSamples++;
                            if (rtt > rttMax) rttMax = rtt;
                        }
                    }
                    case VIDEO_RATE -> {
                        if (!adaptive || size != 4) throw new IOException("自動ビットレートの通知が無効です");
                        int rawRate = ByteBuffer.wrap(packetBuffer, 0, 4).getInt();
                        int nextKbps = rawRate <= 50 ? rawRate * 1000 : rawRate;
                        // A low-resolution tier can run at 0.5-1 Mbps even when the
                        // session starts with the default 6 Mbps ABR floor.
                        if (nextKbps < RemotePrefs.MIN_BITRATE_KBPS || nextKbps > options.bitrateKbps())
                            throw new IOException("自動ビットレートの値が範囲外です");
                        targetRateKbps = nextKbps;
                        media.trace().change(now, 0, 0, 0, nextKbps);
                        media.noteAbrRateChange();
                        Log.i("PocketFitStream", "Adaptive video target " + RemotePrefs.formatBitrateMbps(targetRateKbps));
                    }
                    case VIDEO_FORMAT -> {
                        // Dynamic FPS (and later dynamic resolution): width(2)
                        // + height(2) + fps(1) + bitrate(2: Mbps 1..50 or kbps 500..50000).
                        // Only valid when adaptive quality was requested.
                        if (!adaptive || size != 7) throw new IOException("映像フォーマットの通知が無効です");
                        int newWidth = ((packetBuffer[0] & 0xFF) << 8) | (packetBuffer[1] & 0xFF);
                        int newHeight = ((packetBuffer[2] & 0xFF) << 8) | (packetBuffer[3] & 0xFF);
                        int newFps = packetBuffer[4] & 0xFF;
                        int rawBitrate = ((packetBuffer[5] & 0xFF) << 8) | (packetBuffer[6] & 0xFF);
                        int nextKbps = rawBitrate <= 50 ? rawBitrate * 1000 : rawBitrate;
                        if (newWidth < 320 || newHeight < 240 || newFps < 1 || newFps > 240
                                || nextKbps < RemotePrefs.MIN_BITRATE_KBPS || nextKbps > options.bitrateKbps())
                            throw new IOException("映像フォーマットの値が範囲外です");
                        targetRateKbps = nextKbps;
                        media.trace().change(now, newWidth, newHeight, newFps, nextKbps);
                        media.noteFormatChange(newWidth, newHeight, newFps, nextKbps);
                        if (udpReceiver != null) udpReceiver.noteFps(newFps);
                    }
                    case RUMBLE -> {
                        if (size != 2) throw new IOException("振動データの形式が無効です");
                        listener.rumble(packetBuffer[0] & 0xFF, packetBuffer[1] & 0xFF);
                    }
                    case CURSOR_STATE -> {
                        if (size != 5) throw new IOException("カーソル状態の形式が無効です");
                        boolean visible = packetBuffer[0] != 0;
                        int cx = ((packetBuffer[1] & 0xFF) << 8) | (packetBuffer[2] & 0xFF);
                        int cy = ((packetBuffer[3] & 0xFF) << 8) | (packetBuffer[4] & 0xFF);
                        listener.cursorState(visible, cx, cy);
                    }
                    case PROBE_START -> {
                        if (size != 3) throw new IOException("回線診断の開始通知が無効です");
                        int stepCount = packetBuffer[0] & 0xFF;
                        int stepDurationMs = ((packetBuffer[1] & 0xFF) << 8) | (packetBuffer[2] & 0xFF);
                        NetworkProbe measurer = probe;
                        if (measurer != null) measurer.setStepDurationMs(stepDurationMs);
                        sessionStage = "測定中";
                        listener.status("回線診断：測定中です");
                        listener.probeStarted(stepCount, stepDurationMs);
                    }
                    case PROBE_END -> {
                        sessionStage = "診断結果受信";
                        if (size < 1) throw new IOException("回線診断の終了通知が無効です");
                        NetworkProbe measurer = probe;
                        if (measurer == null) throw new IOException("不明な配信データです");
                        long avgRtt = rttSamples > 0 ? rttSum / rttSamples : -1;
                        boolean udpOk = packetBuffer[0] == 0;
                        int[] sentCounts = null;
                        int abortedMask = 0;
                        if (size == 1) {
                            // Legacy host without per-step sent counts.
                        } else if (udpOk && size >= 4) {
                            int stepCount = packetBuffer[1] & 0xFF;
                            abortedMask = ((packetBuffer[2] & 0xFF) << 8) | (packetBuffer[3] & 0xFF);
                            if (size != 4 + stepCount * 4) throw new IOException("回線診断の終了通知が無効です");
                            sentCounts = new int[stepCount];
                            var buf = ByteBuffer.wrap(packetBuffer, 4, stepCount * 4);
                            for (int i = 0; i < stepCount; i++) sentCounts[i] = buf.getInt();
                        } else {
                            throw new IOException("回線診断の終了通知が無効です");
                        }
                        NetworkProbe.Result result = measurer.finish(avgRtt, udpOk, sentCounts, abortedMask);
                        listener.probeResult(result, options.probeMode());
                        close();
                    }
                    case ERROR -> throw new IOException(new String(packetBuffer, 0, size, StandardCharsets.UTF_8));
                    default -> throw new IOException("不明な配信データです");
                }
                if (options.probeMode() == PROBE_MODE_OFF && now - updated >= 1_000) {
                    if (media.retryDue(now, lastKeyframeRequestAt.get())) requestKeyframe(true);
                    long elapsed = now - updated;
                    long udpBytes = udpReceiver != null ? udpReceiver.drainBytes() : 0;
                    long udpFrames = udpReceiver != null ? udpReceiver.drainFrames() : 0;
                    long totalBytes = bytes + udpBytes;
                    sessionTotalBytes += totalBytes;
                    long totalFrames = receivedFrames + udpFrames;
                    totalReceivedFrames += udpFrames;
                    boolean udpActive = udpReceiver != null && udpReceiver.isActive();
                    boolean dualUdpActive = udpReceiver != null && udpReceiver.isDualActive(fecSplit);
                    if (udpActive) everUdpActive = true;
                    long fecCount = udpReceiver != null ? udpReceiver.fecRecoveredCount() : 0;
                    String[] lines = media.stats(elapsed, totalBytes, rtt, udpActive, dualUdpActive, fecSplit, fecCount);
                    String target = adaptive ? " · 自動 " + RemotePrefs.formatBitrateMbps(targetRateKbps) : "";
                    String usage = " · " + formatSessionBytes(sessionTotalBytes);
                    if (now - startedAt >= 3000 && !media.hasRenderedFrame()) {
                        String waiting = negotiatedCodec + " · " + videoStatus(media);
                        listener.stats(waiting + "\n" + lines[0], waiting);
                    } else {
                        listener.stats(lines[0] + target + usage, lines[1] + target + usage);
                    }
                    if ((adaptive || adaptiveFec) && rtt >= 0 && rtt <= 5_000 && now - lastPong <= 2_000) {
                        int arrivalFps = Math.min(240, (int) Math.round(totalFrames * 1_000.0 / elapsed));
                        byte[] payload;
                        if (adaptiveFec) {
                            // Extended feedback: rtt + arrivalFps + lostPermille + recoveredPermille.
                            // Only sent when the host advertised adfec; old hosts accept 8 bytes only.
                            long lost = udpReceiver != null ? udpReceiver.drainLostFrames() : 0;
                            long recovered = Math.max(0, fecCount - lastFecCount);
                            long total = Math.max(1, totalFrames + lost);
                            int lostPermille = (int) Math.min(1000, lost * 1000 / total);
                            int recoveredPermille = (int) Math.min(1000, recovered * 1000 / total);
                            payload = ByteBuffer.allocate(16).putInt((int) rtt).putInt(arrivalFps)
                                    .putInt(lostPermille).putInt(recoveredPermille).array();
                        } else {
                            payload = ByteBuffer.allocate(8).putInt((int) rtt).putInt(arrivalFps).array();
                        }
                        synchronized (controls) {
                            pendingFeedback = frame(NETWORK_FEEDBACK, payload);
                            controls.notifyAll();
                        }
                    }
                    lastFecCount = fecCount;
                    receivedFrames = 0;
                    updated = now;
                    bytes = 0;
                }
            }
        } catch (IOException | RuntimeException failure) {
            recordFailure(sessionStage, failure);
            throw failure;
        } finally {
            if (udpReceiver != null) {
                totalReceivedFrames += udpReceiver.drainFrames();
                if (udpReceiver.isActive()) everUdpActive = true;
            }
            videoStarted = media.hasRenderedFrame();
            if (!videoStarted) startupState = videoStatus(media);
            long fecTotal = udpReceiver != null ? udpReceiver.fecRecoveredCount() : 0;
            long primaryWins = udpReceiver != null ? udpReceiver.primaryWinCount() : 0;
            long secondaryWins = udpReceiver != null ? udpReceiver.secondaryWinCount() : 0;
            String summary = media.buildSessionSummary(rttSum, rttSamples, rttMax, everUdpActive,
                    primaryWins, secondaryWins, fecTotal, fecSplit,
                    options.bitrateKbps(), adaptive, totalReceivedFrames);
            if (summary != null && options.probeMode() == PROBE_MODE_OFF) {
                Log.i("PocketFitStream", "Session summary:\n" + summary);
                pendingSummary = summary;
            }
        }
    }

    private void sendControls(DataOutputStream out) {
        if (traceInput) Log.d("PocketFitInput", "offsetNs=" + (SystemClock.elapsedRealtimeNanos() - System.nanoTime()));
        try {
            ControlSender.run(controls, this::pollControlLocked, () -> !closed, out,
                    SystemClock::elapsedRealtime, 1_000, now -> frame(PING, ByteBuffer.allocate(8).putLong(now).array()));
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException error) {
            if (!closed) {
                recordFailure("制御送信", error);
                controlSendFailure = error;
            }
            close();
        }
    }

    private byte[] pollControlLocked() {
        byte[] control = controls.poll();
        if (traceInput && control != null && control[0] == GAMEPAD) {
            long polled = System.nanoTime();
            Log.d("PocketFitInput", "padWaitNs=" + (polled - controls.polledGamepadNs())
                    + " pollNs=" + polled + " a=" + (control[5] & 1));
        }
        if (control != null) return control;
        byte[] feedback = pendingFeedback;
        if (feedback != null) {
            pendingFeedback = null;
            return feedback;
        }
        byte[] keyReq = pendingKeyframeRequest;
        if (keyReq != null) {
            pendingKeyframeRequest = null;
            return keyReq;
        }
        byte[] retransmitReq = pendingRetransmitRequest;
        if (retransmitReq != null) {
            pendingRetransmitRequest = null;
            return retransmitReq;
        }
        byte[] probeReq = pendingProbeRequest;
        if (probeReq != null) {
            pendingProbeRequest = null;
            return probeReq;
        }
        return null;
    }

    @Override public void close() {
        closed = true;
        ready = false;
        synchronized (controls) { controls.notifyAll(); }
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    private static byte[] read(DataInputStream stream, int max) throws IOException {
        int size = stream.readInt();
        if (size < 0 || size > max) throw new IOException("配信データのサイズが無効です");
        byte[] payload = new byte[size];
        stream.readFully(payload);
        return payload;
    }

    private static void write(DataOutputStream out, int kind, byte[] payload) throws IOException {
        byte[] message = frame(kind, payload);
        out.write(message);
        out.flush();
    }

    private static SSLContext tls(byte[] expectedFingerprint, AtomicReference<byte[]> peerHashOut) throws Exception {
        var trust = new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("Client certificate not supported");
            }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("ホスト証明書がありません");
                chain[0].checkValidity();
                try {
                    byte[] received = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (expectedFingerprint != null && !MessageDigest.isEqual(expectedFingerprint, received)) {
                        throw new CertificateException("ホストの指紋が一致しません");
                    }
                    peerHashOut.set(received);
                } catch (java.security.NoSuchAlgorithmException error) {
                    throw new CertificateException(error);
                }
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {trust}, null);
        return context;
    }
}
