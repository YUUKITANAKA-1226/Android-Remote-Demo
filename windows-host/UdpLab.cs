using System.Diagnostics;
using System.Net;

namespace PocketFit.Hosting;

// Local opt-in only. Snapshot once so a running session never changes treatment.
internal enum UdpLab { Off, Large, Burst, LargeBurst, Spread }

internal static class UdpExperiment
{
    internal const int LargePlainBytes = 15 + UdpMediaSession.ShardPayloadBytes;

    internal static UdpLab Select(IPAddress peer, Func<string, bool> exists)
    {
        if (peer.IsIPv4MappedToIPv6) peer = peer.MapToIPv4();
        if (peer.GetAddressBytes() is not [100, >= 64 and <= 127, _, _]) return UdpLab.Off;
        UdpLab selected = UdpLab.Off;
        foreach (var mode in Enum.GetValues<UdpLab>())
        {
            if (mode == UdpLab.Off || !exists($"udp-{mode}.flag")) continue;
            if (selected != UdpLab.Off) return UdpLab.Off;
            selected = mode;
        }
        return selected;
    }

    // Packet i belongs to the simulated 60 Hz frame containing its nominal send time.
    // Use one absolute clock per step, with no per-packet rounding accumulation.
    internal static long BurstTicks(uint i, int bytes, int kbps, long frequency)
    {
        long frame = i * 8L * bytes * 60 / (kbps * 1000L);
        return frame * frequency / 60;
    }

    // Bound the deadline per video unit, including parity. No wait after the last packet.
    internal static long SpreadTicks(int count) =>
        count < 4 ? 0 : Math.Min(Stopwatch.Frequency * 80 / 1_000_000,
                                Stopwatch.Frequency * 3 / 1000 / (count - 1));
}
