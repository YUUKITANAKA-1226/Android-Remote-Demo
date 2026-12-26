using Decision = AbrStartup.Action;

internal static class AbrStartupChecks
{
    private static void Check(bool condition, string name)
    {
        if (!condition) throw new Exception("ABR: " + name);
    }

    public static void Run()
    {
        NetworkSample? report = new(29, 40, 1000, 0);
        Check(NetworkSample.Take(ref report, 2000) != null, "fresh report");
        Check(NetworkSample.Take(ref report, 4000) == null, "report counted twice");
        report = new(29, 40, 1000, 0);
        Check(NetworkSample.Take(ref report, 5001) == null, "stale report");

        static Decision Twice(int arrival, bool blocked = false, int? loss = 0,
            int rtt = 29, double sent = 20, double capture = 60)
        {
            var guard = new AbrStartup();
            Decision Tick(int t) => guard.Observe(60, capture, new(rtt, arrival, t, loss), blocked, sent, 20000);
            Check(Tick(2000) == Decision.Normal, "first observation");
            var second = Tick(4000);
            Check(Tick(6000) == Decision.Normal, "third observation");
            return second;
        }
        Check(Twice(60, true) == Decision.TryDynamicRate, "healthy arrival under sender pressure");
        Check(Twice(60, true, sent: 12) == Decision.Normal, "bandwidth cap");
        Check(Twice(20, true) == Decision.Normal, "severe blockage");
        Check(Twice(40, loss: 11) == Decision.Normal, "loss");
        Check(Twice(40, loss: null) == Decision.Normal, "legacy feedback");
        Check(Twice(40, rtt: 80) == Decision.Normal, "latency");
        Check(Twice(40, capture: 30) == Decision.Normal, "slow capture");
        var mixed = new AbrStartup();
        mixed.Observe(60, 60, new(29, 40, 2000, 0), false, 20, 20000);
        Check(mixed.Observe(60, 60, new(29, 60, 4000, 0), true, 20, 20000) == Decision.Normal, "mixed signals");

        // 61 initial arrival rates x 10 durations. First step only.
        for (int arrival = 0; arrival <= 60; arrival++)
        for (int duration = 1; duration <= 10; duration++)
        {
            var guard = new AbrStartup();
            var ladder = new AdaptiveTier(1080, 60, 1080, 60, 20);
            int first = 0;
            for (int tick = 1; tick <= 12; tick++)
            {
                int a = tick <= duration ? arrival : 60;
                int now = tick * 2000;
                if (guard.Observe(60, 60, new(29, a, now, 0), false, 20, 20000) == Decision.WaitOneTick) continue;
                if (ladder.Update(now, 60, 60, 29, a, false, 0) == null) continue;
                first = tick;
                break;
            }
            int expected = duration == 1 || arrival >= 48 ? 0 : arrival < 30 ? 2 : duration == 2 ? 0 : 3;
            Check(first == expected, $"arrival {arrival}, duration {duration}");
        }
        Console.WriteLine("ABR startup checks passed (610 arrival cases)");
    }
}
