using Microsoft.Win32;
using PocketFit.Hosting;
using System.Text.Json;

namespace PocketFit.Tray;

internal sealed record TraySettings(bool Bluetooth, bool Video, string? Address, string Ffmpeg, string Encoder,
    string? MonitorId = null, bool MutePcSpeaker = false, bool Auto1080pSingleMonitor = false, ServiceSettings? Tuning = null)
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunName = "PocketFitRemote";
    private const string HotspotKey = @"Software\PocketFitRemote";
    private static string SettingsPath => Path.Combine(HostNetwork.DataDirectory, "tray.json");

    public static TraySettings Load(Action<string> log)
    {
        try
        {
            if (File.Exists(SettingsPath) && JsonSerializer.Deserialize<TraySettings>(File.ReadAllText(SettingsPath)) is { } settings)
                return settings;
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or JsonException)
        {
            log($"設定を読み込めませんでした。{error.Message}");
        }

        string? ffmpeg = FindFfmpeg();
        string defaultEncoder = DxgiDisplay.BestAvailableEncoder();
        bool hasVirtualSink = AudioRouting.FindVirtualSinkName() != null;
        return new TraySettings(true, ffmpeg != null, null, ffmpeg ?? "", defaultEncoder, null, hasVirtualSink);
    }

    public void Save() => HostStorage.WriteJsonAtomic(SettingsPath, this);

    public static bool AutoHotspotEnabled()
    {
        using var key = Registry.CurrentUser.OpenSubKey(HotspotKey);
        return key?.GetValue("AutoHotspot") is 1;
    }

    public static void SetAutoHotspot(bool enabled)
    {
        using var key = Registry.CurrentUser.CreateSubKey(HotspotKey);
        key.SetValue("AutoHotspot", enabled ? 1 : 0, RegistryValueKind.DWord);
    }

    public static bool StartsWithWindows()
    {
        using var key = Registry.CurrentUser.OpenSubKey(RunKey);
        return string.Equals(key?.GetValue(RunName) as string, StartupCommand, StringComparison.OrdinalIgnoreCase);
    }

    public static void SetStartup(bool enabled)
    {
        if (enabled)
        {
            string command = StartupCommand;
            if (command.Length > 260) throw new InvalidOperationException("実行ファイルのパスが長すぎます。短いフォルダーに移して起動してください。");
            using var key = Registry.CurrentUser.CreateSubKey(RunKey);
            key.SetValue(RunName, command, RegistryValueKind.String);
        }
        else
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey, writable: true);
            key?.DeleteValue(RunName, throwOnMissingValue: false);
        }
    }

    private static string StartupCommand => $"\"{Application.ExecutablePath}\" --minimized";

    public static string? FindFfmpeg()
    {
        if (File.Exists(FfmpegSetup.InstalledPath)) return FfmpegSetup.InstalledPath;
        string sibling = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
        if (File.Exists(sibling)) return sibling;
        return HostStorage.FindExecutableInPath("ffmpeg.exe");
    }
}
