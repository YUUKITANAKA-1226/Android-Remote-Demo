namespace PocketFit.Tray;

internal sealed class BinaryUpdateWatcher
{
    private const long CheckIntervalMs = 30_000;
    private readonly (DateTime WriteTimeUtc, long Length)? initialStamp;
    private long nextCheckAt;

    public string? ExecutablePath { get; }

    public BinaryUpdateWatcher(string? executablePath)
    {
        ExecutablePath = executablePath;
        initialStamp = TryReadStamp(executablePath);
        nextCheckAt = Environment.TickCount64 + CheckIntervalMs;
    }

    public bool HasUpdatedBinary(bool force)
    {
        if (string.IsNullOrWhiteSpace(ExecutablePath) || initialStamp is not { } initial) return false;
        long now = Environment.TickCount64;
        if (!force && now < nextCheckAt) return false;
        nextCheckAt = now + CheckIntervalMs;

        var current = TryReadStamp(ExecutablePath);
        if (current is not { } updated) return false;
        if (updated.WriteTimeUtc == initial.WriteTimeUtc && updated.Length == initial.Length) return false;
        if (!force && DateTime.UtcNow - updated.WriteTimeUtc < TimeSpan.FromSeconds(2)) return false;
        return true;
    }

    private static (DateTime WriteTimeUtc, long Length)? TryReadStamp(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return null;
        try
        {
            var info = new FileInfo(path);
            return info.Exists ? (info.LastWriteTimeUtc, info.Length) : null;
        }
        catch (IOException) { return null; }
        catch (UnauthorizedAccessException) { return null; }
    }
}
