internal sealed class AdaptiveVideoRate
{
    private readonly int minimumKbps;
    private readonly int recoveryDelayMs;
    private int maximumKbps;
    private int targetKbps;
    private int baselineRtt = int.MaxValue;
    private int congestedSamples, healthySamples;
    private long nextChange;
    private long nextProbe, lastIncrease = -1;
    private int probeDelayMs;

    private static int ToKbps(int value) => value <= 50 ? value * 1000 : value;
    private static int RoundStepKbps(int kbps) => Math.Max(500, ((kbps + 250) / 500) * 500);

    public AdaptiveVideoRate(int maximum, int minimum, int recoveryDelayMs)
    {
        maximumKbps = Math.Max(500, ToKbps(maximum));
        minimumKbps = Math.Min(Math.Max(500, ToKbps(minimum)), maximumKbps);
        this.recoveryDelayMs = recoveryDelayMs;
        probeDelayMs = recoveryDelayMs;
        targetKbps = maximumKbps;
    }

    public int TargetKbps => Volatile.Read(ref targetKbps);

    public int MaximumKbps => Volatile.Read(ref maximumKbps);

    public int Target => (TargetKbps + 500) / 1000;

    public int Maximum => (MaximumKbps + 500) / 1000;

    // Re-base the bitrate ceiling (used by dynamic FPS: a lower frame rate
    // needs a lower ceiling). The current target is clamped to the new
    // ceiling; the slow-up probe logic then works from there.
    public void SetMaximum(int max) => SetMaximumKbps(ToKbps(max));

    public void SetMaximumKbps(int maxKbps)
    {
        // A low-resolution tier can have a ceiling below the configured ABR floor.
        maxKbps = Math.Max(500, maxKbps);
        Volatile.Write(ref maximumKbps, maxKbps);
        if (Volatile.Read(ref targetKbps) > maxKbps) Volatile.Write(ref targetKbps, maxKbps);
    }

    // Samples represent two seconds. Lower the rate sooner than raising it.
    public int Update(long now, int fps, double captureFps, int? rttMs, int? arrivalFps,
        bool sendBlocked, double sentMbps, int? lostPermille = null)
    {
        int nextKbps = UpdateKbps(now, fps, captureFps, rttMs, arrivalFps, sendBlocked, sentMbps, lostPermille);
        return nextKbps == 0 ? 0 : (nextKbps + 500) / 1000;
    }

    public int UpdateKbps(long now, int fps, double captureFps, int? rttMs, int? arrivalFps,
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

        int current = Volatile.Read(ref targetKbps);
        int max = Volatile.Read(ref maximumKbps);
        int next = current;
        if (congestedSamples >= 2)
        {
            int drop = current <= 2000
                ? 500
                : Math.Max(2000, ((current / 1000 + 2) / 4) * 1000);
            next = current - drop;
            // Sustained write backpressure makes completed video writes an estimate of
            // the bandwidth left after audio. Leave headroom for bursts and TCP/TLS.
            if (sendBlocked && sentMbps > 0)
            {
                int cap = current <= 2000 ? RoundStepKbps((int)(sentMbps * 900)) : (int)(sentMbps * 0.9) * 1000;
                next = Math.Min(next, cap);
            }
            // After a tier recovery the current rate may still be below the
            // normal floor. Never increase it in response to congestion.
            next = Math.Max(Math.Min(minimumKbps, current), next);
        }
        else if (healthySamples >= 5 && now >= nextProbe)
        {
            int step = current < 3000 ? 500 : (current < 10_000 ? 1000 : 2000);
            next = Math.Min(max, current + step);
        }
        if (next == current) return 0;

        if (next < current)
        {
            // An increase followed quickly by congestion probably exceeded available bandwidth.
            probeDelayMs = lastIncrease >= 0 && now - lastIncrease <= recoveryDelayMs
                ? Math.Min(probeDelayMs * 2, 60_000)
                : recoveryDelayMs;
            nextProbe = now + probeDelayMs;
            lastIncrease = -1;
        }
        else lastIncrease = now;

        Volatile.Write(ref targetKbps, next);
        congestedSamples = healthySamples = 0;
        nextChange = now + 4_000;
        return next;
    }
}
