using System.Collections.Concurrent;

namespace PocketFit.Tray;

internal static class TrayHelpers
{
    public static string AppVersion { get; } = FormatVersion();

    private static string FormatVersion()
    {
        var v = typeof(TrayHelpers).Assembly.GetName().Version;
        return v == null ? "0.0.0" : $"{v.Major}.{v.Minor}.{Math.Max(0, v.Build)}";
    }
}

internal static class TrayIpcCli
{
    public const string Approve = "approve";
    public const string ForgetDevice = "forget-device";
    public const string SetupFfmpeg = "setup-ffmpeg";
    public const string SetupViiper = "setup-viiper";
    public const string NewPin = "new-pin";
    public const string Start = "start";
    public const string UpdateSettings = "update-settings";
    // インターネットモード（設計書 3.2/3.3）。
    public const string SetRemoteAllowed = "set-remote-allowed";
    public const string SetRemotePin = "set-remote-pin";
    public const string UnlockRemote = "unlock-remote";
}

internal sealed class LogRingBuffer(int capacity = 120)
{
    private readonly ConcurrentQueue<string> entries = new();

    public string Append(string message)
    {
        string line = $"{DateTime.Now:HH:mm:ss}  {message}";
        entries.Enqueue(line);
        while (entries.Count > capacity) entries.TryDequeue(out _);
        return line;
    }

    public string? LastOrDefault() => entries.LastOrDefault();
    public string[] Snapshot() => entries.ToArray();
    public IEnumerable<string> Entries => entries;
}
