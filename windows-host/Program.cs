using System.Net;
using PocketFit.Hosting;

if (args.Length == 0 || args.Contains("--help"))
{
    Console.WriteLine("Pocket Fit Host: dotnet run --project windows-host -- <LAN IPv4> [ffmpeg.exe] [nvenc|amf|qsv|cpu] [--rfcomm]");
    Console.WriteLine("Bluetooth input only: dotnet run --project windows-host -- --rfcomm");
    Console.WriteLine("Available addresses: " + string.Join(", ", HostNetwork.GetLocalAddresses()));
    return;
}

var useBluetooth = args.Contains("--rfcomm");
var positionals = args.Where(argument => argument != "--rfcomm").ToArray();
IPAddress? address = null;
var encoder = positionals.ElementAtOrDefault(2) ?? "nvenc";
if (!OperatingSystem.IsWindows() || positionals.Length > 3 ||
    (positionals.Length == 0 ? !useBluetooth : !IPAddress.TryParse(positionals[0], out address) || !HostNetwork.IsLocal(address)) ||
    encoder is not ("nvenc" or "amf" or "qsv" or "cpu"))
{
    Console.Error.WriteLine("Specify a private IPv4 address on this Windows PC and a supported encoder. See --help.");
    Environment.ExitCode = 1;
    return;
}

var options = new HostOptions(address, positionals.ElementAtOrDefault(1) ?? "ffmpeg.exe", encoder, useBluetooth);
using var shutdown = new CancellationTokenSource();
var host = new HostRuntime(options, Console.WriteLine, pin => Console.WriteLine($"PIN: {pin} (valid for 5 minutes)"),
    video => Console.WriteLine("Certificate SHA-256: " + video.Fingerprint));
Console.CancelKeyPress += (_, e) => { e.Cancel = true; shutdown.Cancel(); };
Console.WriteLine("Commands: a = approve video, d = disconnect, p = new video PIN, q = quit");
var run = host.RunAsync(shutdown.Token);
_ = Task.Run(() =>
{
    while (!shutdown.IsCancellationRequested && Console.ReadLine() is { } line)
    {
        switch (line.Trim().ToLowerInvariant())
        {
            case "a":
                if (host.Status.Approval is not { } request || !host.Approve(request.Id)) Console.WriteLine("No pending request.");
                break;
            case "d": host.Disconnect(); break;
            case "p": host.NewPin(); break;
            case "q": shutdown.Cancel(); return;
        }
    }
});
try { await run; }
catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.Net.Sockets.SocketException or InvalidOperationException)
{
    Console.Error.WriteLine(error.Message);
    Environment.ExitCode = 1;
}
