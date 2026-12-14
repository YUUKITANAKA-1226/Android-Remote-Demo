using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Microsoft.Win32;

namespace PocketFit.Hosting;

public sealed record HotspotNetwork(string InterfaceName, string LocalIp, string SubnetCidr, string BroadcastIp);

public static class FirewallSetup
{
    public const string StreamingRuleName = "Pocket Fit Remote - Streaming (Private LAN)";
    public const string DiscoveryRuleName = "Pocket Fit Remote - Discovery (Private LAN)";
    public const string MediaUdpRuleName = "Pocket Fit Remote - Media UDP (Private LAN)";

    public const string HotspotStreamingRuleName = "Pocket Fit Remote - Streaming (Mobile Hotspot)";
    public const string HotspotDiscoveryRuleName = "Pocket Fit Remote - Discovery (Mobile Hotspot)";
    public const string HotspotMediaUdpRuleName = "Pocket Fit Remote - Media UDP (Mobile Hotspot)";

    public const string TailscaleStreamingRuleName = "Pocket Fit Remote - Streaming (Tailscale)";
    public const string TailscaleMediaUdpRuleName = "Pocket Fit Remote - Media UDP (Tailscale)";

    private static readonly (string Name, string Protocol, int Port)[] Rules =
    [
        (StreamingRuleName, "TCP", HostNetwork.StreamingPort),
        (DiscoveryRuleName, "UDP", 47991),
        (MediaUdpRuleName, "UDP", UdpMediaSession.Port)
    ];

    private static readonly (string Name, string Protocol, int Port, bool IncludeBroadcast)[] HotspotRules =
    [
        (HotspotStreamingRuleName, "TCP", HostNetwork.StreamingPort, false),
        (HotspotDiscoveryRuleName, "UDP", 47991, true),
        (HotspotMediaUdpRuleName, "UDP", UdpMediaSession.Port, false)
    ];

    // インターネットモード（設計書 3.）：Tailscale 経路では制御 (47990) とメディア UDP (47992) のみ許可し、
    // LAN 探索 (47991) は開けない。
    private static readonly (string Name, string Protocol, int Port)[] TailscaleRules =
    [
        (TailscaleStreamingRuleName, "TCP", HostNetwork.StreamingPort),
        (TailscaleMediaUdpRuleName, "UDP", UdpMediaSession.Port)
    ];

    public static void EnsurePrivateLanRules(string executablePath, Action<string> log)
    {
        string fullExe = Path.GetFullPath(executablePath);
        RemovePrivateLanRules(log);
        foreach (var (name, protocol, port) in Rules)
        {
            RunNetsh([
                "advfirewall", "firewall", "add", "rule",
                $"name={name}",
                "dir=in", "action=allow", $"protocol={protocol}", $"localport={port}",
                "remoteip=localsubnet", "profile=private",
                $"program={fullExe}", "enable=yes"
            ], throwOnError: true, log);
        }
        log("Windows Firewall rules configured (Private profile + LocalSubnet only).");
    }

    public static HotspotNetwork? FindActiveMobileHotspot()
    {
        var scopeAddresses = ReadIcsScopeAddresses();
        if (scopeAddresses.Count == 0) return null;

        try
        {
            foreach (var iface in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (iface.OperationalStatus != OperationalStatus.Up) continue;
                bool isWirelessOrDirect = iface.NetworkInterfaceType == NetworkInterfaceType.Wireless80211
                    || iface.Description.Contains("Wi-Fi Direct", StringComparison.OrdinalIgnoreCase);
                if (!isWirelessOrDirect) continue;

                IPInterfaceProperties props;
                try { props = iface.GetIPProperties(); }
                catch (NetworkInformationException) { continue; }

                if (props.GatewayAddresses.Count > 0 || props.DhcpServerAddresses.Count > 0) continue;

                foreach (var unicast in props.UnicastAddresses)
                {
                    if (unicast.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    if (!scopeAddresses.Contains(unicast.Address)) continue;
                    if (unicast.IPv4Mask == null) continue;
                    if (!TryComputeSubnet(unicast.Address, unicast.IPv4Mask, out string subnetCidr, out string broadcastIp))
                        continue;

                    return new HotspotNetwork(iface.Name, unicast.Address.ToString(), subnetCidr, broadcastIp);
                }
            }
        }
        catch (NetworkInformationException) { }

        return null;
    }

    internal static bool TryComputeSubnet(IPAddress address, IPAddress mask, out string subnetCidr, out string broadcastIp)
    {
        subnetCidr = "";
        broadcastIp = "";
        byte[] ipBytes = address.GetAddressBytes();
        byte[] maskBytes = mask.GetAddressBytes();
        if (ipBytes.Length != 4 || maskBytes.Length != 4) return false;

        uint ipVal = ((uint)ipBytes[0] << 24) | ((uint)ipBytes[1] << 16) | ((uint)ipBytes[2] << 8) | ipBytes[3];
        uint maskVal = ((uint)maskBytes[0] << 24) | ((uint)maskBytes[1] << 16) | ((uint)maskBytes[2] << 8) | maskBytes[3];

        // Ensure mask is a contiguous prefix of 1s followed by 0s.
        uint inverted = ~maskVal;
        if ((inverted & (inverted + 1)) != 0) return false;

        int prefixLength = System.Numerics.BitOperations.PopCount(maskVal);
        if (prefixLength < 8 || prefixLength > 30) return false;

        uint netVal = ipVal & maskVal;
        uint bcastVal = netVal | inverted;
        var netIp = new IPAddress([(byte)(netVal >> 24), (byte)(netVal >> 16), (byte)(netVal >> 8), (byte)netVal]);
        var bcastIp = new IPAddress([(byte)(bcastVal >> 24), (byte)(bcastVal >> 16), (byte)(bcastVal >> 8), (byte)bcastVal]);
        subnetCidr = $"{netIp}/{prefixLength}";
        broadcastIp = bcastIp.ToString();
        return true;
    }

    private static HashSet<IPAddress> ReadIcsScopeAddresses()
    {
        var result = new HashSet<IPAddress>();
        try
        {
            using var key = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\SharedAccess\Parameters");
            if (key == null) return result;
            foreach (string valueName in new[] { "ScopeAddress", "StandaloneDhcpAddress", "ScopeAddressBackup" })
            {
                if (key.GetValue(valueName) is string text &&
                    IPAddress.TryParse(text.Trim(), out var ip) &&
                    ip.AddressFamily == AddressFamily.InterNetwork &&
                    !IPAddress.IsLoopback(ip) &&
                    !ip.Equals(IPAddress.Any))
                {
                    result.Add(ip);
                }
            }
        }
        catch (Exception ex) when (ex is System.Security.SecurityException or UnauthorizedAccessException or IOException) { }
        return result;
    }

    public static void EnsureHotspotRules(string executablePath, HotspotNetwork hotspot, Action<string> log)
    {
        string fullExe = Path.GetFullPath(executablePath);
        RemoveHotspotRules(log);
        foreach (var (name, protocol, port, includeBroadcast) in HotspotRules)
        {
            string localIp = includeBroadcast
                ? $"{hotspot.LocalIp},{hotspot.BroadcastIp},255.255.255.255"
                : hotspot.LocalIp;
            RunNetsh([
                "advfirewall", "firewall", "add", "rule",
                $"name={name}",
                "dir=in", "action=allow", $"protocol={protocol}", $"localport={port}",
                $"localip={localIp}", $"remoteip={hotspot.SubnetCidr}",
                "interfacetype=wireless", "profile=public",
                $"program={fullExe}", "enable=yes"
            ], throwOnError: true, log);
        }
        log($"Windows Firewall hotspot rules configured ({hotspot.InterfaceName}: {hotspot.LocalIp}, subnet {hotspot.SubnetCidr}, wireless/Public).");
    }

    public static void RemoveHotspotRules(Action<string> log)
    {
        foreach (var (name, _, _, _) in HotspotRules)
        {
            RunNetsh(["advfirewall", "firewall", "delete", "rule", $"name={name}"], throwOnError: false, log);
        }
    }

    public static void EnsureTailscaleRules(string executablePath, IPAddress tailscaleAddress, Action<string> log)
    {
        string fullExe = Path.GetFullPath(executablePath);
        RemoveTailscaleRules(log);
        foreach (var (name, protocol, port) in TailscaleRules)
        {
            RunNetsh([
                "advfirewall", "firewall", "add", "rule",
                $"name={name}",
                "dir=in", "action=allow", $"protocol={protocol}", $"localport={port}",
                $"localip={tailscaleAddress}", "remoteip=100.64.0.0/10",
                $"program={fullExe}", "enable=yes"
            ], throwOnError: true, log);
        }
        log($"Windows Firewall Tailscale rules configured ({tailscaleAddress}, remote 100.64.0.0/10).");
    }

    public static void RemoveTailscaleRules(Action<string> log)
    {
        foreach (var (name, _, _) in TailscaleRules)
        {
            RunNetsh(["advfirewall", "firewall", "delete", "rule", $"name={name}"], throwOnError: false, log);
        }
    }

    private static void RemovePrivateLanRules(Action<string> log)
    {
        foreach (var (name, _, _) in Rules)
        {
            RunNetsh(["advfirewall", "firewall", "delete", "rule", $"name={name}"], throwOnError: false, log);
        }
    }

    public static void RemoveRules(Action<string> log)
    {
        RemovePrivateLanRules(log);
        RemoveHotspotRules(log);
        RemoveTailscaleRules(log);
    }

    private static void RunNetsh(string[] arguments, bool throwOnError, Action<string> log)
    {
        string netsh = Path.Combine(Environment.SystemDirectory, "netsh.exe");
        var info = new ProcessStartInfo(netsh)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        foreach (string arg in arguments) info.ArgumentList.Add(arg);
        using var process = Process.Start(info) ?? throw new IOException("netsh.exe could not be started.");
        string stdout = process.StandardOutput.ReadToEnd();
        string stderr = process.StandardError.ReadToEnd();
        if (!process.WaitForExit(10_000))
        {
            try { process.Kill(); } catch { }
            throw new IOException("netsh.exe timed out while configuring Windows Firewall.");
        }
        if (process.ExitCode != 0 && throwOnError)
        {
            string details = string.IsNullOrWhiteSpace(stderr) ? stdout.Trim() : stderr.Trim();
            log($"Firewall setup failed: {details}");
            throw new IOException($"Windows Firewall rule configuration failed (exit {process.ExitCode}): {details}");
        }
    }
}
