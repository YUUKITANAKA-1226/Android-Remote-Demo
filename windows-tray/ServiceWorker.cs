using System.Collections.Concurrent;
using System.Net;
using System.Text.Json;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed class ServiceWorker
{
    private readonly object gate = new();
    private readonly ConcurrentQueue<string> logs = new();
    private readonly TrustedDevices trustedDevices = new(HostStorage.MachineDataDirectory);
    private readonly bool secureDesktopCapable = HostStorage.IsRunningAsSystem();
    private ServiceSettings settings;
    private HostRuntime? host;
    private Task? runTask;
    private CancellationTokenSource? hostCts;
    private bool stoppingHost;
    private bool installingTool;
    private string? installingLabel;
    private readonly object environmentGate = new();
    private EnvironmentStatus? environmentStatus;

    private sealed record EnvironmentStatus(long RefreshAfter, string? FfmpegPath, bool ViiperReady,
        bool UsbIpInstalled, string ViiperStatus, string? AudioSink, IReadOnlyList<string> Addresses,
        IReadOnlyList<ServiceMonitorInfo> Monitors, IReadOnlyList<string> AvailableEncoders);

    public ServiceWorker()
    {
        HostStorage.EnsureMachineDirectoriesAndAcl();
        settings = LoadSettings();
        RefreshEnvironmentCache(force: true);
    }

    public static int Run(string[] args)
    {
        string? stopEventName = null;
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--stop-event") { stopEventName = args[i + 1]; break; }
        }

        try
        {
            var worker = new ServiceWorker();
            worker.RunAsync(stopEventName).GetAwaiter().GetResult();
            return 0;
        }
        catch (Exception ex)
        {
            try
            {
                Directory.CreateDirectory(HostStorage.MachineDataDirectory);
                File.AppendAllText(Path.Combine(HostStorage.MachineDataDirectory, "worker.log"),
                    $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss}] FATAL: {ex}\r\n");
            }
            catch { }
            return 1;
        }
    }

    private async Task RunAsync(string? stopEventName)
    {
        using var shutdown = new CancellationTokenSource();
        EventWaitHandle? stopEvent = null;
        RegisteredWaitHandle? waitRegistration = null;
        if (!string.IsNullOrWhiteSpace(stopEventName))
        {
            try
            {
                stopEvent = EventWaitHandle.OpenExisting(stopEventName);
                waitRegistration = ThreadPool.RegisterWaitForSingleObject(stopEvent, (_, _) =>
                {
                    try { shutdown.Cancel(); } catch (ObjectDisposedException) { }
                }, null, Timeout.Infinite, executeOnlyOnce: true);
            }
            catch (WaitHandleCannotBeOpenedException) { }
        }

        Log($"Pocket Fit Remote service worker started (SYSTEM={secureDesktopCapable}, desktop={HostStorage.GetInputDesktopName() ?? "unknown"}).");
        var ipc = new ServiceIpcServer(HandleRequestAsync, Log);
        var ipcTask = ipc.RunAsync(shutdown.Token);

        if (settings.AutoStart)
        {
            StartHostInternal();
        }

        try
        {
            await ipcTask;
        }
        finally
        {
            waitRegistration?.Unregister(null);
            stopEvent?.Dispose();
            await StopHostInternalAsync();
        }
    }

    private async Task<ServiceResponse> HandleRequestAsync(ServiceRequest request, CancellationToken shutdown)
    {
        switch (request.Action)
        {
            case "status":
                return new ServiceResponse(true, null, BuildSnapshot());

            case "start":
                if (request.Settings != null) SaveSettings(SanitizeSettings(request.Settings));
                StartHostInternal();
                return new ServiceResponse(true, null, BuildSnapshot());

            case "stop":
                await StopHostInternalAsync();
                return new ServiceResponse(true, null, BuildSnapshot());

            case "disconnect":
                lock (gate) host?.Disconnect();
                return new ServiceResponse(true, null, BuildSnapshot());

            case "new_pin":
                lock (gate) host?.NewPin();
                return new ServiceResponse(true, null, BuildSnapshot());

            case "approve":
                if (!HostStorage.IsDefaultDesktop())
                    return new ServiceResponse(false, "PCがロック中は端末を承認できません。", BuildSnapshot());
                if (request.RequestId is { } approveId)
                    lock (gate) host?.Approve(approveId);
                return new ServiceResponse(true, null, BuildSnapshot());

            case "reject":
                if (request.RequestId is { } rejectId)
                    lock (gate) host?.Reject(rejectId);
                return new ServiceResponse(true, null, BuildSnapshot());

            case "forget_device":
                if (!string.IsNullOrWhiteSpace(request.KeyId))
                {
                    HostRuntime? active;
                    lock (gate) active = host;
                    if (active != null) active.ForgetDevice(request.KeyId);
                    else trustedDevices.Forget(request.KeyId);
                }
                return new ServiceResponse(true, null, BuildSnapshot());

            case "update_settings":
                if (request.Settings == null) return new ServiceResponse(false, "設定が指定されていません。", BuildSnapshot());
                SaveSettings(SanitizeSettings(request.Settings));
                return new ServiceResponse(true, null, BuildSnapshot());

            case "setup_ffmpeg":
                return StartToolInstall("FFmpeg", async token =>
                {
                    Log("FFmpegのWindows用ビルドを取得・検証中です（ProgramData）。");
                    await FfmpegSetup.InstallAsync(HostStorage.MachineFfmpegPath, token);
                    HostStorage.EnsureMachineDirectoriesAndAcl();
                    SaveSettings(settings with { Video = true });
                    RefreshEnvironmentCache(force: true);
                    Log("FFmpeg をサービス領域へセットアップしました。");
                }, shutdown);

            case "setup_viiper":
                return StartToolInstall("VIIPER", async token =>
                {
                    Log("VIIPER (v0.9.0) を取得・検証中です（ProgramData）。");
                    await ViiperSetup.InstallAsync(HostStorage.MachineViiperPath, token);
                    HostStorage.EnsureMachineDirectoriesAndAcl();
                    RefreshEnvironmentCache(force: true);
                    Log("VIIPER をサービス領域へセットアップしました。");
                }, shutdown);

            default:
                return new ServiceResponse(false, $"Unknown action: {request.Action}");
        }
    }

    private ServiceResponse StartToolInstall(string label, Func<CancellationToken, Task> install, CancellationToken shutdown)
    {
        lock (gate)
        {
            if (installingTool)
                return new ServiceResponse(false, $"{installingLabel} のセットアップを実行中です。", BuildSnapshot());
            installingTool = true;
            installingLabel = label;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await install(shutdown);
            }
            catch (Exception ex) when (ex is not OutOfMemoryException)
            {
                Log($"{label} のセットアップに失敗しました: {ex.Message}");
            }
            finally
            {
                lock (gate)
                {
                    installingTool = false;
                    installingLabel = null;
                }
                RefreshEnvironmentCache(force: true);
            }
        });

        return new ServiceResponse(true, null, BuildSnapshot());
    }

    private void StartHostInternal()
    {
        lock (gate)
        {
            if (runTask != null || stoppingHost) return;
            var environment = RefreshEnvironmentCache(force: true);

            IPAddress? configured = !string.IsNullOrWhiteSpace(settings.Address) &&
                IPAddress.TryParse(settings.Address, out var parsed) && HostNetwork.IsLocal(parsed) && !IPAddress.IsLoopback(parsed)
                ? parsed : null;
            IPAddress? address = settings.Video
                ? configured ?? HostNetwork.GetLocalAddresses().FirstOrDefault(ip => !IPAddress.IsLoopback(ip)) ?? IPAddress.Loopback
                : null;

            string? ffmpegPath = environment.FfmpegPath;
            bool videoReady = settings.Video && address != null && ffmpegPath != null;
            if (settings.Video && !videoReady)
            {
                Log(ffmpegPath == null
                    ? "サービス領域に FFmpeg が見つかりません。「セットアップ」から導入してください。"
                    : "映像配信用のローカルIPv4アドレスが見つかりません。");
                if (!settings.Bluetooth) return;
            }
            if (!videoReady && !settings.Bluetooth) return;

            var cts = new CancellationTokenSource();
            var options = new HostOptions(
                Address: videoReady ? address : null,
                Ffmpeg: ffmpegPath ?? "",
                Encoder: settings.Encoder,
                Bluetooth: settings.Bluetooth,
                MonitorId: settings.MonitorId,
                MutePcSpeaker: settings.MutePcSpeaker,
                ListenAllLocal: configured == null,
                DataDirectory: HostStorage.MachineDataDirectory,
                UseMachineKeySet: true,
                EnableUsbAdb: false,
                AllowSecureDesktop: true,
                Auto1080pSingleMonitor: settings.Auto1080pSingleMonitor);

            var runtime = new HostRuntime(options, Log, trustedDevices: trustedDevices);
            host = runtime;
            hostCts = cts;
            runTask = RunHostLoopAsync(runtime, cts);
        }
    }

    private async Task RunHostLoopAsync(HostRuntime runtime, CancellationTokenSource cts)
    {
        try
        {
            await Task.Run(() => runtime.RunAsync(cts.Token));
        }
        catch (OperationCanceledException) when (cts.IsCancellationRequested) { }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException or
                                        System.Net.Sockets.SocketException or System.Security.Cryptography.CryptographicException)
        {
            Log(ex.Message);
        }
        finally
        {
            lock (gate)
            {
                if (ReferenceEquals(host, runtime))
                {
                    host = null;
                    runTask = null;
                    hostCts = null;
                }
            }
            cts.Dispose();
        }
    }

    private async Task StopHostInternalAsync()
    {
        Task? running;
        CancellationTokenSource? cts;
        lock (gate)
        {
            running = runTask;
            cts = hostCts;
            if (running == null || cts == null) return;
            stoppingHost = true;
        }

        try
        {
            await cts.CancelAsync();
            await running;
        }
        finally
        {
            lock (gate) stoppingHost = false;
        }
    }

    private ServiceSnapshot BuildSnapshot()
    {
        var environment = RefreshEnvironmentCache(force: false);
        HostStatus? status;
        bool running, stopping, installing;
        string? installLabel;
        ServiceSettings currentSettings;
        lock (gate)
        {
            status = host?.Status;
            running = runTask != null;
            stopping = stoppingHost;
            installing = installingTool;
            installLabel = installingLabel;
            currentSettings = settings;
        }

        IReadOnlyList<TrustedDevice> devices;
        try { devices = trustedDevices.List(); }
        catch { devices = []; }

        return new ServiceSnapshot(
            Running: running,
            Stopping: stopping,
            SecureDesktopCapable: secureDesktopCapable,
            InstallingTool: installing,
            InstallingLabel: installLabel,
            VideoAddress: status?.Video?.Address.ToString(),
            VideoPort: status?.Video?.Port ?? 0,
            Fingerprint: status?.Video?.Fingerprint,
            Pin: status?.Pin,
            Approval: status?.Approval,
            StreamingClient: status?.StreamingClient,
            BluetoothListening: status?.BluetoothListening == true,
            BluetoothClient: status?.BluetoothClient,
            ActiveDesktop: HostStorage.GetInputDesktopName(),
            FfmpegReady: environment.FfmpegPath != null,
            FfmpegPath: environment.FfmpegPath,
            ViiperReady: environment.ViiperReady,
            UsbIpDriverInstalled: environment.UsbIpInstalled,
            ViiperStatus: environment.ViiperStatus,
            VirtualAudioSinkName: environment.AudioSink,
            Settings: currentSettings,
            Monitors: environment.Monitors,
            LocalAddresses: environment.Addresses,
            TrustedDevices: devices,
            Logs: logs.ToArray(),
            AvailableEncoders: environment.AvailableEncoders);
    }

    private EnvironmentStatus RefreshEnvironmentCache(bool force)
    {
        lock (environmentGate)
        {
            long now = Environment.TickCount64;
            if (!force && environmentStatus is { } cached && now < cached.RefreshAfter) return cached;

            environmentStatus = new EnvironmentStatus(
                RefreshAfter: now + 4000,
                FfmpegPath: HostStorage.FindTrustedFfmpeg(),
                ViiperReady: HostStorage.FindTrustedViiper() != null,
                UsbIpInstalled: ViiperEnvironment.IsUsbIpDriverInstalled(),
                ViiperStatus: ViiperEnvironment.DescribeStatus(trustedOnly: true),
                AudioSink: AudioRouting.FindVirtualSinkName(),
                Addresses: HostNetwork.GetLocalAddresses().Where(ip => !IPAddress.IsLoopback(ip)).Select(ip => ip.ToString()).ToArray(),
                Monitors: DxgiDisplay.EnumerateMonitors().Select(m => new ServiceMonitorInfo(m.Id, m.Label)).ToArray(),
                AvailableEncoders: DxgiDisplay.DetectAvailableEncoders());
            return environmentStatus;
        }
    }

    private ServiceSettings LoadSettings()
    {
        try
        {
            if (File.Exists(HostStorage.MachineSettingsPath) &&
                JsonSerializer.Deserialize<ServiceSettings>(File.ReadAllText(HostStorage.MachineSettingsPath)) is { } loaded)
                return SanitizeSettings(loaded);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            Log($"サービス設定を読み込めませんでした: {ex.Message}");
        }

        bool hasFfmpeg = HostStorage.FindTrustedFfmpeg() != null;
        string defaultEncoder = DxgiDisplay.BestAvailableEncoder();
        bool hasVirtualSink = AudioRouting.FindVirtualSinkName() != null;
        return new ServiceSettings
        {
            Bluetooth = true,
            Video = hasFfmpeg,
            Address = null,
            Encoder = defaultEncoder,
            MonitorId = null,
            MutePcSpeaker = hasVirtualSink,
            AutoStart = true
        };
    }

    private void SaveSettings(ServiceSettings updated)
    {
        lock (gate) settings = updated;
        try
        {
            Directory.CreateDirectory(HostStorage.MachineDataDirectory);
            string tmp = HostStorage.MachineSettingsPath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(updated));
            File.Move(tmp, HostStorage.MachineSettingsPath, overwrite: true);
            HostStorage.ApplyAdminOnlyFileAcl(HostStorage.MachineSettingsPath);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log($"サービス設定を保存できませんでした: {ex.Message}");
        }
    }

    private static ServiceSettings SanitizeSettings(ServiceSettings input)
    {
        var available = DxgiDisplay.DetectAvailableEncoders();
        string encoder = available.Contains(input.Encoder, StringComparer.OrdinalIgnoreCase)
            ? input.Encoder.ToLowerInvariant()
            : DxgiDisplay.BestAvailableEncoder(available);
        string? address = null;
        if (!string.IsNullOrWhiteSpace(input.Address) &&
            IPAddress.TryParse(input.Address.Trim(), out var parsed) &&
            HostNetwork.IsLocal(parsed) && !IPAddress.IsLoopback(parsed))
        {
            address = parsed.ToString();
        }
        return input with
        {
            Address = address,
            Encoder = encoder,
            MonitorId = string.IsNullOrWhiteSpace(input.MonitorId) ? null : input.MonitorId.Trim()
        };
    }

    private void Log(string message)
    {
        string line = $"{DateTime.Now:HH:mm:ss}  {message}";
        logs.Enqueue(line);
        while (logs.Count > 120) logs.TryDequeue(out _);
        try
        {
            string logPath = Path.Combine(HostStorage.MachineDataDirectory, "worker.log");
            if (File.Exists(logPath) && new FileInfo(logPath).Length > 256 * 1024)
                File.WriteAllText(logPath, "");
            File.AppendAllText(logPath, $"[{DateTime.Now:yyyy-MM-dd}] {line}\r\n");
        }
        catch { }
    }
}
