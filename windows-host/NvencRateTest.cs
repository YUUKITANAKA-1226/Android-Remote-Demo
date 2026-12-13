// Opt-in A/B test. Only the throughput sampler advances the schedule.
internal sealed class NvencRateTest(int ceiling, bool dynamicRate)
{
    private int target = ceiling;
    private readonly int highRate = ceiling;
    private int samples;
    public bool UseDynamic { get; } = dynamicRate;
    public int Target => Volatile.Read(ref target);
    private long lastSent;
    private int stalls;
    private double totalMs, maxMs;

    // WriteMedia is the sole writer. Count completed pictures, not fragments.
    public void Sent(long timestamp)
    {
        if (lastSent != 0)
        {
            double ms = System.Diagnostics.Stopwatch.GetElapsedTime(lastSent, timestamp).TotalMilliseconds;
            if (ms >= 50)
            {
                stalls++;
                totalMs += ms;
                maxMs = Math.Max(maxMs, ms);
            }
        }
        lastSent = timestamp;
    }

    public string Summary() => FormattableString.Invariant(
        $"NVENC rate test: send gaps >=50ms {stalls}, avg {totalMs / Math.Max(1, stalls):F1} ms, max {maxMs:F1} ms.");

    public static NvencRateTest? Create(RemoteSessionConfig config)
    {
        string? mode = Environment.GetEnvironmentVariable("POCKETFIT_NVENC_RATE_TEST");
        if (mode is not ("dynamic" or "restart") || !config.AdaptiveBitrate || !config.PreferSubframes || config.ProbeOnly ||
            config.Encoder != "nvenc" || config.Monitor?.IsNvidia != true || config.Bitrate <= 2 ||
            NvencSubframe.FindExecutable() == null) return null;
        return new(config.Bitrate, mode == "dynamic");
    }

    public int Sample()
    {
        if (++samples < 3) return 0;
        samples = 0;
        int next = Target == highRate ? 2 : highRate;
        Volatile.Write(ref target, next);
        return next;
    }
}
