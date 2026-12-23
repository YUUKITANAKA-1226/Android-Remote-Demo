using System.Collections.Concurrent;
using System.Diagnostics;
using PocketFit.Hosting;

internal static class VideoCapture
{
    private static readonly ConcurrentDictionary<string, bool> FilterSupportCache = new(StringComparer.OrdinalIgnoreCase);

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

    public static Task<bool> SupportsHevcAsync(string ffmpeg, string encoder) =>
        HevcEncoderName(encoder) is { } videoEncoder
            ? ProbeEncoderAsync(ffmpeg, videoEncoder, "flv", (s, cb, ct) => VideoStreamDemuxer.ReadFlvFrames(s, cb, ct, hevc: true))
            : Task.FromResult(false);

    // HEVC encoder name per host encoder. Null means HEVC is not offered for that
    // encoder (CPU encoding stays H.264-only; AV1 stays NVENC-only).
    internal static string? HevcEncoderName(string encoder) => encoder switch
    {
        "nvenc" => "hevc_nvenc",
        "amf" => "hevc_amf",
        "qsv" => "hevc_qsv",
        _ => null
    };

    public static Task<bool> SupportsAv1Async(string ffmpeg) =>
        ProbeEncoderAsync(ffmpeg, "av1_nvenc", "ivf", VideoStreamDemuxer.ReadIvfFrames);

    private static async Task<bool> ProbeEncoderAsync(string ffmpeg, string videoEncoder, string format,
        Func<Stream, Func<byte[], bool, ValueTask>, CancellationToken, Task> readFrames)
    {
        try
        {
            using var process = Start(ffmpeg, ["-nostdin", "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "color=size=1280x720:rate=30", "-frames:v", "1", "-c:v", videoEncoder, "-f", format, "pipe:1"]);
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(3));
            try
            {
                bool frameProduced = false;
                await readFrames(process.StandardOutput.BaseStream, (_, _) =>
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

    public static Task<bool> SupportsDdaGrabAsync(string ffmpeg, CancellationToken token) =>
        SupportsFilterAsync(ffmpeg, "ddagrab", token);

    public static async Task<bool> SupportsFilterAsync(string ffmpeg, string filterName, CancellationToken token)
    {
        string key = $"{ffmpeg}|{filterName}";
        if (FilterSupportCache.TryGetValue(key, out bool cached)) return cached;
        try
        {
            bool supported = await HasCapabilityAsync(ffmpeg, "-filters", filterName, token);
            FilterSupportCache[key] = supported;
            return supported;
        }
        catch (Exception ex) when (ex is System.ComponentModel.Win32Exception or IOException or OperationCanceledException)
        {
            return false;
        }
    }

    public static string? GetGpuScaleFilterName(string encoder, DxgiMonitor target) => encoder switch
    {
        "nvenc" when target.IsNvidia => "scale_d3d11",
        "qsv" when target.IsIntel => "vpp_qsv",
        "amf" when target.IsAmd => "vpp_amf",
        _ => null
    };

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

    // Keyframe interval in milliseconds (tunable via service-settings.json) converted to a
    // GOP length in frames. Default 1000 ms preserves the previous behaviour (GOP = fps).
    internal static int GopFrames(int fps, int keyframeIntervalMs) =>
        Math.Clamp((int)Math.Round(fps * Math.Clamp(keyframeIntervalMs, 1, 60_000) / 1000.0), 1, 10_000);

    public static DesktopProcess CaptureDda(string ffmpeg, string encoder, DxgiMonitor target, bool allowZeroCopy,
        (int Width, int Height) desktop, (int Width, int Height) size, int fps, int bitrate, Action<string> log,
        string? desktopName = null, VideoCodec codec = VideoCodec.H264, int keyframeIntervalMs = 1000,
        bool largeVbv = false, bool ultraLowBitrate = false, bool drawMouse = true)
    {
        bool nativeZeroCopy = allowZeroCopy && size == desktop && encoder == "nvenc" && target.IsNvidia;
        string? gpuScaleStep = allowZeroCopy && size != desktop
            ? encoder switch
            {
                "nvenc" when target.IsNvidia => $",scale_d3d11=width={size.Width}:height={size.Height}:format=nv12",
                "qsv" when target.IsIntel => $",hwmap=derive_device=qsv,vpp_qsv=w={size.Width}:h={size.Height}:format=nv12",
                "amf" when target.IsAmd => $",hwmap=derive_device=amf,vpp_amf=w={size.Width}:h={size.Height}:format=nv12",
                _ => null
            }
            : null;
        // Poll slightly faster at 60 fps so short DXGI waits do not lower cadence, and always apply
        // the hardware fps filter so ddagrab never bursts above the requested frame rate (e.g. 120 fps).
        int captureFps = fps == 60 ? 90 : fps;
        bool traceDownload = !allowZeroCopy && Environment.GetEnvironmentVariable("POCKETFIT_FRAME_TRACE") == "1";
        string filterGraph = $"ddagrab=output_idx={target.OutputIndex}:framerate={captureFps}:draw_mouse={(drawMouse ? 1 : 0)}:dup_frames=1:output_fmt=bgra,fps={fps}";
        if (gpuScaleStep != null)
        {
            filterGraph += gpuScaleStep;
        }
        else if (!nativeZeroCopy)
        {
            string scaleStep = size == desktop ? "" : $"scale={size.Width}:{size.Height}:flags=fast_bilinear,";
            string pixelTail = encoder == "nvenc" ? "format=nv12,setsar=1" : "setsar=1,format=yuv420p";
            // Observe frames after fps selection and download, before scaling or encoding.
            string trace = traceDownload ? (Environment.GetEnvironmentVariable("POCKETFIT_PAD_FLASH") == "1"
                ? "showinfo=checksum=1," : "showinfo=checksum=0,") : "";
            filterGraph += $",hwdownload,format=bgra,{trace}{scaleStep}{pixelTail}";
        }

        var source = new List<string>
        {
            "-nostdin", "-hide_banner", "-loglevel", "warning",
            "-fflags", "nobuffer", "-flags", "low_delay"
        };
        // With NVENC on a monitor driven by another GPU (hybrid laptop: iGPU display + NVIDIA dGPU),
        // -filter_hw_device also hands that adapter's D3D11 device to the encoder, so NVENC fails with
        // "no encode device". Frames are downloaded to system memory in that case, so let ddagrab create
        // its own device on the default adapter (index 0) and leave the encoder to use the NVIDIA GPU.
        if (!DdaNeedsOwnDevice(encoder, target))
            source.AddRange(["-init_hw_device", $"d3d11va=dda:{target.AdapterIndex}", "-filter_hw_device", "dda"]);
        // At native 1080p60, two workers keep the AMF CPU color conversion at real-time speed
        // while reducing the CPU time spent by FFmpeg's default filter worker pool.
        if (encoder == "amf" && target.IsAmd && size == desktop && size == (1920, 1080) && fps == 60)
            source.AddRange(["-filter_complex_threads", "2"]);
        if (traceDownload) source.AddRange(["-loglevel", "info", "-nostats"]);
        source.AddRange(["-filter_complex", filterGraph, "-an"]);
        AppendEncodingArguments(source, encoder, fps, bitrate, codec, keyframeIntervalMs, largeVbv, ultraLowBitrate);
        void TraceLine(string line)
        {
            if (!line.Contains("Parsed_showinfo_", StringComparison.Ordinal)) log(line);
            else if (line.Contains("] n:", StringComparison.Ordinal)) log($"ff={Stopwatch.GetTimestamp()} {line}");
        }
        return DesktopProcess.Start(ffmpeg, source, FormatDesktopName(desktopName), aboveNormalPriority: true,
            traceDownload ? TraceLine : log);
    }

    internal static bool DdaNeedsOwnDevice(string encoder, DxgiMonitor target) =>
        encoder == "nvenc" && !target.IsNvidia && target.AdapterIndex == 0;

    public static DesktopProcess CaptureGdi(string ffmpeg, string encoder, (int Left, int Top, int Width, int Height) monitor,
        (int Width, int Height) size, int fps, int bitrate, Action<string> log, string? desktopName = null, VideoCodec codec = VideoCodec.H264,
        int keyframeIntervalMs = 1000, bool largeVbv = false, bool ultraLowBitrate = false, bool drawMouse = true)
    {
        string scaleStep = (size.Width == monitor.Width && size.Height == monitor.Height)
            ? ""
            : $"scale={size.Width}:{size.Height}:flags=fast_bilinear,";
        var source = new List<string>
        {
            "-nostdin", "-hide_banner", "-loglevel", "warning",
            "-fflags", "nobuffer", "-flags", "low_delay",
            "-f", "gdigrab", "-draw_mouse", drawMouse ? "1" : "0", "-framerate", $"{fps}",
            "-offset_x", $"{monitor.Left}", "-offset_y", $"{monitor.Top}",
            "-video_size", $"{monitor.Width}x{monitor.Height}", "-i", "desktop", "-an",
            // gdigrab does not cap its output rate (it produced ~380 fps at -framerate 90), so
            // always pin the output to the requested frame rate.
            "-vf", $"fps={fps},{scaleStep}setsar=1"
        };
        if (encoder != "nvenc") source.AddRange(["-pix_fmt", "yuv420p"]);
        AppendEncodingArguments(source, encoder, fps, bitrate, codec, keyframeIntervalMs, largeVbv, ultraLowBitrate);
        return DesktopProcess.Start(ffmpeg, source, FormatDesktopName(desktopName), aboveNormalPriority: true, log);
    }

    private static string? FormatDesktopName(string? desktopName) =>
        string.IsNullOrWhiteSpace(desktopName) ? null
            : desktopName.Contains('\\') ? desktopName : $"winsta0\\{desktopName}";

    private const int UltraLowBitrateKbps = 500;
    private const int UltraLowKeyframeIntervalMs = 3000;

    private static void AppendEncodingArguments(List<string> source, string encoder, int fps, int bitrate, VideoCodec codec,
        int keyframeIntervalMs, bool largeVbv = false, bool ultraLowBitrate = false)
    {
        // VBV buffer. The default (~2 frames) starves P-frames to save bits for
        // the next I-frame, so every keyframe looks sharper than the P-frames
        // around it and the picture pulses once per GOP (the A5 ~1/sec flicker,
        // Issue #26; confirmed by video analysis 2026-12-10: the flicker follows
        // the keyframe interval). A larger buffer (~0.5s of bits) lets the rate
        // controller smooth quality across the GOP. It is opt-in per PC via the
        // client's advanced tuning ("vbvbig" hello token) because the default
        // buffer works well on other PCs; cost is possibly a bit more encoder
        // latency, acceptable for the A5's static-content use.
        // NOTE 2026-12-10: VBV enlargement, VBAQ and VBR all failed to shrink
        // the pulse (video analysis: diff ~3.0, ~2.7-3.0, unchanged; user also
        // reports the flicker remains at 30fps, so it is not an fps problem).
        // So the toggle now switches AMF to CQP (constant QP): every frame is
        // encoded at the same quality level (QP 28 for I and P), so there is no
        // I/P quality gap by design. Bitrate is uncontrolled in CQP, but for
        // the A5's static content it stays low. -b:v/-maxrate/-bufsize are
        // ignored in CQP mode.
        int effectiveKeyframeMs = ultraLowBitrate ? Math.Max(keyframeIntervalMs, UltraLowKeyframeIntervalMs) : keyframeIntervalMs;
        string rateArg = ultraLowBitrate ? $"{UltraLowBitrateKbps}k" : $"{bitrate}M";
        int vbvKbps = ultraLowBitrate ? UltraLowBitrateKbps
            : largeVbv ? Math.Max(bitrate * 500, 500)
            : Math.Max(bitrate * 2000 / Math.Max(1, fps), 500);
        string videoEncoder = codec switch
        {
            VideoCodec.Av1 => "av1_nvenc",
            VideoCodec.Hevc => HevcEncoderName(encoder) ?? "hevc_nvenc",
            _ => Codec(encoder)
        };
        source.AddRange([
            "-c:v", videoEncoder, "-g", $"{GopFrames(fps, effectiveKeyframeMs)}", "-bf", "0", "-b:v", rateArg, "-maxrate",
            rateArg, "-bufsize", $"{vbvKbps}k"
        ]);
        source.AddRange(encoder switch
        {
            "nvenc" => [
                "-rc", "cbr", "-rc-lookahead", "0", "-preset", "p1", "-tune", "ull", "-zerolatency", "1",
                // The FFmpeg output queue has its own delay setting.
                "-delay", "0", "-forced-idr", "1"
            ],
            "amf" => largeVbv
                ? ["-usage", "ultralowlatency", "-rc", "cqp", "-qp_i", "28", "-qp_p", "28"]
                : ["-usage", "ultralowlatency", "-rc", "cbr"],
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

    private static Process Start(string executable, IEnumerable<string> arguments)
    {
        var info = new ProcessStartInfo(executable)
        {
            RedirectStandardOutput = true, UseShellExecute = false, CreateNoWindow = true
        };
        foreach (var argument in arguments) info.ArgumentList.Add(argument);
        return Process.Start(info) ?? throw new InvalidOperationException("Could not start FFmpeg.");
    }
}
