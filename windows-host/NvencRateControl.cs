using System.IO.MemoryMappedFiles;

// One writer per session (WatchVideoThroughput). An older helper has no mapping.
internal sealed class NvencRateControl
{
    private bool disabled;

    public async Task<bool> TryApply(int pid, int rate, CancellationToken token, Action<string> log)
    {
        int kbps = rate <= 50 ? rate * 1000 : rate;
        if (disabled || pid == 0 || kbps is < 500 or > 50_000) return false;
        // Write integer Mbps (1..50) when exact for compatibility with older helpers;
        // write kbps (500..50000) for fractional 500 kbps steps.
        int signalValue = kbps % 1000 == 0 ? kbps / 1000 : kbps;
        token.ThrowIfCancellationRequested();
        string failure = "acknowledgement timeout";
        try
        {
            using var map = MemoryMappedFile.OpenExisting($@"Local\PocketFitNvencRate.{pid}",
                MemoryMappedFileRights.ReadWrite);
            using var slot = map.CreateViewAccessor(0, sizeof(int));
            slot.Write(0, signalValue);
            long deadline = Environment.TickCount64 + 500;
            do
            {
                await Task.Delay(5, token);
                int result = slot.ReadInt32(0);
                if (result == 0) return true;
                if (result < 0)
                {
                    failure = "encoder rejected change";
                    break;
                }
            } while (Environment.TickCount64 < deadline);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            failure = ex.Message;
        }
        disabled = true;
        log($"NVENC bitrate control: {failure}. Using capture restarts for this session.");
        return false;
    }
}
