using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed class HostForm : Form
{
    private readonly NotifyIcon tray;
    private readonly ContextMenuStrip trayMenu;
    private readonly ToolStripMenuItem trayRun = new("待ち受けを開始");
    private readonly ToolStripMenuItem trayDisconnect = new("接続を切断");
    private readonly ToolStripMenuItem trayExit = new("終了");
    private readonly System.Windows.Forms.Timer refresh = new() { Interval = 350 };
    private readonly ConcurrentQueue<string> messages = new();
    private readonly CheckBox bluetooth = new() { Text = "Bluetooth入力（RFCOMM）", AutoSize = true };
    private readonly CheckBox video = new() { Text = "画面と音声の配信", AutoSize = true };
    private readonly CheckBox mutePcSpeaker = new() { Text = "配信中はPCスピーカーから音を出さない", AutoSize = true };
    private readonly CheckBox auto1080pSingleMonitor = new() { Text = "画面が1枚のときは配信中だけ1080pに切り替える", AutoSize = true };
    private readonly CheckBox startup = new() { Text = "Windowsにサインインしたとき自動起動", AutoSize = true };
    private readonly ComboBox addresses = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly ComboBox monitors = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly ComboBox encoders = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly TextBox ffmpeg = new() { Dock = DockStyle.Fill };
    private readonly TextBox ip = ReadOnlyField();
    private readonly TextBox pin = ReadOnlyField();
    private readonly TextBox fingerprint = ReadOnlyField();
    private readonly Label serviceStatus = new() { AutoSize = true, ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label connection = new() { AutoSize = true };
    private readonly Label availability = new() { AutoSize = true };
    private readonly Label gamepadStatus = new() { AutoSize = true, ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label encoderHint = new() { AutoSize = true, MaximumSize = new Size(590, 0), ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label pairingHint = new() { AutoSize = true, MaximumSize = new Size(590, 0), ForeColor = Color.FromArgb(72, 92, 114),
        Text = "Pocket Fitで「PCを探す」または接続を押すと、下の「承認して登録」だけで完了します（PIN不要・2回目以降は自動接続）。" };
    private readonly Label approvalText = new() { AutoSize = true, MaximumSize = new Size(590, 0), ForeColor = Color.FromArgb(16, 94, 156) };
    private readonly Button toggleService = NewButton("サービスを有効化");
    private readonly Button run = NewButton("待ち受けを開始");
    private readonly Button browse = NewButton("参照…");
    private readonly Button setupFfmpeg = NewButton("セットアップ");
    private readonly Button setupViiper = NewButton("VIIPER取得");
    private readonly Button openUsbIp = NewButton("usbip-win2入手");
    private readonly Button toggleManual = NewButton("指紋・PINを表示");
    private readonly Button renew = NewButton("新しいPIN");
    private readonly Button copyPin = NewButton("コピー");
    private readonly Button copyIp = NewButton("コピー");
    private readonly Button copyFingerprint = NewButton("コピー");
    private readonly Button approve = NewButton("承認");
    private readonly Button reject = NewButton("拒否");
    private readonly List<Control> manualControls = [];
    private readonly TrustedDevices trustedDevices = new();
    private HostRuntime? host;
    private Task? runTask;
    private CancellationTokenSource? stop;
    private CancellationTokenSource? download;
    private UsbAdbBridge? serviceUsbBridge;
    private CancellationTokenSource? serviceUsbStop;
    private ServiceSnapshot? serviceSnapshot;
    private bool serviceConnected;
    private bool serviceSettingsSynced;
    private bool pollingService;
    private bool managingService;
    private bool changingServiceHost;
    private Guid? visibleRequest;
    private bool exiting, updatingStartup, stopping, showManual;
    private long nextLocalViiperRefresh;
    private string cachedLocalViiperStatus = "";
    private bool cachedLocalHasViiper;
    private bool cachedLocalHasUsbIp;

    public HostForm(bool minimized)
    {
        Text = "Pocket Fit Remote";
        Font = SystemFonts.MessageBoxFont;
        Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;
        StartPosition = FormStartPosition.CenterScreen;
        AutoScaleMode = AutoScaleMode.Dpi;
        ClientSize = new Size(720, 730);
        MinimumSize = new Size(570, 620);
        BackColor = Color.FromArgb(245, 247, 250);

        trayMenu = new ContextMenuStrip();
        trayMenu.Items.Add("Pocket Fit Remoteを開く", null, (_, _) => ShowWindow());
        trayMenu.Items.Add(trayRun);
        trayMenu.Items.Add(trayDisconnect);
        trayMenu.Items.Add("登録済み端末", null, (_, _) => ShowTrustedDevices());
        trayMenu.Items.Add("ログを表示", null, (_, _) => ShowLog());
        trayMenu.Items.Add(new ToolStripSeparator());
        trayMenu.Items.Add(trayExit);
        trayExit.Click += async (_, _) => await ExitAsync();
        tray = new NotifyIcon { Text = "Pocket Fit Remote", Icon = Icon, ContextMenuStrip = trayMenu, Visible = true };
        tray.MouseClick += (_, e) => { if (e.Button == MouseButtons.Left) ShowWindow(); };
        tray.BalloonTipClicked += (_, _) => ShowWindow();

        BuildLayout();
        LoadSettings();
        toggleService.Click += async (_, _) => await ToggleServiceAsync();
        run.Click += async (_, _) => await ToggleAsync();
        trayRun.Click += async (_, _) => await ToggleAsync();
        trayDisconnect.Click += async (_, _) => await DisconnectAsync();
        browse.Click += (_, _) => BrowseFfmpeg();
        setupFfmpeg.Click += async (_, _) => await InstallFfmpegAsync();
        setupViiper.Click += async (_, _) => await InstallViiperAsync();
        openUsbIp.Click += (_, _) => OpenUsbIpDownload();
        toggleManual.Click += (_, _) => ToggleManual();
        renew.Click += async (_, _) => await NewPinAsync();
        copyIp.Click += (_, _) => Copy(ip);
        copyPin.Click += (_, _) => Copy(pin);
        copyFingerprint.Click += (_, _) => Copy(fingerprint);
        approve.Click += async (_, _) => await RespondAsync(true);
        reject.Click += async (_, _) => await RespondAsync(false);
        video.CheckedChanged += (_, _) => UpdateStatus();
        bluetooth.CheckedChanged += (_, _) => UpdateStatus();
        encoders.SelectedIndexChanged += (_, _) => UpdateEncoderHint();
        startup.CheckedChanged += (_, _) => ChangeStartup();
        refresh.Tick += async (_, _) => await RefreshTickAsync();
        Shown += async (_, _) =>
        {
            if (minimized) Hide();
            await InitializeModeAsync();
            refresh.Start();
        };
        UpdateStatus();
    }

    private void BuildLayout()
    {
        var page = new TableLayoutPanel { ColumnCount = 1, Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(20, 14, 20, 14) };
        page.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        var scroll = new Panel { Dock = DockStyle.Fill, AutoScroll = true };
        scroll.Controls.Add(page);
        Controls.Add(scroll);

        var title = new Label { Text = "Pocket Fit Remote", AutoSize = true, Font = new Font(Font.FontFamily, 21f, FontStyle.Bold),
            ForeColor = Color.FromArgb(27, 47, 70), Margin = new Padding(0, 2, 0, 12) };
        page.Controls.Add(title);

        var settings = CreatePanel(page, "待ち受け設定");
        AddField(settings, "UAC・ロック画面", serviceStatus, toggleService);
        AddWide(settings, Row(bluetooth, video));
        AddField(settings, "PCのIPv4", addresses);
        AddField(settings, "配信モニター", monitors);
        AddWide(settings, auto1080pSingleMonitor);
        AddField(settings, "FFmpeg", ffmpeg, Row(browse, setupFfmpeg));
        AddField(settings, "エンコーダー", encoders);
        AddWide(settings, encoderHint);
        AddWide(settings, mutePcSpeaker);
        AddField(settings, "仮想Xbox 360", gamepadStatus, Row(setupViiper, openUsbIp));
        AddWide(settings, Row(run, startup));

        var clients = CreatePanel(page, "Pocket Fitから接続");
        approvalText.Font = new Font(Font, FontStyle.Bold);
        AddWide(clients, availability);
        AddWide(clients, pairingHint);
        AddField(clients, "配信先のIPv4", ip, Row(copyIp, toggleManual));
        AddManualField(clients, "SHA-256 指紋", fingerprint, copyFingerprint);
        AddManualField(clients, "配信PIN", pin, Row(copyPin, renew));
        SetManualVisible(false);
        AddWide(clients, connection);
        AddWide(clients, approvalText);
        var disconnect = NewButton("接続を切断");
        disconnect.Click += async (_, _) => await DisconnectAsync();
        var log = NewButton("ログを表示");
        log.Click += (_, _) => ShowLog();
        var registered = NewButton("登録済み端末");
        registered.Click += (_, _) => ShowTrustedDevices();
        AddWide(clients, Row(approve, reject, registered, disconnect, log));
    }

    private void LoadSettings()
    {
        var settings = TraySettings.Load(Log);
        PopulateAddresses(settings.Address, null);
        PopulateMonitors(settings.MonitorId, null);
        bluetooth.Checked = settings.Bluetooth;
        video.Checked = settings.Video;
        auto1080pSingleMonitor.Checked = settings.Auto1080pSingleMonitor;
        UpdateAudioCheckboxLabel(AudioRouting.FindVirtualSinkName(), settings.MutePcSpeaker);
        ffmpeg.Text = settings.Ffmpeg;
        PopulateEncoders(settings.Encoder, null);
        try { startup.Checked = TraySettings.StartsWithWindows(); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.Security.SecurityException) { Log(error.Message); }
    }

    private void PopulateEncoders(string? selectedCode, IReadOnlyList<string>? availableOverride)
    {
        var available = availableOverride is { Count: > 0 } ? availableOverride : DxgiDisplay.DetectAvailableEncoders();
        string best = DxgiDisplay.BestAvailableEncoder(available);
        encoders.Items.Clear();
        foreach (string code in available)
        {
            bool isBest = string.Equals(code, best, StringComparison.OrdinalIgnoreCase);
            string label = code switch
            {
                "nvenc" => "NVIDIA NVENC（推奨・最軽負荷 / AV1・HEVC・H.264）",
                "amf" => isBest
                    ? "AMD AMF（このPCの推奨・GPU専用回路で低〜中負荷 / H.264）"
                    : "AMD AMF（GPU専用回路・低〜中負荷 / H.264）",
                "qsv" => isBest
                    ? "Intel Quick Sync（このPCの推奨・GPU専用回路で低負荷 / H.264）"
                    : "Intel Quick Sync（GPU専用回路・低負荷 / H.264）",
                _ => isBest
                    ? "CPU (H.264)（CPU負荷が高い・GPUエンコーダー非検出）"
                    : "CPU (H.264)（CPU負荷が最も高い・非推奨）"
            };
            encoders.Items.Add(new EncoderChoice(label, code));
        }
        encoders.SelectedItem = encoders.Items.Cast<EncoderChoice>().FirstOrDefault(choice => choice.Code == selectedCode)
            ?? encoders.Items[0];
        UpdateEncoderHint();
    }

    private void UpdateEncoderHint()
    {
        var codes = encoders.Items.Cast<EncoderChoice>().Select(choice => choice.Code).ToHashSet(StringComparer.OrdinalIgnoreCase);
        bool hasNvenc = codes.Contains("nvenc");
        bool hasAmf = codes.Contains("amf");
        bool hasQsv = codes.Contains("qsv");
        string code = (encoders.SelectedItem as EncoderChoice)?.Code ?? "cpu";

        string selectedNote = code switch
        {
            "nvenc" => "負荷の目安: 最も軽い（NVENC 専用回路を使用するため 3D GPU・CPU への影響最小、AV1 / HEVC / H.264 対応）。",
            "amf" => hasNvenc
                ? "負荷の目安: 低〜中（AMD GPU 専用メディアエンジン使用・H.264）。このPCでは NVIDIA NVENC の方が低負荷かつ AV1/HEVC 対応です。"
                : "負荷の目安: 低〜中（このPCでは最軽負荷 / AMD GPU 専用メディアエンジン使用）。※ NVIDIA GPU 非搭載のため NVENC・AV1/HEVC は無効（H.264 で自動配信）。",
            "qsv" => hasNvenc
                ? "負荷の目安: 低（Intel iGPU 専用回路使用・H.264）。このPCでは NVIDIA NVENC の方がゼロコピーで低遅延です。"
                : "負荷の目安: 低（このPCでは最軽負荷 / Intel iGPU 専用回路使用）。※ NVIDIA GPU 非搭載のため NVENC・AV1/HEVC は無効（H.264 で自動配信）。",
            _ => hasNvenc || hasAmf || hasQsv
                ? "負荷の目安: 最も高い（CPU のみで処理するため CPU 使用率・発熱が大きく、ゲームの FPS 低下に注意）。搭載 GPU エンコーダーの使用を推奨します。"
                : "負荷の目安: 最も高い（CPU のみで処理するため CPU 使用率・発熱大）。ハードウェア GPU エンコーダー非検出のため H.264 (CPU) で配信します。"
        };

        var ranking = new List<string> { "CPU（最重）" };
        if (hasAmf) ranking.Add(hasNvenc ? "AMD AMF" : "AMD AMF（推奨）");
        if (hasQsv) ranking.Add(hasNvenc || hasAmf ? "Intel QSV" : "Intel QSV（推奨）");
        if (hasNvenc) ranking.Add("NVIDIA NVENC（最軽・推奨）");

        encoderHint.Text = selectedNote + "\nこのPCで選択可能（負荷が高い順）: " + string.Join(" ＞ ", ranking);
    }

    private void UpdateAudioCheckboxLabel(string? sinkName, bool? desiredChecked = null)
    {
        mutePcSpeaker.Text = sinkName != null
            ? $"配信中はPCスピーカーから音を出さない（{sinkName} 使用）"
            : "配信中はPCスピーカーから音を出さない（Steam Streaming Speakers / VB-Cable が必要）";
        if (desiredChecked.HasValue)
            mutePcSpeaker.Checked = desiredChecked.Value && sinkName != null;
    }

    private async Task InitializeModeAsync()
    {
        if (await TryPollServiceAsync())
        {
            EnsureServiceUsbBridge();
            UpdateStatus();
            return;
        }
        StartHost();
        UpdateStatus();
    }

    private async Task RefreshTickAsync()
    {
        if (exiting || IsDisposed) return;
        if (!managingService && (serviceConnected || (runTask == null && ServiceInstaller.IsServiceRunning())))
        {
            await TryPollServiceAsync();
        }
        UpdateStatus();
    }

    private async Task<bool> TryPollServiceAsync()
    {
        if (pollingService) return serviceConnected;
        pollingService = true;
        try
        {
            var response = await ServiceIpcClient.TrySendAsync(new ServiceRequest("status"), timeoutMs: 800);
            if (exiting || changingServiceHost || IsDisposed) return serviceConnected;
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
                return true;
            }
            if (serviceConnected)
            {
                serviceConnected = false;
                serviceSnapshot = null;
                serviceSettingsSynced = false;
                StopServiceUsbBridge();
            }
            return false;
        }
        finally
        {
            pollingService = false;
        }
    }

    private void SyncControlsFromService(ServiceSnapshot snapshot)
    {
        bluetooth.Checked = snapshot.Settings.Bluetooth;
        video.Checked = snapshot.Settings.Video;
        auto1080pSingleMonitor.Checked = snapshot.Settings.Auto1080pSingleMonitor;
        PopulateAddresses(snapshot.Settings.Address, snapshot.LocalAddresses);
        PopulateMonitors(snapshot.Settings.MonitorId, snapshot.Monitors);
        PopulateEncoders(snapshot.Settings.Encoder, snapshot.AvailableEncoders);
        UpdateAudioCheckboxLabel(snapshot.VirtualAudioSinkName, snapshot.Settings.MutePcSpeaker);
        ffmpeg.Text = snapshot.FfmpegPath ?? HostStorage.MachineFfmpegPath;
    }

    private void EnsureServiceUsbBridge()
    {
        if (serviceUsbBridge != null) return;
        serviceUsbStop = new CancellationTokenSource();
        serviceUsbBridge = new UsbAdbBridge(47990, Log);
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

    private void PopulateAddresses(string? selected, IReadOnlyList<string>? overrideList)
    {
        addresses.Items.Clear();
        var automatically = new AddressChoice("自動（同じLANのIPv4）", null);
        addresses.Items.Add(automatically);
        var available = overrideList != null
            ? overrideList.Select(s => IPAddress.TryParse(s, out var parsed) ? parsed : null).Where(ip => ip != null).Cast<IPAddress>().ToArray()
            : HostNetwork.GetLocalAddresses().Where(address => !IPAddress.IsLoopback(address)).ToArray();
        foreach (var address in available) addresses.Items.Add(new AddressChoice(address.ToString(), address));
        addresses.SelectedItem = addresses.Items.Cast<AddressChoice>().FirstOrDefault(choice => choice.Address?.ToString() == selected && selected != null)
            ?? automatically;
    }

    private void PopulateMonitors(string? selectedId, IReadOnlyList<ServiceMonitorInfo>? overrideList)
    {
        monitors.Items.Clear();
        var primaryAuto = new MonitorChoice("プライマリモニター（自動）", null);
        monitors.Items.Add(primaryAuto);
        if (overrideList != null)
        {
            foreach (var monitor in overrideList) monitors.Items.Add(new MonitorChoice(monitor.Label, monitor.Id));
        }
        else
        {
            foreach (var monitor in DxgiDisplay.EnumerateMonitors())
                monitors.Items.Add(new MonitorChoice(monitor.Label, monitor.Id));
        }
        monitors.SelectedItem = monitors.Items.Cast<MonitorChoice>().FirstOrDefault(choice => choice.Id == selectedId && selectedId != null)
            ?? primaryAuto;
    }

    private ServiceSettings ReadServiceSettingsFromUi() => new()
    {
        Bluetooth = bluetooth.Checked,
        Video = video.Checked,
        Address = (addresses.SelectedItem as AddressChoice)?.Address?.ToString(),
        Encoder = ((EncoderChoice)encoders.SelectedItem!).Code,
        MonitorId = (monitors.SelectedItem as MonitorChoice)?.Id,
        MutePcSpeaker = mutePcSpeaker.Checked,
        Auto1080pSingleMonitor = auto1080pSingleMonitor.Checked,
        AutoStart = true
    };

    private async Task ToggleServiceAsync()
    {
        if (managingService || changingServiceHost || exiting) return;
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
            else
            {
                if (await RunElevatedSelfAsync("--uninstall-service"))
                {
                    serviceConnected = false;
                    serviceSnapshot = null;
                    serviceSettingsSynced = false;
                    StopServiceUsbBridge();
                    Log("Windows サービスを解除しました。一般ユーザーモードへ切り替えます。");
                    StartHost();
                }
            }
        }
        catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 1223)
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

    private async Task ToggleAsync()
    {
        if (stopping || exiting || changingServiceHost || managingService) return;
        if (serviceConnected)
        {
            changingServiceHost = true;
            UpdateStatus();
            try
            {
                if (serviceSnapshot?.Running == true)
                    await StopServiceHostAsync();
                else
                {
                    var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("start", Settings: ReadServiceSettingsFromUi()), timeoutMs: 5000);
                    if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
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
        else StartHost();
    }

    private async Task DisconnectAsync()
    {
        if (serviceConnected)
        {
            var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("disconnect"));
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
            var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("new_pin"));
            if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
            UpdateStatus();
            return;
        }
        host?.NewPin();
    }

    private void StartHost()
    {
        if (serviceConnected || runTask != null || exiting) return;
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
            if (!bluetooth.Checked) { ShowWindow(); UpdateStatus(); return; }
        }
        if (!videoReady && !bluetooth.Checked) return;

        string encoder = ((EncoderChoice)encoders.SelectedItem!).Code;
        try { new TraySettings(bluetooth.Checked, video.Checked, configured?.ToString(), executable, encoder, monitorId, mutePcSpeaker.Checked, auto1080pSingleMonitor.Checked).Save(); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException) { Log($"設定を保存できませんでした。{error.Message}"); }

        stop = new CancellationTokenSource();
        host = new HostRuntime(new HostOptions(videoReady ? address : null, executable, encoder, bluetooth.Checked, monitorId, mutePcSpeaker.Checked, configured == null,
            Auto1080pSingleMonitor: auto1080pSingleMonitor.Checked), Log,
            trustedDevices: trustedDevices);
        runTask = RunHostAsync(host, stop);
        UpdateStatus();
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
        var response = await ServiceIpcClient.TrySendAsync(new ServiceRequest("stop"), timeoutMs: 8000);
        if (response?.Snapshot is { } snapshot) serviceSnapshot = snapshot;
        if (response is { Ok: true, Snapshot: { Running: false, Stopping: false } } || !ServiceInstaller.IsServiceRunning())
            return true;

        string message = response?.Error ?? "配信と Bluetooth の待ち受けが停止したことを確認できませんでした。もう一度お試しください。";
        Log(message);
        MessageBox.Show(this, message, "待ち受けの停止", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        return false;
    }

    private void UpdateStatus()
    {
        if (IsDisposed) return;
        trayExit.Enabled = !exiting && !stopping && !changingServiceHost && !managingService;

        if (serviceConnected && serviceSnapshot is { } snap)
        {
            UpdateServiceModeUi(snap);
            return;
        }

        bool installed = ServiceInstaller.IsServiceInstalled();
        SetText(serviceStatus, installed
            ? "サービス導入済み（停止中・再接続待機）"
            : "一般ユーザーモード（UAC画面の操作にはサービス有効化が必要）");
        serviceStatus.ForeColor = Color.FromArgb(72, 92, 114);
        toggleService.Text = managingService ? "処理中…" : "サービスを有効化";
        toggleService.Enabled = !managingService && !exiting && download == null;

        var status = host?.Status;
        bool running = runTask != null;
        run.Text = trayRun.Text = stopping ? "停止中…" : running ? "待ち受けを停止" : "待ち受けを開始";
        run.Enabled = trayRun.Enabled = !stopping && !exiting && !managingService && download == null && (running || bluetooth.Checked || video.Checked);
        bool idle = !running && !stopping && download == null;
        bluetooth.Enabled = video.Enabled = idle;
        addresses.Enabled = monitors.Enabled = encoders.Enabled = ffmpeg.Enabled = browse.Enabled = mutePcSpeaker.Enabled = idle && video.Checked;
        auto1080pSingleMonitor.Enabled = idle && video.Checked;
        ffmpeg.ReadOnly = false;
        setupFfmpeg.Enabled = idle;
        setupFfmpeg.Text = download == null ? "セットアップ" : "取得中…";
        RefreshLocalViiperCache(force: false);
        SetText(gamepadStatus, cachedLocalViiperStatus);
        setupViiper.Enabled = download == null && !cachedLocalHasViiper;
        setupViiper.Text = download != null ? "取得中…" : cachedLocalHasViiper ? "VIIPER導入済み" : "VIIPER取得";
        openUsbIp.Visible = !cachedLocalHasUsbIp;
        UpdateListenerFields(running, status?.Video?.Address.ToString(), status?.Video?.Fingerprint, status?.Pin);
        UpdateAvailability(status?.Video?.Port, status?.BluetoothListening == true, status?.UsbDevices ?? 0);
        UpdateConnections(status?.StreamingClient, status?.BluetoothClient, running ? null : messages.LastOrDefault());
        UpdateApprovalUi(status?.Approval);
    }

    private void UpdateServiceModeUi(ServiceSnapshot snap)
    {
        string desktopNote = string.IsNullOrEmpty(snap.ActiveDesktop) ? "" : $" [{snap.ActiveDesktop}]";
        SetText(serviceStatus, snap.SecureDesktopCapable
            ? $"サービス稼働中（UAC・ロック画面対応 / プライベートLAN限定）{desktopNote}"
            : $"サービス接続中（権限不足: SYSTEM未取得）{desktopNote}");
        serviceStatus.ForeColor = snap.SecureDesktopCapable ? Color.FromArgb(20, 118, 60) : Color.FromArgb(168, 92, 0);
        toggleService.Text = managingService ? "処理中…" : "サービスを解除";
        toggleService.Enabled = !managingService && !changingServiceHost && !exiting && !snap.InstallingTool;

        bool running = snap.Running;
        bool busy = snap.Stopping || snap.InstallingTool || changingServiceHost || exiting || managingService;
        run.Text = trayRun.Text = snap.Stopping ? "停止中…" : running ? "待ち受けを停止" : "待ち受けを開始";
        run.Enabled = trayRun.Enabled = !busy && (running || bluetooth.Checked || video.Checked);
        bool idle = !running && !busy;
        bluetooth.Enabled = video.Enabled = idle;
        addresses.Enabled = monitors.Enabled = encoders.Enabled = mutePcSpeaker.Enabled = idle && video.Checked;
        auto1080pSingleMonitor.Enabled = idle && video.Checked;
        ffmpeg.ReadOnly = true;
        ffmpeg.Enabled = false;
        browse.Enabled = false;
        SetText(ffmpeg, snap.FfmpegReady ? (snap.FfmpegPath ?? HostStorage.MachineFfmpegPath) : "未導入（「セットアップ」でサービス領域へ取得）");
        setupFfmpeg.Enabled = !snap.InstallingTool && !snap.FfmpegReady;
        setupFfmpeg.Text = snap.InstallingTool && snap.InstallingLabel == "FFmpeg" ? "取得中…" : snap.FfmpegReady ? "導入済み" : "セットアップ";

        SetText(gamepadStatus, snap.ViiperStatus);
        setupViiper.Enabled = !snap.InstallingTool && !snap.ViiperReady;
        setupViiper.Text = snap.InstallingTool && snap.InstallingLabel == "VIIPER" ? "取得中…" : snap.ViiperReady ? "VIIPER導入済み" : "VIIPER取得";
        openUsbIp.Visible = !snap.UsbIpDriverInstalled;

        UpdateListenerFields(running, snap.VideoAddress, snap.Fingerprint, snap.Pin);
        UpdateAvailability(snap.VideoAddress == null ? null : snap.VideoPort,
            snap.BluetoothListening, serviceUsbBridge?.ConnectedCount ?? 0);
        UpdateConnections(snap.StreamingClient, snap.BluetoothClient, !running && snap.Logs.Count > 0 ? snap.Logs[^1] : null);
        UpdateApprovalUi(snap.Approval);
    }

    private void UpdateListenerFields(bool running, string? address, string? certFingerprint, string? currentPin)
    {
        trayDisconnect.Enabled = running;
        SetText(ip, address);
        SetText(fingerprint, certFingerprint);
        SetText(pin, currentPin);
        copyIp.Enabled = copyFingerprint.Enabled = renew.Enabled = address != null;
        copyPin.Enabled = currentPin != null;
    }

    private void UpdateAvailability(int? videoPort, bool bluetoothListening, int usbCount)
    {
        string videoState = videoPort == null ? "配信 停止中" : $"配信 待ち受け中（TCP {videoPort}）";
        string bluetoothState = bluetoothListening ? "RFCOMM 待ち受け中" : "RFCOMM 停止中";
        string usbState = usbCount > 0 ? $"    USB-C 準備完了（{usbCount}台）" : "";
        SetText(availability, $"{videoState}    {bluetoothState}{usbState}");
    }

    private void UpdateConnections(string? streamingClient, string? bluetoothClient, string? stoppedMessage)
    {
        if (stoppedMessage != null)
        {
            SetText(connection, stoppedMessage);
            return;
        }
        var connections = new List<string>();
        if (streamingClient != null) connections.Add($"配信接続済み  {streamingClient}");
        if (bluetoothClient != null) connections.Add($"RFCOMM 接続済み（{bluetoothClient}）");
        SetText(connection, connections.Count > 0 ? string.Join("    ", connections) : "接続先からの要求を待っています");
    }

    private void UpdateApprovalUi(HostApproval? approval)
    {
        if (approval is { } request)
        {
            string codeHint = request.ConfirmationCode is { Length: > 0 } code ? $" · 確認コード: {code}" : "";
            SetText(approvalText, $"{request.Device} が配信の承認を待っています{codeHint}");
            SetText(approve, request.RegistersDevice ? "承認して登録" : "承認");
            if (visibleRequest != request.Id && (!Visible || WindowState == FormWindowState.Minimized || !ContainsFocus))
            {
                string tip = request.ConfirmationCode is { Length: > 0 } c
                    ? $"確認コード: {c} — クリックして「承認して登録」を押してください。"
                    : "通知をクリックして承認画面を開いてください。";
                tray.ShowBalloonTip(5000, "Pocket Fitから配信の接続要求", tip, ToolTipIcon.Info);
            }
            visibleRequest = request.Id;
        }
        else
        {
            visibleRequest = null;
            SetText(approvalText, "");
            SetText(approve, "承認");
        }
        approve.Enabled = reject.Enabled = visibleRequest != null;
    }

    private async Task RespondAsync(bool accepted)
    {
        if (visibleRequest is { } id)
        {
            if (serviceConnected)
            {
                var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest(accepted ? "approve" : "reject", RequestId: id));
                if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
                if (resp is { Ok: false, Error: { Length: > 0 } err })
                    MessageBox.Show(this, err, "接続承認", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
            else
            {
                if (accepted) host?.Approve(id);
                else host?.Reject(id);
            }
        }
        UpdateStatus();
    }

    private void ChangeStartup()
    {
        if (updatingStartup) return;
        try { TraySettings.SetStartup(startup.Checked); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidOperationException or System.Security.SecurityException)
        {
            updatingStartup = true;
            startup.Checked = !startup.Checked;
            updatingStartup = false;
            MessageBox.Show(this, error.Message, "自動起動を設定できませんでした", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }

    private void BrowseFfmpeg()
    {
        using var dialog = new OpenFileDialog { Title = "ffmpeg.exe を選択", Filter = "FFmpeg (ffmpeg.exe)|ffmpeg.exe|実行ファイル (*.exe)|*.exe" };
        if (dialog.ShowDialog(this) == DialogResult.OK) ffmpeg.Text = dialog.FileName;
    }

    private async Task InstallFfmpegAsync()
    {
        if (serviceConnected)
        {
            var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("setup_ffmpeg"), timeoutMs: 5000);
            if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
            if (resp is { Ok: false, Error: { Length: > 0 } err })
                MessageBox.Show(this, err, "FFmpegのセットアップ", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            UpdateStatus();
            return;
        }

        using var progress = new CancellationTokenSource();
        download = progress;
        UpdateStatus();
        try
        {
            Log("FFmpegのWindows用ビルドを取得中です。");
            await FfmpegSetup.InstallAsync(FfmpegSetup.InstalledPath, progress.Token);
            ffmpeg.Text = FfmpegSetup.InstalledPath;
            video.Checked = true;
            Log("FFmpegをセットアップしました。「待ち受けを開始」を押すと配信を使えます。");
        }
        catch (OperationCanceledException) when (exiting) { }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or HttpRequestException or
                                          OperationCanceledException or System.ComponentModel.Win32Exception)
        {
            Log(error.Message);
            MessageBox.Show(this, error.Message, "FFmpegのセットアップ", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        finally
        {
            download = null;
            UpdateStatus();
        }
    }

    private async Task InstallViiperAsync()
    {
        if (serviceConnected)
        {
            var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("setup_viiper"), timeoutMs: 5000);
            if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
            if (resp is { Ok: false, Error: { Length: > 0 } err })
                MessageBox.Show(this, err, "VIIPERのセットアップ", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            UpdateStatus();
            return;
        }

        using var progress = new CancellationTokenSource();
        download = progress;
        UpdateStatus();
        try
        {
            Log("VIIPER (v0.9.0) を取得・検証中です。");
            await ViiperSetup.InstallAsync(ViiperEnvironment.InstalledPath, progress.Token);
            Log("VIIPER をセットアップしました。usbip-win2 ドライバ導入後に RFCOMM 接続すると仮想 Xbox 360 コントローラーが有効になります。");
        }
        catch (OperationCanceledException) when (exiting) { }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or HttpRequestException or OperationCanceledException)
        {
            Log(error.Message);
            MessageBox.Show(this, error.Message, "VIIPERのセットアップ", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        finally
        {
            download = null;
            RefreshLocalViiperCache(force: true);
            UpdateStatus();
        }
    }

    private void RefreshLocalViiperCache(bool force)
    {
        long now = Environment.TickCount64;
        if (!force && now < nextLocalViiperRefresh) return;
        nextLocalViiperRefresh = now + 3000;
        cachedLocalHasUsbIp = ViiperEnvironment.IsUsbIpDriverInstalled();
        cachedLocalHasViiper = ViiperEnvironment.FindExecutable() != null;
        cachedLocalViiperStatus = (cachedLocalHasUsbIp, cachedLocalHasViiper) switch
        {
            (true, true) => "準備完了（VIIPER + usbip-win2）",
            (false, true) => "usbip-win2 未導入（VIIPER 導入済み）",
            (true, false) => "VIIPER 未導入（usbip-win2 導入済み）",
            (false, false) => "未導入（VIIPER + usbip-win2 で XInput 対応）"
        };
    }

    private void OpenUsbIpDownload()
    {
        try
        {
            Process.Start(new ProcessStartInfo(ViiperEnvironment.UsbIpReleasesUrl) { UseShellExecute = true });
        }
        catch (Exception error) when (error is System.ComponentModel.Win32Exception or InvalidOperationException)
        {
            MessageBox.Show(this, $"ブラウザーを開けませんでした。次のURLを開いてください。\n{ViiperEnvironment.UsbIpReleasesUrl}",
                "usbip-win2 入手", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }
    }

    private void ShowTrustedDevices()
    {
        ShowWindow();
        using var dialog = new Form { Text = "登録済み端末", StartPosition = FormStartPosition.CenterParent,
            ClientSize = new Size(470, 290), MinimizeBox = false, ShowInTaskbar = false };
        var list = new ListBox { Dock = DockStyle.Fill, FormattingEnabled = true };
        list.Format += (_, e) =>
        {
            if (e.ListItem is TrustedDevice device) e.Value = $"{device.Name}  ·  {device.RegisteredAt:g} 登録";
        };
        var forget = NewButton("選択した端末の登録を解除");
        var footer = new FlowLayoutPanel { Dock = DockStyle.Bottom, AutoSize = true };
        footer.Controls.Add(forget);
        dialog.Controls.Add(list);
        dialog.Controls.Add(footer);
        list.SelectedIndexChanged += (_, _) => forget.Enabled = list.SelectedItem != null;

        bool Reload()
        {
            try
            {
                list.DataSource = serviceConnected && serviceSnapshot != null
                    ? serviceSnapshot.TrustedDevices.ToArray()
                    : trustedDevices.List().ToArray();
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                MessageBox.Show(dialog, error.Message, "登録済み端末", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                return false;
            }
            forget.Enabled = list.SelectedItem != null;
            return true;
        }

        forget.Click += async (_, _) =>
        {
            if (list.SelectedItem is not TrustedDevice device) return;
            try
            {
                if (serviceConnected)
                {
                    var resp = await ServiceIpcClient.TrySendAsync(new ServiceRequest("forget_device", KeyId: device.KeyId));
                    if (resp?.Snapshot != null) serviceSnapshot = resp.Snapshot;
                }
                else if (host != null) host.ForgetDevice(device.KeyId);
                else trustedDevices.Forget(device.KeyId);
                Reload();
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException)
            {
                MessageBox.Show(dialog, error.Message, "登録解除", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            }
        };
        if (Reload()) dialog.ShowDialog(this);
    }

    private void Copy(TextBox field)
    {
        if (field.Text.Length == 0) return;
        try { Clipboard.SetText(field.Text); }
        catch (System.Runtime.InteropServices.ExternalException) { Log("クリップボードにコピーできませんでした。"); }
    }

    private void Log(string message)
    {
        messages.Enqueue($"{DateTime.Now:HH:mm:ss}  {message}");
        while (messages.Count > 120) messages.TryDequeue(out _);
    }

    private void ShowLog()
    {
        ShowWindow();
        string text = serviceConnected && serviceSnapshot != null
            ? string.Join(Environment.NewLine, serviceSnapshot.Logs.Concat(messages))
            : string.Join(Environment.NewLine, messages);
        using var dialog = new Form { Text = "Pocket Fit Remote ログ", StartPosition = FormStartPosition.CenterParent,
            ClientSize = new Size(650, 350), MinimizeBox = false, ShowInTaskbar = false };
        dialog.Controls.Add(new TextBox { Dock = DockStyle.Fill, Multiline = true, ReadOnly = true,
            ScrollBars = ScrollBars.Vertical, Text = text });
        dialog.ShowDialog(this);
    }

    internal void RequestOpen()
    {
        try { BeginInvoke(ShowWindow); }
        catch (InvalidOperationException) { }
    }

    private void ShowWindow()
    {
        if (exiting || IsDisposed) return;
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Activate();
    }

    private async Task ExitAsync()
    {
        if (exiting || stopping || changingServiceHost || managingService) return;
        exiting = true;
        UpdateStatus();
        if ((serviceConnected || ServiceInstaller.IsServiceRunning()) && !await StopServiceHostAsync())
        {
            exiting = false;
            ShowWindow();
            UpdateStatus();
            return;
        }
        download?.Cancel();
        StopServiceUsbBridge();
        await StopHostAsync();
        Close();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!exiting && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
        }
        else
        {
            StopServiceUsbBridge();
            stop?.Cancel();
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            StopServiceUsbBridge();
            refresh.Dispose();
            tray.Visible = false;
            tray.Dispose();
            trayMenu.Dispose();
        }
        base.Dispose(disposing);
    }

    private void ToggleManual() => SetManualVisible(!showManual);

    private void SetManualVisible(bool visible)
    {
        showManual = visible;
        toggleManual.Text = visible ? "指紋・PINを隠す" : "指紋・PINを表示";
        foreach (var control in manualControls) control.Visible = visible;
    }

    private void AddManualField(TableLayoutPanel table, string text, Control field, Control action)
    {
        int row = table.RowCount++;
        var label = new Label { Text = text, AutoSize = true, Anchor = AnchorStyles.Left, Margin = new Padding(0, 4, 10, 4) };
        table.Controls.Add(label, 0, row);
        field.AccessibleName = text;
        table.Controls.Add(field, 1, row);
        table.Controls.Add(action, 2, row);
        manualControls.Add(label);
        manualControls.Add(field);
        manualControls.Add(action);
    }

    private static TableLayoutPanel CreatePanel(TableLayoutPanel page, string title)
    {
        var group = new GroupBox { Text = title, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
            Dock = DockStyle.Top, Padding = new Padding(12, 8, 12, 10), BackColor = Color.White,
            Margin = new Padding(0, 0, 0, 12) };
        var fields = new TableLayoutPanel { ColumnCount = 3, AutoSize = true, Dock = DockStyle.Top };
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        group.Controls.Add(fields);
        page.Controls.Add(group);
        return fields;
    }

    private static void AddField(TableLayoutPanel table, string text, Control field, Control? action = null)
    {
        int row = table.RowCount++;
        table.Controls.Add(new Label { Text = text, AutoSize = true, Anchor = AnchorStyles.Left,
            Margin = new Padding(0, 4, 10, 4) }, 0, row);
        field.AccessibleName = text;
        table.Controls.Add(field, 1, row);
        if (action != null) table.Controls.Add(action, 2, row);
        else table.SetColumnSpan(field, 2);
    }

    private static void AddWide(TableLayoutPanel table, Control control)
    {
        table.Controls.Add(control, 0, table.RowCount++);
        table.SetColumnSpan(control, 3);
    }

    private static FlowLayoutPanel Row(params Control[] children)
    {
        var row = new FlowLayoutPanel { AutoSize = true, WrapContents = false, Margin = Padding.Empty };
        row.Controls.AddRange(children);
        return row;
    }

    private static TextBox ReadOnlyField() => new() { ReadOnly = true, Dock = DockStyle.Fill };
    private static Button NewButton(string text) => new() { Text = text, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
        Padding = new Padding(4, 1, 4, 1) };

    private static void SetText(Control control, string? value)
    {
        value ??= "";
        if (control.Text != value) control.Text = value;
    }

    private sealed record AddressChoice(string Label, IPAddress? Address) { public override string ToString() => Label; }
    private sealed record MonitorChoice(string Label, string? Id) { public override string ToString() => Label; }
    private sealed record EncoderChoice(string Label, string Code) { public override string ToString() => Label; }
}
