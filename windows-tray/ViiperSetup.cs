using System.Security.Cryptography;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal static class ViiperSetup
{
    private const string DownloadUrl = "https://github.com/Alia5/VIIPER/releases/download/v0.9.0/viiper-windows-amd64.exe";
    private const string BinarySha256 = "142C144F6ABEE8B8A5F6A1ABBC7018683444DE71D2E45102CDE6AAAB9B2223E6";

    public static async Task InstallAsync(string destination, CancellationToken token)
    {
        string directory = Path.GetDirectoryName(destination)!;
        Directory.CreateDirectory(directory);
        string temporary = Path.Combine(directory, Guid.NewGuid().ToString("N") + ".tmp");
        try
        {
            using var client = new HttpClient { Timeout = TimeSpan.FromMinutes(2) };
            client.DefaultRequestHeaders.UserAgent.ParseAdd("PocketFitRemote/0.1");
            using var response = await client.GetAsync(DownloadUrl, HttpCompletionOption.ResponseHeadersRead, token);
            response.EnsureSuccessStatusCode();
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(TimeSpan.FromMinutes(2));

            await using (var remote = await response.Content.ReadAsStreamAsync(deadline.Token))
            await using (var file = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write))
            {
                var buffer = new byte[64 * 1024];
                int total = 0;
                int count;
                while ((count = await remote.ReadAsync(buffer, deadline.Token)) > 0)
                {
                    total += count;
                    if (total > 32 * 1024 * 1024) throw new IOException("VIIPERのダウンロードサイズが想定を超えました。");
                    await file.WriteAsync(buffer.AsMemory(0, count), deadline.Token);
                }
            }

            await using (var file = File.OpenRead(temporary))
            {
                byte[] digest = await SHA256.HashDataAsync(file, deadline.Token);
                if (!CryptographicOperations.FixedTimeEquals(digest, Convert.FromHexString(BinarySha256)))
                    throw new IOException("VIIPERのダウンロードを検証できませんでした。");
            }

            token.ThrowIfCancellationRequested();
            File.Move(temporary, destination, overwrite: true);
        }
        finally
        {
            if (File.Exists(temporary)) File.Delete(temporary);
        }
    }
}
