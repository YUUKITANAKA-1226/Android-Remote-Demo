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
            if (!uiVisible)
            {
                bool serviceRunning = snap.Running;
                bool serviceBusy = snap.Stopping || snap.InstallingTool || changingServiceHost || exiting || managingService;
                trayRun.Text = snap.Stopping ? "停止中…" : serviceRunning ? "待ち受けを停止" : "待ち受けを開始";
                trayRun.Enabled = !serviceBusy && (serviceRunning || bluetooth.Checked || video.Checked);
                trayDisconnect.Enabled = serviceRunning;
                UpdateApprovalUi(snap.Approval);
                return;
            }
            UpdateServiceModeUi(snap);
            return;
        }

        if (!uiVisible)
        {
            var localStatus = host?.Status;
            bool localRunning = runTask != null;
            trayRun.Text = startingLocalHost ? "開始中…" : stopping ? "停止中…" : localRunning ? "待ち受けを停止" : "待ち受けを開始";
            trayRun.Enabled = !startingLocalHost && !stopping && !exiting && !managingService && download == null && (localRunning || bluetooth.Checked || video.Checked);
            trayDisconnect.Enabled = localRunning;
            UpdateApprovalUi(localStatus?.Approval);
            return;
        }

        UiBuilder.SetText(versionLabel, $"v{appVersion}");
        bool installed = ServiceInstaller.IsServiceInstalled();
        UiBuilder.SetText(serviceStatus, installed
            ? "サービス導入済み（停止中・再接続待機）"
            : "一般ユーザーモード（UAC画面の操作にはサービス有効化が必要）");
        serviceStatus.ForeColor = Color.FromArgb(72, 92, 114);
        toggleService.Text = managingService ? "処理中…" : "サービスを有効化";
        toggleService.Enabled = !managingService && !startingLocalHost && !exiting && download == null;

        var status = host?.Status;
        bool running = runTask != null;
        run.Text = trayRun.Text = startingLocalHost ? "開始中…" : stopping ? "停止中…" : running ? "待ち受けを停止" : "待ち受けを開始";
        run.Enabled = trayRun.Enabled = !startingLocalHost && !stopping && !exiting && !managingService && download == null && (running || bluetooth.Checked || video.Checked);
        bool idle = !running && !startingLocalHost && !stopping && download == null;
        saveTuning.Enabled = !startingLocalHost && !stopping && !exiting && !managingService;
        bluetooth.Enabled = video.Enabled = idle;
        addresses.Enabled = monitors.Enabled = encoders.Enabled = ffmpeg.Enabled = browse.Enabled = mutePcSpeaker.Enabled = idle && video.Checked;
        auto1080pSingleMonitor.Enabled = idle && video.Checked;
        autoHotspot.Enabled = !startingLocalHost && !stopping && download == null && video.Checked && (addresses.SelectedItem as AddressChoice)?.Address == null;
        ffmpeg.ReadOnly = false;
        setupFfmpeg.Enabled = idle;
        setupFfmpeg.Text = download == null ? "セットアップ" : "取得中…";
        RefreshLocalViiperCache(force: false);
        UiBuilder.SetText(gamepadStatus, cachedLocalViiperStatus);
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
        string versionText = !string.IsNullOrWhiteSpace(snap.WorkerVersion) &&
            !string.Equals(snap.WorkerVersion, appVersion, StringComparison.OrdinalIgnoreCase)
            ? $"UI v{appVersion} / Service v{snap.WorkerVersion}"
            : $"v{appVersion}";
        UiBuilder.SetText(versionLabel, versionText);
        string desktopNote = string.IsNullOrEmpty(snap.ActiveDesktop) ? "" : $" [{snap.ActiveDesktop}]";
        UiBuilder.SetText(serviceStatus, snap.SecureDesktopCapable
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
        saveTuning.Enabled = !busy;
        bluetooth.Enabled = video.Enabled = idle;
        addresses.Enabled = monitors.Enabled = encoders.Enabled = mutePcSpeaker.Enabled = idle && video.Checked;
        auto1080pSingleMonitor.Enabled = idle && video.Checked;
        autoHotspot.Enabled = !busy && video.Checked && (addresses.SelectedItem as AddressChoice)?.Address == null;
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

        UpdateListenerFields(running, snap.VideoAddress, snap.Fingerprint, snap.Pin);
        UpdateAvailability(snap.VideoAddress == null ? null : snap.VideoPort,
            snap.BluetoothListening, serviceUsbBridge?.ConnectedCount ?? 0);
        UpdateConnections(snap.StreamingClient, snap.BluetoothClient, !running && snap.Logs.Count > 0 ? snap.Logs[^1] : null);
        UpdateApprovalUi(snap.Approval);
    }

    private void UpdateListenerFields(bool running, string? address, string? certFingerprint, string? currentPin)
    {
        trayDisconnect.Enabled = running;
        UiBuilder.SetText(ip, address);
        UiBuilder.SetText(fingerprint, certFingerprint);
        string? displayPin = currentPin ?? (serviceConnected && !isElevatedAdmin && address != null
            ? "（管理者権限で「新しいPIN」を押すと表示）"
            : null);
        UiBuilder.SetText(pin, displayPin);
        copyIp.Enabled = copyFingerprint.Enabled = renew.Enabled = address != null;
        copyPin.Enabled = currentPin != null;
    }

    private void UpdateAvailability(int? videoPort, bool bluetoothListening, int usbCount)
    {
        string videoState = videoPort == null ? "配信 停止中" : $"配信 待ち受け中（TCP {videoPort}）";
        string bluetoothState = bluetoothListening ? "RFCOMM 待ち受け中" : "RFCOMM 停止中";
        string usbState = usbCount > 0 ? $"    USB-C 準備完了（{usbCount}台）" : "";
        UiBuilder.SetText(availability, $"{videoState}    {bluetoothState}{usbState}");
    }

    private void UpdateConnections(string? streamingClient, string? bluetoothClient, string? stoppedMessage)
    {
        if (stoppedMessage != null)
        {
            UiBuilder.SetText(connection, stoppedMessage);
            return;
        }
        var connections = new List<string>();
        if (streamingClient != null) connections.Add($"配信接続済み  {streamingClient}");
        if (bluetoothClient != null) connections.Add($"RFCOMM 接続済み（{bluetoothClient}）");
        UiBuilder.SetText(connection, connections.Count > 0 ? string.Join("    ", connections) : "接続先からの要求を待っています");
    }

    private void UpdateApprovalUi(HostApproval? approval)
    {
        if (approval is { } request)
        {
            string key = request.Id != Guid.Empty
                ? request.Id.ToString("N")
                : $"{request.Device}|{request.RegistersDevice}|{request.ConfirmationCode}";
            string codeHint = request.ConfirmationCode is { Length: > 0 } code ? $" · 確認コード: {code}" : "";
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
        approve.Enabled = reject.Enabled = visibleApprovalKey != null;
    }

    private void RefreshLocalViiperCache(bool force)
    {
        long now = Environment.TickCount64;
        if (!force && now < nextLocalViiperRefresh) return;
        nextLocalViiperRefresh = now + 3000;
        (cachedLocalHasUsbIp, cachedLocalHasViiper, cachedLocalViiperStatus) = ViiperEnvironment.GetStatus();
    }
}
