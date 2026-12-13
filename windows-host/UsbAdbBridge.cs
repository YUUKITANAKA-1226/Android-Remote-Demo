using System.Diagnostics;

namespace PocketFit.Hosting;

public sealed class UsbAdbBridge : IDisposable
{
    private readonly string? adbPath;
    private readonly int port;
    private readonly Action<string> log;
    private readonly HashSet<string> reversedSerials = new(StringComparer.Ordinal);
    private volatile int connectedCount;

    public int ConnectedCount => connectedCount;
    public bool Available => adbPath != null;

    public UsbAdbBridge(int port, Action<string> log)
    {
        this.port = port;
        this.log = log;
        adbPath = FindAdb();
    }

    public static string? FindAdb()
    {
        string localAppData = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
        string[] candidates =
        [
            Path.Combine(AppContext.BaseDirectory, "adb.exe"),
            Path.Combine(HostNetwork.DataDirectory, "platform-tools", "adb.exe"),
            Path.Combine(localAppData, "Android", "Sdk", "platform-tools", "adb.exe"),
            Path.Combine(Environment.GetEnvironmentVariable("ANDROID_HOME") ?? "", "platform-tools", "adb.exe"),
            Path.Combine(Environment.GetEnvironmentVariable("ANDROID_SDK_ROOT") ?? "", "platform-tools", "adb.exe")
        ];
        foreach (string candidate in candidates)
        {
            if (Path.IsPathFullyQualified(candidate) && File.Exists(candidate)) return candidate;
        }
        return HostStorage.FindExecutableInPath("adb.exe");
    }

    public async Task RunAsync(CancellationToken stop)
    {
        if (adbPath == null) return;
        log($"USB ADB bridge ready ({Path.GetFileName(adbPath)})");
        try
        {
            while (!stop.IsCancellationRequested)
            {
                await PollOnceAsync(stop);
                await Task.Delay(TimeSpan.FromMilliseconds(2500), stop);
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        finally
        {
            connectedCount = 0;
            reversedSerials.Clear();
        }
    }

    // A device can be listed twice. Wireless ADB shares the device's reverse table
    // and would silently replace the USB transport for the same listening port.
    internal static bool IsUsbCandidate(string serial) =>
        serial.Length > 0 && !serial.Contains(':') &&
        !serial.StartsWith("emulator-", StringComparison.OrdinalIgnoreCase) &&
        !serial.Contains("._adb", StringComparison.OrdinalIgnoreCase);

    internal static bool HasReverseTunnel(string output, string spec)
    {
        foreach (string rawLine in output.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
        {
            string[] parts = rawLine.Trim().Split(['\t', ' '], StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 3 && !parts[0].StartsWith("host-", StringComparison.OrdinalIgnoreCase)
                && parts[1] == spec && parts[2] == spec) return true;
        }
        return false;
    }

    private async Task PollOnceAsync(CancellationToken stop)
    {
        var output = await RunAdbAsync(["devices"], TimeSpan.FromSeconds(3), stop);
        if (output == null)
        {
            reversedSerials.Clear();
            connectedCount = 0;
            return;
        }

        var online = new HashSet<string>(StringComparer.Ordinal);
        foreach (string rawLine in output.Split(['\r', '\n'], StringSplitOptions.RemoveEmptyEntries))
        {
            string line = rawLine.Trim();
            if (line.Length == 0 || line.StartsWith("List of devices", StringComparison.OrdinalIgnoreCase) || line.StartsWith('*')) continue;
            string[] parts = line.Split(['\t', ' '], StringSplitOptions.RemoveEmptyEntries);
            if (parts.Length >= 2 && parts[1] == "device" && IsUsbCandidate(parts[0])) online.Add(parts[0]);
        }

        // Remove disconnected serials so replugging automatically re-applies adb reverse.
        reversedSerials.RemoveWhere(serial => !online.Contains(serial));

        string spec = $"tcp:{port}";
        var active = new HashSet<string>(StringComparer.Ordinal);

        foreach (string serial in online)
        {
            if (reversedSerials.Contains(serial))
            {
                var listOutput = await RunAdbAsync(["-s", serial, "reverse", "--list"], TimeSpan.FromSeconds(3), stop);
                if (listOutput != null && HasReverseTunnel(listOutput, spec))
                {
                    active.Add(serial);
                    continue;
                }
                reversedSerials.Remove(serial);
            }

            var res = await RunAdbAsync(["-s", serial, "reverse", spec, spec], TimeSpan.FromSeconds(3), stop);
            if (res != null)
            {
                reversedSerials.Add(serial);
                active.Add(serial);
                log($"USB ADB tunnel active: {serial} ({spec})");
            }
        }

        reversedSerials.IntersectWith(active);
        connectedCount = active.Count;
    }

    private async Task<string?> RunAdbAsync(string[] args, TimeSpan timeout, CancellationToken stop)
    {
        if (adbPath == null) return null;
        var info = new ProcessStartInfo(adbPath)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        foreach (string arg in args) info.ArgumentList.Add(arg);

        try
        {
            using var process = Process.Start(info);
            if (process == null) return null;
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(stop);
            cts.CancelAfter(timeout);
            var stdoutTask = process.StandardOutput.ReadToEndAsync(cts.Token);
            var stderrTask = process.StandardError.ReadToEndAsync(cts.Token);
            await process.WaitForExitAsync(cts.Token);
            string stdout = await stdoutTask;
            _ = await stderrTask;
            return process.ExitCode == 0 ? stdout : null;
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { throw; }
        catch (Exception ex) when (ex is IOException or InvalidOperationException or OperationCanceledException or System.ComponentModel.Win32Exception)
        {
            return null;
        }
    }

    public void Dispose()
    {
        connectedCount = 0;
    }
}
