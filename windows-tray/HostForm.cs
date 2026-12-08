using System.ComponentModel;
using System.Diagnostics;
using PocketFit.Hosting;

namespace PocketFit.Tray;

[DesignerCategory("Code")]
internal sealed partial class HostForm : Form
{
    private const int RefreshIntervalVisibleMs = 350;
    private const int RefreshIntervalHiddenMs = 2000;

    private readonly NotifyIcon tray;
    private readonly ContextMenuStrip trayMenu;
    private readonly ToolStripMenuItem trayRun = new("待ち受けを開始");
    private readonly ToolStripMenuItem trayDisconnect = new("接続を切断");
    private readonly ToolStripMenuItem trayExit = new("終了");
    private readonly System.Windows.Forms.Timer refresh = new() { Interval = RefreshIntervalVisibleMs };
    private readonly BinaryUpdateWatcher binaryWatcher;
    private readonly MobileHotspot hotspot;
    private readonly LogRingBuffer messages = new();
    private readonly CheckBox bluetooth = new() { Text = "Bluetooth入力（RFCOMM）", AutoSize = true };
    private readonly CheckBox video = new() { Text = "画面と音声の配信", AutoSize = true };
    private readonly CheckBox autoHotspot = new() { Text = "配信の待ち受けに合わせてモバイル ホットスポットを起動する", AutoSize = true };
    private readonly CheckBox mutePcSpeaker = new() { Text = "配信中はPCスピーカーから音を出さない", AutoSize = true };
    private readonly CheckBox auto1080pSingleMonitor = new() { Text = "画面が1枚のときは配信中だけ1080pに切り替える", AutoSize = true };
    private readonly CheckBox startup = new() { Text = "Windowsにサインインしたとき自動起動", AutoSize = true };
    private readonly ComboBox addresses = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly ComboBox monitors = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly ComboBox encoders = new() { DropDownStyle = ComboBoxStyle.DropDownList, Dock = DockStyle.Fill };
    private readonly TextBox ffmpeg = new() { Dock = DockStyle.Fill };
    private readonly TextBox ip = UiBuilder.ReadOnlyField();
    private readonly TextBox pin = UiBuilder.ReadOnlyField();
    private readonly TextBox fingerprint = UiBuilder.ReadOnlyField();
    private readonly string appVersion = TrayHelpers.AppVersion;
    private readonly Label versionLabel = new() { AutoSize = true, ForeColor = Color.FromArgb(92, 110, 130) };
    private readonly Label serviceStatus = new() { AutoSize = true, ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label connection = new() { AutoSize = true };
    private readonly Label availability = new() { AutoSize = true };
    private readonly Label gamepadStatus = new() { AutoSize = true, ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label encoderHint = new() { AutoSize = true, MaximumSize = new Size(590, 0), ForeColor = Color.FromArgb(72, 92, 114) };
    private readonly Label pairingHint = new()
    {
        AutoSize = true,
        MaximumSize = new Size(590, 0),
        ForeColor = Color.FromArgb(72, 92, 114),
        Text = "Pocket Fitで「PCを探す」または接続を押すと、下の「承認して登録」だけで完了します（PIN不要・2回目以降は自動接続）。"
    };
    private readonly Label approvalText = new() { AutoSize = true, MaximumSize = new Size(590, 0), ForeColor = Color.FromArgb(16, 94, 156) };
    private readonly Button toggleService = UiBuilder.NewButton("サービスを有効化");
    private readonly Button run = UiBuilder.NewButton("待ち受けを開始");
    private readonly Button browse = UiBuilder.NewButton("参照…");
    private readonly Button setupFfmpeg = UiBuilder.NewButton("セットアップ");
    private readonly Button setupViiper = UiBuilder.NewButton("VIIPER取得");
    private readonly Button openUsbIp = UiBuilder.NewButton("usbip-win2入手");
    private readonly Button toggleManual = UiBuilder.NewButton("指紋・PINを表示");
    private readonly Button renew = UiBuilder.NewButton("新しいPIN");
    private readonly Button copyPin = UiBuilder.NewButton("コピー");
    private readonly Button copyIp = UiBuilder.NewButton("コピー");
    private readonly Button copyFingerprint = UiBuilder.NewButton("コピー");
    private readonly Button approve = UiBuilder.NewButton("承認");
    private readonly Button reject = UiBuilder.NewButton("拒否");
    private readonly List<Control> manualControls = [];
    private readonly TrustedDevices trustedDevices = new();
    private readonly bool isElevatedAdmin = ServiceIpcServer.IsCurrentProcessElevatedAdmin();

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
    private bool startingLocalHost;
    private string? visibleApprovalKey;
    private Guid? visibleRequestId;
    private bool exiting, restarting, updatingStartup, stopping, showManual;
    private long nextLocalViiperRefresh;
    private string cachedLocalViiperStatus = "";
    private bool cachedLocalHasViiper;
    private bool cachedLocalHasUsbIp;

    public HostForm(bool minimized)
    {
        hotspot = new MobileHotspot(Log);
        binaryWatcher = new BinaryUpdateWatcher(Environment.ProcessPath ?? Application.ExecutablePath);
        Text = $"Pocket Fit Remote v{appVersion}";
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
        trayMenu.Items.Add("ログを表示", null, async (_, _) => await ShowLogAsync());
        trayMenu.Items.Add(new ToolStripSeparator());
        trayMenu.Items.Add(trayExit);
        trayExit.Click += async (_, _) => await ExitAsync();
        tray = new NotifyIcon { Text = $"Pocket Fit Remote v{appVersion}", Icon = Icon, ContextMenuStrip = trayMenu, Visible = true };
        tray.MouseClick += (_, e) => { if (e.Button == MouseButtons.Left) ShowWindow(); };
        tray.BalloonTipClicked += (_, _) => ShowWindow();

        BuildLayout();
        LoadSettings();
        WireEvents();
        Shown += async (_, _) =>
        {
            if (minimized) Hide();
            await InitializeModeAsync();
            UpdateRefreshInterval();
            refresh.Start();
        };
        UpdateStatus();
    }

    private void WireEvents()
    {
        toggleService.Click += async (_, _) => await ToggleServiceAsync();
        run.Click += async (_, _) => await ToggleAsync();
        trayRun.Click += async (_, _) => await ToggleAsync();
        trayDisconnect.Click += async (_, _) => await DisconnectAsync();
        browse.Click += (_, _) => BrowseFfmpeg();
        setupFfmpeg.Click += async (_, _) => await InstallFfmpegAsync();
        setupViiper.Click += async (_, _) => await InstallViiperAsync();
        openUsbIp.Click += (_, _) => OpenUsbIpDownload();
        toggleManual.Click += (_, _) => SetManualVisible(!showManual);
        renew.Click += async (_, _) => await NewPinAsync();
        copyIp.Click += (_, _) => Copy(ip);
        copyPin.Click += (_, _) => Copy(pin);
        copyFingerprint.Click += (_, _) => Copy(fingerprint);
        approve.Click += async (_, _) => await RespondAsync(true);
        reject.Click += async (_, _) => await RespondAsync(false);
        video.CheckedChanged += (_, _) => UpdateStatus();
        addresses.SelectionChangeCommitted += (_, _) => UpdateStatus();
        autoHotspot.CheckedChanged += (_, _) => ChangeHotspotSetting();
        bluetooth.CheckedChanged += (_, _) => UpdateStatus();
        encoders.SelectedIndexChanged += (_, _) => UpdateEncoderHint();
        startup.CheckedChanged += (_, _) => ChangeStartup();
        refresh.Tick += async (_, _) => await RefreshTickAsync();
        VisibleChanged += (_, _) => OnVisibilityOrStateChanged();
        Resize += (_, _) => OnVisibilityOrStateChanged();
    }

    private void BuildLayout()
    {
        var page = new TableLayoutPanel { ColumnCount = 1, Dock = DockStyle.Top, AutoSize = true, Padding = new Padding(20, 14, 20, 14) };
        page.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        var scroll = new Panel { Dock = DockStyle.Fill, AutoScroll = true };
        scroll.Controls.Add(page);
        Controls.Add(scroll);

        var title = new Label
        {
            Text = "Pocket Fit Remote",
            AutoSize = true,
            Font = new Font(Font.FontFamily, 21f, FontStyle.Bold),
            ForeColor = Color.FromArgb(27, 47, 70),
            Margin = new Padding(0, 2, 10, 12)
        };
        versionLabel.Text = $"v{appVersion}";
        versionLabel.Margin = new Padding(0, 14, 0, 12);
        page.Controls.Add(UiBuilder.Row(title, versionLabel));

        var settings = UiBuilder.CreatePanel(page, "待ち受け設定");
        UiBuilder.AddField(settings, "UAC・ロック画面", serviceStatus, toggleService);
        UiBuilder.AddWide(settings, UiBuilder.Row(bluetooth, video));
        UiBuilder.AddField(settings, "PCのIPv4", addresses);
        UiBuilder.AddField(settings, "配信モニター", monitors);
        UiBuilder.AddWide(settings, auto1080pSingleMonitor);
        UiBuilder.AddWide(settings, autoHotspot);
        UiBuilder.AddField(settings, "FFmpeg", ffmpeg, UiBuilder.Row(browse, setupFfmpeg));
        UiBuilder.AddField(settings, "エンコーダー", encoders);
        UiBuilder.AddWide(settings, encoderHint);
        UiBuilder.AddWide(settings, mutePcSpeaker);
        UiBuilder.AddField(settings, "仮想Xbox 360", gamepadStatus, UiBuilder.Row(setupViiper, openUsbIp));
        UiBuilder.AddWide(settings, UiBuilder.Row(run, startup));

        var clients = UiBuilder.CreatePanel(page, "Pocket Fitから接続");
        approvalText.Font = new Font(Font, FontStyle.Bold);
        UiBuilder.AddWide(clients, availability);
        UiBuilder.AddWide(clients, pairingHint);
        UiBuilder.AddField(clients, "配信先のIPv4", ip, UiBuilder.Row(copyIp, toggleManual));
        AddManualField(clients, "SHA-256 指紋", fingerprint, copyFingerprint);
        AddManualField(clients, "配信PIN", pin, UiBuilder.Row(copyPin, renew));
        SetManualVisible(false);
        UiBuilder.AddWide(clients, connection);
        UiBuilder.AddWide(clients, approvalText);
        var disconnect = UiBuilder.NewButton("接続を切断");
        disconnect.Click += async (_, _) => await DisconnectAsync();
        var log = UiBuilder.NewButton("ログを表示");
        log.Click += async (_, _) => await ShowLogAsync();
        var registered = UiBuilder.NewButton("登録済み端末");
        registered.Click += (_, _) => ShowTrustedDevices();
        UiBuilder.AddWide(clients, UiBuilder.Row(approve, reject, registered, disconnect, log));
        AddTuningSettings(page);
    }

    private void AddManualField(TableLayoutPanel table, string text, Control field, Control action)
    {
        var label = UiBuilder.AddField(table, text, field, action);
        manualControls.Add(label);
        manualControls.Add(field);
        manualControls.Add(action);
    }

    private void SetManualVisible(bool visible)
    {
        showManual = visible;
        toggleManual.Text = visible ? "指紋・PINを隠す" : "指紋・PINを表示";
        foreach (var control in manualControls) control.Visible = visible;
    }

    private async Task RefreshTickAsync()
    {
        if (exiting || restarting || IsDisposed) return;
        UpdateRefreshInterval();
        if (!managingService && (serviceConnected || (runTask == null && ServiceInstaller.IsServiceRunning())))
        {
            await TryPollServiceAsync();
        }
        else if (!serviceConnected && runTask != null && !stopping)
        {
            await hotspot.SetRequestedAsync(autoHotspot.Checked && video.Checked &&
                (addresses.SelectedItem as AddressChoice)?.Address == null);
        }
        MaybeCheckForUpdatedBinary(force: false);
        UpdateStatus();
        UpdateRefreshInterval();
    }

    private void Copy(TextBox field)
    {
        if (field.Text.Length == 0) return;
        try { Clipboard.SetText(field.Text); }
        catch (System.Runtime.InteropServices.ExternalException) { Log("クリップボードにコピーできませんでした。"); }
    }

    private void Log(string message) => messages.Append(message);

    internal void RequestOpen()
    {
        try { BeginInvoke(ShowWindow); }
        catch (InvalidOperationException) { }
    }

    internal void RequestCloseForReplace()
    {
        try { BeginInvoke(CloseForReplace); }
        catch (InvalidOperationException) { }
    }

    private async void CloseForReplace()
    {
        if (IsDisposed || exiting) return;
        exiting = true;
        refresh.Stop();
        download?.Cancel();
        StopServiceUsbBridge();
        stop?.Cancel();
        await hotspot.SetRequestedAsync(false);
        Close();
    }

    private bool IsWindowActiveForRefresh() => Visible && WindowState != FormWindowState.Minimized;

    private void UpdateRefreshInterval()
    {
        if (IsDisposed) return;
        bool fast = IsWindowActiveForRefresh() || visibleApprovalKey != null || managingService || changingServiceHost
            || stopping || (serviceSnapshot?.InstallingTool == true);
        int desired = fast ? RefreshIntervalVisibleMs : RefreshIntervalHiddenMs;
        if (refresh.Interval != desired) refresh.Interval = desired;
    }

    private void OnVisibilityOrStateChanged()
    {
        if (exiting || restarting || IsDisposed) return;
        UpdateRefreshInterval();
        if (IsWindowActiveForRefresh())
        {
            UpdateStatus();
            if (refresh.Enabled) _ = RefreshTickAsync();
        }
    }

    private void MaybeCheckForUpdatedBinary(bool force)
    {
        if (restarting || exiting || managingService || changingServiceHost || runTask != null) return;
        if (!binaryWatcher.HasUpdatedBinary(force) || string.IsNullOrWhiteSpace(binaryWatcher.ExecutablePath)) return;

        restarting = true;
        try
        {
            string args = IsWindowActiveForRefresh() ? "--replace" : "--replace --minimized";
            Process.Start(new ProcessStartInfo(binaryWatcher.ExecutablePath, args) { UseShellExecute = false });
            CloseForReplace();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.ComponentModel.Win32Exception)
        {
            restarting = false;
            Log($"更新後のトレイ再起動に失敗しました: {ex.Message}");
        }
    }

    private void ShowWindow()
    {
        if (exiting || IsDisposed) return;
        Show();
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Activate();
        OnVisibilityOrStateChanged();
    }

    private async Task ExitAsync()
    {
        if (exiting || stopping || startingLocalHost || changingServiceHost || managingService) return;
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
        await hotspot.SetRequestedAsync(false);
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
}
