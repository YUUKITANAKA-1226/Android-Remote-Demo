using System.Diagnostics;
using System.Security.Cryptography;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal static class FfmpegSetup
{
    private const string ArchiveName = "ffmpeg-9.1-essentials_build";
    private const string DownloadUrl = "https://www.gyan.dev/ffmpeg/builds/packages/" + ArchiveName + ".7z";
    private const string ArchiveSha256 = "835B9A733445BA7A56A37A26CF7BDE84E2F3CE7DA2A8EC984276BB2ABB1B922C";

    public static string InstalledPath => Path.Combine(HostNetwork.DataDirectory, "FFmpeg", "ffmpeg.exe");

    public static async Task InstallAsync(string destination, CancellationToken token)
    {
        string directory = Path.GetDirectoryName(destination)!;
        Directory.CreateDirectory(directory);
        string job = Guid.NewGuid().ToString("N");
        string archive = Path.Combine(directory, job + ".7z");
        string executable = Path.Combine(directory, job + ".tmp");
        try
        {
            using var client = new HttpClient { Timeout = TimeSpan.FromMinutes(3) };
            using var response = await client.GetAsync(DownloadUrl, HttpCompletionOption.ResponseHeadersRead, token);
            response.EnsureSuccessStatusCode();
            using var deadline = CancellationTokenSource.CreateLinkedTokenSource(token);
            deadline.CancelAfter(TimeSpan.FromMinutes(3));
            await using (var package = await response.Content.ReadAsStreamAsync(deadline.Token))
            await using (var download = new FileStream(archive, FileMode.CreateNew, FileAccess.Write))
            {
                var buffer = new byte[64 * 1024];
                int total = 0;
                int count;
                while ((count = await package.ReadAsync(buffer, deadline.Token)) > 0)
                {
                    total += count;
                    if (total > 64 * 1024 * 1024) throw new IOException("FFmpegのダウンロードサイズが想定を超えました。");
                    await download.WriteAsync(buffer.AsMemory(0, count), deadline.Token);
                }
            }

            await using (var package = File.OpenRead(archive))
            {
                byte[] digest = await SHA256.HashDataAsync(package, deadline.Token);
                if (!CryptographicOperations.FixedTimeEquals(digest, Convert.FromHexString(ArchiveSha256)))
                    throw new IOException("FFmpegのダウンロードを検証できませんでした。");
            }

            await ExtractAsync(archive, executable, deadline.Token);
            token.ThrowIfCancellationRequested();
            File.Move(executable, destination, overwrite: true);
        }
        finally
        {
            File.Delete(archive);
            File.Delete(executable);
        }
    }

    private static async Task ExtractAsync(string archive, string destination, CancellationToken token)
    {
        var info = new ProcessStartInfo(Path.Combine(Environment.SystemDirectory, "tar.exe"))
        {
            CreateNoWindow = true, UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true
        };
        foreach (string argument in new[] { "-xOf", archive, ArchiveName + "/bin/ffmpeg.exe" })
            info.ArgumentList.Add(argument);
        using var extractor = Process.Start(info) ?? throw new IOException("Windowsのtar.exeを起動できませんでした。");
        var errors = extractor.StandardError.ReadToEndAsync(token);
        try
        {
            await using var file = new FileStream(destination, FileMode.CreateNew, FileAccess.Write);
            await extractor.StandardOutput.BaseStream.CopyToAsync(file, token);
            await extractor.WaitForExitAsync(token);
            if (extractor.ExitCode != 0 || file.Length == 0)
                throw new IOException($"FFmpegを展開できませんでした。{await errors}");
            await errors;
        }
        finally { if (!extractor.HasExited) extractor.Kill(); }
    }
}
