using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;

namespace PocketFit.Hosting;

internal sealed class HighResolutionTimer : WaitHandle
{
    private const uint HighResolution = 0x00000002;
    private const uint ModifyStateAndSynchronize = 0x00100002;

    public static async Task DelayAsync(TimeSpan delay, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        using var timer = new HighResolutionTimer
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
