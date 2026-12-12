using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace PocketFit.Hosting;

public sealed record HostOptions(IPAddress? Address, string Ffmpeg, string Encoder, bool Bluetooth,
    string? MonitorId = null, bool MutePcSpeaker = false, bool ListenAllLocal = false,
    string? DataDirectory = null, bool UseMachineKeySet = false, bool EnableUsbAdb = true,
    bool AllowSecureDesktop = false, bool Auto1080pSingleMonitor = false,
    Func<(string Ssid, string Passphrase, string? Authentication)?>? HotspotCredentialsProvider = null,
    Func<ServiceSettings>? SessionSettingsProvider = null);
public sealed record VideoListener(IPAddress Address, int Port, string Fingerprint);
public sealed record HostApproval(Guid Id, string Device, bool RegistersDevice, string? ConfirmationCode = null);
public sealed record HostStatus(VideoListener? Video, string? Pin, HostApproval? Approval, string? StreamingClient,
    bool BluetoothListening, string? BluetoothClient, int UsbDevices = 0);

public sealed class HostRuntime(HostOptions options, Action<string> log, Action<string>? pinIssued = null,
    Action<VideoListener>? videoStarted = null, TrustedDevices? trustedDevices = null)
{
    private const string SessionBusyMessage = "別の端末が配信中です。";
    private readonly HostState streaming = new(log);
    private readonly TrustedDevices devices = trustedDevices ?? new(options.DataDirectory ?? HostNetwork.DataDirectory);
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
            if (!devices.Forget(keyId)) return false;
            streaming.Disconnect(keyId);
            return true;
        }
    }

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
        IPAddress bindAddress = options.ListenAllLocal ? IPAddress.Any : address;
        using var listener = new TcpListener(bindAddress, HostNetwork.StreamingPort);
        listener.Start(4);
        TcpListener? loopbackListener = null;
        if (!options.ListenAllLocal && !IPAddress.IsLoopback(bindAddress))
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
        var info = new VideoListener(address, HostNetwork.StreamingPort, certificate.GetCertHashString(HashAlgorithmName.SHA256));
        video = info;
        log($"Pocket Fit Host listening on {(options.ListenAllLocal ? $"all local interfaces ({address}:{HostNetwork.StreamingPort})" : listener.LocalEndpoint)} ({options.Encoder})");
        videoStarted?.Invoke(info);
        NewPin();
        using var discoveryStop = CancellationTokenSource.CreateLinkedTokenSource(stop);
        using var discovery = HostDiscovery.TryStart(info, options.ListenAllLocal, log,
            options.HotspotCredentialsProvider != null ? () => options.HotspotCredentialsProvider()?.Ssid : null);
        var discoveryTask = discovery?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        using var adbBridge = options.EnableUsbAdb ? new UsbAdbBridge(HostNetwork.StreamingPort, log) : null;
        usbBridge = adbBridge;
        var usbTask = adbBridge?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        async Task AcceptLoop(TcpListener source)
        {
            while (!stop.IsCancellationRequested)
            {
                var socket = await source.AcceptTcpClientAsync(stop);
                if (socket.Client.RemoteEndPoint is not IPEndPoint peer || !HostNetwork.IsLocal(peer.Address) || !streaming.TryBeginHandshake(socket, peer.Address))
                {
                    socket.Dispose();
                    continue;
                }
                _ = Serve(socket, peer, certificate, stop);
            }
        }
        try
        {
            if (loopbackListener != null)
                await Task.WhenAll(AcceptLoop(listener), AcceptLoop(loopbackListener));
            else
                await AcceptLoop(listener);
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        finally
        {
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

    private async Task Serve(TcpClient socket, IPEndPoint peer, X509Certificate2 certificate, CancellationToken stop)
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
                    await HandleHotspotSyncAsync(ssl, peer.Address, hello, handshake.Token);
                    return;
                }

                string device = $"{hello.Name} ({peer.Address})";
                if (!await Authorize(ssl, socket, peer.Address, hello, device, handshake.Token)) return;

                VideoCodec codec = await SelectVideoCodecAsync(hello);
                stop.ThrowIfCancellationRequested();
                var (selectedMonitor, monitorBounds, monitorCount, activeMonitorIndex, displayMode) = ResolveMonitorAndMode(hello);
                using (displayMode)
                {
                    var size = VideoCapture.Fit(monitorBounds.Width, monitorBounds.Height, hello.Height);
                    bool isUsb = IPAddress.IsLoopback(peer.Address);
                    var altHotspot = !isUsb && hello.PreferUdp && hello.PreferDualUdp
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
                    var sessionConfig = new RemoteSessionConfig(
                        options.Ffmpeg, options.Encoder, selectedMonitor, monitorBounds, size,
                        hello.Fps, hello.Bitrate, options.MutePcSpeaker, isUsb,
                        tuning, monitorCount, activeMonitorIndex, options.AllowSecureDesktop, codec,
                        hello.AdaptiveBitrate, hello.PreferOpus, hello.SupportsRumble, hello.PreferSubframes,
                        hello.PreferUdpPcm, hello.PreferOpus5, hello.ProbeOnly, hello.MaxFpsOrDefault,
                        hello.MaxHeightOrDefault, hello.PreferLargeVbv, rfcomm?.LocalAddress);
                    await using var stream = new RemoteSession(ssl, sessionConfig, sharedGamepad, log, udpMedia);
                    streaming.SetStreamingClient(isUsb ? $"{hello.Name} (USB-C)" : device);
                    string codecName = codec.ToDisplayName();
                    string audioName = hello.PreferOpus
                        ? (hello.PreferOpus5 ? "Opus5" : "Opus")
                        : (hello.PreferUdpPcm && udpMedia != null ? "PCM5" : "PCM");
                    string transportName = udpMedia != null ? "UDP+TLS" : "TLS/TCP";
                    log($"Streaming to {(isUsb ? "USB-C" : peer.Address.ToString())}: {size.Width}x{size.Height} at {hello.Fps} fps, {codecName}/{audioName}/{transportName} ({selectedMonitor?.Label ?? "Primary"})");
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

    private (DxgiMonitor? Monitor, (int Left, int Top, int Width, int Height) Bounds, int MonitorCount, int ActiveIndex, IDisposable? DisplayMode)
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
        var primary = WindowsInput.DesktopBounds();
        (int Left, int Top, int Width, int Height) monitorBounds = selectedMonitor != null
            ? (selectedMonitor.Left, selectedMonitor.Top, selectedMonitor.Width, selectedMonitor.Height)
            : (0, 0, primary.Width, primary.Height);
        return (selectedMonitor, monitorBounds, monitorCount, activeMonitorIndex, displayMode);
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

    private static Task WriteErrorAsync(Stream ssl, string message, CancellationToken token) =>
        Wire.Write(ssl, Wire.Error, System.Text.Encoding.UTF8.GetBytes(message), token);

    private async Task<bool> Authorize(Stream ssl, TcpClient socket, IPAddress peerAddress, StreamHello hello, string displayName, CancellationToken handshake)
    {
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
                bool activated = false;
                lock (trustGate)
                {
                    trusted = devices.Contains(keyId);
                    if (trusted) activated = streaming.TryActivateSession(socket, keyId);
                }
                if (trusted)
                {
                    if (!activated)
                    {
                        await WriteErrorAsync(ssl, SessionBusyMessage, handshake);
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
                    activated = streaming.TryActivateSession(socket, keyId);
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
}
