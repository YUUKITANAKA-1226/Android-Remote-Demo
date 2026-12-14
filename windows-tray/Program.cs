using System.Text.Json;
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

        if (args.Contains("--ipc"))
        {
            return RunElevatedIpc(args);
        }

        bool replace = args.Contains("--replace");
        using var instance = new Mutex(true, @"Local\PocketFitRemote.Tray", out bool first);
        using var open = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\PocketFitRemote.ShowTray");
        using var close = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\PocketFitRemote.CloseTray");
        if (!first)
        {
            if (replace)
            {
                close.Set();
                try
                {
                    if (!instance.WaitOne(5000)) return 0;
                }
                catch (AbandonedMutexException) { }
            }
            else
            {
                open.Set();
                return 0;
            }
        }

        ApplicationConfiguration.Initialize();
        using var form = new HostForm(args.Contains("--minimized"));
        _ = form.Handle;
        var waitOpen = ThreadPool.RegisterWaitForSingleObject(open, (_, _) => form.RequestOpen(), null, Timeout.Infinite, false);
        var waitClose = ThreadPool.RegisterWaitForSingleObject(close, (_, _) => form.RequestCloseForReplace(), null, Timeout.Infinite, false);
        try { Application.Run(form); }
        finally
        {
            waitOpen.Unregister(null);
            waitClose.Unregister(null);
        }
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

    private static int RunElevatedIpc(string[] args)
    {
        ApplicationConfiguration.Initialize();
        string? command = GetArgValue(args, "--ipc");
        if (string.IsNullOrWhiteSpace(command)) return 1;

        if (!ServiceIpcServer.IsCurrentProcessElevatedAdmin())
        {
            MessageBox.Show("この操作には管理者権限が必要です。", "Pocket Fit Remote", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }

        try
        {
            return command switch
            {
                TrayIpcCli.Approve => RunElevatedApprove(),
                TrayIpcCli.ForgetDevice => RunElevatedSimple(
                    new ServiceRequest(ServiceActions.ForgetDevice, KeyId: GetArgValue(args, "--key-id")),
                    "登録解除", 3000),
                TrayIpcCli.SetupFfmpeg => RunElevatedSimple(new ServiceRequest(ServiceActions.SetupFfmpeg), "FFmpegのセットアップ", 5000),
                TrayIpcCli.SetupViiper => RunElevatedSimple(new ServiceRequest(ServiceActions.SetupViiper), "VIIPERのセットアップ", 5000),
                TrayIpcCli.NewPin => RunElevatedNewPin(),
                TrayIpcCli.Start => RunElevatedSettingsCommand(ServiceActions.Start, GetArgValue(args, "--settings-b64"), "待ち受けの開始"),
                TrayIpcCli.UpdateSettings => RunElevatedSettingsCommand(ServiceActions.UpdateSettings, GetArgValue(args, "--settings-b64"), "詳細調整を保存"),
                TrayIpcCli.SetRemoteAllowed => RunElevatedSimple(
                    new ServiceRequest(ServiceActions.SetRemoteAllowed, KeyId: GetArgValue(args, "--key-id"),
                        RemoteAllowed: bool.TryParse(GetArgValue(args, "--remote-allowed"), out bool allowed) && allowed),
                    "遠隔接続の許可", 3000),
                TrayIpcCli.SetRemotePin => RunElevatedSetRemotePin(),
                TrayIpcCli.UnlockRemote => RunElevatedSimple(new ServiceRequest(ServiceActions.UnlockRemote), "遠隔接続ロックの解除", 3000),
                _ => 1
            };
        }
        catch (Exception ex) when (ex is IOException or FormatException or JsonException or InvalidOperationException)
        {
            MessageBox.Show(ex.Message, "Pocket Fit Remote", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
    }

    private static int RunElevatedApprove()
    {
        var status = ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.Status, IncludeLogs: false), timeoutMs: 2000)
            .GetAwaiter().GetResult();
        var approval = status is { Ok: true, Snapshot.Approval: { } pending } && pending.Id != Guid.Empty ? pending : null;
        if (approval == null)
        {
            MessageBox.Show("承認待ちの接続要求はありません（タイムアウトした可能性があります）。",
                "接続承認", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return 1;
        }

        string codeLine = approval.ConfirmationCode is { Length: > 0 } code ? $"\n確認コード: {code}" : "";
        string scopeLine = approval.RegistersDevice
            ? "\n操作: 端末を登録して接続を許可（次回から自動接続・UAC/ロック画面操作可）"
            : "\n操作: 今回のみ接続を許可";
        var confirm = MessageBox.Show(
            $"次の端末からの接続を承認しますか？\n\n端末: {approval.Device}{codeLine}{scopeLine}",
            "Pocket Fit Remote 接続承認（管理者確認）",
            MessageBoxButtons.YesNo,
            MessageBoxIcon.Question,
            MessageBoxDefaultButton.Button2);
        if (confirm != DialogResult.Yes) return 0;

        var resp = ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.Approve, RequestId: approval.Id), timeoutMs: 3000)
            .GetAwaiter().GetResult();
        if (resp is not { Ok: true })
        {
            MessageBox.Show(resp?.Error ?? "サービスへの接続承認に失敗しました。",
                "接続承認", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
        return 0;
    }

    private static int RunElevatedNewPin()
    {
        var resp = ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.NewPin), timeoutMs: 3000)
            .GetAwaiter().GetResult();
        if (resp is not { Ok: true, Snapshot.Pin: { Length: > 0 } pin })
        {
            MessageBox.Show(resp?.Error ?? "新しいPINを発行できませんでした。",
                "配信PIN", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
        MessageBox.Show(
            $"新しい配信PINを発行しました（有効期限 5 分）:\n\n{pin}\n\n通常接続はPIN不要で「承認して登録」からペアリングできます。",
            "Pocket Fit Remote 配信PIN（管理者表示）",
            MessageBoxButtons.OK,
            MessageBoxIcon.Information);
        return 0;
    }

    private static int RunElevatedSetRemotePin()
    {
        // PIN をコマンドラインに載せないため、昇格プロセス内で入力ダイアログを出す。
        string? pin = TrayDialogs.ShowRemotePinInput(null, "遠隔接続用 PIN の設定");
        if (pin == null) return 0;
        var resp = ServiceIpcClient.TrySendAsync(new ServiceRequest(ServiceActions.SetRemotePin, RemotePin: pin), timeoutMs: 3000)
            .GetAwaiter().GetResult();
        if (resp is not { Ok: true })
        {
            MessageBox.Show(resp?.Error ?? "遠隔接続用 PIN を設定できませんでした。",
                "遠隔接続用 PIN", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
        MessageBox.Show("遠隔接続用 PIN を設定しました。外出先からの接続時にこの PIN が必要です。",
            "遠隔接続用 PIN", MessageBoxButtons.OK, MessageBoxIcon.Information);
        return 0;
    }

    private static int RunElevatedSettingsCommand(string action, string? settingsB64, string title)
    {
        ServiceSettings? parsed = null;
        if (!string.IsNullOrWhiteSpace(settingsB64))
        {
            byte[] json = Convert.FromBase64String(settingsB64);
            parsed = JsonSerializer.Deserialize<ServiceSettings>(json);
        }
        return RunElevatedSimple(new ServiceRequest(action, Settings: parsed), title, 5000);
    }

    private static int RunElevatedSimple(ServiceRequest request, string title, int timeoutMs)
    {
        var resp = ServiceIpcClient.TrySendAsync(request, timeoutMs: timeoutMs).GetAwaiter().GetResult();
        if (resp is not { Ok: true })
        {
            MessageBox.Show(resp?.Error ?? "サービスへの要求に失敗しました。", title, MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
        return 0;
    }

    private static string? GetArgValue(string[] args, string flag)
    {
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == flag) return args[i + 1];
        }
        return null;
    }
}
