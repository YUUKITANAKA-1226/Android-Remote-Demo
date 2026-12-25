using System.Runtime.InteropServices;
using NAudio.Wave;

namespace PocketFit.Hosting;

// Owns the loopback device, codec and temporary speaker routing for one session.
// The session writer retains ordering and backpressure for queued packets.
internal sealed class SessionAudio(bool mutePcSpeaker, bool opusAudio, bool opus5Ms,
    bool udpPcmAudio, UdpMediaSession? udpMedia, Action<string> log, bool ultraLowBitrate = false,
    int opusBitrateKbps = 0) : IAsyncDisposable
{
    private AudioRedirectSession? audioRedirect;
    private WasapiRecorder? capture;
    private OpusAudioEncoder? opusEncoder;
    private PcmAudioFramer? pcmFramer;
    private bool udpPcmActive;

    public void AppendReadyFeatures(List<string> readyFeatures)
    {
        if (opusAudio && opusEncoder != null)
        {
            readyFeatures.Add("opus");
            if (opusEncoder.FrameDurationMs == 5) readyFeatures.Add("opus5");
        }
        else if (udpPcmActive)
        {
            readyFeatures.Add("udppcm");
        }
    }

    // Called both on capture and when draining packets queued before UDP was ready.
    public bool TrySendUdp(ReadOnlySpan<byte> packet) =>
        (opusAudio || udpPcmActive) && udpMedia?.IsClientReady == true && udpMedia.TrySendAudioPacket(packet);

    public (int Rate, int Channels) Start(Action<byte[]> enqueue)
    {
        try
        {
            if (mutePcSpeaker) audioRedirect = AudioRouting.TryMutePcSpeakers(log);
            bool useOpus5 = opusAudio && opus5Ms;
            udpPcmActive = !opusAudio && udpPcmAudio && udpMedia != null;
            if (opusAudio)
            {
                int bitrateBps = opusBitrateKbps > 0
                    ? Math.Clamp(opusBitrateKbps, 24, 256) * 1000
                    : (ultraLowBitrate ? OpusAudioEncoder.UltraLowBitrateBps : OpusAudioEncoder.DefaultBitrateBps);
                opusEncoder = new OpusAudioEncoder(useOpus5 ? 5 : 10, bitrateBps);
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
                        if (!TrySendUdp(packet)) enqueue(packet);
                    });
                }
                else if (pcmFramer is { } framer)
                {
                    // Slice 48 kHz stereo PCM into 5 ms (960 B) packets for low-latency UDP×2 or USB/TCP delivery.
                    framer.Slice(buffer, slice =>
                    {
                        if (!TrySendUdp(slice)) enqueue(slice.ToArray());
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

    public async ValueTask DisposeAsync()
    {
        if (capture != null) await capture.DisposeAsync();
        opusEncoder?.Dispose();
        opusEncoder = null;
        audioRedirect?.Dispose();
        audioRedirect = null;
    }
}
