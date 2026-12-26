// One report can inform both controllers, but never two successive ticks.
// Local send queue observations remain valid even when feedback is missing.
internal sealed record NetworkSample(int Rtt, int ArrivalFps, long RecordedAt, int? LostPermille = null)
{
    public static NetworkSample? Take(ref NetworkSample? latest, long now)
    {
        var sample = Interlocked.Exchange(ref latest, null);
        return sample != null && now - sample.RecordedAt <= 4_000 ? sample : null;
    }
}

// Only the first two 2-second observations can qualify. A skipped tier
// update retains the first congestion vote, so persistent trouble needs
// only one more observation. Rate control still sees every observation.
internal sealed class AbrStartup
{
    public enum Action { Normal, WaitOneTick, TryDynamicRate }
    public int Ticks { get; private set; }
    private Action first;

    public Action Observe(int fps, double captureFps, NetworkSample? sample,
        bool blocked, double sentMbps, int previousKbps)
    {
        if (Ticks >= 2) return Action.Normal;
        Ticks++;
        var signal = Action.Normal;
        // Require explicit zero loss. Legacy feedback cannot rule out loss.
        if (sample is { Rtt: < 50, LostPermille: 0 } && captureFps >= fps * 0.85)
        {
            if (!blocked && sample.ArrivalFps >= fps * 0.5 && sample.ArrivalFps < fps * 0.8)
                signal = Action.WaitOneTick;
            else if (blocked && sample.ArrivalFps >= fps * 0.85 && sentMbps >= previousKbps / 1000.0 * 0.85)
                signal = Action.TryDynamicRate;
        }
        if (Ticks == 1) first = signal;
        return Ticks == 2 && signal == first ? signal : Action.Normal;
    }
}
