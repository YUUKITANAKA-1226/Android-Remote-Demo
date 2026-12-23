using System.Buffers;
using System.Buffers.Binary;
using System.Text;
using PocketFit.Hosting;

internal static class Wire
{
    public const byte Hello = 1, Ready = 2, Error = 3, Video = 4, Audio = 5, Pointer = 6, Ping = 7, Pong = 8, Gamepad = 9;
    public const byte Challenge = 10, Proof = 11, PairingRequired = 12, Paired = 13, Keyboard = 14;
    public const byte NetworkFeedback = 15, VideoRate = 16, Rumble = 17, KeyframeRequest = 18, HotspotConfig = 19;
    // インターネットモード（設計書 3.3）：遠隔接続時の PIN 認証とセッショントークン。
    public const byte PinRequired = 20, PinResponse = 21, PinOk = 22, SessionToken = 23;
    public const byte ProbeRequest = 24, ProbeStart = 25, ProbeEnd = 26;
    public const byte RetransmitRequest = 27;
    // VideoFormat: the host changed the video format mid-session (dynamic FPS /
    // dynamic resolution). Payload: width(2B BE) + height(2B BE) + fps(1B) +
    // bitrateMbps(2B BE). Sent on the TCP control channel before the new
    // format's first keyframe, so the client can adapt its expectations.
    public const byte VideoFormat = 28;
    // Issue #48: response to an authenticated Wake-on-LAN relay request.
    public const byte WakeResult = 29;
    // Local cursor state: visible(1B: 0/1) + x(2B BE: 0..65535) + y(2B BE: 0..65535).
    public const byte CursorState = 30;
    public const int MaxFrame = 4 * 1024 * 1024;

    public static byte[] EncodeReady((int Width, int Height) size, int audioRate, int channels,
        int fps, int monitorCount, int activeMonitorIndex, VideoCodec videoCodec,
        IReadOnlyList<string> readyFeatures, string? bluetoothAddress, string? wolMacAddress = null,
        string? monitorList = null)
    {
        string mediaSettings = $"{size.Width}\n{size.Height}\n{audioRate}\n{channels}\n{fps}\n{monitorCount}\n{activeMonitorIndex}";
        if (videoCodec != VideoCodec.H264 || readyFeatures.Count > 0)
        {
            mediaSettings += $"\n{videoCodec.ToWireToken()}";
            if (readyFeatures.Count > 0) mediaSettings += "\n" + string.Join('+', readyFeatures);
            // Issue #34: host BT address on its own trailing line (field 9). Old
            // clients only read fields[0..8], so they ignore it; new clients use
            // it to connect RFCOMM directly with getRemoteDevice. Only appended
            // when the feature line exists, so the field positions never shift.
            if (readyFeatures.Count > 0 && bluetoothAddress != null)
                mediaSettings += $"\nbtaddr={bluetoothAddress}";
            // Issue #46: host wired LAN MAC address for Wake-on-LAN on its own
            // trailing line. Appended after btaddr= so older clients that only
            // inspect fields[9] for btaddr= remain unaffected.
            if (readyFeatures.Count > 0 && wolMacAddress != null)
                mediaSettings += $"\nwolmac={wolMacAddress}";
            if (readyFeatures.Count > 0 && !string.IsNullOrEmpty(monitorList))
                mediaSettings += $"\nmonitors={monitorList}";
        }
        return Encoding.UTF8.GetBytes(mediaSettings);
    }

    public static async Task<(byte Kind, byte[] Payload)> Read(Stream stream, int limit, CancellationToken token)
    {
        var header = new byte[5];
        await stream.ReadExactlyAsync(header, token);
        var length = BinaryPrimitives.ReadInt32BigEndian(header.AsSpan(1));
        if (length < 0 || length > limit) throw new IOException("Invalid message size.");
        var payload = new byte[length];
        await stream.ReadExactlyAsync(payload, token);
        return (header[0], payload);
    }

    public static Task Write(Stream stream, byte kind, byte[] data, CancellationToken token) =>
        Write(stream, kind, (ReadOnlyMemory<byte>)data, token);

    public static async Task Write(Stream stream, byte kind, ReadOnlyMemory<byte> data, CancellationToken token)
    {
        int total = 5 + data.Length;
        byte[] buffer = ArrayPool<byte>.Shared.Rent(total);
        try
        {
            buffer[0] = kind;
            BinaryPrimitives.WriteInt32BigEndian(buffer.AsSpan(1), data.Length);
            data.Span.CopyTo(buffer.AsSpan(5));
            await stream.WriteAsync(buffer.AsMemory(0, total), token);
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
    }
}
