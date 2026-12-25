using System.Diagnostics;
using PocketFit.Hosting;

internal sealed partial class RemoteSession
{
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

        var encodeOptions = new VideoEncodeOptions(
            Codec: videoCodec,
            KeyframeIntervalMs: keyframeIntervalMs,
            LargeVbv: largeVbv,
            UltraLowBitrate: config.UltraLowBitrate,
            DrawMouse: !config.LocalCursor,
            CenterFocus: centerFocus,
            PreferVbr: preferVbr,
            EncodeQuality: encodeQuality);

        if (supportsDda && monitor is { } target && !token.IsCancellationRequested)
        {
            string captureTarget = $"{target.Label}, adapter {target.AdapterIndex}, output {target.OutputIndex}, desktop {targetDesktop}";
            if (centerFocus == CenterFocusMode.Off && !tracePadFlash && isDefaultDesktop && targetSize == desktop && encoder == "nvenc" && target.IsNvidia)
            {
                activeCaptureMode = "ddagrab zero-copy";
                log($"Video capture: DXGI ddagrab zero-copy ({captureTarget})");
                if (await StreamProcess(
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, encodeOptions),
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
                    VideoCapture.CaptureDda(ffmpeg, encoder, target, true, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, encodeOptions),
                    token, firstFrameTimeoutMs: 2000)) return true;
                if (token.IsCancellationRequested) return false;
                gpuScaleDisabled = true;
                log($"DXGI GPU scale ({filterName}) produced no frames; falling back to ddagrab with CPU scaling.");
            }

            string cfSuffix = centerFocus == CenterFocusMode.Off ? "" : $" [center-focus:{centerFocus}]";
            activeCaptureMode = (targetSize == desktop ? "ddagrab download" : "ddagrab CPU scale") + cfSuffix;
            log($"Video capture: DXGI ddagrab ({captureTarget}){cfSuffix}");
            if (await StreamProcess(
                VideoCapture.CaptureDda(ffmpeg, encoder, target, false, desktop, targetSize, targetFps, targetRate, log, explicitDesktop, encodeOptions),
                token, firstFrameTimeoutMs: isDefaultDesktop ? 3000 : 1800)) return true;
            if (token.IsCancellationRequested) return false;
            log($"DXGI ddagrab produced no frames on {targetDesktop}; falling back to gdigrab.");
        }

        if (token.IsCancellationRequested) return false;
        string gdiCfSuffix = centerFocus == CenterFocusMode.Off ? "" : $" [center-focus:{centerFocus}]";
        activeCaptureMode = "gdigrab" + gdiCfSuffix;
        log($"Video capture: gdigrab ({monitorBounds.Width}x{monitorBounds.Height} at {monitorBounds.Left},{monitorBounds.Top}, desktop {targetDesktop}){gdiCfSuffix}");
        return await StreamProcess(
            VideoCapture.CaptureGdi(ffmpeg, encoder, monitorBounds, targetSize, targetFps, targetRate, log, explicitDesktop, encodeOptions),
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
}
