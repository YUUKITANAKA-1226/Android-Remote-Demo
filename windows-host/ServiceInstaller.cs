using System.ComponentModel;
using System.Runtime.InteropServices;

namespace PocketFit.Hosting;

public static class ServiceInstaller
{
    public static bool IsServiceInstalled()
    {
        IntPtr scm = OpenSCManagerW(null, null, ScManagerConnect);
        if (scm == IntPtr.Zero) return false;
        try
        {
            IntPtr service = OpenServiceW(scm, HostStorage.ServiceName, ServiceQueryStatus);
            if (service == IntPtr.Zero) return false;
            CloseServiceHandle(service);
            return true;
        }
        finally { CloseServiceHandle(scm); }
    }

    public static bool IsServiceRunning()
    {
        IntPtr scm = OpenSCManagerW(null, null, ScManagerConnect);
        if (scm == IntPtr.Zero) return false;
        try
        {
            IntPtr service = OpenServiceW(scm, HostStorage.ServiceName, ServiceQueryStatus);
            if (service == IntPtr.Zero) return false;
            try
            {
                return QueryServiceStatus(service, out var status) && status.CurrentState == ServiceRunning;
            }
            finally { CloseServiceHandle(service); }
        }
        finally { CloseServiceHandle(scm); }
    }

    public static void InstallAndStart(string executablePath, string? migrateFromUserData, Action<string> log)
    {
        string fullExe = Path.GetFullPath(executablePath);
        if (!File.Exists(fullExe))
            throw new FileNotFoundException("Service executable not found.", fullExe);

        HostStorage.MigrateFromUserData(migrateFromUserData, log);
        FirewallSetup.EnsurePrivateLanRules(fullExe, log);

        string binaryCommand = $"\"{fullExe}\" --service";
        IntPtr scm = OpenSCManagerW(null, null, ScManagerAllAccess);
        if (scm == IntPtr.Zero)
            throw new Win32Exception(Marshal.GetLastWin32Error(), "Service Control Manager を開けませんでした（管理者権限が必要です）。");

        try
        {
            IntPtr service = OpenServiceW(scm, HostStorage.ServiceName, ServiceAllAccess);
            if (service == IntPtr.Zero)
            {
                service = CreateServiceW(
                    scm,
                    HostStorage.ServiceName,
                    HostStorage.ServiceDisplayName,
                    ServiceAllAccess,
                    ServiceWin32OwnProcess,
                    ServiceAutoStart,
                    ServiceErrorNormal,
                    binaryCommand,
                    null,
                    IntPtr.Zero,
                    null,
                    null, // LocalSystem
                    null);
                if (service == IntPtr.Zero)
                    throw new Win32Exception(Marshal.GetLastWin32Error(), "Windows サービスを登録できませんでした。");
                log("Windows サービスを新規登録しました。");
            }
            else
            {
                StopIfRunning(service, log);
                if (!ChangeServiceConfigW(
                    service,
                    ServiceWin32OwnProcess,
                    ServiceAutoStart,
                    ServiceErrorNormal,
                    binaryCommand,
                    null,
                    IntPtr.Zero,
                    null,
                    "LocalSystem",
                    null,
                    HostStorage.ServiceDisplayName))
                {
                    int err = Marshal.GetLastWin32Error();
                    CloseServiceHandle(service);
                    throw new Win32Exception(err, "Windows サービス設定を更新できませんでした。");
                }
                log("既存の Windows サービス設定を更新しました。");
            }

            try
            {
                ConfigureMetadataAndRecovery(service);
                if (!StartServiceW(service, 0, IntPtr.Zero))
                {
                    int err = Marshal.GetLastWin32Error();
                    if (err != ErrorServiceAlreadyRunning)
                        throw new Win32Exception(err, "Windows サービスを開始できませんでした。");
                }
                WaitForState(service, ServiceRunning, TimeSpan.FromSeconds(12));
                log("Windows サービスを開始しました。");
            }
            finally { CloseServiceHandle(service); }
        }
        finally { CloseServiceHandle(scm); }
    }

    public static void StopAndUninstall(Action<string> log)
    {
        IntPtr scm = OpenSCManagerW(null, null, ScManagerAllAccess);
        if (scm == IntPtr.Zero)
            throw new Win32Exception(Marshal.GetLastWin32Error(), "Service Control Manager を開けませんでした（管理者権限が必要です）。");

        try
        {
            IntPtr service = OpenServiceW(scm, HostStorage.ServiceName, ServiceAllAccess);
            if (service != IntPtr.Zero)
            {
                try
                {
                    StopIfRunning(service, log);
                    if (!DeleteService(service))
                    {
                        int err = Marshal.GetLastWin32Error();
                        if (err != ErrorServiceMarkedForDelete)
                            throw new Win32Exception(err, "Windows サービスを削除できませんでした。");
                    }
                    log("Windows サービスを削除しました。");
                }
                finally { CloseServiceHandle(service); }
            }
        }
        finally { CloseServiceHandle(scm); }

        FirewallSetup.RemoveRules(log);
    }

    private static void StopIfRunning(IntPtr service, Action<string> log)
    {
        if (!QueryServiceStatus(service, out var current) || current.CurrentState == ServiceStopped) return;
        if (ControlService(service, ServiceControlStop, out _))
        {
            WaitForState(service, ServiceStopped, TimeSpan.FromSeconds(10));
            log("Windows サービスを停止しました。");
        }
    }

    private static void WaitForState(IntPtr service, uint desiredState, TimeSpan timeout)
    {
        var deadline = DateTime.UtcNow + timeout;
        while (DateTime.UtcNow < deadline)
        {
            if (QueryServiceStatus(service, out var status) && status.CurrentState == desiredState) return;
            Thread.Sleep(200);
        }
    }

    private static void ConfigureMetadataAndRecovery(IntPtr service)
    {
        var desc = new ServiceDescriptionW { Description = HostStorage.ServiceDescription };
        IntPtr descPtr = Marshal.AllocHGlobal(Marshal.SizeOf<ServiceDescriptionW>());
        try
        {
            Marshal.StructureToPtr(desc, descPtr, false);
            ChangeServiceConfig2W(service, ServiceConfigDescription, descPtr);
        }
        finally
        {
            Marshal.DestroyStructure<ServiceDescriptionW>(descPtr);
            Marshal.FreeHGlobal(descPtr);
        }

        var actions = new ScAction[]
        {
            new() { Type = ScActionRestart, Delay = 3000 },
            new() { Type = ScActionRestart, Delay = 5000 },
            new() { Type = ScActionRestart, Delay = 10000 }
        };
        int actionSize = Marshal.SizeOf<ScAction>();
        IntPtr actionsPtr = Marshal.AllocHGlobal(actionSize * actions.Length);
        IntPtr failurePtr = Marshal.AllocHGlobal(Marshal.SizeOf<ServiceFailureActionsW>());
        try
        {
            for (int i = 0; i < actions.Length; i++)
                Marshal.StructureToPtr(actions[i], actionsPtr + i * actionSize, false);
            var failure = new ServiceFailureActionsW
            {
                ResetPeriod = 86400,
                RebootMsg = null,
                Command = null,
                ActionsCount = (uint)actions.Length,
                Actions = actionsPtr
            };
            Marshal.StructureToPtr(failure, failurePtr, false);
            ChangeServiceConfig2W(service, ServiceConfigFailureActions, failurePtr);
        }
        finally
        {
            Marshal.FreeHGlobal(failurePtr);
            Marshal.FreeHGlobal(actionsPtr);
        }
    }

    private const uint ScManagerConnect = 0x0001;
    private const uint ScManagerAllAccess = 0xF003F;
    private const uint ServiceQueryStatus = 0x0004;
    private const uint ServiceAllAccess = 0xF01FF;
    private const uint ServiceWin32OwnProcess = 0x00000010;
    private const uint ServiceAutoStart = 0x00000002;
    private const uint ServiceErrorNormal = 0x00000001;
    private const uint ServiceStopped = 0x00000001;
    private const uint ServiceRunning = 0x00000004;
    private const uint ServiceControlStop = 0x00000001;
    private const uint ServiceConfigDescription = 1;
    private const uint ServiceConfigFailureActions = 2;
    private const uint ScActionRestart = 1;
    private const int ErrorServiceAlreadyRunning = 1056;
    private const int ErrorServiceMarkedForDelete = 1072;

    [StructLayout(LayoutKind.Sequential)]
    private struct ServiceStatus
    {
        public uint ServiceType, CurrentState, ControlsAccepted, Win32ExitCode, ServiceSpecificExitCode, CheckPoint, WaitHint;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct ServiceDescriptionW
    {
        public string Description;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ScAction
    {
        public uint Type;
        public uint Delay;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct ServiceFailureActionsW
    {
        public uint ResetPeriod;
        public string? RebootMsg;
        public string? Command;
        public uint ActionsCount;
        public IntPtr Actions;
    }

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr OpenSCManagerW(string? machineName, string? databaseName, uint desiredAccess);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr OpenServiceW(IntPtr scManager, string serviceName, uint desiredAccess);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateServiceW(IntPtr scManager, string serviceName, string displayName,
        uint desiredAccess, uint serviceType, uint startType, uint errorControl, string binaryPathName,
        string? loadOrderGroup, IntPtr tagId, string? dependencies, string? serviceStartName, string? password);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool ChangeServiceConfigW(IntPtr service, uint serviceType, uint startType, uint errorControl,
        string? binaryPathName, string? loadOrderGroup, IntPtr tagId, string? dependencies, string? serviceStartName,
        string? password, string? displayName);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool ChangeServiceConfig2W(IntPtr service, uint infoLevel, IntPtr info);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool StartServiceW(IntPtr service, uint numArgs, IntPtr args);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool ControlService(IntPtr service, uint control, out ServiceStatus status);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool QueryServiceStatus(IntPtr service, out ServiceStatus status);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool DeleteService(IntPtr service);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool CloseServiceHandle(IntPtr handle);
}
