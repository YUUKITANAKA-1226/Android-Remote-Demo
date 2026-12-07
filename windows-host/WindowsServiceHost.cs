using System.Runtime.InteropServices;
using System.Text;

namespace PocketFit.Hosting;

public static class WindowsServiceHost
{
    private static string? serviceExecutable;
    private static IntPtr statusHandle;
    private static ServiceStatus status;
    private static ManualResetEventSlim? stopRequested;
    private static AutoResetEvent? sessionChanged;
    private static ServiceMainDelegate? serviceMainDelegate;
    private static HandlerExDelegate? handlerExDelegate;

    public static int Run(string executablePath)
    {
        serviceExecutable = Path.GetFullPath(executablePath);
        serviceMainDelegate = ServiceMain;
        handlerExDelegate = ControlHandler;

        IntPtr namePtr = Marshal.StringToHGlobalUni(HostStorage.ServiceName);
        try
        {
            var table = new ServiceTableEntryW[]
            {
                new() { ServiceName = namePtr, ServiceProc = Marshal.GetFunctionPointerForDelegate(serviceMainDelegate) },
                new() { ServiceName = IntPtr.Zero, ServiceProc = IntPtr.Zero }
            };
            if (!StartServiceCtrlDispatcherW(table))
                return Marshal.GetLastWin32Error();
            return 0;
        }
        finally
        {
            Marshal.FreeHGlobal(namePtr);
        }
    }

    private static void ServiceMain(uint argc, IntPtr argv)
    {
        stopRequested = new ManualResetEventSlim(false);
        sessionChanged = new AutoResetEvent(false);

        statusHandle = RegisterServiceCtrlHandlerExW(HostStorage.ServiceName, handlerExDelegate!, IntPtr.Zero);
        if (statusHandle == IntPtr.Zero) return;

        status = new ServiceStatus
        {
            ServiceType = ServiceWin32OwnProcess,
            CurrentState = ServiceStartPending,
            ControlsAccepted = 0,
            Win32ExitCode = 0,
            CheckPoint = 1,
            WaitHint = 5000
        };
        SetServiceStatus(statusHandle, ref status);

        try
        {
            HostStorage.EnsureMachineDirectoriesAndAcl();
            if (serviceExecutable != null)
            {
                try { FirewallSetup.EnsurePrivateLanRules(serviceExecutable, _ => { }); }
                catch { }
            }
        }
        catch { }

        status.CurrentState = ServiceRunning;
        status.ControlsAccepted = ServiceAcceptStop | ServiceAcceptShutdown | ServiceAcceptSessionChange;
        status.CheckPoint = 0;
        status.WaitHint = 0;
        SetServiceStatus(statusHandle, ref status);

        try
        {
            SuperviseSessionWorker();
        }
        finally
        {
            try { FirewallSetup.RemoveHotspotRules(_ => { }); } catch { }
            status.CurrentState = ServiceStopped;
            status.ControlsAccepted = 0;
            status.CheckPoint = 0;
            status.WaitHint = 0;
            SetServiceStatus(statusHandle, ref status);
            stopRequested.Dispose();
            sessionChanged.Dispose();
        }
    }

    private static uint ControlHandler(uint control, uint eventType, IntPtr eventData, IntPtr context)
    {
        switch (control)
        {
            case ServiceControlStop:
            case ServiceControlShutdown:
                status.CurrentState = ServiceStopPending;
                status.ControlsAccepted = 0;
                status.WaitHint = 10000;
                SetServiceStatus(statusHandle, ref status);
                stopRequested?.Set();
                sessionChanged?.Set();
                return NoError;

            case ServiceControlSessionChange:
                sessionChanged?.Set();
                return NoError;

            case ServiceControlInterrogate:
                SetServiceStatus(statusHandle, ref status);
                return NoError;

            default:
                return ErrorCallNotImplemented;
        }
    }

    private static void SuperviseSessionWorker()
    {
        IntPtr workerProcess = IntPtr.Zero;
        uint workerSessionId = 0xFFFFFFFF;
        EventWaitHandle? workerStopEvent = null;

        try
        {
            while (!stopRequested!.IsSet)
            {
                uint activeSession = WTSGetActiveConsoleSessionId();
                bool workerAlive = workerProcess != IntPtr.Zero && WaitForSingleObject(workerProcess, 0) == WaitTimeout;

                if (workerAlive && activeSession != workerSessionId)
                {
                    StopWorker(ref workerProcess, ref workerStopEvent);
                    workerAlive = false;
                }

                if (!workerAlive)
                {
                    if (workerProcess != IntPtr.Zero)
                    {
                        CloseHandle(workerProcess);
                        workerProcess = IntPtr.Zero;
                    }
                    workerStopEvent?.Dispose();
                    workerStopEvent = null;

                    if (activeSession != 0xFFFFFFFF && serviceExecutable != null)
                    {
                        string stopEventName = $@"Global\PocketFitRemote.WorkerStop.{Guid.NewGuid():N}";
                        var stopEvt = new EventWaitHandle(false, EventResetMode.ManualReset, stopEventName);
                        if (TryLaunchWorkerInSession(serviceExecutable, activeSession, stopEventName, out workerProcess))
                        {
                            workerSessionId = activeSession;
                            workerStopEvent = stopEvt;
                        }
                        else
                        {
                            stopEvt.Dispose();
                            workerSessionId = 0xFFFFFFFF;
                            WaitHandle.WaitAny([stopRequested.WaitHandle, sessionChanged!], 2000);
                            continue;
                        }
                    }
                    else
                    {
                        WaitHandle.WaitAny([stopRequested.WaitHandle, sessionChanged!], 1500);
                        continue;
                    }
                }

                // Wait for worker exit, session change, stop request, or periodic re-check.
                if (workerProcess != IntPtr.Zero)
                {
                    uint wait = WaitForWorkerOrEvents(workerProcess, stopRequested.WaitHandle.SafeWaitHandle.DangerousGetHandle(),
                        sessionChanged!.SafeWaitHandle.DangerousGetHandle(), 2000);
                    if (wait == 0) // Worker exited unexpectedly
                    {
                        CloseHandle(workerProcess);
                        workerProcess = IntPtr.Zero;
                        workerStopEvent?.Dispose();
                        workerStopEvent = null;
                        if (!stopRequested.IsSet) stopRequested.Wait(1500);
                    }
                }
            }
        }
        finally
        {
            StopWorker(ref workerProcess, ref workerStopEvent);
        }
    }

    private static void StopWorker(ref IntPtr workerProcess, ref EventWaitHandle? stopEvent)
    {
        try
        {
            if (workerProcess == IntPtr.Zero) return;
            try { stopEvent?.Set(); } catch { }
            if (WaitForSingleObject(workerProcess, 5000) == WaitTimeout)
            {
                TerminateProcess(workerProcess, 0);
                WaitForSingleObject(workerProcess, 2000);
            }
        }
        finally
        {
            if (workerProcess != IntPtr.Zero)
            {
                CloseHandle(workerProcess);
                workerProcess = IntPtr.Zero;
            }
            stopEvent?.Dispose();
            stopEvent = null;
        }
    }

    private static bool TryLaunchWorkerInSession(string exePath, uint sessionId, string stopEventName, out IntPtr processHandle)
    {
        processHandle = IntPtr.Zero;
        IntPtr selfToken = IntPtr.Zero;
        IntPtr duplicatedToken = IntPtr.Zero;
        try
        {
            if (!OpenProcessToken(GetCurrentProcess(), TokenDuplicate | TokenQuery | TokenAssignPrimary | TokenAdjustDefault | TokenAdjustSessionId, out selfToken))
                return false;

            if (!DuplicateTokenEx(selfToken, MaximumAllowed, IntPtr.Zero, SecurityIdentification, TokenPrimary, out duplicatedToken))
                return false;

            if (!SetTokenInformation(duplicatedToken, TokenSessionIdInfoClass, ref sessionId, sizeof(uint)))
                return false;

            var startupInfo = new StartupInfoW
            {
                Size = Marshal.SizeOf<StartupInfoW>(),
                Desktop = @"winsta0\default",
                Flags = StartfUseShowWindow,
                ShowWindow = 0
            };

            string cmdLine = DesktopProcess.BuildCommandLine(exePath, ["--worker", "--stop-event", stopEventName]);
            var cmdBuffer = new StringBuilder(cmdLine);
            if (!CreateProcessAsUserW(duplicatedToken, exePath, cmdBuffer, IntPtr.Zero, IntPtr.Zero, false,
                CreateNoWindow | CreateUnicodeEnvironment, IntPtr.Zero, Path.GetDirectoryName(exePath),
                ref startupInfo, out var procInfo))
            {
                return false;
            }

            CloseHandle(procInfo.ThreadHandle);
            processHandle = procInfo.ProcessHandle;
            return true;
        }
        finally
        {
            if (duplicatedToken != IntPtr.Zero) CloseHandle(duplicatedToken);
            if (selfToken != IntPtr.Zero) CloseHandle(selfToken);
        }
    }

    private static uint WaitForWorkerOrEvents(IntPtr workerProcess, IntPtr stopHandle, IntPtr sessionHandle, uint timeoutMs)
    {
        IntPtr[] handles = [workerProcess, stopHandle, sessionHandle];
        return WaitForMultipleObjects((uint)handles.Length, handles, false, timeoutMs);
    }

    private const uint NoError = 0;
    private const uint ErrorCallNotImplemented = 120;
    private const uint ServiceWin32OwnProcess = 0x00000010;
    private const uint ServiceStopped = 0x00000001;
    private const uint ServiceStartPending = 0x00000002;
    private const uint ServiceStopPending = 0x00000003;
    private const uint ServiceRunning = 0x00000004;
    private const uint ServiceAcceptStop = 0x00000001;
    private const uint ServiceAcceptShutdown = 0x00000004;
    private const uint ServiceAcceptSessionChange = 0x00000080;
    private const uint ServiceControlStop = 0x00000001;
    private const uint ServiceControlInterrogate = 0x00000004;
    private const uint ServiceControlShutdown = 0x00000005;
    private const uint ServiceControlSessionChange = 0x0000000E;
    private const uint WaitTimeout = 0x00000102;
    private const uint TokenAssignPrimary = 0x0001;
    private const uint TokenDuplicate = 0x0002;
    private const uint TokenQuery = 0x0008;
    private const uint TokenAdjustDefault = 0x0080;
    private const uint TokenAdjustSessionId = 0x0100;
    private const uint MaximumAllowed = 0x02000000;
    private const int SecurityIdentification = 1;
    private const int TokenPrimary = 1;
    private const int TokenSessionIdInfoClass = 12;
    private const uint StartfUseShowWindow = 0x00000001;
    private const uint CreateNoWindow = 0x08000000;
    private const uint CreateUnicodeEnvironment = 0x00000400;

    private delegate void ServiceMainDelegate(uint argc, IntPtr argv);
    private delegate uint HandlerExDelegate(uint control, uint eventType, IntPtr eventData, IntPtr context);

    [StructLayout(LayoutKind.Sequential)]
    private struct ServiceTableEntryW
    {
        public IntPtr ServiceName;
        public IntPtr ServiceProc;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ServiceStatus
    {
        public uint ServiceType;
        public uint CurrentState;
        public uint ControlsAccepted;
        public uint Win32ExitCode;
        public uint ServiceSpecificExitCode;
        public uint CheckPoint;
        public uint WaitHint;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct StartupInfoW
    {
        public int Size;
        public string? Reserved;
        public string? Desktop;
        public string? Title;
        public int X, Y, XSize, YSize, XCountChars, YCountChars, FillAttribute;
        public uint Flags;
        public short ShowWindow;
        public short Reserved2;
        public IntPtr Reserved3;
        public IntPtr StdInput;
        public IntPtr StdOutput;
        public IntPtr StdError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInformation
    {
        public IntPtr ProcessHandle;
        public IntPtr ThreadHandle;
        public int ProcessId;
        public int ThreadId;
    }

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool StartServiceCtrlDispatcherW([In] ServiceTableEntryW[] serviceTable);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern IntPtr RegisterServiceCtrlHandlerExW(string serviceName, HandlerExDelegate handlerProc, IntPtr context);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetServiceStatus(IntPtr statusHandle, ref ServiceStatus status);

    [DllImport("kernel32.dll")]
    private static extern uint WTSGetActiveConsoleSessionId();

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool OpenProcessToken(IntPtr processHandle, uint desiredAccess, out IntPtr tokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool DuplicateTokenEx(IntPtr existingToken, uint desiredAccess, IntPtr tokenAttributes,
        int impersonationLevel, int tokenType, out IntPtr newToken);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool SetTokenInformation(IntPtr tokenHandle, int tokenInformationClass, ref uint tokenInformation, int length);

    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CreateProcessAsUserW(IntPtr token, string? applicationName, StringBuilder commandLine,
        IntPtr processAttributes, IntPtr threadAttributes, [MarshalAs(UnmanagedType.Bool)] bool inheritHandles,
        uint creationFlags, IntPtr environment, string? currentDirectory, ref StartupInfoW startupInfo,
        out ProcessInformation processInformation);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(IntPtr handle, uint milliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForMultipleObjects(uint count, [In] IntPtr[] handles, [MarshalAs(UnmanagedType.Bool)] bool waitAll, uint milliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateProcess(IntPtr processHandle, uint exitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);
}
