// Adaptive FEC: adjusts the XOR parity group size from the client's frame-loss
// feedback. Smaller groups mean more parity (better recovery, more overhead);
// larger groups mean less parity (less overhead, weaker recovery).
// The packet header already carries the group size, so the client follows
// changes without a protocol update.
internal sealed class AdaptiveFec
{
    // Group sizes from most to least parity. Index 2 (group 8, 12.5% overhead) is the default.
    private static readonly int[] Levels = [4, 6, 8, 12, 16];
    private const int DefaultLevel = 2;
    // Step down (more parity) when more than 1% of frames are lost after FEC.
    private const int LossStepDownPermille = 10;
    // Step up (less parity) only after 5 consecutive clean samples (about 10 seconds).
    private const int HealthySamplesToStepUp = 5;
    private const long MinChangeIntervalMs = 4000;

    private int level = DefaultLevel;
    private int healthySamples;
    private long nextChange;

    public int GroupSize => Levels[level];

    // lostPermille: frames lost after FEC, per 1000 frames. recoveredPermille: frames
    // recovered by FEC, per 1000 frames. Returns the new group size, or 0 when unchanged.
    public int Update(long now, int lostPermille, int recoveredPermille)
    {
        if (lostPermille > LossStepDownPermille)
        {
            healthySamples = 0;
            if (now < nextChange || level <= 0) return 0;
            level--;
            nextChange = now + MinChangeIntervalMs;
            return Levels[level];
        }

        if (lostPermille == 0 && recoveredPermille == 0)
        {
            healthySamples = Math.Min(healthySamples + 1, HealthySamplesToStepUp);
            if (healthySamples < HealthySamplesToStepUp || now < nextChange || level >= Levels.Length - 1) return 0;
            level++;
            healthySamples = 0;
            nextChange = now + MinChangeIntervalMs;
            return Levels[level];
        }

        healthySamples = 0;
        return 0;
    }
}
