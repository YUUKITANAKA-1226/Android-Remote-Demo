using System.Buffers.Binary;

namespace PocketFit.Hosting;

internal static class VideoStreamDemuxer
{
    private static readonly byte[] StartCode = [0, 0, 0, 1];

    public static async Task ReadIvfFrames(Stream source, Func<byte[], bool, ValueTask> send, CancellationToken token)
    {
        var header = new byte[32];
        if (!await StreamHelpers.ReadExactOrEofAsync(source, header, token)) return;
        if (header[0] != (byte)'D' || header[1] != (byte)'K' || header[2] != (byte)'I' || header[3] != (byte)'F')
            throw new IOException("Invalid IVF stream header.");
        int headerSize = BinaryPrimitives.ReadUInt16LittleEndian(header.AsSpan(6));
        if (headerSize > 32 && headerSize <= 256)
            await source.ReadExactlyAsync(new byte[headerSize - 32], token);

        var frameHeader = new byte[12];
        while (await StreamHelpers.ReadExactOrEofAsync(source, frameHeader, token))
        {
            int frameSize = BinaryPrimitives.ReadInt32LittleEndian(frameHeader.AsSpan(0));
            if (frameSize <= 0 || frameSize > Wire.MaxFrame)
                throw new IOException("Encoded AV1 frame exceeded the transport limit.");
            var frame = new byte[frameSize];
            await source.ReadExactlyAsync(frame, token);
            await send(frame, IsAv1KeyFrame(frame));
        }
    }

    public static async Task ReadFlvFrames(Stream source, Func<byte[], bool, ValueTask> send, CancellationToken token, bool hevc = false)
    {
        var flvHeader = new byte[9];
        if (!await StreamHelpers.ReadExactOrEofAsync(source, flvHeader, token)) return;
        if (flvHeader[0] != (byte)'F' || flvHeader[1] != (byte)'L' || flvHeader[2] != (byte)'V')
            throw new IOException("Invalid FLV stream header.");
        uint dataOffset = BinaryPrimitives.ReadUInt32BigEndian(flvHeader.AsSpan(5));
        if (dataOffset > 9 && dataOffset <= 1024)
            await source.ReadExactlyAsync(new byte[dataOffset - 9], token);
        var prevSize = new byte[4];
        if (!await StreamHelpers.ReadExactOrEofAsync(source, prevSize, token)) return;

        var tagHeader = new byte[11];
        var payload = new byte[64 * 1024];
        byte[] parameterSets = [];
        int nalLengthSize = 4;
        using var annexB = new MemoryStream(64 * 1024);

        while (await StreamHelpers.ReadExactOrEofAsync(source, tagHeader, token))
        {
            byte tagType = tagHeader[0];
            int dataSize = (tagHeader[1] << 16) | (tagHeader[2] << 8) | tagHeader[3];
            if (dataSize < 0 || dataSize > Wire.MaxFrame)
                throw new IOException("Encoded frame exceeded the transport limit.");

            if (payload.Length < dataSize) Array.Resize(ref payload, Math.Max(dataSize, payload.Length * 2));
            if (dataSize > 0) await source.ReadExactlyAsync(payload.AsMemory(0, dataSize), token);
            await source.ReadExactlyAsync(prevSize, token);

            if (tagType != 9 || dataSize < 5) continue;
            int frameType = (payload[0] >> 4) & 7;
            bool enhanced = (payload[0] & 0x80) != 0;
            if (hevc ? !enhanced || !payload.AsSpan(1, 4).SequenceEqual("hvc1"u8) : enhanced || (payload[0] & 0x0F) != 7)
                continue;

            int packetType = hevc ? payload[0] & 0x0F : payload[1];
            if (packetType == 0)
            {
                var config = payload.AsSpan(5, dataSize - 5);
                parameterSets = hevc ? ParseHevcConfig(config, out nalLengthSize) : ParseAvcConfig(config, out nalLengthSize);
                continue;
            }
            if (packetType != 1 && !(hevc && packetType == 3)) continue;

            annexB.SetLength(0);
            if (frameType == 1 && parameterSets.Length > 0) annexB.Write(parameterSets);

            // Enhanced FLV CodedFrames carries a composition offset, while CodedFramesX omits it.
            int pos = hevc && packetType == 1 ? 8 : 5;
            while (pos + nalLengthSize <= dataSize)
            {
                int nalLen = ReadBigEndianInt(payload, pos, nalLengthSize);
                pos += nalLengthSize;
                if (nalLen < (hevc ? 2 : 1) || nalLen > dataSize - pos) break;
                int nalType = hevc ? (payload[pos] >> 1) & 63 : payload[pos] & 31;
                if (nalType != (hevc ? 35 : 9))
                {
                    annexB.Write(StartCode);
                    annexB.Write(payload, pos, nalLen);
                }
                pos += nalLen;
            }

            if (annexB.Length > 0)
            {
                if (annexB.Length > Wire.MaxFrame)
                    throw new IOException("Encoded frame exceeded the transport limit.");
                await send(annexB.ToArray(), frameType == 1);
            }
        }
    }

    private static bool IsAv1KeyFrame(ReadOnlySpan<byte> packet)
    {
        int pos = 0;
        while (pos < packet.Length)
        {
            byte header = packet[pos++];
            int obuType = (header >> 3) & 0x0F;
            bool hasExt = (header & 0x04) != 0;
            bool hasSize = (header & 0x02) != 0;
            if (obuType == 1) return true; // OBU_SEQUENCE_HEADER
            if (hasExt)
            {
                if (pos >= packet.Length) break;
                pos++;
            }
            if (!hasSize) break;
            ulong obuSize = 0;
            int shift = 0;
            while (pos < packet.Length && shift < 56)
            {
                byte b = packet[pos++];
                obuSize |= (ulong)(b & 0x7F) << shift;
                if ((b & 0x80) == 0) break;
                shift += 7;
            }
            if (obuSize > (ulong)(packet.Length - pos)) break;
            pos += (int)obuSize;
        }
        return false;
    }

    private static byte[] ParseHevcConfig(ReadOnlySpan<byte> config, out int nalLengthSize)
    {
        if (config.Length < 23 || config[0] != 1) throw new IOException("Invalid HEVC decoder configuration.");

        nalLengthSize = (config[21] & 3) + 1;
        int pos = 23;
        using var annexB = new MemoryStream();
        for (int array = 0; array < config[22]; array++)
        {
            if (config.Length - pos < 3) throw new IOException("Truncated HEVC configuration array.");
            int nalType = config[pos++] & 63;
            int count = BinaryPrimitives.ReadUInt16BigEndian(config.Slice(pos, 2));
            pos += 2;
            for (int i = 0; i < count; i++)
            {
                if (config.Length - pos < 2) throw new IOException("Truncated HEVC configuration NAL length.");
                int length = BinaryPrimitives.ReadUInt16BigEndian(config.Slice(pos, 2));
                pos += 2;
                if (length < 2 || length > config.Length - pos) throw new IOException("Invalid HEVC configuration NAL.");
                if (nalType is 32 or 33 or 34)
                {
                    annexB.Write(StartCode);
                    annexB.Write(config.Slice(pos, length));
                }
                pos += length;
            }
        }
        return annexB.ToArray();
    }

    private static byte[] ParseAvcConfig(ReadOnlySpan<byte> config, out int nalLengthSize)
    {
        nalLengthSize = 4;
        if (config.Length < 7) return [];
        nalLengthSize = (config[4] & 0x03) + 1;
        using var ms = new MemoryStream(128);
        int pos = 6;
        int numSps = config[5] & 0x1F;
        if (!AppendLengthPrefixedNals(config, ref pos, numSps, ms) || pos >= config.Length) return ms.ToArray();
        int numPps = config[pos++];
        AppendLengthPrefixedNals(config, ref pos, numPps, ms);
        return ms.ToArray();
    }

    private static bool AppendLengthPrefixedNals(ReadOnlySpan<byte> config, ref int pos, int count, MemoryStream output)
    {
        for (int i = 0; i < count && pos + 2 <= config.Length; i++)
        {
            int len = BinaryPrimitives.ReadUInt16BigEndian(config.Slice(pos, 2));
            pos += 2;
            if (pos + len > config.Length) return false;
            output.Write(StartCode);
            output.Write(config.Slice(pos, len));
            pos += len;
        }
        return true;
    }

    private static int ReadBigEndianInt(byte[] buffer, int offset, int length)
    {
        int value = 0;
        for (int i = 0; i < length; i++) value = (value << 8) | buffer[offset + i];
        return value;
    }
}
