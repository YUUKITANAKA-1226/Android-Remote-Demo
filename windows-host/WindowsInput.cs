using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;

internal sealed class WindowsInput : IDisposable
{
    private static readonly (byte Mask, byte Vk)[] ModifierMap =
    [
        (0x01, 0xA2), // LCtrl
        (0x02, 0xA0), // LShift
        (0x04, 0xA4), // LAlt
        (0x08, 0x5B), // LWin
    ];

    private static readonly Lazy<bool> RunningAsSystem = new(() =>
    {
        try
        {
            using var identity = WindowsIdentity.GetCurrent();
            return identity.IsSystem;
        }
        catch { return false; }
    });

    private readonly bool followSecureDesktop;
    private readonly BlockingCollection<InputCommand>? queue;
    private readonly Thread? workerThread;
    private byte heldMouseButtons;
    private byte heldModifiers;
    private readonly HashSet<byte> heldKeys = [];
    private IntPtr initialDesktop;
    private IntPtr ownedDesktop;
    private string? attachedDesktopName;
    private long nextDesktopCheck;
    private int disposed;

    public WindowsInput(bool followSecureDesktop = false)
    {
        this.followSecureDesktop = followSecureDesktop && IsRunningAsSystem();
        if (this.followSecureDesktop)
        {
            queue = new BlockingCollection<InputCommand>(boundedCapacity: 256);
            workerThread = new Thread(RunInputLoop)
            {
                Name = "PocketFit.SecureDesktopInput",
                IsBackground = true
            };
            workerThread.Start();
        }
    }

    public static bool IsRunningAsSystem() => RunningAsSystem.Value;

    public static void EnableDpiAwareness() => SetProcessDpiAwarenessContext(new IntPtr(-4));

    public static (int Width, int Height) DesktopBounds() => (GetSystemMetrics(0), GetSystemMetrics(1));

    public static (int Left, int Top, int Width, int Height) VirtualDesktopBounds() =>
        (GetSystemMetrics(76), GetSystemMetrics(77), GetSystemMetrics(78), GetSystemMetrics(79));

    public static bool TryGetCursorState(out bool visible, out int x, out int y)
    {
        var info = new CursorInfo { Size = Marshal.SizeOf<CursorInfo>() };
        if (!GetCursorInfo(ref info))
        {
            visible = false;
            x = y = 0;
            return false;
        }
        visible = (info.Flags & CursorShowing) != 0;
        x = info.ScreenPos.X;
        y = info.ScreenPos.Y;
        return true;
    }

    public static string? GetInputDesktopName()
    {
        var desktop = OpenInputDesktop(0, false, 0x0001);
        if (desktop == IntPtr.Zero) return null;
        try
        {
            return ReadDesktopName(desktop);
        }
        finally { CloseDesktop(desktop); }
    }

    public static bool IsDefaultDesktop() =>
        string.Equals(GetInputDesktopName(), "Default", StringComparison.OrdinalIgnoreCase);

    public static bool IsInteractive() => IsDefaultDesktop();

    public void Update(byte movement, byte buttons, int x, int y, short wheel,
        (int Left, int Top, int Width, int Height)? monitorBounds = null)
    {
        if (queue != null)
        {
            Enqueue(new InputCommand(InputKind.Pointer, movement, buttons, x, y, wheel, monitorBounds, 0, default, 0, null));
            return;
        }
        UpdateCore(movement, buttons, x, y, wheel, monitorBounds);
    }

    public void UpdateKeyboard(byte modifiers, ReadOnlySpan<byte> keys)
    {
        if (queue != null)
        {
            KeyPayload payload = default;
            int count = Math.Min(keys.Length, 6);
            for (int i = 0; i < count; i++) payload[i] = keys[i];
            Enqueue(new InputCommand(InputKind.Keyboard, 0, 0, 0, 0, 0, null, modifiers, payload, count, null));
            return;
        }
        UpdateKeyboardCore(modifiers, keys);
    }

    public void Release()
    {
        if (queue != null)
        {
            using var done = new ManualResetEventSlim(false);
            if (Enqueue(new InputCommand(InputKind.Release, 0, 0, 0, 0, 0, null, 0, default, 0, done)))
                done.Wait(TimeSpan.FromMilliseconds(500));
            return;
        }
        ReleaseCore();
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        if (queue != null)
        {
            Release();
            queue.CompleteAdding();
            workerThread?.Join(TimeSpan.FromSeconds(1));
            queue.Dispose();
        }
    }

    private bool Enqueue(InputCommand cmd)
    {
        if (queue == null || Volatile.Read(ref disposed) != 0) return false;
        try
        {
            if (cmd.Kind == InputKind.Release)
            {
                queue.Add(cmd);
                return true;
            }
            return queue.TryAdd(cmd, 15);
        }
        catch (Exception ex) when (ex is InvalidOperationException or ObjectDisposedException)
        {
            return false;
        }
    }

    private void RunInputLoop()
    {
        initialDesktop = GetThreadDesktop(GetCurrentThreadId());
        Span<byte> keys = stackalloc byte[6];
        try
        {
            foreach (var cmd in queue!.GetConsumingEnumerable())
            {
                EnsureAttachedToInputDesktop(force: false);
                switch (cmd.Kind)
                {
                    case InputKind.Pointer:
                        UpdateCore(cmd.Movement, cmd.Buttons, cmd.X, cmd.Y, cmd.Wheel, cmd.MonitorBounds);
                        break;
                    case InputKind.Keyboard:
                        for (int i = 0; i < cmd.KeyCount; i++) keys[i] = cmd.Keys[i];
                        UpdateKeyboardCore(cmd.Modifiers, keys[..cmd.KeyCount]);
                        break;
                    case InputKind.Release:
                        ReleaseCore();
                        cmd.Done?.Set();
                        break;
                }
            }
        }
        finally
        {
            if (ownedDesktop != IntPtr.Zero)
            {
                if (initialDesktop != IntPtr.Zero) SetThreadDesktop(initialDesktop);
                CloseDesktop(ownedDesktop);
                ownedDesktop = IntPtr.Zero;
            }
        }
    }

    private void EnsureAttachedToInputDesktop(bool force)
    {
        if (!followSecureDesktop) return;
        long now = Environment.TickCount64;
        if (!force && now < nextDesktopCheck) return;
        nextDesktopCheck = now + 100;

        IntPtr desk = OpenInputDesktop(0, false, DesktopInputAccess);
        if (desk == IntPtr.Zero) return;
        string? name = ReadDesktopName(desk);
        if (!force && string.Equals(name, attachedDesktopName, StringComparison.OrdinalIgnoreCase))
        {
            CloseDesktop(desk);
            return;
        }

        if (SetThreadDesktop(desk))
        {
            if (ownedDesktop != IntPtr.Zero) CloseDesktop(ownedDesktop);
            ownedDesktop = desk;
            attachedDesktopName = name;
        }
        else
        {
            CloseDesktop(desk);
        }
    }

    private void UpdateCore(byte movement, byte buttons, int x, int y, short wheel,
        (int Left, int Top, int Width, int Height)? monitorBounds)
    {
        if (movement == 1)
        {
            if (monitorBounds is { Width: > 1, Height: > 1 } m)
            {
                var v = VirtualDesktopBounds();
                if (v.Width > 1 && v.Height > 1)
                {
                    double px = m.Left + (Math.Clamp(x, 0, 65535) / 65535.0) * (m.Width - 1);
                    double py = m.Top + (Math.Clamp(y, 0, 65535) / 65535.0) * (m.Height - 1);
                    int vx = (int)Math.Round(Math.Clamp((px - v.Left) / (v.Width - 1), 0.0, 1.0) * 65535.0);
                    int vy = (int)Math.Round(Math.Clamp((py - v.Top) / (v.Height - 1), 0.0, 1.0) * 65535.0);
                    SendMouse(0xC001, vx, vy); // MOVE | ABSOLUTE | VIRTUALDESK
                }
                else SendMouse(0x8001, x, y);
            }
            else SendMouse(0x8001, x, y);
        }
        if (movement == 2 && (x != 0 || y != 0)) SendMouse(0x0001, (short)x, (short)y);
        UpdateMouseButtons(buttons);
        if (wheel != 0) SendMouse(0x0800, data: Math.Clamp((int)wheel, -12, 12) * 120);
    }

    private void UpdateKeyboardCore(byte modifiers, ReadOnlySpan<byte> keys)
    {
        Span<byte> desired = stackalloc byte[6];
        int desiredCount = 0;
        for (int i = 0; i < keys.Length && desiredCount < desired.Length; i++)
        {
            byte vk = keys[i];
            if (vk == 0) continue;
            bool duplicate = false;
            for (int j = 0; j < desiredCount; j++)
            {
                if (desired[j] == vk) { duplicate = true; break; }
            }
            if (!duplicate) desired[desiredCount++] = vk;
        }

        // Release regular keys before modifiers so shortcuts (e.g. Ctrl+C) never leak the bare key.
        if (heldKeys.Count > 0)
        {
            Span<byte> toRelease = stackalloc byte[Math.Min(heldKeys.Count, 16)];
            int releaseCount = 0;
            foreach (byte vk in heldKeys)
            {
                bool stillHeld = false;
                for (int i = 0; i < desiredCount; i++)
                {
                    if (desired[i] == vk) { stillHeld = true; break; }
                }
                if (!stillHeld && releaseCount < toRelease.Length) toRelease[releaseCount++] = vk;
            }
            for (int i = 0; i < releaseCount; i++)
            {
                SendKey(toRelease[i], false);
                heldKeys.Remove(toRelease[i]);
            }
        }

        // Release modifiers no longer held.
        foreach (var (mask, vk) in ModifierMap)
        {
            if ((heldModifiers & mask) != 0 && (modifiers & mask) == 0)
            {
                SendKey(vk, false);
                heldModifiers = (byte)(heldModifiers & ~mask);
            }
        }

        // Press newly active modifiers before regular keys.
        foreach (var (mask, vk) in ModifierMap)
        {
            if ((heldModifiers & mask) == 0 && (modifiers & mask) != 0)
            {
                if (SendKey(vk, true)) heldModifiers |= mask;
            }
        }

        // Press newly active regular keys.
        for (int i = 0; i < desiredCount; i++)
        {
            byte vk = desired[i];
            if (!heldKeys.Contains(vk) && SendKey(vk, true)) heldKeys.Add(vk);
        }
    }

    private static readonly (byte Mask, uint Down, uint Up, int Data)[] MouseButtonTable =
    [
        (0x01, 0x0002u, 0x0004u, 0), // Left
        (0x02, 0x0008u, 0x0010u, 0), // Right
        (0x04, 0x0020u, 0x0040u, 0), // Middle
        (0x08, 0x0080u, 0x0100u, 1), // X1 (Back)
        (0x10, 0x0080u, 0x0100u, 2), // X2 (Forward)
    ];

    private void UpdateMouseButtons(byte desired)
    {
        foreach (var (mask, down, up, data) in MouseButtonTable)
        {
            if ((heldMouseButtons & mask) != (desired & mask) && SendMouse((desired & mask) != 0 ? down : up, data: data))
            {
                heldMouseButtons ^= mask;
            }
        }
    }

    private void ReleaseCore()
    {
        UpdateMouseButtons(0);
        UpdateKeyboardCore(0, []);
    }

    private bool SendMouse(uint flags, int x = 0, int y = 0, int data = 0)
    {
        var input = new Input
        {
            Type = 0,
            Union = new InputUnion { Mouse = new MouseInput { X = x, Y = y, Data = data, Flags = flags } }
        };
        return SendInputWithRetry(ref input);
    }

    private bool SendKey(byte vk, bool down)
    {
        uint flags = (down ? 0u : 0x0002u) | (IsExtendedKey(vk) ? 0x0001u : 0u);
        ushort scan = (ushort)MapVirtualKeyW(vk, 0);
        var input = new Input
        {
            Type = 1,
            Union = new InputUnion { Keyboard = new KeybdInput { Vk = vk, Scan = scan, Flags = flags } }
        };
        return SendInputWithRetry(ref input);
    }

    private bool SendInputWithRetry(ref Input input)
    {
        if (SendInput(1, ref input, Marshal.SizeOf<Input>()) == 1) return true;
        if (followSecureDesktop)
        {
            EnsureAttachedToInputDesktop(force: true);
            return SendInput(1, ref input, Marshal.SizeOf<Input>()) == 1;
        }
        return false;
    }

    private static string? ReadDesktopName(IntPtr desktop)
    {
        var name = new StringBuilder(128);
        return GetUserObjectInformation(desktop, 2, name, 256, out _) ? name.ToString() : null;
    }

    private static bool IsExtendedKey(byte vk) =>
        vk is (>= 0x21 and <= 0x28) or 0x2D or 0x2E or 0x5B or 0x5C or 0x5D or 0x6F or 0x90 or 0xA3 or 0xA5;

    private const uint DesktopInputAccess = 0x01FF;
    private const uint CursorShowing = 0x00000001;

    private enum InputKind : byte { Pointer, Keyboard, Release }

    [System.Runtime.CompilerServices.InlineArray(6)]
    private struct KeyPayload
    {
        private byte element0;
    }

    private readonly record struct InputCommand(
        InputKind Kind,
        byte Movement,
        byte Buttons,
        int X,
        int Y,
        short Wheel,
        (int Left, int Top, int Width, int Height)? MonitorBounds,
        byte Modifiers,
        KeyPayload Keys,
        int KeyCount,
        ManualResetEventSlim? Done);

    [StructLayout(LayoutKind.Sequential)]
    private struct Input { public uint Type; public InputUnion Union; }

    [StructLayout(LayoutKind.Explicit)]
    private struct InputUnion
    {
        [FieldOffset(0)] public MouseInput Mouse;
        [FieldOffset(0)] public KeybdInput Keyboard;
        [FieldOffset(0)] public HardwareInput Hardware;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MouseInput { public int X, Y, Data; public uint Flags, Time; public IntPtr Extra; }

    [StructLayout(LayoutKind.Sequential)]
    private struct KeybdInput { public ushort Vk, Scan; public uint Flags, Time; public IntPtr Extra; }

    [StructLayout(LayoutKind.Sequential)]
    private struct HardwareInput { public uint Msg; public ushort ParamL, ParamH; }

    [StructLayout(LayoutKind.Sequential)]
    private struct Point { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct CursorInfo { public int Size; public uint Flags; public IntPtr Cursor; public Point ScreenPos; }

    [DllImport("user32.dll")]
    private static extern bool GetCursorInfo(ref CursorInfo info);
    [DllImport("user32.dll")]
    private static extern uint SendInput(uint count, ref Input input, int size);
    [DllImport("user32.dll")]
    private static extern uint MapVirtualKeyW(uint code, uint mapType);
    [DllImport("user32.dll")]
    private static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr OpenInputDesktop(uint flags, bool inherit, uint access);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetThreadDesktop(IntPtr desktop);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr GetThreadDesktop(uint threadId);
    [DllImport("kernel32.dll")]
    private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")]
    private static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool GetUserObjectInformation(IntPtr handle, int index, StringBuilder value, int length, out uint needed);
}
