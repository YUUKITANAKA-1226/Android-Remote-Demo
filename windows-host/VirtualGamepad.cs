using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using PocketFit.Hosting;

internal interface IVirtualGamepad : IAsyncDisposable
{
    string BackendName { get; }
    bool SupportsPointer { get; }
    bool SupportsKeyboard { get; }
    bool IsHealthy { get; }
    bool IsGamepadReady { get; }
    event Action<byte, byte>? RumbleChanged;
    ValueTask UpdateAsync(byte[] report, GamepadTiming timing, CancellationToken token);
    ValueTask UpdatePointerAsync(byte buttons, short dx, short dy, short wheel, CancellationToken token);
    ValueTask UpdateKeyboardAsync(byte modifiers, ReadOnlyMemory<byte> windowsVks, CancellationToken token);
    ValueTask ReleaseIfStaleAsync(CancellationToken token);
    ValueTask ReleaseAllAsync(CancellationToken token);
}

internal sealed class SharedVirtualGamepad(Action<string> log) : IAsyncDisposable
{
    private readonly object gate = new();
    private IVirtualGamepad? instance;
    private int refCount;
    private CancellationTokenSource? graceCancel;
    private long nextRestartAt;
    private bool disposed;

    public event Action<byte, byte>? RumbleChanged;

    private void AttachRumble(IVirtualGamepad? target)
    {
        if (target != null) target.RumbleChanged += ForwardRumble;
    }

    private void DetachRumble(IVirtualGamepad? target)
    {
        if (target != null) target.RumbleChanged -= ForwardRumble;
    }

    private void ForwardRumble(byte left, byte right) => RumbleChanged?.Invoke(left, right);

    public VirtualGamepadLease? Acquire(int holdSeconds = 60)
    {
        IVirtualGamepad? stale = null;
        IVirtualGamepad? current;
        lock (gate)
        {
            if (disposed) return null;
            graceCancel?.Cancel();
            graceCancel?.Dispose();
            graceCancel = null;
            if (instance is { IsHealthy: false })
            {
                stale = instance;
                DetachRumble(stale);
                instance = null;
            }
            if (instance == null)
            {
                instance = VirtualGamepadFactory.TryCreate(log);
                AttachRumble(instance);
            }
            current = instance;
            if (current == null) return null;
            refCount++;
        }
        if (stale != null) _ = DisposeQuietlyAsync(stale);
        return new VirtualGamepadLease(this, current, holdSeconds);
    }

    internal IVirtualGamepad GetOrRestart(IVirtualGamepad fallback)
    {
        IVirtualGamepad? stale = null;
        IVirtualGamepad? current;
        lock (gate)
        {
            if (disposed) return fallback;
            if (instance is { IsHealthy: true }) return instance;
            long now = Environment.TickCount64;
            if (now < nextRestartAt) return instance ?? fallback;
            nextRestartAt = now + 4000;
            stale = instance;
            DetachRumble(stale);
            instance = VirtualGamepadFactory.TryCreate(log);
            AttachRumble(instance);
            current = instance;
        }
        if (stale != null)
        {
            log($"Virtual gamepad backend became unhealthy ({stale.BackendName}); restarting automatically.");
            _ = DisposeQuietlyAsync(stale);
        }
        return current ?? fallback;
    }

    internal void Release(IVirtualGamepad released, int holdSeconds = 60)
    {
        CancellationTokenSource? delayCts = null;
        lock (gate)
        {
            if (refCount <= 0) return;
            if (--refCount > 0) return;
            var current = instance;
            if (current == null) return;
            if (disposed)
            {
                DetachRumble(current);
                instance = null;
                _ = DisposeQuietlyAsync(current);
                return;
            }
            graceCancel?.Cancel();
            graceCancel?.Dispose();
            graceCancel = null;
            // holdSeconds < 0 means keep the virtual gamepad attached until the host exits.
            if (holdSeconds < 0) return;
            int clampedSec = Math.Clamp(holdSeconds, 1, 3600);
            delayCts = new CancellationTokenSource();
            graceCancel = delayCts;
            _ = DisposeAfterGraceAsync(current, delayCts, TimeSpan.FromSeconds(clampedSec));
        }
    }

    private async Task DisposeAfterGraceAsync(IVirtualGamepad target, CancellationTokenSource delayCts, TimeSpan grace)
    {
        try
        {
            await Task.Delay(grace, delayCts.Token);
        }
        catch (OperationCanceledException) { return; }

        IVirtualGamepad? toDispose = null;
        lock (gate)
        {
            if (instance == target && refCount == 0 && graceCancel == delayCts)
            {
                toDispose = target;
                DetachRumble(target);
                instance = null;
                graceCancel = null;
            }
        }
        delayCts.Dispose();
        if (toDispose != null) await DisposeQuietlyAsync(toDispose);
    }

    public async ValueTask DisposeAsync()
    {
        IVirtualGamepad? toDispose;
        lock (gate)
        {
            disposed = true;
            graceCancel?.Cancel();
            graceCancel?.Dispose();
            graceCancel = null;
            toDispose = instance;
            DetachRumble(toDispose);
            instance = null;
            refCount = 0;
        }
        if (toDispose != null) await DisposeQuietlyAsync(toDispose);
    }

    private static async Task DisposeQuietlyAsync(IVirtualGamepad target)
    {
        try { await target.DisposeAsync(); }
        catch { }
    }
}

internal sealed class RumbleThrottle
{
    private readonly object gate = new();
    private byte lastLeft, lastRight;
    private long lastSentAt;

    public bool ShouldSend(byte left, byte right)
    {
        long now = Environment.TickCount64;
        lock (gate)
        {
            bool stopping = left == 0 && right == 0;
            if (!stopping && left == lastLeft && right == lastRight && now - lastSentAt < 200) return false;
            if (!stopping && now - lastSentAt < 15) return false;
            lastLeft = left;
            lastRight = right;
            lastSentAt = now;
            return true;
        }
    }
}

internal sealed class VirtualGamepadLease(SharedVirtualGamepad owner, IVirtualGamepad gamepad, int holdSeconds = 60) : IDisposable
{
    private int released;
    public IVirtualGamepad Gamepad => Volatile.Read(ref released) == 0 ? owner.GetOrRestart(gamepad) : gamepad;

    public void Dispose()
    {
        if (Interlocked.Exchange(ref released, 1) == 0) owner.Release(gamepad, holdSeconds);
    }
}

internal static class VirtualGamepadFactory
{
    internal static readonly ushort[] ButtonMap = [0x1000, 0x2000, 0x4000, 0x8000, 0x0100, 0x0200, 0x0020, 0x0010, 0x0040, 0x0080];
    internal static readonly ushort[] Directions = [1, 9, 8, 10, 2, 6, 4, 5, 0];

    public static IVirtualGamepad? TryCreate(Action<string> log)
    {
        string? viiperPath = ViiperEnvironment.FindExecutable();
        if (viiperPath != null && ViiperEnvironment.IsUsbIpDriverInstalled())
        {
            try
            {
                return ViiperGamepad.StartInBackground(viiperPath, log);
            }
            catch (Exception error) when (error is not OutOfMemoryException)
            {
                log($"VIIPER virtual gamepad unavailable: {error.Message}");
            }
        }
        else if (viiperPath != null)
        {
            log("VIIPER detected, but usbip-win2 driver is not installed.");
        }

        try
        {
            return new ViGEmGamepad();
        }
        catch (Exception error) when (error is not OutOfMemoryException)
        {
            log($"Virtual gamepad unavailable (install usbip-win2 + VIIPER for XInput): {error.Message}");
            return null;
        }
    }

    internal static (ushort Buttons, byte Lt, byte Rt, short Lx, short Ly, short Rx, short Ry) DecodeReport(byte[] report)
    {
        if (report.Length != 9 || report[2] > 8) throw new IOException("Invalid gamepad report.");
        int buttons = report[0] | (report[1] << 8);
        ushort pressed = Directions[report[2]];
        for (int bit = 0; bit < ButtonMap.Length; bit++)
            if ((buttons & (1 << bit)) != 0) pressed |= ButtonMap[bit];

        return (pressed, report[7], report[8],
            Axis((sbyte)report[3]), Axis(-(sbyte)report[4]),
            Axis((sbyte)report[5]), Axis(-(sbyte)report[6]));
    }

    internal static short Axis(int value)
    {
        value = Math.Clamp(value, -127, 127);
        return (short)(value * (value < 0 ? 32768 : 32767) / 127);
    }
}

internal sealed class ViGEmGamepad : IVirtualGamepad
{
    private readonly ViGEmClient client = new();
    private readonly IXbox360Controller device;
    private readonly object gate = new();
    private long lastUpdate;
    private bool needsRelease;

    public string BackendName => "ViGEmBus";
    public bool SupportsPointer => false;
    public bool SupportsKeyboard => false;
    public bool IsHealthy => true;
    public bool IsGamepadReady => true;
    public event Action<byte, byte>? RumbleChanged;

    public ValueTask UpdatePointerAsync(byte buttons, short dx, short dy, short wheel, CancellationToken token) => ValueTask.CompletedTask;
    public ValueTask UpdateKeyboardAsync(byte modifiers, ReadOnlyMemory<byte> windowsVks, CancellationToken token) => ValueTask.CompletedTask;

    public ViGEmGamepad()
    {
        try
        {
            device = client.CreateXbox360Controller();
            device.AutoSubmitReport = false;
            device.FeedbackReceived += (_, e) => RumbleChanged?.Invoke(e.LargeMotor, e.SmallMotor);
            device.Connect();
        }
        catch
        {
            client.Dispose();
            throw;
        }
    }

    public ValueTask UpdateAsync(byte[] report, GamepadTiming timing, CancellationToken token)
    {
        var state = VirtualGamepadFactory.DecodeReport(report);
        lock (gate)
        {
            device.ButtonState = state.Buttons;
            device.LeftThumbX = state.Lx;
            device.LeftThumbY = state.Ly;
            device.RightThumbX = state.Rx;
            device.RightThumbY = state.Ry;
            device.LeftTrigger = state.Lt;
            device.RightTrigger = state.Rt;
            Submit();
            lastUpdate = Environment.TickCount64;
            needsRelease = true;
        }
        return ValueTask.CompletedTask;
    }

    public ValueTask ReleaseIfStaleAsync(CancellationToken token)
    {
        lock (gate)
        {
            if (!needsRelease || Environment.TickCount64 - lastUpdate < 750) return ValueTask.CompletedTask;
            device.ResetReport();
            Submit();
            needsRelease = false;
        }
        return ValueTask.CompletedTask;
    }

    public ValueTask ReleaseAllAsync(CancellationToken token)
    {
        lock (gate)
        {
            if (!needsRelease) return ValueTask.CompletedTask;
            try
            {
                device.ResetReport();
                Submit();
            }
            catch (IOException) { }
            needsRelease = false;
        }
        return ValueTask.CompletedTask;
    }

    private void Submit()
    {
        try { device.SubmitReport(); }
        catch (Exception error) when (error is not OutOfMemoryException)
        {
            throw new IOException("The virtual gamepad stopped responding.", error);
        }
    }

    public ValueTask DisposeAsync()
    {
        try
        {
            device.ResetReport();
            Submit();
            device.Disconnect();
        }
        catch (Exception ex) when (ex is not OutOfMemoryException)
        {
            Console.WriteLine($"Virtual gamepad disconnected: {ex.Message}");
        }
        finally { client.Dispose(); }
        return ValueTask.CompletedTask;
    }
}
