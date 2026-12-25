// Unified adaptive tier control (adaptive-resolution steps 2, 3 and 5).
//
// The two quality axes — frame rate (step 2) and resolution (step 3) —
// share one ladder, one set of congestion counters, and one encoder
// restart, so a step down moves exactly one rung and the ABR ceiling is
// re-based to the new tier in the same change. FPS and resolution are
// still managed independently in the sense that the ladder steps FPS
// first at the same resolution and only then drops resolution, exactly
// as the design doc's tier table reads:
//
//   ceiling 1080p60 -> 1080p60, 1080p30, 900p30, 720p30, 540p30, 480p30
//   ceiling 1080p30 -> 1080p30, 900p30, 720p30, 540p30, 480p30
//   ceiling 720p60  -> 720p60, 720p30, 540p30, 480p30
//   ceiling 1440p60 -> 1440p60, 1440p30, 1080p30, 900p30, 720p30, 540p30, 480p30
//
// The ladder is anchored at the step-up ceiling (the user-specified size
// and FPS before any pre-flight diagnosis override); the session starts
// at the rung matching the session size/FPS (possibly lowered by
// diagnosis) and may step back up to the ceiling on recovery. The floor
// is 480p30. Heights below the ceiling step at 30 fps only, per the tier
// table; the FPS ladder at the ceiling height follows the step-2 rule
// ([ceiling, 60, 40, 30]).
//
// Switching rules (design doc section 5.1), evaluated on the same 2 s
// samples as ABR, reusing its congestion signals:
//   - mild congestion: step down one tier after 2 samples (~4 s)
//   - severe congestion (send blocked AND arrival far below sent, or more
//     than 10% of frames dropped): step down up to two tiers after
//     1 sample (~2 s)
//   - recovery: step up one tier only after 15 healthy samples (~30 s).
//     Stepping up must be hard to earn: stepping down is fast, stepping
//     up is slow and conservative. The old 5-sample (~10 s) recovery
//     hunted — at 5% loss on a 1440p90 session the tier stepped down one
//     rung, the dropped rate fell to 0‰, it stepped back up after ~10 s,
//     and dropped again, 16 times in ~3.5 minutes, never reaching a
//     resolution drop.
//   - recurrence: congestion shortly after a step-up (within ~30 s) steps
//     down two tiers instead of one — "if it failed again right after
//     recovering, go deeper". This escalates instead of oscillating.
//   - hysteresis: step-up requires strictly healthy samples, and any change
//     starts a 4 s cooldown, so the tier cannot flap.
//
// The dropped-frame rate is the signal that actually fires on a lossy
// line. FEC + selective retransmit keep the arrival FPS high, so arrival
// alone never drops below its threshold while frames are still being
// lost in bulk (5% packet loss on the integrated build: arrival 43-60
// fps, RTT 3-6 ms, but ~580 permille of frames dropped). The rate comes
// from the client's NetworkFeedback (lostPermille, frames lost after FEC
// and retransmit, per 1000 frames in the last second); it is null when
// the client sends the 8-byte feedback, and then the older signals apply.
//
// A game's low render FPS must never be mistaken for congestion: a tier
// change requires captureFps to be healthy (the game is producing frames)
// while arrival lags behind. ABR makes the same distinction.
internal sealed class AdaptiveTier
{
    public readonly record struct Tier(int Height, int Fps);

    private readonly Tier[] tiers;
    private readonly int ceilingBitrateKbps;
    private int index;
    private int baselineRtt = int.MaxValue;
    private int congestedSamples, healthySamples;
    private long nextChange;
    // Tick (Environment.TickCount64, ms) of the last step-up, or
    // long.MinValue when the tier has never stepped up. Congestion within
    // RecurrenceWindowMs of a step-up steps down two rungs instead of one.
    private long lastStepUpTick = long.MinValue;

    private const int HealthySamplesToStepUp = 15; // ~30 s at 2 s/sample
    private const long RecurrenceWindowMs = 30_000;

    public AdaptiveTier(int sessionHeight, int sessionFps, int ceilingHeight, int ceilingFps, int sessionBitrate)
    {
        int ceilingH = PocketFit.Hosting.StreamHello.IsValidHeight(ceilingHeight) ? ceilingHeight : sessionHeight;
        int ceilingF = PocketFit.Hosting.StreamHello.IsValidFps(ceilingFps) ? ceilingFps : sessionFps;
        int floorFps = Math.Min(ceilingF, 30);
        var list = new List<Tier>();
        // FPS ladder at the ceiling height. Sessions starting at 30+ fps never
        // auto-step below 30 fps; sessions explicitly started at 15/20/24 fps
        // stay at that frame rate and only adapt resolution.
        if (ceilingF >= 30)
        {
            foreach (int candidate in new[] { ceilingF, 60, 40, 30 })
            {
                if (candidate <= ceilingF && candidate >= 30 && !list.Any(t => t.Height == ceilingH && t.Fps == candidate))
                    list.Add(new Tier(ceilingH, candidate));
            }
        }
        else
        {
            list.Add(new Tier(ceilingH, ceilingF));
        }
        // Resolution steps at floorFps (30 fps for 30+ ceilings, or the
        // user's low FPS), below the ceiling height.
        foreach (int h in new[] { 1080, 900, 720, 540, 480 })
        {
            if (h < ceilingH && h >= 480) list.Add(new Tier(h, floorFps));
        }
        tiers = [.. list];
        // Start at the session size/FPS (possibly lowered by diagnosis):
        // the highest rung at or below it.
        index = tiers.Length - 1;
        for (int i = 0; i < tiers.Length; i++)
        {
            if (tiers[i].Height <= sessionHeight && tiers[i].Fps <= sessionFps) { index = i; break; }
        }
        ceilingBitrateKbps = sessionBitrate <= 50 ? sessionBitrate * 1000 : sessionBitrate;
    }

    public Tier Current => tiers[index];
    public Tier Ceiling => tiers[0];
    public int Index => index;
    public bool CanStep => tiers.Length > 1;
    public bool AtCeiling => index == 0;
    public bool AtFloor => index == tiers.Length - 1;

    // Bitrate ceiling for a tier, from the design tier table (HEVC). Used to
    // re-base ABR when the tier changes: a lower tier needs far less bitrate,
    // so leaving ABR's ceiling at the higher value would keep pushing a
    // bitrate the line cannot carry.
    public static int TierBitrateCeiling(int height, int fps)
    {
        int at30 = height switch
        {
            >= 1080 => 10,
            >= 900 => 6,
            >= 720 => 4,
            >= 540 => 2,
            _ => 1
        };
        return fps switch
        {
            >= 60 => at30 * 2,
            >= 40 => (at30 + at30 * 2) / 2,
            _ => at30
        };
    }

    // The ABR bitrate ceiling for the current tier, never above the session
    // bitrate (the user asked for at most that much).
    public int CurrentBitrateCeiling() =>
        Math.Max(1, CurrentBitrateCeilingKbps() / 1000);

    public int CurrentBitrateCeilingKbps() =>
        Math.Min(ceilingBitrateKbps, TierBitrateCeiling(tiers[index].Height, tiers[index].Fps) * 1000);

    // Move the tier index directly (used by the failure-recovery revert).
    // Returns false when the index is out of range.
    public bool MoveTo(int newIndex)
    {
        if (newIndex < 0 || newIndex >= tiers.Length) return false;
        index = newIndex;
        congestedSamples = healthySamples = 0;
        // The revert undoes the last change, so a step-up it cancels no
        // longer counts as a recent step-up for the recurrence rule.
        lastStepUpTick = long.MinValue;
        nextChange = Environment.TickCount64 + 4_000;
        return true;
    }

    // Returns the new tier, or null when nothing changes. `fps` is the
    // current tier's FPS (what the encoder is producing); `captureFps` is
    // what the game/capture actually rendered. `lostPermille` is the
    // client's dropped-frame rate (frames lost after FEC and retransmit,
    // per 1000 frames in the last feedback second), or null when the
    // client sent the 8-byte feedback without it.
    public Tier? Update(long now, int fps, double captureFps, int? rttMs, int? arrivalFps,
        bool sendBlocked, int? lostPermille)
    {
        if (rttMs is int rtt && !sendBlocked) baselineRtt = Math.Min(baselineRtt, rtt);
        bool captureHealthy = captureFps >= fps * 0.85;
        bool delayGrowing = baselineRtt != int.MaxValue && rttMs >= Math.Max(50, baselineRtt + 30);
        bool arrivalLow = arrivalFps.HasValue && arrivalFps.Value < fps * 0.8;
        bool arrivalVeryLow = arrivalFps.HasValue && arrivalFps.Value < fps * 0.5;
        // Dropped frames: more than 1% of frames unrecoverable is mild
        // congestion (same threshold as adaptive FEC's step-down), more
        // than 10% is severe. Gated on captureHealthy so a slowly
        // rendering game cannot produce a high rate from a tiny sample.
        bool dropping = lostPermille is int lp && lp > 10;
        bool droppingSevere = lostPermille is int lp2 && lp2 > 100;
        bool congested = sendBlocked || (captureHealthy && delayGrowing) || (captureHealthy && arrivalLow)
            || (captureHealthy && dropping);
        bool severe = (sendBlocked && arrivalVeryLow) || (captureHealthy && droppingSevere);
        // Do not step back up while frames are still being dropped.
        bool healthy = captureHealthy && !sendBlocked && !delayGrowing &&
            (lostPermille is null or <= 10) &&
            rttMs.HasValue && arrivalFps >= fps * 0.85;

        congestedSamples = congested ? Math.Min(congestedSamples + 1, 2) : 0;
        healthySamples = healthy ? Math.Min(healthySamples + 1, HealthySamplesToStepUp) : 0;
        if (now < nextChange) return null;

        int next = index;
        if (severe && congestedSamples >= 1) next = Math.Min(index + 2, tiers.Length - 1);
        else if (congestedSamples >= 2)
        {
            // Recurrence: congestion shortly after a step-up means the
            // higher tier cannot hold — go two rungs deeper instead of
            // stepping down one and hunting back up again.
            bool recurred = lastStepUpTick != long.MinValue && now - lastStepUpTick <= RecurrenceWindowMs;
            next = Math.Min(index + (recurred ? 2 : 1), tiers.Length - 1);
        }
        else if (healthySamples >= HealthySamplesToStepUp && index > 0)
        {
            next = index - 1;
            lastStepUpTick = now;
        }
        if (next == index) return null;

        index = next;
        congestedSamples = healthySamples = 0;
        nextChange = now + 4_000;
        return tiers[index];
    }
}
