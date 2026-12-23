using System.Diagnostics;
using PocketFit.Hosting;

internal static class FramePacingChecks
{
    public static async Task Run()
    {
        foreach (int fps in new[] { 15, 20, 24, 30, 60, 90, 120 })
        {
            var pacer = new FfmpegFramePacer(fps);
            if (pacer.RemainingTicks(0) != 0) throw new Exception("First frame delayed");
            long before = Stopwatch.GetTimestamp();
            await pacer.WaitAsync(before, CancellationToken.None);
            long after = Stopwatch.GetTimestamp();
            long interval = Stopwatch.Frequency * 3 / (5L * fps);
            if (pacer.RemainingTicks(before) < interval || pacer.RemainingTicks(after) > interval ||
                pacer.RemainingTicks(after + interval) != 0)
                throw new Exception($"Incorrect pacing at {fps} fps");
        }

        var stream = new FfmpegFramePacer(60);
        long start = Stopwatch.GetTimestamp();
        await stream.WaitAsync(start, CancellationToken.None);
        await stream.WaitAsync(Stopwatch.GetTimestamp(), CancellationToken.None);
        if (Stopwatch.GetElapsedTime(start).TotalMilliseconds < 9)
            throw new Exception("Burst was not paced");

        using var stop = new CancellationTokenSource();
        var slow = new FfmpegFramePacer(1);
        await slow.WaitAsync(Stopwatch.GetTimestamp(), stop.Token);
        var waiting = slow.WaitAsync(Stopwatch.GetTimestamp(), stop.Token);
        stop.Cancel();
        try
        {
            await waiting;
            throw new Exception("Pacing ignored cancellation");
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        Console.WriteLine("FFmpeg frame pacing passed");
    }
}
