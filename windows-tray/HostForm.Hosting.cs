using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Text.Json;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed partial class HostForm
{
    private async Task InitializeModeAsync()
    {
        if (await TryPollServiceAsync())
        {
            EnsureServiceUsbBridge();
            UpdateStatus();
            return;
        }
        await StartHostWithHotspotAsync();
        UpdateStatus();
    }

    private async Task<bool> TryPollServiceAsync(bool includeLogs = false, bool allowWhileChanging = false)
    {
        if (pollingService) return serviceConnected;
        pollingService = true;
        try
        {
            var response = await ServiceIpcClient.TrySendAsync(
                new ServiceRequest(ServiceActions.Status, IncludeLogs: includeLogs), timeoutMs: 800);
            if (exiting || restarting || (!allowWhileChanging && changingServiceHost) || IsDisposed) return serviceConnected;
            if (response is { Ok: true, Snapshot: { } snapshot })
            {
                bool newlyConnected = !serviceConnected;
                serviceConnected = true;
                serviceSnapshot = snapshot;
                if (runTask != null) await StopHostAsync();
                EnsureServiceUsbBridge();
                if (newlyConnected || !serviceSettingsSynced)
                {
                    SyncControlsFromService(snapshot);
                    serviceSettingsSynced = true;
                }
                if (newlyConnected) MaybeCheckForUpdatedBinary(force: true);
                await UpdateServiceHotspotAsync();
                return true;
            }
            if (serviceConnected)
            {
                DisconnectFromService();
            }
            return false;
        }
        finally
        {
            pollingService = false;
        }
    }

    private void DisconnectFromService()
    {
        serviceConnected = false;
        serviceSnapshot = null;
        serviceSettingsSynced = false;
        ShowTuning(localTuning);
        StopServiceUsbBridge();
    }

    private void EnsureServiceUsbBridge()
    {
        if (serviceUsbBridge != null) return;
        serviceUsbStop = new CancellationTokenSource();
        serviceUsbBridge = new UsbAdbBridge(HostNetwork.StreamingPort, Log);
        var bridge = serviceUsbBridge;
        var token = serviceUsbStop.Token;
        _ = Task.Run(() => bridge.RunAsync(token));
    }

    private void StopServiceUsbBridge()
    {
        serviceUsbStop?.Cancel();
        serviceUsbStop?.Dispose();
        serviceUsbStop = null;
        serviceUsbBridge?.Dispose();
        serviceUsbBridge = null;
    }

    private async Task ToggleServiceAsync()
    {
        if (managingService || changingServiceHost || startingLocalHost || exiting) return;
        managingService = true;
        UpdateStatus();
        try
        {
            if (!serviceConnected)
            {
                await StopHostAsync();
                string args = $"--install-service --migrate-from \"{HostStorage.UserDataDirectory}\"";
                if (await RunElevatedSelfAsync(args))
                {
                    for (int i = 0; i < 20; i++)
                    {
                        if (await TryPollServiceAsync()) break;
                        await Task.Delay(300);
                    }
                    Log(serviceConnected
                        ? "Windows サービスを有効化しました（UAC・ロック画面対応、プライベートLAN限定）。"
                        : "Windows サービスを登録しましたが、パイプ接続を確認できませんでした。ログを確認してください。");
                }
            }
            else if (await RunElevatedSelfAsync("--uninstall-service"))
            {
                DisconnectFromService();
                Log("Windows サービスを解除しました。一般ユーザーモードへ切り替えます。");
                await hotspot.SetRequestedAsync(false);
                await StartHostWithHotspotAsync();
            }
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            Log("管理者権限の確認がキャンセルされました。");
        }
        catch (Exception ex)
        {
            Log($"サービス操作に失敗しました: {ex.Message}");
            MessageBox.Show(this, ex.Message, "Windows サービス設定", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        finally
        {
            managingService = false;
            UpdateStatus();
        }
    }

    private static async Task<bool> RunElevatedSelfAsync(string arguments)
    {
        string exe = Environment.ProcessPath ?? Application.ExecutablePath;
        var info = new ProcessStartInfo(exe)
        {
            Arguments = arguments,
            UseShellExecute = true,
            Verb = "runas"
        };
        using var proc = Process.Start(info);
        if (proc == null) return false;
        await proc.WaitForExitAsync();
        return proc.ExitCode == 0;
    }

    private async Task<bool> RunElevatedIpcAsync(string arguments, string actionLabel)
    {
        try
        {
            bool ok = await RunElevatedSelfAsync($"--ipc {arguments}");
            if (pollingService) await Task.Delay(50);
            await TryPollServiceAsync(allowWhileChanging: true);
            return ok;
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            Log($"{actionLabel}の管理者権限確認がキャンセルされました。");
            return false;
        }
        catch (Exception ex) when (ex is Win32Exception or InvalidOperationException or IOException)
        {
            Log($"{actionLabel}の実行に失敗しました: {ex.Message}");
            MessageBox.Show(this, ex.Message, actionLabel, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return false;
        }
    }

    private async Task SendPrivilegedServiceCommandAsync(
        ServiceRequest directRequest, string elevatedCliArgs, string actionLabel,
        IWin32Window? owner = null, int timeoutMs = 1500, bool requireElevation = true)
    {
        if (!requireElevation || isElevatedAdmin)
        {
            var resp = await ServiceIpcClient.TrySendAsync(directRequest, timeoutMs: timeoutMs);
            if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
            if (resp is { Ok: false, Error: { Length: > 0 } err })
                MessageBox.Show(owner ?? this, err, actionLabel, MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        else
        {
            if (directRequest.Settings is { } settings)
                elevatedCliArgs += $" --settings-b64 {Convert.ToBase64String(JsonSerializer.SerializeToUtf8Bytes(settings))}";
            await RunElevatedIpcAsync(elevatedCliArgs, actionLabel);
        }
    }

    private async Task ToggleAsync()
    {
        if (stopping || exiting || startingLocalHost || changingServiceHost || managingService) return;
        if (serviceConnected)
        {
            changingServiceHost = true;
            UpdateStatus();
            try
            {
                if (serviceSnapshot?.Running == true)
                {
                    await StopServiceHostAsync();
                }
                else
                {
                    var desired = ReadServiceSettingsFromUi();
                    bool settingsChanged = serviceSnapshot == null || desired != serviceSnapshot.Settings;
                    await SendPrivilegedServiceCommandAsync(
                        new ServiceRequest(ServiceActions.Start, Settings: settingsChanged ? desired : null),
                        TrayIpcCli.Start,
                        settingsChanged ? "設定変更・待ち受け開始" : "待ち受けの開始",
                        timeoutMs: 5000,
                        requireElevation: settingsChanged);
                    await UpdateServiceHotspotAsync();
                }
            }
            finally
            {
                changingServiceHost = false;
                UpdateStatus();
            }
            return;
        }
        if (runTask != null) await StopHostAsync();
        else await StartHostWithHotspotAsync();
    }

    private Task UpdateServiceHotspotAsync() => hotspot.SetRequestedAsync(autoHotspot.Checked &&
        serviceSnapshot is { Running: true, Stopping: false, Settings: { Video: true, Address: null }, VideoAddress: not null });

    private async Task StartHostWithHotspotAsync()
    {
        if (serviceConnected || runTask != null || startingLocalHost || exiting) return;
        startingLocalHost = true;
        UpdateStatus();
        try
        {
            await hotspot.SetRequestedAsync(autoHotspot.Checked && video.Checked &&
                (addresses.SelectedItem as AddressChoice)?.Address == null);
            if (!IsDisposed && !StartHost() && !serviceConnected) await hotspot.SetRequestedAsync(false);
        }
        finally
        {
            startingLocalHost = false;
            UpdateStatus();
        }
    }

    private async Task DisconnectAsync()
    {
        if (serviceConnected)
        {
            var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.Disconnect));
            if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
            UpdateStatus();
            return;
        }
        host?.Disconnect();
    }

    private async Task NewPinAsync()
    {
        if (serviceConnected)
        {
            await SendPrivilegedServiceCommandAsync(
                new ServiceRequest(ServiceActions.NewPin), TrayIpcCli.NewPin, "新しいPINの発行");
            UpdateStatus();
            return;
        }
        host?.NewPin();
    }

    private async Task RespondAsync(bool accepted)
    {
        if (visibleApprovalKey != null)
        {
            if (serviceConnected)
            {
                await SendPrivilegedServiceCommandAsync(
                    new ServiceRequest(accepted ? ServiceActions.Approve : ServiceActions.Reject, RequestId: visibleRequestId),
                    TrayIpcCli.Approve,
                    "接続承認",
                    requireElevation: accepted);
            }
            else if (visibleRequestId is { } id)
            {
                if (accepted) host?.Approve(id);
                else host?.Reject(id);
            }
        }
        UpdateStatus();
    }

    private bool StartHost()
    {
        if (serviceConnected || runTask != null || exiting) return false;
        var selected = (AddressChoice?)addresses.SelectedItem;
        PopulateAddresses(selected?.Address?.ToString(), null);
        var selectedMonitor = (MonitorChoice?)monitors.SelectedItem;
        PopulateMonitors(selectedMonitor?.Id, null);
        string? monitorId = (monitors.SelectedItem as MonitorChoice)?.Id;
        IPAddress? configured = (addresses.SelectedItem as AddressChoice)?.Address;
        IPAddress? address = video.Checked ? configured ?? HostNetwork.GetLocalAddresses().FirstOrDefault(ip => !IPAddress.IsLoopback(ip)) : null;
        string executable = ffmpeg.Text.Trim().Trim('"');
        if (video.Checked && (executable.Length == 0 || Path.IsPathFullyQualified(executable) && !File.Exists(executable)) &&
            TraySettings.FindFfmpeg() is { } located)
        {
            executable = located;
            ffmpeg.Text = located;
        }
        bool videoReady = address != null && executable.Length > 0 && (!Path.IsPathFullyQualified(executable) || File.Exists(executable));
        if (video.Checked && !videoReady)
        {
            Log(address == null ? "映像配信用のIPv4アドレスがありません。ネットワーク接続を確認してください。" : "画面を配信するにはFFmpegを指定してください。");
            if (!bluetooth.Checked) { ShowWindow(); UpdateStatus(); return false; }
        }
        if (!videoReady && !bluetooth.Checked) return false;

        string encoder = ((EncoderChoice)encoders.SelectedItem!).Code;
        localTuning = ReadTuning(localTuning);
        try
        {
            new TraySettings(bluetooth.Checked, video.Checked, configured?.ToString(), executable, encoder,
                monitorId, mutePcSpeaker.Checked, auto1080pSingleMonitor.Checked, localTuning).Save();
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            Log($"設定を保存できませんでした。{error.Message}");
        }

        stop = new CancellationTokenSource();
        host = new HostRuntime(
            new HostOptions(videoReady ? address : null, executable, encoder, bluetooth.Checked, monitorId,
                mutePcSpeaker.Checked, configured == null, Auto1080pSingleMonitor: auto1080pSingleMonitor.Checked,
                HotspotCredentialsProvider: MobileHotspot.TryGetCredentials,
                SessionSettingsProvider: () => localTuning,
                RemoteAccess: remoteAccess),
            Log,
            trustedDevices: trustedDevices);
        runTask = RunHostAsync(host, stop);
        UpdateStatus();
        return videoReady;
    }

    private async Task RunHostAsync(HostRuntime runtime, CancellationTokenSource cancellation)
    {
        try { await Task.Run(() => runtime.RunAsync(cancellation.Token)); }
        catch (OperationCanceledException) when (cancellation.IsCancellationRequested) { }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidOperationException or
                                          System.Net.Sockets.SocketException or System.Security.Cryptography.CryptographicException)
        {
            Log(error.Message);
            if (!Visible && !exiting) tray.ShowBalloonTip(4000, "待ち受けを開始できませんでした", error.Message, ToolTipIcon.Warning);
        }
        finally
        {
            await hotspot.SetRequestedAsync(false);
            host = null;
            runTask = null;
            stop = null;
            cancellation.Dispose();
            UpdateStatus();
        }
    }

    private async Task StopHostAsync()
    {
        if (runTask is not { } running || stop is not { } cancellation) return;
        stopping = true;
        UpdateStatus();
        try
        {
            await cancellation.CancelAsync();
            await running;
        }
        finally { stopping = false; UpdateStatus(); }
    }

    private async Task<bool> StopServiceHostAsync()
    {
        var response = await ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.Stop), timeoutMs: 8000);
        if (response?.Snapshot is { } snapshot) serviceSnapshot = snapshot;
        if (response is { Ok: true, Snapshot: { Running: false, Stopping: false } } || !ServiceInstaller.IsServiceRunning())
        {
            await hotspot.SetRequestedAsync(false);
            return true;
        }

        string message = response?.Error ?? "配信と Bluetooth の待ち受けが停止したことを確認できませんでした。もう一度お試しください。";
        Log(message);
        MessageBox.Show(this, message, "待ち受けの停止", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        return false;
    }

    private async Task InstallFfmpegAsync()
    {
        if (serviceConnected)
        {
            await SendPrivilegedServiceCommandAsync(
                new ServiceRequest(ServiceActions.SetupFfmpeg), TrayIpcCli.SetupFfmpeg, "FFmpegのセットアップ", timeoutMs: 5000);
            UpdateStatus();
            return;
        }
        await RunLocalToolInstallAsync("FFmpegのセットアップ", async token =>
        {
            Log("FFmpegのWindows用ビルドを取得中です。");
            await FfmpegSetup.InstallAsync(FfmpegSetup.InstalledPath, token);
            ffmpeg.Text = FfmpegSetup.InstalledPath;
            video.Checked = true;
            Log("FFmpegをセットアップしました。「待ち受けを開始」を押すと配信を使えます。");
        });
    }

    private async Task InstallViiperAsync()
    {
        if (serviceConnected)
        {
            await SendPrivilegedServiceCommandAsync(
                new ServiceRequest(ServiceActions.SetupViiper), TrayIpcCli.SetupViiper, "VIIPERのセットアップ", timeoutMs: 5000);
            UpdateStatus();
            return;
        }
        await RunLocalToolInstallAsync("VIIPERのセットアップ", async token =>
        {
            Log("VIIPER (v0.9.0) を取得・検証中です。");
            await ViiperSetup.InstallAsync(ViiperEnvironment.InstalledPath, token);
            Log("VIIPER をセットアップしました。usbip-win2 ドライバ導入後に RFCOMM 接続すると仮想 Xbox 360 コントローラーが有効になります。");
        }, refreshViiperCache: true);
    }

    private async Task RunLocalToolInstallAsync(string title, Func<CancellationToken, Task> install, bool refreshViiperCache = false)
    {
        using var progress = new CancellationTokenSource();
        download = progress;
        UpdateStatus();
        try
        {
            await install(progress.Token);
        }
        catch (OperationCanceledException) when (exiting) { }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or HttpRequestException or
                                          OperationCanceledException or Win32Exception)
        {
            Log(error.Message);
            MessageBox.Show(this, error.Message, title, MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        finally
        {
            download = null;
            if (refreshViiperCache) RefreshLocalViiperCache(force: true);
            UpdateStatus();
        }
    }

    private void OpenUsbIpDownload()
    {
        try
        {
            Process.Start(new ProcessStartInfo(ViiperEnvironment.UsbIpReleasesUrl) { UseShellExecute = true });
        }
        catch (Exception error) when (error is Win32Exception or InvalidOperationException)
        {
            MessageBox.Show(this, $"ブラウザーを開けませんでした。次のURLを開いてください。\n{ViiperEnvironment.UsbIpReleasesUrl}",
                "usbip-win2 入手", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
    }

    private void ShowTrustedDevices()
    {
        ShowWindow();
        TrayDialogs.ShowTrustedDevices(
            this,
            () => serviceConnected && serviceSnapshot != null
                ? serviceSnapshot.TrustedDevices.ToArray()
                : trustedDevices.List().ToArray(),
            async (device, dialog) =>
            {
                if (serviceConnected)
                {
                    await SendPrivilegedServiceCommandAsync(
                        new ServiceRequest(ServiceActions.ForgetDevice, KeyId: device.KeyId),
                        $"{TrayIpcCli.ForgetDevice} --key-id \"{device.KeyId}\"",
                        "登録解除",
                        owner: dialog);
                }
                else if (host != null) host.ForgetDevice(device.KeyId);
                else trustedDevices.Forget(device.KeyId);
            },
            // インターネットモード（設計書 3.2）：端末単位の遠隔接続許可。
            async (device, allowed, dialog) =>
            {
                if (serviceConnected)
                {
                    await SendPrivilegedServiceCommandAsync(
                        new ServiceRequest(ServiceActions.SetRemoteAllowed, KeyId: device.KeyId, RemoteAllowed: allowed),
                        $"{TrayIpcCli.SetRemoteAllowed} --key-id \"{device.KeyId}\" --remote-allowed {allowed.ToString().ToLowerInvariant()}",
                        "遠隔接続の許可",
                        owner: dialog);
                }
                else if (host != null) host.SetRemoteAllowed(device.KeyId, allowed);
                else trustedDevices.SetRemoteAllowed(device.KeyId, allowed);
            });
    }

    // インターネットモード（設計書 3.3）：遠隔接続用 6桁 PIN の設定。
    // 管理者権限が無い場合は昇格プロセス内で入力ダイアログを出す（PIN をコマンドラインに載せない）。
    private async Task SetRemotePinAsync()
    {
        if (serviceConnected)
        {
            if (isElevatedAdmin)
            {
                string? pin = TrayDialogs.ShowRemotePinInput(this, "遠隔接続用 PIN の設定");
                if (pin == null) return;
                await SendPrivilegedServiceCommandAsync(
                    new ServiceRequest(ServiceActions.SetRemotePin, RemotePin: pin), TrayIpcCli.SetRemotePin, "遠隔接続PINの設定");
            }
            else
            {
                await RunElevatedIpcAsync(TrayIpcCli.SetRemotePin, "遠隔接続PINの設定");
            }
            UpdateStatus();
            return;
        }
        string? localPin = TrayDialogs.ShowRemotePinInput(this, "遠隔接続用 PIN の設定");
        if (localPin == null) return;
        try
        {
            bool saved = host != null ? host.SetRemotePin(localPin) : remoteAccess.SetPin(localPin);
            if (saved) Log("遠隔接続用のPINを設定しました。");
            else MessageBox.Show(this, "PINは6桁の数字で入力してください。", "遠隔接続PIN", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log($"遠隔接続用PINの保存に失敗しました: {ex.Message}");
            MessageBox.Show(this, $"遠隔接続用PINを保存できませんでした。\n{ex.Message}", "遠隔接続PIN", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        UpdateStatus();
    }

    // インターネットモード（設計書 3.3）：遠隔接続ロックの手動解除。
    private async Task UnlockRemoteAsync()
    {
        if (serviceConnected)
        {
            await SendPrivilegedServiceCommandAsync(
                new ServiceRequest(ServiceActions.UnlockRemote), TrayIpcCli.UnlockRemote, "遠隔接続ロックの解除");
            UpdateStatus();
            return;
        }
        try
        {
            if (host != null) host.UnlockRemote();
            else
            {
                remoteAccess.Unlock();
                Log("遠隔接続のロックを解除しました。");
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            Log($"遠隔接続のロック解除の保存に失敗しました: {ex.Message}");
            MessageBox.Show(this, $"遠隔接続のロック解除を保存できませんでした。\n{ex.Message}", "遠隔接続ロック解除", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
        UpdateStatus();
    }

    private async Task ShowLogAsync()
    {
        ShowWindow();
        IReadOnlyList<string>? serviceLogs = serviceSnapshot?.Logs;
        if (serviceConnected)
        {
            var resp = await ServiceIpcClient.TrySendAsync(
                new ServiceRequest(ServiceActions.Status, IncludeLogs: true), timeoutMs: 1500);
            if (IsDisposed || exiting) return;
            if (resp is { Ok: true, Snapshot: { } snapshot })
            {
                serviceSnapshot = snapshot;
                serviceLogs = snapshot.Logs;
            }
        }
        string text = serviceConnected && serviceLogs != null
            ? string.Join(Environment.NewLine, serviceLogs.Concat(messages.Entries))
            : string.Join(Environment.NewLine, messages.Entries);
        TrayDialogs.ShowLog(this, text);
    }
}
