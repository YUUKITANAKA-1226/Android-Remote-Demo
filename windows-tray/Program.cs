using PocketFit.Hosting;

namespace PocketFit.Tray;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        if (args.Contains("--service"))
        {
            string exe = Environment.ProcessPath ?? Application.ExecutablePath;
            return WindowsServiceHost.Run(exe);
        }

        if (args.Contains("--worker"))
        {
            return ServiceWorker.Run(args);
        }

        if (args.Contains("--install-service"))
        {
            return RunServiceInstall(args);
        }

        if (args.Contains("--uninstall-service"))
        {
            return RunServiceUninstall();
        }

        using var instance = new Mutex(true, @"Local\PocketFitRemote.Tray", out bool first);
        using var open = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\PocketFitRemote.ShowTray");
        if (!first)
        {
            open.Set();
            return 0;
        }

        ApplicationConfiguration.Initialize();
        using var form = new HostForm(args.Contains("--minimized"));
        _ = form.Handle;
        var wait = ThreadPool.RegisterWaitForSingleObject(open, (_, _) => form.RequestOpen(), null, Timeout.Infinite, false);
        try { Application.Run(form); }
        finally { wait.Unregister(null); }
        return 0;
    }

    private static int RunServiceInstall(string[] args)
    {
        string? migrateFrom = null;
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--migrate-from") { migrateFrom = args[i + 1]; break; }
        }
        try
        {
            string exe = Environment.ProcessPath ?? Application.ExecutablePath;
            ServiceInstaller.InstallAndStart(exe, migrateFrom, Console.WriteLine);
            return 0;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine(ex.Message);
            if (!Console.IsOutputRedirected)
            {
                ApplicationConfiguration.Initialize();
                MessageBox.Show(ex.Message, "Pocket Fit Remote サービス登録エラー", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
            return 1;
        }
    }

    private static int RunServiceUninstall()
    {
        try
        {
            ServiceInstaller.StopAndUninstall(Console.WriteLine);
            return 0;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine(ex.Message);
            if (!Console.IsOutputRedirected)
            {
                ApplicationConfiguration.Initialize();
                MessageBox.Show(ex.Message, "Pocket Fit Remote サービス解除エラー", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
            return 1;
        }
    }
}
