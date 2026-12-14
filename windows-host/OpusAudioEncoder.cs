using System.Runtime.InteropServices;
using Concentus;
using Concentus.Enums;

namespace PocketFit.Hosting;

internal sealed class OpusAudioEncoder : IDisposable
{
    public const int SampleRate = 48000;
    public const int Channels = 2;
    public const int FrameSamplesPerChannel = 480; // legacy 10 ms constant
    public const int FrameBytes = FrameSamplesPerChannel * Channels * sizeof(short); // 1920 bytes
    internal const int DefaultBitrateBps = 128_000;
    internal const int UltraLowBitrateBps = 48_000;

    private readonly IOpusEncoder encoder;
    private readonly int frameSamplesPerChannel;
    private readonly int frameBytes;
    private readonly byte[] pending;
    private readonly short[] pcmShorts;
    private readonly byte[] encodedBuffer = new byte[1275];
    private int pendingBytes;
    private int disposed;

    public int FrameDurationMs { get; }

    public OpusAudioEncoder(int frameDurationMs = 10, int bitrateBps = DefaultBitrateBps)
    {
        FrameDurationMs = frameDurationMs == 5 ? 5 : 10;
        frameSamplesPerChannel = SampleRate * FrameDurationMs / 1000; // 240 (5 ms) or 480 (10 ms)
        frameBytes = frameSamplesPerChannel * Channels * sizeof(short);
        pending = new byte[frameBytes];
        pcmShorts = new short[frameSamplesPerChannel * Channels];
        encoder = OpusCodecFactory.CreateEncoder(SampleRate, Channels, OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY);
        encoder.Bitrate = bitrateBps;
        encoder.Complexity = 5;
        encoder.SignalType = OpusSignal.OPUS_SIGNAL_MUSIC;
    }

    public void EncodePcm(ReadOnlySpan<byte> pcmBytes, Action<byte[]> onPacket)
    {
        if (Volatile.Read(ref disposed) != 0) return;
        int offset = 0;
        while (offset < pcmBytes.Length)
        {
            int copy = Math.Min(frameBytes - pendingBytes, pcmBytes.Length - offset);
            pcmBytes.Slice(offset, copy).CopyTo(pending.AsSpan(pendingBytes));
            pendingBytes += copy;
            offset += copy;

            if (pendingBytes == frameBytes)
            {
                pendingBytes = 0;
                MemoryMarshal.Cast<byte, short>(pending.AsSpan()).CopyTo(pcmShorts);
                int encodedLen = encoder.Encode(pcmShorts, frameSamplesPerChannel, encodedBuffer, encodedBuffer.Length);
                if (encodedLen > 0)
                {
                    onPacket(encodedBuffer.AsSpan(0, encodedLen).ToArray());
                }
            }
        }
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) == 0) encoder.Dispose();
    }
}

/// <summary>
/// Slices captured 48 kHz stereo 16-bit PCM into fixed 5 ms (960-byte) packets that fit in a single UDP datagram.
/// </summary>
internal sealed class PcmAudioFramer
{
    public const int FrameDurationMs = 5;
    public const int FrameBytes = OpusAudioEncoder.SampleRate * FrameDurationMs / 1000 * OpusAudioEncoder.Channels * sizeof(short); // 960 B

    private readonly byte[] pending = new byte[FrameBytes];
    private int pendingBytes;

    public void Slice(ReadOnlySpan<byte> pcmBytes, Action<ReadOnlySpan<byte>> onPacket)
    {
        int offset = 0;
        while (offset < pcmBytes.Length)
        {
            if (pendingBytes == 0 && pcmBytes.Length - offset >= FrameBytes)
            {
                onPacket(pcmBytes.Slice(offset, FrameBytes));
                offset += FrameBytes;
                continue;
            }
            int copy = Math.Min(FrameBytes - pendingBytes, pcmBytes.Length - offset);
            pcmBytes.Slice(offset, copy).CopyTo(pending.AsSpan(pendingBytes));
            pendingBytes += copy;
            offset += copy;
            if (pendingBytes == FrameBytes)
            {
                pendingBytes = 0;
                onPacket(pending);
            }
        }
    }
}
