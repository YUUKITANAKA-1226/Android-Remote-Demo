using System.Diagnostics;

namespace PocketFit.Hosting;

public static class FirewallSetup
{
    public const string StreamingRuleName = "Pocket Fit Remote - Streaming (Private LAN)";
    public const string DiscoveryRuleName = "Pocket Fit Remote - Discovery (Private LAN)";
    public const string MediaUdpRuleName = "Pocket Fit Remote - Media UDP (Private LAN)";

    private static readonly (string Name, string Protocol, int Port)[] Rules =
    [
        (StreamingRuleName, "TCP", HostNetwork.StreamingPort),
        (DiscoveryRuleName, "UDP", 47991),
        (MediaUdpRuleName, "UDP", UdpMediaSession.Port)
    ];

    public static void EnsurePrivateLanRules(string executablePath, Action<string> log)
    {
        string fullExe = Path.GetFullPath(executablePath);
        RemoveRules(log);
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

    public static void RemoveRules(Action<string> log)
    {
        foreach (var (name, _, _) in Rules)
        {
            RunNetsh(["advfirewall", "firewall", "delete", "rule", $"name={name}"], throwOnError: false, log);
        }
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
