using System.Buffers.Binary;
using System.Collections.Concurrent;
using System.Diagnostics;
using PocketFit.Hosting;

internal static class VideoCapture
{
    private static readonly ConcurrentDictionary<string, bool> DdaSupportCache = new(StringComparer.OrdinalIgnoreCase);
    private static readonly byte[] StartCode = [0, 0, 0, 1];

    public static (int Width, int Height) Fit(int width, int height, int limit)
    {
        var scale = Math.Min((double)limit / height, (limit * 16.0 / 9) / width);
        return (Math.Max(2, (int)(width * scale) & ~1), Math.Max(2, (int)(height * scale) & ~1));
    }

    private static string Codec(string encoder) => encoder == "cpu" ? "libx264" : $"h264_{encoder}";

    public static async Task CheckAvailable(string ffmpeg, string encoder)
    {
        try
        {
            string codec = Codec(encoder);
            if (!await HasCapabilityAsync(ffmpeg, "-encoders", codec, CancellationToken.None))
                throw new InvalidOperationException($"FFmpeg encoder {codec} is unavailable.");
        }
        catch (System.ComponentModel.Win32Exception ex)
        {
            throw new InvalidOperationException("FFmpeg could not be started. Install it or supply the path to ffmpeg.exe.", ex);
        }
    }

    public static Task<bool> SupportsHevcAsync(string ffmpeg) =>
        ProbeEncoderAsync(ffmpeg, "hevc_nvenc", "flv", (s, cb, ct) => ReadFlvFrames(s, cb, ct, hevc: true));

    public static Task<bool> SupportsAv1Async(string ffmpeg) =>
        ProbeEncoderAsync(ffmpeg, "av1_nvenc", "ivf", ReadIvfFrames);

    private static async Task<bool> ProbeEncoderAsync(string ffmpeg, string videoEncoder, string format,
        Func<Stream, Func<byte[], ValueTask>, CancellationToken, Task> readFrames)
    {
        try
        {
            using var process = Start(ffmpeg, ["-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "color=size=1280x720:rate=30", "-frames:v", "1", "-c:v", videoEncoder, "-f", format, "pipe:1"]);
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            try
            {
                bool frameProduced = false;
                await readFrames(process.StandardOutput.BaseStream, _ =>
                {
                    frameProduced = true;
                    return ValueTask.CompletedTask;
                }, timeout.Token);
                await process.WaitForExitAsync(timeout.Token);
                return process.ExitCode == 0 && frameProduced;
            }
            finally { if (!process.HasExited) process.Kill(); }
        }
        catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or IOException or OperationCanceledException)
        {
            return false;
        }
    }

    public static async Task<bool> SupportsDdaGrabAsync(string ffmpeg, CancellationToken token)
    {
        if (DdaSupportCache.TryGetValue(ffmpeg, out bool cached)) return cached;
        try
        {
            bool supported = await HasCapabilityAsync(ffmpeg, "-filters", "ddagrab", token);
            DdaSupportCache[ffmpeg] = supported;
            return supported;
        }
        catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or IOException or OperationCanceledException)
        {
            return false;
        }
    }

    private static async Task<bool> HasCapabilityAsync(string ffmpeg, string listing, string name, CancellationToken token)
    {
        using var process = Start(ffmpeg, ["-hide_banner", listing]);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(token);
        timeout.CancelAfter(TimeSpan.FromSeconds(5));
        try
        {
            var output = await process.StandardOutput.ReadToEndAsync(timeout.Token);
            await process.WaitForExitAsync(timeout.Token);
            return process.ExitCode == 0 && output.Split('\n').Any(line =>
                line.Split(' ', StringSplitOptions.RemoveEmptyEntries).Skip(1).FirstOrDefault() == name);
        }
        finally { if (!process.HasExited) process.Kill(); }
    }

    public static DesktopProcess CaptureDda(string ffmpeg, string encoder, DxgiMonitor target, bool allowZeroCopy,
        (int Width, int Height) desktop, (int Width, int Height) size, int fps, int bitrate, Action<string> log,
        string? desktopName = null, VideoCodec codec = VideoCodec.H264)
    {
        bool zeroCopy = allowZeroCopy && size == desktop && encoder == "nvenc" && target.IsNvidia;
        // Poll more often for 60 fps sessions so short DXGI waits do not lower the output cadence.
        // Normalize the frame rate on hardware frames, before any download or scaling.
        int captureFps = fps == 60 ? 90 : fps;
        string filterGraph = $"ddagrab=output_idx={target.OutputIndex}:framerate={captureFps}:draw_mouse=1:dup_frames=1:output_fmt=bgra";
        if (captureFps != fps) filterGraph += $",fps={fps}";
        if (!zeroCopy)
        {
            string scaleStep = size == desktop ? "" : $"scale={size.Width}:{size.Height}:flags=fast_bilinear,";
            string pixelTail = encoder == "nvenc" ? "format=nv12,setsar=1" : "setsar=1,format=yuv420p";
            filterGraph += $",hwdownload,format=bgra,{scaleStep}{pixelTail}";
        }

        var source = new List<string>
        {
            "-nostdin", "-hide_banner", "-loglevel", "warning",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-init_hw_device", $"d3d11va=dda:{target.AdapterIndex}",
            "-filter_hw_device", "dda",
            "-filter_complex", filterGraph,
            "-an"
        };
        AppendEncodingArguments(source, encoder, fps, bitrate, codec);
        return DesktopProcess.Start(ffmpeg, source, FormatDesktopName(desktopName), aboveNormalPriority: true, log);
    }

    public static DesktopProcess CaptureGdi(string ffmpeg, string encoder, (int Left, int Top, int Width, int Height) monitor,
        (int Width, int Height) size, int fps, int bitrate, Action<string> log, string? desktopName = null, VideoCodec codec = VideoCodec.H264)
    {
        string scaleStep = (size.Width == monitor.Width && size.Height == monitor.Height)
            ? ""
            : $"scale={size.Width}:{size.Height}:flags=fast_bilinear,";
        var source = new List<string>
        {
            "-nostdin", "-hide_banner", "-loglevel", "warning",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-f", "gdigrab", "-draw_mouse", "1", "-framerate", $"{fps}",
            "-offset_x", $"{monitor.Left}", "-offset_y", $"{monitor.Top}",
            "-video_size", $"{monitor.Width}x{monitor.Height}", "-i", "desktop", "-an",
            "-vf", $"{scaleStep}setsar=1"
        };
        if (encoder != "nvenc") source.AddRange(["-pix_fmt", "yuv420p"]);
        AppendEncodingArguments(source, encoder, fps, bitrate, codec);
        return DesktopProcess.Start(ffmpeg, source, FormatDesktopName(desktopName), aboveNormalPriority: true, log);
    }

    private static string? FormatDesktopName(string? desktopName) =>
        string.IsNullOrWhiteSpace(desktopName) ? null
            : desktopName.Contains('\\') ? desktopName : $"winsta0\\{desktopName}";

    private static void AppendEncodingArguments(List<string> source, string encoder, int fps, int bitrate, VideoCodec codec)
    {
        int vbvKbps = Math.Max(bitrate * 2000 / Math.Max(1, fps), 500);
        string videoEncoder = codec switch
        {
            VideoCodec.Av1 => "av1_nvenc",
            VideoCodec.Hevc => "hevc_nvenc",
            _ => Codec(encoder)
        };
        source.AddRange([
            "-c:v", videoEncoder, "-g", $"{fps}", "-bf", "0", "-b:v", $"{bitrate}M", "-maxrate",
            $"{bitrate}M", "-bufsize", $"{vbvKbps}k"
        ]);
        source.AddRange(encoder switch
        {
            "nvenc" => [
                "-rc", "cbr", "-rc-lookahead", "0", "-preset", "p1", "-tune", "ull", "-zerolatency", "1",
                // The FFmpeg output queue has its own delay setting.
                "-delay", "0", "-forced-idr", "1"
            ],
            "amf" => ["-usage", "ultralowlatency", "-rc", "cbr"],
            "qsv" => ["-preset", "veryfast", "-async_depth", "1", "-look_ahead", "0"],
            _ => ["-preset", "ultrafast", "-tune", "zerolatency"]
        });
        if (codec == VideoCodec.Av1)
        {
            source.AddRange(["-flush_packets", "1", "-f", "ivf", "pipe:1"]);
        }
        else
        {
            source.AddRange(["-flvflags", "no_duration_filesize", "-flush_packets", "1", "-f", "flv", "pipe:1"]);
        }
    }

    public static async Task ReadIvfFrames(Stream source, Func<byte[], ValueTask> send, CancellationToken token)
    {
        var header = new byte[32];
        if (!await ReadExactOrEofAsync(source, header, token)) return;
        if (header[0] != (byte)'D' || header[1] != (byte)'K' || header[2] != (byte)'I' || header[3] != (byte)'F')
            throw new IOException("Invalid IVF stream header.");
        int headerSize = BinaryPrimitives.ReadUInt16LittleEndian(header.AsSpan(6));
        if (headerSize > 32 && headerSize <= 256)
            await source.ReadExactlyAsync(new byte[headerSize - 32], token);

        var frameHeader = new byte[12];
        while (await ReadExactOrEofAsync(source, frameHeader, token))
        {
            int frameSize = BinaryPrimitives.ReadInt32LittleEndian(frameHeader.AsSpan(0));
            if (frameSize <= 0 || frameSize > Wire.MaxFrame)
                throw new IOException("Encoded AV1 frame exceeded the transport limit.");
            var frame = new byte[frameSize];
            await source.ReadExactlyAsync(frame, token);
            await send(frame);
        }
    }

    private static Process Start(string executable, IEnumerable<string> arguments, bool captureErrors = false)
    {
        var info = new ProcessStartInfo(executable)
        {
            RedirectStandardOutput = true, RedirectStandardError = captureErrors, UseShellExecute = false, CreateNoWindow = true
        };
        foreach (var argument in arguments) info.ArgumentList.Add(argument);
        return Process.Start(info) ?? throw new InvalidOperationException("Could not start FFmpeg.");
    }

    public static async Task ReadFlvFrames(Stream source, Func<byte[], ValueTask> send, CancellationToken token, bool hevc = false)
    {
        var flvHeader = new byte[9];
        if (!await ReadExactOrEofAsync(source, flvHeader, token)) return;
        if (flvHeader[0] != (byte)'F' || flvHeader[1] != (byte)'L' || flvHeader[2] != (byte)'V')
            throw new IOException("Invalid FLV stream header.");
        uint dataOffset = BinaryPrimitives.ReadUInt32BigEndian(flvHeader.AsSpan(5));
        if (dataOffset > 9 && dataOffset <= 1024)
            await source.ReadExactlyAsync(new byte[dataOffset - 9], token);
        var prevSize = new byte[4];
        if (!await ReadExactOrEofAsync(source, prevSize, token)) return;

        var tagHeader = new byte[11];
        var payload = new byte[64 * 1024];
        byte[] parameterSets = [];
        int nalLengthSize = 4;
        using var annexB = new MemoryStream(64 * 1024);

        while (await ReadExactOrEofAsync(source, tagHeader, token))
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
                await send(annexB.ToArray());
            }
        }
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
        for (int i = 0; i < numSps && pos + 2 <= config.Length; i++)
        {
            int len = BinaryPrimitives.ReadUInt16BigEndian(config.Slice(pos, 2));
            pos += 2;
            if (pos + len > config.Length) return ms.ToArray();
            ms.Write(StartCode);
            ms.Write(config.Slice(pos, len));
            pos += len;
        }
        if (pos >= config.Length) return ms.ToArray();
        int numPps = config[pos++];
        for (int i = 0; i < numPps && pos + 2 <= config.Length; i++)
        {
            int len = BinaryPrimitives.ReadUInt16BigEndian(config.Slice(pos, 2));
            pos += 2;
            if (pos + len > config.Length) return ms.ToArray();
            ms.Write(StartCode);
            ms.Write(config.Slice(pos, len));
            pos += len;
        }
        return ms.ToArray();
    }

    private static int ReadBigEndianInt(byte[] buffer, int offset, int length)
    {
        int value = 0;
        for (int i = 0; i < length; i++) value = (value << 8) | buffer[offset + i];
        return value;
    }

    private static async ValueTask<bool> ReadExactOrEofAsync(Stream stream, byte[] buffer, CancellationToken token)
    {
        int total = 0;
        while (total < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(total, buffer.Length - total), token);
            if (read == 0)
            {
                if (total == 0) return false;
                throw new EndOfStreamException();
            }
            total += read;
        }
        return true;
    }
}
