using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace PocketFit.Hosting;

internal static class WakeOnLanSender
{
    public static readonly int[] Ports = [9, 7];
    public const int DefaultBurstCount = 3;
    public const int DefaultBurstIntervalMs = 200;
    private const int MagicPacketLength = 6 + 16 * 6;

    public static string NormalizeMac(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "";
        string cleaned = raw.Trim().Replace(":", "").Replace("-", "").Replace(".", "");
        if (cleaned.Length != 12) return "";
        byte[] bytes = new byte[6];
        for (int i = 0; i < 6; i++)
        {
            if (!byte.TryParse(cleaned.AsSpan(i * 2, 2), System.Globalization.NumberStyles.HexNumber,
                System.Globalization.CultureInfo.InvariantCulture, out bytes[i]))
                return "";
        }
        bool allZero = true, allFf = true;
        foreach (byte b in bytes)
        {
            if (b != 0) allZero = false;
            if (b != 0xFF) allFf = false;
        }
        // Reject zero, broadcast, and multicast MAC addresses.
        if (allZero || allFf || (bytes[0] & 0x01) != 0) return "";
        return string.Join(':', bytes.Select(b => b.ToString("X2")));
    }

    public static byte[] BuildMagicPacket(string mac)
    {
        string normalized = NormalizeMac(mac);
        if (normalized.Length == 0) throw new ArgumentException("Invalid MAC address.", nameof(mac));
        byte[] macBytes = Convert.FromHexString(normalized.Replace(":", ""));
        byte[] packet = new byte[MagicPacketLength];
        packet.AsSpan(0, 6).Fill(0xFF);
        for (int i = 0; i < 16; i++)
            macBytes.CopyTo(packet, 6 + i * 6);
        return packet;
    }

    public static List<IPAddress> GetLanBroadcastTargets()
    {
        var targets = new List<IPAddress>();
        var seen = new HashSet<IPAddress>();
        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up ||
                    nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel)
                    continue;
                foreach (var unicast in nic.GetIPProperties().UnicastAddresses)
                {
                    var ip = unicast.Address;
                    if (ip.AddressFamily != AddressFamily.InterNetwork ||
                        IPAddress.IsLoopback(ip) ||
                        HostNetwork.IsTailscale(ip) ||
                        !HostNetwork.IsLocal(ip))
                        continue;
                    if (unicast.IPv4Mask == null) continue;
                    byte[] ipBytes = ip.GetAddressBytes();
                    byte[] maskBytes = unicast.IPv4Mask.GetAddressBytes();
                    if (ipBytes.Length != 4 || maskBytes.Length != 4) continue;
                    byte[] bcastBytes = new byte[4];
                    for (int i = 0; i < 4; i++) bcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                    var bcast = new IPAddress(bcastBytes);
                    if (seen.Add(bcast)) targets.Add(bcast);
                }
            }
        }
        catch (NetworkInformationException) { }
        if (seen.Add(IPAddress.Broadcast)) targets.Add(IPAddress.Broadcast);
        return targets;
    }

    public static async Task<int> SendBurstAsync(string mac, int rounds = DefaultBurstCount,
        int intervalMs = DefaultBurstIntervalMs, CancellationToken token = default)
    {
        byte[] payload = BuildMagicPacket(mac);
        var targets = GetLanBroadcastTargets();
        if (targets.Count == 0) throw new IOException("ローカルネットワークが見つかりませんでした。");

        int count = Math.Max(1, rounds);
        int sent = 0;
        Exception? lastError = null;
        using var udp = new UdpClient();
        udp.EnableBroadcast = true;
        for (int r = 0; r < count; r++)
        {
            if (r > 0 && intervalMs > 0) await Task.Delay(intervalMs, token);
            foreach (var target in targets)
            {
                foreach (int port in Ports)
                {
                    token.ThrowIfCancellationRequested();
                    try
                    {
                        await udp.SendAsync(payload, new IPEndPoint(target, port), token);
                        sent++;
                    }
                    catch (SocketException ex)
                    {
                        lastError = ex;
                    }
                }
            }
        }
        if (sent == 0)
            throw new IOException("マジックパケットを送信できませんでした。", lastError);
        return sent;
    }
}
