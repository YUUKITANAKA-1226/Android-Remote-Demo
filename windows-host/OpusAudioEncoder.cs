using System.Runtime.InteropServices;
using Concentus;
using Concentus.Enums;

namespace PocketFit.Hosting;

internal sealed class OpusAudioEncoder : IDisposable
{
    public const int SampleRate = 48000;
    public const int Channels = 2;
    public const int FrameSamplesPerChannel = 480; // 10 ms at 48 kHz
    public const int FrameBytes = FrameSamplesPerChannel * Channels * sizeof(short); // 1920 bytes
    private const int BitrateBps = 128_000;

    private readonly IOpusEncoder encoder;
    private readonly byte[] pending = new byte[FrameBytes];
    private readonly short[] pcmShorts = new short[FrameSamplesPerChannel * Channels];
    private readonly byte[] encodedBuffer = new byte[1275];
    private int pendingBytes;
    private int disposed;

    public OpusAudioEncoder()
    {
        encoder = OpusCodecFactory.CreateEncoder(SampleRate, Channels, OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY);
        encoder.Bitrate = BitrateBps;
        encoder.Complexity = 5;
        encoder.SignalType = OpusSignal.OPUS_SIGNAL_MUSIC;
    }

    public void EncodePcm(ReadOnlySpan<byte> pcmBytes, Action<byte[]> onPacket)
    {
        if (Volatile.Read(ref disposed) != 0) return;
        int offset = 0;
        while (offset < pcmBytes.Length)
        {
            int copy = Math.Min(FrameBytes - pendingBytes, pcmBytes.Length - offset);
            pcmBytes.Slice(offset, copy).CopyTo(pending.AsSpan(pendingBytes));
            pendingBytes += copy;
            offset += copy;

            if (pendingBytes == FrameBytes)
            {
                pendingBytes = 0;
                MemoryMarshal.Cast<byte, short>(pending.AsSpan()).CopyTo(pcmShorts);
                int encodedLen = encoder.Encode(pcmShorts, FrameSamplesPerChannel, encodedBuffer, encodedBuffer.Length);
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
