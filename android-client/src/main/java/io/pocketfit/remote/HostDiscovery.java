package io.pocketfit.remote;

import android.os.SystemClock;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;

final class HostDiscovery {
    private static final int PORT = 47991;
    private static final byte[] PROBE_V1 = "PFR-DISCOVER1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROBE_V2 = "PFR-DISCOVER2".getBytes(StandardCharsets.US_ASCII);

    record FoundHost(String name, String address, int port, String fingerprintId,
                     boolean hotspotActive, boolean onHotspotSelf, String hotspotIp, String hotspotSsid,
                     boolean supportsV2, List<String> monitorNames) { }

    static void scanAsync(Consumer<List<FoundHost>> callback) {
        new Thread(() -> callback.accept(scan()), "PocketFit discover").start();
    }

    static List<FoundHost> scan() {
        var found = new LinkedHashMap<String, FoundHost>();
        try (var socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(200);
            var targets = broadcastTargets();
            sendProbe(socket, targets, PROBE_V2);
            long started = SystemClock.elapsedRealtime();
            long secondRoundAt = started + 220;
            long deadline = started + 900;
            boolean sentSecondRound = false;
            byte[] buffer = new byte[512];
            while (SystemClock.elapsedRealtime() < deadline) {
                long now = SystemClock.elapsedRealtime();
                if (!sentSecondRound && now >= secondRoundAt) {
                    sentSecondRound = true;
                    sendProbe(socket, targets, PROBE_V2);
                    sendProbe(socket, targets, PROBE_V1);
                }
                var packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException ignored) {
                    continue;
                }
                FoundHost host = parse(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                if (host != null) {
                    String key = host.address() + "|" + host.fingerprintId();
                    FoundHost existing = found.get(key);
                    if (existing == null || (!existing.supportsV2() && host.supportsV2())) {
                        found.put(key, host);
                    }
                    // If only a V1 reply arrived, confirm V2 status directly via unicast to avoid broadcast loss.
                    if (!host.supportsV2() && (existing == null || !existing.supportsV2())) {
                        try {
                            socket.send(new DatagramPacket(PROBE_V2, PROBE_V2.length, packet.getAddress(), PORT));
                        } catch (IOException ignored) { }
                    }
                }
            }
        } catch (IOException ignored) {
        }
        var result = new ArrayList<>(found.values());
        result.sort(Comparator.comparing(FoundHost::name, String.CASE_INSENSITIVE_ORDER).thenComparing(FoundHost::address));
        return result;
    }

    private static void sendProbe(DatagramSocket socket, List<InetAddress> targets, byte[] probe) {
        for (InetAddress target : targets) {
            try { socket.send(new DatagramPacket(probe, probe.length, target, PORT)); }
            catch (IOException ignored) { }
        }
    }

    private static List<InetAddress> broadcastTargets() {
        var targets = new LinkedHashSet<InetAddress>();
        try { targets.add(InetAddress.getByName("255.255.255.255")); }
        catch (IOException ignored) { }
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
        return new ArrayList<>(targets);
    }

    private static FoundHost parse(String payload) {
        String[] fields = payload.split("\n", -1);
        boolean v2 = fields.length >= 6 && fields[0].equals("PFR-HOST2");
        boolean v1 = !v2 && fields.length == 5 && fields[0].equals("PFR-HOST1");
        if (!v1 && !v2) return null;
        String name = fields[1].replaceAll("[\\p{Cntrl}]", "").trim();
        String address = fields[2].trim();
        String sha = Wire.normalizeFingerprint(fields[4]);
        int port;
        try { port = Integer.parseInt(fields[3].trim()); }
        catch (NumberFormatException ignored) { return null; }
        if (name.isEmpty() || !Wire.validIp(address) || port != Wire.STREAM_PORT || !sha.matches("[0-9a-f]{64}")) return null;

        boolean hotspotActive = false;
        boolean onHotspotSelf = false;
        String hotspotIp = "";
        String hotspotSsid = "";
        List<String> monitorNames = Collections.emptyList();
        if (v2) {
            String hs = fields[5].trim();
            if (hs.startsWith("self:")) {
                hotspotActive = true;
                onHotspotSelf = true;
                hotspotIp = address;
                hotspotSsid = hs.substring("self:".length()).replaceAll("[\\p{Cntrl}]", "").trim();
            } else if (hs.startsWith("on:")) {
                String rest = hs.substring("on:".length());
                int colon = rest.indexOf(':');
                String candidateIp = colon >= 0 ? rest.substring(0, colon).trim() : rest.trim();
                String candidateSsid = colon >= 0 ? rest.substring(colon + 1).replaceAll("[\\p{Cntrl}]", "").trim() : "";
                if (Wire.validIp(candidateIp)) {
                    hotspotActive = true;
                    hotspotIp = candidateIp;
                    hotspotSsid = candidateSsid;
                }
            }
            for (int i = 6; i < fields.length; i++) {
                if (fields[i].startsWith("monitors=")) {
                    monitorNames = MediaOffer.parseMonitorList(fields[i].substring("monitors=".length()));
                }
            }
        }
        return new FoundHost(name, address, port, sha, hotspotActive, onHotspotSelf, hotspotIp, hotspotSsid, v2, monitorNames);
    }
}
