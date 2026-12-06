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

    private HostDiscovery(UdpClient udp, VideoListener video, bool matchSubnet, Action<string> log)
    {
        this.udp = udp;
        this.video = video;
        this.matchSubnet = matchSubnet;
        this.log = log;
    }

    public static HostDiscovery? TryStart(VideoListener video, bool matchSubnet, Action<string> log)
    {
        UdpClient? client = null;
        try
        {
            client = new UdpClient(new IPEndPoint(IPAddress.Any, Port)) { EnableBroadcast = true };
            log($"LAN discovery listening on UDP {Port}");
            return new HostDiscovery(client, video, matchSubnet, log);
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
                if (!received.Buffer.AsSpan().SequenceEqual("PFR-DISCOVER1"u8)) continue;
                IPAddress replyAddress = matchSubnet ? FindMatchingLocalAddress(received.RemoteEndPoint.Address) ?? video.Address : video.Address;
                byte[] response = Encoding.UTF8.GetBytes($"PFR-HOST1\n{machine}\n{replyAddress}\n{video.Port}\n{video.Fingerprint}");
                try { await udp.SendAsync(response, received.RemoteEndPoint, stop); }
                catch (SocketException) { }
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (ObjectDisposedException) { }
        catch (SocketException error) { log($"LAN discovery stopped: {error.Message}"); }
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
