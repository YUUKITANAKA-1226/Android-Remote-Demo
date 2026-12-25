using System.Text.Json;
using System.Text.Json.Serialization;

namespace PocketFit.Hosting;

public static class ServiceActions
{
    public const string Status = "status";
    public const string Start = "start";
    public const string Stop = "stop";
    public const string Disconnect = "disconnect";
    public const string NewPin = "new_pin";
    public const string Approve = "approve";
    public const string Reject = "reject";
    public const string ForgetDevice = "forget_device";
    public const string SetRemoteAllowed = "set_remote_allowed";
    public const string SetRemotePin = "set_remote_pin";
    public const string UnlockRemote = "unlock_remote";
    public const string UpdateSettings = "update_settings";
    public const string SetupFfmpeg = "setup_ffmpeg";
    public const string SetupViiper = "setup_viiper";
}

public static class ServiceToolLabels
{
    public const string Ffmpeg = "FFmpeg";
    public const string Viiper = "VIIPER";
}

public sealed record ServiceSettings
{
    public bool Bluetooth { get; init; } = true;
    public bool Video { get; init; } = true;
    public string? Address { get; init; }
    public string Encoder { get; init; } = "cpu";
    public string? MonitorId { get; init; }
    public bool MutePcSpeaker { get; init; }
    public bool Auto1080pSingleMonitor { get; init; }
    public bool AutoStart { get; init; } = true;

    public static readonly TuningRange KeyframeThrottleMsRange = new(100, 2_000, 250);
    public static readonly TuningRange KeyframeIntervalMsRange = new(250, 4_000, 1_000);
    public static readonly TuningRange UdpBurstPacketsRange = new(1, 32, 8);
    public static readonly TuningRange UdpPaceUsRange = new(0, 500, 80);
    public static readonly TuningRange UdpPaceThresholdShardsRange = new(0, 64, 12);
    public static readonly TuningRange MinButtonHoldMsRange = new(0, 100, 20);
    public static readonly TuningRange AbrMinMbpsRange = new(1, 20, 6);
    public static readonly TuningRange AbrRecoveryDelayMsRange = new(1_000, 60_000, 10_000);
    // Test hook: simulate a lossy network by dropping this % of outgoing UDP media packets.
    public static readonly TuningRange UdpDropPercentRange = new(0, 50, 0);
    // Test hook: cap the UDP media send rate (step 6 bandwidth-limited
    // testing) so the adaptive tier can be exercised under a narrow pipe.
    // 0 = no limit. Useful test range is roughly 1,000–20,000 kbps.
    public static readonly TuningRange UdpBandwidthLimitKbpsRange = new(0, 50_000, 0);

    [JsonPropertyName("keyframe_throttle_ms"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? KeyframeThrottleMs { get; init; } = KeyframeThrottleMsRange.Default;

    [JsonPropertyName("keyframe_interval_ms"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? KeyframeIntervalMs { get; init; } = KeyframeIntervalMsRange.Default;

    [JsonPropertyName("udp_burst_packets"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? UdpBurstPackets { get; init; } = UdpBurstPacketsRange.Default;

    [JsonPropertyName("udp_pace_us"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? UdpPaceUs { get; init; } = UdpPaceUsRange.Default;

    [JsonPropertyName("udp_pace_threshold_shards"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? UdpPaceThresholdShards { get; init; } = UdpPaceThresholdShardsRange.Default;

    [JsonPropertyName("min_button_hold_ms"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? MinButtonHoldMs { get; init; } = MinButtonHoldMsRange.Default;

    [JsonPropertyName("abr_min_mbps"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? AbrMinMbps { get; init; } = AbrMinMbpsRange.Default;

    [JsonPropertyName("abr_recovery_delay_ms"), JsonConverter(typeof(TuningIntegerConverter))]
    public int? AbrRecoveryDelayMs { get; init; } = AbrRecoveryDelayMsRange.Default;

    [JsonPropertyName("nvenc_event_capture"), JsonConverter(typeof(TuningBooleanConverter))]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? NvencEventCapture { get; init; }

    [JsonPropertyName("udp_per_packet_pacing"), JsonConverter(typeof(TuningBooleanConverter))]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? UdpPerPacketPacing { get; init; }

    [JsonPropertyName("udp_drop_percent"), JsonConverter(typeof(TuningIntegerConverter))]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? UdpDropPercent { get; init; }

    [JsonPropertyName("udp_bandwidth_limit_kbps"), JsonConverter(typeof(TuningIntegerConverter))]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? UdpBandwidthLimitKbps { get; init; }

    [JsonPropertyName("viiper_defer_release"), JsonConverter(typeof(TuningBooleanConverter))]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? ViiperDeferRelease { get; init; }

    [JsonPropertyName("center_focus_mode")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? CenterFocusMode { get; init; }

    public static string NormalizeCenterFocusMode(string? value) =>
        value?.Trim().ToLowerInvariant() switch
        {
            "strong" => "strong",
            "chroma" or "chroma_keep" or "chromakeep" => "chroma",
            _ => "off"
        };

    public ServiceSettings ClampTuning() => this with
    {
        KeyframeThrottleMs = KeyframeThrottleMsRange.Clamp(KeyframeThrottleMs),
        KeyframeIntervalMs = KeyframeIntervalMsRange.Clamp(KeyframeIntervalMs),
        UdpBurstPackets = UdpBurstPacketsRange.Clamp(UdpBurstPackets),
        UdpPaceUs = UdpPaceUsRange.Clamp(UdpPaceUs),
        UdpPaceThresholdShards = UdpPaceThresholdShardsRange.Clamp(UdpPaceThresholdShards),
        MinButtonHoldMs = MinButtonHoldMsRange.Clamp(MinButtonHoldMs),
        AbrMinMbps = AbrMinMbpsRange.Clamp(AbrMinMbps),
        AbrRecoveryDelayMs = AbrRecoveryDelayMsRange.Clamp(AbrRecoveryDelayMs),
        UdpDropPercent = UdpDropPercentRange.Clamp(UdpDropPercent),
        UdpBandwidthLimitKbps = UdpBandwidthLimitKbpsRange.Clamp(UdpBandwidthLimitKbps),
        CenterFocusMode = CenterFocusMode is null ? null : NormalizeCenterFocusMode(CenterFocusMode)
    };

    internal GamepadTiming ResolveGamepadTiming() => new(
        MinButtonHoldMsRange.Clamp(MinButtonHoldMs),
        ViiperDeferRelease ?? !string.Equals(Environment.GetEnvironmentVariable("POCKETFIT_VIIPER_DEFER_RELEASE"), "0", StringComparison.Ordinal));

    public readonly record struct TuningRange(int Min, int Max, int Default)
    {
        public int Clamp(int? value) => Math.Clamp(value ?? Default, Min, Max);
    }
}

internal readonly record struct GamepadTiming(int MinButtonHoldMs, bool DeferRelease);

// A malformed tuning field should fall back independently of unrelated service settings.
internal sealed class TuningIntegerConverter : JsonConverter<int?>
{
    public TuningIntegerConverter() { }

    public override int? Read(ref Utf8JsonReader reader, Type type, JsonSerializerOptions options)
    {
        if (reader.TokenType == JsonTokenType.Number && reader.TryGetDouble(out double number) &&
            number == Math.Truncate(number))
            return (int)Math.Clamp(number, int.MinValue, int.MaxValue);

        reader.Skip();
        return null;
    }

    public override void Write(Utf8JsonWriter writer, int? value, JsonSerializerOptions options)
    {
        if (value is int number) writer.WriteNumberValue(number);
        else writer.WriteNullValue();
    }
}

internal sealed class TuningBooleanConverter : JsonConverter<bool?>
{
    public TuningBooleanConverter() { }
    public override bool HandleNull => true;

    public override bool? Read(ref Utf8JsonReader reader, Type type, JsonSerializerOptions options)
    {
        if (reader.TokenType == JsonTokenType.True) return true;
        if (reader.TokenType == JsonTokenType.False) return false;

        reader.Skip();
        return null;
    }

    public override void Write(Utf8JsonWriter writer, bool? value, JsonSerializerOptions options)
    {
        if (value is bool enabled) writer.WriteBooleanValue(enabled);
        else writer.WriteNullValue();
    }
}

public sealed record ServiceMonitorInfo(string Id, string Label);

public sealed record ServiceSnapshot(
    bool Running,
    bool Stopping,
    bool SecureDesktopCapable,
    bool InstallingTool,
    string? InstallingLabel,
    string? VideoAddress,
    int VideoPort,
    string? Fingerprint,
    string? TailscaleAddress,
    string? Pin,
    HostApproval? Approval,
    string? StreamingClient,
    bool BluetoothListening,
    string? BluetoothClient,
    string? ActiveDesktop,
    bool FfmpegReady,
    string? FfmpegPath,
    bool ViiperReady,
    bool UsbIpDriverInstalled,
    string ViiperStatus,
    string? VirtualAudioSinkName,
    ServiceSettings Settings,
    IReadOnlyList<ServiceMonitorInfo> Monitors,
    IReadOnlyList<string> LocalAddresses,
    IReadOnlyList<TrustedDevice> TrustedDevices,
    IReadOnlyList<string> Logs,
    IReadOnlyList<string>? AvailableEncoders = null,
    string? WorkerVersion = null,
    bool RemoteLocked = false,
    string? RemoteLockInfo = null,
    bool RemotePinSet = false);

public sealed record ServiceRequest(
    string Action,
    Guid? RequestId = null,
    string? KeyId = null,
    ServiceSettings? Settings = null,
    bool IncludeLogs = true,
    bool? RemoteAllowed = null,
    string? RemotePin = null);

public sealed record ServiceResponse(
    bool Ok,
    string? Error = null,
    ServiceSnapshot? Snapshot = null);

public sealed record ServiceCaller(
    uint ProcessId,
    uint SessionId,
    string? ExecutablePath,
    bool IsElevatedAdmin,
    bool IsTrustedExecutable);
