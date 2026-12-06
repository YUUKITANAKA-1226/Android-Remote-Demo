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
import java.util.Locale;
import java.util.function.Consumer;

final class HostDiscovery {
    private static final int PORT = 47991;
    private static final byte[] PROBE = "PFR-DISCOVER1".getBytes(StandardCharsets.US_ASCII);

    record FoundHost(String name, String address, int port, String fingerprintId) { }

    static void scanAsync(Consumer<List<FoundHost>> callback) {
        new Thread(() -> callback.accept(scan()), "PocketFit discover").start();
    }

    private static List<FoundHost> scan() {
        var found = new LinkedHashMap<String, FoundHost>();
        try (var socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(250);
            var targets = broadcastTargets();
            for (InetAddress target : targets) {
                try { socket.send(new DatagramPacket(PROBE, PROBE.length, target, PORT)); }
                catch (IOException ignored) { }
            }
            long deadline = SystemClock.elapsedRealtime() + 850;
            byte[] buffer = new byte[512];
            while (SystemClock.elapsedRealtime() < deadline) {
                var packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException ignored) {
                    continue;
                }
                FoundHost host = parse(new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8));
                if (host != null) found.putIfAbsent(host.address() + "|" + host.fingerprintId(), host);
            }
        } catch (IOException ignored) {
        }
        var result = new ArrayList<>(found.values());
        result.sort(Comparator.comparing(FoundHost::name, String.CASE_INSENSITIVE_ORDER).thenComparing(FoundHost::address));
        return result;
    }

    private static List<InetAddress> broadcastTargets() {
        var targets = new LinkedHashSet<InetAddress>();
        try { targets.add(InetAddress.getByName("255.255.255.255")); }
        catch (IOException ignored) { }
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback()) continue;
                for (InterfaceAddress item : nic.getInterfaceAddresses()) {
                    InetAddress broadcast = item.getBroadcast();
                    if (broadcast instanceof Inet4Address) targets.add(broadcast);
                }
            }
        } catch (IOException ignored) { }
        return new ArrayList<>(targets);
    }

    private static FoundHost parse(String payload) {
        String[] fields = payload.split("\n");
        if (fields.length != 5 || !fields[0].equals("PFR-HOST1")) return null;
        String name = fields[1].replaceAll("[\\p{Cntrl}]", "").trim();
        String address = fields[2].trim();
        String sha = fields[4].replaceAll("[\\s:]", "").toLowerCase(Locale.ROOT);
        int port;
        try { port = Integer.parseInt(fields[3].trim()); }
        catch (NumberFormatException ignored) { return null; }
        if (name.isEmpty() || !validIp(address) || port != 47990 || !sha.matches("[0-9a-f]{64}")) return null;
        return new FoundHost(name, address, port, sha);
    }

    private static boolean validIp(String value) {
        if (!value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : value.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }
}
