package io.pocketfit.remote;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

final class WakeOnLan {
    static final int[] PORTS = { 9, 7 };
    static final int DEFAULT_BURST_COUNT = 3;
    static final long DEFAULT_BURST_INTERVAL_MS = 200;
    private static final int MAGIC_PACKET_LENGTH = 6 + 16 * 6;

    private WakeOnLan() { }

    static String normalizeMac(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replace(":", "").replace("-", "").replace(".", "");
        if (cleaned.length() != 12) return "";
        byte[] bytes = parseHexBytes(cleaned);
        if (bytes == null) return "";
        boolean allZero = true, allFf = true;
        for (byte b : bytes) {
            int u = b & 0xff;
            if (u != 0) allZero = false;
            if (u != 0xff) allFf = false;
        }
        // Reject zero, broadcast, and multicast MAC addresses.
        if (allZero || allFf || (bytes[0] & 0x01) != 0) return "";
        String upper = cleaned.toUpperCase(Locale.ROOT);
        var sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(upper, i, i + 2);
        }
        return sb.toString();
    }

    static byte[] buildMagicPacket(String mac) {
        String normalized = normalizeMac(mac);
        if (normalized.isEmpty()) throw new IllegalArgumentException("Invalid MAC address");
        byte[] macBytes = parseHexBytes(normalized.replace(":", ""));
        if (macBytes == null || macBytes.length != 6) throw new IllegalArgumentException("Invalid MAC address");
        byte[] packet = new byte[MAGIC_PACKET_LENGTH];
        for (int i = 0; i < 6; i++) packet[i] = (byte) 0xff;
        for (int i = 0; i < 16; i++) {
            System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6);
        }
        return packet;
    }

    static int sendBurst(String mac, int rounds, long intervalMs) throws IOException {
        byte[] payload = buildMagicPacket(mac);
        List<InetAddress> targets = broadcastTargets();
        if (targets.isEmpty()) throw new IOException("ローカルネットワークが見つかりません");
        int count = Math.max(1, rounds);
        int sent = 0;
        IOException lastError = null;
        try (var socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            for (int r = 0; r < count; r++) {
                if (r > 0 && intervalMs > 0) {
                    try {
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                for (InetAddress target : targets) {
                    for (int port : PORTS) {
                        try {
                            socket.send(new DatagramPacket(payload, payload.length, target, port));
                            sent++;
                        } catch (IOException ex) {
                            lastError = ex;
                        }
                    }
                }
            }
        }
        if (sent == 0) {
            throw lastError != null ? lastError : new IOException("マジックパケットを送信できませんでした");
        }
        return sent;
    }

    static List<InetAddress> broadcastTargets() {
        var targets = new LinkedHashSet<InetAddress>();
        try {
            var nics = NetworkInterface.getNetworkInterfaces();
            if (nics != null) {
                for (NetworkInterface nic : Collections.list(nics)) {
                    if (!nic.isUp() || nic.isLoopback()) continue;
                    for (InterfaceAddress item : nic.getInterfaceAddresses()) {
                        InetAddress broadcast = item.getBroadcast();
                        if (broadcast instanceof Inet4Address) targets.add(broadcast);
                    }
                }
            }
        } catch (IOException ignored) { }
        try { targets.add(InetAddress.getByName("255.255.255.255")); }
        catch (IOException ignored) { }
        return new ArrayList<>(targets);
    }

    private static byte[] parseHexBytes(String hex) {
        if (hex.length() % 2 != 0) return null;
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
