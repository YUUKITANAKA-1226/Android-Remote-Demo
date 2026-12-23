package io.pocketfit.remote;

import static io.pocketfit.remote.Wire.*;

import android.os.Build;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

// Issue #48: asks an always-on registered host (typically over Tailscale) to
// broadcast a Wake-on-LAN magic packet on its local LAN for another PC.
final class WakeRelayClient {
    static final class PinRequiredException extends IOException {
        PinRequiredException() { super("中継ホストの遠隔接続用PINが必要です"); }
    }

    private WakeRelayClient() { }

    static void requestWake(String relayHost, String relayFingerprintHex, String targetMac, char[] remotePin)
            throws IOException {
        String normalizedMac = WakeOnLan.normalizeMac(targetMac);
        if (normalizedMac.isEmpty()) throw new IOException("MACアドレスが無効です");
        String fpHex = Wire.normalizeFingerprint(relayFingerprintHex);
        if (!fpHex.matches("[0-9a-f]{64}")) throw new IOException("中継ホストの指紋が未登録です");
        byte[] expectedFp = Wire.hexBytes(fpHex);

        try {
            var peerCertHash = new AtomicReference<byte[]>();
            try (Socket raw = new Socket()) {
                raw.setTcpNoDelay(true);
                raw.connect(new InetSocketAddress(relayHost, STREAM_PORT), 6_000);
                raw.setSoTimeout(10_000);
                try (SSLSocket ssl = (SSLSocket) tls(expectedFp, peerCertHash).getSocketFactory()
                        .createSocket(raw, relayHost, STREAM_PORT, true)) {
                    ssl.setEnabledProtocols(Build.VERSION.SDK_INT >= 29
                            ? new String[] { "TLSv1.3", "TLSv1.2" } : new String[] { "TLSv1.2" });
                    ssl.startHandshake();

                    byte[] certHash = peerCertHash.get();
                    if (certHash == null || certHash.length != 32) {
                        throw new IOException("中継ホストの証明書を確認できませんでした");
                    }
                    String certHexLower = DeviceKeys.toHexUpper(certHash).toLowerCase(Locale.ROOT);
                    DeviceKeys keys = DeviceKeys.open(certHexLower, false);
                    if (keys == null) {
                        throw new IOException("中継ホストとのペアリング情報が見つかりません。家庭内LANで再登録してください");
                    }

                    var in = new DataInputStream(new BufferedInputStream(ssl.getInputStream(), 4 * 1024));
                    var out = new DataOutputStream(ssl.getOutputStream());
                    String hello = "PFR2\n" + sanitizedDeviceName() + "\nWOL\n" + normalizedMac + "\n" + keys.publicKey();
                    write(out, HELLO, hello.getBytes(StandardCharsets.UTF_8));

                    int kind = in.readUnsignedByte();
                    byte[] payload = read(in, 512);
                    if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
                    if (kind != CHALLENGE || payload.length != 32) {
                        throw new IOException("中継ホストの端末認証応答が無効です");
                    }
                    write(out, PROOF, keys.sign(payload));

                    kind = in.readUnsignedByte();
                    payload = read(in, 512);
                    if (kind == PAIRING_REQUIRED) {
                        throw new IOException("この端末は中継ホストに登録されていません。家庭内LANでペアリングしてください");
                    }
                    if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
                    if (kind == PIN_REQUIRED) {
                        String token = RemoteSessionTokenStore.get(certHexLower);
                        if (token != null) {
                            write(out, SESSION_TOKEN, token.getBytes(StandardCharsets.UTF_8));
                        } else if (hasPin(remotePin)) {
                            writeRemotePin(out, remotePin);
                        } else {
                            throw new PinRequiredException();
                        }
                        kind = in.readUnsignedByte();
                        payload = read(in, 512);
                        if (kind == PIN_REQUIRED) {
                            RemoteSessionTokenStore.clear(certHexLower);
                            if (!hasPin(remotePin)) throw new PinRequiredException();
                            writeRemotePin(out, remotePin);
                            kind = in.readUnsignedByte();
                            payload = read(in, 512);
                        }
                        if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
                        if (kind != PIN_OK) throw new IOException("中継ホストのPIN認証応答が無効です");
                        if (payload.length > 0) {
                            RemoteSessionTokenStore.put(certHexLower, new String(payload, StandardCharsets.UTF_8));
                        }
                        kind = in.readUnsignedByte();
                        payload = read(in, 512);
                    }
                    if (kind == ERROR) throw new IOException(new String(payload, StandardCharsets.UTF_8));
                    if (kind != WAKE_RESULT) {
                        throw new IOException("中継ホストが遠隔起動に対応していません（ホストを更新してください）");
                    }
                }
            }
        } catch (IOException ex) {
            throw ex;
        } catch (Exception ex) {
            String msg = ex.getMessage();
            throw new IOException(msg == null || msg.isBlank() ? ex.getClass().getSimpleName() : msg, ex);
        } finally {
            if (remotePin != null) Arrays.fill(remotePin, '\0');
        }
    }

    static boolean isHostPortReachable(String host, int timeoutMs) {
        if (host == null || host.isEmpty()) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, STREAM_PORT), Math.max(500, timeoutMs));
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean hasPin(char[] pin) {
        if (pin == null || pin.length == 0) return false;
        for (char c : pin) if (c != '\0') return true;
        return false;
    }

    private static String sanitizedDeviceName() {
        String device = Build.MODEL == null ? "" : Build.MODEL.replaceAll("[\\p{Cntrl}]", "").trim();
        if (device.isEmpty()) device = "Android";
        return device.substring(0, Math.min(device.length(), 48));
    }

    private static byte[] read(DataInputStream stream, int max) throws IOException {
        int size = stream.readInt();
        if (size < 0 || size > max) throw new IOException("応答データのサイズが無効です");
        byte[] payload = new byte[size];
        stream.readFully(payload);
        return payload;
    }

    private static void write(DataOutputStream out, int kind, byte[] payload) throws IOException {
        byte[] message = frame(kind, payload);
        out.write(message);
        out.flush();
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
                    if (!MessageDigest.isEqual(expectedFingerprint, received)) {
                        throw new CertificateException("中継ホストの指紋が一致しません");
                    }
                    peerHashOut.set(received);
                } catch (CertificateException error) {
                    throw error;
                } catch (Exception error) {
                    throw new CertificateException("中継ホスト証明書の検証に失敗しました", error);
                }
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] { trust }, null);
        return context;
    }
}
