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
    string? WorkerVersion = null);

public sealed record ServiceRequest(
    string Action,
    Guid? RequestId = null,
    string? KeyId = null,
    ServiceSettings? Settings = null,
    bool IncludeLogs = true);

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
