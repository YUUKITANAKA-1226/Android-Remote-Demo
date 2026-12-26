using System.Buffers.Binary;
using System.Diagnostics;

namespace PocketFit.Hosting;

// Pre-flight network probe: sends UDP packets at stepped bitrates so the client
// can measure the sustainable bandwidth of the actual delivery path before the
// video session starts. Runs only in probe-only sessions.
internal static class NetworkProbe
{
    public static readonly int[] DefaultRatesKbps = [1000, 2000, 4000, 6000, 8000, 10000, 15000, 20000, 30000];
    public const int DefaultStepDurationMs = 2000;
    public const int DefaultPacketBytes = 1200;
    public const int MaxSteps = 10;
    public const int MaxStepDurationMs = 5000;

    // ProbeEnd status byte.
    public const byte StatusOk = 0;
    public const byte StatusNoUdpPath = 1;

    public sealed record Request(int PacketBytes, int[] RatesKbps, int StepDurationMs)
    {
        // Payload: packetSize(2B) + stepCount(1B) + stepDurationMs(2B) + rateKbps(4B) * stepCount.
        // Empty payload means defaults.
        public static Request Parse(byte[] data)
        {
            if (data.Length == 0) return new Request(DefaultPacketBytes, DefaultRatesKbps, DefaultStepDurationMs);
            if (data.Length < 5) throw new IOException("回線診断の要求が無効です");
            int packetBytes = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(0, 2));
            int stepCount = data[2];
            int stepDurationMs = BinaryPrimitives.ReadUInt16BigEndian(data.AsSpan(3, 2));
            if (packetBytes is < 200 or > UdpMediaSession.ProbePacketBytes || stepCount < 1 || stepCount > MaxSteps ||
                stepDurationMs < 500 || stepDurationMs > MaxStepDurationMs ||
                data.Length != 5 + stepCount * 4) throw new IOException("回線診断の要求が無効です");
            var rates = new int[stepCount];
            for (int i = 0; i < stepCount; i++)
            {
                rates[i] = BinaryPrimitives.ReadInt32BigEndian(data.AsSpan(5 + i * 4, 4));
                if (rates[i] < 100 || rates[i] > 50_000) throw new IOException("回線診断の要求が無効です");
                if (i > 0 && rates[i] <= rates[i - 1]) throw new IOException("回線診断の要求が無効です");
            }
            return new Request(packetBytes, rates, stepDurationMs);
        }
    }

    public static async Task RunAsync(UdpMediaSession udp, Action<byte, byte[]> sendControl, Request request, Action<string> log, CancellationToken token)
    {
        // Wait for the client UDP path (Hello) before sending anything.
        long deadline = Environment.TickCount64 + 3000;
        while (!udp.IsClientReady && Environment.TickCount64 < deadline)
        {
            token.ThrowIfCancellationRequested();
            await Task.Delay(50, token);
        }

        if (!udp.IsClientReady)
        {
            log("回線診断：UDP 経路が確立しませんでした");
            sendControl(Wire.ProbeEnd, [StatusNoUdpPath]);
            return;
        }

        // PROBE_START payload: stepCount(1B) + stepDurationMs(2B BE), so the client
        // can show a progress bar over the whole measurement.
        byte[] startPayload = [(byte)request.RatesKbps.Length,
            (byte)(request.StepDurationMs >> 8), (byte)request.StepDurationMs];
        sendControl(Wire.ProbeStart, startPayload);
        log($"回線診断を開始します（{request.RatesKbps.Length} 段階、{request.StepDurationMs}ms/段階）");

        int bytes = udp.Lab is UdpLab.Large or UdpLab.LargeBurst
            ? UdpExperiment.LargePlainBytes : request.PacketBytes;
        bool burst = udp.Lab is UdpLab.Burst or UdpLab.LargeBurst;
        log($"UDP probe lab={udp.Lab}, plain={bytes} B, burst60={burst}");
        long frequency = Stopwatch.Frequency;
        uint[] sentCounts = new uint[request.RatesKbps.Length];
        ushort abortedMask = 0;
        for (int step = 0; step < request.RatesKbps.Length; step++)
        {
            token.ThrowIfCancellationRequested();
            int rateKbps = request.RatesKbps[step];
            // Baseline is evenly paced. Burst modes preserve nominal plaintext bitrate.
            long intervalTicks = frequency * bytes * 8L / (rateKbps * 1000L);
            if (intervalTicks < 1) intervalTicks = 1;
            long origin = Stopwatch.GetTimestamp();
            long stepEnd = origin + frequency * request.StepDurationMs / 1000L;
            long nextAt = origin;
            long bitBudget = (long)rateKbps * request.StepDurationMs;
            uint seq = 0;
            bool aborted = false;
            while (Stopwatch.GetTimestamp() < stepEnd)
            {
                token.ThrowIfCancellationRequested();
                if (!udp.TrySendProbePacket(step, seq, bytes))
                {
                    aborted = true;
                    break;
                }
                seq++;
                if (burst)
                {
                    nextAt = seq * 8L * bytes >= bitBudget ? stepEnd :
                        origin + UdpExperiment.BurstTicks(seq, bytes, rateKbps, frequency);
                }
                else nextAt = Math.Min(stepEnd, nextAt + intervalTicks);
                while (Stopwatch.GetTimestamp() < nextAt) Thread.SpinWait(16);
            }
            sentCounts[step] = seq;
            if (aborted) abortedMask |= (ushort)(1 << step);
            log($"回線診断：{rateKbps}kbps を {seq} パケット送信しました{(aborted ? "（途中中断）" : "")}");
        }

        // PROBE_END payload (StatusOk):
        // status(1B) + stepCount(1B) + abortedMask(2B BE) + sentCount(4B BE) * stepCount.
        byte[] endPayload = EncodeEndOk(sentCounts, abortedMask);
        sendControl(Wire.ProbeEnd, endPayload);
        log("回線診断が完了しました");
    }

    internal static byte[] EncodeEndOk(uint[] sentCounts, ushort abortedMask)
    {
        byte[] payload = new byte[4 + sentCounts.Length * 4];
        payload[0] = StatusOk;
        payload[1] = (byte)sentCounts.Length;
        BinaryPrimitives.WriteUInt16BigEndian(payload.AsSpan(2, 2), abortedMask);
        for (int i = 0; i < sentCounts.Length; i++)
            BinaryPrimitives.WriteUInt32BigEndian(payload.AsSpan(4 + i * 4, 4), sentCounts[i]);
        return payload;
    }
}
