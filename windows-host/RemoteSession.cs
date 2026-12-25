using System.Buffers.Binary;
using System.Diagnostics;
using System.Threading.Channels;
using PocketFit.Hosting;

internal sealed record RemoteSessionConfig(
    string Ffmpeg,
    string Encoder,
    DxgiMonitor? Monitor,
    (int Left, int Top, int Width, int Height) MonitorBounds,
    (int Width, int Height) Size,
    int Fps,
    int Bitrate,
    bool MutePcSpeaker,
    bool EagerVirtualInput,
    ServiceSettings Tuning,
    int MonitorCount = 1,
    int ActiveMonitorIndex = 0,
    bool AllowSecureDesktop = false,
    VideoCodec VideoCodec = VideoCodec.H264,
    bool AdaptiveBitrate = false,
    bool OpusAudio = false,
    bool SupportsRumble = false,
    bool PreferSubframes = false,
    bool UdpPcmAudio = false,
    bool Opus5Ms = false,
    bool ProbeOnly = false,
    // Step-up ceiling for dynamic FPS: the user-specified FPS before any
    // pre-flight diagnosis override. Defaults to Fps.
    int MaxFps = 0,
    // Step-up ceiling for dynamic resolution (step 3): the user-specified
    // height before any pre-flight diagnosis override. Defaults to Size.Height.
    int MaxHeight = 0,
    bool PreferLargeVbv = false,
    // Issue #34: local Bluetooth adapter address (XX:XX:XX:XX:XX:XX), sent to the
    // Android client in the READY response so RFCOMM can connect directly with
    // getRemoteDevice. Null when Bluetooth is off or unavailable.
    string? BluetoothAddress = null,
    // Issue #46: local wired LAN adapter MAC address (XX:XX:XX:XX:XX:XX), sent to
    // the Android client in the READY response so it can send Wake-on-LAN magic
    // packets when the host is offline. Null when no physical wired NIC is found.
    string? WolMacAddress = null,
    bool UltraLowBitrate = false,
    bool NoAudio = false,
    string? MonitorList = null,
    bool LocalCursor = false,
    string CenterFocusMode = "off",
    int OpusBitrateKbps = 0,
    int KeyframeIntervalMs = 0,
    int GamepadHoldSec = 60,
    bool PreferVbr = false,
    int EncodeQuality = 0);

internal sealed class RemoteSession(Stream stream, RemoteSessionConfig config,
    SharedVirtualGamepad sharedGamepad, Action<string> log, UdpMediaSession? udpMedia = null) : IAsyncDisposable
{
    private readonly bool secureDesktopEnabled = config.AllowSecureDesktop && WindowsInput.IsRunningAsSystem();
    private readonly WindowsInput input = new(config.AllowSecureDesktop && WindowsInput.IsRunningAsSystem());
    private readonly record struct EncodedUnit(byte[] Data, long AvailableAt, bool Keyframe);
    private readonly Channel<EncodedUnit> outgoingVideo = Channel.CreateBounded<EncodedUnit>(1);
    private readonly bool traceFrames = Environment.GetEnvironmentVariable("POCKETFIT_FRAME_TRACE") == "1";
    private readonly bool tracePadFlash = Environment.GetEnvironmentVariable("POCKETFIT_FRAME_TRACE") == "1"
        && Environment.GetEnvironmentVariable("POCKETFIT_PAD_FLASH") == "1";
    private readonly Channel<(byte Kind, byte[] Data)> outgoingAudioAndControl = Channel.CreateBounded<(byte, byte[])>(new BoundedChannelOptions(32)
    {
        FullMode = BoundedChannelFullMode.DropOldest
    });
    private readonly Channel<bool> mediaReady = Channel.CreateBounded<bool>(1);
    private readonly AdaptiveVideoRate? adaptiveRate = config.AdaptiveBitrate && !config.UltraLowBitrate ? new(config.Bitrate,
        ServiceSettings.AbrMinMbpsRange.Clamp(config.Tuning.AbrMinMbps),
        ServiceSettings.AbrRecoveryDelayMsRange.Clamp(config.Tuning.AbrRecoveryDelayMs)) : null;
    // Unified adaptive tier (steps 2, 3 and 5): one ladder for FPS and
    // resolution, created only when adaptive bitrate is on and the ceiling
    // allows more than one tier. The current tier is (targetHeight,
    // targetFps). A tier change always restarts capture.
    private readonly AdaptiveTier? adaptiveTier = config.AdaptiveBitrate
        ? new AdaptiveTier(config.Size.Height, config.Fps,
            config.MaxHeight is 0 ? config.Size.Height : config.MaxHeight,
            config.MaxFps is 0 ? config.Fps : config.MaxFps, config.Bitrate) : null;
    private int targetFps = config.Fps;
    private (int Width, int Height) targetSize = config.Size;
    // Pending VideoFormat notice (width, height, fps): sent by WriteMedia
    // before the new format's first keyframe so the client can recreate its
    // decoder and upscale path in time.
    private (int Width, int Height, int Fps)? pendingFormat;
    private readonly object pendingFormatLock = new();
    // Failure recovery (design 5.9): after a tier change, if the encoder
    // produces no frames for two consecutive capture attempts, the switch
    // itself failed (a still game still produces frames, so this is not a
    // game/idle false positive) — revert to the tier before the change.
    private int tierBeforeChange = -1;
    private int noFrameAttemptsAfterTierChange;
    private readonly AdaptiveFec adaptiveFec = new();
    private readonly int keyframeThrottleMs = ServiceSettings.KeyframeThrottleMsRange.Clamp(config.Tuning.KeyframeThrottleMs);
    private readonly int keyframeIntervalMs = config.KeyframeIntervalMs > 0
        ? ServiceSettings.KeyframeIntervalMsRange.Clamp(config.KeyframeIntervalMs)
        : ServiceSettings.KeyframeIntervalMsRange.Clamp(config.Tuning.KeyframeIntervalMs);
    // CQP / VBR flags: VBR takes precedence over CQP if both are set.
    private readonly bool preferVbr = config.PreferVbr && !config.UltraLowBitrate;
    private readonly bool largeVbv = config.PreferLargeVbv &&
        !config.PreferVbr &&
        !config.UltraLowBitrate &&
        !(config.AdaptiveBitrate && config.Encoder == "amf");
    private readonly bool nvencEventCapture = config.Tuning.NvencEventCapture ??
        (Environment.GetEnvironmentVariable("POCKETFIT_NVENC_EVENT_CAPTURE") == "1");
    private readonly GamepadTiming gamepadTiming = config.Tuning.ResolveGamepadTiming();
    // Input router shared by the TCP control path and the UDP input path.
    // UDP input runs on the media receive thread, so it must not bypass the
    // lock-screen check; the router is only read here for that check.
    // Initialized in Run(): a field initializer cannot reference other
    // instance members (CS0236).
    private InputRouter inputRouter = null!;
    private readonly int encodeQuality = Math.Clamp(config.EncodeQuality, 0, 2);
    private readonly CenterFocusMode centerFocus = VideoCapture.ResolveCenterFocusMode(config.CenterFocusMode, config.Tuning.CenterFocusMode);
    private readonly string? subframeExecutable = ResolveSubframeExecutable(config);

    private static string? ResolveSubframeExecutable(RemoteSessionConfig config) =>
        config.PreferSubframes && !config.UltraLowBitrate &&
        config.EncodeQuality == 0 &&
        !(config.PreferLargeVbv && !config.PreferVbr) &&
        VideoCapture.ResolveCenterFocusMode(config.CenterFocusMode, config.Tuning.CenterFocusMode) == CenterFocusMode.Off &&
        config.Encoder == "nvenc" && config.Monitor?.IsNvidia == true
            ? NvencSubframe.FindExecutable() : null;
    private readonly object captureGate = new();
    private readonly RumbleThrottle rumbleThrottle = new();
    private readonly long sessionStartedTick = Stopwatch.GetTimestamp();
    private CancellationTokenSource captureRestart = new();
    private volatile string currentDesktop = WindowsInput.GetInputDesktopName() ?? "Default";
    private volatile string activeCaptureMode = "unknown";
    private volatile bool videoPaused;
    private bool dropUntilKeyframe;
    private bool gpuScaleDisabled;
    private bool subframeFailed;
    private uint subframePicture;
    private int subframeProcessId;
    private readonly NvencRateControl nvencRateControl = new();
    private volatile NvencRateTest? rateTest = NvencRateTest.Create(config);
    private int testKeyframeRequests;
    private long nextSubframeKeyframeRequest;
    private readonly SessionAudio audio = new(config.MutePcSpeaker, config.OpusAudio,
        config.Opus5Ms, config.UdpPcmAudio, udpMedia, log, config.UltraLowBitrate, config.OpusBitrateKbps);
    private VirtualGamepadLease? gamepadLease;
    private bool gamepadChecked;
    private long ffmpegFrames, sentFrames, droppedVideoFrames, sentVideoBytes, videoQueueWaits, videoWriteTicks;
    private long totalSentFrames, totalDroppedFrames;
    private long tcpUnit;
    private int abrChanges, abrRestartSamples, abrReconfigurations;
    private int tierChanges;
    private long abrRestartRequestedAt, abrRestartTotalMs, abrRestartMaxMs;
    private long videoQueueWaitTicks, videoQueueWaitStarted;
    private int pendingRateNotice;
    private int probeRunning;
    private NetworkSample? networkSample;

    private string ffmpeg => config.Ffmpeg;
    private string encoder => config.Encoder;
    private DxgiMonitor? monitor => config.Monitor;
    private (int Left, int Top, int Width, int Height) monitorBounds => config.MonitorBounds;
    private (int Width, int Height) size => config.Size;
    private int bitrateKbps => VideoCapture.NormalizeBitrateKbps(config.Bitrate);
    private static int EncodeWireBitrate(int kbps) => kbps % 1000 == 0 ? kbps / 1000 : kbps;
    private static string FormatBitrate(int kbps) => kbps % 1000 == 0 ? $"{kbps / 1000} Mbps" : $"{kbps / 1000.0:0.0} Mbps";
    private bool eagerVirtualInput => config.EagerVirtualInput;
    private int monitorCount => config.MonitorCount;
    private int activeMonitorIndex => config.ActiveMonitorIndex;
    private VideoCodec videoCodec => config.VideoCodec;
    private bool supportsRumble => config.SupportsRumble;
    private bool probeOnly => config.ProbeOnly;

    private sealed record NetworkSample(int Rtt, int ArrivalFps, long RecordedAt, int? LostPermille = null);

    private IVirtualGamepad? EnsureVirtualGamepad()
    {
        if (!gamepadChecked)
        {
            gamepadChecked = true;
            gamepadLease = sharedGamepad.Acquire(config.GamepadHoldSec);
            if (gamepadLease != null) log($"Stream input virtual gamepad ready ({gamepadLease.Gamepad.BackendName})");
        }
        return gamepadLease?.Gamepad;
    }

    private List<string> ReadyFeatures()
    {
        var readyFeatures = new List<string>();
        if (adaptiveRate != null) readyFeatures.Add("abr");
        if (udpMedia != null) readyFeatures.Add("adfec");
        audio.AppendReadyFeatures(readyFeatures);
        if (supportsRumble) readyFeatures.Add("rumble");
        // This token permits fragments. Whole H.264 pictures can still follow if capture falls back to FFmpeg.
        if (subframeExecutable != null) readyFeatures.Add("subframe");
        if (config.LocalCursor) readyFeatures.Add("localcursor");
        if (udpMedia?.AltHostIp != null) readyFeatures.Add($"altudp={udpMedia.AltHostIp}");
        if (udpMedia?.FecSplit == true) readyFeatures.Add("fecsplit");
        if (udpMedia != null) readyFeatures.Add("udpinput");
        if (udpMedia != null) readyFeatures.Add(udpMedia.FormatReadyToken());
        return readyFeatures;
    }

    public async Task Run(CancellationToken shutdown)
    {
        inputRouter = new(input, EnsureVirtualGamepad, secureDesktopEnabled, gamepadTiming);
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(shutdown);
        if (eagerVirtualInput) EnsureVirtualGamepad();
        var (audioRate, channels) = config.NoAudio
            ? (0, 0)
            : audio.Start(packet => SendAudioOrControl(Wire.Audio, packet));
        var payload = Wire.EncodeReady(size, audioRate, channels, config.Fps, monitorCount,
            activeMonitorIndex, videoCodec, ReadyFeatures(), config.BluetoothAddress, config.WolMacAddress,
            config.MonitorList);
        await Wire.Write(stream, Wire.Ready, payload, stop.Token);

        if (supportsRumble) sharedGamepad.RumbleChanged += OnRumbleChanged;
        // Probe-only sessions run no capture: the client measures the path, then disconnects.
        // WriteMedia stays active so Pong (RTT) and ProbeStart/ProbeEnd are written safely on the control stream.
        var taskList = new List<Task>
        {
            ReadInput(stop.Token),
            WriteMedia(stop.Token),
        };
        if (!probeOnly)
        {
            taskList.Add(WatchDesktop(stop.Token));
            taskList.Add(RunVideo(stop.Token));
            taskList.Add(WatchVideoThroughput(stop.Token));
            if (config.LocalCursor) taskList.Add(WatchCursor(stop.Token));
        }
        if (udpMedia != null)
        {
            udpMedia.OnUdpInput = DispatchUdpInput;
            taskList.Add(udpMedia.ListenForPeerAsync(stop.Token));
        }
        Task[] tasks = [.. taskList];
        try
        {
            var completed = await Task.WhenAny(tasks);
            await completed;
            throw new IOException("Video capture stopped. Check the FFmpeg output and encoder selection.");
        }
        finally
        {
            if (supportsRumble) sharedGamepad.RumbleChanged -= OnRumbleChanged;
            await stop.CancelAsync();
            try { await Task.WhenAll(tasks); }
            catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException) { }
            finally
            {
                input.Release();
                if (gamepadLease != null) await gamepadLease.Gamepad.ReleaseAllAsync(CancellationToken.None);
            }
            if (inputRouter != null) log($"Stream input: {inputRouter.TimingSummary}");
            LogSessionSummary();
        }
    }

    private async Task WatchCursor(CancellationToken token)
    {
        bool? lastVisible = null;
        ushort lastX = 0, lastY = 0;
        while (!token.IsCancellationRequested)
        {
            if (WindowsInput.TryGetCursorState(out bool osVisible, out int px, out int py))
            {
                var bounds = monitorBounds;
                bool inside = osVisible && bounds.Width > 0 && bounds.Height > 0 &&
                              px >= bounds.Left && px < bounds.Left + bounds.Width &&
                              py >= bounds.Top && py < bounds.Top + bounds.Height;
                ushort nx = inside
                    ? (ushort)Math.Clamp((long)(px - bounds.Left) * 65535 / Math.Max(1, bounds.Width - 1), 0, 65535)
                    : lastX;
                ushort ny = inside
                    ? (ushort)Math.Clamp((long)(py - bounds.Top) * 65535 / Math.Max(1, bounds.Height - 1), 0, 65535)
                    : lastY;
                if (lastVisible != inside || (inside && (nx != lastX || ny != lastY)))
                {
                    lastVisible = inside;
                    lastX = nx;
                    lastY = ny;
                    var packet = new byte[5];
                    packet[0] = inside ? (byte)1 : (byte)0;
                    BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(1), nx);
                    BinaryPrimitives.WriteUInt16BigEndian(packet.AsSpan(3), ny);
                    SendAudioOrControl(Wire.CursorState, packet);
                }
            }
            await Task.Delay(16, token);
        }
    }

    private CancellationToken CaptureRestartToken()
    {
        lock (captureGate) return captureRestart.Token;
    }

    private void RequestCaptureRestart()
    {
        CancellationTokenSource old;
        lock (captureGate)
        {
            old = captureRestart;
            captureRestart = new CancellationTokenSource();
        }
        try { old.Cancel(); } catch (ObjectDisposedException) { }
        old.Dispose();
    }

    private async Task RunVideo(CancellationToken token)
    {
        if (traceFrames) log($"Video trace: frequency={Stopwatch.Frequency}");
        bool supportsDda = await VideoCapture.SupportsDdaGrabAsync(ffmpeg, token);
        string? gpuScaleFilter = monitor != null ? VideoCapture.GetGpuScaleFilterName(encoder, monitor) : null;
        bool supportsGpuScale = supportsDda && gpuScaleFilter != null &&
            await VideoCapture.SupportsFilterAsync(ffmpeg, gpuScaleFilter, token);
        int consecutiveFailures = 0;

        while (!token.IsCancellationRequested)
        {
            if (!secureDesktopEnabled && videoPaused)
            {
                await Task.Delay(150, token);
                continue;
            }

            string targetDesktop = currentDesktop;
            var restartToken = CaptureRestartToken();
            int targetRate = rateTest != null ? rateTest.Target * 1000 : (adaptiveRate?.TargetKbps ?? bitrateKbps);
            using var attemptCts = CancellationTokenSource.CreateLinkedTokenSource(token, restartToken);
            bool gotAnyFrame = false;

            try
            {
                gotAnyFrame = await CaptureVideo(supportsDda, supportsGpuScale, targetDesktop, targetRate, attemptCts.Token);
            }
            catch (OperationCanceledException) when (restartToken.IsCancellationRequested && !token.IsCancellationRequested) { }
            catch (Exception ex) when (!token.IsCancellationRequested && (restartToken.IsCancellationRequested || secureDesktopEnabled))
            {
                log($"Video capture interrupted on {targetDesktop}: {ex.Message}");
            }
            if (token.IsCancellationRequested) return;

            if (restartToken.IsCancellationRequested)
            {
                consecutiveFailures = 0;
                continue;
            }

            // Capture may exit due to DXGI_ERROR_ACCESS_LOST right before WatchDesktop notices a desktop transition.
            string? latestDesktop = WindowsInput.GetInputDesktopName();
            if (secureDesktopEnabled && latestDesktop != null && !string.Equals(latestDesktop, targetDesktop, StringComparison.OrdinalIgnoreCase))
            {
                currentDesktop = latestDesktop;
                consecutiveFailures = 0;
                continue;
            }
            if (!secureDesktopEnabled && !string.Equals(latestDesktop, "Default", StringComparison.OrdinalIgnoreCase))
            {
                videoPaused = true;
                consecutiveFailures = 0;
                continue;
            }

            if (gotAnyFrame)
            {
                consecutiveFailures = 0;
                // The tier change produced frames: the switch worked.
                tierBeforeChange = -1;
                noFrameAttemptsAfterTierChange = 0;
                await Task.Delay(150, token);
                continue;
            }

            // No frames from any capture path after a tier change: the
            // switch itself failed (design 5.9). A still game still produces
            // frames, so this is not an idle false positive. Revert to the
            // tier before the change instead of stepping down further or
            // falling back to TCP — the line is not the problem here.
            if (tierBeforeChange >= 0 && adaptiveTier != null)
            {
                if (++noFrameAttemptsAfterTierChange >= 2)
                {
                    int revertTo = tierBeforeChange;
                    tierBeforeChange = -1;
                    noFrameAttemptsAfterTierChange = 0;
                    var reverted = adaptiveTier.MoveTo(revertTo);
                    if (reverted)
                    {
                        ApplyTier();
                        log($"Adaptive tier: switch produced no frames; reverting to {targetSize.Width}x{targetSize.Height} @{targetFps} fps.");
                    }
                    consecutiveFailures = 0;
                    continue;
                }
            }

            consecutiveFailures++;
            if (consecutiveFailures >= 5)
                throw new IOException("Video capture stopped repeatedly. Check the FFmpeg output and encoder selection.");
            await Task.Delay(250, token);
        }
    }

    private async Task<bool> CaptureVideo(bool supportsDda, bool supportsGpuScale, string targetDesktop, int targetRate, CancellationToken token)
    {
        var desktop = (monitorBounds.Width, monitorBounds.Height);
        bool isDefaultDesktop = string.Equals(targetDesktop, "Default", StringComparison.OrdinalIgnoreCase);
        string? explicitDesktop = secureDesktopEnabled ? targetDesktop : null;

        // PadFlash identifies the first changed frame from FFmpeg's pre-scale BGRA mean.
        if (!tracePadFlash && isDefaultDesktop && !subframeFailed && subframeExecutable is { } executable &&
            monitor is { } subframeTarget && !token.IsCancellationRequested)
        {
            await CaptureSubframes(executable, subframeTarget, explicitDesktop, targetRate, token);
            if (token.IsCancellationRequested) return false;
            subframeFailed = true;
            if (rateTest != null)
            {
                rateTest = null;
                targetRate = adaptiveRate!.TargetKbps;
                Interlocked.Exchange(ref pendingRateNotice, EncodeWireBitrate(targetRate));
                mediaReady.Writer.TryWrite(true);
                log("NVENC rate test stopped, restoring normal ABR for FFmpeg.");
            }
            log("NVENC subframe capture stopped; continuing with FFmpeg.");
        }

        if (supportsDda && monitor is { } target && !token.IsCancellationRequested)
        {
            string captureTarget = $"{target.Label}, adapter {target.AdapterIndex}, output {target.OutputIndex}, desktop {targetDesktop}";
            if (centerFocus == CenterFocusMode.Off && !tracePadFlash && isDefaultDesktop && targetSize == desktop && encoder == "nvenc" && target.IsNvidia)
            {
                activeCaptureMode = "ddagrab zero-copy";
                log($"Video capture: DXGI ddagrab zero-copy ({captureTarget})");
                if (await StreamProcess(
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, videoCodec,
                        keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv, ultraLowBitrate: config.UltraLowBitrate, drawMouse: !config.LocalCursor,
                        preferVbr: preferVbr, encodeQuality: encodeQuality),
                    token, firstFrameTimeoutMs: 3000)) return true;
                if (token.IsCancellationRequested) return false;
                log("DXGI zero-copy produced no frames; retrying ddagrab with download.");
            }
            else if (centerFocus == CenterFocusMode.Off && !tracePadFlash && isDefaultDesktop && targetSize != desktop && supportsGpuScale && !gpuScaleDisabled)
            {
                string filterName = VideoCapture.GetGpuScaleFilterName(encoder, target) ?? "gpu";
                activeCaptureMode = $"ddagrab GPU scale ({filterName})";
                log($"Video capture: DXGI ddagrab GPU scale ({filterName}, {captureTarget})");
                if (await StreamProcess(
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, videoCodec,
                        keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv, ultraLowBitrate: config.UltraLowBitrate, drawMouse: !config.LocalCursor,
                        preferVbr: preferVbr, encodeQuality: encodeQuality),
                    token, firstFrameTimeoutMs: 2000)) return true;
                if (token.IsCancellationRequested) return false;
                gpuScaleDisabled = true;
                log($"DXGI GPU scale ({filterName}) produced no frames; falling back to ddagrab with CPU scaling.");
            }

            string cfSuffix = centerFocus == CenterFocusMode.Off ? "" : $" [center-focus:{centerFocus}]";
            activeCaptureMode = (targetSize == desktop ? "ddagrab download" : "ddagrab CPU scale") + cfSuffix;
            log($"Video capture: DXGI ddagrab ({captureTarget}){cfSuffix}");
            if (await StreamProcess(
                VideoCapture.CaptureDda(ffmpeg, encoder, target, false, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, videoCodec,
                    keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv, ultraLowBitrate: config.UltraLowBitrate, drawMouse: !config.LocalCursor,
                    centerFocus: centerFocus, preferVbr: preferVbr, encodeQuality: encodeQuality),
                token, firstFrameTimeoutMs: isDefaultDesktop ? 3000 : 1800)) return true;
            if (token.IsCancellationRequested) return false;
            log($"DXGI ddagrab produced no frames on {targetDesktop}; falling back to gdigrab.");
        }

        if (token.IsCancellationRequested) return false;
        string gdiCfSuffix = centerFocus == CenterFocusMode.Off ? "" : $" [center-focus:{centerFocus}]";
        activeCaptureMode = "gdigrab" + gdiCfSuffix;
        log($"Video capture: gdigrab ({monitorBounds.Width}x{monitorBounds.Height} at {monitorBounds.Left},{monitorBounds.Top}, desktop {targetDesktop}){gdiCfSuffix}");
        return await StreamProcess(
            VideoCapture.CaptureGdi(ffmpeg, encoder, monitorBounds, targetSize, targetFps, targetRate, log, explicitDesktop, videoCodec,
                keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv, ultraLowBitrate: config.UltraLowBitrate, drawMouse: !config.LocalCursor,
                centerFocus: centerFocus, preferVbr: preferVbr, encodeQuality: encodeQuality),
            token, firstFrameTimeoutMs: 0);
    }

    private async Task CaptureSubframes(string executable, DxgiMonitor target, string? desktopName, int targetRate,
        CancellationToken token)
    {
        string codecToken = videoCodec.ToWireToken();
        int argRate = targetRate % 1000 == 0 ? targetRate / 1000 : targetRate;
        string[] arguments = [$"{target.AdapterIndex}", $"{target.OutputIndex}", $"{targetSize.Width}", $"{targetSize.Height}",
            $"{targetFps}", $"{argRate}", codecToken,
            "--gop-frames", $"{VideoCapture.GopFrames(targetFps, keyframeIntervalMs)}"];
        if (preferVbr) arguments = [.. arguments, "--vbr"];
        bool eventCapture = adaptiveRate == null && nvencEventCapture;
        if (eventCapture) arguments = [.. arguments, "--event-capture"];
        if (config.LocalCursor) arguments = [.. arguments, "--hide-cursor"];
        int processId = 0;
        try
        {
            using var process = DesktopProcess.Start(executable, arguments,
                desktopName == null ? null : $"winsta0\\{desktopName}", aboveNormalPriority: true, log);
            processId = process.Id;
            if (traceFrames) log($"NVENC trace: base={subframePicture}");
            Volatile.Write(ref subframeProcessId, processId);
            using var frameCts = CancellationTokenSource.CreateLinkedTokenSource(token);
            frameCts.CancelAfter(TimeSpan.FromSeconds(3));
            using var killRegistration = frameCts.Token.Register(process.Kill);
            dropUntilKeyframe = false;
            bool receivedPicture = false;
            activeCaptureMode = $"DXGI NVENC {codecToken.ToUpperInvariant()} subframe";
            await NvencSubframe.ReadPackets(process.StandardOutput, () => ++subframePicture, async (data, flags) =>
            {
                if (!receivedPicture && (flags & NvencSubframe.Last) != 0)
                {
                    receivedPicture = true;
                    log($"Video capture: {activeCaptureMode} ({target.Label})");
                    RecordCaptureResumed();
                }
                await SendVideo(data, (flags & NvencSubframe.Keyframe) != 0, frameCts.Token,
                    (flags & NvencSubframe.First) != 0);
                frameCts.CancelAfter(TimeSpan.FromSeconds(3));
            }, frameCts.Token);
        }
        catch (Exception ex) when (ex is IOException or OperationCanceledException or System.ComponentModel.Win32Exception)
        {
            if (!token.IsCancellationRequested) log($"NVENC subframe capture: {ex.Message}");
        }
        finally
        {
            Interlocked.CompareExchange(ref subframeProcessId, 0, processId);
        }
    }

    private void RecordCaptureResumed()
    {
        long abrStart = Interlocked.Exchange(ref abrRestartRequestedAt, 0);
        if (abrStart == 0) return;
        long pauseMs = (long)Stopwatch.GetElapsedTime(abrStart).TotalMilliseconds;
        Interlocked.Increment(ref abrRestartSamples);
        Interlocked.Add(ref abrRestartTotalMs, pauseMs);
        long prevMax = Volatile.Read(ref abrRestartMaxMs);
        while (pauseMs > prevMax && Interlocked.CompareExchange(ref abrRestartMaxMs, pauseMs, prevMax) != prevMax)
            prevMax = Volatile.Read(ref abrRestartMaxMs);
        log($"ABR capture restart resumed in {pauseMs} ms.");
    }

    private async Task<bool> StreamProcess(DesktopProcess startedProcess, CancellationToken token, int firstFrameTimeoutMs)
    {
        using var process = startedProcess;
        bool gotFrame = false;
        using var frameCts = CancellationTokenSource.CreateLinkedTokenSource(token);
        if (firstFrameTimeoutMs > 0) frameCts.CancelAfter(firstFrameTimeoutMs);
        using var killRegistration = frameCts.Token.Register(() => process.Kill());

        try
        {
            dropUntilKeyframe = false;
            var pacer = new FfmpegFramePacer(targetFps);
            Func<byte[], bool, ValueTask> onFrame = async (data, isKeyframe) =>
            {
                if (!gotFrame)
                {
                    gotFrame = true;
                    if (firstFrameTimeoutMs > 0) frameCts.CancelAfter(Timeout.Infinite);
                    RecordCaptureResumed();
                }
                await SendVideo(data, isKeyframe, token, pacer: pacer);
            };
            if (videoCodec == VideoCodec.Av1)
                await VideoStreamDemuxer.ReadIvfFrames(process.StandardOutput, onFrame, frameCts.Token);
            else
                await VideoStreamDemuxer.ReadFlvFrames(process.StandardOutput, onFrame, frameCts.Token, videoCodec == VideoCodec.Hevc);
        }
        catch (Exception) when (frameCts.IsCancellationRequested && !token.IsCancellationRequested && !gotFrame)
        {
            return false;
        }
        catch (EndOfStreamException) when (frameCts.IsCancellationRequested)
        {
            return gotFrame;
        }
        catch (IOException) when (frameCts.IsCancellationRequested && !token.IsCancellationRequested)
        {
            return gotFrame;
        }
        finally
        {
            if (!process.HasExited) process.Kill();
            await process.WaitForExitAsync();
        }
        return gotFrame;
    }

    private async ValueTask SendVideo(byte[] frame, bool isKeyframe, CancellationToken token, bool first = true,
        FfmpegFramePacer? pacer = null)
    {
        token.ThrowIfCancellationRequested();
        if (first) Interlocked.Increment(ref ffmpegFrames);

        // A gap makes the rest of the current picture unusable, even if it belongs to a keyframe.
        if (adaptiveRate == null && dropUntilKeyframe && !(first && isKeyframe))
        {
            if (first)
            {
                Interlocked.Increment(ref droppedVideoFrames);
                Interlocked.Increment(ref totalDroppedFrames);
            }
            return;
        }

        var unit = new EncodedUnit(frame, Stopwatch.GetTimestamp(), isKeyframe);
        if (pacer != null) await pacer.WaitAsync(unit.AvailableAt, token);
        if (outgoingVideo.Writer.TryWrite(unit))
        {
            NotifyVideoQueued();
            return;
        }

        Interlocked.Increment(ref videoQueueWaits);
        if (adaptiveRate != null)
        {
            long waitingSince = Stopwatch.GetTimestamp();
            Volatile.Write(ref videoQueueWaitStarted, waitingSince);
            try { await outgoingVideo.Writer.WriteAsync(unit, token); }
            finally
            {
                Interlocked.Add(ref videoQueueWaitTicks, Stopwatch.GetTimestamp() - waitingSince);
                Volatile.Write(ref videoQueueWaitStarted, 0);
            }
            NotifyVideoQueued();
            return;
        }

        if (isKeyframe)
        {
            await outgoingVideo.Writer.WriteAsync(unit, token);
            NotifyVideoQueued();
            return;
        }

        using var waitCts = CancellationTokenSource.CreateLinkedTokenSource(token);
        waitCts.CancelAfter(35);
        try
        {
            await outgoingVideo.Writer.WriteAsync(unit, waitCts.Token);
            NotifyVideoQueued();
        }
        catch (OperationCanceledException) when (!token.IsCancellationRequested)
        {
            // Fixed-bitrate send stalled (~2 frames); drop inter-frames cleanly until the next keyframe
            // (<= 1 s GOP) to bound queueing latency without tearing down the session.
            dropUntilKeyframe = true;
            Interlocked.Increment(ref droppedVideoFrames);
            Interlocked.Increment(ref totalDroppedFrames);
        }
    }

    private void NotifyVideoQueued()
    {
        dropUntilKeyframe = false;
        mediaReady.Writer.TryWrite(true);
    }

    private void SendAudioOrControl(byte kind, byte[] data)
    {
        outgoingAudioAndControl.Writer.TryWrite((kind, data));
        mediaReady.Writer.TryWrite(true);
    }

    private async Task WriteMedia(CancellationToken token)
    {
        Func<ValueTask<bool>> writePriority = () => WriteAudioOrControl(token);
        while (await mediaReady.Reader.WaitToReadAsync(token))
        {
            mediaReady.Reader.TryRead(out _);
            while (!token.IsCancellationRequested)
            {
                int rate = Interlocked.Exchange(ref pendingRateNotice, 0);
                if (rate != 0)
                {
                    var notice = new byte[4];
                    BinaryPrimitives.WriteInt32BigEndian(notice, rate);
                    await WritePacket(Wire.VideoRate, notice, token);
                }
                (int Width, int Height, int Fps)? format;
                lock (pendingFormatLock) { format = pendingFormat; pendingFormat = null; }
                if (format is { } next)
                {
                    // width(2) + height(2) + fps(1) + bitrate(2: Mbps 1..50 or kbps 500..50000).
                    // Sent before the new format's first keyframe so the client
                    // can adapt its expectations (stats, surface rate) and
                    // recreate its decoder / upscale path in time.
                    var bytes = new byte[7];
                    BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(0), (ushort)next.Width);
                    BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(2), (ushort)next.Height);
                    bytes[4] = (byte)next.Fps;
                    int effectiveRate = rateTest != null ? rateTest.Target * 1000 : (adaptiveRate?.TargetKbps ?? bitrateKbps);
                    BinaryPrimitives.WriteUInt16BigEndian(bytes.AsSpan(5), (ushort)EncodeWireBitrate(effectiveRate));
                    await WritePacket(Wire.VideoFormat, bytes, token);
                }
                bool hasAudioOrControl = await writePriority();
                if (outgoingVideo.Reader.TryRead(out var unit))
                {
                    byte[] frame = unit.Data;
                    long started = Stopwatch.GetTimestamp();
                    bool udp = udpMedia?.IsClientReady == true &&
                        await udpMedia.TrySendVideoFrameAsync(frame, writePriority, token);
                    if (!udp) await WritePacket(Wire.Video, frame, token);
                    long finished = Stopwatch.GetTimestamp();
                    Interlocked.Add(ref videoWriteTicks, finished - started);
                    if (traceFrames)
                    {
                        var id = udp ? udpMedia!.LastVideoFrameId : ++tcpUnit;
                        var queueUs = Stopwatch.GetElapsedTime(unit.AvailableAt, started).TotalMicroseconds;
                        var writeUs = Stopwatch.GetElapsedTime(started, finished).TotalMicroseconds;
                        bool fragment = subframeExecutable != null && frame.Length >= 7 && frame[0] == NvencSubframe.Marker;
                        uint picture = fragment ? BinaryPrimitives.ReadUInt32BigEndian(frame.AsSpan(3, 4)) : 0;
                        bool last = !fragment || (frame[1] & NvencSubframe.Last) != 0;
                        int dataShards = udp ? udpMedia!.LastVideoDataShards : 0;
                        int parityShards = udp ? udpMedia!.LastVideoParityShards : 0;
                        int primaryBytes = udp ? udpMedia!.LastVideoPrimaryBytes : frame.Length;
                        int secondaryBytes = udp ? udpMedia!.LastVideoSecondaryBytes : 0;
                        string pathMode = udp ? udpMedia!.LastVideoPathMode : "tcp";
                        log(FormattableString.Invariant($"Video unit: {(udp ? "UDP" : "TCP")} id={id} key={unit.Keyframe} queueUs={queueUs:F0} writeUs={writeUs:F0} picture={picture} last={last} available={unit.AvailableAt} start={started} end={finished} bytes={frame.Length} dataShards={dataShards} parityShards={parityShards} path={pathMode} primaryBytes={primaryBytes} secondaryBytes={secondaryBytes}"));
                    }
                    Interlocked.Add(ref sentVideoBytes, frame.Length);
                    // A fragment adds bytes to throughput but only the last fragment completes a picture.
                    if (subframeExecutable == null || frame[0] != NvencSubframe.Marker || (frame[1] & NvencSubframe.Last) != 0)
                    {
                        Interlocked.Increment(ref sentFrames);
                        Interlocked.Increment(ref totalSentFrames);
                        rateTest?.Sent(finished);
                    }
                }
                else if (!hasAudioOrControl) break;
            }
        }
    }

    private async ValueTask<bool> WriteAudioOrControl(CancellationToken token)
    {
        bool hasAudioOrControl = false;
        for (int i = 0; i < 4 && outgoingAudioAndControl.Reader.TryRead(out var packet); i++)
        {
            hasAudioOrControl = true;
            if (packet.Kind == Wire.Audio && audio.TrySendUdp(packet.Data))
            {
                continue;
            }
            await WritePacket(packet.Kind, packet.Data, token);
        }
        return hasAudioOrControl;
    }

    private async Task WatchVideoThroughput(CancellationToken token)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(2));
        long started = Stopwatch.GetTimestamp();
        bool? wasSlow = null;
        while (await timer.WaitForNextTickAsync(token))
        {
            long now = Stopwatch.GetTimestamp();
            double seconds = Stopwatch.GetElapsedTime(started, now).TotalSeconds;
            started = now;
            long captured = Interlocked.Exchange(ref ffmpegFrames, 0);
            long sent = Interlocked.Exchange(ref sentFrames, 0);
            long dropped = Interlocked.Exchange(ref droppedVideoFrames, 0);
            long bytes = Interlocked.Exchange(ref sentVideoBytes, 0);
            long waits = Interlocked.Exchange(ref videoQueueWaits, 0);
            long writeTicks = Interlocked.Exchange(ref videoWriteTicks, 0);
            double captureFps = captured / seconds;
            double sentMbps = bytes * 0.000008 / seconds;
            var test = rateTest;
            if (test == null) await UpdateVideoRate(captureFps, waits, now, sentMbps, token);
            else if (Volatile.Read(ref subframeProcessId) != 0 && sent > 0)
            {
                log(FormattableString.Invariant($"NVENC rate test: {activeCaptureMode}, target {test.Target} Mbps, sent {sentMbps:F2} Mbps, {sent / seconds:F1} FPS, dropped {dropped}, keyframe requests {Interlocked.Exchange(ref testKeyframeRequests, 0)}."));
                int nextRate = test.Sample();
                if (nextRate != 0) await ApplyBitrate(nextRate * 1000, test, token);
            }
            if (captured == 0 && sent == 0) continue;

            double sentFps = sent / seconds;
            bool slow = sentFps < targetFps * 0.9;
            if (slow || dropped > 0 || wasSlow != slow)
            {
                double writeMs = sent == 0 ? 0 : Stopwatch.GetElapsedTime(0, writeTicks).TotalMilliseconds / sent;
                string droppedNote = dropped > 0 ? $", dropped {dropped}" : "";
                log(FormattableString.Invariant($"Video throughput: FFmpeg {captureFps:F1} FPS, sent {sentFps:F1} FPS, {sentMbps:F1} Mbps, queue waits {waits}{droppedNote}, media write avg {writeMs:F2} ms."));
            }
            wasSlow = slow;
        }
    }

    private async Task UpdateVideoRate(double captureFps, long waits, long now, double sentMbps, CancellationToken token)
    {
        if (adaptiveRate == null) return;
        long waitTicks = Interlocked.Exchange(ref videoQueueWaitTicks, 0);
        long waitingSince = Volatile.Read(ref videoQueueWaitStarted);
        bool sendBlocked = (waits >= 2 && Stopwatch.GetElapsedTime(0, waitTicks).TotalMilliseconds >= 80) ||
            (waitingSince != 0 && waitingSince < now && Stopwatch.GetElapsedTime(waitingSince, now).TotalMilliseconds >= 120);
        long current = Environment.TickCount64;
        var sample = Volatile.Read(ref networkSample);
        if (sample != null && current - sample.RecordedAt > 4_000) sample = null;
        int previous = adaptiveRate.TargetKbps;
        int rate = adaptiveRate.UpdateKbps(current, targetFps, captureFps, sample?.Rtt, sample?.ArrivalFps, sendBlocked, sentMbps, sample?.LostPermille);
        // ApplyTier publishes the final rate and restarts capture itself.
        if (UpdateAdaptiveTier(current, captureFps, sample, sendBlocked, rate != 0)) return;
        if (rate != 0)
        {
            log($"Adaptive video rate: {FormatBitrate(previous)} -> {FormatBitrate(rate)} (RTT {sample?.Rtt.ToString() ?? "–"} ms, send blocked {sendBlocked}).");
            await ApplyBitrate(rate, null, token);
        }
    }

    private async Task ApplyBitrate(int rateKbps, NvencRateTest? test, CancellationToken token)
    {
        int pid = Volatile.Read(ref subframeProcessId);
        bool applied = test?.UseDynamic != false && pid != 0 &&
            await nvencRateControl.TryApply(pid, rateKbps, token, log) &&
            pid == Volatile.Read(ref subframeProcessId);
        // A failed test capture may have restored the normal ABR target while awaiting the helper.
        if (test != null && rateTest == null) return;
        Interlocked.Increment(ref abrChanges);
        Interlocked.Exchange(ref pendingRateNotice, EncodeWireBitrate(rateKbps));
        mediaReady.Writer.TryWrite(true);
        if (test != null)
            log($"NVENC rate test: {FormatBitrate(rateKbps)}, pid {pid}, {(applied ? "reconfigured" : "restart")}.");
        if (applied)
        {
            Interlocked.Increment(ref abrReconfigurations);
            if (test == null) log($"NVENC bitrate reconfigured: {FormatBitrate(rateKbps)}, pid {pid}.");
            return;
        }
        Volatile.Write(ref abrRestartRequestedAt, Stopwatch.GetTimestamp());
        RequestCaptureRestart();
    }

    // Unified adaptive tier (steps 2, 3 and 5). Runs on the same 2 s
    // samples as ABR, with the same congestion signals. A tier change
    // restarts the encoder with the new size/FPS. The client is told the new
    // format before the first keyframe. ABR is re-based to the new tier so it
    // does not keep pushing a bitrate the lower tier cannot use (step 5).
    private bool UpdateAdaptiveTier(long now, double captureFps, NetworkSample? sample, bool sendBlocked, bool rateChanged)
    {
        if (adaptiveTier == null || !adaptiveTier.CanStep) return false;
        int previousIndex = adaptiveTier.Index;
        var next = adaptiveTier.Update(now, targetFps, captureFps, sample?.Rtt, sample?.ArrivalFps, sendBlocked, sample?.LostPermille);
        if (next == null) return false;

        tierBeforeChange = previousIndex;
        noFrameAttemptsAfterTierChange = 0;
        ApplyTier(rateChanged);
        log($"Adaptive tier: {targetSize.Width}x{targetSize.Height} @{targetFps} fps"
            + $" (ceiling {adaptiveTier.Ceiling.Height}p{adaptiveTier.Ceiling.Fps}, RTT {sample?.Rtt.ToString() ?? "–"} ms, dropped {sample?.LostPermille?.ToString() ?? "–"}‰, send blocked {sendBlocked}).");
        return true;
    }

    // Applies the tier controller's current rung: new encode size/FPS,
    // re-based ABR ceiling, VideoFormat notice, encoder restart.
    private void ApplyTier(bool rateChanged = false)
    {
        var tier = adaptiveTier!.Current;
        targetSize = VideoCapture.Fit(monitorBounds.Width, monitorBounds.Height, tier.Height);
        targetFps = tier.Fps;
        int ceiling = adaptiveTier.CurrentBitrateCeilingKbps();
        if (adaptiveRate != null && (rateChanged || adaptiveRate.MaximumKbps != ceiling))
        {
            adaptiveRate.SetMaximumKbps(ceiling);
            Interlocked.Exchange(ref pendingRateNotice, EncodeWireBitrate(adaptiveRate.TargetKbps));
        }
        Interlocked.Increment(ref abrChanges);
        Interlocked.Increment(ref tierChanges);
        Volatile.Write(ref abrRestartRequestedAt, Stopwatch.GetTimestamp());
        lock (pendingFormatLock) { pendingFormat = (targetSize.Width, targetSize.Height, targetFps); }
        mediaReady.Writer.TryWrite(true);
        RequestCaptureRestart();
    }

    private void LogSessionSummary()
    {
        if (rateTest is { } test) log(test.Summary());
        double seconds = Stopwatch.GetElapsedTime(sessionStartedTick).TotalSeconds;
        if (seconds < 2.0) return;
        long sent = Volatile.Read(ref totalSentFrames);
        long dropped = Volatile.Read(ref totalDroppedFrames);
        double avgFps = sent / seconds;
        int changes = Volatile.Read(ref abrChanges);
        int tierChangeCount = Volatile.Read(ref tierChanges);
        int samples = Volatile.Read(ref abrRestartSamples);
        long avgRestart = samples > 0 ? Volatile.Read(ref abrRestartTotalMs) / samples : 0;
        long maxRestart = Volatile.Read(ref abrRestartMaxMs);
        string abrNote = changes > 0 ? $", ABR {changes}" : "";
        int reconfigured = Volatile.Read(ref abrReconfigurations);
        if (reconfigured > 0) abrNote += $", NVENC reconfigured {reconfigured}";
        if (samples > 0) abrNote += $" (restart avg {avgRestart}ms / max {maxRestart}ms)";
        if (tierChangeCount > 0) abrNote += $", tier {tierChangeCount} (now {targetSize.Width}x{targetSize.Height} @{targetFps})";
        log(FormattableString.Invariant($"Session summary: {(int)seconds}s, {activeCaptureMode}, avg {avgFps:F1} FPS, sent {sent}, dropped {dropped}{abrNote}."));
    }

    private async Task WritePacket(byte kind, byte[] data, CancellationToken token)
    {
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
        deadline.CancelAfter(TimeSpan.FromSeconds(2));
        await Wire.Write(stream, kind, data, deadline.Token);
    }

    private async Task WatchDesktop(CancellationToken token)
    {
        long nextBoundsCheck = 0;
        while (true)
        {
            string? observed = WindowsInput.GetInputDesktopName();
            if (secureDesktopEnabled)
            {
                if (observed != null && !string.Equals(observed, currentDesktop, StringComparison.OrdinalIgnoreCase))
                {
                    log($"Input desktop switched: {currentDesktop} -> {observed}");
                    currentDesktop = observed;
                    input.Release();
                    RequestCaptureRestart();
                }
            }
            else
            {
                bool isDefault = string.Equals(observed, "Default", StringComparison.OrdinalIgnoreCase);
                if (!isDefault && !videoPaused)
                {
                    log("Windows switched to secure desktop (UAC/lock). Pausing video until desktop returns.");
                    videoPaused = true;
                    input.Release();
                    RequestCaptureRestart();
                }
                else if (isDefault && videoPaused)
                {
                    log("Returned to Default desktop. Resuming video capture.");
                    currentDesktop = "Default";
                    videoPaused = false;
                    RequestCaptureRestart();
                }
            }

            long now = Environment.TickCount64;
            if (now >= nextBoundsCheck && string.Equals(observed, "Default", StringComparison.OrdinalIgnoreCase))
            {
                nextBoundsCheck = now + 500;
                if (monitor != null)
                {
                    if (!DxgiDisplay.TryGetMonitorBounds(monitor.DeviceName, out var current)
                        || current.Width != monitorBounds.Width || current.Height != monitorBounds.Height
                        || current.Left != monitorBounds.Left || current.Top != monitorBounds.Top)
                        throw new IOException("Display layout or resolution changed. Reconnect to resume.");
                }
                else if (WindowsInput.DesktopBounds() != (monitorBounds.Width, monitorBounds.Height))
                {
                    throw new IOException("Display resolution changed. Reconnect to resume.");
                }
            }

            await Task.Delay(secureDesktopEnabled ? 150 : 250, token);
        }
    }

    // UDP input handler, called on the UDP media receive thread. Only absolute
    // pointer input (mode 0/1) is accepted over UDP; it goes through the same
    // thread-safe input queue as the TCP path. Gamepad and keyboard stay on TCP
    // because they need the input router's state. The lock-screen check is not bypassed.
    private void DispatchUdpInput(byte kind, byte[] data)
    {
        if (kind != Wire.Pointer || data.Length != 8 || data[0] > 1 || data[1] > 2) return;
        if (inputRouter.IsBlockedByLockScreen()) return;
        input.Update(data[0], data[1], BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(2)),
            BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(4)), BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(6)),
            monitorBounds);
    }

    private async Task ReadInput(CancellationToken token)
    {
        var router = inputRouter;
        using var deadline = new CancellationTokenSource();
        using var cancelRegistration = token.Register(static state => ((CancellationTokenSource)state!).Cancel(), deadline);
        while (!token.IsCancellationRequested)
        {
            if (!deadline.TryReset()) throw new OperationCanceledException(token);
            deadline.CancelAfter(TimeSpan.FromSeconds(5));
            var (kind, data) = await Wire.Read(stream, 64, deadline.Token);
            long received = tracePadFlash ? Stopwatch.GetTimestamp() : 0;
            if (kind == Wire.Ping && data.Length == 8)
            {
                if (tracePadFlash) log($"sync,{BinaryPrimitives.ReadInt64BigEndian(data)},{received}");
                if (gamepadLease != null) await gamepadLease.Gamepad.ReleaseIfStaleAsync(deadline.Token);
                SendAudioOrControl(Wire.Pong, data);
                continue;
            }
            if (kind == Wire.ProbeRequest && probeOnly && udpMedia != null)
            {
                var request = NetworkProbe.Request.Parse(data);
                if (Interlocked.Exchange(ref probeRunning, 1) == 0)
                {
                    _ = Task.Run(async () =>
                    {
                        try
                        {
                            await NetworkProbe.RunAsync(udpMedia, SendAudioOrControl, request, log, token);
                        }
                        catch (OperationCanceledException) { }
                        catch (Exception ex) { log($"回線診断エラー：{ex.Message}"); }
                        finally { Interlocked.Exchange(ref probeRunning, 0); }
                    }, token);
                }
                continue;
            }
            // NetworkFeedback: rtt(4) + arrivalFps(4) [+ lostPermille(4) + recoveredPermille(4)].
            // Old clients send 8 bytes; new clients send 16. Accept both.
            // lostPermille (frames lost after FEC and retransmit, per 1000)
            // is kept in the sample so the adaptive tier can treat dropped
            // frames as congestion; it is null for 8-byte feedback.
            if (kind == Wire.NetworkFeedback && data.Length is 8 or 16 &&
                (adaptiveRate != null || udpMedia != null))
            {
                int rtt = BinaryPrimitives.ReadInt32BigEndian(data);
                int arrivalFps = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(4));
                int? lostPermille = null;
                if (data.Length == 16 && udpMedia != null)
                {
                    int lp = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(8));
                    int recoveredPermille = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(12));
                    if (lp is >= 0 and <= 1000 && recoveredPermille is >= 0 and <= 1000)
                    {
                        lostPermille = lp;
                        int groupSize = adaptiveFec.Update(Environment.TickCount64, lp, recoveredPermille);
                        if (groupSize != 0)
                        {
                            udpMedia.SetFecGroupSize(groupSize);
                            log($"適応型FEC：グループサイズを {groupSize} に変更しました（ロス {lp / 10.0:F1}%、FEC回復 {recoveredPermille / 10.0:F1}%）");
                        }
                    }
                }
                if (rtt is >= 0 and <= 5_000 && arrivalFps is >= 0 and <= 240)
                    Volatile.Write(ref networkSample, new(rtt, arrivalFps, Environment.TickCount64, lostPermille));
                continue;
            }
            if (kind == Wire.KeyframeRequest && data.Length == 0)
            {
                if (rateTest != null) Interlocked.Increment(ref testKeyframeRequests);
                RequestSubframeKeyframe();
                continue;
            }
            // Selective retransmission: frameId(4) + shardCount(1) + shardIndex(2) each.
            if (kind == Wire.RetransmitRequest && data.Length >= 5 && udpMedia != null)
            {
                int shardCount = data[4];
                if (data.Length == 5 + shardCount * 2 && shardCount is >= 1 and <= 16)
                {
                    uint frameId = BinaryPrimitives.ReadUInt32BigEndian(data);
                    for (int i = 0; i < shardCount; i++)
                    {
                        int shardIndex = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(5 + i * 2, 2));
                        udpMedia.TryResendShard(frameId, shardIndex);
                    }
                }
                continue;
            }
            if (router.IsBlockedByLockScreen()) continue;
            if (kind == Wire.Pointer && data.Length == 8 && data[0] <= 1 && data[1] <= 2)
            {
                input.Update(data[0], data[1], BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(2)),
                    BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(4)), BinaryPrimitives.ReadInt16BigEndian(data.AsSpan(6)),
                    monitorBounds);
            }
            else if (!await router.TryDispatchCommonAsync(kind, data, deadline.Token))
            {
                throw new IOException("Invalid control message.");
            }
            if (tracePadFlash && kind == Wire.Gamepad && data.Length == 9)
                log($"pad,{data[0] & 1},{received},{Stopwatch.GetTimestamp()}");
        }
    }

    private void RequestSubframeKeyframe()
    {
        int pid = Volatile.Read(ref subframeProcessId);
        long now = Environment.TickCount64;
        if (pid == 0 || now < nextSubframeKeyframeRequest) return;
        nextSubframeKeyframeRequest = now + keyframeThrottleMs;
        try
        {
            if (!EventWaitHandle.TryOpenExisting($@"Local\PocketFitNvencKeyframe.{pid}", out var keyframe)) return;
            using (keyframe) keyframe.Set();
        }
        catch (UnauthorizedAccessException)
        {
            // The periodic keyframe also handles helpers that do not share the host's event namespace.
        }
    }

    private void OnRumbleChanged(byte left, byte right)
    {
        if (rumbleThrottle.ShouldSend(left, right)) SendAudioOrControl(Wire.Rumble, [left, right]);
    }

    public async ValueTask DisposeAsync()
    {
        gamepadLease?.Dispose();
        gamepadLease = null;
        await audio.DisposeAsync();
        input.Dispose();
        lock (captureGate) captureRestart.Dispose();
    }
}
