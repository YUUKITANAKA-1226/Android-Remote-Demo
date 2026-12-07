using System.Buffers;
using System.Buffers.Binary;

internal static class Wire
{
    public const byte Hello = 1, Ready = 2, Error = 3, Video = 4, Audio = 5, Pointer = 6, Ping = 7, Pong = 8, Gamepad = 9;
    public const byte Challenge = 10, Proof = 11, PairingRequired = 12, Paired = 13, Keyboard = 14;
    public const byte NetworkFeedback = 15, VideoRate = 16, Rumble = 17, KeyframeRequest = 18, HotspotConfig = 19;
    public const int MaxFrame = 4 * 1024 * 1024;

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
