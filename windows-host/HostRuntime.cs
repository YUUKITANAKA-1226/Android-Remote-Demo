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
    bool AllowSecureDesktop = false, bool Auto1080pSingleMonitor = false);
public sealed record VideoListener(IPAddress Address, int Port, string Fingerprint);
public sealed record HostApproval(Guid Id, string Device, bool RegistersDevice, string? ConfirmationCode = null);
public sealed record HostStatus(VideoListener? Video, string? Pin, HostApproval? Approval, string? StreamingClient,
    bool BluetoothListening, string? BluetoothClient, int UsbDevices = 0);

public sealed class HostRuntime(HostOptions options, Action<string> log, Action<string>? pinIssued = null,
    Action<VideoListener>? videoStarted = null, TrustedDevices? trustedDevices = null)
{
    private readonly HostState streaming = new(log);
    private readonly TrustedDevices devices = trustedDevices ?? new(options.DataDirectory ?? HostNetwork.DataDirectory);
    private readonly object trustGate = new();
    private readonly SharedVirtualGamepad sharedGamepad = new(log);
    private readonly Lazy<Task<bool>> hevcAvailable = new(() => VideoCapture.SupportsHevcAsync(options.Ffmpeg));
    private readonly Lazy<Task<bool>> av1Available = new(() => VideoCapture.SupportsAv1Async(options.Ffmpeg));
    private volatile RfcommHost? rfcomm;
    private volatile VideoListener? video;
    private volatile UsbAdbBridge? usbBridge;

    public HostStatus Status => streaming.GetStatus(video, rfcomm?.Listening == true, rfcomm?.ClientMode, usbBridge?.ConnectedCount ?? 0);

    public bool Approve(Guid requestId) => streaming.Respond(requestId, true);
    public bool Reject(Guid requestId) => streaming.Respond(requestId, false);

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
        using var bluetooth = options.Bluetooth ? RfcommHost.TryStart(sharedGamepad, log, options.AllowSecureDesktop) : null;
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
        using var listener = new TcpListener(bindAddress, 47990);
        listener.Start(4);
        TcpListener? loopbackListener = null;
        if (!options.ListenAllLocal && !IPAddress.IsLoopback(bindAddress))
        {
            try
            {
                loopbackListener = new TcpListener(IPAddress.Loopback, 47990);
                loopbackListener.Start(4);
            }
            catch (SocketException)
            {
                loopbackListener?.Dispose();
                loopbackListener = null;
            }
        }
        var info = new VideoListener(address, 47990, certificate.GetCertHashString(HashAlgorithmName.SHA256));
        video = info;
        log($"Pocket Fit Host listening on {(options.ListenAllLocal ? $"all local interfaces ({address}:47990)" : listener.LocalEndpoint)} ({options.Encoder})");
        videoStarted?.Invoke(info);
        NewPin();
        using var discoveryStop = CancellationTokenSource.CreateLinkedTokenSource(stop);
        using var discovery = HostDiscovery.TryStart(info, options.ListenAllLocal, log);
        var discoveryTask = discovery?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        using var adbBridge = options.EnableUsbAdb ? new UsbAdbBridge(47990, log) : null;
        usbBridge = adbBridge;
        var usbTask = adbBridge?.RunAsync(discoveryStop.Token) ?? Task.CompletedTask;
        async Task AcceptLoop(TcpListener source)
        {
            while (!stop.IsCancellationRequested)
            {
                var socket = await source.AcceptTcpClientAsync(stop);
                if (socket.Client.RemoteEndPoint is not IPEndPoint peer || !HostNetwork.IsLocal(peer.Address) || !streaming.TryReserve(socket))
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
                using var ssl = new SslStream(socket.GetStream());
                using var handshake = new CancellationTokenSource(TimeSpan.FromSeconds(8));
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

                string device = $"{hello.Name} ({peer.Address})";
                if (!await Authorize(ssl, socket, hello, device, handshake.Token)) return;

                VideoCodec codec = VideoCodec.H264;
                if (hello.PreferAv1 && options.Encoder == "nvenc" && await av1Available.Value)
                {
                    codec = VideoCodec.Av1;
                }
                else if ((hello.PreferAv1 || hello.PreferHevc) && options.Encoder == "nvenc" && await hevcAvailable.Value)
                {
                    codec = VideoCodec.Hevc;
                    if (hello.PreferAv1) log("AV1 が使えないため HEVC で配信します。");
                }
                else if (hello.PreferAv1 || hello.PreferHevc)
                {
                    log($"{(hello.PreferAv1 ? "AV1" : "HEVC")} が使えないため H.264 で配信します。");
                }

                var allMonitors = DxgiDisplay.EnumerateMonitors();
                DxgiMonitor? selectedMonitor = hello.MonitorIndex >= 0 && allMonitors.Count > 0
                    ? allMonitors[hello.MonitorIndex % allMonitors.Count]
                    : DxgiDisplay.FindMonitor(allMonitors, options.MonitorId);
                stop.ThrowIfCancellationRequested();
                using var displayMode = options.Auto1080pSingleMonitor && hello.Height == 1080 && allMonitors.Count == 1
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
                var monitorBounds = selectedMonitor != null
                    ? (selectedMonitor.Left, selectedMonitor.Top, selectedMonitor.Width, selectedMonitor.Height)
                    : (0, 0, primary.Width, primary.Height);
                var size = VideoCapture.Fit(monitorBounds.Item3, monitorBounds.Item4, hello.Height);
                bool isUsb = IPAddress.IsLoopback(peer.Address);
                using var udpMedia = !isUsb && hello.PreferUdp ? UdpMediaSession.TryCreate(peer.Address, log) : null;
                await using var stream = new RemoteSession(ssl, options.Ffmpeg, options.Encoder, selectedMonitor,
                    monitorBounds, size, hello.Fps, hello.Bitrate, options.MutePcSpeaker, sharedGamepad, isUsb, log,
                    monitorCount, activeMonitorIndex, options.AllowSecureDesktop, codec, hello.AdaptiveBitrate,
                    hello.PreferOpus, udpMedia, hello.SupportsRumble);
                streaming.SetStreamingClient(isUsb ? $"{hello.Name} (USB-C)" : device);
                string codecName = codec.ToDisplayName();
                string audioName = hello.PreferOpus ? "Opus" : "PCM";
                string transportName = udpMedia != null ? "UDP+TLS" : "TLS/TCP";
                log($"Streaming to {(isUsb ? "USB-C" : peer.Address.ToString())}: {size.Width}x{size.Height} at {hello.Fps} fps, {codecName}/{audioName}/{transportName} ({selectedMonitor?.Label ?? "Primary"})");
                await stream.Run(stop);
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

    private async Task<bool> Authorize(Stream ssl, TcpClient socket, StreamHello hello, string displayName, CancellationToken handshake)
    {
        bool unlockedDesktop = WindowsInput.IsDefaultDesktop();
        if (!unlockedDesktop && hello.Method != LoginMethod.Registered)
        {
            await Wire.Write(ssl, Wire.Error, "PCがロック中のため、登録済み端末のみ接続できます。"u8.ToArray(), handshake);
            return false;
        }

        if (hello.Method is LoginMethod.LegacyPin or LoginMethod.Pair && !streaming.CheckPin(hello.Pin))
        {
            await Wire.Write(ssl, Wire.Error, "PINが無効です。Windowsで新しいPINを発行してください。"u8.ToArray(), handshake);
            return false;
        }

        if (hello.Method != LoginMethod.LegacyPin)
        {
            using var key = hello.ReadKey(out string keyId);
            byte[]? challenge = key == null ? null : await StreamHello.VerifyAsync(ssl, key, handshake);
            if (challenge == null)
            {
                await Wire.Write(ssl, Wire.Error, "端末の鍵を確認できませんでした。"u8.ToArray(), handshake);
                return false;
            }

            if (hello.Method is LoginMethod.Registered or LoginMethod.ApprovePair)
            {
                bool trusted;
                lock (trustGate)
                {
                    trusted = devices.Contains(keyId);
                    if (trusted) streaming.Authenticate(keyId);
                }
                if (trusted)
                {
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
            if (!await Confirm(ssl, socket, displayName, true, confirmationCode)) return false;
            using var saved = new CancellationTokenSource(TimeSpan.FromSeconds(2));
            try
            {
                lock (trustGate)
                {
                    devices.Register(keyId, hello.Name);
                    streaming.Authenticate(keyId);
                }
            }
            catch (Exception error) when (IsHostFailure(error))
            {
                log($"端末を登録できませんでした。{error.Message}");
                await Wire.Write(ssl, Wire.Error, "Windows側で端末の登録情報を保存できませんでした。"u8.ToArray(), saved.Token);
                return false;
            }
            await Wire.Write(ssl, Wire.Paired, [], saved.Token);
            return true;
        }

        return await Confirm(ssl, socket, displayName, false);
    }

    private async Task<bool> Confirm(Stream ssl, TcpClient socket, string device, bool registersDevice, string? confirmationCode = null)
    {
        if (await streaming.RequestApproval(socket, device, registersDevice, confirmationCode)) return true;
        using var rejected = new CancellationTokenSource(TimeSpan.FromSeconds(2));
        await Wire.Write(ssl, Wire.Error, "PC側で接続が承認されませんでした。"u8.ToArray(), rejected.Token);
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
