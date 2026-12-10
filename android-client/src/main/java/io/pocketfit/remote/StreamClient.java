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
import java.util.ArrayList;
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
    record Options(String address, String fingerprintId, byte[] fingerprint, String pin, boolean registered,
                   int height, int fps, int bitrate, int monitor, int videoCodec, boolean adaptiveBitrate,
                   boolean preferOpus, boolean preferUdp, boolean enableRumble, boolean preferSubframes,
                   int wifiMode, boolean onHotspotSelf, String hotspotIp,
                   String hotspotSsid, String hotspotPass, boolean hotspotWpa3) {
        boolean needsSecondaryWifi() {
            if (USB_LOOPBACK_HOST.equals(address)) return false;
            if (RemotePrefs.isDualWifiMode(wifiMode)) return !onHotspotSelf && (!hotspotSsid.isEmpty() || registered);
            if (wifiMode == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY) return !onHotspotSelf && !hotspotIp.isEmpty() && (!hotspotSsid.isEmpty() || registered);
            return false;
        }
        Options withMonitor(int index) {
            return new Options(address, fingerprintId, fingerprint, pin, registered, height, fps, bitrate,
                    index, videoCodec, adaptiveBitrate, preferOpus, preferUdp, enableRumble, preferSubframes,
                    wifiMode, onHotspotSelf, hotspotIp, hotspotSsid, hotspotPass, hotspotWpa3);
        }
    }

    interface Listener {
        void status(String value);
        void stats(String full, String compact);
        void registered(String fingerprintId);
        void registrationRequired(String fingerprintId);
        void ready(int width, int height, String fingerprintId, int monitorCount, int activeMonitor, int videoCodec);
        void rumble(int left, int right);
        default void wifiScanActive(boolean scanning) { }
        default void hotspotCredentialsSynced(String ssid, String passphrase) { }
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
    private final ControlQueue controls = new ControlQueue();
    private final AtomicLong lastKeyframeRequestAt = new AtomicLong();
    private final AtomicReference<StreamMedia> activeMedia = new AtomicReference<>();
    private byte[] pendingFeedback;
    private byte[] pendingKeyframeRequest;
    private volatile Socket socket;
    private volatile IOException mediaFailure;
    private volatile boolean closed, ready;
    private volatile float volume;

    StreamClient(Context appContext, Options options, Surface surface, float volume, int audioBufferMs, Listener listener) {
        this.appContext = appContext;
        this.options = options;
        this.surface = surface;
        this.volume = volume;
        this.audioBufferMs = audioBufferMs;
        this.tuning = readTuning();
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
        synchronized (controls) {
            if (!ready()) return;
            controls.pointer(move, buttons, x, y, wheel);
            controls.notifyAll();
        }
    }

    void relativePointer(int buttons, int x, int y, int wheel) {
        if (!ready()) return;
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

    private void requestKeyframe() {
        long now = SystemClock.elapsedRealtime();
        long prev = lastKeyframeRequestAt.get();
        if (now - prev < tuning.keyframeThrottleMs() || !lastKeyframeRequestAt.compareAndSet(prev, now)) return;
        if (!ready()) return;
        synchronized (controls) {
            if (!ready()) return;
            pendingKeyframeRequest = frame(KEYFRAME_REQUEST, new byte[0]);
            StreamMedia media = activeMedia.get();
            if (media != null) media.noteKeyframeRequested();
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
            boolean adaptive = options.adaptiveBitrate();
            boolean opus = options.preferOpus() && StreamAudio.supportsOpus();
            boolean udp = options.preferUdp() && !isUsb();
            boolean hotspotOnlyViaSecondary = !isUsb()
                    && options.wifiMode() == RemotePrefs.WIFI_MODE_HOTSPOT_ONLY
                    && !options.onHotspotSelf()
                    && !options.hotspotIp().isEmpty();
            boolean wantDualWifi = udp && RemotePrefs.isDualWifiMode(options.wifiMode()) && !options.onHotspotSelf();
            boolean wantSecondaryWifi = (hotspotOnlyViaSecondary || wantDualWifi)
                    && SecondaryWifiLink.isSupported(appContext)
                    && SecondaryWifiLink.hasPermission(appContext);
            boolean rumble = options.enableRumble();
            boolean subframes = options.preferSubframes();
            boolean largeVbv = tuning.largeVbvBuffer();
            boolean allowLowLatencyAudio = true;

            String effectiveSsid = options.hotspotSsid() == null ? "" : options.hotspotSsid().trim();
            String effectivePass = options.hotspotPass() == null ? "" : options.hotspotPass();
            boolean syncedCredentials = false;
            if (wantSecondaryWifi && options.registered() && (effectiveSsid.isEmpty() || effectivePass.isEmpty())) {
                listener.status("PC からホットスポット設定を暗号化同期中...");
                String[] synced = fetchHotspotCredentials();
                syncedCredentials = true;
                if (synced != null) {
                    effectiveSsid = synced[0];
                    effectivePass = synced[1];
                }
            }

            boolean needSecondaryWifi = wantSecondaryWifi && !effectiveSsid.isEmpty();

            if (needSecondaryWifi) {
                listener.wifiScanActive(true);
                listener.status(hotspotOnlyViaSecondary
                        ? "PC ホットスポットへ接続中..."
                        : "2回線接続中（PC ホットスポット）...");
                secondaryWifi = connectSecondaryWifi(effectiveSsid, effectivePass, options.hotspotWpa3(),
                        secondaryNetwork, activeUdpReceiver);
                if (secondaryNetwork.get() == null && options.registered() && !syncedCredentials && !closed) {
                    // Cached hotspot password may have changed on Windows; re-sync over TLS once and retry if updated.
                    String[] synced = fetchHotspotCredentials();
                    if (synced != null && (!synced[0].equals(effectiveSsid) || !synced[1].equals(effectivePass))) {
                        effectiveSsid = synced[0];
                        effectivePass = synced[1];
                        listener.status("更新されたホットスポット設定で再接続中...");
                        secondaryWifi = connectSecondaryWifi(effectiveSsid, effectivePass, options.hotspotWpa3(),
                                secondaryNetwork, activeUdpReceiver);
                    }
                }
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

            boolean fecSplit = dualUdp && options.wifiMode() == RemotePrefs.WIFI_MODE_FEC_SPLIT;

            int widthGuess = options.height() * 16 / 9;
            String av1Decoder = options.videoCodec() == StreamMedia.CODEC_AV1
                    ? StreamMedia.findAv1Decoder(widthGuess, options.height(), options.fps()) : null;
            String hevcDecoder = options.videoCodec() >= StreamMedia.CODEC_HEVC
                    ? StreamMedia.findHevcDecoder(widthGuess, options.height(), options.fps()) : null;
            int requestedCodec = options.videoCodec() == StreamMedia.CODEC_AV1 && av1Decoder != null ? StreamMedia.CODEC_AV1
                    : options.videoCodec() >= StreamMedia.CODEC_HEVC && hevcDecoder != null ? StreamMedia.CODEC_HEVC
                    : StreamMedia.CODEC_H264;

            while (!closed) {
                try {
                    session(connectAddress, primaryNetwork, legacy, forceApproveRequest, requestedCodec, av1Decoder, hevcDecoder,
                            adaptive, opus, udp, dualUdp, fecSplit, secondaryNetwork, activeUdpReceiver, rumble, subframes,
                            allowLowLatencyAudio, largeVbv);
                    break;
                } catch (PairingRequired retry) {
                    if (forceApproveRequest) throw retry;
                    forceApproveRequest = true;
                } catch (LegacyHost retry) {
                    if (legacy) throw retry;
                    legacy = true;
                } catch (OptionalHelloRejected retry) {
                    if (fecSplit) {
                        fecSplit = false;
                    } else if (largeVbv) {
                        largeVbv = false;
                    } else if (allowLowLatencyAudio && (opus || udp)) {
                        allowLowLatencyAudio = false;
                    } else if (subframes) {
                        subframes = false;
                    } else if (dualUdp) {
                        dualUdp = false;
                    } else if (opus || udp || rumble || requestedCodec == StreamMedia.CODEC_AV1) {
                        opus = false;
                        udp = false;
                        rumble = false;
                        if (requestedCodec == StreamMedia.CODEC_AV1) {
                            requestedCodec = hevcDecoder != null ? StreamMedia.CODEC_HEVC : StreamMedia.CODEC_H264;
                        }
                        listener.status("互換モードで接続し直しています");
                    } else if (adaptive) {
                        adaptive = false;
                        listener.status("固定ビットレートで接続し直しています");
                    } else if (requestedCodec == StreamMedia.CODEC_HEVC) {
                        requestedCodec = StreamMedia.CODEC_H264;
                        listener.status("H.264で接続し直しています");
                    } else {
                        throw retry;
                    }
                }
            }
        } catch (Exception failure) {
            if (mediaFailure != null) {
                error = "配信切断 · " + errorDetail(mediaFailure);
            } else if (!closed) {
                if (isUsb() && failure instanceof java.net.ConnectException) {
                    error = "USB未接続（PCとUSB-Cでつなぎ、Windows側が待ち受け中か確認してください）";
                } else {
                    error = "配信切断 · " + errorDetail(failure);
                }
            }
        } finally {
            activeUdpReceiver.set(null);
            if (secondaryWifi != null) secondaryWifi.close();
            listener.rumble(0, 0);
            close();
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

    private String[] fetchHotspotCredentials() {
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
                String hello = "PFR2\n" + sanitizedDeviceName() + "\nHSYNC\n-\n" + keys.publicKey();
                write(out, HELLO, hello.getBytes(StandardCharsets.UTF_8));

                int kind = in.readUnsignedByte();
                byte[] payload = read(in, 512);
                if (kind != CHALLENGE || payload.length != 32) return null;
                write(out, PROOF, keys.sign(payload));

                kind = in.readUnsignedByte();
                payload = read(in, 512);
                if (kind != HOTSPOT_CONFIG) return null;
                String text = new String(payload, StandardCharsets.UTF_8);
                int nl = text.indexOf('\n');
                if (nl <= 0 || nl >= text.length() - 1) return null;
                String ssid = text.substring(0, nl).trim();
                String pass = text.substring(nl + 1);
                if (ssid.isEmpty() || pass.isEmpty()) return null;
                Log.i("PocketFitDualWifi", "Synced mobile hotspot credentials over TLS for SSID: " + ssid);
                listener.hotspotCredentialsSynced(ssid, pass);
                return new String[] { ssid, pass };
            }
        } catch (Exception error) {
            Log.w("PocketFitDualWifi", "Hotspot credential TLS sync skipped: " + error.getMessage());
            return null;
        } finally {
            socket = null;
        }
    }

    private void session(String connectAddress, Network primaryNetwork,
                         boolean legacy, boolean requestApproval, int requestedCodec,
                         String av1Decoder, String hevcDecoder,
                         boolean adaptive, boolean opus, boolean udp, boolean dualUdp, boolean fecSplit,
                         AtomicReference<Network> secondaryNetwork,
                         AtomicReference<UdpMediaReceiver> activeUdpReceiver,
                         boolean rumble, boolean subframes, boolean allowLowLatencyAudio, boolean largeVbv) throws Exception {
        // Re-read tuning for this session so changes saved after the
        // StreamClient was created (e.g. use_gl_render) take effect on reconnect.
        // Note: the largeVbv parameter (not the re-read tuning) controls the
        // vbvbig hello token, so the OptionalHelloRejected retry that clears
        // largeVbv still works.
        tuning = readTuning();
        Thread sender = null;
        var peerCertHash = new AtomicReference<byte[]>();
        try (Socket raw = primaryNetwork != null ? primaryNetwork.getSocketFactory().createSocket() : new Socket()) {
            socket = raw;
            if (closed) return;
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
                int effectiveCodec = legacy ? StreamMedia.CODEC_H264 : requestedCodec;
                boolean requestAdaptive = adaptive && !legacy;
                boolean requestOpus = opus && !legacy;
                boolean requestOpus5 = requestOpus && allowLowLatencyAudio;
                boolean requestUdp = udp && !legacy;
                boolean requestUdpPcm = !requestOpus && requestUdp && allowLowLatencyAudio;
                boolean requestDualUdp = dualUdp && requestUdp;
                boolean requestFecSplit = requestDualUdp && fecSplit;
                boolean requestRumble = rumble && !legacy;
                boolean requestSubframes = subframes && !legacy;
                boolean requestLargeVbv = largeVbv && !legacy;

                String response = authenticate(in, out, ssl, device,
                        certHexLower, certHexUpper, legacy, needApproval,
                        effectiveCodec, requestAdaptive, requestOpus, requestOpus5, requestUdp, requestUdpPcm,
                        requestDualUdp, requestFecSplit, requestRumble, requestSubframes, requestLargeVbv);
                var settings = MediaSettings.parse(response, effectiveCodec, hevcDecoder != null,
                        requestAdaptive, requestOpus, requestOpus5, requestUdp, requestUdpPcm,
                        requestDualUdp, requestFecSplit, requestRumble, requestSubframes);
                ssl.setSoTimeout(5_000);
                ready = true;
                listener.ready(settings.width(), settings.height(), certHexLower,
                        settings.monitorCount(), settings.activeMonitor(), settings.videoCodec());
                sender = new Thread(() -> sendControls(out), "PocketFit controls");
                sender.setPriority(Thread.MAX_PRIORITY - 2);
                sender.start();

                String decoderName = settings.videoCodec() == StreamMedia.CODEC_AV1 ? av1Decoder
                        : settings.videoCodec() == StreamMedia.CODEC_HEVC ? hevcDecoder : null;
                int audioPacketMs = settings.opus() ? (settings.opus5() ? 5 : 10) : 5;
                try (var media = new StreamMedia(settings.width(), settings.height(), settings.fps(), surface,
                        settings.audioRate(), audioBufferMs, settings.videoCodec(), decoderName,
                        settings.opus(), settings.udpPcm(), audioPacketMs, settings.subframes(), tuning,
                        this::requestKeyframe, err -> { mediaFailure = err; close(); });
                     var udpReceiver = settings.udpConfig() != null
                             ? new UdpMediaReceiver(primaryNetwork, connectAddress, settings.udpConfig(), settings.fps(),
                                     settings.subframes(), tuning.reorderGraceMs(), media, () -> volume,
                                     this::requestKeyframe, err -> { mediaFailure = err; close(); })
                             : null) {
                    activeMedia.set(media);
                    activeUdpReceiver.set(udpReceiver);
                    if (udpReceiver != null) {
                        udpReceiver.start();
                        Network secNet = secondaryNetwork.get();
                        if (dualUdp && secNet != null && settings.altUdpHost() != null) {
                            udpReceiver.attachSecondary(secNet, InetAddress.getByName(settings.altUdpHost()));
                        }
                    }
                    receive(in, media, udpReceiver, settings.adaptive(), settings.fecSplit());
                } finally {
                    activeMedia.set(null);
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

    private static String errorDetail(Throwable error) {
        String detail = error.getMessage();
        return detail == null || detail.isBlank() ? error.getClass().getSimpleName() : detail;
    }

    private record MediaSettings(int width, int height, int audioRate, int fps, int monitorCount,
                                 int activeMonitor, int videoCodec, boolean adaptive, boolean opus, boolean opus5,
                                 boolean udpPcm, boolean subframes,
                                 UdpMediaReceiver.Config udpConfig, String altUdpHost, boolean fecSplit) {
        private static MediaSettings parse(String response, int requestedCodec, boolean hasHevcDecoder,
                                           boolean requestAdaptive, boolean requestOpus, boolean requestOpus5,
                                           boolean requestUdp, boolean requestUdpPcm, boolean requestDualUdp, boolean requestFecSplit,
                                           boolean requestRumble, boolean requestSubframes) throws IOException {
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

            boolean adaptive = false, opus = false, opus5 = false, udpPcm = false, rumble = false, subframes = false;
            UdpMediaReceiver.Config udpConfig = null;
            String altUdpHost = null;
            boolean fecSplit = false;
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
                        else if (token.equals("fecsplit")) fecSplit = true;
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
                            || (requestedCodec == StreamMedia.CODEC_AV1 && hasHevcDecoder)));

            if (width < 2 || width > 2560 || height < 2 || height > 1440 ||
                    (fps != 30 && fps != 40 && fps != 60 && fps != 90 && fps != 120) ||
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
                    !((audioRate == 0 && channels == 0) || (audioRate == 48000 && channels == 2)))
                throw new IOException("配信設定が無効です");
            int monitorCount, activeMonitor;
            try {
                monitorCount = fields.length >= 7 ? Math.max(1, Integer.parseInt(fields[5])) : 1;
                activeMonitor = fields.length >= 7 ? Math.max(0, Integer.parseInt(fields[6])) : 0;
            } catch (NumberFormatException error) {
                throw new IOException("モニター情報が無効です", error);
            }
            return new MediaSettings(width, height, audioRate, fps, monitorCount, activeMonitor,
                    videoCodec, adaptive, opus, opus5, udpPcm, subframes, udpConfig, altUdpHost, fecSplit);
        }
    }

    private String authenticate(DataInputStream in, DataOutputStream out, SSLSocket ssl, String device,
                                String certHexLower, String certHexUpper, boolean legacy, boolean requestApproval,
                                int requestedCodec, boolean requestAdaptive, boolean requestOpus, boolean requestOpus5,
                                boolean requestUdp, boolean requestUdpPcm, boolean requestDualUdp, boolean requestFecSplit,
                                boolean requestRumble,
                                boolean requestSubframes, boolean requestLargeVbv) throws Exception {
        boolean pinPairing = !options.pin().isEmpty();
        boolean approvePairing = !pinPairing && requestApproval;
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
        if (requestLargeVbv) features.add("vbvbig");

        String quality = options.height() + "\n" + options.fps() + "\n" + options.bitrate();
        if (!features.isEmpty() || options.monitor() >= 0) quality += "\n" + options.monitor();
        if (!features.isEmpty()) quality += "\n" + String.join("+", features);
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
            if (!features.isEmpty() && (reason.equals("配信の接続設定を確認してください。") ||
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
        if (!pinPairing && !approvePairing) return expectReady(in, certHexLower);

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
                         boolean fecSplit) throws IOException {
        long updated = SystemClock.elapsedRealtime();
        long rtt = -1, bytes = 0;
        long lastPong = 0;
        long rttSum = 0, rttSamples = 0, rttMax = 0;
        long totalReceivedFrames = 0;
        boolean everUdpActive = false;
        int receivedFrames = 0, targetRate = options.bitrate();
        byte[] packetBuffer = new byte[128 * 1024];
        try {
            while (!closed) {
                int kind = in.readUnsignedByte();
                int size = in.readInt();
                if (size < 0 || size > MAX_FRAME_BYTES) throw new IOException("配信データのサイズが無効です");
                if (size > packetBuffer.length) {
                    packetBuffer = new byte[Math.min(MAX_FRAME_BYTES, Math.max(size, packetBuffer.length * 2))];
                }
                in.readFully(packetBuffer, 0, size);
                long now = SystemClock.elapsedRealtime();
                bytes += size + 5;
                switch (kind) {
                    case VIDEO -> {
                        if (media.video(packetBuffer, size)) {
                            receivedFrames++;
                            totalReceivedFrames++;
                        }
                    }
                    case AUDIO -> media.audio(packetBuffer, size, volume);
                    case PONG -> {
                        if (size != 8) throw new IOException("RTT応答の形式が無効です");
                        rtt = now - ByteBuffer.wrap(packetBuffer, 0, 8).getLong();
                        lastPong = now;
                        if (rtt >= 0 && rtt <= 5_000) {
                            rttSum += rtt;
                            rttSamples++;
                            if (rtt > rttMax) rttMax = rtt;
                        }
                    }
                    case VIDEO_RATE -> {
                        if (!adaptive || size != 4) throw new IOException("自動ビットレートの通知が無効です");
                        targetRate = ByteBuffer.wrap(packetBuffer, 0, 4).getInt();
                        if (targetRate < 6 || targetRate > options.bitrate())
                            throw new IOException("自動ビットレートの値が範囲外です");
                        media.noteAbrRateChange();
                        Log.i("PocketFitStream", "Adaptive video target " + targetRate + " Mbps");
                    }
                    case RUMBLE -> {
                        if (size != 2) throw new IOException("振動データの形式が無効です");
                        listener.rumble(packetBuffer[0] & 0xFF, packetBuffer[1] & 0xFF);
                    }
                    case ERROR -> throw new IOException(new String(packetBuffer, 0, size, StandardCharsets.UTF_8));
                    default -> throw new IOException("不明な配信データです");
                }
                if (now - updated >= 1_000) {
                    long elapsed = now - updated;
                    long udpBytes = udpReceiver != null ? udpReceiver.drainBytes() : 0;
                    long udpFrames = udpReceiver != null ? udpReceiver.drainFrames() : 0;
                    long totalBytes = bytes + udpBytes;
                    long totalFrames = receivedFrames + udpFrames;
                    totalReceivedFrames += udpFrames;
                    boolean udpActive = udpReceiver != null && udpReceiver.isActive();
                    boolean dualUdpActive = udpReceiver != null && udpReceiver.isDualActive(fecSplit);
                    if (udpActive) everUdpActive = true;
                    long fecCount = udpReceiver != null ? udpReceiver.fecRecoveredCount() : 0;
                    String[] lines = media.stats(elapsed, totalBytes, rtt, udpActive, dualUdpActive, fecSplit, fecCount);
                    String target = adaptive ? " · 自動 " + targetRate + " Mbps" : "";
                    listener.stats(lines[0] + target, lines[1] + target);
                    if (adaptive && rtt >= 0 && rtt <= 5_000 && now - lastPong <= 2_000) {
                        int arrivalFps = Math.min(240, (int) Math.round(totalFrames * 1_000.0 / elapsed));
                        byte[] payload = ByteBuffer.allocate(8).putInt((int) rtt).putInt(arrivalFps).array();
                        synchronized (controls) {
                            pendingFeedback = frame(NETWORK_FEEDBACK, payload);
                            controls.notifyAll();
                        }
                    }
                    receivedFrames = 0;
                    updated = now;
                    bytes = 0;
                }
            }
        } finally {
            if (udpReceiver != null) {
                totalReceivedFrames += udpReceiver.drainFrames();
                if (udpReceiver.isActive()) everUdpActive = true;
            }
            long fecTotal = udpReceiver != null ? udpReceiver.fecRecoveredCount() : 0;
            long primaryWins = udpReceiver != null ? udpReceiver.primaryWinCount() : 0;
            long secondaryWins = udpReceiver != null ? udpReceiver.secondaryWinCount() : 0;
            String summary = media.buildSessionSummary(rttSum, rttSamples, rttMax, everUdpActive,
                    primaryWins, secondaryWins, fecTotal, fecSplit,
                    options.bitrate(), adaptive, totalReceivedFrames);
            if (summary != null) {
                Log.i("PocketFitStream", "Session summary:\n" + summary);
                listener.sessionSummary(summary);
            }
        }
    }

    private void sendControls(DataOutputStream out) {
        long nextPing = 0;
        try {
            while (!closed) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextPing) {
                    write(out, PING, ByteBuffer.allocate(8).putLong(now).array());
                    nextPing = now + 1_000;
                }
                byte[] message;
                synchronized (controls) {
                    message = pollControlLocked();
                    if (message == null && !closed) {
                        long waitMs = Math.max(1, nextPing - SystemClock.elapsedRealtime());
                        controls.wait(waitMs);
                        message = pollControlLocked();
                    }
                }
                if (message != null) {
                    out.write(message);
                    out.flush();
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException error) {
            close();
        }
    }

    private byte[] pollControlLocked() {
        byte[] control = controls.poll();
        if (control != null) return control;
        byte[] feedback = pendingFeedback;
        if (feedback != null) {
            pendingFeedback = null;
            return feedback;
        }
        byte[] keyReq = pendingKeyframeRequest;
        pendingKeyframeRequest = null;
        return keyReq;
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
