using System.Diagnostics;

namespace PocketFit.Hosting;

// One sequential FFmpeg reader per capture attempt. Leave room to catch up after
// a stall, but avoid submitting a burst within a single display refresh.
internal sealed class FfmpegFramePacer(int fps)
{
    private readonly long minimumTicks = Stopwatch.Frequency * 3 / (5L * fps);
    private long? lastSubmission;

    internal long RemainingTicks(long now) =>
        lastSubmission is long last ? Math.Max(0, last + minimumTicks - now) : 0;

    public async ValueTask WaitAsync(long availableAt, CancellationToken token)
    {
        long remaining = RemainingTicks(availableAt);
        if (remaining > 0)
            await HighResolutionTimer.DelayAsync(Stopwatch.GetElapsedTime(0, remaining), token);
        token.ThrowIfCancellationRequested();
        lastSubmission = Stopwatch.GetTimestamp();
    }
}
