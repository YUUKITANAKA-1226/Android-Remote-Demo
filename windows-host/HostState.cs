using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;

namespace PocketFit.Hosting;

internal sealed class HostState(Action<string> log)
{
    private readonly object gate = new();
    private TcpClient? active;
    private TaskCompletionSource? finished;
    private TaskCompletionSource<bool>? approval;
    private HostApproval? pendingRequest;
    private string? streamingClient;
    private string? trustedKey;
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
            if (pin.Length == 0 || DateTimeOffset.UtcNow > expires || attempts >= 5) return false;
            if (!CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(pin), Encoding.UTF8.GetBytes(supplied)))
            {
                if (++attempts == 5) log("PIN attempts exceeded. Issue a new PIN to continue.");
                return false;
            }
            pin = "";
            return true;
        }
    }

    public bool TryReserve(TcpClient socket)
    {
        lock (gate)
        {
            if (active != null) return false;
            active = socket;
            finished = new(TaskCreationOptions.RunContinuationsAsynchronously);
            return true;
        }
    }

    public async Task<bool> RequestApproval(TcpClient socket, string device, bool registersDevice, string? confirmationCode = null)
    {
        Task<bool> pending;
        lock (gate)
        {
            if (active != socket || !socket.Connected) return false;
            approval = new(TaskCreationOptions.RunContinuationsAsynchronously);
            pending = approval.Task;
            pendingRequest = new HostApproval(Guid.NewGuid(), device, registersDevice, confirmationCode);
        }
        log(confirmationCode is { Length: > 0 }
            ? $"{device} requests access (code: {confirmationCode}, 60 seconds)."
            : $"{device} requests access (60 seconds).");
        try
        {
            var timer = System.Diagnostics.Stopwatch.StartNew();
            while (timer.Elapsed < TimeSpan.FromSeconds(60))
            {
                if (await Task.WhenAny(pending, Task.Delay(250)) == pending) return await pending;
                if (socket.Client is not { } connection ||
                    (connection.Poll(0, SelectMode.SelectRead) && connection.Available == 0)) return false;
            }
            return false;
        }
        finally
        {
            lock (gate)
            {
                approval = null;
                pendingRequest = null;
            }
        }
    }

    public bool Respond(Guid id, bool accepted)
    {
        lock (gate) return pendingRequest?.Id == id && approval?.TrySetResult(accepted) == true;
    }

    public void SetStreamingClient(string name) { lock (gate) streamingClient = name; }

    public void Authenticate(string keyId) { lock (gate) trustedKey = keyId; }

    public void Disconnect(string keyId)
    {
        lock (gate)
        {
            if (trustedKey == keyId) active?.Dispose();
        }
    }

    public HostStatus GetStatus(VideoListener? video, bool bluetoothListening, string? bluetoothClient, int usbDevices = 0)
    {
        lock (gate)
        {
            var visiblePin = video != null && pin.Length > 0 && expires > DateTimeOffset.UtcNow && attempts < 5 ? pin : null;
            var awaiting = approval?.Task.IsCompleted == false ? pendingRequest : null;
            return new HostStatus(video, visiblePin, awaiting, streamingClient, bluetoothListening, bluetoothClient, usbDevices);
        }
    }

    public void Disconnect()
    {
        lock (gate)
        {
            approval?.TrySetResult(false);
            active?.Dispose();
        }
    }

    public void Release(TcpClient socket)
    {
        lock (gate)
        {
            if (active != socket) return;
            active = null;
            streamingClient = null;
            trustedKey = null;
            finished?.TrySetResult();
        }
    }

    public Task WhenIdle() { lock (gate) return finished?.Task ?? Task.CompletedTask; }
}
