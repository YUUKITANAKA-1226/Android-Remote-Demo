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
    public const int FecGroupSize = 8;
    private const int HeaderBytes = 16; // 8B sessionId + 8B nonceCounter
    private const int TagBytes = 16;
    private const byte KindHello = 1;
    private const byte KindAudio = 2;
    private const byte KindVideoData = 3;
    private const byte KindVideoFec = 4;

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
    private readonly int paceThresholdShards;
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
    private uint audioSeq;
    private int disposed;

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
        burstPackets = ServiceSettings.UdpBurstPacketsRange.Clamp(tuning.UdpBurstPackets);
        int paceUs = ServiceSettings.UdpPaceUsRange.Clamp(tuning.UdpPaceUs);
        paceTicks = Stopwatch.Frequency * paceUs / 1_000_000L;
        paceThresholdShards = ServiceSettings.UdpPaceThresholdShardsRange.Clamp(tuning.UdpPaceThresholdShards);
        aes = new AesGcm(key, TagBytes);
        udp.Client.SendBufferSize = 1024 * 1024;
        udp.Client.ReceiveBufferSize = 256 * 1024;
    }

    public static UdpMediaSession? TryCreate(IPAddress expectedPeerAddress, Action<string> log, HotspotNetwork? altHotspot, ServiceSettings tuning, bool fecSplit = false)
    {
        if (IPAddress.IsLoopback(expectedPeerAddress) || !HostNetwork.IsLocal(expectedPeerAddress)) return null;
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
                if (!HostNetwork.IsLocal(remote.Address)) continue;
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

        uint frameId;
        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            frameId = ++videoFrameId;
        }
        // Shard s belongs to group (s % numGroups) so a burst loss can leave only one missing shard per group.
        int numGroups = (totalShards + FecGroupSize - 1) / FecGroupSize;
        int totalPackets = totalShards + numGroups;
        int fecTotalBytes = numGroups * ShardPayloadBytes;
        byte[] fec = ArrayPool<byte>.Shared.Rent(fecTotalBytes);
        Array.Clear(fec, 0, fecTotalBytes);
        bool useBursts = totalShards > paceThresholdShards;
        int burstSize = useBursts ? burstPackets : totalPackets;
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
                    BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(9, 2), (ushort)FecGroupSize);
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
                            int groupOffset = (packet % numGroups) * ShardPayloadBytes;
                            for (int i = 0; i < len; i++) fec[groupOffset + i] ^= slice[i];
                        }
                        else
                        {
                            int group = packet - totalShards;
                            encryptPlain[0] = KindVideoFec;
                            BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)group);
                            fec.AsSpan(group * ShardPayloadBytes, ShardPayloadBytes).CopyTo(encryptPlain.AsSpan(15));
                            if (!SendEncryptedLocked(primary, secondary, 15 + ShardPayloadBytes, fallbackOnly: split)) return false;
                        }
                    }
                }

                if (useBursts && end - start == burstSize)
                {
                    long resumeAt = Stopwatch.GetTimestamp() + paceTicks;
                    await writePriority();
                    while (paceTicks > 0 && Stopwatch.GetTimestamp() < resumeAt) Thread.SpinWait(16);
                }
            }
            return true;
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(fec);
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

    private bool SendEncryptedLocked(IPEndPoint? first, IPEndPoint? second, int plainLen, bool fallbackOnly = false)
    {
        ulong counter = ++sendCounter & 0x7FFF_FFFF_FFFF_FFFFUL;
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
        bool anySent = false;
        if (first != null)
        {
            try { udp.Send(encryptPacket, packetLen, first); anySent = true; }
            catch (Exception ex) when (ex is SocketException or ObjectDisposedException) { }
        }
        if (second != null && (!fallbackOnly || !anySent))
        {
            try { udp.Send(encryptPacket, packetLen, second); anySent = true; }
            catch (Exception ex) when (ex is SocketException or ObjectDisposedException) { }
        }
        return anySent;
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        lock (sendGate)
        {
            udp.Dispose();
            aes.Dispose();
        }
    }
}
