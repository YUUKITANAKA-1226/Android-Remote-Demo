internal sealed class AdaptiveVideoRate
{
    private readonly int minimum;
    private readonly int recoveryDelayMs;
    private int maximum;
    private int target;
    private int baselineRtt = int.MaxValue;
    private int congestedSamples, healthySamples;
    private long nextChange;
    private long nextProbe, lastIncrease = -1;
    private int probeDelayMs;

    public AdaptiveVideoRate(int maximum, int minimum, int recoveryDelayMs)
    {
        this.maximum = maximum;
        this.minimum = Math.Min(minimum, maximum);
        this.recoveryDelayMs = recoveryDelayMs;
        probeDelayMs = recoveryDelayMs;
        target = maximum;
    }

    public int Target => Volatile.Read(ref target);

    public int Maximum => Volatile.Read(ref maximum);

    // Re-base the bitrate ceiling (used by dynamic FPS: a lower frame rate
    // needs a lower ceiling). The current target is clamped to the new
    // ceiling; the slow-up probe logic then works from there.
    public void SetMaximum(int max)
    {
        // A low-resolution tier can have a ceiling below the configured ABR floor.
        max = Math.Max(1, max);
        Volatile.Write(ref maximum, max);
        if (Volatile.Read(ref target) > max) Volatile.Write(ref target, max);
    }

    // Samples represent two seconds. Lower the rate sooner than raising it.
    public int Update(long now, int fps, double captureFps, int? rttMs, int? arrivalFps,
        bool sendBlocked, double sentMbps, int? lostPermille = null)
    {
        if (rttMs is int rtt && !sendBlocked) baselineRtt = Math.Min(baselineRtt, rtt);
        bool captureHealthy = captureFps >= fps * 0.85;
        bool delayGrowing = baselineRtt != int.MaxValue && rttMs >= Math.Max(50, baselineRtt + 30);
        bool congested = sendBlocked || (captureHealthy && delayGrowing);
        bool healthy = captureHealthy && !sendBlocked && !delayGrowing &&
            (lostPermille is null or <= 10) && rttMs.HasValue && arrivalFps >= fps * 0.85;

        congestedSamples = congested ? Math.Min(congestedSamples + 1, 2) : 0;
        healthySamples = healthy ? Math.Min(healthySamples + 1, 5) : 0;
        if (now < nextChange) return 0;

        int next = target;
        if (congestedSamples >= 2)
        {
            next = target - Math.Max(2, (target + 2) / 4);
            // Sustained write backpressure makes completed video writes an estimate of
            // the bandwidth left after audio. Leave headroom for bursts and TCP/TLS.
            if (sendBlocked && sentMbps > 0) next = Math.Min(next, (int)(sentMbps * 0.9));
            // After a tier recovery the current rate may still be below the
            // normal floor. Never increase it in response to congestion.
            next = Math.Max(Math.Min(minimum, target), next);
        }
        else if (healthySamples >= 5 && now >= nextProbe)
            next = Math.Min(maximum, target + (target < 10 ? 1 : 2));
        if (next == target) return 0;

        if (next < target)
        {
            // An increase followed quickly by congestion probably exceeded available bandwidth.
            probeDelayMs = lastIncrease >= 0 && now - lastIncrease <= recoveryDelayMs
                ? Math.Min(probeDelayMs * 2, 60_000)
                : recoveryDelayMs;
            nextProbe = now + probeDelayMs;
            lastIncrease = -1;
        }
        else lastIncrease = now;

        Volatile.Write(ref target, next);
        congestedSamples = healthySamples = 0;
        nextChange = now + 4_000;
        return next;
    }
}
