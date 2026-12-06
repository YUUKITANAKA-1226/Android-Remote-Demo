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

    private readonly UdpClient udp;
    private readonly AesGcm aes;
    private readonly byte[] sessionId;
    private readonly IPAddress expectedPeerAddress;
    private readonly Action<string> log;
    private readonly object sendGate = new();
    private readonly byte[] encryptPlain = new byte[15 + ShardPayloadBytes];
    private readonly byte[] encryptPacket = new byte[HeaderBytes + 15 + ShardPayloadBytes + TagBytes];
    private byte[] fecScratch = new byte[ShardPayloadBytes * 8];
    private readonly byte[] nonceBuffer = new byte[12];
    private volatile IPEndPoint? clientEndpoint;
    private ulong sendCounter;
    private ulong maxClientCounter;
    private uint videoFrameId;
    private uint audioSeq;
    private int disposed;

    public int LocalPort { get; }
    public string SessionIdHex { get; }
    public string KeyBase64 { get; }
    public bool IsClientReady => clientEndpoint != null;

    private UdpMediaSession(UdpClient udp, int localPort, byte[] sessionId, byte[] key, IPAddress expectedPeerAddress, Action<string> log)
    {
        this.udp = udp;
        LocalPort = localPort;
        this.sessionId = sessionId;
        SessionIdHex = Convert.ToHexString(sessionId).ToLowerInvariant();
        // Use URL-safe Base64 (no '+' or '/') so '+' feature delimiter in READY line can never split the key.
        KeyBase64 = Convert.ToBase64String(key).Replace('+', '-').Replace('/', '_').TrimEnd('=');
        this.expectedPeerAddress = expectedPeerAddress;
        this.log = log;
        aes = new AesGcm(key, TagBytes);
        udp.Client.SendBufferSize = 1024 * 1024;
        udp.Client.ReceiveBufferSize = 256 * 1024;
    }

    public static UdpMediaSession? TryCreate(IPAddress expectedPeerAddress, Action<string> log)
    {
        if (IPAddress.IsLoopback(expectedPeerAddress) || !HostNetwork.IsLocal(expectedPeerAddress)) return null;
        UdpClient? udp = null;
        try
        {
            udp = new UdpClient(new IPEndPoint(IPAddress.Any, Port));
            byte[] sid = RandomNumberGenerator.GetBytes(8);
            byte[] key = RandomNumberGenerator.GetBytes(32);
            return new UdpMediaSession(udp, Port, sid, key, expectedPeerAddress, log);
        }
        catch (SocketException ex)
        {
            udp?.Dispose();
            log($"UDP media port {Port} unavailable ({ex.Message}); using TCP fallback.");
            return null;
        }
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
                if (!HostNetwork.IsLocal(remote.Address) || !remote.Address.Equals(expectedPeerAddress)) continue;
                var buf = result.Buffer;
                if (buf.Length < HeaderBytes + 1 + TagBytes || buf.Length > HeaderBytes + decryptBuf.Length + TagBytes) continue;
                if (!buf.AsSpan(0, 8).SequenceEqual(sessionId)) continue;

                ulong counter = BinaryPrimitives.ReadUInt64BigEndian(buf.AsSpan(8, 8));
                // Client counters must have MSB set to avoid nonce collision with host counters.
                if ((counter & 0x8000_0000_0000_0000UL) == 0 || counter <= maxClientCounter) continue;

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
                    maxClientCounter = counter;
                    bool first = clientEndpoint == null;
                    clientEndpoint = remote;
                    if (first) log($"UDP media active to {remote} (AES-256-GCM + XOR FEC)");
                }
            }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        catch (ObjectDisposedException) { }
        catch (SocketException) { }
    }

    public bool TrySendAudio(ReadOnlySpan<byte> audioPacket)
    {
        var target = clientEndpoint;
        if (target == null || Volatile.Read(ref disposed) != 0 || audioPacket.Length > ShardPayloadBytes) return false;
        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            uint seq = ++audioSeq;
            encryptPlain[0] = KindAudio;
            BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), seq);
            audioPacket.CopyTo(encryptPlain.AsSpan(5));
            return SendEncryptedLocked(target, 5 + audioPacket.Length);
        }
    }

    public bool TrySendVideoFrame(ReadOnlySpan<byte> frame)
    {
        var target = clientEndpoint;
        if (target == null || Volatile.Read(ref disposed) != 0 || frame.Length == 0) return false;
        int totalShards = (frame.Length + ShardPayloadBytes - 1) / ShardPayloadBytes;
        if (totalShards > ushort.MaxValue) return false;

        lock (sendGate)
        {
            if (Volatile.Read(ref disposed) != 0) return false;
            uint frameId = ++videoFrameId;
            int numGroups = (totalShards + FecGroupSize - 1) / FecGroupSize;
            int fecTotalBytes = numGroups * ShardPayloadBytes;
            if (fecScratch.Length < fecTotalBytes) fecScratch = new byte[fecTotalBytes];
            Array.Clear(fecScratch, 0, fecTotalBytes);

            // Interleaved XOR FEC: shard s belongs to group (s % numGroups), so losing up to `numGroups`
            // consecutive packets in a Wi-Fi burst still leaves at most 1 missing shard per group (100% recoverable).
            bool pace = totalShards > 12;
            int sentInBurst = 0;

            for (int shard = 0; shard < totalShards; shard++)
            {
                int offset = shard * ShardPayloadBytes;
                int len = Math.Min(ShardPayloadBytes, frame.Length - offset);
                var slice = frame.Slice(offset, len);

                encryptPlain[0] = KindVideoData;
                BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), frameId);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)shard);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(7, 2), (ushort)totalShards);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(9, 2), (ushort)FecGroupSize);
                BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(11, 4), (uint)frame.Length);
                slice.CopyTo(encryptPlain.AsSpan(15));
                if (!SendEncryptedLocked(target, 15 + len)) return false;

                int groupOffset = (shard % numGroups) * ShardPayloadBytes;
                for (int i = 0; i < len; i++) fecScratch[groupOffset + i] ^= slice[i];

                if (pace && ++sentInBurst >= 8)
                {
                    sentInBurst = 0;
                    MicroPace(80);
                }
            }

            for (int groupIdx = 0; groupIdx < numGroups; groupIdx++)
            {
                encryptPlain[0] = KindVideoFec;
                BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(1, 4), frameId);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(5, 2), (ushort)groupIdx);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(7, 2), (ushort)totalShards);
                BinaryPrimitives.WriteUInt16BigEndian(encryptPlain.AsSpan(9, 2), (ushort)FecGroupSize);
                BinaryPrimitives.WriteUInt32BigEndian(encryptPlain.AsSpan(11, 4), (uint)frame.Length);
                fecScratch.AsSpan(groupIdx * ShardPayloadBytes, ShardPayloadBytes).CopyTo(encryptPlain.AsSpan(15));
                if (!SendEncryptedLocked(target, 15 + ShardPayloadBytes)) return false;

                if (pace && ++sentInBurst >= 8)
                {
                    sentInBurst = 0;
                    MicroPace(80);
                }
            }
            return true;
        }
    }

    private static void MicroPace(int microseconds)
    {
        long target = Stopwatch.GetTimestamp() + Stopwatch.Frequency * microseconds / 1_000_000L;
        while (Stopwatch.GetTimestamp() < target) Thread.SpinWait(16);
    }

    private bool SendEncryptedLocked(IPEndPoint target, int plainLen)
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

        try
        {
            udp.Send(encryptPacket, HeaderBytes + plainLen + TagBytes, target);
            return true;
        }
        catch (Exception ex) when (ex is SocketException or ObjectDisposedException)
        {
            return false;
        }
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
