using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace PocketFit.Hosting;

internal sealed class HostDiscovery : IDisposable
{
    public const int Port = 47991;
    private readonly UdpClient udp;
    private readonly VideoListener video;
    private readonly bool matchSubnet;
    private readonly Action<string> log;
    private readonly Func<string?>? hotspotSsidProvider;

    private HostDiscovery(UdpClient udp, VideoListener video, bool matchSubnet, Action<string> log, Func<string?>? hotspotSsidProvider)
    {
        this.udp = udp;
        this.video = video;
        this.matchSubnet = matchSubnet;
        this.log = log;
        this.hotspotSsidProvider = hotspotSsidProvider;
    }

    public static HostDiscovery? TryStart(VideoListener video, bool matchSubnet, Action<string> log, Func<string?>? hotspotSsidProvider = null)
    {
        UdpClient? client = null;
        try
        {
            client = new UdpClient(new IPEndPoint(IPAddress.Any, Port)) { EnableBroadcast = true };
            log($"LAN discovery listening on UDP {Port}");
            return new HostDiscovery(client, video, matchSubnet, log, hotspotSsidProvider);
        }
        catch (SocketException error)
        {
            client?.Dispose();
            log($"LAN discovery unavailable (UDP {Port}): {error.Message}");
            return null;
        }
    }

    public async Task RunAsync(CancellationToken stop)
    {
        string machine = new string(Environment.MachineName.Where(c => !char.IsControl(c)).ToArray()).Trim();
        if (machine.Length == 0) machine = "Windows PC";
        if (machine.Length > 48) machine = machine[..48];

        try
        {
            while (!stop.IsCancellationRequested)
            {
                var received = await udp.ReceiveAsync(stop);
                if (!HostNetwork.IsLocal(received.RemoteEndPoint.Address)) continue;
                bool v2 = received.Buffer.AsSpan().SequenceEqual("PFR-DISCOVER2"u8);
                bool v1 = !v2 && received.Buffer.AsSpan().SequenceEqual("PFR-DISCOVER1"u8);
                if (!v1 && !v2) continue;

                IPAddress replyAddress = matchSubnet ? FindMatchingLocalAddress(received.RemoteEndPoint.Address) ?? video.Address : video.Address;
                string payload;
                if (v2)
                {
                    payload = $"PFR-HOST2\n{machine}\n{replyAddress}\n{video.Port}\n{video.Fingerprint}\n{FormatHotspotStatus(received.RemoteEndPoint.Address)}";
                    string monitors = DxgiDisplay.FormatMonitorList(DxgiDisplay.EnumerateMonitors(), maxUtf8Bytes: 200);
                    if (monitors.Length > 0) payload += $"\nmonitors={monitors}";
                }
                else
                {
                    payload = $"PFR-HOST1\n{machine}\n{replyAddress}\n{video.Port}\n{video.Fingerprint}";
                }
                byte[] response = Encoding.UTF8.GetBytes(payload);
                try { await udp.SendAsync(response, received.RemoteEndPoint, stop); }
                catch (SocketException) { }
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (ObjectDisposedException) { }
        catch (SocketException error) { log($"LAN discovery stopped: {error.Message}"); }
    }

    private string FormatHotspotStatus(IPAddress remoteAddress)
    {
        var hotspot = FirewallSetup.FindActiveMobileHotspot();
        if (hotspot == null) return "off";
        // If host is explicitly bound to a non-hotspot IP, do not advertise hotspot streaming.
        if (!matchSubnet && !string.Equals(video.Address.ToString(), hotspot.LocalIp, StringComparison.Ordinal))
            return "off";

        string rawSsid = hotspotSsidProvider?.Invoke() ?? "";
        string ssid = new string(rawSsid.Where(c => !char.IsControl(c)).ToArray()).Trim();
        if (ssid.Length > 64) ssid = ssid[..64];

        if (UdpMediaSession.IsInSubnet(remoteAddress, hotspot.SubnetCidr))
            return $"self:{ssid}";
        return $"on:{hotspot.LocalIp}:{ssid}";
    }

    private static IPAddress? FindMatchingLocalAddress(IPAddress remote)
    {
        if (remote.AddressFamily != AddressFamily.InterNetwork) return null;
        byte[] remoteBytes = remote.GetAddressBytes();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up) continue;
            foreach (var unicast in nic.GetIPProperties().UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork || !HostNetwork.IsLocal(unicast.Address)) continue;
                if (unicast.IPv4Mask == null) continue;
                byte[] localBytes = unicast.Address.GetAddressBytes();
                byte[] maskBytes = unicast.IPv4Mask.GetAddressBytes();
                bool match = true;
                for (int i = 0; i < 4; i++)
                {
                    if ((localBytes[i] & maskBytes[i]) != (remoteBytes[i] & maskBytes[i])) { match = false; break; }
                }
                if (match) return unicast.Address;
            }
        }
        return null;
    }

    public void Dispose() => udp.Dispose();
}
