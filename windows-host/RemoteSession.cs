using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading.Channels;
using NAudio.Wave;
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
    bool PreferLargeVbv = false);

internal sealed class RemoteSession(Stream stream, RemoteSessionConfig config,
    SharedVirtualGamepad sharedGamepad, Action<string> log, UdpMediaSession? udpMedia = null) : IAsyncDisposable
{
    private readonly bool secureDesktopEnabled = config.AllowSecureDesktop && WindowsInput.IsRunningAsSystem();
    private readonly WindowsInput input = new(config.AllowSecureDesktop && WindowsInput.IsRunningAsSystem());
    private readonly Channel<byte[]> outgoingVideo = Channel.CreateBounded<byte[]>(1);
    private readonly Channel<(byte Kind, byte[] Data)> outgoingAudioAndControl = Channel.CreateBounded<(byte, byte[])>(new BoundedChannelOptions(32)
    {
        FullMode = BoundedChannelFullMode.DropOldest
    });
    private readonly Channel<bool> mediaReady = Channel.CreateBounded<bool>(1);
    private readonly AdaptiveVideoRate? adaptiveRate = config.AdaptiveBitrate ? new(config.Bitrate,
        ServiceSettings.AbrMinMbpsRange.Clamp(config.Tuning.AbrMinMbps),
        ServiceSettings.AbrRecoveryDelayMsRange.Clamp(config.Tuning.AbrRecoveryDelayMs)) : null;
    private readonly int keyframeThrottleMs = ServiceSettings.KeyframeThrottleMsRange.Clamp(config.Tuning.KeyframeThrottleMs);
    private readonly int keyframeIntervalMs = ServiceSettings.KeyframeIntervalMsRange.Clamp(config.Tuning.KeyframeIntervalMs);
    private readonly bool largeVbv = config.PreferLargeVbv;
    private readonly bool nvencEventCapture = config.Tuning.NvencEventCapture ??
        (Environment.GetEnvironmentVariable("POCKETFIT_NVENC_EVENT_CAPTURE") == "1");
    private readonly GamepadTiming gamepadTiming = config.Tuning.ResolveGamepadTiming();
    private readonly string? subframeExecutable = config.PreferSubframes &&
        config.Encoder == "nvenc" && config.Monitor?.IsNvidia == true ? NvencSubframe.FindExecutable() : null;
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
    private long nextSubframeKeyframeRequest;
    private AudioRedirectSession? audioRedirect;
    private WasapiRecorder? capture;
    private OpusAudioEncoder? opusEncoder;
    private PcmAudioFramer? pcmFramer;
    private bool udpPcmActive;
    private VirtualGamepadLease? gamepadLease;
    private bool gamepadChecked;
    private long ffmpegFrames, sentFrames, droppedVideoFrames, sentVideoBytes, videoQueueWaits, videoWriteTicks;
    private long totalSentFrames, totalDroppedFrames;
    private int abrChanges, abrRestartSamples;
    private long abrRestartRequestedAt, abrRestartTotalMs, abrRestartMaxMs;
    private long videoQueueWaitTicks, videoQueueWaitStarted;
    private int pendingRateNotice;
    private NetworkSample? networkSample;

    private string ffmpeg => config.Ffmpeg;
    private string encoder => config.Encoder;
    private DxgiMonitor? monitor => config.Monitor;
    private (int Left, int Top, int Width, int Height) monitorBounds => config.MonitorBounds;
    private (int Width, int Height) size => config.Size;
    private int fps => config.Fps;
    private int bitrate => config.Bitrate;
    private bool mutePcSpeaker => config.MutePcSpeaker;
    private bool eagerVirtualInput => config.EagerVirtualInput;
    private int monitorCount => config.MonitorCount;
    private int activeMonitorIndex => config.ActiveMonitorIndex;
    private VideoCodec videoCodec => config.VideoCodec;
    private bool opusAudio => config.OpusAudio;
    private bool supportsRumble => config.SupportsRumble;

    private sealed record NetworkSample(int Rtt, int ArrivalFps, long RecordedAt);

    private IVirtualGamepad? EnsureVirtualGamepad()
    {
        if (!gamepadChecked)
        {
            gamepadChecked = true;
            gamepadLease = sharedGamepad.Acquire();
            if (gamepadLease != null) log($"Stream input virtual gamepad ready ({gamepadLease.Gamepad.BackendName})");
        }
        return gamepadLease?.Gamepad;
    }

    public async Task Run(CancellationToken shutdown)
    {
        using var stop = CancellationTokenSource.CreateLinkedTokenSource(shutdown);
        if (eagerVirtualInput) EnsureVirtualGamepad();
        var (audioRate, channels) = StartAudio();
        string mediaSettings = $"{size.Width}\n{size.Height}\n{audioRate}\n{channels}\n{fps}\n{monitorCount}\n{activeMonitorIndex}";
        var readyFeatures = new List<string>();
        if (adaptiveRate != null) readyFeatures.Add("abr");
        if (opusAudio && opusEncoder != null)
        {
            readyFeatures.Add("opus");
            if (opusEncoder.FrameDurationMs == 5) readyFeatures.Add("opus5");
        }
        else if (udpPcmActive)
        {
            readyFeatures.Add("udppcm");
        }
        if (supportsRumble) readyFeatures.Add("rumble");
        // This token permits fragments. Whole H.264 pictures can still follow if capture falls back to FFmpeg.
        if (subframeExecutable != null) readyFeatures.Add("subframe");
        if (udpMedia?.AltHostIp != null) readyFeatures.Add($"altudp={udpMedia.AltHostIp}");
        if (udpMedia?.FecSplit == true) readyFeatures.Add("fecsplit");
        if (udpMedia != null) readyFeatures.Add(udpMedia.FormatReadyToken());
        if (videoCodec != VideoCodec.H264 || readyFeatures.Count > 0)
        {
            mediaSettings += $"\n{videoCodec.ToWireToken()}";
            if (readyFeatures.Count > 0) mediaSettings += "\n" + string.Join('+', readyFeatures);
        }
        await Wire.Write(stream, Wire.Ready, Encoding.UTF8.GetBytes(mediaSettings), stop.Token);

        if (supportsRumble) sharedGamepad.RumbleChanged += OnRumbleChanged;
        var taskList = new List<Task>
        {
            ReadInput(stop.Token),
            WatchDesktop(stop.Token),
            WriteMedia(stop.Token),
            RunVideo(stop.Token),
            WatchVideoThroughput(stop.Token)
        };
        if (udpMedia != null) taskList.Add(udpMedia.ListenForPeerAsync(stop.Token));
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
            LogSessionSummary();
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
            int targetRate = adaptiveRate?.Target ?? bitrate;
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
                await Task.Delay(150, token);
                continue;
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

        if (isDefaultDesktop && !subframeFailed && subframeExecutable is { } executable &&
            monitor is { } subframeTarget && !token.IsCancellationRequested)
        {
            await CaptureSubframes(executable, subframeTarget, explicitDesktop, targetRate, token);
            if (token.IsCancellationRequested) return false;
            subframeFailed = true;
            log("NVENC subframe capture stopped; continuing with FFmpeg.");
        }

        if (supportsDda && monitor is { } target && !token.IsCancellationRequested)
        {
            string captureTarget = $"{target.Label}, adapter {target.AdapterIndex}, output {target.OutputIndex}, desktop {targetDesktop}";
            if (isDefaultDesktop && size == desktop && encoder == "nvenc" && target.IsNvidia)
            {
                activeCaptureMode = "ddagrab zero-copy";
                log($"Video capture: DXGI ddagrab zero-copy ({captureTarget})");
                if (await StreamProcess(
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, size, fps, targetRate, log, explicitDesktop, videoCodec,
                        keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv),
                    token, firstFrameTimeoutMs: 3000)) return true;
                if (token.IsCancellationRequested) return false;
                log("DXGI zero-copy produced no frames; retrying ddagrab with download.");
            }
            else if (isDefaultDesktop && size != desktop && supportsGpuScale && !gpuScaleDisabled)
            {
                string filterName = VideoCapture.GetGpuScaleFilterName(encoder, target) ?? "gpu";
                activeCaptureMode = $"ddagrab GPU scale ({filterName})";
                log($"Video capture: DXGI ddagrab GPU scale ({filterName}, {captureTarget})");
                if (await StreamProcess(
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, size, fps, targetRate, log, explicitDesktop, videoCodec,
                        keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv),
                    token, firstFrameTimeoutMs: 2000)) return true;
                if (token.IsCancellationRequested) return false;
                gpuScaleDisabled = true;
                log($"DXGI GPU scale ({filterName}) produced no frames; falling back to ddagrab with CPU scaling.");
            }

            activeCaptureMode = size == desktop ? "ddagrab download" : "ddagrab CPU scale";
            log($"Video capture: DXGI ddagrab ({captureTarget})");
            if (await StreamProcess(
                VideoCapture.CaptureDda(ffmpeg, encoder, target, false, desktop, size, fps, targetRate, log, explicitDesktop, videoCodec,
                    keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv),
                token, firstFrameTimeoutMs: isDefaultDesktop ? 3000 : 1800)) return true;
            if (token.IsCancellationRequested) return false;
            log($"DXGI ddagrab produced no frames on {targetDesktop}; falling back to gdigrab.");
        }

        if (token.IsCancellationRequested) return false;
        activeCaptureMode = "gdigrab";
        log($"Video capture: gdigrab ({monitorBounds.Width}x{monitorBounds.Height} at {monitorBounds.Left},{monitorBounds.Top}, desktop {targetDesktop})");
        return await StreamProcess(
            VideoCapture.CaptureGdi(ffmpeg, encoder, monitorBounds, size, fps, targetRate, log, explicitDesktop, videoCodec,
                keyframeIntervalMs: keyframeIntervalMs, largeVbv: largeVbv),
            token, firstFrameTimeoutMs: 0);
    }

    private async Task CaptureSubframes(string executable, DxgiMonitor target, string? desktopName, int targetRate,
        CancellationToken token)
    {
        string codecToken = videoCodec.ToWireToken();
        string[] arguments = [$"{target.AdapterIndex}", $"{target.OutputIndex}", $"{size.Width}", $"{size.Height}",
            $"{fps}", $"{targetRate}", codecToken,
            "--gop-frames", $"{VideoCapture.GopFrames(fps, keyframeIntervalMs)}"];
        bool eventCapture = adaptiveRate == null && nvencEventCapture;
        if (eventCapture) arguments = [.. arguments, "--event-capture"];
        int processId = 0;
        try
        {
            using var process = DesktopProcess.Start(executable, arguments,
                desktopName == null ? null : $"winsta0\\{desktopName}", aboveNormalPriority: true, log);
            processId = process.Id;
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
            Func<byte[], bool, ValueTask> onFrame = async (data, isKeyframe) =>
            {
                if (!gotFrame)
                {
                    gotFrame = true;
                    if (firstFrameTimeoutMs > 0) frameCts.CancelAfter(Timeout.Infinite);
                    RecordCaptureResumed();
                }
                await SendVideo(data, isKeyframe, token);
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

    private (int Rate, int Channels) StartAudio()
    {
        try
        {
            if (mutePcSpeaker) audioRedirect = AudioRouting.TryMutePcSpeakers(log);
            bool useOpus5 = opusAudio && config.Opus5Ms;
            udpPcmActive = !opusAudio && config.UdpPcmAudio && udpMedia != null;
            if (opusAudio)
            {
                opusEncoder = new OpusAudioEncoder(useOpus5 ? 5 : 10);
            }
            else
            {
                pcmFramer = new PcmAudioFramer();
            }
            int bufferMs = (udpPcmActive || useOpus5 || !opusAudio) ? 5 : 10;
            capture = BuildAudioCapture(bufferMs);
            capture.DataAvailable += (buffer, _, _, _) =>
            {
                if (buffer.IsEmpty) return;
                if (opusEncoder is { } enc)
                {
                    // Opus (~80 B / 5 ms or ~160 B / 10 ms) rides UDP (and UDP×2 dual-path) directly from the
                    // capture callback so video frame pacing cannot stall audio; falls back to TLS/TCP otherwise.
                    enc.EncodePcm(buffer, packet =>
                    {
                        if (udpMedia?.IsClientReady == true && udpMedia.TrySendAudioPacket(packet)) return;
                        SendAudioOrControl(Wire.Audio, packet);
                    });
                }
                else if (pcmFramer is { } framer)
                {
                    // Slice 48 kHz stereo PCM into 5 ms (960 B) packets for low-latency UDP×2 or USB/TCP delivery.
                    framer.Slice(buffer, slice =>
                    {
                        if (udpPcmActive && udpMedia?.IsClientReady == true && udpMedia.TrySendAudioPacket(slice)) return;
                        SendAudioOrControl(Wire.Audio, slice.ToArray());
                    });
                }
            };
            capture.RecordingStopped += (_, e) =>
            {
                if (e.Exception != null) log($"Audio stopped: {e.Exception.Message}");
            };
            capture.StartRecording();
            return (48000, 2);
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or ArgumentException)
        {
            capture?.Dispose();
            capture = null;
            opusEncoder?.Dispose();
            opusEncoder = null;
            pcmFramer = null;
            udpPcmActive = false;
            audioRedirect?.Dispose();
            audioRedirect = null;
            log($"Audio unavailable: {ex.Message}");
            return (0, 0);
        }
    }

    private WasapiRecorder BuildAudioCapture(int bufferMs)
    {
        try
        {
            var builder = new WasapiRecorderBuilder().WithLoopbackCapture()
                .WithEventSync()
                .WithMmcssThreadPriority("Pro Audio")
                .WithFormat(new WaveFormat(48000, 16, 2))
                .WithBufferLength(bufferMs);
            if (audioRedirect != null) builder = builder.WithDevice(audioRedirect.SinkDevice);
            return builder.Build();
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or ArgumentException or NotSupportedException)
        {
            log($"Low-latency WASAPI capture fallback ({ex.Message}); retrying default loopback.");
            var fallback = new WasapiRecorderBuilder().WithLoopbackCapture()
                .WithFormat(new WaveFormat(48000, 16, 2))
                .WithBufferLength(Math.Max(10, bufferMs));
            if (audioRedirect != null) fallback = fallback.WithDevice(audioRedirect.SinkDevice);
            return fallback.Build();
        }
    }

    private async ValueTask SendVideo(byte[] frame, bool isKeyframe, CancellationToken token, bool first = true)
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

        if (outgoingVideo.Writer.TryWrite(frame))
        {
            NotifyVideoQueued();
            return;
        }

        Interlocked.Increment(ref videoQueueWaits);
        if (adaptiveRate != null)
        {
            long waitingSince = Stopwatch.GetTimestamp();
            Volatile.Write(ref videoQueueWaitStarted, waitingSince);
            try { await outgoingVideo.Writer.WriteAsync(frame, token); }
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
            await outgoingVideo.Writer.WriteAsync(frame, token);
            NotifyVideoQueued();
            return;
        }

        using var waitCts = CancellationTokenSource.CreateLinkedTokenSource(token);
        waitCts.CancelAfter(35);
        try
        {
            await outgoingVideo.Writer.WriteAsync(frame, waitCts.Token);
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
                bool hasAudioOrControl = await writePriority();
                if (outgoingVideo.Reader.TryRead(out var frame))
                {
                    long started = Stopwatch.GetTimestamp();
                    if (udpMedia?.IsClientReady != true || !await udpMedia.TrySendVideoFrameAsync(frame, writePriority, token))
                    {
                        await WritePacket(Wire.Video, frame, token);
                    }
                    Interlocked.Add(ref videoWriteTicks, Stopwatch.GetTimestamp() - started);
                    Interlocked.Add(ref sentVideoBytes, frame.Length);
                    // A fragment adds bytes to throughput but only the last fragment completes a picture.
                    if (subframeExecutable == null || frame[0] != NvencSubframe.Marker || (frame[1] & NvencSubframe.Last) != 0)
                    {
                        Interlocked.Increment(ref sentFrames);
                        Interlocked.Increment(ref totalSentFrames);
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
            if (packet.Kind == Wire.Audio && (opusAudio || udpPcmActive) && udpMedia?.IsClientReady == true
                && udpMedia.TrySendAudioPacket(packet.Data))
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
            UpdateVideoRate(captureFps, waits, now, sentMbps);
            if (captured == 0 && sent == 0) continue;

            double sentFps = sent / seconds;
            bool slow = sentFps < fps * 0.9;
            if (slow || dropped > 0 || wasSlow != slow)
            {
                double writeMs = sent == 0 ? 0 : Stopwatch.GetElapsedTime(0, writeTicks).TotalMilliseconds / sent;
                string droppedNote = dropped > 0 ? $", dropped {dropped}" : "";
                log(FormattableString.Invariant($"Video throughput: FFmpeg {captureFps:F1} FPS, sent {sentFps:F1} FPS, {sentMbps:F1} Mbps, queue waits {waits}{droppedNote}, TLS write avg {writeMs:F2} ms."));
            }
            wasSlow = slow;
        }
    }

    private void UpdateVideoRate(double captureFps, long waits, long now, double sentMbps)
    {
        if (adaptiveRate == null) return;
        long waitTicks = Interlocked.Exchange(ref videoQueueWaitTicks, 0);
        long waitingSince = Volatile.Read(ref videoQueueWaitStarted);
        bool sendBlocked = (waits >= 2 && Stopwatch.GetElapsedTime(0, waitTicks).TotalMilliseconds >= 80) ||
            (waitingSince != 0 && waitingSince < now && Stopwatch.GetElapsedTime(waitingSince, now).TotalMilliseconds >= 120);
        long current = Environment.TickCount64;
        var sample = Volatile.Read(ref networkSample);
        if (sample != null && current - sample.RecordedAt > 4_000) sample = null;
        int previous = adaptiveRate.Target;
        int rate = adaptiveRate.Update(current, fps, captureFps, sample?.Rtt, sample?.ArrivalFps, sendBlocked, sentMbps);
        if (rate == 0) return;

        Interlocked.Increment(ref abrChanges);
        Volatile.Write(ref abrRestartRequestedAt, Stopwatch.GetTimestamp());
        log($"Adaptive video rate: {previous} -> {rate} Mbps (RTT {sample?.Rtt.ToString() ?? "–"} ms, send blocked {sendBlocked}).");
        Interlocked.Exchange(ref pendingRateNotice, rate);
        mediaReady.Writer.TryWrite(true);
        RequestCaptureRestart();
    }

    private void LogSessionSummary()
    {
        double seconds = Stopwatch.GetElapsedTime(sessionStartedTick).TotalSeconds;
        if (seconds < 2.0) return;
        long sent = Volatile.Read(ref totalSentFrames);
        long dropped = Volatile.Read(ref totalDroppedFrames);
        double avgFps = sent / seconds;
        int changes = Volatile.Read(ref abrChanges);
        int samples = Volatile.Read(ref abrRestartSamples);
        long avgRestart = samples > 0 ? Volatile.Read(ref abrRestartTotalMs) / samples : 0;
        long maxRestart = Volatile.Read(ref abrRestartMaxMs);
        string abrNote = changes > 0 ? $", ABR {changes} (restart avg {avgRestart}ms / max {maxRestart}ms)" : "";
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

    private async Task ReadInput(CancellationToken token)
    {
        var router = new InputRouter(input, EnsureVirtualGamepad, secureDesktopEnabled, gamepadTiming);
        using var deadline = new CancellationTokenSource();
        using var cancelRegistration = token.Register(static state => ((CancellationTokenSource)state!).Cancel(), deadline);
        while (!token.IsCancellationRequested)
        {
            if (!deadline.TryReset()) throw new OperationCanceledException(token);
            deadline.CancelAfter(TimeSpan.FromSeconds(5));
            var (kind, data) = await Wire.Read(stream, 10, deadline.Token);
            if (kind == Wire.Ping && data.Length == 8)
            {
                if (gamepadLease != null) await gamepadLease.Gamepad.ReleaseIfStaleAsync(deadline.Token);
                SendAudioOrControl(Wire.Pong, data);
                continue;
            }
            if (kind == Wire.NetworkFeedback && data.Length == 8 && adaptiveRate != null)
            {
                int rtt = BinaryPrimitives.ReadInt32BigEndian(data);
                int arrivalFps = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(4));
                if (rtt is >= 0 and <= 5_000 && arrivalFps is >= 0 and <= 240)
                    Volatile.Write(ref networkSample, new(rtt, arrivalFps, Environment.TickCount64));
                continue;
            }
            if (kind == Wire.KeyframeRequest && data.Length == 0)
            {
                RequestSubframeKeyframe();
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
        if (capture != null) await capture.DisposeAsync();
        opusEncoder?.Dispose();
        opusEncoder = null;
        audioRedirect?.Dispose();
        audioRedirect = null;
        input.Dispose();
        lock (captureGate) captureRestart.Dispose();
    }
}
