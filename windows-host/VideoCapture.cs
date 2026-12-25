using System.Collections.Concurrent;
using System.Diagnostics;
using PocketFit.Hosting;

internal enum CenterFocusMode { Off, Strong, ChromaKeep }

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

    internal static CenterFocusMode ResolveCenterFocusMode(string? clientRequested, string? configured)
    {
        string? raw = Environment.GetEnvironmentVariable("POCKETFIT_CENTER_FOCUS");
        if (string.IsNullOrWhiteSpace(raw) && !string.IsNullOrWhiteSpace(clientRequested)
            && !string.Equals(clientRequested, "off", StringComparison.OrdinalIgnoreCase))
            raw = clientRequested;
        if (string.IsNullOrWhiteSpace(raw)) raw = configured;
        return ServiceSettings.NormalizeCenterFocusMode(raw) switch
        {
            "strong" => CenterFocusMode.Strong,
            "chroma" => CenterFocusMode.ChromaKeep,
            _ => CenterFocusMode.Off
        };
    }

    // Issue #58: pre-encode peripheral blur that keeps the center 45%x45% untouched,
    // ramps smoothly to 75%x75%, and blurs outside (sigma 3.2 px at 540p, scaled by height).
    // ChromaKeep blurs only Y (planes=1) and preserves Cb/Cr so peripheral enemy colors remain visible.
    // The static mask is generated once via geq and looped so per-frame cost stays minimal.
    internal static string BuildCenterFocusGraph(string inputChain, (int Width, int Height) size, int fps,
        CenterFocusMode mode, string outputFormat)
    {
        double sigma = Math.Max(0.8, Math.Round(3.2 * size.Height / 540.0, 2));
        string sigmaStr = sigma.ToString("0.00", System.Globalization.CultureInfo.InvariantCulture);
        int planes = mode == CenterFocusMode.ChromaKeep ? 1 : 7;
        const string ramp = "clip((max(abs(X-W/2)/(W/2),abs(Y-H/2)/(H/2))-0.45)/0.30,0,1)*255";
        string geq = mode == CenterFocusMode.ChromaKeep
            ? $"geq=lum='{ramp}':cb=128:cr=128"
            : $"geq=lum='{ramp}':cb='{ramp}':cr='{ramp}'";
        string tail = string.IsNullOrEmpty(outputFormat) ? "" : $",format={outputFormat}";
        return $"{inputChain},format=yuv420p,split[cf_orig][cf_blur];"
            + $"[cf_blur]gblur=sigma={sigmaStr}:planes={planes}[cf_b];"
            + $"color=c=black:s={size.Width}x{size.Height}:r={Math.Max(1, fps)},trim=end_frame=1,format=yuv420p,{geq},loop=-1:size=1:start=0[cf_mask];"
            + $"[cf_orig][cf_b][cf_mask]maskedmerge=planes={planes},setsar=1{tail}";
    }

    public static DesktopProcess CaptureDda(string ffmpeg, string encoder, DxgiMonitor target, bool allowZeroCopy,
        (int Width, int Height) desktop, (int Width, int Height) size, int fps, int bitrate, Action<string> log,
        string? desktopName = null, VideoCodec codec = VideoCodec.H264, int keyframeIntervalMs = 1000,
        bool largeVbv = false, bool ultraLowBitrate = false, bool drawMouse = true,
        CenterFocusMode centerFocus = CenterFocusMode.Off, bool preferVbr = false, int encodeQuality = 0)
    {
        bool allowHwShortcut = allowZeroCopy && centerFocus == CenterFocusMode.Off;
        bool nativeZeroCopy = allowHwShortcut && size == desktop && encoder == "nvenc" && target.IsNvidia;
        string? gpuScaleStep = allowHwShortcut && size != desktop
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
            // Observe frames after fps selection and download, before scaling or encoding.
            string trace = traceDownload ? (Environment.GetEnvironmentVariable("POCKETFIT_PAD_FLASH") == "1"
                ? "showinfo=checksum=1," : "showinfo=checksum=0,") : "";
            if (centerFocus != CenterFocusMode.Off)
            {
                string pre = $"{filterGraph},hwdownload,format=bgra,{trace}{scaleStep}".TrimEnd(',');
                filterGraph = BuildCenterFocusGraph(pre, size, fps, centerFocus, encoder == "nvenc" ? "nv12" : "yuv420p");
            }
            else
            {
                string pixelTail = encoder == "nvenc" ? "format=nv12,setsar=1" : "setsar=1,format=yuv420p";
                filterGraph += $",hwdownload,format=bgra,{trace}{scaleStep}{pixelTail}";
            }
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
        AppendEncodingArguments(source, encoder, fps, bitrate, codec, keyframeIntervalMs, largeVbv, ultraLowBitrate, preferVbr, encodeQuality);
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
        int keyframeIntervalMs = 1000, bool largeVbv = false, bool ultraLowBitrate = false, bool drawMouse = true,
        CenterFocusMode centerFocus = CenterFocusMode.Off, bool preferVbr = false, int encodeQuality = 0)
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
            "-video_size", $"{monitor.Width}x{monitor.Height}", "-i", "desktop", "-an"
        };
        if (centerFocus != CenterFocusMode.Off)
        {
            string pre = $"[0:v]fps={fps},{scaleStep}".TrimEnd(',');
            string graph = BuildCenterFocusGraph(pre, size, fps, centerFocus, encoder == "nvenc" ? "nv12" : "yuv420p") + "[cf_out]";
            source.AddRange(["-filter_complex", graph, "-map", "[cf_out]"]);
        }
        else
        {
            // gdigrab does not cap its output rate (it produced ~380 fps at -framerate 90), so
            // always pin the output to the requested frame rate.
            source.AddRange(["-vf", $"fps={fps},{scaleStep}setsar=1"]);
            if (encoder != "nvenc") source.AddRange(["-pix_fmt", "yuv420p"]);
        }
        AppendEncodingArguments(source, encoder, fps, bitrate, codec, keyframeIntervalMs, largeVbv, ultraLowBitrate, preferVbr, encodeQuality);
        return DesktopProcess.Start(ffmpeg, source, FormatDesktopName(desktopName), aboveNormalPriority: true, log);
    }

    private static string? FormatDesktopName(string? desktopName) =>
        string.IsNullOrWhiteSpace(desktopName) ? null
            : desktopName.Contains('\\') ? desktopName : $"winsta0\\{desktopName}";

    private const int UltraLowBitrateKbps = 500;
    private const int UltraLowKeyframeIntervalMs = 3000;

    internal static int NormalizeBitrateKbps(int bitrate) =>
        bitrate <= 50 ? Math.Clamp(bitrate, 1, 50) * 1000 : Math.Clamp(bitrate, 500, 50_000);

    internal static int VbrMaxBitrateKbps(int avgKbps) =>
        Math.Min(50_000, Math.Max(avgKbps * 3, avgKbps + 1000));

    private static void AppendEncodingArguments(List<string> source, string encoder, int fps, int bitrate, VideoCodec codec,
        int keyframeIntervalMs, bool largeVbv = false, bool ultraLowBitrate = false, bool preferVbr = false, int encodeQuality = 0)
    {
        // VBV buffer / rate control:
        // - CBR (default): strict low-latency constant bitrate.
        // - VBR (preferVbr): keeps average near target bitrate while allowing bursts up to 3x
        //   during heavy scene changes / ultimate animations.
        // - CQP (largeVbv && !preferVbr): constant quality (QP 28) on AMF and NVENC.
        // encodeQuality: 0 = fast/lowest latency (p1), 1 = high quality low latency (p5 + AQ),
        // 2 = max quality with lookahead (p5 + AQ + rc-lookahead 8).
        int effectiveKeyframeMs = ultraLowBitrate ? Math.Max(keyframeIntervalMs, UltraLowKeyframeIntervalMs) : keyframeIntervalMs;
        int effectiveKbps = ultraLowBitrate ? UltraLowBitrateKbps : NormalizeBitrateKbps(bitrate);
        bool useVbr = preferVbr && !ultraLowBitrate;
        bool useCqp = largeVbv && !useVbr && !ultraLowBitrate;
        int maxKbps = useVbr ? VbrMaxBitrateKbps(effectiveKbps) : effectiveKbps;
        int vbvKbps = ultraLowBitrate ? UltraLowBitrateKbps
            : useVbr ? maxKbps
            : largeVbv ? Math.Max(effectiveKbps / 2, 500)
            : Math.Max(effectiveKbps * 2 / Math.Max(1, fps), 500);
        string videoEncoder = codec switch
        {
            VideoCodec.Av1 => "av1_nvenc",
            VideoCodec.Hevc => HevcEncoderName(encoder) ?? "hevc_nvenc",
            _ => Codec(encoder)
        };
        source.AddRange([
            "-c:v", videoEncoder, "-g", $"{GopFrames(fps, effectiveKeyframeMs)}", "-bf", "0",
            "-b:v", $"{effectiveKbps}k", "-maxrate", $"{maxKbps}k", "-bufsize", $"{vbvKbps}k"
        ]);
        string[] nvencArgs = encodeQuality switch
        {
            2 => useCqp
                ? ["-rc", "constqp", "-qp", "28", "-preset", "p5", "-tune", "hq", "-rc-lookahead", "8", "-spatial-aq", "1", "-temporal-aq", "1", "-forced-idr", "1"]
                : ["-rc", useVbr ? "vbr" : "cbr", "-preset", "p5", "-tune", "hq", "-rc-lookahead", "8", "-spatial-aq", "1", "-temporal-aq", "1", "-forced-idr", "1"],
            1 => useCqp
                ? ["-rc", "constqp", "-qp", "28", "-rc-lookahead", "0", "-preset", "p5", "-tune", "ull", "-zerolatency", "1", "-spatial-aq", "1", "-temporal-aq", "1", "-delay", "0", "-forced-idr", "1"]
                : ["-rc", useVbr ? "vbr" : "cbr", "-rc-lookahead", "0", "-preset", "p5", "-tune", "ull", "-zerolatency", "1", "-spatial-aq", "1", "-temporal-aq", "1", "-delay", "0", "-forced-idr", "1"],
            _ => useCqp
                ? ["-rc", "constqp", "-qp", "28", "-rc-lookahead", "0", "-preset", "p1", "-tune", "ull", "-zerolatency", "1", "-delay", "0", "-forced-idr", "1"]
                : ["-rc", useVbr ? "vbr" : "cbr", "-rc-lookahead", "0", "-preset", "p1", "-tune", "ull", "-zerolatency", "1", "-delay", "0", "-forced-idr", "1"]
        };
        source.AddRange(encoder switch
        {
            "nvenc" => nvencArgs,
            "amf" => useCqp
                ? ["-usage", "ultralowlatency", "-rc", "cqp", "-qp_i", "28", "-qp_p", "28"]
                : useVbr
                    ? ["-usage", encodeQuality >= 2 ? "transcoding" : "ultralowlatency", "-rc", "vbr_latency"]
                    : ["-usage", "ultralowlatency", "-rc", "cbr"],
            "qsv" => encodeQuality >= 2
                ? ["-preset", "medium", "-look_ahead", "1", "-look_ahead_depth", "8"]
                : ["-preset", encodeQuality == 1 ? "fast" : "veryfast", "-async_depth", "1", "-look_ahead", "0"],
            _ => encodeQuality >= 2
                ? ["-preset", "faster"]
                : ["-preset", encodeQuality == 1 ? "veryfast" : "ultrafast", "-tune", "zerolatency"]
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
