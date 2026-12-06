using System.Net;

namespace PocketFit.Hosting;

internal sealed class PeerThrottleTable(Action<string> log)
{
    private const int MaxTrackedIps = 256;
    private const long EntryTtlMs = 10 * 60 * 1000L;
    private const long AuthFailureWindowMs = 60 * 1000L;
    private const long AuthFailureCooldownMs = 15 * 1000L;
    private const long DisconnectSpamCooldownMs = 15 * 1000L;
    private const long LoopbackRejectionCooldownMs = 3 * 1000L;

    private sealed class Entry
    {
        public long ApprovalBlockedUntil;
        public long AuthBlockedUntil;
        public int ApprovalPenalties;
        public int AuthFailures;
        public long LastUpdated;
    }

    private readonly Dictionary<IPAddress, Entry> entries = [];

    public bool IsAuthBlocked(IPAddress peer, long now) =>
        entries.TryGetValue(peer, out var entry) && entry.AuthBlockedUntil > now;

    public bool IsApprovalBlocked(IPAddress peer, long now) =>
        entries.TryGetValue(peer, out var entry) && entry.ApprovalBlockedUntil > now;

    public void Clear(IPAddress peer) => entries.Remove(peer);

    public void RecordAuthFailure(IPAddress peer, long now)
    {
        if (IPAddress.IsLoopback(peer)) return;
        Prune(now);
        var entry = GetOrCreate(peer, now);
        if (now - entry.LastUpdated > AuthFailureWindowMs) entry.AuthFailures = 0;
        entry.LastUpdated = now;
        if (++entry.AuthFailures >= 3)
        {
            entry.AuthBlockedUntil = now + AuthFailureCooldownMs;
            entry.AuthFailures = 0;
            log($"{peer} throttled for {AuthFailureCooldownMs / 1000}s after repeated authentication failures.");
        }
    }

    public void ApplyApprovalOutcome(IPAddress peer, ApprovalOutcome outcome, long now)
    {
        if (outcome == ApprovalOutcome.Approved)
        {
            entries.Remove(peer);
            return;
        }
        if (outcome is ApprovalOutcome.SessionActive or ApprovalOutcome.Busy or ApprovalOutcome.CoolingDown)
            return;

        Prune(now);
        var entry = GetOrCreate(peer, now);
        entry.LastUpdated = now;

        if (IPAddress.IsLoopback(peer))
        {
            if (outcome is ApprovalOutcome.Rejected or ApprovalOutcome.TimedOut)
                entry.ApprovalBlockedUntil = now + LoopbackRejectionCooldownMs;
            return;
        }

        if (outcome == ApprovalOutcome.Disconnected)
        {
            entry.ApprovalBlockedUntil = Math.Max(entry.ApprovalBlockedUntil, now + DisconnectSpamCooldownMs);
            return;
        }

        // Escalating per-IP cooldown on rejection or timeout: 30s -> 60s -> 120s.
        entry.ApprovalPenalties = Math.Min(entry.ApprovalPenalties + 1, 3);
        long cooldownMs = entry.ApprovalPenalties switch
        {
            1 => 30_000L,
            2 => 60_000L,
            _ => 120_000L
        };
        entry.ApprovalBlockedUntil = now + cooldownMs;
        log($"{peer} approval cooldown active for {cooldownMs / 1000}s.");
    }

    private Entry GetOrCreate(IPAddress peer, long now)
    {
        if (!entries.TryGetValue(peer, out var entry))
        {
            entry = new Entry { LastUpdated = now };
            entries[peer] = entry;
        }
        return entry;
    }

    private void Prune(long now)
    {
        if (entries.Count < MaxTrackedIps) return;
        var expired = entries
            .Where(kv => kv.Value.ApprovalBlockedUntil <= now && kv.Value.AuthBlockedUntil <= now && now - kv.Value.LastUpdated > EntryTtlMs)
            .Select(kv => kv.Key)
            .ToArray();
        foreach (var key in expired) entries.Remove(key);
        if (entries.Count >= MaxTrackedIps)
        {
            var oldest = entries.OrderBy(kv => kv.Value.LastUpdated).Take(entries.Count / 2).Select(kv => kv.Key).ToArray();
            foreach (var key in oldest) entries.Remove(key);
        }
    }
}
