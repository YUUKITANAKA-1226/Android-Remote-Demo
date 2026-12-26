using System.Buffers.Binary;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using System.Security.Cryptography;
using PocketFit.Hosting;

static class UdpFecOrderChecks
{
    private const int HeaderBytes = 16;
    private const int TagBytes = 16;
    private const int VideoHeaderBytes = 15;
    private const int ShardPayloadBytes = UdpMediaSession.ShardPayloadBytes;
    private const byte KindVideoData = 3;
    private const byte KindVideoFec = 4;

    private sealed record CapturedPacket(byte Kind, int Index, int TotalShards, int FecGroupSize, int FrameTotalLen, byte[] Plain, int WireBytes);

    public static async Task Run()
    {
        await CheckUdpLab();
        await CheckBoundaryBurstLoss25To128();
        await CheckGroupSizesEdgeCasesAndAnomalies();
        await CheckPathByteAccounting();
        await CheckResendPreservesOriginalFecGroupSize();
        await CheckProbeEndAndFecSplitDistribution();
        Console.WriteLine("UDP FEC parity order and recovery checks passed");
    }

    private static async Task CheckUdpLab()
    {
        var peer = IPAddress.Parse("100.64.0.1");
        Check(UdpExperiment.Select(peer, _ => false) == UdpLab.Off, "default");
        Check(UdpExperiment.Select(peer, _ => true) == UdpLab.Off, "ambiguous flags");
        Check(UdpExperiment.Select(IPAddress.Loopback, n => n == "udp-Large.flag") == UdpLab.Off, "local");
        Check(UdpExperiment.Select(peer, n => n == "udp-LargeBurst.flag") == UdpLab.LargeBurst, "mode");
        // 30 Mbps at 1200 B => 52.08 packets/frame. First 53 start at tick 0.
        Check(UdpExperiment.BurstTicks(52, 1200, 30000, 60000) == 0, "burst tail");
        Check(UdpExperiment.BurstTicks(53, 1200, 30000, 60000) == 1000, "burst boundary");
        Check(UdpExperiment.SpreadTicks(3) == 0, "tiny units");
        Check(UdpExperiment.SpreadTicks(100) * 99 <= System.Diagnostics.Stopwatch.Frequency * 3 / 1000,
            "spread deadline");
        using var harness = new LoopbackHarness(fecSplit: false, dualPath: false);
        await harness.CheckProbeSizes();
    }

    private static async Task CheckBoundaryBurstLoss25To128()
    {
        const int groupSize = 8;
        int[] tailLengths = [1, 37, 640, 1279, ShardPayloadBytes];
        int totalCases = 0;
        int recoveredCases = 0;

        using var harness = new LoopbackHarness(fecSplit: false, dualPath: false);
        harness.Session.SetFecGroupSize(groupSize);

        for (int n = 25; n <= 128; n++)
        {
            int numGroups = (n + groupSize - 1) / groupSize;
            int tailLen = tailLengths[(n - 25) % tailLengths.Length];
            int frameLen = (n - 1) * ShardPayloadBytes + tailLen;
            byte[] payload = MakePattern(frameLen, seed: n * 31 + tailLen);

            var packets = await harness.SendAndCapturePrimaryAsync(payload);
            int expectedPackets = n + numGroups;
            Check(packets.Count == expectedPackets, $"N={n}: expected {expectedPackets} packets, got {packets.Count}");

            int expectedWireBytes = ExpectedWireBytes(frameLen, n, numGroups);
            int actualWireBytes = packets.Sum(p => p.WireBytes);
            Check(actualWireBytes == expectedWireBytes, $"N={n}: wire bytes {actualWireBytes} != {expectedWireBytes}");
            Check(harness.Session.LastVideoDataShards == n && harness.Session.LastVideoParityShards == numGroups,
                $"N={n}: shard counters mismatch");

            // Verify parity transmission order rotates from N % G.
            for (int k = 0; k < numGroups; k++)
            {
                var p = packets[n + k];
                int expectedGroup = (n + k) % numGroups;
                Check(p.Kind == KindVideoFec && p.Index == expectedGroup,
                    $"N={n}: parity[{k}] expected group {expectedGroup}, got kind={p.Kind} idx={p.Index}");
            }

            // Drop 4 consecutive packets starting at each of the last 3 data shards.
            for (int offset = 1; offset <= 3; offset++)
            {
                int dropStart = n - offset;
                var surviving = packets.Where((_, idx) => idx < dropStart || idx >= dropStart + 4).ToList();
                var recovered = ReassembleLikeAndroid(surviving, out int fecRecovered);
                totalCases++;
                if (recovered != null && recovered.AsSpan().SequenceEqual(payload) && fecRecovered == 4 - Math.Max(0, dropStart + 4 - n))
                    recoveredCases++;
                else
                    throw new Exception($"N={n} dropStart={dropStart}: failed recovery or byte mismatch");
            }
        }

        Check(totalCases == 312 && recoveredCases == 312, $"expected 312/312 boundary burst recoveries, got {recoveredCases}/{totalCases}");
    }

    private static async Task CheckGroupSizesEdgeCasesAndAnomalies()
    {
        using var harness = new LoopbackHarness(fecSplit: false, dualPath: false);

        for (int groupSize = UdpMediaSession.MinFecGroupSize; groupSize <= UdpMediaSession.MaxFecGroupSize; groupSize++)
        {
            harness.Session.SetFecGroupSize(groupSize);

            // Test G=1 (same as legacy), G=2, G=3 (G < 4 boundary), N divisible by G, and N % G != 0.
            int[] shardCounts = [1, groupSize, groupSize + 1, groupSize * 2 + 1, groupSize * 3 + 1, groupSize * 4 + 1];
            foreach (int n in shardCounts)
            {
                int numGroups = (n + groupSize - 1) / groupSize;
                int tailLen = (n * 97 + groupSize * 13) % ShardPayloadBytes;
                if (tailLen == 0) tailLen = 1;
                int frameLen = (n - 1) * ShardPayloadBytes + tailLen;
                byte[] payload = MakePattern(frameLen, seed: groupSize * 1000 + n);

                var packets = await harness.SendAndCapturePrimaryAsync(payload);
                Check(packets.Count == n + numGroups, $"G={numGroups} N={n}: unexpected packet count");

                // 1) Parity-only loss: all data shards arrive, all parity shards dropped.
                var dataOnly = packets.Where(p => p.Kind == KindVideoData).ToList();
                var recoveredDataOnly = ReassembleLikeAndroid(dataOnly, out int rec0);
                Check(recoveredDataOnly != null && recoveredDataOnly.AsSpan().SequenceEqual(payload) && rec0 == 0,
                    $"groupSize={groupSize} N={n}: parity-only loss failed");

                // 2) Boundary burst loss of length numGroups (for G < 4, guaranteed recoverable length is G).
                int dropLen = numGroups;
                int dropStart = Math.Max(0, n - Math.Max(1, dropLen - 1));
                var afterBurst = packets.Where((_, idx) => idx < dropStart || idx >= dropStart + dropLen).ToList();
                var recoveredBurst = ReassembleLikeAndroid(afterBurst, out _);
                Check(recoveredBurst != null && recoveredBurst.AsSpan().SequenceEqual(payload),
                    $"groupSize={groupSize} N={n} G={numGroups}: burst loss of {dropLen} at {dropStart} failed");

                // 3) Reordered (reversed + deterministic shuffle) with boundary burst loss.
                var reversed = new List<CapturedPacket>(afterBurst);
                reversed.Reverse();
                var recoveredReversed = ReassembleLikeAndroid(reversed, out _);
                Check(recoveredReversed != null && recoveredReversed.AsSpan().SequenceEqual(payload),
                    $"groupSize={groupSize} N={n}: reversed delivery failed");

                var shuffled = DeterministicShuffle(afterBurst, seed: groupSize * 100 + n);
                var recoveredShuffled = ReassembleLikeAndroid(shuffled, out _);
                Check(recoveredShuffled != null && recoveredShuffled.AsSpan().SequenceEqual(payload),
                    $"groupSize={groupSize} N={n}: shuffled delivery failed");

                // 4) Duplicate packets (every surviving packet delivered twice) with boundary burst loss.
                var duplicated = new List<CapturedPacket>(afterBurst.Count * 2);
                duplicated.AddRange(afterBurst);
                duplicated.AddRange(shuffled);
                var recoveredDup = ReassembleLikeAndroid(duplicated, out _);
                Check(recoveredDup != null && recoveredDup.AsSpan().SequenceEqual(payload),
                    $"groupSize={groupSize} N={n}: duplicate delivery failed");
            }
        }
    }

    private static async Task CheckPathByteAccounting()
    {
        const int n = 25;
        const int groupSize = 8;
        const int numGroups = 4;
        int frameLen = (n - 1) * ShardPayloadBytes + 123;
        byte[] payload = MakePattern(frameLen, seed: 5252);

        int dataWire = ExpectedDataWireBytes(frameLen, n);
        int parityWire = numGroups * (HeaderBytes + VideoHeaderBytes + ShardPayloadBytes + TagBytes);
        int totalWire = dataWire + parityWire;

        // Single path
        using (var single = new LoopbackHarness(fecSplit: false, dualPath: false))
        {
            single.Session.SetFecGroupSize(groupSize);
            var (primary, secondary) = await single.SendAndCaptureBothAsync(payload);
            Check(primary.Count == n + numGroups && secondary.Count == 0, "single path packet counts");
            Check(single.Session.LastVideoPathMode == "single" &&
                  single.Session.LastVideoPrimaryBytes == totalWire &&
                  single.Session.LastVideoSecondaryBytes == 0,
                  "single path byte accounting");
        }

        // Dual path (full duplication)
        using (var dual = new LoopbackHarness(fecSplit: false, dualPath: true))
        {
            dual.Session.SetFecGroupSize(groupSize);
            var (primary, secondary) = await dual.SendAndCaptureBothAsync(payload);
            Check(primary.Count == n + numGroups && secondary.Count == n + numGroups, "dual path packet counts");
            Check(dual.Session.LastVideoPathMode == "dual" &&
                  dual.Session.LastVideoPrimaryBytes == totalWire &&
                  dual.Session.LastVideoSecondaryBytes == totalWire,
                  "dual path byte accounting");
        }

        // FEC split (data on secondary hotspot, parity on primary router)
        using (var split = new LoopbackHarness(fecSplit: true, dualPath: true))
        {
            split.Session.SetFecGroupSize(groupSize);
            var (primary, secondary) = await split.SendAndCaptureBothAsync(payload);
            Check(primary.Count == numGroups && primary.All(p => p.Kind == KindVideoFec), "split primary carries parity");
            Check(secondary.Count == n && secondary.All(p => p.Kind == KindVideoData), "split secondary carries data");
            Check(split.Session.LastVideoPathMode == "split" &&
                  split.Session.LastVideoPrimaryBytes == parityWire &&
                  split.Session.LastVideoSecondaryBytes == dataWire,
                  "split path byte accounting");

            // Combined packets from both paths recover the frame even with loss.
            var combined = new List<CapturedPacket>(secondary.Count + primary.Count);
            combined.AddRange(secondary.SkipLast(2));
            combined.AddRange(primary);
            var recovered = ReassembleLikeAndroid(combined, out int rec);
            Check(recovered != null && recovered.AsSpan().SequenceEqual(payload) && rec == 2,
                "split path combined recovery");
        }
    }

    // Mirrors Android UdpMediaReceiver.handleVideo / tryRecoverGroup verbatim.
    private static byte[]? ReassembleLikeAndroid(IReadOnlyList<CapturedPacket> packets, out int fecRecovered)
    {
        fecRecovered = 0;
        if (packets.Count == 0) return null;
        int recoveredCount = 0;
        int totalShards = packets[0].TotalShards;
        int fecGroupSize = packets[0].FecGroupSize;
        int totalLen = packets[0].FrameTotalLen;
        int numGroups = (totalShards + fecGroupSize - 1) / fecGroupSize;

        byte[] data = new byte[totalLen];
        bool[] present = new bool[totalShards];
        byte[]?[] parity = new byte[numGroups][];
        int receivedShards = 0;

        static int ShardLen(int len, int idx) => Math.Min(ShardPayloadBytes, len - idx * ShardPayloadBytes);

        void TryRecoverGroup(int groupIdx)
        {
            byte[]? p = parity[groupIdx];
            if (p == null) return;
            int missing = -1;
            for (int s = groupIdx; s < totalShards; s += numGroups)
            {
                if (!present[s])
                {
                    if (missing >= 0) return;
                    missing = s;
                }
            }
            if (missing < 0) return;
            int expectedLen = ShardLen(totalLen, missing);
            int missingOffset = missing * ShardPayloadBytes;
            Array.Copy(p, 0, data, missingOffset, expectedLen);
            for (int s = groupIdx; s < totalShards; s += numGroups)
            {
                if (s == missing) continue;
                int presentOffset = s * ShardPayloadBytes;
                int limit = Math.Min(expectedLen, ShardLen(totalLen, s));
                for (int i = 0; i < limit; i++)
                    data[missingOffset + i] ^= data[presentOffset + i];
            }
            present[missing] = true;
            receivedShards++;
            recoveredCount++;
        }

        foreach (var pkt in packets)
        {
            if (pkt.TotalShards != totalShards || pkt.FecGroupSize != fecGroupSize || pkt.FrameTotalLen != totalLen)
                continue;
            int payloadLen = pkt.Plain.Length - VideoHeaderBytes;
            if (pkt.Kind == KindVideoData)
            {
                if (pkt.Index >= totalShards || payloadLen != ShardLen(totalLen, pkt.Index)) continue;
                if (!present[pkt.Index])
                {
                    Array.Copy(pkt.Plain, VideoHeaderBytes, data, pkt.Index * ShardPayloadBytes, payloadLen);
                    present[pkt.Index] = true;
                    receivedShards++;
                    TryRecoverGroup(pkt.Index % numGroups);
                }
            }
            else if (pkt.Kind == KindVideoFec)
            {
                if (pkt.Index >= numGroups || payloadLen != ShardPayloadBytes) continue;
                if (parity[pkt.Index] == null)
                {
                    parity[pkt.Index] = pkt.Plain[VideoHeaderBytes..];
                    TryRecoverGroup(pkt.Index);
                }
            }
        }

        fecRecovered = recoveredCount;
        return receivedShards == totalShards ? data : null;
    }

    private static async Task CheckResendPreservesOriginalFecGroupSize()
    {
        int[] groupSizes = [4, 6, 8, 12, 16];
        int sameCount = 0;
        int switchCount = 0;

        using var harness = new LoopbackHarness(fecSplit: false, dualPath: false);

        // 1) Fixed setting (5/5) and both switch directions across 4, 6, 8, 12, 16 (20/20),
        //    verifying old frame resends keep the original group size while new frames use the new size.
        foreach (int from in groupSizes)
        {
            foreach (int to in groupSizes)
            {
                harness.Session.SetFecGroupSize(from);
                // Ensure at least 2 shards in group 0: n = from + 1 yields numGroups = 2, so shards 0 and 2 share group 0.
                int n = from + 1;
                int tailLen = ((from * 53 + to * 17) % (ShardPayloadBytes - 1)) + 1;
                int frameLen = (n - 1) * ShardPayloadBytes + tailLen;
                byte[] oldPayload = MakePattern(frameLen, seed: from * 100 + to);

                var initialPackets = await harness.SendAndCapturePrimaryAsync(oldPayload);
                uint oldFrameId = harness.Session.LastVideoFrameId;
                int numGroups = (n + from - 1) / from;
                Check(numGroups >= 2, $"expected at least 2 groups for from={from}, n={n}");
                Check(initialPackets.All(p => p.FecGroupSize == from), $"initial packets mismatch from={from}");

                // Drop two data shards in group 0: index 0 and index numGroups.
                var surviving = initialPackets
                    .Where(p => !(p.Kind == KindVideoData && (p.Index == 0 || p.Index == numGroups)))
                    .ToList();
                Check(ReassembleLikeAndroid(surviving, out _) == null, "2 missing in group 0 should not recover before resend");

                // Switch adaptive FEC group size before resending.
                harness.Session.SetFecGroupSize(to);

                // Send a new frame after switching and verify it uses the new group size.
                byte[] newPayload = MakePattern(ShardPayloadBytes * 2 + 111, seed: to * 1000 + from);
                var newPackets = await harness.SendAndCapturePrimaryAsync(newPayload);
                Check(newPackets.All(p => p.FecGroupSize == to), $"new frame after switch should use to={to}");

                // Now resend one missing shard of the old frame; header must still carry 'from'.
                var resent = await harness.ResendAndCapturePrimaryAsync(oldFrameId, numGroups);
                Check(resent.Kind == KindVideoData && resent.Index == numGroups && resent.FecGroupSize == from,
                    $"resend for old frame expected groupSize={from}, got {resent.FecGroupSize} (to={to})");

                surviving.Add(resent);
                var recovered = ReassembleLikeAndroid(surviving, out int fecRec);
                Check(recovered != null && recovered.AsSpan().SequenceEqual(oldPayload) && fecRec == 1,
                    $"recovery failed after resend (from={from}, to={to})");

                if (from == to) sameCount++;
                else switchCount++;
            }
        }
        Check(sameCount == 5 && switchCount == 20, $"unexpected counts: same={sameCount}, switch={switchCount}");

        // 2) Short tail shard resend after group-size switch (tail lengths 1, 37, 1279).
        foreach (int tailLen in new[] { 1, 37, 1279 })
        {
            harness.Session.SetFecGroupSize(8);
            int n = 9; // numGroups = 2; group 0 has shards 0, 2, 4, 6, 8 (8 is the short tail).
            byte[] payload = MakePattern((n - 1) * ShardPayloadBytes + tailLen, seed: 7000 + tailLen);
            var packets = await harness.SendAndCapturePrimaryAsync(payload);
            uint frameId = harness.Session.LastVideoFrameId;

            var surviving = packets
                .Where(p => !(p.Kind == KindVideoData && (p.Index == 0 || p.Index == n - 1)))
                .ToList();
            harness.Session.SetFecGroupSize(4);
            var resentTail = await harness.ResendAndCapturePrimaryAsync(frameId, n - 1);
            Check(resentTail.FecGroupSize == 8 && resentTail.Plain.Length - VideoHeaderBytes == tailLen,
                $"short tail resend mismatch (tailLen={tailLen})");
            surviving.Add(resentTail);
            var recovered = ReassembleLikeAndroid(surviving, out int fecRec);
            Check(recovered != null && recovered.AsSpan().SequenceEqual(payload) && fecRec == 1,
                $"short tail recovery failed (tailLen={tailLen})");
        }

        // 3) Evicted frame IDs (older than RecentFrameCount = 16) and out-of-range shard indices return false.
        harness.Session.SetFecGroupSize(8);
        byte[] sample = MakePattern(ShardPayloadBytes * 2 + 19, seed: 9001);
        await harness.SendAndCapturePrimaryAsync(sample);
        uint evictedFrameId = harness.Session.LastVideoFrameId;
        Check(!harness.Session.TryResendShard(evictedFrameId, -1), "negative shard index should return false");
        Check(!harness.Session.TryResendShard(evictedFrameId, 3), "out-of-range shard index should return false");
        for (int i = 0; i < 16; i++)
            await harness.SendAndCapturePrimaryAsync(sample);
        Check(!harness.Session.TryResendShard(evictedFrameId, 0), "evicted frame ID should return false");
    }

    private static int ExpectedDataWireBytes(int frameLen, int totalShards)
    {
        int sum = 0;
        for (int i = 0; i < totalShards; i++)
        {
            int len = Math.Min(ShardPayloadBytes, frameLen - i * ShardPayloadBytes);
            sum += HeaderBytes + VideoHeaderBytes + len + TagBytes;
        }
        return sum;
    }

    private static int ExpectedWireBytes(int frameLen, int totalShards, int numGroups) =>
        ExpectedDataWireBytes(frameLen, totalShards) +
        numGroups * (HeaderBytes + VideoHeaderBytes + ShardPayloadBytes + TagBytes);

    private static byte[] MakePattern(int length, int seed)
    {
        byte[] buf = new byte[length];
        var rng = new Random(seed);
        rng.NextBytes(buf);
        return buf;
    }

    private static List<T> DeterministicShuffle<T>(IReadOnlyList<T> source, int seed)
    {
        var list = new List<T>(source);
        var rng = new Random(seed);
        for (int i = list.Count - 1; i > 0; i--)
        {
            int j = rng.Next(i + 1);
            (list[i], list[j]) = (list[j], list[i]);
        }
        return list;
    }

    private static void Check(bool ok, string reason)
    {
        if (!ok) throw new Exception(reason);
    }

    private static async Task CheckProbeEndAndFecSplitDistribution()
    {
        // Issue #51: PROBE_END payload carries per-step sent counts and aborted bitmask.
        uint[] counts = [208, 416, 833, 1250, 1666, 2083, 3125, 4166, 6250];
        ushort abortedMask = 1 << 8;
        byte[] encoded = NetworkProbe.EncodeEndOk(counts, abortedMask);
        Check(encoded.Length == 4 + counts.Length * 4, $"unexpected ProbeEnd length {encoded.Length}");
        Check(encoded[0] == NetworkProbe.StatusOk && encoded[1] == counts.Length, "ProbeEnd header mismatch");
        Check(BinaryPrimitives.ReadUInt16BigEndian(encoded.AsSpan(2, 2)) == abortedMask, "ProbeEnd abortedMask mismatch");
        for (int i = 0; i < counts.Length; i++)
        {
            uint decoded = BinaryPrimitives.ReadUInt32BigEndian(encoded.AsSpan(4 + i * 4, 4));
            Check(decoded == counts[i], $"ProbeEnd sentCount[{i}] mismatch: {decoded} != {counts[i]}");
        }

        // Issue #51: FEC split distributes probe packets (secondary=data, primary=parity) instead of duplicating.
        using (var splitHarness = new LoopbackHarness(fecSplit: true, dualPath: true))
        {
            splitHarness.Session.SetFecGroupSize(8);
            var (primaryCount, secondaryCount) = await splitHarness.SendProbeAndCountAsync(step: 0, count: 18);
            Check(primaryCount == 2 && secondaryCount == 16,
                $"FEC split probe expected 2 primary + 16 secondary, got {primaryCount} + {secondaryCount}");
        }

        // Dual UDP (non-split) still duplicates probe packets on both paths.
        using (var dualHarness = new LoopbackHarness(fecSplit: false, dualPath: true))
        {
            dualHarness.Session.SetFecGroupSize(8);
            var (primaryCount, secondaryCount) = await dualHarness.SendProbeAndCountAsync(step: 0, count: 18);
            Check(primaryCount == 18 && secondaryCount == 18,
                $"Dual UDP probe expected 18 primary + 18 secondary, got {primaryCount} + {secondaryCount}");
        }
    }

    private sealed class LoopbackHarness : IDisposable
    {
        private readonly UdpClient senderSocket;
        private readonly UdpClient primarySink;
        private readonly UdpClient? secondarySink;
        private readonly byte[] sessionId;
        private readonly AesGcm aes;
        public UdpMediaSession Session { get; }

        public LoopbackHarness(bool fecSplit, bool dualPath)
        {
            senderSocket = new UdpClient(0);
            primarySink = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0));
            primarySink.Client.ReceiveBufferSize = 2 * 1024 * 1024;
            if (dualPath)
            {
                secondarySink = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0));
                secondarySink.Client.ReceiveBufferSize = 2 * 1024 * 1024;
            }
            sessionId = RandomNumberGenerator.GetBytes(8);
            byte[] key = RandomNumberGenerator.GetBytes(32);
            aes = new AesGcm(key, TagBytes);

            var hotspot = fecSplit ? new HotspotNetwork("test", "192.168.137.1", "192.168.137.0/24", "192.168.137.255") : null;
            var tuning = new ServiceSettings { UdpPaceThresholdShards = 512 };
            const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
            var type = typeof(UdpMediaSession);
            Session = (UdpMediaSession)type.GetConstructors(flags).Single().Invoke(
                [senderSocket, 0, sessionId, key, IPAddress.Loopback, hotspot, (Action<string>)(_ => { }), tuning, fecSplit]);

            var peerPathType = type.GetNestedType("PeerPath", BindingFlags.NonPublic)!;
            long now = Environment.TickCount64;
            object primaryPeer = Activator.CreateInstance(peerPathType, (IPEndPoint)primarySink.Client.LocalEndPoint!, now)!;
            type.GetField("primaryPath", flags)!.SetValue(Session, primaryPeer);
            if (secondarySink != null)
            {
                object secondaryPeer = Activator.CreateInstance(peerPathType, (IPEndPoint)secondarySink.Client.LocalEndPoint!, now)!;
                type.GetField("secondaryPath", flags)!.SetValue(Session, secondaryPeer);
            }
        }

        public async Task<List<CapturedPacket>> SendAndCapturePrimaryAsync(byte[] payload)
        {
            var (primary, _) = await SendAndCaptureBothAsync(payload);
            return primary;
        }

        public async Task<CapturedPacket> ResendAndCapturePrimaryAsync(uint frameId, int shardIndex)
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            var recv = ReceiveExactAsync(primarySink, 1, cts.Token);
            bool ok = Session.TryResendShard(frameId, shardIndex);
            Check(ok, $"TryResendShard({frameId}, {shardIndex}) returned false");
            return (await recv)[0];
        }

        public async Task<(List<CapturedPacket> Primary, List<CapturedPacket> Secondary)> SendAndCaptureBothAsync(byte[] payload)
        {
            int n = (payload.Length + ShardPayloadBytes - 1) / ShardPayloadBytes;
            int g = (n + Session.FecGroupSize - 1) / Session.FecGroupSize;
            int expectPrimary = secondarySink == null ? n + g : (Session.FecSplit ? g : n + g);
            int expectSecondary = secondarySink == null ? 0 : (Session.FecSplit ? n : n + g);

            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            var recvPrimary = ReceiveExactAsync(primarySink, expectPrimary, cts.Token);
            var recvSecondary = secondarySink != null
                ? ReceiveExactAsync(secondarySink, expectSecondary, cts.Token)
                : Task.FromResult(new List<CapturedPacket>());

            bool ok = await Session.TrySendVideoFrameAsync(payload, () => ValueTask.FromResult(false), cts.Token);
            Check(ok, "TrySendVideoFrameAsync returned false");

            return (await recvPrimary, await recvSecondary);
        }

        public async Task CheckProbeSizes()
        {
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            Check(!Session.TrySendProbePacket(0, 0, 1296), "oversize probe");
            foreach (int bytes in new[] { 1200, 1295, 200 })
            {
                Check(Session.TrySendProbePacket(2, 42, bytes), "probe send");
                var packet = (await ReceiveExactAsync(primarySink, 1, cts.Token)).Single();
                Check(packet.WireBytes == bytes + 32 && packet.Kind == 6 && packet.Plain[1] == 2 &&
                    BinaryPrimitives.ReadUInt32BigEndian(packet.Plain.AsSpan(2)) == 42, "probe format");
            }
        }

        public async Task<(int PrimaryCount, int SecondaryCount)> SendProbeAndCountAsync(int step, int count)
        {
            for (int i = 0; i < count; i++)
                Check(Session.TrySendProbePacket(step, (uint)i), $"TrySendProbePacket({step}, {i}) returned false");
            int primary = await DrainCountAsync(primarySink);
            int secondary = secondarySink != null ? await DrainCountAsync(secondarySink) : 0;
            return (primary, secondary);
        }

        private static async Task<int> DrainCountAsync(UdpClient sink)
        {
            int count = 0;
            while (true)
            {
                using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(150));
                try
                {
                    await sink.ReceiveAsync(cts.Token);
                    count++;
                }
                catch (OperationCanceledException) { return count; }
            }
        }

        private async Task<List<CapturedPacket>> ReceiveExactAsync(UdpClient sink, int count, CancellationToken token)
        {
            var list = new List<CapturedPacket>(count);
            byte[] nonce = new byte[12];
            for (int i = 0; i < count; i++)
            {
                var res = await sink.ReceiveAsync(token);
                byte[] buf = res.Buffer;
                Check(buf.Length >= HeaderBytes + VideoHeaderBytes + TagBytes, "packet too short");
                Check(buf.AsSpan(0, 8).SequenceEqual(sessionId), "sessionId mismatch");
                sessionId.AsSpan(0, 4).CopyTo(nonce);
                buf.AsSpan(8, 8).CopyTo(nonce.AsSpan(4));
                int plainLen = buf.Length - HeaderBytes - TagBytes;
                byte[] plain = new byte[plainLen];
                aes.Decrypt(nonce, buf.AsSpan(HeaderBytes, plainLen), buf.AsSpan(HeaderBytes + plainLen, TagBytes),
                    plain, buf.AsSpan(0, HeaderBytes));
                byte kind = plain[0];
                int index = BinaryPrimitives.ReadUInt16BigEndian(plain.AsSpan(5, 2));
                int totalShards = BinaryPrimitives.ReadUInt16BigEndian(plain.AsSpan(7, 2));
                int fecGroupSize = BinaryPrimitives.ReadUInt16BigEndian(plain.AsSpan(9, 2));
                int frameTotalLen = (int)BinaryPrimitives.ReadUInt32BigEndian(plain.AsSpan(11, 4));
                list.Add(new CapturedPacket(kind, index, totalShards, fecGroupSize, frameTotalLen, plain, buf.Length));
            }
            return list;
        }

        public void Dispose()
        {
            Session.Dispose();
            primarySink.Dispose();
            secondarySink?.Dispose();
            aes.Dispose();
        }
    }
}
