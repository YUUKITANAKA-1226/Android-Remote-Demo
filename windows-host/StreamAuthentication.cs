using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace PocketFit.Hosting;

internal enum LoginMethod { LegacyPin, Pair, ApprovePair, Registered, HotspotSync, WakeRelay }
internal enum VideoCodec { H264, Hevc, Av1 }

internal static class VideoCodecExtensions
{
    public static string ToWireToken(this VideoCodec codec) => codec switch
    {
        VideoCodec.Av1 => "av1",
        VideoCodec.Hevc => "hevc",
        _ => "h264"
    };

    public static string ToDisplayName(this VideoCodec codec) => codec switch
    {
        VideoCodec.Av1 => "AV1",
        VideoCodec.Hevc => "HEVC",
        _ => "H.264"
    };
}

internal sealed record StreamHello(string Name, LoginMethod Method, string Pin, string PublicKey, int Height, int Fps, int Bitrate,
    int MonitorIndex = -1, VideoCodec RequestedCodec = VideoCodec.H264, bool AdaptiveBitrate = false,
    bool PreferOpus = false, bool PreferUdp = false, bool SupportsRumble = false, bool PreferDualUdp = false,
    bool PreferSubframes = false, bool PreferUdpPcm = false, bool PreferOpus5 = false, bool PreferFecSplit = false,
    bool ProbeOnly = false, int MaxFps = 0, int MaxHeight = 0, bool PreferLargeVbv = false, bool SyncAuthentication = false,
    bool UltraLowBitrate = false, bool NoAudio = false, string WakeTargetMac = "", bool LocalCursor = false,
    int BitrateKbps = 0, string CenterFocusMode = "off",
    int OpusBitrateKbps = 0, int KeyframeIntervalMs = 0, int GamepadHoldSec = 60,
    bool PreferVbr = false, int EncodeQuality = 0)
{
    internal static bool IsValidFps(int fps) => fps is 15 or 20 or 24 or 30 or 40 or 60 or 90 or 120;
    internal static bool IsValidHeight(int height) => height is 480 or 540 or 720 or 1080 or 1440;
    internal static bool IsValidBitrateKbps(int kbps) => kbps is >= 500 and <= 50_000 && kbps % 500 == 0;
    internal static bool IsValidOpusBitrateKbps(int kbps) => kbps is >= 24 and <= 256;
    internal static bool IsValidKeyframeIntervalMs(int ms) => ms is >= 500 and <= 10_000;
    internal static bool IsValidGamepadHoldSec(int sec) => sec == -1 || sec is >= 1 and <= 3600;

    public int EffectiveBitrateKbps => IsValidBitrateKbps(BitrateKbps) ? BitrateKbps : Math.Clamp(Bitrate, 1, 50) * 1000;

    // Step-up ceiling for dynamic FPS: the user-specified FPS before any
    // pre-flight diagnosis override. Defaults to the session FPS when the
    // client does not send a maxfps token (no diagnosis override).
    public int MaxFpsOrDefault => IsValidFps(MaxFps) ? MaxFps : Fps;
    // Step-up ceiling for dynamic resolution (step 3): the user-specified
    // height before any diagnosis override. Defaults to the session height.
    public int MaxHeightOrDefault => IsValidHeight(MaxHeight) ? MaxHeight : Height;
    public bool PreferHevc => RequestedCodec == VideoCodec.Hevc;
    public bool PreferAv1 => RequestedCodec == VideoCodec.Av1;

    public byte[] HotspotResponse(string ssid, string passphrase, string? authentication)
    {
        // Legacy clients interpret everything after the first LF as password.
        string suffix = SyncAuthentication && authentication is "wpa2" or "wpa3" or "transition"
            ? "\n" + authentication : "";
        return Encoding.UTF8.GetBytes($"{ssid}\n{passphrase}{suffix}");
    }

    public static StreamHello? Parse(byte kind, byte[] payload)
    {
        if (kind != Wire.Hello) return null;
        string[] fields = Encoding.UTF8.GetString(payload).Split('\n');
        if (fields is ["PFR2", _, "HSYNC" or "HSYNC2", "-", _])
        {
            if (fields[1].Length is < 1 or > 60 || fields[1].Any(char.IsControl)) return null;
            return new StreamHello(fields[1], LoginMethod.HotspotSync, "", fields[4], 1080, 60, 20, SyncAuthentication: fields[2] == "HSYNC2");
        }
        if (fields is ["PFR2", _, "WOL", _, _])
        {
            if (fields[1].Length is < 1 or > 60 || fields[1].Any(char.IsControl)) return null;
            string mac = WakeOnLanSender.NormalizeMac(fields[3]);
            if (mac.Length == 0) return null;
            return new StreamHello(fields[1], LoginMethod.WakeRelay, "", fields[4], 1080, 60, 20, WakeTargetMac: mac);
        }

        var codec = VideoCodec.H264;
        bool adaptiveBitrate = false;
        bool preferOpus = false;
        bool preferUdp = false;
        bool supportsRumble = false;
        bool preferDualUdp = false;
        bool preferSubframes = false;
        bool preferUdpPcm = false;
        bool preferOpus5 = false;
        bool preferFecSplit = false;
        bool probeOnly = false;
        int maxFps = 0;
        int maxHeight = 0;
        bool preferLargeVbv = false;
        bool ultraLowBitrate = false;
        bool noAudio = false;
        bool localCursor = false;
        int bitrateKbps = 0;
        string centerFocusMode = "off";
        int opusBitrateKbps = 0;
        int keyframeIntervalMs = 0;
        int gamepadHoldSec = 60;
        bool preferVbr = false;
        int encodeQuality = 0;
        bool hasFeatureField = false;

        if (fields is ["PFR2", _, _, _, _, _, _, _, _, _])
        {
            string[] tokens = fields[^1].Split('+', StringSplitOptions.RemoveEmptyEntries);
            if (tokens.Length == 0) return null;
            foreach (string token in tokens)
            {
                switch (token)
                {
                    case "av1": codec = VideoCodec.Av1; break;
                    case "hevc": if (codec != VideoCodec.Av1) codec = VideoCodec.Hevc; break;
                    case "h264": break;
                    case "abr": adaptiveBitrate = true; break;
                    case "opus": preferOpus = true; break;
                    case "opus5": preferOpus = true; preferOpus5 = true; break;
                    case "udppcm": preferUdpPcm = true; break;
                    case "udp": preferUdp = true; break;
                    case "dualudp": preferDualUdp = true; break;
                    case "fecsplit": preferFecSplit = true; break;
                    case "subframe": preferSubframes = true; break;
                    case "rumble": supportsRumble = true; break;
                    case "probe": probeOnly = true; break;
                    case "vbvbig": preferLargeVbv = true; break;
                    case "vbr": preferVbr = true; break;
                    case "eqhigh": encodeQuality = 1; break;
                    case "eqlook": encodeQuality = 2; break;
                    case "ultralow": ultraLowBitrate = true; break;
                    case "noaudio": noAudio = true; break;
                    case "localcursor": localCursor = true; break;
                    case "cfstrong": centerFocusMode = "strong"; break;
                    case "cfchroma": centerFocusMode = "chroma"; break;
                    default:
                        // maxfps<N>: step-up ceiling for dynamic FPS (the
                        // user-specified FPS before a diagnosis override).
                        if (token.StartsWith("maxfps", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(6), out int parsedMax) &&
                            IsValidFps(parsedMax))
                        {
                            maxFps = parsedMax;
                            break;
                        }
                        // maxh<N>: step-up ceiling for dynamic resolution
                        // (the user-specified height before a diagnosis
                        // override).
                        if (token.StartsWith("maxh", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(4), out int parsedMaxH) &&
                            IsValidHeight(parsedMaxH))
                        {
                            maxHeight = parsedMaxH;
                            break;
                        }
                        // kbps<N>: exact target bitrate in kbps (500..50000, step 500; Issue #59).
                        if (token.StartsWith("kbps", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(4), out int parsedKbps) &&
                            IsValidBitrateKbps(parsedKbps))
                        {
                            bitrateKbps = parsedKbps;
                            break;
                        }
                        // opuskb<N>: Opus audio bitrate in kbps (24..256; default 128).
                        if (token.StartsWith("opuskb", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(6), out int parsedOpusKbps) &&
                            IsValidOpusBitrateKbps(parsedOpusKbps))
                        {
                            opusBitrateKbps = parsedOpusKbps;
                            break;
                        }
                        // kfms<N>: keyframe interval in milliseconds (500..10000; default 1000).
                        if (token.StartsWith("kfms", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(4), out int parsedKfMs) &&
                            IsValidKeyframeIntervalMs(parsedKfMs))
                        {
                            keyframeIntervalMs = parsedKfMs;
                            break;
                        }
                        // padhold<N|inf>: virtual gamepad grace period after disconnect (seconds or infinite).
                        if (token == "padholdinf")
                        {
                            gamepadHoldSec = -1;
                            break;
                        }
                        if (token.StartsWith("padhold", StringComparison.Ordinal) &&
                            int.TryParse(token.AsSpan(7), out int parsedHoldSec) &&
                            IsValidGamepadHoldSec(parsedHoldSec))
                        {
                            gamepadHoldSec = parsedHoldSec;
                            break;
                        }
                        return null;
                }
            }
            if (preferFecSplit && (!preferUdp || !preferDualUdp)) return null;
            if (probeOnly && !preferUdp) return null;
            hasFeatureField = true;
        }

        var hello = fields.AsSpan(0, fields.Length - (hasFeatureField ? 1 : 0));
        LoginMethod? method = hello switch
        {
            ["PFR1", _, _, _, _, _] or ["PFR1", _, _, _, _, _, _] => LoginMethod.LegacyPin,
            ["PFR2", _, "PAIR", _, _, _, _, _] or ["PFR2", _, "PAIR", _, _, _, _, _, _] => LoginMethod.Pair,
            ["PFR2", _, "REQUEST", "-", _, _, _, _] or ["PFR2", _, "REQUEST", "-", _, _, _, _, _] => LoginMethod.ApprovePair,
            ["PFR2", _, "DEVICE", "-", _, _, _, _] or ["PFR2", _, "DEVICE", "-", _, _, _, _, _] => LoginMethod.Registered,
            _ => null
        };
        if (method == null || fields[1].Length is < 1 or > 60 || fields[1].Any(char.IsControl)) return null;
        int baseLen = method == LoginMethod.LegacyPin ? 6 : 8;
        int monitorIndex = -1;
        if (hello.Length == baseLen + 1)
        {
            if (!int.TryParse(fields[baseLen], out monitorIndex) || monitorIndex is < -1 or > 15) return null;
        }
        int qOffset = baseLen - 3;
        if (!int.TryParse(fields[qOffset], out int height) || !IsValidHeight(height) ||
            !int.TryParse(fields[qOffset + 1], out int fps) || !IsValidFps(fps) ||
            !int.TryParse(fields[qOffset + 2], out int bitrate) || bitrate is < 1 or > 50) return null;
        return new StreamHello(fields[1], method.Value, fields[method == LoginMethod.LegacyPin ? 2 : 3],
            method == LoginMethod.LegacyPin ? "" : fields[4], height, fps, bitrate, monitorIndex,
            codec, adaptiveBitrate, preferOpus, preferUdp, supportsRumble, preferDualUdp, preferSubframes,
            preferUdpPcm, preferOpus5, preferFecSplit, probeOnly, maxFps, maxHeight, preferLargeVbv,
            UltraLowBitrate: ultraLowBitrate, NoAudio: noAudio, LocalCursor: localCursor,
            BitrateKbps: bitrateKbps, CenterFocusMode: centerFocusMode,
            OpusBitrateKbps: opusBitrateKbps, KeyframeIntervalMs: keyframeIntervalMs, GamepadHoldSec: gamepadHoldSec,
            PreferVbr: preferVbr, EncodeQuality: encodeQuality);
    }

    public ECDsa? ReadKey(out string keyId)
    {
        keyId = "";
        Span<byte> encoded = stackalloc byte[128];
        if (!Convert.TryFromBase64String(PublicKey, encoded, out int length)) return null;
        var key = ECDsa.Create();
        try
        {
            key.ImportSubjectPublicKeyInfo(encoded[..length], out int read);
            if (read == length && key.ExportParameters(false).Curve.Oid.Value == "1.2.840.10045.3.1.7" &&
                encoded[..length].SequenceEqual(key.ExportSubjectPublicKeyInfo()))
            {
                keyId = Convert.ToHexString(SHA256.HashData(encoded[..length]));
                return key;
            }
        }
        catch (CryptographicException) { }
        key.Dispose();
        return null;
    }

    public static async Task<byte[]?> VerifyAsync(Stream ssl, ECDsa key, CancellationToken token)
    {
        byte[] challenge = RandomNumberGenerator.GetBytes(32);
        await Wire.Write(ssl, Wire.Challenge, challenge, token);
        var (kind, proof) = await Wire.Read(ssl, 80, token);
        return kind == Wire.Proof && key.VerifyData(challenge, proof, HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)
            ? challenge
            : null;
    }

    public static string ConfirmationCode(string certFingerprint, string keyId, byte[] challenge)
    {
        byte[] prefix = Encoding.UTF8.GetBytes($"{certFingerprint.ToUpperInvariant()}:{keyId.ToUpperInvariant()}:");
        byte[] input = new byte[prefix.Length + challenge.Length];
        prefix.CopyTo(input, 0);
        challenge.CopyTo(input, prefix.Length);
        byte[] digest = SHA256.HashData(input);
        uint value = BinaryPrimitives.ReadUInt32BigEndian(digest);
        return (value % 10_000u).ToString("D4");
    }
}
