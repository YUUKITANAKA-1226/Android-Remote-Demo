using System.IO.MemoryMappedFiles;

// One writer per session (WatchVideoThroughput). An older helper has no mapping.
internal sealed class NvencRateControl
{
    private bool disabled;

    public async Task<bool> TryApply(int pid, int mbps, CancellationToken token, Action<string> log)
    {
        if (disabled || pid == 0 || mbps is < 1 or > 50) return false;
        token.ThrowIfCancellationRequested();
        string failure = "acknowledgement timeout";
        try
        {
            using var map = MemoryMappedFile.OpenExisting($@"Local\PocketFitNvencRate.{pid}",
                MemoryMappedFileRights.ReadWrite);
            using var slot = map.CreateViewAccessor(0, sizeof(int));
            slot.Write(0, mbps);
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
