using System.Buffers.Binary;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Text.Json;

namespace PocketFit.Hosting;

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
    IReadOnlyList<string>? AvailableEncoders = null);

public sealed record ServiceRequest(
    string Action,
    Guid? RequestId = null,
    string? KeyId = null,
    ServiceSettings? Settings = null);

public sealed record ServiceResponse(
    bool Ok,
    string? Error = null,
    ServiceSnapshot? Snapshot = null);

public sealed class ServiceIpcServer(Func<ServiceRequest, CancellationToken, Task<ServiceResponse>> handler, Action<string> log)
{
    public const string PipeName = "PocketFitRemote.Service";
    private const int MaxMessageBytes = 512 * 1024;

    public async Task RunAsync(CancellationToken stop)
    {
        var security = BuildPipeSecurity();
        while (!stop.IsCancellationRequested)
        {
            NamedPipeServerStream? server = null;
            try
            {
                server = NamedPipeServerStreamAcl.Create(
                    PipeName,
                    PipeDirection.InOut,
                    NamedPipeServerStream.MaxAllowedServerInstances,
                    PipeTransmissionMode.Byte,
                    PipeOptions.Asynchronous,
                    inBufferSize: 16 * 1024,
                    outBufferSize: 64 * 1024,
                    security);
                await server.WaitForConnectionAsync(stop);
                var connected = server;
                server = null;
                _ = HandleClientAsync(connected, stop);
            }
            catch (OperationCanceledException) when (stop.IsCancellationRequested)
            {
                server?.Dispose();
                break;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                server?.Dispose();
                log($"Service IPC listener error: {ex.Message}");
                try { await Task.Delay(500, stop); }
                catch (OperationCanceledException) { break; }
            }
        }
    }

    private async Task HandleClientAsync(NamedPipeServerStream pipe, CancellationToken stop)
    {
        try
        {
            await using (pipe)
            {
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
                timeout.CancelAfter(TimeSpan.FromSeconds(10));
                byte[]? payload = await ReadFrameAsync(pipe, MaxMessageBytes, timeout.Token);
                if (payload == null) return;

                ServiceRequest? request;
                try { request = JsonSerializer.Deserialize<ServiceRequest>(payload); }
                catch (JsonException)
                {
                    await WriteResponseAsync(pipe, new ServiceResponse(false, "Invalid IPC request."), timeout.Token);
                    return;
                }

                if (request == null || string.IsNullOrWhiteSpace(request.Action))
                {
                    await WriteResponseAsync(pipe, new ServiceResponse(false, "Missing IPC action."), timeout.Token);
                    return;
                }

                ServiceResponse response;
                try
                {
                    response = await handler(request, stop);
                }
                catch (Exception ex) when (ex is IOException or InvalidOperationException or UnauthorizedAccessException)
                {
                    response = new ServiceResponse(false, ex.Message);
                }

                await WriteResponseAsync(pipe, response, timeout.Token);
            }
        }
        catch (Exception ex) when (ex is IOException or OperationCanceledException or ObjectDisposedException) { }
    }

    internal static PipeSecurity BuildPipeSecurity()
    {
        var security = new PipeSecurity();
        // D:P  = Protected DACL (no SACL -> Windows treats pipe Mandatory Level as Medium by default,
        //        so Medium-IL Tray UI can connect while Low-IL sandboxes are blocked by No-Write-Up).
        // (D;;GA;;;NU)   = Explicitly deny Network logon (SMB / LAN)
        // (D;;GA;;;AN)   = Explicitly deny Anonymous logon
        // (A;;GA;;;SY)   = Allow LocalSystem full control
        // (A;;GA;;;BA)   = Allow Builtin Administrators full control
        // (A;;GRGW;;;IU) = Allow local Interactive user GenericRead + GenericWrite
        const string dacl = "D:P(D;;GA;;;NU)(D;;GA;;;AN)(A;;GA;;;SY)(A;;GA;;;BA)(A;;GRGW;;;IU)";
        security.SetSecurityDescriptorSddlForm(dacl, AccessControlSections.Access);
        return security;
    }

    internal static async Task WriteFrameAsync(Stream stream, byte[] payload, CancellationToken token)
    {
        var frame = new byte[4 + payload.Length];
        BinaryPrimitives.WriteInt32BigEndian(frame, payload.Length);
        payload.CopyTo(frame.AsSpan(4));
        await stream.WriteAsync(frame, token);
    }

    internal static async Task<byte[]?> ReadFrameAsync(Stream stream, int maxBytes, CancellationToken token)
    {
        var header = new byte[4];
        if (!await ReadExactOrEofAsync(stream, header, token)) return null;
        int length = BinaryPrimitives.ReadInt32BigEndian(header);
        if (length <= 0 || length > maxBytes) throw new IOException("IPC frame length out of bounds.");
        var payload = new byte[length];
        if (!await ReadExactOrEofAsync(stream, payload, token)) throw new EndOfStreamException();
        return payload;
    }

    private static Task WriteResponseAsync(Stream stream, ServiceResponse response, CancellationToken token) =>
        WriteFrameAsync(stream, JsonSerializer.SerializeToUtf8Bytes(response), token);

    private static async Task<bool> ReadExactOrEofAsync(Stream stream, byte[] buffer, CancellationToken token)
    {
        int offset = 0;
        while (offset < buffer.Length)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, buffer.Length - offset), token);
            if (read == 0)
            {
                if (offset == 0) return false;
                throw new EndOfStreamException();
            }
            offset += read;
        }
        return true;
    }
}

public static class ServiceIpcClient
{
    public static async Task<ServiceResponse?> TrySendAsync(ServiceRequest request, int timeoutMs = 1500, CancellationToken token = default)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", ServiceIpcServer.PipeName, PipeDirection.InOut, PipeOptions.Asynchronous);
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(timeoutMs);
            await pipe.ConnectAsync(deadline.Token);
            await ServiceIpcServer.WriteFrameAsync(pipe, JsonSerializer.SerializeToUtf8Bytes(request), deadline.Token);
            byte[]? payload = await ServiceIpcServer.ReadFrameAsync(pipe, 512 * 1024, deadline.Token);
            return payload == null ? null : JsonSerializer.Deserialize<ServiceResponse>(payload);
        }
        catch (Exception ex) when (ex is IOException or TimeoutException or OperationCanceledException or UnauthorizedAccessException or JsonException)
        {
            return null;
        }
    }
}
