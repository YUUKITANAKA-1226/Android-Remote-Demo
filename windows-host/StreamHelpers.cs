namespace PocketFit.Hosting;

internal static class StreamHelpers
{
    public static async ValueTask<bool> ReadExactOrEofAsync(Stream stream, byte[] buffer, CancellationToken token)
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
