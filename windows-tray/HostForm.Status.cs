using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed partial class HostForm
{
    private void UpdateStatus()
    {
        if (IsDisposed) return;
        bool uiVisible = IsWindowActiveForRefresh();
        trayExit.Enabled = !exiting && !stopping && !startingLocalHost && !changingServiceHost && !managingService;

        if (serviceConnected && serviceSnapshot is { } snap)
        {
            bool serviceRunning = snap.Running;
            bool serviceBusy = snap.Stopping || snap.InstallingTool || changingServiceHost || exiting || managingService;
            string runLabel = snap.Stopping ? "停止中…" : serviceRunning ? "待ち受けを停止" : "待ち受けを開始";
            bool canToggle = !serviceBusy && (serviceRunning || bluetooth.Checked || video.Checked);
            trayRun.Text = runLabel;
            trayRun.Enabled = canToggle;
            trayDisconnect.Enabled = serviceRunning;
            UpdateApprovalUi(snap.Approval);
            NotifyRemoteLockChange(snap.RemoteLocked, snap.RemoteLockInfo);
            if (!uiVisible) return;

            UpdateServiceModeUi(snap, runLabel, canToggle, serviceBusy);
            return;
        }

        var localStatus = host?.Status;
        bool localRunning = runTask != null;
        string localRunLabel = startingLocalHost ? "開始中…" : stopping ? "停止中…" : localRunning ? "待ち受けを停止" : "待ち受けを開始";
        bool canLocalToggle = !startingLocalHost && !stopping && !exiting && !managingService && download == null && (localRunning || bluetooth.Checked || video.Checked);
        trayRun.Text = localRunLabel;
        trayRun.Enabled = canLocalToggle;
        trayDisconnect.Enabled = localRunning;
        UpdateApprovalUi(localStatus?.Approval);
        NotifyRemoteLockChange(remoteAccess.IsLocked, BuildLocalRemoteLockInfo());
        if (!uiVisible) return;

        UpdateLocalModeUi(localStatus, localRunning, localRunLabel, canLocalToggle);
    }

    private void UpdateLocalModeUi(HostStatus? status, bool running, string runLabel, bool canToggle)
    {
        UiBuilder.SetText(versionLabel, $"v{appVersion}");
        bool installed = ServiceInstaller.IsServiceInstalled();
        UiBuilder.SetText(serviceStatus, installed
            ? "サービス導入済み（停止中・再接続待機）"
            : "一般ユーザーモード（UAC画面の操作にはサービス有効化が必要）");
        serviceStatus.ForeColor = UiBuilder.InkMuted;
        toggleService.Text = managingService ? "処理中…" : "サービスを有効化";
        toggleService.Enabled = !managingService && !startingLocalHost && !exiting && download == null;

        bool busy = startingLocalHost || stopping || exiting || managingService || download != null;
        bool idle = !running && !busy;
        ApplyRunControls(running, runLabel, canToggle, idle, busy);
        ffmpeg.ReadOnly = false;
        ffmpeg.Enabled = idle && video.Checked;
        browse.Enabled = idle && video.Checked;
        setupFfmpeg.Enabled = idle;
        setupFfmpeg.Text = download == null ? "セットアップ" : "取得中…";

        RefreshLocalViiperCache(force: false);
        UiBuilder.SetText(gamepadStatus, cachedLocalViiperStatus);
        setupViiper.Enabled = download == null && !cachedLocalHasViiper;
        setupViiper.Text = download != null ? "取得中…" : cachedLocalHasViiper ? "VIIPER導入済み" : "VIIPER取得";
        openUsbIp.Visible = !cachedLocalHasUsbIp;

        ApplyConnectionSummary(running, status?.Video?.Address.ToString(), status?.Video?.Port,
            status?.Video?.Fingerprint, status?.Pin, status?.BluetoothListening == true,
            status?.UsbDevices ?? 0, status?.StreamingClient, status?.BluetoothClient,
            running ? null : messages.LastOrDefault(), status?.Approval != null,
            status?.Video?.TailscaleAddress?.ToString());
        UpdateRemoteUi(remoteAccess.IsLocked, BuildLocalRemoteLockInfo(),
            remoteAccess.HasPin);
    }

    private string? BuildLocalRemoteLockInfo() =>
        remoteAccess.IsLocked && remoteAccess.LockedAt is { } lockedAt
            ? $"PIN認証の失敗が{remoteAccess.FailureCount}回に達し、{lockedAt:yyyy-MM-dd HH:mm}にロックしました。"
            : null;

    // インターネットモード（設計書 3.3/9.）：ウィンドウがトレイ格納中でも、
    // 遠隔接続がロック状態へ遷移した瞬間にバルーン通知を出す。
    private void NotifyRemoteLockChange(bool locked, string? lockInfo)
    {
        if (!modeInitialized) return;
        if (!remoteLockInitialized)
        {
            remoteLockInitialized = true;
            lastRemoteLocked = locked;
            return;
        }
        if (locked && !lastRemoteLocked)
        {
            string body = string.IsNullOrWhiteSpace(lockInfo)
                ? "PIN認証の失敗が5回に達し、遠隔接続をロックしました。ホスト側で解除するまで外出先からは接続できません（LANは利用可）。"
                : $"{lockInfo} ホスト側で解除するまで外出先からは接続できません（LANは利用可）。";
            tray.ShowBalloonTip(8000, "Pocket Fit Remote 遠隔接続ロック", body, ToolTipIcon.Warning);
        }
        lastRemoteLocked = locked;
    }

    // インターネットモード（設計書 3.3/9.）：遠隔接続 PIN の設定状態とロック状態を表示する。
    private void UpdateRemoteUi(bool locked, string? lockInfo, bool pinSet)
    {
        UiBuilder.SetText(remotePinState, pinSet
            ? "遠隔接続 PIN：設定済み"
            : "遠隔接続 PIN：未設定（外出先から接続するには設定が必要です）");
        UiBuilder.SetText(remoteLockLabel, locked
            ? (lockInfo ?? "遠隔接続はロックされています。ホスト側で解除してください。")
            : "");
        remoteLockLabel.Visible = locked;
        unlockRemoteBtn.Visible = locked;
    }

    private void UpdateServiceModeUi(ServiceSnapshot snap, string runLabel, bool canToggle, bool busy)
    {
        string versionText = !string.IsNullOrWhiteSpace(snap.WorkerVersion) &&
            !string.Equals(snap.WorkerVersion, appVersion, StringComparison.OrdinalIgnoreCase)
            ? $"UI v{appVersion} / Service v{snap.WorkerVersion}"
            : $"v{appVersion}";
        UiBuilder.SetText(versionLabel, versionText);
        string desktopNote = string.IsNullOrEmpty(snap.ActiveDesktop) ? "" : $" [{snap.ActiveDesktop}]";
        UiBuilder.SetText(serviceStatus, snap.SecureDesktopCapable
            ? $"サービス稼働中（UAC・ロック画面対応 / プライベートLAN限定）{desktopNote}"
            : $"サービス接続中（権限不足: SYSTEM未取得）{desktopNote}");
        serviceStatus.ForeColor = snap.SecureDesktopCapable ? UiBuilder.SuccessFg : UiBuilder.WarningFg;
        toggleService.Text = managingService ? "処理中…" : "サービスを解除";
        toggleService.Enabled = !managingService && !changingServiceHost && !exiting && !snap.InstallingTool;

        bool running = snap.Running;
        bool idle = !running && !busy;
        ApplyRunControls(running, runLabel, canToggle, idle, busy);
        ffmpeg.ReadOnly = true;
        ffmpeg.Enabled = false;
        browse.Enabled = false;
        UiBuilder.SetText(ffmpeg, snap.FfmpegReady ? (snap.FfmpegPath ?? HostStorage.MachineFfmpegPath) : "未導入（「セットアップ」でサービス領域へ取得）");
        setupFfmpeg.Enabled = !snap.InstallingTool && !snap.FfmpegReady;
        setupFfmpeg.Text = snap.InstallingTool && snap.InstallingLabel == ServiceToolLabels.Ffmpeg ? "取得中…" : snap.FfmpegReady ? "導入済み" : "セットアップ";

        UiBuilder.SetText(gamepadStatus, snap.ViiperStatus);
        setupViiper.Enabled = !snap.InstallingTool && !snap.ViiperReady;
        setupViiper.Text = snap.InstallingTool && snap.InstallingLabel == ServiceToolLabels.Viiper ? "取得中…" : snap.ViiperReady ? "VIIPER導入済み" : "VIIPER取得";
        openUsbIp.Visible = !snap.UsbIpDriverInstalled;

        ApplyConnectionSummary(running, snap.VideoAddress, snap.VideoAddress == null ? null : snap.VideoPort,
            snap.Fingerprint, snap.Pin, snap.BluetoothListening, serviceUsbBridge?.ConnectedCount ?? 0,
            snap.StreamingClient, snap.BluetoothClient,
            !running && snap.Logs.Count > 0 ? snap.Logs[^1] : null, snap.Approval != null, snap.TailscaleAddress);
        UpdateRemoteUi(snap.RemoteLocked, snap.RemoteLockInfo, snap.RemotePinSet);
    }

    private void ApplyRunControls(bool running, string runLabel, bool canToggle, bool idle, bool busy)
    {
        UiBuilder.SetText(run, runLabel);
        run.Enabled = canToggle;
        UiBuilder.ApplyTone(run, running ? ButtonTone.Danger : ButtonTone.Primary);
        disconnectBtn.Enabled = running;
        settingsLockHint.Visible = running;

        saveTuning.Enabled = !busy;
        bluetooth.Enabled = video.Enabled = idle;
        addresses.Enabled = monitors.Enabled = encoders.Enabled = mutePcSpeaker.Enabled = idle && video.Checked;
        auto1080pSingleMonitor.Enabled = idle && video.Checked;
        autoHotspot.Enabled = !busy && video.Checked && (addresses.SelectedItem as AddressChoice)?.Address == null;
    }

    private void ApplyConnectionSummary(bool running, string? address, int? videoPort,
        string? certFingerprint, string? currentPin, bool bluetoothListening, int usbCount,
        string? streamingClient, string? bluetoothClient, string? stoppedMessage, bool hasApproval,
        string? tailscaleAddress = null)
    {
        UiBuilder.SetText(ip, address);
        UiBuilder.SetText(tailscaleIp, tailscaleAddress);
        UiBuilder.SetText(fingerprint, certFingerprint);
        string? displayPin = currentPin ?? (serviceConnected && !isElevatedAdmin && address != null
            ? "（管理者権限で「新しいPIN」を押すと表示）"
            : null);
        UiBuilder.SetText(pin, displayPin);
        copyIp.Enabled = copyFingerprint.Enabled = renew.Enabled = address != null;
        copyTailscaleIp.Enabled = tailscaleAddress != null;
        copyPin.Enabled = currentPin != null;

        string videoState = videoPort == null ? "配信 停止中" : $"配信 待ち受け中 (TCP {videoPort})";
        string bluetoothState = bluetoothListening ? "RFCOMM 待ち受け中" : "RFCOMM 停止中";
        string usbState = usbCount > 0 ? $" · USB-C 準備完了 ({usbCount}台)" : "";
        UiBuilder.SetText(availability, $"{videoState} · {bluetoothState}{usbState}");

        if (stoppedMessage != null)
        {
            UiBuilder.SetText(connection, stoppedMessage);
        }
        else
        {
            var connections = new List<string>();
            if (streamingClient != null) connections.Add($"配信中: {streamingClient}");
            if (bluetoothClient != null) connections.Add($"RFCOMM: {bluetoothClient}");
            UiBuilder.SetText(connection, connections.Count > 0 ? string.Join("  /  ", connections) : "接続要求を待っています");
        }

        if (hasApproval)
        {
            UiBuilder.SetBadge(statusBadge, "承認待ち", UiBuilder.WarningBg, UiBuilder.WarningFg);
            UiBuilder.SetText(headerSubtitle, "確認コードを照合して上のバーから承認してください");
        }
        else if (streamingClient != null)
        {
            UiBuilder.SetBadge(statusBadge, "配信中", UiBuilder.InfoBg, UiBuilder.InfoFg);
            UiBuilder.SetText(headerSubtitle, $"接続中: {streamingClient}" + (usbCount > 0 ? $" · USB-C {usbCount}台" : ""));
        }
        else if (running)
        {
            UiBuilder.SetBadge(statusBadge, "待ち受け中", UiBuilder.SuccessBg, UiBuilder.SuccessFg);
            string addrPart = address != null ? $"IPv4 {address}" : "Bluetooth待機";
            UiBuilder.SetText(headerSubtitle, addrPart + (usbCount > 0 ? $" · USB-C 準備完了 ({usbCount}台)" : ""));
        }
        else
        {
            UiBuilder.SetBadge(statusBadge, "停止中", UiBuilder.NeutralBg, UiBuilder.NeutralFg);
            UiBuilder.SetText(headerSubtitle, serviceConnected ? "サービス待機中（「待ち受けを開始」で接続可能）" : "「待ち受けを開始」を押すと接続できます");
        }
    }

    private void UpdateApprovalUi(HostApproval? approval)
    {
        if (approval is { } request)
        {
            string key = request.Id != Guid.Empty
                ? request.Id.ToString("N")
                : $"{request.Device}|{request.RegistersDevice}|{request.ConfirmationCode}";
            string codeHint = request.ConfirmationCode is { Length: > 0 } code ? $"   確認コード: {code}" : "";
            UiBuilder.SetText(approvalText, $"{request.Device} が配信の承認を待っています{codeHint}");
            UiBuilder.SetText(approve, request.RegistersDevice ? "承認して登録" : "承認");
            if (visibleApprovalKey != key && (!Visible || WindowState == FormWindowState.Minimized || !ContainsFocus))
            {
                string tip = request.ConfirmationCode is { Length: > 0 } c
                    ? $"確認コード: {c} — クリックして「承認して登録」を押してください。"
                    : "通知をクリックして承認画面を開いてください。";
                tray.ShowBalloonTip(5000, "Pocket Fitから配信の接続要求", tip, ToolTipIcon.Info);
            }
            visibleApprovalKey = key;
            visibleRequestId = request.Id != Guid.Empty ? request.Id : null;
        }
        else
        {
            visibleApprovalKey = null;
            visibleRequestId = null;
            UiBuilder.SetText(approvalText, "");
            UiBuilder.SetText(approve, "承認");
        }
        bool pending = visibleApprovalKey != null;
        approve.Enabled = reject.Enabled = pending;
        if (approvalBanner.Visible != pending) approvalBanner.Visible = pending;
    }

    private void RefreshLocalViiperCache(bool force)
    {
        long now = Environment.TickCount64;
        if (!force && now < nextLocalViiperRefresh) return;
        nextLocalViiperRefresh = now + 3000;
        (cachedLocalHasUsbIp, cachedLocalHasViiper, cachedLocalViiperStatus) = ViiperEnvironment.GetStatus();
    }
}
