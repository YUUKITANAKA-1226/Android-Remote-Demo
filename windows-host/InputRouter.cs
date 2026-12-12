using System.Diagnostics;
using System.Buffers.Binary;

namespace PocketFit.Hosting;

internal sealed class InputRouter(WindowsInput input, Func<IVirtualGamepad?> getGamepad, bool secureDesktopEnabled, GamepadTiming gamepadTiming)
{
    private long gamepadReports, dispatchTicks, maxDispatchTicks;
    public string TimingSummary => $"gamepad reports={gamepadReports}, dispatchUs(avg/max)=" +
        $"{Stopwatch.GetElapsedTime(0, dispatchTicks).TotalMicroseconds / Math.Max(1, gamepadReports):F0}/" +
        $"{Stopwatch.GetElapsedTime(0, maxDispatchTicks).TotalMicroseconds:F0}";

    private long nextInteractiveCheck;
    private bool interactive = true;
    private bool releasedForLock;
    private bool usingViiperPointer;
    private bool usingViiperKeyboard;

    public bool IsBlockedByLockScreen()
    {
        if (secureDesktopEnabled) return false;
        long now = Environment.TickCount64;
        if (now >= nextInteractiveCheck)
        {
            interactive = WindowsInput.IsInteractive();
            nextInteractiveCheck = now + 250;
        }
        if (!interactive)
        {
            if (!releasedForLock)
            {
                input.Release();
                releasedForLock = true;
            }
            return true;
        }
        releasedForLock = false;
        return false;
    }

    public async ValueTask<bool> TryDispatchCommonAsync(byte kind, byte[] data, CancellationToken token)
    {
        if (kind == Wire.Pointer && data.Length == 8 && data[0] == 2 && data[1] <= 31)
        {
            var gamepad = getGamepad();
            short dx = BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(2));
            short dy = BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(4));
            short wheel = BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(6));
            if (gamepad?.SupportsPointer == true)
            {
                if (!usingViiperPointer) { input.Release(); usingViiperPointer = true; }
                await gamepad.UpdatePointerAsync(data[1], dx, dy, wheel, token);
            }
            else
            {
                input.Update(2, data[1], (ushort)dx, (ushort)dy, wheel);
            }
            return true;
        }

        if (kind == Wire.Gamepad && data.Length == 9 && data[2] <= 8)
        {
            var gamepad = getGamepad();
            if (gamepad != null)
            {
                long start = Stopwatch.GetTimestamp();
                await gamepad.UpdateAsync(data, gamepadTiming, token);
                long elapsed = Stopwatch.GetTimestamp() - start;
                gamepadReports++;
                dispatchTicks += elapsed;
                maxDispatchTicks = Math.Max(maxDispatchTicks, elapsed);
            }
            return true;
        }

        if (kind == Wire.Keyboard && data.Length == 7 && data[0] <= 15)
        {
            var gamepad = getGamepad();
            if (gamepad?.SupportsKeyboard == true)
            {
                if (!usingViiperKeyboard) { input.Release(); usingViiperKeyboard = true; }
                await gamepad.UpdateKeyboardAsync(data[0], data.AsMemory(1, 6), token);
            }
            else
            {
                input.UpdateKeyboard(data[0], data.AsSpan(1, 6));
            }
            return true;
        }

        return false;
    }
}
