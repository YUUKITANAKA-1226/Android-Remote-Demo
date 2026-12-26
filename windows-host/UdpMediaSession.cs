using System.Buffers;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;

namespace PocketFit.Hosting;

internal sealed class UdpMediaSession : IDisposable
{
    public const int Port = 47992;
    public const int ShardPayloadBytes = 1280;
    public const int DefaultFecGroupSize = 8;
    public const int MinFecGroupSize = 4;
    public const int MaxFecGroupSize = 16;
    private const int HeaderBytes = 16; // 8B sessionId + 8B nonceCounter
    private const int TagBytes = 16;
    private const byte KindHello = 1;
    private const byte KindAudio = 2;
    private const byte KindVideoData = 3;
    private const byte KindVideoFec = 4;
    private const byte KindInput = 5;
    private const byte KindProbe = 6;
    internal UdpLab Lab { get; }
    private int socketErrors;
    private long spreadUnits;
    private long spreadPackets;
    private long spreadTicks;
    public const int ProbePacketBytes = 1200;

    private const ulong PrimaryClientFlag = 0x8000_0000_0000_0000UL;
    private const ulong SecondaryClientFlag = 0xC000_0000_0000_0000UL;
    private const ulong ClientFlagMask = 0xC000_0000_0000_0000UL;
    private const long PathTimeoutMs = 6_000;

    private readonly UdpClient udp;
    private readonly AesGcm aes;
    private readonly byte[] sessionId;
    private readonly IPAddress expectedPeerAddress;
    private readonly HotspotNetwork? altHotspot;
    private readonly Action<string> log;
    private readonly int burstPackets;
    private readonly long paceTicks;
    private readonly long perPacketPaceTicks;
    private readonly bool perPacketPacing;
    private readonly int paceThresholdShards;
    // Loss simulator (test hook): drop this % of outgoing UDP media packets.
    private readonly int dropPercent;
    private long droppedPackets;
    // Bandwidth limiter (test hook, step 6): cap the UDP media send rate so
    // the adaptive tier can be exercised under a narrow pipe. Unlike the
    // loss simulator this WAITS instead of dropping, so the send queue backs
    // up and the tier sees real send-blocking congestion. 0 = no limit.
    private volatile int requestedLimitKbps;
    private int bandwidthLimitKbps;
    private long bandwidthLimitBytesPerSec;
    private double bucketCapacityBytes;
    private double bucketTokens;
    private long bucketLastRefillTicks;
    private long limitedBytesSent;
    private long throttledWaitMs;
    private readonly object sendGate = new();
    private readonly byte[] encryptPlain = new byte[15 + ShardPayloadBytes];
    private readonly byte[] encryptPacket = new byte[HeaderBytes + 15 + ShardPayloadBytes + TagBytes];
    private readonly byte[] nonceBuffer = new byte[12];
    private sealed record PeerPath(IPEndPoint Endpoint, long LastSeenMs)
    {
        public bool IsFresh(long now) => now - LastSeenMs <= PathTimeoutMs;
    }

    private volatile PeerPath? primaryPath;
    private volatile PeerPath? secondaryPath;
    private bool primaryTimeoutLogged;
    private bool secondaryTimeoutLogged;
    private ulong sendCounter;
    private ulong maxPrimaryClientCounter;
    private ulong maxSecondaryClientCounter;
    private uint videoFrameId;
    // Read by the single video writer immediately after a successful send.
    internal uint LastVideoFrameId => videoFrameId;
    internal int LastVideoDataShards { get; private set; }
    internal int LastVideoParityShards { get; private set; }
    internal int LastVideoPrimaryBytes { get; private set; }
    internal int LastVideoSecondaryBytes { get; private set; }
    internal string LastVideoPathMode { get; private set; } = "single";
    private int lastSendFirstBytes;
    private int lastSendSecondBytes;
    private uint audioSeq;
    private int disposed;
    private int fecGroupSize = DefaultFecGroupSize;

    public int FecGroupSize => Volatile.Read(ref fecGroupSize);

    public void SetFecGroupSize(int groupSize)
    {
        Volatile.Write(ref fecGroupSize, Math.Clamp(groupSize, MinFecGroupSize, MaxFecGroupSize));
    }

    // Ring buffer of recently sent frames for selective retransmission.
    // Each entry holds a copy of the frame so a single shard can be resent.
    private const int RecentFrameCount = 16;
    private readonly (uint FrameId, byte[] Data, int TotalShards, int GroupSize)[] recentFrames = new (uint, byte[], int, int)[RecentFrameCount];
    private int recentFrameIndex;

    // Called on the UDP receive thread for decrypted input packets (kind, payload).
    // Only Pointer mode 0/1 is sent over UDP; gamepad/keyboard stay on TCP.
    public Action<byte, byte[]>? OnUdpInput { get; set; }

    public int LocalPort { get; }
    public string SessionIdHex { get; }
    public string KeyBase64 { get; }
    public string? AltHostIp => altHotspot?.LocalIp;
    public bool FecSplit { get; }
    public bool IsClientReady => primaryPath != null || secondaryPath != null;

    private UdpMediaSession(UdpClient udp, int localPort, byte[] sessionId, byte[] key,
        IPAddress expectedPeerAddress, HotspotNetwork? altHotspot, Action<string> log, ServiceSettings tuning, bool fecSplit)
    {
        this.udp = udp;
        LocalPort = localPort;
        this.sessionId = sessionId;
        SessionIdHex = Convert.ToHexString(sessionId).ToLowerInvariant();
        // Use URL-safe Base64 (no '+' or '/') so '+' feature delimiter in READY line can never split the key.
        KeyBase64 = Convert.ToBase64String(key).Replace('+', '-').Replace('/', '_').TrimEnd('=');
        this.expectedPeerAddress = expectedPeerAddress;
        this.altHotspot = altHotspot;
        FecSplit = fecSplit && altHotspot != null;
        this.log = log;
        Lab = UdpExperiment.Select(expectedPeerAddress,
            name => File.Exists(Path.Combine(AppContext.BaseDirectory, name)));
        log($"UDP lab={Lab}, max video UDP payload={HeaderBytes + 15 + ShardPayloadBytes + TagBytes} B");
        burstPackets = ServiceSettings.UdpBurstPacketsRange.Clamp(tuning.UdpBurstPackets);
        int paceUs = ServiceSettings.UdpPaceUsRange.Clamp(tuning.UdpPaceUs);
        paceTicks = Stopwatch.Frequency * paceUs / 1_000_000L;
        perPacketPacing = tuning.UdpPerPacketPacing == true;
        // Same average send rate as burst pacing, spread evenly: one packet per
        // paceTicks / burstPackets instead of burstPackets at once then a gap.
        perPacketPaceTicks = burstPackets > 0 ? paceTicks / burstPackets : paceTicks;
        paceThresholdShards = ServiceSettings.UdpPaceThresholdShardsRange.Clamp(tuning.UdpPaceThresholdShards);
        dropPercent = ServiceSettings.UdpDropPercentRange.Clamp(tuning.UdpDropPercent);
        if (dropPercent > 0) log($"UDP ロス再現：送信パケットの {dropPercent}% を落とします");
        SetBandwidthLimit(tuning.UdpBandwidthLimitKbps);
        aes = new AesGcm(key, TagBytes);
        udp.Client.SendBufferSize = 1024 * 1024;
        udp.Client.ReceiveBufferSize = 256 * 1024;
    }

    public static UdpMediaSession? TryCreate(IPAddress expectedPeerAddress, Action<string> log, HotspotNetwork? altHotspot, ServiceSettings tuning, bool fecSplit = false)
    {
        // インターネットモード（設計書 4.1）：Tailscale 経由の UDP 配信も受け付ける。
        if (IPAddress.IsLoopback(expectedPeerAddress) || !HostNetwork.IsLocalOrTailscale(expectedPeerAddress)) return null;
        if (altHotspot != null && IsInSubnet(expectedPeerAddress, altHotspot.SubnetCidr))
            altHotspot = null;

        UdpClient? udp = null;
        try
        {
            udp = new UdpClient(new IPEndPoint(IPAddress.Any, Port));
            byte[] sid = RandomNumberGenerator.GetBytes(8);
            byte[] key = RandomNumberGenerator.GetBytes(32);
            return new UdpMediaSession(udp, Port, sid, key, expectedPeerAddress, altHotspot, log, tuning, fecSplit);
        }
        catch (SocketException ex)
        {
            udp?.Dispose();
            log($"UDP media port {Port} unavailable ({ex.Message}); using TCP fallback.");
            return null;
        }
    }

    internal static bool IsInSubnet(IPAddress address, string subnetCidr)
    {
        if (address.AddressFamily != AddressFamily.InterNetwork) return false;
        int slash = subnetCidr.IndexOf('/');
        if (slash <= 0 || !IPAddress.TryParse(subnetCidr[..slash], out var network) ||
            network.AddressFamily != AddressFamily.InterNetwork ||
            !int.TryParse(subnetCidr[(slash + 1)..], out int prefix) || prefix < 1 || prefix > 32)
            return false;

        byte[] a = address.GetAddressBytes();
        byte[] n = network.GetAddressBytes();
        uint addrVal = ((uint)a[0] << 24) | ((uint)a[1] << 16) | ((uint)a[2] << 8) | a[3];
        uint netVal = ((uint)n[0] << 24) | ((uint)n[1] << 16) | ((uint)n[2] << 8) | n[3];
        uint mask = prefix == 32 ? uint.MaxValue : ~(uint.MaxValue >> prefix);
        return (addrVal & mask) == (netVal & mask);
    }

    public string FormatReadyToken() => $"udp={LocalPort}:{SessionIdHex}:{KeyBase64}";

    public async Task ListenForPeerAsync(CancellationToken stop)
    {
        var decryptBuf = new byte[64];
        var recvNonce = new byte[12];
        try
        {
            while (!stop.IsCancellationRequested)
            {
                var result = await udp.ReceiveAsync(stop);
                var remote = result.RemoteEndPoint;
                if (!HostNetwork.IsLocalOrTailscale(remote.Address)) continue;
                bool isPrimary = remote.Address.Equals(expectedPeerAddress);
                bool isSecondary = !isPrimary && altHotspot != null && IsInSubnet(remote.Address, altHotspot.SubnetCidr);
                if (!isPrimary && !isSecondary) continue;

                var buf = result.Buffer;
                if (buf.Length < HeaderBytes + 1 + TagBytes || buf.Length > HeaderBytes + decryptBuf.Length + TagBytes) continue;
                if (!buf.AsSpan(0, 8).SequenceEqual(sessionId)) continue;

                ulong counter = BinaryPrimitives.ReadUInt64BigEndian(buf.AsSpan(8, 8));
                ulong flags = counter & ClientFlagMask;
                // Primary client counters use 0x8000...; secondary hotspot client counters use 0xC000...
                if (isPrimary)
                {
                    if (flags != PrimaryClientFlag || counter <= maxPrimaryClientCounter) continue;
                }
                else
                {
                    if (flags != SecondaryClientFlag || counter <= maxSecondaryClientCounter) continue;
                }

                sessionId.AsSpan(0, 4).CopyTo(recvNonce);
                BinaryPrimitives.WriteUInt64BigEndian(recvNonce.AsSpan(4, 8), counter);
                int cipherLen = buf.Length - HeaderBytes - TagBytes;
                try
                {
                    aes.Decrypt(recvNonce, buf.AsSpan(HeaderBytes, cipherLen), buf.AsSpan(HeaderBytes + cipherLen, TagBytes),
                        decryptBuf.AsSpan(0, cipherLen), buf.AsSpan(0, HeaderBytes));
                }
                catch (CryptographicException)
                {
                    continue;
                }

                if (cipherLen >= 1 && decryptBuf[0] == KindHello)
                {
                    long now = Environment.TickCount64;
                    var path = new PeerPath(remote, now);
                    if (isPrimary)
                    {
                        maxPrimaryClientCounter = counter;
                        var previous = primaryPath;
                        primaryPath = path;
                        if (previous == null || (FecSplit && !previous.IsFresh(now)))
                            log($"UDP media active to {remote} (AES-256-GCM + XOR FEC)");
                    }
                    else
                    {
                        maxSecondaryClientCounter = counter;
                        var previous = secondaryPath;
                        secondaryPath = path;
                        if (previous == null || !previous.IsFresh(now))
                            log($"UDP media {(FecSplit ? "FEC split" : "dual-path")} hotspot active: {remote}");
                    }
                }
                else if (cipherLen >= 2 && decryptBuf[0] == KindInput)
                {
                    // UDP input: payload is a Wire-framed input message (kind + data).
                    // The callback runs on this receive thread; it must be thread-safe.
                    var callback = OnUdpInput;
                    if (callback != null)
                    {
                        byte inputKind = decryptBuf[1];
                        var payload = decryptBuf.AsSpan(2, cipherLen - 2).ToArray();
                        try { callback(inputKind, payload); }
                        catch (Exception ex) { log($"UDP 入力の処理に失敗しました: {ex.Message}"); }
                    }
                }
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (ObjectDisposedException) { }
        catch (SocketException) { }
    }

    public bool TrySendAudioPacket(ReadOnlySpan<byte> audio)
    {
        var (primary, secondary) = GetEndpoints();
        if ((primary == null && secondary == null) || Volatile.Read(ref disposed) != 0
            || audio.Length == 0 || audio.Length > ShardPayloadBytes)
            return false;

        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            uint seq = ++audioSeq;
            encryptPlain[0] = KindAudio;
            BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), seq);
            audio.CopyTo(encryptPlain.AsSpan(5));
            return SendEncryptedLocked(primary, secondary, 5 + audio.Length);
        }
    }

    // Pre-flight probe packet: kind(1) + step(1) + seq(4), padded to video-like size.
    // In FEC split mode, distribute packets across secondary (data) and primary (parity)
    // in the same ratio as live video so probe load matches real streaming instead of UDPx2.
    public bool TrySendProbePacket(int step, uint seq) => TrySendProbePacket(step, seq, ProbePacketBytes);

    internal bool TrySendProbePacket(int step, uint seq, int bytes)
    {
        if (bytes is < 200 or > UdpExperiment.LargePlainBytes) return false;
        var (primary, secondary) = GetEndpoints();
        if ((primary == null && secondary == null) || Volatile.Read(ref disposed) != 0)
            return false;
        bool split = FecSplit && primary != null && secondary != null;
        int cycle = FecGroupSize + 1;
        bool paritySlot = split && cycle > 1 && (seq % (uint)cycle == (uint)FecGroupSize);
        var (first, second) = split && !paritySlot ? (secondary, primary) : (primary, secondary);

        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            encryptPlain[0] = KindProbe;
            encryptPlain[1] = (byte)step;
            BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(2, 4), seq);
            Array.Clear(encryptPlain, 6, bytes - 6);
            return SendEncryptedLocked(first, second, bytes, fallbackOnly: split, allowDrop: false, allowThrottle: false);
        }
    }

    // The session's media writer sends one video unit at a time. Audio can use sendGate between bursts.
    public async ValueTask<bool> TrySendVideoFrameAsync(ReadOnlyMemory<byte> frame, Func<ValueTask<bool>> writePriority,
        CancellationToken token)
    {
        var (primary, secondary) = GetEndpoints();
        if ((primary == null && secondary == null) || Volatile.Read(ref disposed) != 0 || frame.Length == 0) return false;
        bool split = FecSplit && primary != null && secondary != null;
        // In split mode, prefer the hotspot for data and the router for parity.
        var (dataFirst, dataSecond) = split ? (secondary, primary) : (primary, secondary);
        int totalShards = (frame.Length + ShardPayloadBytes - 1) / ShardPayloadBytes;
        if (totalShards > ushort.MaxValue) return false;

        // Shard s belongs to group (s % numGroups) so a burst loss can leave only one missing shard per group.
        // Capture the group size once per frame so the header, grouping, and any later resend cannot disagree.
        int fecGroupSize = FecGroupSize;
        uint frameId;
        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            frameId = ++videoFrameId;
            // Keep a copy for selective retransmission (the caller's buffer may be reused).
            recentFrames[recentFrameIndex] = (frameId, frame.ToArray(), totalShards, fecGroupSize);
            recentFrameIndex = (recentFrameIndex + 1) % RecentFrameCount;
        }
        int numGroups = (totalShards + fecGroupSize - 1) / fecGroupSize;
        int totalPackets = totalShards + numGroups;
        int fecTotalBytes = numGroups * ShardPayloadBytes;
        byte[] fec = ArrayPool<byte>.Shared.Rent(fecTotalBytes);
        Array.Clear(fec, 0, fecTotalBytes);
        bool useBursts = totalShards > paceThresholdShards;
        int burstSize = useBursts ? (perPacketPacing ? 1 : burstPackets) : totalPackets;
        long gapTicks = perPacketPacing ? perPacketPaceTicks : paceTicks;
        long spreadStart = 0;
        long stride = Lab == UdpLab.Spread && secondary == null
            ? UdpExperiment.SpreadTicks(totalPackets) : 0;
        if (stride > 0)
        {
            burstSize = 1;
            spreadStart = Stopwatch.GetTimestamp();
        }
        int primaryWireBytes = 0;
        int secondaryWireBytes = 0;
        string pathMode = split ? "split" : (primary != null && secondary != null ? "dual" : "single");
        try
        {
            for (int start = 0; start < totalPackets; start += burstSize)
            {
                token.ThrowIfCancellationRequested();
                int end = Math.Min(totalPackets, start + burstSize);
                lock (sendGate)
                {
                    if (Volatile.Read(ref disposed) != 0) return false;
                    BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), frameId);
                    BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(7, 2), (ushort)totalShards);
                    BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(9, 2), (ushort)fecGroupSize);
                    BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(11, 4), (uint)frame.Length);
                    for (int packet = start; packet < end; packet++)
                    {
                        if (packet < totalShards)
                        {
                            int offset = packet * ShardPayloadBytes;
                            int len = Math.Min(ShardPayloadBytes, frame.Length - offset);
                            var slice = frame.Span.Slice(offset, len);
                            encryptPlain[0] = KindVideoData;
                            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)packet);
                            slice.CopyTo(encryptPlain.AsSpan(15));
                            if (!SendEncryptedLocked(dataFirst, dataSecond, 15 + len, fallbackOnly: split)) return false;
                            primaryWireBytes += split ? lastSendSecondBytes : lastSendFirstBytes;
                            secondaryWireBytes += split ? lastSendFirstBytes : lastSendSecondBytes;
                            int groupOffset = (packet % numGroups) * ShardPayloadBytes;
                            for (int i = 0; i < len; i++) fec[groupOffset + i] ^= slice[i];
                        }
                        else
                        {
                            // Continue the interleaved group cycle past the last data shard so a burst
                            // loss straddling data tail and parity head hits distinct groups.
                            int group = packet % numGroups;
                            encryptPlain[0] = KindVideoFec;
                            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)group);
                            fec.AsSpan(group * ShardPayloadBytes, ShardPayloadBytes).CopyTo(encryptPlain.AsSpan(15));
                            if (!SendEncryptedLocked(primary, secondary, 15 + ShardPayloadBytes, fallbackOnly: split)) return false;
                            primaryWireBytes += lastSendFirstBytes;
                            secondaryWireBytes += lastSendSecondBytes;
                        }
                    }
                }

                if (stride > 0 && end < totalPackets)
                {
                    if (end % 4 == 0) await writePriority();
                    long due = spreadStart + stride * end;
                    while (Stopwatch.GetTimestamp() < due) Thread.SpinWait(16);
                }
                else if (useBursts && end - start == burstSize && end < totalPackets)
                {
                    long resumeAt = Stopwatch.GetTimestamp() + gapTicks;
                    // In per-packet mode, only let audio through at the old burst
                    // boundary to avoid calling writePriority after every packet.
                    if (!perPacketPacing || end % burstPackets == 0) await writePriority();
                    while (gapTicks > 0 && Stopwatch.GetTimestamp() < resumeAt) Thread.SpinWait(16);
                }
            }
            if (stride > 0)
            {
                Interlocked.Add(ref spreadTicks, Stopwatch.GetTimestamp() - spreadStart);
                Interlocked.Add(ref spreadPackets, totalPackets);
                Interlocked.Increment(ref spreadUnits);
            }
            LastVideoDataShards = totalShards;
            LastVideoParityShards = numGroups;
            LastVideoPrimaryBytes = primaryWireBytes;
            LastVideoSecondaryBytes = secondaryWireBytes;
            LastVideoPathMode = pathMode;
            return true;
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(fec);
        }
    }

    // Resend a single data shard from the recent-frame buffer. Returns false when
    // the frame is no longer buffered or the shard index is out of range.
    public bool TryResendShard(uint frameId, int shardIndex)
    {
        var (primary, secondary) = GetEndpoints();
        if ((primary == null && secondary == null) || Volatile.Read(ref disposed) != 0) return false;
        byte[]? data = null;
        int totalShards = 0;
        int originalGroupSize = 0;
        lock (sendGate)
        {
            foreach (var entry in recentFrames)
            {
                if (entry.FrameId == frameId && entry.Data != null)
                {
                    data = entry.Data;
                    totalShards = entry.TotalShards;
                    originalGroupSize = entry.GroupSize;
                    break;
                }
            }
        }
        if (data == null || shardIndex < 0 || shardIndex >= totalShards) return false;
        bool split = FecSplit && primary != null && secondary != null;
        var (dataFirst, dataSecond) = split ? (secondary, primary) : (primary, secondary);
        int offset = shardIndex * ShardPayloadBytes;
        int len = Math.Min(ShardPayloadBytes, data.Length - offset);
        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), frameId);
            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(7, 2), (ushort)totalShards);
            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(9, 2), (ushort)originalGroupSize);
            BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(11, 4), (uint)data.Length);
            encryptPlain[0] = KindVideoData;
            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)shardIndex);
            data.AsSpan(offset, len).CopyTo(encryptPlain.AsSpan(15));
            return SendEncryptedLocked(dataFirst, dataSecond, 15 + len, fallbackOnly: split);
        }
    }

    private (IPEndPoint? Primary, IPEndPoint? Secondary) GetEndpoints()
    {
        long now = Environment.TickCount64;
        var primary = primaryPath;
        var secondary = secondaryPath;
        bool primaryFresh = primary != null && (!FecSplit || primary.IsFresh(now));
        bool secondaryFresh = secondary?.IsFresh(now) == true;
        if (FecSplit && primary != null && !primaryFresh && !primaryTimeoutLogged)
        {
            primaryTimeoutLogged = true;
            log("UDP media primary path timed out; continuing on secondary.");
        }
        else if (primaryFresh)
        {
            primaryTimeoutLogged = false;
        }
        if (secondary != null && !secondaryFresh && !secondaryTimeoutLogged)
        {
            secondaryTimeoutLogged = true;
            log("UDP media secondary hotspot path timed out; continuing on primary.");
        }
        else if (secondaryFresh)
        {
            secondaryTimeoutLogged = false;
        }
        return (primaryFresh ? primary!.Endpoint : null,
                secondaryFresh ? secondary!.Endpoint : null);
    }

    // The settings reader never touches the bucket or blocks the sender.
    internal void SetBandwidthLimit(int? kbps)
    {
        if (kbps.HasValue) requestedLimitKbps = ServiceSettings.UdpBandwidthLimitKbpsRange.Clamp(kbps);
    }

    private void ApplyBandwidthLimitLocked(int limit)
    {
        bandwidthLimitKbps = limit;
        if (bandwidthLimitKbps > 0)
        {
            bandwidthLimitBytesPerSec = (long)bandwidthLimitKbps * 125L;
            // Burst allowance: 250 ms of tokens, floored at 32 KB so a single
            // frame is not split by the limiter, capped at 512 KB so a
            // session start cannot burst far past the limit.
            bucketCapacityBytes = Math.Min(512.0 * 1024, Math.Max(32.0 * 1024, bandwidthLimitBytesPerSec / 4.0));
            bucketTokens = bucketCapacityBytes;
            bucketLastRefillTicks = Stopwatch.GetTimestamp();
            log($"UDP 帯域制限：送信を {bandwidthLimitKbps} kbps に制限します");
        }
        else
        {
            bandwidthLimitBytesPerSec = 0;
            log("UDP 帯域制限を解除しました");
        }
    }

    // Token-bucket rate limiter for the bandwidth cap. Called under sendGate
    // from SendEncryptedLocked, so at most one thread throttles at a time and
    // no extra locking is needed. Waiting here stalls the frame writer, which
    // backs up the outgoing video channel — that is the send-blocking signal
    // the tier (and ABR) sample every 2 s. The TCP control path is not
    // affected: writePriority runs between bursts, outside this lock.
    private void ThrottleLocked(int wireLen)
    {
        for (;;)
        {
            long now = Stopwatch.GetTimestamp();
            int limit = requestedLimitKbps;
            if (limit != bandwidthLimitKbps)
            {
                ApplyBandwidthLimitLocked(limit);
                continue;
            }
            if (limit == 0 || Volatile.Read(ref disposed) != 0) return;
            double elapsedSec = (now - bucketLastRefillTicks) / (double)Stopwatch.Frequency;
            bucketLastRefillTicks = now;
            bucketTokens = Math.Min(bucketCapacityBytes, bucketTokens + elapsedSec * bandwidthLimitBytesPerSec);
            double need = wireLen - bucketTokens;
            if (need <= 0)
            {
                bucketTokens -= wireLen;
                break;
            }
            int waitMs = (int)Math.Ceiling(need / bandwidthLimitBytesPerSec * 1000);
            Thread.Sleep(Math.Clamp(waitMs, 1, 50));
            throttledWaitMs += (long)Stopwatch.GetElapsedTime(now).TotalMilliseconds;
            // Loop to re-refill with the time that passed during the sleep,
            // so the effective rate stays at the configured limit.
        }
        limitedBytesSent += wireLen;
    }

    private bool SendEncryptedLocked(IPEndPoint? first, IPEndPoint? second, int plainLen, bool fallbackOnly = false, bool allowDrop = true, bool allowThrottle = true)
    {
        lastSendFirstBytes = 0;
        lastSendSecondBytes = 0;
        ulong counter = ++sendCounter & 0x7FFF_FFFF_FFFF_FFFFUL;
        // Loss simulator: pretend the packet was sent, but actually drop it so the
        // client sees a realistic sequence gap. Probe packets opt out (allowDrop:
        // false) so diagnosis still measures the real line.
        if (allowDrop && dropPercent > 0 && Random.Shared.Next(100) < dropPercent)
        {
            Interlocked.Increment(ref droppedPackets);
            return true;
        }
        sessionId.CopyTo(encryptPacket.AsSpan(0, 8));
        BinaryPrimitives.WriteUInt64BigEndian(encryptPacket.AsSpan(8, 8), counter);

        sessionId.AsSpan(0, 4).CopyTo(nonceBuffer);
        BinaryPrimitives.WriteUInt64BigEndian(nonceBuffer.AsSpan(4, 8), counter);

        var aad = encryptPacket.AsSpan(0, HeaderBytes);
        var plain = encryptPlain.AsSpan(0, plainLen);
        var cipher = encryptPacket.AsSpan(HeaderBytes, plainLen);
        var tag = encryptPacket.AsSpan(HeaderBytes + plainLen, TagBytes);
        aes.Encrypt(nonceBuffer, plain, cipher, tag, aad);

        int packetLen = HeaderBytes + plainLen + TagBytes;
        // Charge each outgoing copy, including duplicates but not unused fallback paths.
        bool anySent = false;
        if (first != null)
        {
            if (allowThrottle && (requestedLimitKbps != 0 || bandwidthLimitKbps != 0)) ThrottleLocked(packetLen);
            try { udp.Send(encryptPacket, packetLen, first); anySent = true; lastSendFirstBytes = packetLen; }
            catch (SocketException ex) when (Lab != UdpLab.Off)
            {
                if (Interlocked.Increment(ref socketErrors) == 1)
                    log($"UDP lab={Lab} send failed: {ex.SocketErrorCode}, payload={packetLen} B");
            }
            catch (Exception ex) when (ex is SocketException or ObjectDisposedException) { }
        }
        if (second != null && (!fallbackOnly || !anySent))
        {
            if (allowThrottle && (requestedLimitKbps != 0 || bandwidthLimitKbps != 0)) ThrottleLocked(packetLen);
            try { udp.Send(encryptPacket, packetLen, second); anySent = true; lastSendSecondBytes = packetLen; }
            catch (Exception ex) when (ex is SocketException or ObjectDisposedException) { }
        }
        return anySent;
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        if (spreadUnits > 0)
            log($"UDP Spread: units={spreadUnits}, packets={spreadPackets}, avg write={spreadTicks * 1000.0 / Stopwatch.Frequency / spreadUnits:F2} ms");
        if (dropPercent > 0) log($"UDP ロス再現：{droppedPackets} パケットを落としました（{dropPercent}% 設定）");
        if (limitedBytesSent > 0) log($"UDP 帯域制限：{limitedBytesSent} バイト送信、制限待ち合計 {throttledWaitMs} ms（{bandwidthLimitKbps} kbps 設定）");
        lock (sendGate)
        {
            udp.Dispose();
            aes.Dispose();
        }
    }
}
