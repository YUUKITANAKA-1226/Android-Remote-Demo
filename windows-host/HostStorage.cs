using System.Security.AccessControl;
using System.Security.Principal;
using System.Text.Json;

namespace PocketFit.Hosting;

public static class HostStorage
{
    public const string ServiceName = "PocketFitRemoteService";
    public const string ServiceDisplayName = "Pocket Fit Remote Service";
    public const string ServiceDescription = "Pocket Fit Remote host service enabling UAC and lock screen streaming/input over local networks only.";

    public static string UserDataDirectory => HostNetwork.DataDirectory;

    public static string MachineDataDirectory =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "PocketFitRemote");

    public static string MachineToolsDirectory => Path.Combine(MachineDataDirectory, "tools");
    public static string MachineFfmpegPath => Path.Combine(MachineToolsDirectory, "ffmpeg", "ffmpeg.exe");
    public static string MachineViiperPath => Path.Combine(MachineToolsDirectory, "viiper", "viiper.exe");
    public static string MachineSettingsPath => Path.Combine(MachineDataDirectory, "service-settings.json");
    public static string MachineCertificatePath => Path.Combine(MachineDataDirectory, "host.pfx");

    public static bool IsRunningAsSystem() => WindowsInput.IsRunningAsSystem();
    public static string? GetInputDesktopName() => WindowsInput.GetInputDesktopName();
    public static bool IsDefaultDesktop() => WindowsInput.IsDefaultDesktop();

    public static bool IsTrustedSystemBinary(string? path)
    {
        if (string.IsNullOrWhiteSpace(path) || !Path.IsPathFullyQualified(path)) return false;
        string full;
        try { full = Path.GetFullPath(path); }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException) { return false; }

        if (!File.Exists(full)) return false;
        try
        {
            if ((File.GetAttributes(full) & FileAttributes.ReparsePoint) != 0) return false;
        }
        catch (IOException) { return false; }

        if (IsUnderDirectory(full, MachineToolsDirectory)) return true;

        string programFiles = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles);
        if (!string.IsNullOrEmpty(programFiles) && IsUnderDirectory(full, programFiles)) return true;

        string programFilesX86 = Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86);
        if (!string.IsNullOrEmpty(programFilesX86) && IsUnderDirectory(full, programFilesX86)) return true;

        return false;
    }

    public static string? FindTrustedFfmpeg()
    {
        if (IsTrustedSystemBinary(MachineFfmpegPath)) return MachineFfmpegPath;
        string sibling = Path.Combine(AppContext.BaseDirectory, "ffmpeg.exe");
        if (IsTrustedSystemBinary(sibling)) return sibling;
        return null;
    }

    public static string? FindTrustedViiper()
    {
        if (IsTrustedSystemBinary(MachineViiperPath)) return MachineViiperPath;
        string sibling = Path.Combine(AppContext.BaseDirectory, "viiper.exe");
        if (IsTrustedSystemBinary(sibling)) return sibling;
        return null;
    }

    public static void EnsureMachineDirectoriesAndAcl()
    {
        Directory.CreateDirectory(MachineDataDirectory);
        Directory.CreateDirectory(MachineToolsDirectory);
        Directory.CreateDirectory(Path.GetDirectoryName(MachineFfmpegPath)!);
        Directory.CreateDirectory(Path.GetDirectoryName(MachineViiperPath)!);

        ApplyRestrictedDirectoryAcl(MachineDataDirectory, allowUsersReadExecute: false);
        ApplyRestrictedDirectoryAcl(MachineToolsDirectory, allowUsersReadExecute: true);
    }

    public static void ApplyAdminOnlyFileAcl(string filePath)
    {
        if (!File.Exists(filePath)) return;
        var info = new FileInfo(filePath);
        var security = new FileSecurity();
        security.SetAccessRuleProtection(isProtected: true, preserveInheritance: false);
        security.AddAccessRule(new FileSystemAccessRule(
            new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
            FileSystemRights.FullControl, AccessControlType.Allow));
        security.AddAccessRule(new FileSystemAccessRule(
            new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
            FileSystemRights.FullControl, AccessControlType.Allow));
        info.SetAccessControl(security);
    }

    public static void WriteJsonAtomic<T>(string path, T value, JsonSerializerOptions? options = null, bool adminOnlyAcl = false)
    {
        string? dir = Path.GetDirectoryName(path);
        if (!string.IsNullOrEmpty(dir)) Directory.CreateDirectory(dir);
        string temporary = path + ".tmp";
        File.WriteAllText(temporary, JsonSerializer.Serialize(value, options));
        File.Move(temporary, path, overwrite: true);
        if (adminOnlyAcl) ApplyAdminOnlyFileAcl(path);
    }

    public static string? FindExecutableInPath(string executableName)
    {
        foreach (string folder in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            string trimmed = folder.Trim().Trim('"');
            if (!Path.IsPathFullyQualified(trimmed)) continue;
            string candidate = Path.Combine(trimmed, executableName);
            if (File.Exists(candidate)) return candidate;
        }
        return null;
    }

    public static void MigrateFromUserData(string? userDataDirectory, Action<string> log)
    {
        EnsureMachineDirectoriesAndAcl();
        if (string.IsNullOrWhiteSpace(userDataDirectory) || !Directory.Exists(userDataDirectory)) return;

        CopyIfMissing(Path.Combine(userDataDirectory, "host.pfx"), MachineCertificatePath, adminOnlyFile: true, log);
        CopyIfMissing(Path.Combine(userDataDirectory, "trusted-devices.json"), Path.Combine(MachineDataDirectory, "trusted-devices.json"), adminOnlyFile: true, log);
        string trayJsonPath = Path.Combine(userDataDirectory, "tray.json");
        CopyIfMissing(trayJsonPath, MachineSettingsPath, adminOnlyFile: true, log);
        CopyIfMissing(Path.Combine(userDataDirectory, "FFmpeg", "ffmpeg.exe"), MachineFfmpegPath, adminOnlyFile: false, log);
        if (!File.Exists(MachineFfmpegPath) && TryReadConfiguredFfmpegPath(trayJsonPath) is { } configuredFfmpeg)
            CopyIfMissing(configuredFfmpeg, MachineFfmpegPath, adminOnlyFile: false, log);
        CopyIfMissing(Path.Combine(userDataDirectory, "VIIPER", "viiper.exe"), MachineViiperPath, adminOnlyFile: false, log);

        EnsureMachineDirectoriesAndAcl();
    }

    private static string? TryReadConfiguredFfmpegPath(string trayJsonPath)
    {
        try
        {
            if (!File.Exists(trayJsonPath)) return null;
            using var doc = JsonDocument.Parse(File.ReadAllText(trayJsonPath));
            if (doc.RootElement.TryGetProperty("Ffmpeg", out var prop) && prop.GetString() is { Length: > 0 } raw)
            {
                string trimmed = raw.Trim().Trim('"');
                if (Path.IsPathFullyQualified(trimmed) &&
                    string.Equals(Path.GetFileName(trimmed), "ffmpeg.exe", StringComparison.OrdinalIgnoreCase) &&
                    File.Exists(trimmed))
                {
                    return trimmed;
                }
            }
        }
        catch { }
        return null;
    }

    private static void CopyIfMissing(string source, string destination, bool adminOnlyFile, Action<string> log)
    {
        try
        {
            if (!File.Exists(source) || File.Exists(destination)) return;
            if ((File.GetAttributes(source) & FileAttributes.ReparsePoint) != 0) return;
            Directory.CreateDirectory(Path.GetDirectoryName(destination)!);
            File.Copy(source, destination, overwrite: false);
            if (adminOnlyFile) ApplyAdminOnlyFileAcl(destination);
            log($"Migrated {Path.GetFileName(destination)} to machine storage.");
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            log($"Migration skipped for {Path.GetFileName(destination)}: {ex.Message}");
        }
    }

    private static void ApplyRestrictedDirectoryAcl(string directory, bool allowUsersReadExecute)
    {
        var info = new DirectoryInfo(directory);
        var security = new DirectorySecurity();
        security.SetAccessRuleProtection(isProtected: true, preserveInheritance: false);
        const InheritanceFlags inherit = InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit;
        security.AddAccessRule(new FileSystemAccessRule(
            new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
            FileSystemRights.FullControl, inherit, PropagationFlags.None, AccessControlType.Allow));
        security.AddAccessRule(new FileSystemAccessRule(
            new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null),
            FileSystemRights.FullControl, inherit, PropagationFlags.None, AccessControlType.Allow));
        if (allowUsersReadExecute)
        {
            security.AddAccessRule(new FileSystemAccessRule(
                new SecurityIdentifier(WellKnownSidType.BuiltinUsersSid, null),
                FileSystemRights.ReadAndExecute, inherit, PropagationFlags.None, AccessControlType.Allow));
        }
        info.SetAccessControl(security);
    }

    private static bool IsUnderDirectory(string candidatePath, string rootDirectory)
    {
        string root = Path.GetFullPath(rootDirectory).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar)
            + Path.DirectorySeparatorChar;
        return candidatePath.StartsWith(root, StringComparison.OrdinalIgnoreCase);
    }
}
