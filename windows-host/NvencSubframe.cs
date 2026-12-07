using System.Buffers.Binary;
using PocketFit.Hosting;

internal static class NvencSubframe
{
    // A valid Annex B picture begins with a start code. The marker distinguishes a fragment on either transport.
    public const byte Marker = 0xff;
    public const byte First = 1, Last = 2, Keyframe = 4;
    private const int WireHeaderBytes = 7;
    private const int MaxParts = 4;

    public static string? FindExecutable()
    {
        string path = Path.Combine(AppContext.BaseDirectory, "PocketFitNvenc.exe");
        bool available = HostStorage.IsRunningAsSystem() ? HostStorage.IsTrustedSystemBinary(path) : File.Exists(path);
        return available ? path : null;
    }

    public static async Task ReadPackets(Stream input, Func<uint> nextPictureId,
        Func<byte[], byte, ValueTask> onPacket, CancellationToken token)
    {
        var header = new byte[5];
        uint picture = 0;
        int part = 0, pictureBytes = 0;
        while (true)
        {
            // Helper records contain a little-endian payload length and flags. The pipe may split either field.
            int count = await input.ReadAtLeastAsync(header, header.Length, false, token);
            if (count == 0 && part == 0) return;
            if (count != header.Length) throw new EndOfStreamException("NVENC ended in a partial picture.");
            int size = BinaryPrimitives.ReadInt32LittleEndian(header);
            byte flags = header[4];
            bool first = (flags & First) != 0, last = (flags & Last) != 0;
            if ((flags & ~(First | Last | Keyframe)) != 0 || first != (part == 0) ||
                part >= MaxParts || (!last && part == MaxParts - 1) ||
                size <= 0 || size > Wire.MaxFrame - WireHeaderBytes || pictureBytes > Wire.MaxFrame - size)
                throw new IOException("Invalid NVENC subframe packet.");

            // Use session-wide IDs so a capture restart cannot reuse a picture ID still in the network.
            if (first) picture = nextPictureId();
            var data = new byte[size + WireHeaderBytes];
            data[0] = Marker;
            data[1] = flags;
            data[2] = (byte)part;
            BinaryPrimitives.WriteUInt32BigEndian(data.AsSpan(3, 4), picture);
            await input.ReadExactlyAsync(data.AsMemory(WireHeaderBytes), token);
            await onPacket(data, flags);
            part = last ? 0 : part + 1;
            pictureBytes = last ? 0 : pictureBytes + size;
        }
    }
}
