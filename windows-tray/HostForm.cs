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
    private readonly TextBox tailscaleIp = UiBuilder.ReadOnlyField();
    private readonly TextBox pin = UiBuilder.ReadOnlyField();
    private readonly TextBox fingerprint = UiBuilder.ReadOnlyField();
    private readonly string appVersion = TrayHelpers.AppVersion;
    private readonly Label versionLabel = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    private readonly Label statusBadge = UiBuilder.CreateBadge("停止中");
    private readonly Label headerSubtitle = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    private readonly Label serviceStatus = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    private readonly Label settingsLockHint = new()
    {
        AutoSize = true,
        ForeColor = UiBuilder.InkMuted,
        Text = "※ 配信設定を変更するときは上の「待ち受けを停止」を押してください。",
        Visible = false
    };
    private readonly Label connection = new() { AutoSize = true, ForeColor = UiBuilder.InkPrimary };
    private readonly Label availability = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    // インターネットモード（設計書 3.2/3.3/9.）：遠隔接続の状態表示と操作。
    private readonly Label remotePinState = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    private readonly Label remoteLockLabel = new() { AutoSize = true, MaximumSize = new Size(580, 0), ForeColor = UiBuilder.WarningFg, Visible = false };
    private readonly Label gamepadStatus = new() { AutoSize = true, ForeColor = UiBuilder.InkMuted };
    private readonly Label encoderHint = new() { AutoSize = true, MaximumSize = new Size(580, 0), ForeColor = UiBuilder.InkMuted };
    private readonly Label pairingHint = new()
    {
        AutoSize = true,
        MaximumSize = new Size(580, 0),
        ForeColor = UiBuilder.InkMuted,
        Text = "Pocket Fitで「PCを探す」または接続を押すと、上部に確認コード付きの承認バーが出ます（PIN不要・2回目以降は自動接続）。"
    };
    private readonly Label approvalText = new() { AutoSize = true, MaximumSize = new Size(460, 0), ForeColor = UiBuilder.InfoFg };
    private readonly Panel approvalBanner = new() { Dock = DockStyle.Top, AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, BackColor = UiBuilder.BannerBg, Padding = new Padding(16, 10, 16, 10), Visible = false };
    private readonly Button toggleService = UiBuilder.NewButton("サービスを有効化");
    private readonly Button run = UiBuilder.NewButton("待ち受けを開始", ButtonTone.Primary);
    private readonly Button disconnectBtn = UiBuilder.NewButton("切断");
    private readonly Button browse = UiBuilder.NewButton("参照…");
    private readonly Button setupFfmpeg = UiBuilder.NewButton("セットアップ");
    private readonly Button setupViiper = UiBuilder.NewButton("VIIPER取得");
    private readonly Button openUsbIp = UiBuilder.NewButton("usbip-win2入手");
    private readonly Button toggleManual = UiBuilder.NewButton("指紋・PINを表示");
    private readonly Button renew = UiBuilder.NewButton("新しいPIN");
    private readonly Button copyPin = UiBuilder.NewButton("コピー");
    private readonly Button copyIp = UiBuilder.NewButton("コピー");
    private readonly Button copyTailscaleIp = UiBuilder.NewButton("コピー");
    private readonly Button copyFingerprint = UiBuilder.NewButton("コピー");
    private readonly Button setRemotePinBtn = UiBuilder.NewButton("遠隔接続 PIN を設定");
    private readonly Button unlockRemoteBtn = UiBuilder.NewButton("遠隔接続ロックを解除", ButtonTone.Danger);
    private readonly Button approve = UiBuilder.NewButton("承認して登録", ButtonTone.Primary);
    private readonly Button reject = UiBuilder.NewButton("拒否", ButtonTone.Danger);
    private readonly List<Control> manualControls = [];
    private readonly TrustedDevices trustedDevices = new();
    private readonly RemoteAccessStore remoteAccess = new(HostNetwork.DataDirectory);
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
    private bool lastRemoteLocked;
    private bool remoteLockInitialized;
    private bool modeInitialized;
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
        ClientSize = new Size(700, 560);
        MinimumSize = new Size(620, 500);
        BackColor = UiBuilder.CanvasBg;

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
            modeInitialized = true;
            UpdateStatus();
            UpdateRefreshInterval();
            refresh.Start();
        };
        UpdateStatus();
    }

    private void WireEvents()
    {
        toggleService.Click += async (_, _) => await ToggleServiceAsync();
        run.Click += async (_, _) => await ToggleAsync();
        disconnectBtn.Click += async (_, _) => await DisconnectAsync();
        trayRun.Click += async (_, _) => await ToggleAsync();
        trayDisconnect.Click += async (_, _) => await DisconnectAsync();
        browse.Click += (_, _) => BrowseFfmpeg();
        setupFfmpeg.Click += async (_, _) => await InstallFfmpegAsync();
        setupViiper.Click += async (_, _) => await InstallViiperAsync();
        openUsbIp.Click += (_, _) => OpenUsbIpDownload();
        toggleManual.Click += (_, _) => SetManualVisible(!showManual);
        renew.Click += async (_, _) => await NewPinAsync();
        copyIp.Click += (_, _) => Copy(ip);
        copyTailscaleIp.Click += (_, _) => Copy(tailscaleIp);
        copyPin.Click += (_, _) => Copy(pin);
        copyFingerprint.Click += (_, _) => Copy(fingerprint);
        setRemotePinBtn.Click += async (_, _) => await SetRemotePinAsync();
        unlockRemoteBtn.Click += async (_, _) => await UnlockRemoteAsync();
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
        var tabs = new TabControl
        {
            Dock = DockStyle.Fill,
            Padding = new Point(14, 6)
        };

        // Tab 1: ホーム（接続・端末）
        var homeTab = UiBuilder.CreateTabPage("ホーム", out var homePage);
        var statusCard = UiBuilder.CreatePanel(homePage, "接続ステータス");
        UiBuilder.AddField(statusCard, "待ち受け", availability);
        UiBuilder.AddField(statusCard, "接続中", connection);
        UiBuilder.AddField(statusCard, "配信先 IPv4", ip, UiBuilder.Row(copyIp, toggleManual));
        UiBuilder.AddField(statusCard, "Tailscale IP", tailscaleIp, UiBuilder.Row(copyTailscaleIp));
        AddManualField(statusCard, "SHA-256 指紋", fingerprint, copyFingerprint);
        AddManualField(statusCard, "配信 PIN", pin, UiBuilder.Row(copyPin, renew));
        SetManualVisible(false);
        UiBuilder.AddWide(statusCard, pairingHint);

        // インターネットモード（設計書 9.）：遠隔接続の PIN とロック状態。
        var remoteCard = UiBuilder.CreatePanel(homePage, "遠隔接続（インターネットモード）");
        UiBuilder.AddWide(remoteCard, remotePinState);
        UiBuilder.AddWide(remoteCard, UiBuilder.Row(setRemotePinBtn, unlockRemoteBtn));
        UiBuilder.AddWide(remoteCard, remoteLockLabel);

        var toolsCard = UiBuilder.CreatePanel(homePage, "管理・診断");
        var registeredBtn = UiBuilder.NewButton("登録済み端末");
        registeredBtn.Click += (_, _) => ShowTrustedDevices();
        var logBtn = UiBuilder.NewButton("ログを表示");
        logBtn.Click += async (_, _) => await ShowLogAsync();
        UiBuilder.AddWide(toolsCard, UiBuilder.Row(registeredBtn, logBtn));
        tabs.TabPages.Add(homeTab);

        // Tab 2: 配信・入力設定
        var streamTab = UiBuilder.CreateTabPage("配信・入力設定", out var streamPage);
        var streamCard = UiBuilder.CreatePanel(streamPage, "配信とエンコーダー");
        UiBuilder.AddWide(streamCard, settingsLockHint);
        UiBuilder.AddWide(streamCard, UiBuilder.Row(video, bluetooth));
        UiBuilder.AddField(streamCard, "PCのIPv4", addresses);
        UiBuilder.AddField(streamCard, "配信モニター", monitors);
        UiBuilder.AddField(streamCard, "エンコーダー", encoders);
        UiBuilder.AddWide(streamCard, encoderHint);
        UiBuilder.AddWide(streamCard, auto1080pSingleMonitor);
        UiBuilder.AddWide(streamCard, mutePcSpeaker);
        UiBuilder.AddWide(streamCard, autoHotspot);
        UiBuilder.AddWide(streamCard, startup);
        tabs.TabPages.Add(streamTab);

        // Tab 3: セットアップ（初回導入・常駐）
        var setupTab = UiBuilder.CreateTabPage("セットアップ", out var setupPage);
        var envCard = UiBuilder.CreatePanel(setupPage, "サービス・外部ツール");
        UiBuilder.AddField(envCard, "UAC・ロック画面", serviceStatus, toggleService);
        UiBuilder.AddField(envCard, "FFmpeg", ffmpeg, UiBuilder.Row(browse, setupFfmpeg));
        UiBuilder.AddField(envCard, "仮想Xbox 360", gamepadStatus, UiBuilder.Row(setupViiper, openUsbIp));
        tabs.TabPages.Add(setupTab);

        // Tab 4: 詳細調整
        var tuningTab = UiBuilder.CreateTabPage("詳細調整", out var tuningPage);
        AddTuningSettings(tuningPage);
        tabs.TabPages.Add(tuningTab);

        // Approval banner (only visible when a device is waiting for approval)
        approvalBanner.Paint += (_, e) =>
        {
            using var pen = new Pen(UiBuilder.BannerBorder);
            e.Graphics.DrawLine(pen, 0, approvalBanner.Height - 1, approvalBanner.Width, approvalBanner.Height - 1);
        };
        approvalText.Font = new Font(Font, FontStyle.Bold);
        var bannerLayout = new TableLayoutPanel { ColumnCount = 2, Dock = DockStyle.Top, AutoSize = true, BackColor = Color.Transparent, Margin = Padding.Empty };
        bannerLayout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        bannerLayout.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        bannerLayout.Controls.Add(approvalText, 0, 0);
        bannerLayout.Controls.Add(UiBuilder.Row(approve, reject), 1, 0);
        approvalBanner.Controls.Add(bannerLayout);

        // Persistent top header bar
        var header = new Panel
        {
            Dock = DockStyle.Top,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            BackColor = UiBuilder.HeaderBg,
            Padding = new Padding(16, 12, 16, 10)
        };
        header.Paint += (_, e) =>
        {
            using var pen = new Pen(UiBuilder.CardBorder);
            e.Graphics.DrawLine(pen, 0, header.Height - 1, header.Width, header.Height - 1);
        };
        var headerGrid = new TableLayoutPanel { ColumnCount = 2, Dock = DockStyle.Top, AutoSize = true, BackColor = Color.Transparent, Margin = Padding.Empty };
        headerGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        headerGrid.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));

        var title = new Label
        {
            Text = "Pocket Fit Remote",
            AutoSize = true,
            Font = new Font(Font.FontFamily, 15f, FontStyle.Bold),
            ForeColor = UiBuilder.InkPrimary,
            Margin = new Padding(0, 0, 6, 0)
        };
        versionLabel.Text = $"v{appVersion}";
        versionLabel.Margin = new Padding(0, 6, 6, 0);
        headerSubtitle.Margin = new Padding(2, 4, 0, 0);

        var titleStack = new TableLayoutPanel { ColumnCount = 1, AutoSize = true, Dock = DockStyle.Fill, Margin = Padding.Empty };
        titleStack.Controls.Add(UiBuilder.Row(title, versionLabel, statusBadge), 0, 0);
        titleStack.Controls.Add(headerSubtitle, 0, 1);

        var headerActions = UiBuilder.Row(run, disconnectBtn);
        headerActions.Anchor = AnchorStyles.Right;
        headerActions.Margin = new Padding(8, 6, 0, 0);

        headerGrid.Controls.Add(titleStack, 0, 0);
        headerGrid.Controls.Add(headerActions, 1, 0);
        header.Controls.Add(headerGrid);

        // Dock order: Fill first, then Top banners from bottom to top.
        Controls.Add(tabs);
        Controls.Add(approvalBanner);
        Controls.Add(header);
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
