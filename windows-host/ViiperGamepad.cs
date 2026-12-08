using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using Microsoft.Win32;
using Microsoft.Win32.SafeHandles;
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
        return HostStorage.FindExecutableInPath("viiper.exe");
    }

    public static (bool HasDriver, bool HasViiper, string Status) GetStatus(bool trustedOnly = false)
    {
        bool hasDriver = IsUsbIpDriverInstalled();
        bool hasViiper = FindExecutable(trustedOnly) != null;
        string status = (hasDriver, hasViiper) switch
        {
            (true, true) => "準備完了（VIIPER + usbip-win2）",
            (false, true) => "usbip-win2 未導入（VIIPER 導入済み）",
            (true, false) => "VIIPER 未導入（usbip-win2 導入済み）",
            (false, false) => "未導入（VIIPER + usbip-win2 で XInput 対応）"
        };
        return (hasDriver, hasViiper, status);
    }

    public static string DescribeStatus(bool trustedOnly = false) => GetStatus(trustedOnly).Status;
}

internal sealed class ViiperGamepad : IVirtualGamepad
{
    private const int SendTimeoutMs = 2000;
    private const long RecoveryCooldownMs = 2500;
    private const int MinButtonReleaseMs = 8;
    private const int MinHidHoldMs = 12;
    private const byte TriggerActiveThreshold = 30;
    private const int PadTransitionBits = 18; // 0..15 = Buttons, 16 = LT, 17 = RT
    private const uint LtMask = 1u << 16;
    private const uint RtMask = 1u << 17;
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
    private volatile bool initialized;
    private volatile bool faulted;
    private int consecutiveGamepadFailures;
    private long nextRecoveryAttempt;
    private uint busId;
    private byte lastKeyModifiers;
    private byte[] lastHidKeys = [];
    private long lastKeyboardPressAt;
    private byte lastMouseButtons;
    private readonly long[] mouseButtonTransitionAt = new long[5];
    private uint lastPadMask;
    private byte heldLtValue;
    private byte heldRtValue;
    private byte pendingLtReleaseValue;
    private byte pendingRtReleaseValue;
    private readonly long[] padTransitionAt = new long[PadTransitionBits];
    private uint pendingPadReleases;
    private int padReleaseGeneration;
    private bool padReleaseWorkerRunning;
    private long lastGamepadUpdate;
    private bool needsGamepadRelease;

    public string BackendName => "VIIPER";
    public bool SupportsPointer => mouseDevice != null;
    public bool SupportsKeyboard => keyboardDevice != null;
    public bool IsHealthy => !faulted && !lifetime.IsCancellationRequested && !server.HasExited;
    public bool IsGamepadReady => gamepadDevice != null && IsHealthy;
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

            var (mouse, _) = await AttachDeviceAsync(connectedClient, busId, "mouse", "USB Mouse", outputBytes: 0, startup.Token);
            mouseDevice = mouse;
            if (mouse != null) await SendMouseNeutralAsync(mouse, startup.Token);

            var (kb, _) = await AttachDeviceAsync(connectedClient, busId, "keyboard", "USB Keyboard", outputBytes: 1, startup.Token);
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

    private static uint BuildPadMask(ushort buttons, byte lt, byte rt) =>
        buttons | (lt >= TriggerActiveThreshold ? LtMask : 0u) | (rt >= TriggerActiveThreshold ? RtMask : 0u);

    public async ValueTask UpdateAsync(byte[] report, GamepadTiming timing, CancellationToken token)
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
            uint desiredMask = BuildPadMask(state.Buttons, state.Lt, state.Rt);
            // An up must reach the device before another down for the same button or trigger.
            uint repeated = pendingPadReleases & desiredMask;
            if (repeated != 0)
            {
                await WaitForPadTransitionsAsync(repeated, token);
                if (!ReferenceEquals(gamepadDevice, dev)) return;
                await SendDuePadReleasesLockedAsync(dev, Stopwatch.GetTimestamp());
            }

            uint released = lastPadMask & ~desiredMask;
            uint pressed = desiredMask & ~lastPadMask;
            uint effectiveMask = desiredMask;
            byte effectiveLt = state.Lt;
            byte effectiveRt = state.Rt;
            if (timing.DeferRelease)
            {
                pendingPadReleases = HeldPadBits(released, Stopwatch.GetTimestamp());
                effectiveMask |= pendingPadReleases;
                if ((pendingPadReleases & LtMask) != 0)
                {
                    pendingLtReleaseValue = state.Lt;
                    effectiveLt = heldLtValue >= TriggerActiveThreshold ? heldLtValue : (byte)255;
                }
                if ((pendingPadReleases & RtMask) != 0)
                {
                    pendingRtReleaseValue = state.Rt;
                    effectiveRt = heldRtValue >= TriggerActiveThreshold ? heldRtValue : (byte)255;
                }
                await WaitForPadTransitionsAsync(pressed, token);
            }
            else
            {
                await WaitForPadTransitionsAsync(released | pressed, token);
                pendingPadReleases = 0;
            }
            if (!ReferenceEquals(gamepadDevice, dev)) return;
            if ((effectiveMask & LtMask) != 0 && effectiveLt >= TriggerActiveThreshold)
                heldLtValue = (lastPadMask & LtMask) == 0 ? effectiveLt : Math.Max(heldLtValue, effectiveLt);
            else if ((effectiveMask & LtMask) == 0)
                heldLtValue = 0;
            if ((effectiveMask & RtMask) != 0 && effectiveRt >= TriggerActiveThreshold)
                heldRtValue = (lastPadMask & RtMask) == 0 ? effectiveRt : Math.Max(heldRtValue, effectiveRt);
            else if ((effectiveMask & RtMask) == 0)
                heldRtValue = 0;

            padBuffer.Buttons = (ushort)(effectiveMask & 0xFFFF);
            padBuffer.Lt = effectiveLt;
            padBuffer.Rt = effectiveRt;
            padBuffer.Lx = state.Lx;
            padBuffer.Ly = state.Ly;
            padBuffer.Rx = state.Rx;
            padBuffer.Ry = state.Ry;
            await SendPadReportAsync(dev, timing.MinButtonHoldMs);
            consecutiveGamepadFailures = 0;
            lastGamepadUpdate = Environment.TickCount64;
            needsGamepadRelease = true;
            if (pendingPadReleases != 0 && !padReleaseWorkerRunning)
            {
                padReleaseWorkerRunning = true;
                _ = RunPadReleaseWorkerAsync(dev, padReleaseGeneration, lifetime.Token);
            }
        }
        catch (OperationCanceledException) when (lifetime.IsCancellationRequested) { }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            HandlePadSendFailure(dev, ex);
        }
        finally { gate.Release(); }
    }

    private long TransitionRemaining(int bit, long now) =>
        Math.Max(0, padTransitionAt[bit] - now);

    private async ValueTask WaitForPadTransitionsAsync(uint mask, CancellationToken token)
    {
        if (mask == 0) return;
        while (true)
        {
            long now = Stopwatch.GetTimestamp();
            long remaining = 0;
            for (int bit = 0; bit < PadTransitionBits; bit++)
                if ((mask & (1u << bit)) != 0) remaining = Math.Max(remaining, TransitionRemaining(bit, now));
            if (remaining == 0) return;
            await DelayPadTransitionAsync(remaining, token);
        }
    }

    private static Task DelayPadTransitionAsync(long ticks, CancellationToken token) =>
        PadTransitionTimer.DelayAsync(Stopwatch.GetElapsedTime(0, ticks), token);

    private sealed class PadTransitionTimer : WaitHandle
    {
        private const uint HighResolution = 0x00000002;
        private const uint ModifyStateAndSynchronize = 0x00100002;

        public static async Task DelayAsync(TimeSpan delay, CancellationToken token)
        {
            token.ThrowIfCancellationRequested();
            using var timer = new PadTransitionTimer
            {
                SafeWaitHandle = CreateWaitableTimerExW(IntPtr.Zero, IntPtr.Zero, HighResolution, ModifyStateAndSynchronize)
            };
            long due = -Math.Max(1, delay.Ticks);
            if (timer.SafeWaitHandle.IsInvalid ||
                !SetWaitableTimer(timer.SafeWaitHandle, in due, 0, IntPtr.Zero, IntPtr.Zero, 0))
            {
                await Task.Delay(Math.Max(1, (int)Math.Ceiling(delay.TotalMilliseconds)), token);
                return;
            }

            var elapsed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            var wait = ThreadPool.RegisterWaitForSingleObject(timer,
                static (state, _) => ((TaskCompletionSource)state!).TrySetResult(),
                elapsed, Timeout.Infinite, executeOnlyOnce: true);
            try { await elapsed.Task.WaitAsync(token); }
            finally { wait.Unregister(null); }
        }

        [DllImport("kernel32.dll", ExactSpelling = true)]
        private static extern SafeWaitHandle CreateWaitableTimerExW(IntPtr attributes, IntPtr name, uint flags, uint access);

        [DllImport("kernel32.dll", ExactSpelling = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetWaitableTimer(SafeWaitHandle timer, in long dueTime, int period,
            IntPtr completion, IntPtr argument, int resume);
    }

    private uint HeldPadBits(uint mask, long now)
    {
        uint held = 0;
        for (int bit = 0; bit < PadTransitionBits && mask != 0; bit++)
            if ((mask & (1u << bit)) != 0 && TransitionRemaining(bit, now) > 0) held |= 1u << bit;
        return held;
    }

    private async Task SendPadReportAsync(ViiperDevice dev, int minButtonHoldMs)
    {
        using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
        sendCts.CancelAfter(SendTimeoutMs);
        await dev.SendAsync(padBuffer, sendCts.Token);
        uint mask = BuildPadMask((ushort)padBuffer.Buttons, padBuffer.Lt, padBuffer.Rt);
        uint changed = lastPadMask ^ mask;
        lastPadMask = mask;
        if (changed == 0) return;

        // VIIPER exposes the latest report to USB polling. Leave time for each
        // press/release (including LT/RT triggers) to be observed before the opposite edge.
        long sentAt = Stopwatch.GetTimestamp();
        for (int bit = 0; bit < PadTransitionBits; bit++)
        {
            if ((changed & (1u << bit)) == 0) continue;
            int durationMs = (mask & (1u << bit)) != 0 ? minButtonHoldMs : MinButtonReleaseMs;
            padTransitionAt[bit] = sentAt + durationMs * Stopwatch.Frequency / 1000;
        }
    }

    private async Task SendDuePadReleasesLockedAsync(ViiperDevice dev, long now)
    {
        uint held = HeldPadBits(pendingPadReleases, now);
        uint due = pendingPadReleases & ~held;
        if (due == 0) return;
        pendingPadReleases = held;
        padBuffer.Buttons = (ushort)((lastPadMask & ~due) & 0xFFFF);
        if ((due & LtMask) != 0) { padBuffer.Lt = pendingLtReleaseValue; heldLtValue = 0; }
        if ((due & RtMask) != 0) { padBuffer.Rt = pendingRtReleaseValue; heldRtValue = 0; }
        await SendPadReportAsync(dev, minButtonHoldMs: 0);
    }

    private async Task RunPadReleaseWorkerAsync(ViiperDevice dev, int generation, CancellationToken token)
    {
        try
        {
            while (true)
            {
                await gate.WaitAsync(token);
                long delay;
                try
                {
                    if (generation != padReleaseGeneration) return;
                    if (!ReferenceEquals(gamepadDevice, dev))
                    {
                        ClearPadReleaseState();
                        return;
                    }
                    long now = Stopwatch.GetTimestamp();
                    await SendDuePadReleasesLockedAsync(dev, now);
                    if (pendingPadReleases == 0)
                    {
                        padReleaseWorkerRunning = false;
                        return;
                    }
                    delay = long.MaxValue;
                    for (int bit = 0; bit < PadTransitionBits; bit++)
                        if ((pendingPadReleases & (1u << bit)) != 0) delay = Math.Min(delay, TransitionRemaining(bit, now));
                }
                catch (Exception ex) when (!token.IsCancellationRequested && ex is not OutOfMemoryException)
                {
                    HandlePadSendFailure(dev, ex);
                    return;
                }
                finally { gate.Release(); }

                await DelayPadTransitionAsync(delay, token);
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (ObjectDisposedException) when (token.IsCancellationRequested) { }
    }

    private void HandlePadSendFailure(ViiperDevice? dev, Exception error)
    {
        log($"VIIPER Xbox 360 send failed ({error.GetType().Name}: {error.Message}); recovering gamepad.");
        ClearPadReleaseState();
        if (ReferenceEquals(gamepadDevice, dev)) gamepadDevice = null;
        if (dev != null) _ = SafeDisposeAsync(dev);
        TriggerGamepadRecovery();
    }

    private void ClearPadReleaseState()
    {
        pendingPadReleases = 0;
        padReleaseGeneration++;
        padReleaseWorkerRunning = false;
    }

    public async ValueTask UpdatePointerAsync(byte buttons, short dx, short dy, short wheel, CancellationToken token)
    {
        var dev = mouseDevice;
        if (dev == null) return;
        byte maskedButtons = (byte)(buttons & 0x1F);
        await gate.WaitAsync(token);
        try
        {
            dev = mouseDevice;
            if (dev == null) return;
            byte changed = (byte)(lastMouseButtons ^ maskedButtons);
            if (changed != 0)
            {
                long now = Stopwatch.GetTimestamp();
                long remaining = 0;
                for (int bit = 0; bit < 5; bit++)
                    if ((changed & (1 << bit)) != 0) remaining = Math.Max(remaining, Math.Max(0, mouseButtonTransitionAt[bit] - now));
                if (remaining > 0)
                {
                    await DelayPadTransitionAsync(remaining, token);
                    if (!ReferenceEquals(mouseDevice, dev)) return;
                }
            }
            mouseBuffer.Buttons = maskedButtons;
            mouseBuffer.Dx = dx;
            mouseBuffer.Dy = dy;
            mouseBuffer.Wheel = (short)Math.Clamp((int)wheel, -12, 12);
            mouseBuffer.Pan = 0;
            using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            sendCts.CancelAfter(SendTimeoutMs);
            await dev.SendAsync(mouseBuffer, sendCts.Token);
            if (changed != 0)
            {
                long sentAt = Stopwatch.GetTimestamp();
                for (int bit = 0; bit < 5; bit++)
                {
                    if ((changed & (1 << bit)) == 0) continue;
                    int holdMs = (maskedButtons & (1 << bit)) != 0 ? MinHidHoldMs : MinButtonReleaseMs;
                    mouseButtonTransitionAt[bit] = sentAt + holdMs * Stopwatch.Frequency / 1000;
                }
                lastMouseButtons = maskedButtons;
            }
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
        byte[] hidKeys = HidKeyMapper.MapWindowsVksToHid(windowsVks.Span);
        byte maskedMods = (byte)(modifiers & 0x0F);

        await gate.WaitAsync(token);
        try
        {
            dev = keyboardDevice;
            if (dev == null) return;
            if (maskedMods == lastKeyModifiers && hidKeys.AsSpan().SequenceEqual(lastHidKeys)) return;

            bool anyKeyReleased = false;
            foreach (byte prev in lastHidKeys)
            {
                if (Array.IndexOf(hidKeys, prev) < 0) { anyKeyReleased = true; break; }
            }
            if (!anyKeyReleased && (lastKeyModifiers & ~maskedMods) != 0) anyKeyReleased = true;
            if (anyKeyReleased && lastKeyboardPressAt > 0)
            {
                long remaining = lastKeyboardPressAt + MinHidHoldMs * Stopwatch.Frequency / 1000 - Stopwatch.GetTimestamp();
                if (remaining > 0)
                {
                    await DelayPadTransitionAsync(remaining, token);
                    if (!ReferenceEquals(keyboardDevice, dev)) return;
                }
            }

            using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
            sendCts.CancelAfter(SendTimeoutMs);
            bool hadKeys = lastHidKeys.Length > 0;
            bool hasKeys = hidKeys.Length > 0;
            if (!hadKeys && hasKeys && maskedMods != 0 && maskedMods != lastKeyModifiers)
            {
                await dev.SendAsync(new KeyboardInput { Modifiers = maskedMods, Count = 0, Keys = [] }, sendCts.Token);
                await DelayPadTransitionAsync(MinButtonReleaseMs * Stopwatch.Frequency / 1000, token);
                if (!ReferenceEquals(keyboardDevice, dev)) return;
            }
            else if (hadKeys && !hasKeys && lastKeyModifiers != 0 && maskedMods == 0)
            {
                await dev.SendAsync(new KeyboardInput { Modifiers = lastKeyModifiers, Count = 0, Keys = [] }, sendCts.Token);
                await DelayPadTransitionAsync(MinButtonReleaseMs * Stopwatch.Frequency / 1000, token);
                if (!ReferenceEquals(keyboardDevice, dev)) return;
            }

            await dev.SendAsync(new KeyboardInput { Modifiers = maskedMods, Count = (byte)hidKeys.Length, Keys = hidKeys }, sendCts.Token);
            bool anyKeyPressed = (maskedMods & ~lastKeyModifiers) != 0;
            if (!anyKeyPressed)
            {
                foreach (byte cur in hidKeys)
                {
                    if (Array.IndexOf(lastHidKeys, cur) < 0) { anyKeyPressed = true; break; }
                }
            }
            if (anyKeyPressed) lastKeyboardPressAt = Stopwatch.GetTimestamp();
            lastKeyModifiers = maskedMods;
            lastHidKeys = hidKeys;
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
            if (gamepadDevice == null && initialized) TriggerGamepadRecovery();
            // Only release stale Xbox 360 gamepad state (which streams heartbeats every ~200 ms).
            // USB keyboard keys (e.g. holding W in WASD mode) and mouse buttons only send packets on state change,
            // so they must never be auto-released during an active connection's periodic ping.
            if (!needsGamepadRelease || Environment.TickCount64 - lastGamepadUpdate < 750) return;
            if (gamepadDevice is { } pad)
            {
                using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(lifetime.Token);
                sendCts.CancelAfter(SendTimeoutMs);
                try { await SendPadNeutralLockedAsync(pad, sendCts.Token); }
                catch (Exception ex) when (ex is not OutOfMemoryException and not OperationCanceledException)
                {
                    log($"VIIPER Xbox 360 stale reset failed ({ex.Message}); recovering gamepad.");
                    if (ReferenceEquals(gamepadDevice, pad)) gamepadDevice = null;
                    _ = SafeDisposeAsync(pad);
                    TriggerGamepadRecovery();
                }
            }
            needsGamepadRelease = false;
        }
        finally { gate.Release(); }
    }

    public async ValueTask ReleaseAllAsync(CancellationToken token)
    {
        try
        {
            using var stop = CancellationTokenSource.CreateLinkedTokenSource(token, lifetime.Token);
            stop.CancelAfter(TimeSpan.FromSeconds(1));
            await gate.WaitAsync(stop.Token);
            try
            {
                await SendAllNeutralLockedAsync(stop.Token);
                needsGamepadRelease = false;
            }
            finally { gate.Release(); }
        }
        catch { }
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
                bool ready = false;
                try
                {
                    await gate.WaitAsync(timeout.Token);
                    try
                    {
                        await SendPadNeutralLockedAsync(fresh, timeout.Token);
                        needsGamepadRelease = false;
                        gamepadDevice = fresh;
                        consecutiveGamepadFailures = 0;
                        ready = true;
                    }
                    finally { gate.Release(); }
                }
                finally
                {
                    if (!ready) await SafeDisposeAsync(fresh);
                }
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
        try { await SendPadNeutralLockedAsync(dev, token); }
        finally { gate.Release(); }
    }

    private async Task SendMouseNeutralAsync(ViiperDevice dev, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try { await SendMouseNeutralLockedAsync(dev, token); }
        finally { gate.Release(); }
    }

    private async Task SendKeyboardNeutralAsync(ViiperDevice dev, CancellationToken token)
    {
        await gate.WaitAsync(token);
        try { await SendKeyboardNeutralLockedAsync(dev, token); }
        finally { gate.Release(); }
    }

    private Task SendPadNeutralLockedAsync(ViiperDevice dev, CancellationToken token)
    {
        ClearPadReleaseState();
        lastPadMask = 0;
        heldLtValue = 0;
        heldRtValue = 0;
        pendingLtReleaseValue = 0;
        pendingRtReleaseValue = 0;
        Array.Clear(padTransitionAt);
        padBuffer.Buttons = 0; padBuffer.Lt = 0; padBuffer.Rt = 0;
        padBuffer.Lx = 0; padBuffer.Ly = 0; padBuffer.Rx = 0; padBuffer.Ry = 0;
        return dev.SendAsync(padBuffer, token);
    }

    private Task SendMouseNeutralLockedAsync(ViiperDevice dev, CancellationToken token)
    {
        lastMouseButtons = 0;
        Array.Clear(mouseButtonTransitionAt);
        mouseBuffer.Buttons = 0; mouseBuffer.Dx = 0; mouseBuffer.Dy = 0; mouseBuffer.Wheel = 0; mouseBuffer.Pan = 0;
        return dev.SendAsync(mouseBuffer, token);
    }

    private Task SendKeyboardNeutralLockedAsync(ViiperDevice dev, CancellationToken token)
    {
        lastKeyModifiers = 0; lastHidKeys = []; lastKeyboardPressAt = 0;
        return dev.SendAsync(new KeyboardInput { Modifiers = 0, Count = 0, Keys = [] }, token);
    }

    private async Task SendAllNeutralLockedAsync(CancellationToken token)
    {
        using var sendCts = CancellationTokenSource.CreateLinkedTokenSource(token);
        sendCts.CancelAfter(SendTimeoutMs);
        if (gamepadDevice is { } pad)
        {
            try { await SendPadNeutralLockedAsync(pad, sendCts.Token); }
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
            try { await SendMouseNeutralLockedAsync(mouse, sendCts.Token); } catch { }
        }
        if (keyboardDevice is { } kb)
        {
            try { await SendKeyboardNeutralLockedAsync(kb, sendCts.Token); } catch { }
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
