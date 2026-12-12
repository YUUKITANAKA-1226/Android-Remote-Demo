using System.Threading.Channels;

// Exactly one writer owns the socket after READY. A slow peer cannot
// accumulate unbounded replies or replace a pending heartbeat with rumble.
internal sealed class RfcommResponses
{
    private readonly Channel<byte[]?> queue = Channel.CreateBounded<byte[]?>(
        new BoundedChannelOptions(16) { SingleReader = true });
    private readonly object gate = new();
    private byte[]? latestRumble;

    public void Pong(bool? ready)
    {
        byte[] payload = ready.HasValue ? [ready.Value ? (byte)1 : (byte)0] : [];
        if (!queue.Writer.TryWrite(payload))
            throw new IOException("RFCOMM response queue full.");
    }

    public void Rumble(byte left, byte right)
    {
        lock (gate)
        {
            if (latestRumble == null && !queue.Writer.TryWrite(null)) return;
            latestRumble = [left, right];
        }
    }

    public async Task SendAsync(Stream stream, CancellationToken stop)
    {
        await foreach (var pong in queue.Reader.ReadAllAsync(stop))
        {
            stop.ThrowIfCancellationRequested();
            byte[] payload;
            if (pong != null) payload = pong;
            else lock (gate)
            {
                payload = latestRumble!;
                latestRumble = null;
            }
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
            timeout.CancelAfter(TimeSpan.FromSeconds(8));
            await Wire.Write(stream, pong == null ? Wire.Rumble : Wire.Pong, payload, timeout.Token);
        }
    }
}
