using System.IO.MemoryMappedFiles;
using System.Reflection;
using PocketFit.Hosting;

internal static class NvencRateChecks
{
    public static async Task Run()
    {
        foreach (int rate in new[] { 0, 1, 2, 5, 50, 51 })
        {
            var payload = System.Text.Encoding.UTF8.GetBytes(
                $"PFR2\nclient\nDEVICE\n-\nkey\n1080\n60\n{rate}\n-1\nabr+av1+subframe");
            var hello = StreamHello.Parse(Wire.Hello, payload);
            if (rate is < 1 or > 50)
            {
                if (hello != null) throw new Exception("Out-of-range video rate accepted");
                continue;
            }
            if (hello?.Bitrate != rate || !hello.AdaptiveBitrate || !hello.PreferSubframes)
                throw new Exception("Video rate negotiation failed");
            var abr = new AdaptiveVideoRate(rate, 6, 10000);
            for (int i = 0; i < 10; i++)
            {
                abr.Update(i * 2000, 60, 60, 5, 60, i < 2, 1);
                if (abr.Target < 1 || abr.Target > rate) throw new Exception("User ceiling exceeded");
            }
        }
        if (!OperatingSystem.IsWindows()) return;
        var test = new NvencRateTest(5, true);
        long second = System.Diagnostics.Stopwatch.Frequency;
        test.Sent(second);
        test.Sent(second + second / 100);
        test.Sent(second + second / 100 + second / 10);
        if (!test.Summary().Contains(">=50ms 1, avg 100.0 ms, max 100.0 ms"))
            throw new Exception("Send gap accounting failed");
        foreach (int expected in new[] { 0, 0, 2, 0, 0, 5 })
            if (test.Sample() != expected) throw new Exception("Unexpected test rate schedule");

        int pid = Environment.ProcessId;
        using var map = MemoryMappedFile.CreateNew($@"Local\PocketFitNvencRate.{pid}", sizeof(int));
        using var slot = map.CreateViewAccessor();
        var control = new NvencRateControl();
        if (await control.TryApply(0, 5, default, Console.WriteLine))
            throw new Exception("No active helper");
        foreach (var (rate, reply) in new[] { (1, 0), (50, 0), (5, -1) })
        {
            var result = control.TryApply(pid, rate, default, Console.WriteLine);
            if (slot.ReadInt32(0) != rate) throw new Exception("Missing rate command");
            slot.Write(0, reply);
            if (await result != (reply == 0)) throw new Exception("Rate acknowledgement mismatch");
        }
        if (await control.TryApply(pid, 5, default, Console.WriteLine) || slot.ReadInt32(0) != -1)
            throw new Exception("Retried dynamic mode after failure");
        var timeout = new NvencRateControl();
        if (await timeout.TryApply(pid, 5, default, Console.WriteLine))
            throw new Exception("Unacknowledged request succeeded");

        // Run the normal ABR sampler without a GPU or an actual desktop capture.
        await CheckSession(slot, pid, height: 480, accept: true);
        await CheckSession(slot, pid, height: 480, accept: false);
        await CheckSession(slot, pid, height: 720, accept: true);
        await CheckSession(slot, 0, height: 480, accept: true);
    }

    private static async Task CheckSession(MemoryMappedViewAccessor slot, int pid, int height, bool accept)
    {
        var config = new RemoteSessionConfig("ffmpeg", "nvenc", null, (0, 0, 1280, 720),
            (1280, height), 30, 10, false, false, new ServiceSettings(), AdaptiveBitrate: true);
        await using var pad = new SharedVirtualGamepad(_ => { });
        await using var session = new RemoteSession(Stream.Null, config, pad, _ => { });
        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
        FieldInfo Field(string name) => typeof(RemoteSession).GetField(name, flags)!;
        var update = typeof(RemoteSession).GetMethod("UpdateVideoRate", flags)!;
        Task CongestedSample()
        {
            Field("videoQueueWaitTicks").SetValue(session, System.Diagnostics.Stopwatch.Frequency / 10);
            return (Task)update.Invoke(session, [30d, 2L, System.Diagnostics.Stopwatch.GetTimestamp(),
                10d, CancellationToken.None])!;
        }
        slot.Write(0, 0);
        Field("subframeProcessId").SetValue(session, pid);
        var restart = ((CancellationTokenSource)Field("captureRestart").GetValue(session)!).Token;
        await CongestedSample();
        var pending = CongestedSample();
        // At 480p30 no lower tier is available. At 720p30 the same congestion changes format.
        bool rateOnly = height == 480 && pid != 0;
        if (slot.ReadInt32(0) != (rateOnly ? 7 : 0)) throw new Exception("Incorrect ABR control path");
        if (rateOnly) slot.Write(0, accept ? 0 : -1);
        await pending;
        if (restart.IsCancellationRequested != (!rateOnly || !accept))
            throw new Exception("Incorrect capture restart decision");
        if ((int)Field("pendingRateNotice").GetValue(session)! != (height == 480 ? 7 : 2))
            throw new Exception("Missing client bitrate notice");
    }
}
