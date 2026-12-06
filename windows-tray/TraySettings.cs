using Microsoft.Win32;
using PocketFit.Hosting;
using System.Text.Json;

namespace PocketFit.Tray;

internal sealed record TraySettings(bool Bluetooth, bool Video, string? Address, string Ffmpeg, string Encoder,
    string? MonitorId = null, bool MutePcSpeaker = false, bool Auto1080pSingleMonitor = false)
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string RunName = "PocketFitRemote";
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

    public void Save()
    {
        Directory.CreateDirectory(HostNetwork.DataDirectory);
        var temporary = SettingsPath + ".tmp";
        File.WriteAllText(temporary, JsonSerializer.Serialize(this));
        File.Move(temporary, SettingsPath, overwrite: true);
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

        foreach (string folder in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            string path = folder.Trim().Trim('"');
            if (!Path.IsPathFullyQualified(path)) continue;
            string executable = Path.Combine(path, "ffmpeg.exe");
            if (File.Exists(executable)) return executable;
        }
        return null;
    }
}
