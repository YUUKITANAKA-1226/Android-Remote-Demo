using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using Microsoft.Win32;
using Viiper.Client;
using Viiper.Client.Devices.Keyboard;
using Viiper.Client.Devices.Mouse;
using Viiper.Client.Devices.Xbox360;
using Viiper.Client.Types;

namespace PocketFit.Hosting;

public static class ViiperEnvironment
{
    public const string UsbIpReleasesUrl = "https://github.com/vadimgrn/usbip-win2/releases/latest";

    public static string InstalledPath => Path.Combine(HostNetwork.DataDirectory, "VIIPER", "viiper.exe");

    public static bool IsUsbIpDriverInstalled()
    {
        try
        {
            using var ude = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\usbip2_ude");
            if (ude != null) return true;
            using var vhci = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\usbip2_vhci");
            return vhci != null;
        }
        catch (Exception ex) when (ex is System.Security.SecurityException or UnauthorizedAccessException or IOException)
        {
            return false;
        }
    }

    public static string? FindExecutable(bool trustedOnly = false)
    {
        if (trustedOnly || WindowsInput.IsRunningAsSystem())
            return HostStorage.FindTrustedViiper();

        if (File.Exists(HostStorage.MachineViiperPath)) return HostStorage.MachineViiperPath;
        if (File.Exists(InstalledPath)) return InstalledPath;
        string sibling = Path.Combine(AppContext.BaseDirectory, "viiper.exe");
        if (File.Exists(sibling)) return sibling;
        foreach (string folder in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator, StringSplitOptions.RemoveEmptyEntries))
        {
            string trimmed = folder.Trim().Trim('"');
            if (!Path.IsPathFullyQualified(trimmed)) continue;
            string candidate = Path.Combine(trimmed, "viiper.exe");
            if (File.Exists(candidate)) return candidate;
        }
        return null;
    }

    public static string DescribeStatus(bool trustedOnly = false)
    {
        bool hasDriver = IsUsbIpDriverInstalled();
        bool hasViiper = FindExecutable(trustedOnly) != null;
        return (hasDriver, hasViiper) switch
        {
            (true, true) => "準備完了（VIIPER + usbip-win2）",
            (false, true) => "usbip-win2 未導入（VIIPER 導入済み）",
            (true, false) => "VIIPER 未導入（usbip-win2 導入済み）",
            (false, false) => "未導入（VIIPER + usbip-win2 で XInput 対応）"
        };
    }
}

internal sealed class ViiperGamepad : IVirtualGamepad
{
    private const int SendTimeoutMs = 2000;
    private const long RecoveryCooldownMs = 2500;
    private readonly Process server;
    private readonly Action<string> log;
    private readonly CancellationTokenSource lifetime = new();
    private readonly Task initTask;
    private readonly SemaphoreSlim gate = new(1, 1);
    private readonly SemaphoreSlim recoveryGate = new(1, 1);
    private readonly Xbox360Input padBuffer = new() { Buttons = 0, Lt = 0, Rt = 0, Lx = 0, Ly = 0, Rx = 0, Ry = 0, Reserved = new byte[6] };
    private readonly MouseInput mouseBuffer = new() { Buttons = 0, Dx = 0, Dy = 0, Wheel = 0, Pan = 0 };
    private ViiperClient? client;
    private volatile ViiperDevice? gamepadDevice;
    private volatile ViiperDevice? mouseDevice;
    private volatile ViiperDevice? keyboardDevice;
    private volatile string? gamepadDevId;
    private volatile string? mouseDevId;
    private volatile string? keyboardDevId;
    private volatile bool initialized;
    private volatile bool faulted;
    private int consecutiveGamepadFailures;
    private long nextRecoveryAttempt;
    private uint busId;
    private byte lastKeyModifiers;
    private byte[] lastHidKeys = [];
    private long lastUpdate;
    private bool needsRelease;

    public string BackendName => "VIIPER";
    public bool SupportsPointer => mouseDevice != null;
    public bool SupportsKeyboard => keyboardDevice != null;
    public bool IsHealthy => !faulted && !lifetime.IsCancellationRequested && !server.HasExited;
    public event Action<byte, byte>? RumbleChanged;

    private ViiperGamepad(Process server, int apiPort, Func<bool> attachFailed, Action<string> log)
    {
        this.server = server;
        this.log = log;
        initTask = InitializeAsync(apiPort, attachFailed);
    }

    public static ViiperGamepad StartInBackground(string executable, Action<string> log)
    {
        int usbPort = AllocateLoopbackPort();
        int apiPort = AllocateLoopbackPort();
        if (apiPort == usbPort) apiPort = AllocateLoopbackPort();

        var info = new ProcessStartInfo(executable)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true
        };
        foreach (string arg in new[]
        {
            "server",
            $"--usb.addr=127.0.0.1:{usbPort}",
            $"--api.addr=127.0.0.1:{apiPort}",
            "--api.auto-attach-local-client",
            "--api.auto-attach-windows-native",
            "--api.require-local-host-auth",
            "--api.device-handler-connect-timeout=30s",
            "--connection-timeout=30s",
            "--usb.write-batch-flush-interval=0",
            "--no-tray",
            "--update-notify=none",
            "--log.level=warn"
        }) info.ArgumentList.Add(arg);

        var process = Process.Start(info) ?? throw new IOException("VIIPER サーバーを起動できませんでした。");
        bool attachFailed = false;
        void HandleOutput(string? line)
        {
            if (string.IsNullOrWhiteSpace(line)) return;
            if (line.Contains("usbip-win2 driver not found", StringComparison.OrdinalIgnoreCase) ||
                line.Contains("Auto-attach prerequisites not met", StringComparison.OrdinalIgnoreCase))
            {
                attachFailed = true;
            }
            log($"[VIIPER] {line}");
        }
        process.OutputDataReceived += (_, e) => HandleOutput(e.Data);
        process.ErrorDataReceived += (_, e) => HandleOutput(e.Data);
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();

        return new ViiperGamepad(process, apiPort, () => attachFailed, log);
    }

    private async Task InitializeAsync(int apiPort, Func<bool> attachFailed)
    {
        try
        {
            using var startup = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            startup.CancelAfter(TimeSpan.FromSeconds(45));

            var connectedClient = await ConnectAndPingAsync(server, apiPort, attachFailed, startup.Token);
            client = connectedClient;
            var bus = await connectedClient.BusCreateAsync(null, startup.Token);
            busId = bus.BusID;

            // Attach & connect each device sequentially so usbip-win2 IOCTL calls never overlap
            // and each device enters active streaming immediately after attach.
            var (pad, padId) = await AttachDeviceAsync(connectedClient, busId, "xbox360", "Xbox 360", outputBytes: 2, startup.Token);
            gamepadDevId = padId;
            gamepadDevice = pad;
            if (pad != null) await SendPadNeutralAsync(pad, startup.Token);

            var (mouse, mId) = await AttachDeviceAsync(connectedClient, busId, "mouse", "USB Mouse", outputBytes: 0, startup.Token);
            mouseDevId = mId;
            mouseDevice = mouse;
            if (mouse != null) await SendMouseNeutralAsync(mouse, startup.Token);

            var (kb, kbId) = await AttachDeviceAsync(connectedClient, busId, "keyboard", "USB Keyboard", outputBytes: 1, startup.Token);
            keyboardDevId = kbId;
            keyboardDevice = kb;
            if (kb != null) await SendKeyboardNeutralAsync(kb, startup.Token);

            initialized = true;
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER initialization error (falling back to Windows input where unavailable): {ex.Message}");
            faulted = true;
        }
    }

    private async Task<(ViiperDevice? Device, string? DevId)> AttachDeviceAsync(ViiperClient c, uint bus, string type, string label, int outputBytes, CancellationToken token)
    {
        try
        {
            using var perDevice = CancellationTokenSource.CreateLinkedTokenSource(token);
            perDevice.CancelAfter(TimeSpan.FromSeconds(15));
            var created = await c.BusDeviceAddAsync(bus, new DeviceCreateRequest { Type = type }, perDevice.Token);
            var dev = await c.ConnectDeviceAsync(created.BusID, created.DevID, perDevice.Token);
            if (outputBytes > 0)
            {
                // Drain game rumble (Xbox 360 = 2B) / LED (Keyboard = 1B) output reports so VIIPER never stalls on a full TCP recv buffer.
                bool isXbox = type == "xbox360";
                dev.OnOutput = async stream =>
                {
                    byte[] sink = new byte[outputBytes];
                    await stream.ReadExactlyAsync(sink, lifetime.Token);
                    if (isXbox) RumbleChanged?.Invoke(sink[0], sink[1]);
                };
            }
            dev.OnDisconnect = () => OnDeviceDisconnected(type, label, dev);
            log($"VIIPER {label} ready (bus {created.BusID}-{created.DevID})");
            return (dev, created.DevID);
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { throw; }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER {label} attach skipped: {ex.Message}");
            return (null, null);
        }
    }

    private void OnDeviceDisconnected(string type, string label, ViiperDevice disconnected)
    {
        if (lifetime.IsCancellationRequested) return;
        bool wasActive = false;
        switch (type)
        {
            case "xbox360":
                if (ReferenceEquals(gamepadDevice, disconnected)) { gamepadDevice = null; wasActive = true; }
                break;
            case "mouse":
                if (ReferenceEquals(mouseDevice, disconnected)) { mouseDevice = null; wasActive = true; }
                break;
            case "keyboard":
                if (ReferenceEquals(keyboardDevice, disconnected)) { keyboardDevice = null; wasActive = true; }
                break;
        }
        if (!wasActive) return;
        log($"VIIPER {label} disconnected unexpectedly; scheduling automatic recovery.");
        _ = SafeDisposeAsync(disconnected);
        if (type == "xbox360") TriggerGamepadRecovery();
    }

    public async ValueTask UpdateAsync(byte[] report, CancellationToken token)
    {
        var dev = gamepadDevice;
        if (dev == null)
        {
            if (initialized && !faulted) TriggerGamepadRecovery();
            return;
        }
        var state = VirtualGamepadFactory.DecodeReport(report);
        await gate.WaitAsync(token);
        try
        {
            dev = gamepadDevice;
            if (dev == null) return;
            padBuffer.Buttons = state.Buttons;
            padBuffer.Lt = state.Lt;
            padBuffer.Rt = state.Rt;
            padBuffer.Lx = state.Lx;
            padBuffer.Ly = state.Ly;
            padBuffer.Rx = state.Rx;
            padBuffer.Ry = state.Ry;
            using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            sendCts.CancelAfter(SendTimeoutMs);
            await dev.SendAsync(padBuffer, sendCts.Token);
            consecutiveGamepadFailures = 0;
            lastUpdate = Environment.TickCount64;
            needsRelease = true;
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER Xbox 360 send failed ({ex.GetType().Name}: {ex.Message}); recovering gamepad.");
            if (ReferenceEquals(gamepadDevice, dev)) gamepadDevice = null;
            _ = SafeDisposeAsync(dev);
            TriggerGamepadRecovery();
        }
        finally { gate.Release(); }
    }

    public async ValueTask UpdatePointerAsync(byte buttons, short dx, short dy, short wheel, CancellationToken token)
    {
        var dev = mouseDevice;
        if (dev == null) return;
        await gate.WaitAsync(token);
        try
        {
            dev = mouseDevice;
            if (dev == null) return;
            mouseBuffer.Buttons = (byte)(buttons & 0x1F);
            mouseBuffer.Dx = dx;
            mouseBuffer.Dy = dy;
            mouseBuffer.Wheel = (short)Math.Clamp((int)wheel, -12, 12);
            mouseBuffer.Pan = 0;
            using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            sendCts.CancelAfter(SendTimeoutMs);
            await dev.SendAsync(mouseBuffer, sendCts.Token);
            lastUpdate = Environment.TickCount64;
            if (mouseBuffer.Buttons != 0) needsRelease = true;
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER USB Mouse send failed ({ex.Message}); falling back to Windows input.");
            if (ReferenceEquals(mouseDevice, dev)) mouseDevice = null;
            _ = SafeDisposeAsync(dev);
        }
        finally { gate.Release(); }
    }

    public async ValueTask UpdateKeyboardAsync(byte modifiers, ReadOnlyMemory<byte> windowsVks, CancellationToken token)
    {
        var dev = keyboardDevice;
        if (dev == null) return;
        byte[] hidKeys = MapWindowsVksToHid(windowsVks.Span);
        byte maskedMods = (byte)(modifiers & 0x0F);

        await gate.WaitAsync(token);
        try
        {
            dev = keyboardDevice;
            if (dev == null) return;
            if (maskedMods == lastKeyModifiers && hidKeys.AsSpan().SequenceEqual(lastHidKeys)) return;

            using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            sendCts.CancelAfter(SendTimeoutMs);
            bool hadKeys = lastHidKeys.Length > 0;
            bool hasKeys = hidKeys.Length > 0;
            if (!hadKeys && hasKeys && maskedMods != 0 && maskedMods != lastKeyModifiers)
            {
                await dev.SendAsync(new KeyboardInput { Modifiers = maskedMods, Count = 0, Keys = [] }, sendCts.Token);
            }
            else if (hadKeys && !hasKeys && lastKeyModifiers != 0 && maskedMods == 0)
            {
                await dev.SendAsync(new KeyboardInput { Modifiers = lastKeyModifiers, Count = 0, Keys = [] }, sendCts.Token);
            }

            await dev.SendAsync(new KeyboardInput { Modifiers = maskedMods, Count = (byte)hidKeys.Length, Keys = hidKeys }, sendCts.Token);
            lastKeyModifiers = maskedMods;
            lastHidKeys = hidKeys;
            lastUpdate = Environment.TickCount64;
            if (maskedMods != 0 || hasKeys) needsRelease = true;
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER USB Keyboard send failed ({ex.Message}); falling back to Windows input.");
            if (ReferenceEquals(keyboardDevice, dev)) keyboardDevice = null;
            _ = SafeDisposeAsync(dev);
        }
        finally { gate.Release(); }
    }

    public async ValueTask ReleaseIfStaleAsync(CancellationToken token)
    {
        await gate.WaitAsync(token);
        try
        {
            if (!needsRelease || Environment.TickCount64 - lastUpdate < 750) return;
            await SendAllNeutralLockedAsync(lifetime.Token);
            needsRelease = false;
        }
        finally { gate.Release(); }
    }

    private void TriggerGamepadRecovery()
    {
        if (lifetime.IsCancellationRequested || faulted) return;
        long now = Environment.TickCount64;
        long scheduled = Volatile.Read(ref nextRecoveryAttempt);
        if (now < scheduled) return;
        if (Interlocked.CompareExchange(ref nextRecoveryAttempt, now + RecoveryCooldownMs, scheduled) != scheduled) return;
        _ = Task.Run(RecoverGamepadAsync);
    }

    private async Task RecoverGamepadAsync()
    {
        if (lifetime.IsCancellationRequested || faulted) return;
        if (!await recoveryGate.WaitAsync(0)) return;
        try
        {
            if (gamepadDevice != null || lifetime.IsCancellationRequested) return;
            if (server.HasExited || client == null || busId == 0)
            {
                log("VIIPER server is unavailable; marking virtual gamepad for full restart.");
                faulted = true;
                return;
            }

            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            timeout.CancelAfter(TimeSpan.FromSeconds(12));

            try
            {
                await client.PingAsync(timeout.Token);
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                log($"VIIPER server ping failed during recovery ({ex.Message}); requesting full restart.");
                faulted = true;
                return;
            }

            string? oldId = gamepadDevId;
            if (!string.IsNullOrEmpty(oldId))
            {
                try { await client.BusDeviceRemoveAsync(busId, oldId, timeout.Token); }
                catch { }
                gamepadDevId = null;
            }

            var (fresh, freshId) = await AttachDeviceAsync(client, busId, "xbox360", "Xbox 360", outputBytes: 2, timeout.Token);
            if (fresh != null)
            {
                gamepadDevId = freshId;
                gamepadDevice = fresh;
                consecutiveGamepadFailures = 0;
                await SendPadNeutralAsync(fresh, timeout.Token);
                log("VIIPER Xbox 360 controller recovered automatically.");
            }
            else if (++consecutiveGamepadFailures >= 2)
            {
                log("VIIPER Xbox 360 re-attach failed repeatedly; requesting full VIIPER restart.");
                faulted = true;
            }
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            log($"VIIPER Xbox 360 recovery failed: {ex.Message}");
            if (++consecutiveGamepadFailures >= 2) faulted = true;
        }
        finally
        {
            recoveryGate.Release();
        }
    }

    private async Task SendPadNeutralAsync(ViiperDevice dev, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try
        {
            padBuffer.Buttons = 0; padBuffer.Lt = 0; padBuffer.Rt = 0;
            padBuffer.Lx = 0; padBuffer.Ly = 0; padBuffer.Rx = 0; padBuffer.Ry = 0;
            await dev.SendAsync(padBuffer, token);
        }
        finally { gate.Release(); }
    }

    private async Task SendMouseNeutralAsync(ViiperDevice dev, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try
        {
            mouseBuffer.Buttons = 0; mouseBuffer.Dx = 0; mouseBuffer.Dy = 0; mouseBuffer.Wheel = 0; mouseBuffer.Pan = 0;
            await dev.SendAsync(mouseBuffer, token);
        }
        finally { gate.Release(); }
    }

    private async Task SendKeyboardNeutralAsync(ViiperDevice dev, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try
        {
            lastKeyModifiers = 0; lastHidKeys = [];
            await dev.SendAsync(new KeyboardInput { Modifiers = 0, Count = 0, Keys = [] }, token);
        }
        finally { gate.Release(); }
    }

    private async Task SendAllNeutralLockedAsync(CancellationToken token)
    {
        using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(token);
        sendCts.CancelAfter(SendTimeoutMs);
        if (gamepadDevice is { } pad)
        {
            padBuffer.Buttons = 0; padBuffer.Lt = 0; padBuffer.Rt = 0;
            padBuffer.Lx = 0; padBuffer.Ly = 0; padBuffer.Rx = 0; padBuffer.Ry = 0;
            try { await pad.SendAsync(padBuffer, sendCts.Token); }
            catch (Exception ex) when (ex is not OutOfMemoryException and not OperationCanceledException)
            {
                log($"VIIPER Xbox 360 neutral reset failed ({ex.Message}); recovering gamepad.");
                if (ReferenceEquals(gamepadDevice, pad)) gamepadDevice = null;
                _ = SafeDisposeAsync(pad);
                TriggerGamepadRecovery();
            }
        }
        if (mouseDevice is { } mouse)
        {
            mouseBuffer.Buttons = 0; mouseBuffer.Dx = 0; mouseBuffer.Dy = 0; mouseBuffer.Wheel = 0; mouseBuffer.Pan = 0;
            try { await mouse.SendAsync(mouseBuffer, sendCts.Token); } catch { }
        }
        if (keyboardDevice is { } kb)
        {
            lastKeyModifiers = 0; lastHidKeys = [];
            try { await kb.SendAsync(new KeyboardInput { Modifiers = 0, Count = 0, Keys = [] }, sendCts.Token); } catch { }
        }
    }

    public async ValueTask DisposeAsync()
    {
        lifetime.Cancel();
        try { await initTask.WaitAsync(TimeSpan.FromSeconds(2)); }
        catch { }

        try
        {
            using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(1));
            await gate.WaitAsync(stop.Token);
            try { await SendAllNeutralLockedAsync(stop.Token); }
            finally { gate.Release(); }
        }
        catch { }

        if (keyboardDevice is { } kb) await SafeDisposeAsync(kb);
        if (mouseDevice is { } mouse) await SafeDisposeAsync(mouse);
        if (gamepadDevice is { } pad) await SafeDisposeAsync(pad);
        if (client is { } c)
        {
            if (busId != 0)
            {
                try
                {
                    using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(1));
                    await c.BusRemoveAsync(busId, stop.Token);
                }
                catch { }
            }
            c.Dispose();
        }
        KillProcess(server);
        lifetime.Dispose();
        gate.Dispose();
        recoveryGate.Dispose();
    }

    private static byte[] MapWindowsVksToHid(ReadOnlySpan<byte> vks)
    {
        Span<byte> result = stackalloc byte[6];
        int count = 0;
        for (int i = 0; i < vks.Length && count < result.Length; i++)
        {
            byte hid = WindowsVkToHid(vks[i]);
            if (hid == 0) continue;
            bool dup = false;
            for (int j = 0; j < count; j++) if (result[j] == hid) { dup = true; break; }
            if (!dup) result[count++] = hid;
        }
        return count == 0 ? [] : result[..count].ToArray();
    }

    private static byte WindowsVkToHid(byte vk) => vk switch
    {
        >= 0x41 and <= 0x5A => (byte)(0x04 + (vk - 0x41)), // A-Z
        >= 0x31 and <= 0x39 => (byte)(0x1E + (vk - 0x31)), // 1-9
        0x30 => 0x27,                                       // 0
        >= 0x70 and <= 0x7B => (byte)(0x3A + (vk - 0x70)), // F1-F12
        0x0D => 0x28, // Enter
        0x1B => 0x29, // Escape
        0x08 => 0x2A, // Backspace
        0x09 => 0x2B, // Tab
        0x20 => 0x2C, // Space
        0x2D => 0x49, // Insert
        0x24 => 0x4A, // Home
        0x21 => 0x4B, // PageUp
        0x2E => 0x4C, // Delete
        0x23 => 0x4D, // End
        0x22 => 0x4E, // PageDown
        0x27 => 0x4F, // Right
        0x25 => 0x50, // Left
        0x28 => 0x51, // Down
        0x26 => 0x52, // Up
        0xBD => 0x2D, // -  (VK_OEM_MINUS)
        0xDE => 0x2E, // ^  (VK_OEM_7 on JIS)
        0xDC => 0x89, // ¥  (VK_OEM_5 / Int3 on JIS)
        0xC0 => 0x2F, // @  (VK_OEM_3 on JIS)
        0xDB => 0x30, // [  (VK_OEM_4 on JIS)
        0xDD => 0x31, // ]  (VK_OEM_6 on JIS)
        0xBB => 0x33, // ;  (VK_OEM_PLUS on JIS)
        0xBA => 0x34, // :  (VK_OEM_1 on JIS)
        0xF3 or 0xF4 => 0x35, // 半角/全角 (Hankaku/Zenkaku)
        0x1C => 0x8A, // 変換 (VK_CONVERT / Int4)
        0x1D => 0x8B, // 無変換 (VK_NONCONVERT / Int5)
        0xBC => 0x36, // ,  (VK_OEM_COMMA)
        0xBE => 0x37, // .  (VK_OEM_PERIOD)
        0xBF => 0x38, // /  (VK_OEM_2)
        0xE2 => 0x87, // _ / \ (VK_OEM_102 / Int1 on JIS)
        _ => 0
    };

    private static async Task<ViiperClient> ConnectAndPingAsync(Process process, int apiPort, Func<bool> attachFailed, CancellationToken token)
    {
        string keyPath = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "VIIPER", "viiper.key.txt");
        Exception? lastError = null;
        while (!token.IsCancellationRequested)
        {
            if (process.HasExited) throw new IOException($"VIIPER サーバーが終了しました (exit {process.ExitCode})。");
            if (attachFailed()) throw new IOException("usbip-win2 ドライバが検出できませんでした。");

            string password = "";
            try { if (File.Exists(keyPath)) password = File.ReadAllText(keyPath).Trim(); }
            catch (IOException) { }

            if (password.Length > 0)
            {
                var candidate = new ViiperClient("127.0.0.1", apiPort, password);
                try
                {
                    await candidate.PingAsync(token);
                    if (attachFailed())
                    {
                        candidate.Dispose();
                        throw new IOException("usbip-win2 ドライバが検出できませんでした。");
                    }
                    return candidate;
                }
                catch (Exception ex) when (ex is not OperationCanceledException)
                {
                    lastError = ex;
                    candidate.Dispose();
                }
            }
            await Task.Delay(100, token);
        }
        throw new IOException($"VIIPER API へ接続できませんでした。{lastError?.Message}");
    }

    private static int AllocateLoopbackPort()
    {
        using var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        return ((IPEndPoint)probe.LocalEndpoint).Port;
    }

    private static async Task SafeDisposeAsync(IAsyncDisposable? disposable)
    {
        if (disposable == null) return;
        try { await disposable.DisposeAsync(); }
        catch { }
    }

    private static void KillProcess(Process process)
    {
        try
        {
            using (process)
            {
                if (!process.HasExited)
                {
                    process.Kill(entireProcessTree: true);
                    process.WaitForExit(1500);
                }
            }
        }
        catch { }
    }
}
