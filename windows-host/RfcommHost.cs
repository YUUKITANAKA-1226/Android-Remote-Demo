using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using PocketFit.Hosting;

internal sealed class RfcommHost(Socket listener, BluetoothEndpoint endpoint, SharedVirtualGamepad sharedGamepad, Action<string> log,
    bool allowSecureDesktop, Func<ServiceSettings> getSessionSettings) : IDisposable
{
    private readonly bool secureDesktopEnabled = allowSecureDesktop && WindowsInput.IsRunningAsSystem();
    private readonly object gate = new();
    private Socket? active;
    private volatile string? clientMode;
    private volatile bool listening = true;
    public string? ClientMode => clientMode;
    public bool Listening => listening;

    // Local Bluetooth adapter address, formatted like Android displays it
    // (XX:XX:XX:XX:XX:XX), or null when the listener has no usable address.
    // Issue #34: the address is sent to the Android client over the LAN session
    // so RFCOMM can connect with getRemoteDevice, no manual pairing setup.
    public string? LocalAddress
    {
        get
        {
            ulong address = endpoint.Device;
            return address == 0 ? null : FormatBluetoothAddress(address);
        }
    }

    public static RfcommHost? TryStart(SharedVirtualGamepad sharedGamepad, Action<string> log, bool allowSecureDesktop, Func<ServiceSettings> getSessionSettings)
    {
        Socket? socket = null;
        try
        {
            socket = new Socket(BluetoothEndpoint.Family, SocketType.Stream, (ProtocolType)3);
            // Require authentication + encryption (Issue #34 model): the Android
            // secure socket bonds on connect when unbonded, so no manual pairing
            // setup in Settings is needed, and the link stays authenticated.
            int enabled = 1;
            SetOption(socket, unchecked((int)0x80000001), enabled);
            SetOption(socket, 2, enabled);
            socket.Bind(new BluetoothEndpoint(0, uint.MaxValue));
            socket.Listen(1);
            var endpoint = (BluetoothEndpoint)socket.LocalEndPoint!;
            Advertise(endpoint, 0);
            log($"Bluetooth RFCOMM listening on channel {endpoint.Channel}");
            return new RfcommHost(socket, endpoint, sharedGamepad, log, allowSecureDesktop, getSessionSettings);
        }
        catch (Exception error) when (error is SocketException or PlatformNotSupportedException or InvalidOperationException)
        {
            socket?.Dispose();
            log($"Bluetooth RFCOMM could not start: {error.Message}");
            return null;
        }
    }

    public async Task Run(CancellationToken token)
    {
        try
        {
            while (!token.IsCancellationRequested)
            {
                using var socket = await listener.AcceptAsync(token);
                lock (gate) active = socket;
                try { await Handle(socket, token); }
                catch (Exception ex) when (ex is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
                {
                    log($"RFCOMM disconnected: {ex.Message}");
                }
                finally
                {
                    clientMode = null;
                    lock (gate) active = null;
                }
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (SocketException error) { log($"Bluetooth listener stopped: {error.Message}"); }
        finally { listening = false; }
    }

    private async Task Handle(Socket socket, CancellationToken token)
    {
        using var stream = new NetworkStream(socket);
        using var handshake = CancellationTokenSource.CreateLinkedTokenSource(token);
        handshake.CancelAfter(TimeSpan.FromSeconds(16));
        var (hello, identity) = await Wire.Read(stream, 32, handshake.Token);
        bool v4 = identity.AsSpan().SequenceEqual("PFR-RFCOMM4"u8);
        bool v3 = v4 || identity.AsSpan().SequenceEqual("PFR-RFCOMM3"u8);
        bool v2 = !v3 && identity.AsSpan().SequenceEqual("PFR-RFCOMM2"u8);
        bool v1 = !v3 && !v2 && identity.AsSpan().SequenceEqual("PFR-RFCOMM1"u8);
        if (hello != Wire.Hello || (!v1 && !v2 && !v3))
            throw new IOException("Unrecognized Pocket Fit Bluetooth client.");

        var gamepadTiming = getSessionSettings().ResolveGamepadTiming();
        using var gamepadLease = sharedGamepad.Acquire();
        var gamepad = gamepadLease?.Gamepad;
        using var input = new WindowsInput(secureDesktopEnabled);
        bool hasGamepad = v4 ? gamepad?.IsGamepadReady == true : gamepad != null;
        byte[] caps = (hasGamepad, v2 || v3) switch
        {
            (true, true) => "XINPUT+KB"u8.ToArray(),
            (false, true) => "MOUSE+KB"u8.ToArray(),
            (true, false) => "XINPUT"u8.ToArray(),
            (false, false) => "MOUSE"u8.ToArray()
        };
        await Wire.Write(stream, Wire.Ready, caps, handshake.Token);
        clientMode = hasGamepad ? $"ゲームパッド ({gamepad!.BackendName})・マウス・キー" : "マウス・キー";
        log($"RFCOMM client connected ({(hasGamepad ? $"XInput via {gamepad!.BackendName} and mouse/keyboard" : "mouse/keyboard")}) from {FormatBluetoothAddress(((BluetoothEndpoint)socket.RemoteEndPoint!).Device)}");

        using var sessionStop = CancellationTokenSource.CreateLinkedTokenSource(token);
        var rumbleThrottle = new RumbleThrottle();
        var responses = new RfcommResponses();
        void OnRumble(byte left, byte right)
        {
            if (!sessionStop.IsCancellationRequested && rumbleThrottle.ShouldSend(left, right))
                responses.Rumble(left, right);
        }
        if (v3) sharedGamepad.RumbleChanged += OnRumble;
        async Task SendResponses()
        {
            try { await responses.SendAsync(stream, sessionStop.Token); }
            catch (Exception ex) when (ex is OperationCanceledException or IOException or SocketException or ObjectDisposedException)
            {
                if (!sessionStop.IsCancellationRequested)
                {
                    log($"RFCOMM response failed: {ex.Message}");
                    sessionStop.Cancel();
                }
            }
        }
        var writer = SendResponses();
        var router = new InputRouter(input, () => gamepadLease?.Gamepad, secureDesktopEnabled, gamepadTiming);
        try
        {
            using var deadline = new CancellationTokenSource();
            using var cancelRegistration = sessionStop.Token.Register(static state => ((CancellationTokenSource)state!).Cancel(), deadline);
            while (!sessionStop.IsCancellationRequested)
            {
                if (!deadline.TryReset()) throw new OperationCanceledException(token);
                deadline.CancelAfter(TimeSpan.FromSeconds(8));
                var (kind, report) = await Wire.Read(stream, 9, deadline.Token);
                gamepad = gamepadLease?.Gamepad;
                if (kind == Wire.Ping && report.Length == 0)
                {
                    if (gamepad != null) await gamepad.ReleaseIfStaleAsync(deadline.Token);
                    bool ready = gamepad?.IsGamepadReady == true;
                    responses.Pong(v4 ? ready : null);
                    if (v4)
                        clientMode = ready ? $"ゲームパッド ({gamepad!.BackendName})・マウス・キー" : "マウス・キー · Xbox パッド未準備";
                    continue;
                }
                if (router.IsBlockedByLockScreen()) continue;
                if (!await router.TryDispatchCommonAsync(kind, report, deadline.Token))
                    throw new IOException("Invalid RFCOMM input report.");
            }
        }
        finally
        {
            if (v3) sharedGamepad.RumbleChanged -= OnRumble;
            await sessionStop.CancelAsync();
            await writer;
            log($"RFCOMM input: {router.TimingSummary}");
            input.Release();
            if (gamepadLease != null) await gamepadLease.Gamepad.ReleaseAllAsync(CancellationToken.None);
        }
    }

    public void Disconnect() { lock (gate) active?.Dispose(); }

    public void Dispose()
    {
        Disconnect();
        try { Advertise(endpoint, 2); }
        catch (SocketException error) { log($"SDP: {error.Message}"); }
        finally { listener.Dispose(); }
    }

    private static void SetOption(Socket socket, int option, int enabled)
    {
        if (setsockopt(socket.SafeHandle, 3, option, ref enabled, sizeof(int)) != 0)
            throw new SocketException(WSAGetLastError());
    }

    private static void Advertise(BluetoothEndpoint endpoint, int operation)
    {
        var service = new Guid("76513d1a-238f-4a30-a3fe-2c31619d285d");
        var address = endpoint.Bytes();
        var name = Marshal.StringToHGlobalUni("Pocket Fit Remote Input");
        var addressPointer = Marshal.AllocHGlobal(address.Length);
        var servicePointer = Marshal.AllocHGlobal(Marshal.SizeOf<Guid>());
        var infoPointer = Marshal.AllocHGlobal(Marshal.SizeOf<AddressInfo>());
        try
        {
            Marshal.Copy(address, 0, addressPointer, address.Length);
            Marshal.StructureToPtr(service, servicePointer, false);
            Marshal.StructureToPtr(new AddressInfo
            {
                Local = new SocketAddressInfo { Pointer = addressPointer, Length = address.Length },
                Type = (int)SocketType.Stream, Protocol = 3
            }, infoPointer, false);
            var query = new ServiceQuery
            {
                Size = Marshal.SizeOf<ServiceQuery>(), Name = name, Class = servicePointer,
                Namespace = 16, CountAddresses = 1, Addresses = infoPointer
            };
            if (WSASetServiceW(ref query, operation, 0) != 0) throw new SocketException(WSAGetLastError());
        }
        finally
        {
            Marshal.FreeHGlobal(infoPointer);
            Marshal.FreeHGlobal(servicePointer);
            Marshal.FreeHGlobal(addressPointer);
            Marshal.FreeHGlobal(name);
        }
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SocketAddressInfo { public IntPtr Pointer; public int Length; }
    [StructLayout(LayoutKind.Sequential)]
    private struct AddressInfo { public SocketAddressInfo Local, Remote; public int Type, Protocol; }
    [StructLayout(LayoutKind.Sequential)]
    private struct ServiceQuery
    {
        public int Size;
        public IntPtr Name, Class, Version, Comment;
        public int Namespace;
        public IntPtr Provider, Context;
        public int CountProtocols;
        public IntPtr Protocols, QueryString;
        public int CountAddresses;
        public IntPtr Addresses;
        public int Flags;
        public IntPtr Blob;
    }

    [DllImport("ws2_32.dll", ExactSpelling = true)]
    private static extern int WSASetServiceW(ref ServiceQuery query, int operation, int flags);
    [DllImport("ws2_32.dll", ExactSpelling = true)]
    private static extern int WSAGetLastError();
    [DllImport("ws2_32.dll", ExactSpelling = true)]
    private static extern int setsockopt(SafeSocketHandle socket, int level, int name, ref int value, int length);

    // Bluetooth device address (48-bit) as displayed by Android: XX:XX:XX:XX:XX:XX,
    // most significant byte first. The address arrives in SOCKADDR_BTH little-endian,
    // so the first displayed byte is bits 40-47 of the ulong.
    private static string FormatBluetoothAddress(ulong address)
    {
        var chars = new char[17];
        for (int i = 0; i < 6; i++)
        {
            int b = (int)((address >> (40 - 8 * i)) & 0xFF);
            chars[i * 3] = "0123456789ABCDEF"[b >> 4];
            chars[i * 3 + 1] = "0123456789ABCDEF"[b & 0xF];
            if (i < 5) chars[i * 3 + 2] = ':';
        }
        return new string(chars);
    }
}

internal sealed class BluetoothEndpoint(ulong device, uint channel) : EndPoint
{
    public const AddressFamily Family = (AddressFamily)32;
    public uint Channel => channel;
    public ulong Device => device;
    public override AddressFamily AddressFamily => Family;

    public byte[] Bytes()
    {
        // SOCKADDR_BTH is packed to one byte in the Windows SDK.
        var bytes = new byte[30];
        BinaryPrimitives.WriteUInt16LittleEndian(bytes, (ushort)Family);
        BinaryPrimitives.WriteUInt64LittleEndian(bytes.AsSpan(2), device);
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(26), channel);
        return bytes;
    }

    public override SocketAddress Serialize()
    {
        var bytes = Bytes();
        var result = new SocketAddress(Family, bytes.Length);
        for (int i = 2; i < bytes.Length; ++i) result[i] = bytes[i];
        return result;
    }

    public override EndPoint Create(SocketAddress address)
    {
        if (address.Family != Family || address.Size < 30) throw new ArgumentException("Invalid Bluetooth socket address.");
        return new BluetoothEndpoint(BinaryPrimitives.ReadUInt64LittleEndian(address.Buffer.Span[2..]),
            BinaryPrimitives.ReadUInt32LittleEndian(address.Buffer.Span[26..]));
    }
}
