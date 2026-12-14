using System.Net;
using System.Net.NetworkInformation;
using System.Text.Json;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed class ServiceWorker
{
    private readonly object gate = new();
    private readonly LogRingBuffer logs = new();
    private readonly TrustedDevices trustedDevices = new(HostStorage.MachineDataDirectory);
    private readonly RemoteAccessStore remoteAccess = new(HostStorage.MachineDataDirectory, adminOnlyAcl: true);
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
    private readonly SemaphoreSlim hotspotFirewallGate = new(1, 1);
    private HotspotNetwork? appliedHotspotFirewall;
    private IPAddress? appliedTailscaleFirewall;
    private bool activeVideoListening;
    private IPAddress? activeVideoConfiguredAddress;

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
        NetworkAddressChangedEventHandler? networkChangedHandler = null;
        if (secureDesktopCapable)
        {
            networkChangedHandler = (_, _) =>
            {
                lock (environmentGate) environmentStatus = null;
                QueueHotspotFirewallSync(debounceMs: 250);
            };
            NetworkChange.NetworkAddressChanged += networkChangedHandler;
        }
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
            if (networkChangedHandler != null)
                NetworkChange.NetworkAddressChanged -= networkChangedHandler;
            waitRegistration?.Unregister(null);
            stopEvent?.Dispose();
            await StopHostInternalAsync();
            await SyncHotspotFirewallAsync(forceDisable: true);
        }
    }

    private async Task<ServiceResponse> HandleRequestAsync(ServiceRequest request, ServiceCaller caller, CancellationToken shutdown)
    {
        bool includeSecrets = caller.IsElevatedAdmin;
        switch (request.Action)
        {
            case ServiceActions.Status:
                return new ServiceResponse(true, null, BuildSnapshot(request.IncludeLogs, includeSecrets));

            case ServiceActions.Start:
                if (request.Settings != null)
                {
                    var sanitized = SanitizeSettings(request.Settings);
                    bool settingsChanged;
                    lock (gate) settingsChanged = sanitized != settings;
                    if (settingsChanged)
                    {
                        if (!caller.IsElevatedAdmin)
                            return DenyUnprivileged("start (settings change)", caller);
                        if (!SaveSettings(sanitized))
                            return new ServiceResponse(false, "サービス設定を保存できませんでした。", BuildSnapshot(includeSecrets: true));
                    }
                }
                StartHostInternal();
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: includeSecrets));

            case ServiceActions.Stop:
                await StopHostInternalAsync();
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: includeSecrets));

            case ServiceActions.Disconnect:
                lock (gate) host?.Disconnect();
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: includeSecrets));

            case ServiceActions.NewPin:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                lock (gate) host?.NewPin();
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.Approve:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                if (!HostStorage.IsDefaultDesktop())
                    return new ServiceResponse(false, "PCがロック中は端末を承認できません。", BuildSnapshot(includeSecrets: true));
                if (request.RequestId is not { } approveId || approveId == Guid.Empty)
                    return new ServiceResponse(false, "承認対象の接続要求が指定されていません。", BuildSnapshot(includeSecrets: true));
                bool approved;
                lock (gate) approved = host?.Approve(approveId) == true;
                if (!approved)
                    return new ServiceResponse(false, "承認待ちの接続要求は既に終了しています。", BuildSnapshot(includeSecrets: true));
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.Reject:
                if (request.RequestId is { } rejectId && rejectId != Guid.Empty)
                    lock (gate) host?.Reject(rejectId);
                else
                    lock (gate) host?.RejectPending();
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: includeSecrets));

            case ServiceActions.ForgetDevice:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                if (!string.IsNullOrWhiteSpace(request.KeyId))
                {
                    HostRuntime? active;
                    lock (gate) active = host;
                    if (active != null) active.ForgetDevice(request.KeyId);
                    else trustedDevices.Forget(request.KeyId);
                }
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.SetRemoteAllowed:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                if (string.IsNullOrWhiteSpace(request.KeyId) || request.RemoteAllowed is not { } allowed)
                    return new ServiceResponse(false, "端末と許可が指定されていません。", BuildSnapshot(includeSecrets: true));
                {
                    HostRuntime? active;
                    lock (gate) active = host;
                    bool changed = active != null
                        ? active.SetRemoteAllowed(request.KeyId, allowed)
                        : trustedDevices.SetRemoteAllowed(request.KeyId, allowed);
                    if (!changed)
                        return new ServiceResponse(false, "登録済み端末が見つかりません。", BuildSnapshot(includeSecrets: true));
                    Log(allowed
                        ? $"端末の遠隔接続を許可しました（{request.KeyId}）。"
                        : $"端末の遠隔接続を取り消しました（{request.KeyId}）。");
                }
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.SetRemotePin:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                if (!RemoteAccessStore.IsSixDigitPin(request.RemotePin))
                    return new ServiceResponse(false, "遠隔接続用のPINは6桁の数字で入力してください。", BuildSnapshot(includeSecrets: true));
                try
                {
                    HostRuntime? active;
                    lock (gate) active = host;
                    if (active != null) active.SetRemotePin(request.RemotePin!);
                    else remoteAccess.SetPin(request.RemotePin!);
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    Log($"遠隔接続用PINの保存に失敗しました: {ex.Message}");
                    return new ServiceResponse(false, "遠隔接続用のPINを保存できませんでした。", BuildSnapshot(includeSecrets: true));
                }
                Log("遠隔接続用のPINを設定しました。");
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.UnlockRemote:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                try
                {
                    HostRuntime? active;
                    lock (gate) active = host;
                    if (active != null) active.UnlockRemote();
                    else
                    {
                        remoteAccess.Unlock();
                        Log("遠隔接続のロックを解除しました。");
                    }
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    Log($"遠隔接続のロック解除の保存に失敗しました: {ex.Message}");
                    return new ServiceResponse(false, "遠隔接続のロック解除を保存できませんでした。", BuildSnapshot(includeSecrets: true));
                }
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.UpdateSettings:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                if (request.Settings == null) return new ServiceResponse(false, "設定が指定されていません。", BuildSnapshot(includeSecrets: true));
                if (!SaveSettings(SanitizeSettings(request.Settings)))
                    return new ServiceResponse(false, "サービス設定を保存できませんでした。", BuildSnapshot(includeSecrets: true));
                return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));

            case ServiceActions.SetupFfmpeg:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                return StartToolInstall(ServiceToolLabels.Ffmpeg, async token =>
                {
                    Log("FFmpegのWindows用ビルドを取得・検証中です（ProgramData）。");
                    await FfmpegSetup.InstallAsync(HostStorage.MachineFfmpegPath, token);
                    HostStorage.EnsureMachineDirectoriesAndAcl();
                    SaveSettings(settings with { Video = true });
                    RefreshEnvironmentCache(force: true);
                    Log("FFmpeg をサービス領域へセットアップしました。");
                }, shutdown);

            case ServiceActions.SetupViiper:
                if (!caller.IsElevatedAdmin) return DenyUnprivileged(request.Action, caller);
                return StartToolInstall(ServiceToolLabels.Viiper, async token =>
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

    private ServiceResponse DenyUnprivileged(string action, ServiceCaller caller)
    {
        Log($"Blocked unprivileged IPC action '{action}' from PID {caller.ProcessId}.");
        return new ServiceResponse(false, "この操作には管理者権限が必要です。", BuildSnapshot(includeLogs: false, includeSecrets: false));
    }

    private ServiceResponse StartToolInstall(string label, Func<CancellationToken, Task> install, CancellationToken shutdown)
    {
        lock (gate)
        {
            if (installingTool)
                return new ServiceResponse(false, $"{installingLabel} のセットアップを実行中です。", BuildSnapshot(includeSecrets: true));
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

        return new ServiceResponse(true, null, BuildSnapshot(includeSecrets: true));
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
                Auto1080pSingleMonitor: settings.Auto1080pSingleMonitor,
                HotspotCredentialsProvider: MobileHotspot.TryGetCredentials,
                SessionSettingsProvider: ReadSessionSettings,
                RemoteAccess: remoteAccess);

            var runtime = new HostRuntime(options, Log, trustedDevices: trustedDevices);
            host = runtime;
            hostCts = cts;
            activeVideoListening = videoReady;
            activeVideoConfiguredAddress = configured;
            runTask = RunHostLoopAsync(runtime, cts);
        }
        QueueHotspotFirewallSync(debounceMs: 0);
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
                    activeVideoListening = false;
                    activeVideoConfiguredAddress = null;
                }
            }
            cts.Dispose();
            await SyncHotspotFirewallAsync(forceDisable: false);
        }
    }

    private void QueueHotspotFirewallSync(int debounceMs)
    {
        if (!secureDesktopCapable) return;
        _ = Task.Run(async () =>
        {
            if (debounceMs > 0) await Task.Delay(debounceMs);
            await SyncHotspotFirewallAsync(forceDisable: false);
        });
    }

    private async Task SyncHotspotFirewallAsync(bool forceDisable)
    {
        if (!secureDesktopCapable) return;
        string? exePath = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(exePath)) return;

        await hotspotFirewallGate.WaitAsync();
        try
        {
            HotspotNetwork? target = null;
            IPAddress? targetTailscale = null;
            if (!forceDisable)
            {
                bool videoOn;
                IPAddress? configuredAddr;
                lock (gate)
                {
                    videoOn = activeVideoListening && runTask != null && !stoppingHost;
                    configuredAddr = activeVideoConfiguredAddress;
                }
                if (videoOn)
                {
                    var active = FirewallSetup.FindActiveMobileHotspot();
                    if (active != null && (configuredAddr == null || string.Equals(configuredAddr.ToString(), active.LocalIp, StringComparison.Ordinal)))
                        target = active;
                    targetTailscale = HostNetwork.GetTailscaleAddresses().FirstOrDefault();
                }
            }

            if (target != appliedHotspotFirewall)
            {
                if (target == null)
                {
                    FirewallSetup.RemoveHotspotRules(Log);
                    appliedHotspotFirewall = null;
                    Log("Windows Firewall hotspot rules removed.");
                }
                else
                {
                    FirewallSetup.EnsureHotspotRules(exePath, target, Log);
                    appliedHotspotFirewall = target;
                }
            }

            if (!Equals(targetTailscale, appliedTailscaleFirewall))
            {
                if (targetTailscale == null)
                {
                    FirewallSetup.RemoveTailscaleRules(Log);
                    appliedTailscaleFirewall = null;
                    Log("Windows Firewall Tailscale rules removed.");
                }
                else
                {
                    FirewallSetup.EnsureTailscaleRules(exePath, targetTailscale, Log);
                    appliedTailscaleFirewall = targetTailscale;
                }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or InvalidOperationException)
        {
            Log($"Hotspot firewall sync failed: {ex.Message}");
        }
        finally
        {
            hotspotFirewallGate.Release();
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

    private ServiceSnapshot BuildSnapshot(bool includeLogs = true, bool includeSecrets = false)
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

        IReadOnlyList<string> snapshotLogs;
        if (includeLogs)
        {
            snapshotLogs = logs.Snapshot();
        }
        else if (!running && logs.LastOrDefault() is { } lastLog)
        {
            snapshotLogs = [lastLog];
        }
        else
        {
            snapshotLogs = [];
        }

        HostApproval? exposedApproval = status?.Approval is { } approval
            ? (includeSecrets ? approval : approval with { Id = Guid.Empty })
            : null;

        return new ServiceSnapshot(
            Running: running,
            Stopping: stopping,
            SecureDesktopCapable: secureDesktopCapable,
            InstallingTool: installing,
            InstallingLabel: installLabel,
            VideoAddress: status?.Video?.Address.ToString(),
            VideoPort: status?.Video?.Port ?? 0,
            Fingerprint: status?.Video?.Fingerprint,
            TailscaleAddress: status?.Video?.TailscaleAddress?.ToString(),
            Pin: includeSecrets ? status?.Pin : null,
            Approval: exposedApproval,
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
            Logs: snapshotLogs,
            AvailableEncoders: environment.AvailableEncoders,
            WorkerVersion: TrayHelpers.AppVersion,
            RemoteLocked: remoteAccess.IsLocked,
            RemoteLockInfo: remoteAccess.IsLocked
                ? $"PIN認証の失敗が{remoteAccess.FailureCount}回に達し、{(remoteAccess.LockedAt is { } at ? at.ToString("yyyy-MM-dd HH:mm") : "")}にロックしました。"
                : remoteAccess.FailureCount > 0 ? $"PIN認証の失敗：累計{remoteAccess.FailureCount}回" : null,
            RemotePinSet: remoteAccess.HasPin);
    }

    private EnvironmentStatus RefreshEnvironmentCache(bool force)
    {
        lock (environmentGate)
        {
            long now = Environment.TickCount64;
            if (!force && environmentStatus is { } cached && now < cached.RefreshAfter) return cached;

            var (hasDriver, hasViiper, viiperStatus) = ViiperEnvironment.GetStatus(trustedOnly: true);
            environmentStatus = new EnvironmentStatus(
                RefreshAfter: now + 4000,
                FfmpegPath: HostStorage.FindTrustedFfmpeg(),
                ViiperReady: hasViiper,
                UsbIpInstalled: hasDriver,
                ViiperStatus: viiperStatus,
                AudioSink: AudioRouting.FindVirtualSinkName(),
                Addresses: HostNetwork.GetLocalAddresses().Where(ip => !IPAddress.IsLoopback(ip)).Select(ip => ip.ToString()).ToArray(),
                Monitors: DxgiDisplay.EnumerateMonitors().Select(m => new ServiceMonitorInfo(m.Id, m.Label)).ToArray(),
                AvailableEncoders: DxgiDisplay.DetectAvailableEncoders());
            return environmentStatus;
        }
    }

    private ServiceSettings? ReadStoredSettings()
    {
        try
        {
            if (File.Exists(HostStorage.MachineSettingsPath))
                return JsonSerializer.Deserialize<ServiceSettings>(File.ReadAllText(HostStorage.MachineSettingsPath));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException)
        {
            Log($"サービス設定を読み込めませんでした: {ex.Message}");
        }
        return null;
    }

    private ServiceSettings ReadSessionSettings()
    {
        // Reload tuning at the connection boundary so direct JSON edits also apply to the next session.
        lock (gate) return ReadStoredSettings() ?? new ServiceSettings();
    }

    private ServiceSettings LoadSettings()
    {
        if (ReadStoredSettings() is { } loaded) return SanitizeSettings(loaded);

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

    private bool SaveSettings(ServiceSettings updated)
    {
        try
        {
            lock (gate)
            {
                HostStorage.WriteJsonAtomic(HostStorage.MachineSettingsPath, updated, adminOnlyAcl: true);
                settings = updated;
            }
            return true;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log($"サービス設定を保存できませんでした: {ex.Message}");
            return false;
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
        return input.ClampTuning() with
        {
            Address = address,
            Encoder = encoder,
            MonitorId = string.IsNullOrWhiteSpace(input.MonitorId) ? null : input.MonitorId.Trim()
        };
    }

    private void Log(string message)
    {
        string line = logs.Append(message);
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
