using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;

namespace PocketFit.Hosting;

public sealed record HostOptions(IPAddress? Address, string Ffmpeg, string Encoder, bool Bluetooth,
    string? MonitorId = null, bool MutePcSpeaker = false, bool ListenAllLocal = false,
    string? DataDirectory = null, bool UseMachineKeySet = false, bool EnableUsbAdb = true,
    bool AllowSecureDesktop = false, bool Auto1080pSingleMonitor = false,
    Func<(string Ssid, string Passphrase, string? Authentication)?>? HotspotCredentialsProvider = null,
    Func<ServiceSettings>? SessionSettingsProvider = null,
    RemoteAccessStore? RemoteAccess = null);
public sealed record VideoListener(IPAddress Address, int Port, string Fingerprint, IPAddress? TailscaleAddress = null);
public sealed record HostApproval(Guid Id, string Device, bool RegistersDevice, string? ConfirmationCode = null);

// インターネットモード（設計書 3.）：待ち受けリスナーの種別。LAN と Tailscale で許可する機能が異なる。
internal enum ListenerKind { Lan, Tailscale }
public sealed record HostStatus(VideoListener? Video, string? Pin, HostApproval? Approval, string? StreamingClient,
    bool BluetoothListening, string? BluetoothClient, int UsbDevices = 0);

public sealed class HostRuntime(HostOptions options, Action<string> log, Action<string>? pinIssued = null,
    Action<VideoListener>? videoStarted = null, TrustedDevices? trustedDevices = null)
{
    private const string SessionBusyMessage = "別の端末が配信中です。";
    private const string RemoteLockedMessage = "遠隔接続はロックされています。Windows側で解除してください。";
    private const string RemoteNotAllowedMessage = "この端末は遠隔接続が許可されていません。Windows側で許可してください。";
    private const string RemotePinUnsetMessage = "遠隔接続用のPINが設定されていません。Windows側で設定してください。";
    private readonly HostState streaming = new(log);
    private readonly TrustedDevices devices = trustedDevices ?? new(options.DataDirectory ?? HostNetwork.DataDirectory);
    private readonly RemoteAccessStore remoteAccess = options.RemoteAccess ?? new(options.DataDirectory ?? HostNetwork.DataDirectory, adminOnlyAcl: options.UseMachineKeySet);
    private readonly Dictionary<string, (byte[] Token, DateTimeOffset Expires)> sessionTokens = new();
    private readonly object trustGate = new();
    private static readonly ServiceSettings DefaultSessionSettings = new();
    private readonly SharedVirtualGamepad sharedGamepad = new(log);
    private readonly Lazy<Task<bool>> hevcAvailable = new(() => VideoCapture.SupportsHevcAsync(options.Ffmpeg, options.Encoder));
    private readonly Lazy<Task<bool>> av1Available = new(() => VideoCapture.SupportsAv1Async(options.Ffmpeg));
    private volatile RfcommHost? rfcomm;
    private volatile VideoListener? video;
    private volatile UsbAdbBridge? usbBridge;

    private ServiceSettings GetSessionSettings() => options.SessionSettingsProvider?.Invoke() ?? DefaultSessionSettings;

    public HostStatus Status => streaming.GetStatus(video, rfcomm?.Listening == true, rfcomm?.ClientMode, usbBridge?.ConnectedCount ?? 0);

    public bool Approve(Guid requestId) => streaming.Respond(requestId, true);
    public bool Reject(Guid requestId) => streaming.Respond(requestId, false);
    public bool RejectPending() => streaming.RejectPending();

    public bool ForgetDevice(string keyId)
    {
        lock (trustGate)
        {
            sessionTokens.Remove(keyId);
            if (!devices.Forget(keyId)) return false;
            streaming.Disconnect(keyId);
            return true;
        }
    }

    // インターネットモード（設計書 3.2）：端末単位の遠隔接続許可を変更する。
    // 許可を取り消した端末が遠隔接続中の場合は、そのセッションも切断する（設計書 12.）。
    public bool SetRemoteAllowed(string keyId, bool allowed)
    {
        lock (trustGate)
        {
            if (!devices.SetRemoteAllowed(keyId, allowed)) return false;
            if (!allowed)
            {
                sessionTokens.Remove(keyId);
                streaming.DisconnectRemote(keyId);
            }
            return true;
        }
    }

    // インターネットモード（設計書 3.3）：遠隔接続用 6桁 PIN の設定・変更。
    public bool SetRemotePin(string pin)
    {
        lock (trustGate)
        {
            if (!remoteAccess.SetPin(pin)) return false;
            sessionTokens.Clear();
            return true;
        }
    }

    // インターネットモード（設計書 3.3）：遠隔接続ロックの手動解除（ホスト側のみ）。
    public void UnlockRemote()
    {
        lock (trustGate)
        {
            remoteAccess.Unlock();
            sessionTokens.Clear();
        }
        log("遠隔接続のロックを解除しました。");
    }

    public bool RemoteLocked => remoteAccess.IsLocked;
    public bool RemotePinSet => remoteAccess.HasPin;
    public int RemotePinFailures => remoteAccess.FailureCount;
    public DateTimeOffset? RemoteLockedAt => remoteAccess.LockedAt;

    public void NewPin()
    {
        if (video == null) return;
        var pin = streaming.NewPin();
        pinIssued?.Invoke(pin);
    }

    public void Disconnect()
    {
        streaming.Disconnect();
        rfcomm?.Disconnect();
    }

    public async Task RunAsync(CancellationToken stop)
    {
        if (options.Address == null && !options.Bluetooth) throw new InvalidOperationException("Select a host function to start.");
        WindowsInput.EnableDpiAwareness();
        using var shutdown = CancellationTokenSource.CreateLinkedTokenSource(stop);
        using var bluetooth = options.Bluetooth ? RfcommHost.TryStart(sharedGamepad, log, options.AllowSecureDesktop, GetSessionSettings) : null;
        rfcomm = bluetooth;
        var bluetoothTask = bluetooth?.Run(shutdown.Token) ?? Task.CompletedTask;
        try
        {
            if (options.Address != null)
            {
                try { await ListenForStreaming(options.Address, shutdown.Token); }
                catch (Exception error) when (bluetooth?.Listening == true && IsHostFailure(error))
                {
                    log($"Video listener could not start: {error.Message}");
                    await bluetoothTask;
                }
            }
            else if (bluetooth != null) await bluetoothTask;
            else throw new InvalidOperationException("Bluetooth RFCOMM is unavailable.");
        }
        finally
        {
            await shutdown.CancelAsync();
            await bluetoothTask;
            await sharedGamepad.DisposeAsync();
            rfcomm = null;
        }
    }

    private async Task ListenForStreaming(IPAddress address, CancellationToken stop)
    {
        await VideoCapture.CheckAvailable(options.Ffmpeg, options.Encoder);
        stop.ThrowIfCancellationRequested();
        using var certificate = LoadCertificate();
        // インターネットモード（設計書 3.）：
        // ListenAllLocal のときは 0.0.0.0 1本で待ち受け、着信ソケットの LocalEndPoint が
        // 稼働中の Tailscale NIC かどうかで LAN / Tailscale を動的に振り分ける。
        // これにより PC 起動後に Tailscale やモバイルホットスポットが遅れて有効化されても
        // 再起動なしで即座に受け付けられる。特定 IP 指定時のみ専用 Tailscale リスナーを動的に管理する。
        var listenerGate = new object();
        bool listenersDisposed = false;
        IReadOnlyList<IPAddress> activeTailscaleAddresses = HostNetwork.GetTailscaleAddresses();
        IPAddress? currentTailscaleAddress = activeTailscaleAddresses.FirstOrDefault();

        IPAddress lanAddress = options.ListenAllLocal ? IPAddress.Any : address;
        using var listener = new TcpListener(lanAddress, HostNetwork.StreamingPort);
        listener.Start(4);
        TcpListener? loopbackListener = null;
        // LAN リスナーが特定アドレスに束縛されている場合は、USB-C 用にループバックも別途待ち受ける。
        // Any に束縛している場合は既にループバックを含むため不要。
        if (!IPAddress.IsLoopback(lanAddress) && !lanAddress.Equals(IPAddress.Any))
        {
            try
            {
                loopbackListener = new TcpListener(IPAddress.Loopback, HostNetwork.StreamingPort);
                loopbackListener.Start(4);
            }
            catch (SocketException)
            {
                loopbackListener?.Dispose();
                loopbackListener = null;
            }
        }

        var baseInfo = new VideoListener(address, HostNetwork.StreamingPort, certificate.GetCertHashString(HashAlgorithmName.SHA256), currentTailscaleAddress);
        TcpListener? tailscaleListener = null;

        async Task AcceptLoop(TcpListener source, ListenerKind? fixedKind, bool dynamicTailscale = false)
        {
            try
            {
                while (!stop.IsCancellationRequested)
                {
                    var socket = await source.AcceptTcpClientAsync(stop);
                    if (socket.Client.RemoteEndPoint is not IPEndPoint peer)
                    {
                        socket.Dispose();
                        continue;
                    }
                    ListenerKind? resolvedKind;
                    if (fixedKind is { } fk)
                    {
                        bool allowed = fk == ListenerKind.Lan
                            ? HostNetwork.IsLocal(peer.Address)
                            : HostNetwork.IsTailscale(peer.Address);
                        resolvedKind = allowed ? fk : null;
                    }
                    else
                    {
                        var localAddress = (socket.Client.LocalEndPoint as IPEndPoint)?.Address;
                        var tailscaleSnapshot = Volatile.Read(ref activeTailscaleAddresses);
                        resolvedKind = ClassifyAcceptedConnection(localAddress, peer.Address, tailscaleSnapshot);
                        if (resolvedKind == null && localAddress != null && HostNetwork.IsTailscale(localAddress))
                        {
                            // NetworkAddressChanged の反映前に Tailscale 経由で着信した場合に即時再取得する。
                            RefreshTailscaleState();
                            tailscaleSnapshot = Volatile.Read(ref activeTailscaleAddresses);
                            resolvedKind = ClassifyAcceptedConnection(localAddress, peer.Address, tailscaleSnapshot);
                        }
                    }
                    if (resolvedKind is not { } actualKind || !streaming.TryBeginHandshake(socket, peer.Address))
                    {
                        socket.Dispose();
                        continue;
                    }
                    _ = Serve(socket, peer, certificate, actualKind, stop);
                }
            }
            catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
            catch (ObjectDisposedException) when (dynamicTailscale || stop.IsCancellationRequested) { }
            catch (SocketException) when (dynamicTailscale || stop.IsCancellationRequested) { }
        }

        void RefreshTailscaleState(bool initial = false)
        {
            var latest = HostNetwork.GetTailscaleAddresses();
            IPAddress? nextAddress = latest.FirstOrDefault();
            lock (listenerGate)
            {
                if (listenersDisposed) return;
                Volatile.Write(ref activeTailscaleAddresses, latest);

                if (options.ListenAllLocal)
                {
                    if (!initial && Equals(nextAddress, currentTailscaleAddress)) return;
                    currentTailscaleAddress = nextAddress;
                    video = baseInfo with { TailscaleAddress = currentTailscaleAddress };
                    if (!initial)
                    {
                        log(currentTailscaleAddress != null
                            ? $"Pocket Fit Host Tailscale ready on {currentTailscaleAddress}:{HostNetwork.StreamingPort}"
                            : "Pocket Fit Host Tailscale interface offline.");
                    }
                    return;
                }

                if (!initial && Equals(nextAddress, currentTailscaleAddress) && (nextAddress == null || tailscaleListener != null))
                    return;

                tailscaleListener?.Dispose();
                tailscaleListener = null;
                IPAddress? boundAddress = null;
                if (nextAddress != null)
                {
                    TcpListener? created = null;
                    try
                    {
                        created = new TcpListener(nextAddress, HostNetwork.StreamingPort);
                        created.Start(4);
                        tailscaleListener = created;
                        boundAddress = nextAddress;
                        _ = AcceptLoop(created, ListenerKind.Tailscale, dynamicTailscale: true);
                    }
                    catch (SocketException ex)
                    {
                        log($"Tailscale listener could not start: {ex.Message}");
                        created?.Dispose();
                    }
                }
                currentTailscaleAddress = boundAddress;
                video = baseInfo with { TailscaleAddress = currentTailscaleAddress };
                if (!initial)
                {
                    log(currentTailscaleAddress != null
                        ? $"Pocket Fit Host listening on Tailscale {currentTailscaleAddress}:{HostNetwork.StreamingPort}"
                        : "Pocket Fit Host Tailscale listener stopped.");
                }
            }
        }

        RefreshTailscaleState(initial: true);
        var info = video ?? baseInfo;
        log($"Pocket Fit Host listening on {(options.ListenAllLocal ? $"all local interfaces ({address}:{HostNetwork.StreamingPort})" : listener.LocalEndpoint)} ({options.Encoder})");
        if (info.TailscaleAddress != null) log($"Pocket Fit Host listening on Tailscale {info.TailscaleAddress}:{HostNetwork.StreamingPort}");
        videoStarted?.Invoke(info);
        NewPin();

        NetworkAddressChangedEventHandler onNetworkChanged = (_, _) => RefreshTailscaleState();
        NetworkChange.NetworkAddressChanged += onNetworkChanged;

        using var discoveryStop = CancellationTokenSource.CreateLinkedTokenSource(stop);
        using var discovery = HostDiscovery.TryStart(info, options.ListenAllLocal, log,
            options.HotspotCredentialsProvider != null ? () => options.HotspotCredentialsProvider()?.Ssid : null);
        var discoveryTask = discovery?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        using var adbBridge = options.EnableUsbAdb ? new UsbAdbBridge(HostNetwork.StreamingPort, log) : null;
        usbBridge = adbBridge;
        var usbTask = adbBridge?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        try
        {
            var loops = new List<Task>();
            loops.Add(AcceptLoop(listener, options.ListenAllLocal ? null : ListenerKind.Lan));
            if (loopbackListener != null) loops.Add(AcceptLoop(loopbackListener, ListenerKind.Lan));
            await Task.WhenAll(loops);
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        finally
        {
            NetworkChange.NetworkAddressChanged -= onNetworkChanged;
            lock (listenerGate)
            {
                listenersDisposed = true;
                tailscaleListener?.Dispose();
                tailscaleListener = null;
            }
            loopbackListener?.Dispose();
            await discoveryStop.CancelAsync();
            discovery?.Dispose();
            await discoveryTask;
            await usbTask;
            usbBridge = null;
            video = null;
            streaming.Disconnect();
            await streaming.WhenIdle();
        }
    }

    internal static ListenerKind? ClassifyAcceptedConnection(
        IPAddress? localAddress,
        IPAddress? remoteAddress,
        IReadOnlyCollection<IPAddress> activeTailscaleAddresses)
    {
        if (localAddress == null || remoteAddress == null) return null;
        IPAddress local = localAddress.IsIPv4MappedToIPv6 ? localAddress.MapToIPv4() : localAddress;
        IPAddress remote = remoteAddress.IsIPv4MappedToIPv6 ? remoteAddress.MapToIPv4() : remoteAddress;
        bool arrivedOnTailscale = false;
        foreach (var ts in activeTailscaleAddresses)
        {
            if (local.Equals(ts))
            {
                arrivedOnTailscale = true;
                break;
            }
        }
        if (arrivedOnTailscale)
            return HostNetwork.IsTailscale(remote) ? ListenerKind.Tailscale : null;
        return HostNetwork.IsLocal(remote) ? ListenerKind.Lan : null;
    }

    private async Task Serve(TcpClient socket, IPEndPoint peer, X509Certificate2 certificate, ListenerKind listenerKind, CancellationToken stop)
    {
        try
        {
            using (socket)
            {
                socket.NoDelay = true;
                // Bound kernel TCP send buffer so Wi-Fi TCP fallback cannot build multi-second bufferbloat,
                // while keeping loopback (USB-C) roomy for 50 Mbps bursts.
                socket.SendBufferSize = IPAddress.IsLoopback(peer.Address) ? 512 * 1024 : 256 * 1024;
                using var ssl = new SslStream(socket.GetStream());
                using var handshake = CancellationTokenSource.CreateLinkedTokenSource(stop);
                handshake.CancelAfter(TimeSpan.FromSeconds(8));
                await ssl.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
                {
                    ServerCertificate = certificate,
                    EnabledSslProtocols = System.Security.Authentication.SslProtocols.Tls12 |
                        System.Security.Authentication.SslProtocols.Tls13
                }, handshake.Token);

                var (kind, payload) = await Wire.Read(ssl, 512, handshake.Token);
                if (StreamHello.Parse(kind, payload) is not { } hello)
                {
                    await Wire.Write(ssl, Wire.Error, "配信の接続設定を確認してください。"u8.ToArray(), handshake.Token);
                    return;
                }

                if (hello.Method == LoginMethod.HotspotSync)
                {
                    // ホットスポット同期は LAN 限定の機能（出先からはホットスポットに届かない）。
                    if (listenerKind == ListenerKind.Tailscale)
                    {
                        await WriteErrorAsync(ssl, "ホットスポット同期は家庭内LANでのみ利用できます。", handshake.Token);
                        return;
                    }
                    await HandleHotspotSyncAsync(ssl, peer.Address, hello, handshake.Token);
                    return;
                }

                if (hello.Method == LoginMethod.WakeRelay)
                {
                    await HandleWakeRelayAsync(ssl, peer.Address, hello, listenerKind, handshake.Token, stop);
                    return;
                }

                string device = $"{hello.Name} ({peer.Address})";
                if (!await Authorize(ssl, socket, peer.Address, hello, device, listenerKind, handshake.Token, stop)) return;

                VideoCodec codec = await SelectVideoCodecAsync(hello);
                stop.ThrowIfCancellationRequested();
                var (selectedMonitor, monitorBounds, monitorCount, activeMonitorIndex, monitorList, displayMode) = ResolveMonitorAndMode(hello);
                using (displayMode)
                {
                    var size = VideoCapture.Fit(monitorBounds.Width, monitorBounds.Height, hello.Height);
                    bool isUsb = IPAddress.IsLoopback(peer.Address);
                    var altHotspot = !isUsb && listenerKind != ListenerKind.Tailscale && hello.PreferUdp && hello.PreferDualUdp
                        ? FirewallSetup.FindActiveMobileHotspot()
                        : null;
                    var tuning = GetSessionSettings();
                    using var udpMedia = !isUsb && hello.PreferUdp
                        ? UdpMediaSession.TryCreate(peer.Address, log, altHotspot, tuning, hello.PreferFecSplit)
                        : null;
                    // Opt in at connection time. Keep polling after an explicit
                    // zero so the same test session can repeat a bandwidth dip.
                    int readingLimit = 0;
                    await using var limitTimer = udpMedia != null && tuning.UdpBandwidthLimitKbps > 0 && !hello.ProbeOnly
                        ? new System.Threading.Timer(_ =>
                        {
                            if (Interlocked.Exchange(ref readingLimit, 1) != 0) return;
                            try { udpMedia.SetBandwidthLimit(GetSessionSettings().UdpBandwidthLimitKbps); }
                            finally { Volatile.Write(ref readingLimit, 0); }
                        }, null, 1000, 1000)
                        : null;
                    var localIp = (socket.Client.LocalEndPoint as IPEndPoint)?.Address;
                    var sessionConfig = new RemoteSessionConfig(
                        options.Ffmpeg, options.Encoder, selectedMonitor, monitorBounds, size,
                        hello.Fps, hello.EffectiveBitrateKbps, options.MutePcSpeaker, isUsb,
                        tuning, monitorCount, activeMonitorIndex, options.AllowSecureDesktop, codec,
                        hello.AdaptiveBitrate, hello.PreferOpus, hello.SupportsRumble, hello.PreferSubframes,
                        hello.PreferUdpPcm, hello.PreferOpus5, hello.ProbeOnly, hello.MaxFpsOrDefault,
                        hello.MaxHeightOrDefault, hello.PreferLargeVbv, rfcomm?.LocalAddress,
                        HostNetwork.GetWiredMacAddress(localIp), hello.UltraLowBitrate, hello.NoAudio, monitorList, hello.LocalCursor,
                        hello.CenterFocusMode, hello.OpusBitrateKbps, hello.KeyframeIntervalMs, hello.GamepadHoldSec,
                        hello.PreferVbr, hello.EncodeQuality);
                    await using var stream = new RemoteSession(ssl, sessionConfig, sharedGamepad, log, udpMedia);
                    streaming.SetStreamingClient(isUsb ? $"{hello.Name} (USB-C)" : device);
                    string codecName = codec.ToDisplayName();
                    int effectiveOpusKbps = hello.OpusBitrateKbps > 0 ? hello.OpusBitrateKbps : (hello.UltraLowBitrate ? 48 : 128);
                    string audioName = hello.NoAudio
                        ? "NoAudio"
                        : hello.PreferOpus
                            ? (hello.PreferOpus5 ? "Opus5" : "Opus") + (effectiveOpusKbps != 128 ? $"({effectiveOpusKbps}k)" : "")
                            : (hello.PreferUdpPcm && udpMedia != null ? "PCM5" : "PCM");
                    string transportName = udpMedia != null ? "UDP+TLS" : "TLS/TCP";
                    int effectiveKbps = hello.UltraLowBitrate ? 500 : hello.EffectiveBitrateKbps;
                    string rateLabel = effectiveKbps % 1000 == 0 ? $"{effectiveKbps / 1000} Mbps" : $"{effectiveKbps / 1000.0:0.0} Mbps";
                    log($"Streaming to {(isUsb ? "USB-C" : peer.Address.ToString())}: {size.Width}x{size.Height} at {hello.Fps} fps ({rateLabel}), {codecName}/{audioName}/{transportName} ({selectedMonitor?.Label ?? "Primary"})");
                    await stream.Run(stop);
                }
            }
        }
        catch (Exception ex) when (IsHostFailure(ex) || ex is OperationCanceledException or
                                         System.Security.Authentication.AuthenticationException or System.ComponentModel.Win32Exception)
        {
            log($"{peer.Address}: {ex.Message}");
        }
        finally
        {
            streaming.Release(socket);
            log($"Disconnected: {peer.Address}");
        }
    }

    private async Task<VideoCodec> SelectVideoCodecAsync(StreamHello hello)
    {
        if (hello.PreferAv1 && options.Encoder == "nvenc" && await av1Available.Value)
            return VideoCodec.Av1;
        if ((hello.PreferAv1 || hello.PreferHevc) && options.Encoder is "nvenc" or "amf" or "qsv" && await hevcAvailable.Value)
        {
            if (hello.PreferAv1) log("AV1 が使えないため HEVC で配信します。");
            return VideoCodec.Hevc;
        }
        if (hello.PreferAv1 || hello.PreferHevc)
            log($"{(hello.PreferAv1 ? "AV1" : "HEVC")} が使えないため H.264 で配信します。");
        return VideoCodec.H264;
    }

    private (DxgiMonitor? Monitor, (int Left, int Top, int Width, int Height) Bounds, int MonitorCount, int ActiveIndex, string MonitorList, IDisposable? DisplayMode)
        ResolveMonitorAndMode(StreamHello hello)
    {
        var allMonitors = DxgiDisplay.EnumerateMonitors();
        DxgiMonitor? selectedMonitor = hello.MonitorIndex >= 0 && allMonitors.Count > 0
            ? allMonitors[hello.MonitorIndex % allMonitors.Count]
            : DxgiDisplay.FindMonitor(allMonitors, options.MonitorId);
        IDisposable? displayMode = options.Auto1080pSingleMonitor && hello.Height == 1080 && allMonitors.Count == 1
            && selectedMonitor != null && WindowsInput.IsDefaultDesktop()
            ? DxgiDisplay.TryUse1080p(selectedMonitor, log, out selectedMonitor)
            : null;
        int activeMonitorIndex = 0;
        if (selectedMonitor != null)
        {
            for (int i = 0; i < allMonitors.Count; i++)
            {
                if (allMonitors[i].Id == selectedMonitor.Id) { activeMonitorIndex = i; break; }
            }
        }
        int monitorCount = Math.Max(1, allMonitors.Count);
        string monitorList = DxgiDisplay.FormatMonitorList(allMonitors, maxUtf8Bytes: 512);
        var primary = WindowsInput.DesktopBounds();
        (int Left, int Top, int Width, int Height) monitorBounds = selectedMonitor != null
            ? (selectedMonitor.Left, selectedMonitor.Top, selectedMonitor.Width, selectedMonitor.Height)
            : (0, 0, primary.Width, primary.Height);
        return (selectedMonitor, monitorBounds, monitorCount, activeMonitorIndex, monitorList, displayMode);
    }

    private async Task HandleHotspotSyncAsync(Stream ssl, IPAddress peerAddress, StreamHello hello, CancellationToken token)
    {
        using var key = hello.ReadKey(out string keyId);
        byte[]? challenge = key == null ? null : await StreamHello.VerifyAsync(ssl, key, token);
        if (challenge == null)
        {
            streaming.RecordAuthFailure(peerAddress);
            await WriteErrorAsync(ssl, "端末の鍵を確認できませんでした。", token);
            return;
        }
        bool trusted;
        lock (trustGate) trusted = devices.Contains(keyId);
        if (!trusted)
        {
            await Wire.Write(ssl, Wire.PairingRequired, [], token);
            return;
        }
        if (options.HotspotCredentialsProvider?.Invoke() is not { } creds ||
            string.IsNullOrWhiteSpace(creds.Ssid) || string.IsNullOrEmpty(creds.Passphrase))
        {
            await WriteErrorAsync(ssl, "ホットスポットの接続情報を取得できませんでした。", token);
            return;
        }
        string cleanSsid = new string(creds.Ssid.Where(c => !char.IsControl(c)).ToArray()).Trim();
        string cleanPass = new string(creds.Passphrase.Where(c => !char.IsControl(c)).ToArray());
        byte[] body = hello.HotspotResponse(cleanSsid, cleanPass, creds.Authentication);
        await Wire.Write(ssl, Wire.HotspotConfig, body, token);
        log($"Synced mobile hotspot credentials over TLS to registered device {hello.Name} ({peerAddress}).");
    }

    // Issue #48: authenticated Wake-on-LAN relay. Accepts requests only from
    // registered devices (and on Tailscale, only with RemoteAllowed + PIN/token).
    private async Task HandleWakeRelayAsync(Stream ssl, IPAddress peerAddress, StreamHello hello,
        ListenerKind listenerKind, CancellationToken handshake, CancellationToken stop)
    {
        using var key = hello.ReadKey(out string keyId);
        byte[]? challenge = key == null ? null : await StreamHello.VerifyAsync(ssl, key, handshake);
        if (challenge == null)
        {
            streaming.RecordAuthFailure(peerAddress);
            await WriteErrorAsync(ssl, "端末の鍵を確認できませんでした。", handshake);
            return;
        }
        bool trusted;
        bool remoteNotAllowed = false;
        lock (trustGate)
        {
            var device = devices.Get(keyId);
            trusted = device != null;
            if (trusted && listenerKind == ListenerKind.Tailscale && device!.RemoteAllowed != true)
            {
                trusted = false;
                remoteNotAllowed = true;
            }
        }
        if (remoteNotAllowed)
        {
            await WriteErrorAsync(ssl, RemoteNotAllowedMessage, handshake);
            return;
        }
        if (!trusted)
        {
            await Wire.Write(ssl, Wire.PairingRequired, [], handshake);
            return;
        }
        CancellationToken opStop = stop.CanBeCanceled ? stop : handshake;
        if (listenerKind == ListenerKind.Tailscale)
        {
            if (!await AuthenticateRemotePinAsync(ssl, keyId, hello.Name, peerAddress, opStop))
                return;
            string? rejectReason = CheckRemoteAccessStillAllowed(keyId);
            if (rejectReason != null)
            {
                using var postPin = CancellationTokenSource.CreateLinkedTokenSource(opStop);
                postPin.CancelAfter(TimeSpan.FromSeconds(2));
                await WriteErrorAsync(ssl, rejectReason, postPin.Token);
                return;
            }
        }
        using var sendTimeout = CancellationTokenSource.CreateLinkedTokenSource(opStop);
        sendTimeout.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            int sent = await WakeOnLanSender.SendBurstAsync(hello.WakeTargetMac, token: sendTimeout.Token);
            await Wire.Write(ssl, Wire.WakeResult, "OK"u8.ToArray(), sendTimeout.Token);
            log($"Wake-on-LAN relay: sent {sent} magic packets for {hello.WakeTargetMac} (requested by {hello.Name} / {peerAddress}).");
        }
        catch (Exception ex) when (ex is IOException or ArgumentException)
        {
            await WriteErrorAsync(ssl, $"マジックパケットを送信できませんでした: {ex.Message}", sendTimeout.Token);
        }
    }

    private static Task WriteErrorAsync(Stream ssl, string message, CancellationToken token) =>
        Wire.Write(ssl, Wire.Error, System.Text.Encoding.UTF8.GetBytes(message), token);

    internal async Task<bool> Authorize(Stream ssl, TcpClient socket, IPAddress peerAddress, StreamHello hello, string displayName, ListenerKind listenerKind, CancellationToken handshake, CancellationToken stop = default)
    {
        // インターネットモード（設計書 3.）：Tailscale リスナーでは新規登録を一切受け付けない。
        // 登録済み端末（Registered）のみ。初回登録は家庭内 LAN の LAN リスナーで行う。
        if (listenerKind == ListenerKind.Tailscale && hello.Method != LoginMethod.Registered)
        {
            await WriteErrorAsync(ssl, "新規端末の登録は家庭内LANでのみ行えます。", handshake);
            return false;
        }

        bool unlockedDesktop = WindowsInput.IsDefaultDesktop();
        if (!unlockedDesktop && hello.Method != LoginMethod.Registered)
        {
            await WriteErrorAsync(ssl, "PCがロック中のため、登録済み端末のみ接続できます。", handshake);
            return false;
        }

        if (hello.Method is LoginMethod.LegacyPin or LoginMethod.Pair && !streaming.CheckPin(hello.Pin))
        {
            streaming.RecordAuthFailure(peerAddress);
            await WriteErrorAsync(ssl, "PINが無効です。Windowsで新しいPINを発行してください。", handshake);
            return false;
        }

        if (hello.Method != LoginMethod.LegacyPin)
        {
            using var key = hello.ReadKey(out string keyId);
            byte[]? challenge = key == null ? null : await StreamHello.VerifyAsync(ssl, key, handshake);
            if (challenge == null)
            {
                streaming.RecordAuthFailure(peerAddress);
                await WriteErrorAsync(ssl, "端末の鍵を確認できませんでした。", handshake);
                return false;
            }

            if (hello.Method is LoginMethod.Registered or LoginMethod.ApprovePair)
            {
                bool trusted;
                bool remoteNotAllowed = false;
                lock (trustGate)
                {
                    var device = devices.Get(keyId);
                    trusted = device != null;
                    // インターネットモード（設計書 3.2）：Tailscale リスナーでは端末単位の
                    // 遠隔接続許可が ON の端末のみ。LAN リスナーでは許可は不要。
                    if (trusted && listenerKind == ListenerKind.Tailscale && device!.RemoteAllowed != true)
                    {
                        trusted = false;
                        remoteNotAllowed = true;
                    }
                }
                if (remoteNotAllowed)
                {
                    await WriteErrorAsync(ssl, "この端末は遠隔接続が許可されていません。Windows側で許可してください。", handshake);
                    return false;
                }
                if (trusted)
                {
                    // インターネットモード（設計書 3.3）：Tailscale 接続では端末認証の後に
                    // PIN 認証を行う。配信セッションの有効化は PIN 認証の成功後のみ。
                    CancellationToken pinStop = stop.CanBeCanceled ? stop : handshake;
                    if (listenerKind == ListenerKind.Tailscale &&
                        !await AuthenticateRemotePinAsync(ssl, keyId, hello.Name, peerAddress, pinStop))
                        return false;
                    bool activated = false;
                    string? rejectReason = null;
                    lock (trustGate)
                    {
                        if (listenerKind == ListenerKind.Tailscale)
                            rejectReason = CheckRemoteAccessStillAllowedLocked(keyId);
                        if (rejectReason == null)
                            activated = streaming.TryActivateSession(socket, keyId, listenerKind == ListenerKind.Tailscale);
                    }
                    if (rejectReason != null)
                    {
                        using var postPin = CancellationTokenSource.CreateLinkedTokenSource(pinStop);
                        postPin.CancelAfter(TimeSpan.FromSeconds(2));
                        await WriteErrorAsync(ssl, rejectReason, postPin.Token);
                        return false;
                    }
                    if (!activated)
                    {
                        using var postPin = CancellationTokenSource.CreateLinkedTokenSource(pinStop);
                        postPin.CancelAfter(TimeSpan.FromSeconds(2));
                        await WriteErrorAsync(ssl, SessionBusyMessage, postPin.Token);
                        return false;
                    }
                    if (hello.Method == LoginMethod.ApprovePair) await Wire.Write(ssl, Wire.Paired, [], handshake);
                    return true;
                }
                if (hello.Method == LoginMethod.Registered)
                {
                    await Wire.Write(ssl, Wire.PairingRequired, [], handshake);
                    return false;
                }
            }

            string? confirmationCode = hello.Method == LoginMethod.ApprovePair && video != null
                ? StreamHello.ConfirmationCode(video.Fingerprint, keyId, challenge)
                : null;
            if (!await Confirm(ssl, socket, peerAddress, displayName, true, confirmationCode)) return false;
            using var saved = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            try
            {
                bool activated;
                lock (trustGate)
                {
                    activated = streaming.TryActivateSession(socket, keyId, listenerKind == ListenerKind.Tailscale);
                    if (activated) devices.Register(keyId, hello.Name);
                }
                if (!activated)
                {
                    await WriteErrorAsync(ssl, SessionBusyMessage, saved.Token);
                    return false;
                }
            }
            catch (Exception error) when (IsHostFailure(error))
            {
                log($"端末を登録できませんでした。{error.Message}");
                await WriteErrorAsync(ssl, "Windows側で端末の登録情報を保存できませんでした。", saved.Token);
                return false;
            }
            await Wire.Write(ssl, Wire.Paired, [], saved.Token);
            return true;
        }

        if (!await Confirm(ssl, socket, peerAddress, displayName, false)) return false;
        if (!streaming.TryActivateSession(socket, null))
        {
            using var busy = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            await WriteErrorAsync(ssl, SessionBusyMessage, busy.Token);
            return false;
        }
        return true;
    }

    // インターネットモード（設計書 3.3）：遠隔接続時の PIN 認証。
    // 端末の公開鍵認証に成功した後に実施する。すべての認証が完了するまで配信は許可しない。
    // 再接続時は有効期限付きセッショントークンで PIN を省略できる。
    internal async Task<bool> AuthenticateRemotePinAsync(Stream ssl, string keyId, string deviceName, IPAddress peerAddress, CancellationToken stop)
    {
        using var pinTimeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
        pinTimeout.CancelAfter(TimeSpan.FromSeconds(60));
        var token = pinTimeout.Token;
        if (remoteAccess.IsLocked)
        {
            await WriteErrorAsync(ssl, RemoteLockedMessage, token);
            return false;
        }
        if (!remoteAccess.HasPin)
        {
            await WriteErrorAsync(ssl, RemotePinUnsetMessage, token);
            return false;
        }
        await Wire.Write(ssl, Wire.PinRequired, [], token);
        var (kind, payload) = await Wire.Read(ssl, 512, token);
        if (kind == Wire.SessionToken)
        {
            if (ValidateSessionToken(keyId, payload))
            {
                await Wire.Write(ssl, Wire.PinOk, [], token);
                return true;
            }
            string? revokeError = CheckRemoteAccessStillAllowed(keyId);
            if (revokeError != null)
            {
                await WriteErrorAsync(ssl, revokeError, token);
                return false;
            }
            // トークン無効 → PIN を要求し直す（1回のみ）。
            await Wire.Write(ssl, Wire.PinRequired, [], token);
            (kind, payload) = await Wire.Read(ssl, 512, token);
        }
        if (kind != Wire.PinResponse)
        {
            await WriteErrorAsync(ssl, "PIN認証の応答が無効です。", token);
            return false;
        }
        string? preCheckError = CheckRemoteAccessStillAllowed(keyId);
        if (preCheckError != null)
        {
            await WriteErrorAsync(ssl, preCheckError, token);
            return false;
        }
        string pin = Encoding.UTF8.GetString(payload).Trim();
        PinVerifyResult result;
        try
        {
            result = remoteAccess.TryVerifyPin(pin);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            if (remoteAccess.IsLocked)
            {
                lock (trustGate)
                {
                    sessionTokens.Clear();
                    streaming.DisconnectRemoteSessions();
                }
            }
            log($"遠隔接続の認証状態の保存に失敗しました: {ex.Message}");
            await WriteErrorAsync(ssl, "Windows側で認証状態を保存できませんでした。", token);
            return false;
        }
        switch (result.Status)
        {
            case PinVerifyStatus.Locked:
                if (result.JustLocked)
                {
                    lock (trustGate)
                    {
                        sessionTokens.Clear();
                        streaming.DisconnectRemoteSessions();
                    }
                    log($"遠隔接続のPIN認証に失敗しました（{deviceName}、{peerAddress}、{DateTime.Now:yyyy-MM-dd HH:mm:ss}、累計{result.FailureCount}回）。");
                    log("遠隔接続をロックしました（PIN認証の失敗が5回に達しました）。Windows側で解除するまで遠隔接続はできません。LAN接続は引き続き利用できます。");
                    await WriteErrorAsync(ssl, "PINが正しくありません。", token);
                }
                else
                {
                    await WriteErrorAsync(ssl, RemoteLockedMessage, token);
                }
                return false;
            case PinVerifyStatus.NoPin:
                await WriteErrorAsync(ssl, RemotePinUnsetMessage, token);
                return false;
            case PinVerifyStatus.InvalidPin:
                log($"遠隔接続のPIN認証に失敗しました（{deviceName}、{peerAddress}、{DateTime.Now:yyyy-MM-dd HH:mm:ss}、累計{result.FailureCount}回）。");
                await WriteErrorAsync(ssl, "PINが正しくありません。", token);
                return false;
        }
        if (!TryIssueSessionToken(keyId, out string? newToken, out string? denyReason))
        {
            await WriteErrorAsync(ssl, denyReason!, token);
            return false;
        }
        await Wire.Write(ssl, Wire.PinOk, Encoding.UTF8.GetBytes(newToken!), token);
        return true;
    }

    private string? CheckRemoteAccessStillAllowed(string keyId)
    {
        lock (trustGate) return CheckRemoteAccessStillAllowedLocked(keyId);
    }

    private string? CheckRemoteAccessStillAllowedLocked(string keyId)
    {
        if (remoteAccess.IsLocked) return RemoteLockedMessage;
        if (devices.Get(keyId)?.RemoteAllowed != true) return RemoteNotAllowedMessage;
        return null;
    }

    private bool TryIssueSessionToken(string keyId, out string? encodedToken, out string? denyReason)
    {
        byte[] token = RandomNumberGenerator.GetBytes(32);
        lock (trustGate)
        {
            denyReason = CheckRemoteAccessStillAllowedLocked(keyId);
            if (denyReason != null)
            {
                encodedToken = null;
                return false;
            }
            sessionTokens[keyId] = (token, DateTimeOffset.UtcNow.AddMinutes(30));
        }
        encodedToken = Convert.ToBase64String(token);
        return true;
    }

    internal bool ValidateSessionToken(string keyId, byte[] presented)
    {
        string text;
        try { text = Encoding.UTF8.GetString(presented).Trim(); }
        catch (DecoderFallbackException) { return false; }
        byte[] presentedBytes;
        try { presentedBytes = Convert.FromBase64String(text); }
        catch (FormatException) { return false; }
        lock (trustGate)
        {
            if (remoteAccess.IsLocked) return false;
            if (devices.Get(keyId)?.RemoteAllowed != true) return false;
            if (!sessionTokens.TryGetValue(keyId, out var entry)) return false;
            if (entry.Expires <= DateTimeOffset.UtcNow)
            {
                sessionTokens.Remove(keyId);
                return false;
            }
            return CryptographicOperations.FixedTimeEquals(entry.Token, presentedBytes);
        }
    }

    private async Task<bool> Confirm(Stream ssl, TcpClient socket, IPAddress peerAddress, string device, bool registersDevice, string? confirmationCode = null)
    {
        var outcome = await streaming.RequestApproval(socket, peerAddress, device, registersDevice, confirmationCode);
        if (outcome == ApprovalOutcome.Approved) return true;
        if (outcome == ApprovalOutcome.Disconnected) return false;

        string message = outcome switch
        {
            ApprovalOutcome.CoolingDown => "承認のクールダウン中です。しばらく待ってから再試行してください。",
            ApprovalOutcome.Busy => "別の端末の承認待ち中です。しばらく待ってから再試行してください。",
            ApprovalOutcome.SessionActive => SessionBusyMessage,
            _ => "PC側で接続が承認されませんでした。"
        };
        using var rejected = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        await WriteErrorAsync(ssl, message, rejected.Token);
        return false;
    }

    private static bool IsHostFailure(Exception ex) => ex is IOException or UnauthorizedAccessException or SocketException or InvalidOperationException;

    private X509Certificate2 LoadCertificate()
    {
        string directory = options.DataDirectory ?? HostNetwork.DataDirectory;
        var path = Path.Combine(directory, "host.pfx");
        Directory.CreateDirectory(directory);
        if (!File.Exists(path))
        {
            using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var request = new CertificateRequest("CN=Pocket Fit Remote", key, HashAlgorithmName.SHA256);
            request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
            using var fresh = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddYears(5));
            using (var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write))
            {
                file.Write(fresh.Export(X509ContentType.Pfx));
            }
            if (options.UseMachineKeySet) HostStorage.ApplyAdminOnlyFileAcl(path);
        }
        var flags = options.UseMachineKeySet ? X509KeyStorageFlags.MachineKeySet : X509KeyStorageFlags.UserKeySet;
        return X509CertificateLoader.LoadPkcs12FromFile(path, null, flags);
    }
}

public static class HostNetwork
{
    public const int StreamingPort = 47990;

    public static string DataDirectory => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "PocketFitRemote");

    public static IReadOnlyList<IPAddress> GetLocalAddresses() => NetworkInterface.GetAllNetworkInterfaces()
        .Where(nic => nic.OperationalStatus == OperationalStatus.Up)
        .Select(nic => nic.GetIPProperties())
        .OrderByDescending(properties => properties.GatewayAddresses.Any(gateway => gateway.Address.AddressFamily == AddressFamily.InterNetwork &&
            !gateway.Address.Equals(IPAddress.Any)))
        .SelectMany(properties => properties.UnicastAddresses)
        .Select(address => address.Address).Where(IsLocal).Distinct().ToArray();

    public static bool IsLocal(IPAddress ip)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var bytes = ip.GetAddressBytes();
        return IPAddress.IsLoopback(ip) || bytes[0] == 10 || (bytes[0] == 172 && bytes[1] is >= 16 and <= 31)
            || (bytes[0] == 192 && bytes[1] == 168) || (bytes[0] == 169 && bytes[1] == 254);
    }

    // Tailscale の CGNAT 範囲 100.64.0.0/10（WireGuard トンネル内のアドレス）。
    public static bool IsTailscale(IPAddress ip)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var bytes = ip.GetAddressBytes();
        return bytes[0] == 100 && bytes[1] is >= 64 and <= 127;
    }

    public static bool IsLocalOrTailscale(IPAddress ip) => IsLocal(ip) || IsTailscale(ip);

    // 稼働中の Tailscale インターフェースの IPv4 アドレスを返す。
    // インターフェース名・説明に "Tailscale" を含む NIC のみに限定し、
    // 非 Tailscale NIC の 100.64.0.0/10 へはフォールバックしない（フェイルクローズ）。
    public static IReadOnlyList<IPAddress> GetTailscaleAddresses()
    {
        try
        {
            return SelectTailscaleAddresses(NetworkInterface.GetAllNetworkInterfaces()
                .Select(nic => (
                    nic.Name,
                    nic.Description,
                    nic.OperationalStatus,
                    (IEnumerable<IPAddress>)nic.GetIPProperties().UnicastAddresses.Select(u => u.Address))));
        }
        catch (NetworkInformationException) { return []; }
    }

    internal static IReadOnlyList<IPAddress> SelectTailscaleAddresses(
        IEnumerable<(string Name, string Description, OperationalStatus Status, IEnumerable<IPAddress> Addresses)> interfaces)
    {
        var found = new List<IPAddress>();
        foreach (var nic in interfaces)
        {
            if (nic.Status != OperationalStatus.Up) continue;
            bool named = nic.Name.Contains("Tailscale", StringComparison.OrdinalIgnoreCase)
                || nic.Description.Contains("Tailscale", StringComparison.OrdinalIgnoreCase);
            if (!named) continue;
            foreach (var address in nic.Addresses)
            {
                if (address.AddressFamily == AddressFamily.InterNetwork && IsTailscale(address))
                    found.Add(address);
            }
        }
        return found.Distinct().ToArray();
    }

    private static readonly string[] VirtualAdapterMarkers =
    [
        "virtual", "hyper-v", "vethernet", "vmware", "virtualbox", "vbox",
        "wsl", "tailscale", "zerotier", "wintun", "wireguard", "tap-",
        "vpn", "loopback", "bluetooth", "ndiswan", "km-test", "wi-fi direct"
    ];

    public static string? GetWiredMacAddress(IPAddress? preferredLocalAddress = null)
    {
        bool matchPreferred = preferredLocalAddress != null && !IPAddress.IsLoopback(preferredLocalAddress);
        string? bestMac = null;
        int bestScore = -1;
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up) continue;
            if (!IsWiredEthernet(nic.NetworkInterfaceType)) continue;
            if (IsVirtualAdapter(nic.Name, nic.Description)) continue;
            string? mac = FormatMacAddress(nic.GetPhysicalAddress().GetAddressBytes());
            if (mac == null) continue;

            var props = nic.GetIPProperties();
            int score = 0;
            if (matchPreferred && props.UnicastAddresses.Any(u => u.Address.Equals(preferredLocalAddress)))
                score += 100;
            if (props.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any)))
                score += 20;
            if (props.UnicastAddresses.Any(u => IsLocal(u.Address) && !IPAddress.IsLoopback(u.Address)))
                score += 10;

            if (score > bestScore)
            {
                bestScore = score;
                bestMac = mac;
            }
        }
        return bestMac;
    }

    internal static bool IsWiredEthernet(NetworkInterfaceType type) => type is
        NetworkInterfaceType.Ethernet or
        NetworkInterfaceType.GigabitEthernet or
        NetworkInterfaceType.FastEthernetT or
        NetworkInterfaceType.FastEthernetFx or
        NetworkInterfaceType.Ethernet3Megabit;

    internal static bool IsVirtualAdapter(string? name, string? description)
    {
        foreach (string marker in VirtualAdapterMarkers)
        {
            if ((!string.IsNullOrEmpty(name) && name.Contains(marker, StringComparison.OrdinalIgnoreCase))
                || (!string.IsNullOrEmpty(description) && description.Contains(marker, StringComparison.OrdinalIgnoreCase)))
                return true;
        }
        return false;
    }

    internal static string? FormatMacAddress(byte[]? bytes)
    {
        if (bytes == null || bytes.Length != 6) return null;
        bool allZero = true, allFf = true;
        foreach (byte b in bytes)
        {
            if (b != 0) allZero = false;
            if (b != 0xFF) allFf = false;
        }
        if (allZero || allFf || (bytes[0] & 0x01) != 0) return null;
        return string.Join(':', bytes.Select(b => b.ToString("X2")));
    }
}
