using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Reflection;
using PocketFit.Hosting;

static void Check(bool ok, string reason)
{
    if (!ok) throw new Exception(reason);
}

static void CheckAccessControls()
{
    var state = new HostState(_ => { });
    Check(!state.CheckPin(""), "no PIN issued");
    string pin = state.NewPin();
    string wrong = (pin[0] == '0' ? "1" : "0") + pin[1..];
    for (int i = 0; i < 5; i++)
        Check(!state.CheckPin(wrong), "wrong PIN rejected");
    Check(!state.CheckPin(pin), "five failures invalidate the PIN");
    string fresh = state.NewPin();
    Check(state.CheckPin(fresh) && !state.CheckPin(fresh), "replacement PIN works once");

    var directory = Directory.CreateTempSubdirectory("PocketFitChecks-");
    try
    {
        var devices = new TrustedDevices(directory.FullName);
        Check(!devices.Contains("a"), "empty store trusts no device");
        devices.Register("a", "Phone");
        devices.Register("b", "Phone");
        var reopened = new TrustedDevices(directory.FullName);
        Check(reopened.Contains("a") && reopened.Contains("b"), "same name, distinct keys");
        Check(reopened.Forget("a") && !reopened.Forget("a"), "forget only once");
        Check(!devices.Contains("a") && devices.Contains("b"), "revocation persists by key");
    }
    finally { directory.Delete(recursive: true); }

    using var first = new TcpClient();
    using var second = new TcpClient();
    var handle = first.Client.SafeHandle;
    Check(state.TryBeginHandshake(first, IPAddress.Loopback) &&
        state.TryActivateSession(first, "a"), "activate first session");
    Check(!state.TryActivateSession(second, "b"), "active session remains exclusive");
    state.Disconnect("b");
    Check(!handle.IsClosed, "unrelated revocation leaves session open");
    state.Disconnect("a");
    Check(handle.IsClosed, "matching revocation closes session");
    state.Release(first);
}

AbrStartupChecks.Run();
CheckAdaptiveRecovery();
if (args is ["--abr-only"])
{
    await NvencRateChecks.Run();
    Console.WriteLine("ABR checks passed");
    return;
}
CheckAccessControls();

static string ReadyText(VideoCodec codec, params string[] features) =>
    System.Text.Encoding.UTF8.GetString(Wire.EncodeReady((1920, 1080), 48000, 2, 60,
        2, 1, codec, features, "02:00:00:00:00:01"));

const string readyBase = "1920\n1080\n48000\n2\n60\n2\n1";
await NvencRateChecks.Run();
await FramePacingChecks.Run();
await UdpFecOrderChecks.Run();
Check(ReadyText(VideoCodec.H264) == readyBase, "legacy H264 READY");
Check(ReadyText(VideoCodec.Hevc) == readyBase + "\nhevc", "codec-only READY");
Check(ReadyText(VideoCodec.Av1, "abr", "opus", "opus5") ==
    readyBase + "\nav1\nabr+opus+opus5\nbtaddr=02:00:00:00:00:01", "READY feature and Bluetooth fields");
string readyWithWol = System.Text.Encoding.UTF8.GetString(Wire.EncodeReady((1920, 1080), 48000, 2, 60,
    2, 1, VideoCodec.Av1, ["abr"], "02:00:00:00:00:01", "02:11:22:33:44:AA"));
Check(readyWithWol == readyBase + "\nav1\nabr\nbtaddr=02:00:00:00:00:01\nwolmac=02:11:22:33:44:AA",
    "READY Bluetooth and WoL MAC fields");
string readyWolOnly = System.Text.Encoding.UTF8.GetString(Wire.EncodeReady((1920, 1080), 48000, 2, 60,
    2, 1, VideoCodec.Av1, ["abr"], null, "02:11:22:33:44:AA"));
Check(readyWolOnly == readyBase + "\nav1\nabr\nwolmac=02:11:22:33:44:AA",
    "READY WoL MAC without Bluetooth");
Check(HostNetwork.FormatMacAddress([0x02, 0x11, 0x22, 0x33, 0x44, 0xAA]) == "02:11:22:33:44:AA", "valid MAC format");
Check(HostNetwork.FormatMacAddress([0, 0, 0, 0, 0, 0]) == null, "zero MAC rejected");
Check(HostNetwork.FormatMacAddress([0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF]) == null, "broadcast MAC rejected");
Check(HostNetwork.FormatMacAddress([0x01, 0x00, 0x5E, 0x00, 0x00, 0x01]) == null, "multicast MAC rejected");
Check(HostNetwork.IsVirtualAdapter("vEthernet (WSL)", "Hyper-V Virtual Ethernet Adapter"), "virtual NIC filtered");
Check(!HostNetwork.IsVirtualAdapter("Ethernet", "Realtek PCIe 2.5GbE Family Controller"), "physical NIC allowed");
await using (var audio = new SessionAudio(false, true, true, false, null, _ => { }))
{
    var features = new List<string> { "abr" };
    audio.AppendReadyFeatures(features);
    Check(features.SequenceEqual(["abr"]) && !audio.TrySendUdp(new byte[1]), "unavailable audio fallback");
}

foreach (string method in new[] { "HSYNC", "HSYNC2" })
{
    var hello = StreamHello.Parse(Wire.Hello, System.Text.Encoding.UTF8.GetBytes($"PFR2\nclient\n{method}\n-\nkey"));
    Check(hello?.Method == LoginMethod.HotspotSync, "sync negotiation");
    foreach (string? mode in new string?[] { null, "wpa2", "wpa3", "transition" })
    {
        var response = System.Text.Encoding.UTF8.GetString(hello!.HotspotResponse("ssid", "pass", mode));
        var suffix = method == "HSYNC2" && mode != null ? "\n" + mode : "";
        Check(response == "ssid\npass" + suffix, "hotspot response compatibility");
    }
}
Console.WriteLine("Hotspot credential negotiation passed");

static void CheckAdaptiveRecovery()
{
    var tiers = new AdaptiveTier(1440, 90, 1440, 90, 30);
    var rate = new AdaptiveVideoRate(30, 6, 10000);
    long now = 0;
    void Sample(bool blocked, int loss)
    {
        now += 2000;
        int fps = tiers.Current.Fps;
        rate.Update(now, fps, fps, 5, fps, blocked, 1.8, loss);
        if (tiers.Update(now, fps, fps, 5, fps, blocked, loss) != null)
        {
            rate.SetMaximum(tiers.CurrentBitrateCeiling());
            Console.WriteLine($"{now/1000}s {tiers.Current} {rate.Target} Mbps");
            Check(rate.Target <= tiers.CurrentBitrateCeiling(), "tier ceiling exceeded");
        }
    }
    for (int i = 0; i < 18; i++) Sample(true, 0);
    Check(tiers.Current.Height == 480 && rate.Target == 1, "floor");
    for (int i = 0; i < 14; i++) Sample(false, 0);
    Check(tiers.Current.Height == 480, "premature recovery");
    Sample(false, 0);
    Check(tiers.Current.Height == 540, "missing recovery");
    Sample(true, 0);
    Sample(true, 0);
    Check(rate.Target == 1, "congestion increased rate");
    rate.SetMaximum(10);
    for (int i = 0; i < 10; i++) rate.Update(now += 2000, 30, 30, 5, 30, false, 1, 25);
    Check(rate.Target == 1, "loss allowed probe");
    for (int i = 0; i < 5; i++) rate.Update(now += 2000, 30, 30, 5, 30, false, 1);
    Check(rate.Target == 2, "legacy feedback stalled");
}

// Use ephemeral ports so a running worker can keep its production socket.
using var sink = new UdpClient(new IPEndPoint(IPAddress.Loopback, 0));
var endpoint = (IPEndPoint)sink.Client.LocalEndPoint!;
using var socket = new UdpClient(0);
const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
var type = typeof(UdpMediaSession);
using var session = (UdpMediaSession)type.GetConstructors(flags).Single().Invoke(
    [socket, 0, new byte[8], System.Security.Cryptography.RandomNumberGenerator.GetBytes(32),
     IPAddress.Loopback, null, (Action<string>)Console.WriteLine, new ServiceSettings { UdpDropPercent = 5 }, false]);
var send = type.GetMethod("SendEncryptedLocked", flags)!;
foreach (int limit in new[] { 5000, 2000, 0 })
{
    session.SetBandwidthLimit(limit);
    var timer = Stopwatch.StartNew();
    for (int i = 0; i < 200; i++)
        Check((bool)send.Invoke(session, [endpoint, endpoint, 968, false, false, true])!, "send failed");
    double elapsed = timer.Elapsed.TotalSeconds;
    double expected = limit == 0 ? 0 : 3200.0 / limit - 0.25;
    Console.WriteLine($"{limit} kbps: {elapsed:F3}s expected {expected:F3}s");
    Check(elapsed >= expected - 0.01 && elapsed < expected + 0.25, "dual path throttle");
}

long Counter(string name) => (long)type.GetField(name, flags)!.GetValue(session)!;
Check(Counter("limitedBytesSent") == 800000, "duplicate accounting");
session.SetBandwidthLimit(50000);
for (int i = 0; i < 10000; i++)
    Check((bool)send.Invoke(session, [endpoint, endpoint, 68, true, true, true])!, "fallback send failed");
long dropped = Counter("droppedPackets");
Check(dropped > 0 && dropped < 10000, "loss simulator inactive");
long charged = Counter("limitedBytesSent");
Check(charged == 800000 + (10000 - dropped) * 100, "drop or fallback charged");
for (int i = 0; i < 1000; i++)
    Check((bool)send.Invoke(session, [endpoint, null, 68, false, false, false])!, "probe failed");
Check(Counter("limitedBytesSent") == charged && Counter("droppedPackets") == dropped, "probe affected");

using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(4));
using var stalled = new StalledStream();
var replies = new RfcommResponses();
var sending = replies.SendAsync(stalled, stop.Token);
replies.Pong(true);
await stalled.Started.Task.WaitAsync(stop.Token);
// While the first PONG is blocked, the receive loop can post more replies.
replies.Rumble(1, 2);
replies.Rumble(3, 4);
replies.Pong(false);
replies.Pong(null);
stalled.Resume.SetResult();
await stalled.Done.Task.WaitAsync(stop.Token);
stop.Cancel();
try { await sending; } catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
stalled.Position = 0;
foreach (var (kind, payload) in new (byte, byte[])[]
    { (Wire.Pong, [1]), (Wire.Rumble, [3,4]), (Wire.Pong, [0]), (Wire.Pong, []) })
{
    var packet = await Wire.Read(stalled, 2, CancellationToken.None);
    Check(packet.Item1 == kind && packet.Item2.SequenceEqual(payload), "RFCOMM response framing");
}
Console.WriteLine("RFCOMM stalled write, rumble and v1-v4 replies passed");

Check(UsbAdbBridge.IsUsbCandidate("ABC123"), "physical ADB serial");
Check(!UsbAdbBridge.IsUsbCandidate("192.168.0.2:5555") &&
      !UsbAdbBridge.IsUsbCandidate("adb-ABC123-xyz._adb-tls-connect._tcp") &&
      !UsbAdbBridge.IsUsbCandidate("emulator-5554"), "wireless or virtual ADB transport");
const string usbSpec = "tcp:47990";
Check(UsbAdbBridge.HasReverseTunnel("UsbFfs tcp:47990 tcp:47990", usbSpec) &&
      !UsbAdbBridge.HasReverseTunnel("host-24 tcp:47990 tcp:47990", usbSpec), "ADB reverse owner");

// Issue #48: Wake-on-LAN relay parsing and magic packet validation.
Check(WakeOnLanSender.NormalizeMac("aa-bb-cc-dd-ee-ff") == "AA:BB:CC:DD:EE:FF", "normalize hyphen MAC");
Check(WakeOnLanSender.NormalizeMac("00:00:00:00:00:00") == "" &&
      WakeOnLanSender.NormalizeMac("FF:FF:FF:FF:FF:FF") == "" &&
      WakeOnLanSender.NormalizeMac("01:00:5E:00:00:01") == "", "reject zero/broadcast/multicast MAC");
byte[] magic = WakeOnLanSender.BuildMagicPacket("02:11:22:33:44:55");
Check(magic.Length == 102 && magic.Take(6).All(b => b == 0xFF) &&
      magic[6] == 0x02 && magic[101] == 0x55, "magic packet layout");
var wolHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nWOL\n02-11-22-33-44-55\nPUBKEY"));
Check(wolHello is { Method: LoginMethod.WakeRelay, WakeTargetMac: "02:11:22:33:44:55" }, "parse valid WOL hello");
Check(StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nWOL\nFF:FF:FF:FF:FF:FF\nPUBKEY")) == null, "reject invalid WOL MAC");
Console.WriteLine("Wake-on-LAN relay checks passed");

// Low FPS (15 / 20 / 24): handshake parsing and AdaptiveTier floor behaviour.
foreach (int lowFps in new[] { 15, 20, 24 })
{
    var lowHello = StreamHello.Parse(Wire.Hello,
        System.Text.Encoding.UTF8.GetBytes($"PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n720\n{lowFps}\n2\n0\nh264+abr+maxfps{lowFps}"));
    Check(lowHello is { Height: 720, Bitrate: 2 } && lowHello.Fps == lowFps && lowHello.MaxFpsOrDefault == lowFps,
        $"parse low-FPS hello ({lowFps} fps)");
    var lowTiers = new AdaptiveTier(720, lowFps, 720, lowFps, 2);
    Check(lowTiers.Current == new AdaptiveTier.Tier(720, lowFps) && lowTiers.CanStep,
        $"low-FPS tier starts at 720p{lowFps}");
    Check(lowTiers.MoveTo(1) && lowTiers.Current == new AdaptiveTier.Tier(540, lowFps),
        $"low-FPS resolution step stays at {lowFps} fps");
    Check(lowTiers.MoveTo(2) && lowTiers.Current == new AdaptiveTier.Tier(480, lowFps) && lowTiers.AtFloor,
        $"low-FPS floor is 480p{lowFps}");
    var floorOnly = new AdaptiveTier(480, lowFps, 480, lowFps, 1);
    Check(floorOnly.Current == new AdaptiveTier.Tier(480, lowFps) && !floorOnly.CanStep && floorOnly.AtFloor,
        $"480p{lowFps} is a single-rung floor");
}
Console.WriteLine("Low-FPS (15/20/24) checks passed");

// Local cursor handshake token parsing.
var localCursorHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n720\n15\n2\n0\nh264+abr+localcursor"));
Check(localCursorHello is { LocalCursor: true, Fps: 15 }, "parse localcursor hello");
var defaultCursorHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n720\n60\n20\n0\nh264+abr"));
Check(defaultCursorHello is { LocalCursor: false, Fps: 60 }, "default localcursor is false");
Console.WriteLine("Local cursor checks passed");

// Issue #59: 0.5 Mbps (500 kbps) step bitrate parsing, normalization, and ABR.
foreach (int kbps in new[] { 500, 1000, 1500, 2500, 49500, 50000 })
{
    int legacyMbps = Math.Clamp((kbps + 500) / 1000, 1, 50);
    var h = StreamHello.Parse(Wire.Hello,
        System.Text.Encoding.UTF8.GetBytes($"PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n540\n30\n{legacyMbps}\n0\nh264+abr+kbps{kbps}"));
    Check(h is { UltraLowBitrate: false } && h.EffectiveBitrateKbps == kbps,
        $"parse kbps{kbps} hello (got {h?.EffectiveBitrateKbps})");
}
foreach (string bad in new[] { "kbps250", "kbps750", "kbps50500", "kbps0" })
{
    var h = StreamHello.Parse(Wire.Hello,
        System.Text.Encoding.UTF8.GetBytes($"PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n540\n30\n1\n0\nh264+{bad}"));
    Check(h == null, $"invalid {bad} must be rejected");
}
Check(defaultCursorHello!.EffectiveBitrateKbps == 20_000, "legacy hello uses Bitrate * 1000");
Check(VideoCapture.NormalizeBitrateKbps(1) == 1000
    && VideoCapture.NormalizeBitrateKbps(50) == 50_000
    && VideoCapture.NormalizeBitrateKbps(500) == 500
    && VideoCapture.NormalizeBitrateKbps(1500) == 1500
    && VideoCapture.NormalizeBitrateKbps(49500) == 49500, "NormalizeBitrateKbps");
var fracAbr = new AdaptiveVideoRate(1500, 500, 10_000);
long fracNow = 0;
Check(fracAbr.TargetKbps == 1500 && fracAbr.MaximumKbps == 1500, "fractional ABR initial");
fracNow += 2000; Check(fracAbr.UpdateKbps(fracNow, 30, 30, 10, 30, true, 0.8) == 0, "1st congested sample");
fracNow += 2000; Check(fracAbr.UpdateKbps(fracNow, 30, 30, 10, 30, true, 0.8) == 500, "steps down to 500 kbps");
for (int i = 0; i < 6; i++) { fracNow += 2000; fracAbr.UpdateKbps(fracNow, 30, 30, 10, 30, false, 0.5, 0); }
fracNow += 2000;
int recovered = fracAbr.UpdateKbps(fracNow, 30, 30, 10, 30, false, 0.5, 0);
Check(recovered == 1000 || fracAbr.TargetKbps == 1000, $"steps up to 1000 kbps (got {fracAbr.TargetKbps})");
Console.WriteLine("0.5 Mbps step bitrate (#59) checks passed");

// Issue #58: center-focus peripheral blur mode normalization and FFmpeg filter graph.
Check(ServiceSettings.NormalizeCenterFocusMode(null) == "off", "null center focus is off");
Check(ServiceSettings.NormalizeCenterFocusMode("strong") == "strong", "strong mode");
Check(ServiceSettings.NormalizeCenterFocusMode("chroma") == "chroma", "chroma mode");
Check(ServiceSettings.NormalizeCenterFocusMode("chroma_keep") == "chroma", "chroma_keep alias");
Check(ServiceSettings.NormalizeCenterFocusMode("unknown") == "off", "unknown falls back to off");
string chromaGraph = VideoCapture.BuildCenterFocusGraph("[0:v]fps=30", (960, 540), 30, CenterFocusMode.ChromaKeep, "nv12");
Check(chromaGraph.Contains("gblur=sigma=3.20:planes=1", StringComparison.Ordinal)
    && chromaGraph.Contains("maskedmerge=planes=1", StringComparison.Ordinal)
    && chromaGraph.Contains("cb=128:cr=128", StringComparison.Ordinal)
    && chromaGraph.Contains("format=nv12", StringComparison.Ordinal),
    "chroma-keep graph preserves Cb/Cr and blurs only Y");
string strongGraph480 = VideoCapture.BuildCenterFocusGraph("[0:v]fps=30", (854, 480), 30, CenterFocusMode.Strong, "yuv420p");
Check(strongGraph480.Contains("gblur=sigma=2.84:planes=7", StringComparison.Ordinal)
    && strongGraph480.Contains("maskedmerge=planes=7", StringComparison.Ordinal),
    "strong graph blurs all planes and scales sigma for 480p");
var cfStrongHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n480\n30\n1\n0\nh264+ultralow+cfstrong"));
Check(cfStrongHello is { CenterFocusMode: "strong" }, "parse cfstrong hello");
var cfChromaHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n540\n30\n1\n0\nav1+kbps500+cfchroma"));
Check(cfChromaHello is { CenterFocusMode: "chroma", EffectiveBitrateKbps: 500 }, "parse cfchroma hello");
var customTuningHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n480\n30\n1\n0\nav1+opus+opus5+kbps500+opuskb48+kfms3000+padhold30"));
Check(customTuningHello is { OpusBitrateKbps: 48, KeyframeIntervalMs: 3000, GamepadHoldSec: 30 }, "parse opuskb/kfms/padhold");
var holdInfHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n1080\n60\n20\n0\nav1+padholdinf+vbr+eqhigh"));
Check(holdInfHello is { GamepadHoldSec: -1, PreferVbr: true, EncodeQuality: 1 }, "parse padholdinf, vbr, eqhigh");
var eqLookHello = StreamHello.Parse(Wire.Hello,
    System.Text.Encoding.UTF8.GetBytes("PFR2\nPocketFit\nDEVICE\n-\nPUBKEY\n540\n30\n1\n0\nav1+vbr+eqlook"));
Check(eqLookHello is { PreferVbr: true, EncodeQuality: 2 }, "parse eqlook");
Check(VideoCapture.VbrMaxBitrateKbps(500) == 1500 && VideoCapture.VbrMaxBitrateKbps(1000) == 3000
    && VideoCapture.VbrMaxBitrateKbps(25000) == 50000, "VbrMaxBitrateKbps");
Console.WriteLine("Center-focus preprocessing (#58) checks passed");

sealed class StalledStream : MemoryStream
{
    public readonly TaskCompletionSource Started = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource Resume = new(TaskCreationOptions.RunContinuationsAsynchronously);
    public readonly TaskCompletionSource Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private int writes;
    public override async ValueTask WriteAsync(ReadOnlyMemory<byte> data, CancellationToken token = default)
    {
        Started.TrySetResult();
        await Resume.Task.WaitAsync(token);
        await base.WriteAsync(data, token);
        if (++writes == 4) Done.TrySetResult();
    }
}
