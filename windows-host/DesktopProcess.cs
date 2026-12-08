using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace PocketFit.Hosting;

internal sealed class DesktopProcess : IDisposable
{
    private readonly SafeProcessHandle processHandle;
    private readonly FileStream stdoutStream;
    private readonly StreamReader stderrReader;
    private readonly Task stderrTask;
    private int disposed;

    public Stream StandardOutput => stdoutStream;
    public int Id { get; }

    private DesktopProcess(SafeProcessHandle processHandle, int id, FileStream stdoutStream, StreamReader stderrReader, Action<string>? onErrorLine)
    {
        this.processHandle = processHandle;
        Id = id;
        this.stdoutStream = stdoutStream;
        this.stderrReader = stderrReader;
        stderrTask = Task.Run(() => DrainStderr(stderrReader, onErrorLine));
    }

    public static DesktopProcess Start(string executable, IEnumerable<string> arguments, string? desktopName,
        bool aboveNormalPriority, Action<string>? onErrorLine)
    {
        SafeFileHandle? stdoutRead = null, stdoutWrite = null;
        SafeFileHandle? stderrRead = null, stderrWrite = null;
        SafeFileHandle? nulRead = null;
        try
        {
            var sa = new SecurityAttributes
            {
                Length = Marshal.SizeOf<SecurityAttributes>(),
                InheritHandle = true
            };

            if (!CreatePipe(out stdoutRead, out stdoutWrite, ref sa, 0))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Failed to create stdout pipe.");
            if (!SetHandleInformation(stdoutRead, HandleFlagInherit, 0))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Failed to configure stdout pipe.");

            if (!CreatePipe(out stderrRead, out stderrWrite, ref sa, 0))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Failed to create stderr pipe.");
            if (!SetHandleInformation(stderrRead, HandleFlagInherit, 0))
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Failed to configure stderr pipe.");

            nulRead = CreateFileW("NUL", GenericRead, FileShareRead | FileShareWrite, ref sa, OpenExisting, 0, IntPtr.Zero);
            if (nulRead.IsInvalid)
                throw new Win32Exception(Marshal.GetLastWin32Error(), "Failed to open NUL for stdin.");

            var startupInfo = new StartupInfoW
            {
                Size = Marshal.SizeOf<StartupInfoW>(),
                Desktop = desktopName,
                Flags = StartfUseStdHandles | StartfUseShowWindow,
                ShowWindow = 0, // SW_HIDE
                StdInput = nulRead.DangerousGetHandle(),
                StdOutput = stdoutWrite.DangerousGetHandle(),
                StdError = stderrWrite.DangerousGetHandle()
            };

            string commandLine = BuildCommandLine(executable, arguments);
            var cmdBuffer = new StringBuilder(commandLine);
            uint flags = CreateNoWindow | CreateUnicodeEnvironment;
            if (aboveNormalPriority) flags |= AboveNormalPriorityClass;

            string? applicationName = Path.IsPathFullyQualified(executable) ? executable : null;
            if (!CreateProcessW(applicationName, cmdBuffer, IntPtr.Zero, IntPtr.Zero, true, flags, IntPtr.Zero, null, ref startupInfo, out var procInfo))
            {
                int err = Marshal.GetLastWin32Error();
                throw new Win32Exception(err, $"Failed to start {Path.GetFileName(executable)} on desktop '{desktopName ?? "current"}' (error {err}).");
            }

            CloseHandle(procInfo.ThreadHandle);
            var processHandle = new SafeProcessHandle(procInfo.ProcessHandle, ownsHandle: true);

            // Close child ends in parent so EOF is observed when child exits.
            stdoutWrite.Dispose(); stdoutWrite = null;
            stderrWrite.Dispose(); stderrWrite = null;
            nulRead.Dispose(); nulRead = null;

            var stdout = new FileStream(stdoutRead, FileAccess.Read, 64 * 1024, isAsync: false);
            stdoutRead = null;
            var stderrStream = new FileStream(stderrRead, FileAccess.Read, 4096, isAsync: false);
            stderrRead = null;
            var stderr = new StreamReader(stderrStream, Encoding.UTF8, detectEncodingFromByteOrderMarks: false, bufferSize: 4096, leaveOpen: false);

            return new DesktopProcess(processHandle, procInfo.ProcessId, stdout, stderr, onErrorLine);
        }
        finally
        {
            stdoutRead?.Dispose();
            stdoutWrite?.Dispose();
            stderrRead?.Dispose();
            stderrWrite?.Dispose();
            nulRead?.Dispose();
        }
    }

    public bool HasExited
    {
        get
        {
            if (Volatile.Read(ref disposed) != 0 || processHandle.IsInvalid || processHandle.IsClosed) return true;
            return WaitForSingleObject(processHandle, 0) == 0;
        }
    }

    public void Kill()
    {
        if (Volatile.Read(ref disposed) != 0 || processHandle.IsInvalid || processHandle.IsClosed) return;
        try { TerminateProcess(processHandle, 1); }
        catch (ObjectDisposedException) { }
    }

    public Task WaitForExitAsync(CancellationToken token = default)
    {
        if (HasExited) return Task.CompletedTask;
        return Task.Run(() =>
        {
            try
            {
                while (!token.IsCancellationRequested)
                {
                    if (Volatile.Read(ref disposed) != 0 || processHandle.IsInvalid || processHandle.IsClosed) return;
                    uint wait = WaitForSingleObject(processHandle, 100);
                    if (wait != WaitTimeout) return;
                }
            }
            catch (ObjectDisposedException) { }
        }, CancellationToken.None);
    }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        try { if (!processHandle.IsInvalid && !processHandle.IsClosed) TerminateProcess(processHandle, 1); }
        catch (ObjectDisposedException) { }
        try { stdoutStream.Dispose(); } catch { }
        try { stderrReader.Dispose(); } catch { }
        try { stderrTask.Wait(TimeSpan.FromMilliseconds(250)); } catch { }
        processHandle.Dispose();
    }

    private static void DrainStderr(StreamReader reader, Action<string>? onErrorLine)
    {
        try
        {
            while (reader.ReadLine() is { } line)
            {
                if (line.Length > 0) onErrorLine?.Invoke(line);
            }
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException) { }
    }

    internal static string BuildCommandLine(string executable, IEnumerable<string> arguments)
    {
        var sb = new StringBuilder();
        AppendQuoted(sb, executable);
        foreach (string arg in arguments)
        {
            sb.Append(' ');
            AppendQuoted(sb, arg);
        }
        return sb.ToString();
    }

    private static void AppendQuoted(StringBuilder sb, string arg)
    {
        if (arg.Length > 0 && !arg.Any(c => char.IsWhiteSpace(c) || c == '"'))
        {
            sb.Append(arg);
            return;
        }
        sb.Append('"');
        int backslashes = 0;
        foreach (char c in arg)
        {
            if (c == '\\')
            {
                backslashes++;
            }
            else if (c == '"')
            {
                sb.Append('\\', backslashes * 2 + 1);
                sb.Append('"');
                backslashes = 0;
            }
            else
            {
                if (backslashes > 0) { sb.Append('\\', backslashes); backslashes = 0; }
                sb.Append(c);
            }
        }
        if (backslashes > 0) sb.Append('\\', backslashes * 2);
        sb.Append('"');
    }

    private const uint HandleFlagInherit = 0x00000001;
    private const uint GenericRead = 0x80000000;
    private const uint FileShareRead = 0x00000001;
    private const uint FileShareWrite = 0x00000002;
    private const uint OpenExisting = 3;
    private const uint StartfUseShowWindow = 0x00000001;
    private const uint StartfUseStdHandles = 0x00000100;
    private const uint CreateNoWindow = 0x08000000;
    private const uint CreateUnicodeEnvironment = 0x00000400;
    private const uint AboveNormalPriorityClass = 0x00008000;
    private const uint WaitTimeout = 0x00000102;

    [StructLayout(LayoutKind.Sequential)]
    private struct SecurityAttributes
    {
        public int Length;
        public IntPtr SecurityDescriptor;
        [MarshalAs(UnmanagedType.Bool)] public bool InheritHandle;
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

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CreatePipe(out SafeFileHandle readPipe, out SafeFileHandle writePipe, ref SecurityAttributes attributes, int size);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetHandleInformation(SafeFileHandle handle, uint mask, uint flags);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern SafeFileHandle CreateFileW(string fileName, uint desiredAccess, uint shareMode,
        ref SecurityAttributes securityAttributes, uint creationDisposition, uint flagsAndAttributes, IntPtr templateFile);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CreateProcessW(string? applicationName, StringBuilder commandLine,
        IntPtr processAttributes, IntPtr threadAttributes, [MarshalAs(UnmanagedType.Bool)] bool inheritHandles,
        uint creationFlags, IntPtr environment, string? currentDirectory, ref StartupInfoW startupInfo,
        out ProcessInformation processInformation);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool TerminateProcess(SafeProcessHandle processHandle, uint exitCode);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern uint WaitForSingleObject(SafeProcessHandle handle, uint milliseconds);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);
}
