using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

namespace PocketFit.Hosting;

internal enum ApprovalOutcome { Approved, Rejected, TimedOut, Disconnected, Busy, CoolingDown, SessionActive }

internal sealed class HostState(Action<string> log)
{
    private const int MaxConcurrentHandshakes = 4;
    private const long ApprovalTimeoutMs = 60_000L;

    private readonly object gate = new();
    private readonly Dictionary<TcpClient, IPAddress> handshaking = [];
    private readonly PeerThrottleTable throttles = new(log);
    private TcpClient? active;
    private TcpClient? pendingApprovalSocket;
    private TaskCompletionSource? idle;
    private TaskCompletionSource<ApprovalOutcome>? approval;
    private HostApproval? pendingRequest;
    private string? streamingClient;
    private string? trustedKey;
    private bool remoteSession;
    private string pin = "";
    private DateTimeOffset expires;
    private int attempts;

    public string NewPin()
    {
        lock (gate)
        {
            pin = RandomNumberGenerator.GetInt32(1_000_000).ToString("D6");
            expires = DateTimeOffset.UtcNow.AddMinutes(5);
            attempts = 0;
            return pin;
        }
    }

    public bool CheckPin(string supplied)
    {
        lock (gate)
        {
            if (!HasValidPinLocked()) return false;
            if (!CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(pin), Encoding.UTF8.GetBytes(supplied)))
            {
                if (++attempts == 5) log("PIN attempts exceeded. Issue a new PIN to continue.");
                return false;
            }
            pin = "";
            return true;
        }
    }

    public bool TryBeginHandshake(TcpClient socket, IPAddress peer)
    {
        long now = Environment.TickCount64;
        lock (gate)
        {
            if (active != null) return false;
            if (throttles.IsAuthBlocked(peer, now)) return false;
            if (handshaking.Count >= MaxConcurrentHandshakes) return false;
            if (!IPAddress.IsLoopback(peer) && handshaking.Values.Contains(peer)) return false;

            handshaking[socket] = peer;
            if (idle == null || idle.Task.IsCompleted)
                idle = new(TaskCreationOptions.RunContinuationsAsynchronously);
            return true;
        }
    }

    public bool TryActivateSession(TcpClient socket, string? keyId, bool remote = false)
    {
        lock (gate)
        {
            if (active != null) return false;
            active = socket;
            trustedKey = keyId;
            remoteSession = remote;
            if (handshaking.Remove(socket, out var peer))
                throttles.Clear(peer);
            if (pendingApprovalSocket != null && pendingApprovalSocket != socket)
                approval?.TrySetResult(ApprovalOutcome.SessionActive);
            return true;
        }
    }

    public void RecordAuthFailure(IPAddress peer)
    {
        long now = Environment.TickCount64;
        lock (gate) throttles.RecordAuthFailure(peer, now);
    }

    public async Task<ApprovalOutcome> RequestApproval(TcpClient socket, IPAddress peer, string device, bool registersDevice, string? confirmationCode = null)
    {
        Task<ApprovalOutcome> pending;
        long now = Environment.TickCount64;
        lock (gate)
        {
            if (active != null) return ApprovalOutcome.SessionActive;
            if (!handshaking.ContainsKey(socket) || !socket.Connected) return ApprovalOutcome.Disconnected;
            if (throttles.IsApprovalBlocked(peer, now))
                return ApprovalOutcome.CoolingDown;
            if (approval != null) return ApprovalOutcome.Busy;

            approval = new(TaskCreationOptions.RunContinuationsAsynchronously);
            pending = approval.Task;
            pendingApprovalSocket = socket;
            pendingRequest = new HostApproval(Guid.NewGuid(), device, registersDevice, confirmationCode);
        }
        log(confirmationCode is { Length: > 0 }
            ? $"{device} requests access (code: {confirmationCode}, 60 seconds)."
            : $"{device} requests access (60 seconds).");

        ApprovalOutcome outcome = ApprovalOutcome.TimedOut;
        try
        {
            long deadline = Environment.TickCount64 + ApprovalTimeoutMs;
            while (Environment.TickCount64 < deadline)
            {
                if (await Task.WhenAny(pending, Task.Delay(250)) == pending)
                {
                    outcome = await pending;
                    return outcome;
                }
                if (socket.Client is not { } connection ||
                    (connection.Poll(0, SelectMode.SelectRead) && connection.Available == 0))
                {
                    outcome = ApprovalOutcome.Disconnected;
                    return outcome;
                }
            }
            outcome = ApprovalOutcome.TimedOut;
            return outcome;
        }
        finally
        {
            long finishedAt = Environment.TickCount64;
            lock (gate)
            {
                if (pendingApprovalSocket == socket)
                {
                    approval = null;
                    pendingRequest = null;
                    pendingApprovalSocket = null;
                }
                throttles.ApplyApprovalOutcome(peer, outcome, finishedAt);
            }
        }
    }

    public bool Respond(Guid id, bool accepted)
    {
        lock (gate)
        {
            return pendingRequest?.Id == id &&
                approval?.TrySetResult(accepted ? ApprovalOutcome.Approved : ApprovalOutcome.Rejected) == true;
        }
    }

    public bool RejectPending()
    {
        lock (gate) return approval?.TrySetResult(ApprovalOutcome.Rejected) == true;
    }

    public void SetStreamingClient(string name) { lock (gate) streamingClient = name; }

    public void Disconnect(string keyId)
    {
        lock (gate)
        {
            if (trustedKey == keyId) active?.Dispose();
        }
    }

    // インターネットモード（設計書 3.2/3.3）：遠隔セッションだけを切断する。
    // LAN 接続中のセッションは対象外。
    public void DisconnectRemote(string keyId)
    {
        lock (gate)
        {
            if (remoteSession && trustedKey == keyId) active?.Dispose();
        }
    }

    public void DisconnectRemoteSessions()
    {
        lock (gate)
        {
            if (remoteSession) active?.Dispose();
        }
    }

    public bool IsRemoteSessionActive
    {
        get { lock (gate) return active != null && remoteSession; }
    }

    public HostStatus GetStatus(VideoListener? video, bool bluetoothListening, string? bluetoothClient, int usbDevices = 0)
    {
        lock (gate)
        {
            var visiblePin = video != null && HasValidPinLocked() ? pin : null;
            var awaiting = approval?.Task.IsCompleted == false ? pendingRequest : null;
            return new HostStatus(video, visiblePin, awaiting, streamingClient, bluetoothListening, bluetoothClient, usbDevices);
        }
    }

    private bool HasValidPinLocked() => pin.Length > 0 && expires > DateTimeOffset.UtcNow && attempts < 5;

    public void Disconnect()
    {
        lock (gate)
        {
            approval?.TrySetResult(ApprovalOutcome.Rejected);
            active?.Dispose();
            foreach (var socket in handshaking.Keys) socket.Dispose();
        }
    }

    public void Release(TcpClient socket)
    {
        lock (gate)
        {
            handshaking.Remove(socket);
            if (pendingApprovalSocket == socket)
                approval?.TrySetResult(ApprovalOutcome.Disconnected);
            if (active == socket)
            {
                active = null;
                streamingClient = null;
                trustedKey = null;
                remoteSession = false;
            }
            if (active == null && handshaking.Count == 0)
                idle?.TrySetResult();
        }
    }

    public Task WhenIdle() { lock (gate) return idle?.Task ?? Task.CompletedTask; }
}
