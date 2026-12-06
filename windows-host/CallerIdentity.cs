using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace PocketFit.Hosting;

internal static class CallerIdentity
{
    private static readonly string? SelfExecutablePath = NormalizeExecutablePath(Environment.ProcessPath);
    internal static readonly uint SelfSessionId = GetCurrentProcessSessionId();

    public static bool IsCurrentProcessElevatedAdmin()
    {
        if (HostStorage.IsRunningAsSystem()) return true;
        IntPtr token = IntPtr.Zero;
        try
        {
            if (!OpenProcessToken(GetCurrentProcess(), TokenQuery, out token)) return false;
            return IsTokenElevatedAdmin(token);
        }
        catch
        {
            return false;
        }
        finally
        {
            if (token != IntPtr.Zero) CloseHandle(token);
        }
    }

    public static bool TryInspectCaller(NamedPipeServerStream pipe, out ServiceCaller caller)
    {
        caller = default!;
        if (!GetNamedPipeClientProcessId(pipe.SafePipeHandle, out uint clientPid) || clientPid == 0)
            return false;

        bool tokenRead = false;
        uint tokenSessionId = 0xFFFFFFFF;
        bool isElevatedAdmin = false;
        try
        {
            pipe.RunAsClient(() =>
            {
                IntPtr token = IntPtr.Zero;
                try
                {
                    if (!OpenThreadToken(GetCurrentThread(), TokenQuery, openAsSelf: true, out token))
                        return;
                    if (!TryGetTokenUInt32(token, TokenSessionIdClass, out tokenSessionId))
                        return;

                    isElevatedAdmin = IsTokenElevatedAdmin(token);
                    tokenRead = true;
                }
                finally
                {
                    if (token != IntPtr.Zero) CloseHandle(token);
                }
            });
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ObjectDisposedException or InvalidOperationException)
        {
            return false;
        }

        if (!tokenRead) return false;

        string? clientExe = TryGetProcessExecutablePath(clientPid);
        bool pidSessionMatches = ProcessIdToSessionId(clientPid, out uint pidSessionId) && pidSessionId == tokenSessionId;
        bool isTrustedExe = pidSessionMatches && IsMatchingSelfExecutable(clientExe);

        caller = new ServiceCaller(clientPid, tokenSessionId, clientExe, isElevatedAdmin, isTrustedExe);
        return true;
    }

    private static bool IsTokenElevatedAdmin(IntPtr token) =>
        IsTokenLocalSystem(token) || (IsTokenEnabledAdmin(token) && IsTokenElevatedHigh(token));

    private static bool IsMatchingSelfExecutable(string? candidatePath)
    {
        if (string.IsNullOrWhiteSpace(candidatePath) || string.IsNullOrWhiteSpace(SelfExecutablePath))
            return false;
        string? normalized = NormalizeExecutablePath(candidatePath);
        if (normalized == null || !string.Equals(normalized, SelfExecutablePath, StringComparison.OrdinalIgnoreCase))
            return false;
        try
        {
            if ((File.GetAttributes(normalized) & FileAttributes.ReparsePoint) != 0)
                return false;
        }
        catch (IOException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
        return true;
    }

    private static string? NormalizeExecutablePath(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return null;
        try { return Path.GetFullPath(path); }
        catch (Exception ex) when (ex is ArgumentException or NotSupportedException or PathTooLongException) { return null; }
    }

    private static string? TryGetProcessExecutablePath(uint pid)
    {
        IntPtr process = OpenProcess(ProcessQueryLimitedInformation, false, pid);
        if (process == IntPtr.Zero) return null;
        try
        {
            uint capacity = 1024;
            var buffer = new StringBuilder((int)capacity);
            return QueryFullProcessImageNameW(process, 0, buffer, ref capacity) ? buffer.ToString() : null;
        }
        finally
        {
            CloseHandle(process);
        }
    }

    private static uint GetCurrentProcessSessionId() =>
        ProcessIdToSessionId((uint)Environment.ProcessId, out uint sessionId) ? sessionId : 0xFFFFFFFF;

    private static bool IsTokenLocalSystem(IntPtr token)
    {
        if (!TryGetTokenBuffer(token, TokenUserClass, out IntPtr buffer)) return false;
        try
        {
            IntPtr sidPtr = Marshal.ReadIntPtr(buffer);
            if (sidPtr == IntPtr.Zero) return false;
            return new SecurityIdentifier(sidPtr).IsWellKnown(WellKnownSidType.LocalSystemSid);
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
    }

    private static bool IsTokenEnabledAdmin(IntPtr token)
    {
        if (!TryGetTokenBuffer(token, TokenGroupsClass, out IntPtr buffer)) return false;
        try
        {
            uint groupCount = unchecked((uint)Marshal.ReadInt32(buffer));
            int firstOffset = Marshal.OffsetOf<TokenGroupsHeader>(nameof(TokenGroupsHeader.FirstGroup)).ToInt32();
            int stride = Marshal.SizeOf<SidAndAttributes>();
            IntPtr cursor = IntPtr.Add(buffer, firstOffset);
            for (uint i = 0; i < groupCount; i++)
            {
                var entry = Marshal.PtrToStructure<SidAndAttributes>(IntPtr.Add(cursor, checked((int)i * stride)));
                if ((entry.Attributes & SeGroupEnabled) != 0 &&
                    entry.Sid != IntPtr.Zero &&
                    new SecurityIdentifier(entry.Sid).IsWellKnown(WellKnownSidType.BuiltinAdministratorsSid))
                {
                    return true;
                }
            }
            return false;
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
    }

    private static bool IsTokenElevatedHigh(IntPtr token)
    {
        if (!TryGetTokenUInt32(token, TokenElevationClass, out uint isElevated) || isElevated == 0)
            return false;
        if (!TryGetTokenBuffer(token, TokenIntegrityLevelClass, out IntPtr buffer))
            return false;
        try
        {
            IntPtr sidPtr = Marshal.ReadIntPtr(buffer);
            if (sidPtr == IntPtr.Zero) return false;
            IntPtr countPtr = GetSidSubAuthorityCount(sidPtr);
            if (countPtr == IntPtr.Zero) return false;
            byte count = Marshal.ReadByte(countPtr);
            if (count == 0) return false;
            IntPtr ridPtr = GetSidSubAuthority(sidPtr, (uint)(count - 1));
            if (ridPtr == IntPtr.Zero) return false;
            uint rid = unchecked((uint)Marshal.ReadInt32(ridPtr));
            return rid >= SecurityMandatoryHighRid;
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
    }

    private static bool TryGetTokenUInt32(IntPtr token, int infoClass, out uint value)
    {
        value = 0;
        IntPtr buffer = Marshal.AllocHGlobal(sizeof(uint));
        try
        {
            if (!GetTokenInformation(token, infoClass, buffer, sizeof(uint), out _))
                return false;
            value = unchecked((uint)Marshal.ReadInt32(buffer));
            return true;
        }
        finally
        {
            Marshal.FreeHGlobal(buffer);
        }
    }

    private static bool TryGetTokenBuffer(IntPtr token, int infoClass, out IntPtr buffer)
    {
        buffer = IntPtr.Zero;
        GetTokenInformation(token, infoClass, IntPtr.Zero, 0, out uint needed);
        if (needed == 0 || needed > 64 * 1024) return false;
        buffer = Marshal.AllocHGlobal((int)needed);
        if (GetTokenInformation(token, infoClass, buffer, needed, out _))
            return true;
        Marshal.FreeHGlobal(buffer);
        buffer = IntPtr.Zero;
        return false;
    }

    private const uint TokenQuery = 0x0008;
    private const uint ProcessQueryLimitedInformation = 0x1000;
    private const int TokenUserClass = 1;
    private const int TokenGroupsClass = 2;
    private const int TokenSessionIdClass = 12;
    private const int TokenElevationClass = 20;
    private const int TokenIntegrityLevelClass = 25;
    private const uint SeGroupEnabled = 0x00000004;
    private const uint SecurityMandatoryHighRid = 0x00003000;

    [StructLayout(LayoutKind.Sequential)]
    private struct SidAndAttributes
    {
        public IntPtr Sid;
        public uint Attributes;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct TokenGroupsHeader
    {
        public uint GroupCount;
        public SidAndAttributes FirstGroup;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint clientProcessId);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr OpenProcess(uint desiredAccess, [MarshalAs(UnmanagedType.Bool)] bool inheritHandle, uint processId);

    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool QueryFullProcessImageNameW(IntPtr process, uint flags, StringBuilder exeName, ref uint size);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool ProcessIdToSessionId(uint processId, out uint sessionId);

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentProcess();

    [DllImport("kernel32.dll")]
    private static extern IntPtr GetCurrentThread();

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool OpenProcessToken(IntPtr processHandle, uint desiredAccess, out IntPtr tokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool OpenThreadToken(IntPtr threadHandle, uint desiredAccess, [MarshalAs(UnmanagedType.Bool)] bool openAsSelf, out IntPtr tokenHandle);

    [DllImport("advapi32.dll", SetLastError = true)]
    private static extern bool GetTokenInformation(IntPtr tokenHandle, int tokenInformationClass, IntPtr tokenInformation, uint length, out uint returnLength);

    [DllImport("advapi32.dll")]
    private static extern IntPtr GetSidSubAuthorityCount(IntPtr sid);

    [DllImport("advapi32.dll")]
    private static extern IntPtr GetSidSubAuthority(IntPtr sid, uint subAuthorityIndex);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool CloseHandle(IntPtr handle);
}
