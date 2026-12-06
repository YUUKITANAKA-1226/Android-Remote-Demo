using System.Buffers.Binary;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text.Json;

namespace PocketFit.Hosting;

public sealed class ServiceIpcServer(Func<ServiceRequest, ServiceCaller, CancellationToken, Task<ServiceResponse>> handler, Action<string> log)
{
    public const string PipeName = "PocketFitRemote.Service";
    internal const int MaxMessageBytes = 512 * 1024;

    public static bool IsCurrentProcessElevatedAdmin() => CallerIdentity.IsCurrentProcessElevatedAdmin();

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

                if (!CallerIdentity.TryInspectCaller(pipe, out var caller))
                {
                    log("Rejected IPC connection: caller identity could not be verified.");
                    await WriteResponseAsync(pipe, new ServiceResponse(false, "IPC access denied."), timeout.Token);
                    return;
                }

                if (!caller.IsElevatedAdmin && (!caller.IsTrustedExecutable || caller.SessionId != CallerIdentity.SelfSessionId))
                {
                    log($"Rejected IPC action '{request.Action}' from untrusted caller (PID {caller.ProcessId}, session {caller.SessionId}, exe={caller.ExecutablePath ?? "unknown"}).");
                    await WriteResponseAsync(pipe, new ServiceResponse(false, "IPC access denied."), timeout.Token);
                    return;
                }

                ServiceResponse response;
                try
                {
                    response = await handler(request, caller, stop);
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
        if (!await StreamHelpers.ReadExactOrEofAsync(stream, header, token)) return null;
        int length = BinaryPrimitives.ReadInt32BigEndian(header);
        if (length <= 0 || length > maxBytes) throw new IOException("IPC frame length out of bounds.");
        var payload = new byte[length];
        if (!await StreamHelpers.ReadExactOrEofAsync(stream, payload, token)) throw new EndOfStreamException();
        return payload;
    }

    private static Task WriteResponseAsync(Stream stream, ServiceResponse response, CancellationToken token) =>
        WriteFrameAsync(stream, JsonSerializer.SerializeToUtf8Bytes(response), token);
}

public static class ServiceIpcClient
{
    public static async Task<ServiceResponse?> TrySendAsync(ServiceRequest request, int timeoutMs = 1500, CancellationToken token = default)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", ServiceIpcServer.PipeName, PipeDirection.InOut,
                PipeOptions.Asynchronous, TokenImpersonationLevel.Identification);
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(timeoutMs);
            await pipe.ConnectAsync(deadline.Token);
            await ServiceIpcServer.WriteFrameAsync(pipe, JsonSerializer.SerializeToUtf8Bytes(request), deadline.Token);
            byte[]? payload = await ServiceIpcServer.ReadFrameAsync(pipe, ServiceIpcServer.MaxMessageBytes, deadline.Token);
            return payload == null ? null : JsonSerializer.Deserialize<ServiceResponse>(payload);
        }
        catch (Exception ex) when (ex is IOException or TimeoutException or OperationCanceledException or UnauthorizedAccessException or JsonException)
        {
            return null;
        }
    }
}
