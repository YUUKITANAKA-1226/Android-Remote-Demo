using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;

namespace PocketFit.Hosting;

public static class AudioRouting
{
    private static readonly Role[] Roles = [Role.Console, Role.Multimedia, Role.Communications];

    private static readonly string[] VirtualSinkKeywords =
    [
        "Steam Streaming Speakers",
        "CABLE Input",
        "VB-Audio Virtual Cable",
        "VoiceMeeter Input",
        "Virtual Desktop Audio"
    ];

    public static string? FindVirtualSinkName()
    {
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            using var sink = FindVirtualSink(enumerator);
            return sink?.FriendlyName;
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException)
        {
            return null;
        }
    }

    internal static AudioRedirectSession? TryMutePcSpeakers(Action<string> log)
    {
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            var sink = FindVirtualSink(enumerator);
            if (sink == null)
            {
                log("PCスピーカー消音用の仮想オーディオデバイスが見つからないため、通常の音声配信を行います。");
                return null;
            }

            var previousByRole = new Dictionary<Role, string>();
            foreach (var role in Roles)
            {
                try
                {
                    using var current = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, role);
                    if (!string.Equals(current.ID, sink.ID, StringComparison.OrdinalIgnoreCase))
                        previousByRole[role] = current.ID;
                }
                catch (COMException) { }
            }

            Dictionary<Role, string> switchedRoles;
            if (previousByRole.Count > 0)
            {
                switchedRoles = SwitchDefaultAudioDevices(sink.ID, previousByRole);
                if (switchedRoles.Count == 0)
                {
                    sink.Dispose();
                    log("既定の再生デバイスを切り替えられなかったため、通常の音声配信を行います。");
                    return null;
                }
                Thread.Sleep(80);
                log($"PCスピーカー消音: 仮想出力「{sink.FriendlyName}」へ一時切替しました。");
            }
            else
            {
                switchedRoles = [];
                log($"仮想出力「{sink.FriendlyName}」から音声をキャプチャします。");
            }

            return new AudioRedirectSession(sink, switchedRoles, log);
        }
        catch (Exception ex) when (ex is COMException or InvalidOperationException or UnauthorizedAccessException)
        {
            log($"PCスピーカー消音を利用できませんでした: {ex.Message}");
            return null;
        }
    }

    private static MMDevice? FindVirtualSink(MMDeviceEnumerator enumerator)
    {
        var endpoints = enumerator.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
        foreach (string keyword in VirtualSinkKeywords)
        {
            foreach (var endpoint in endpoints)
            {
                if (endpoint.FriendlyName.Contains(keyword, StringComparison.OrdinalIgnoreCase))
                {
                    foreach (var other in endpoints) if (!ReferenceEquals(other, endpoint)) other.Dispose();
                    return endpoint;
                }
            }
        }
        foreach (var other in endpoints) other.Dispose();
        return null;
    }

    internal static Dictionary<Role, string> SwitchDefaultAudioDevices(string targetDeviceId, IReadOnlyDictionary<Role, string> previousByRole)
    {
        var switched = new Dictionary<Role, string>();
        try
        {
            var policy = (IPolicyConfig)new PolicyConfigClient();
            try
            {
                foreach (var (role, previousId) in previousByRole)
                {
                    if (policy.SetDefaultEndpoint(targetDeviceId, (int)role) == 0)
                        switched[role] = previousId;
                }
            }
            finally { Marshal.ReleaseComObject(policy); }
        }
        catch (COMException) { }
        return switched;
    }

    internal static bool RestoreDefaultAudioDevices(IReadOnlyDictionary<Role, string> previousByRole)
    {
        if (previousByRole.Count == 0) return true;
        try
        {
            var policy = (IPolicyConfig)new PolicyConfigClient();
            try
            {
                bool allRestored = true;
                foreach (var (role, deviceId) in previousByRole)
                {
                    if (policy.SetDefaultEndpoint(deviceId, (int)role) != 0)
                        allRestored = false;
                }
                return allRestored;
            }
            finally { Marshal.ReleaseComObject(policy); }
        }
        catch (COMException) { return false; }
    }

    [ComImport, Guid("870AF99C-171D-4F9E-AF0D-E63DF40C2BC9")]
    private class PolicyConfigClient { }

    [ComImport, Guid("F8679F50-850A-41CF-9C72-430F290290C8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IPolicyConfig
    {
        [PreserveSig] int GetMixFormat(string pszDeviceName, IntPtr ppFormat);
        [PreserveSig] int GetDeviceFormat(string pszDeviceName, bool bDefault, IntPtr ppFormat);
        [PreserveSig] int ResetDeviceFormat(string pszDeviceName);
        [PreserveSig] int SetDeviceFormat(string pszDeviceName, IntPtr pEndpointFormat, IntPtr mixFormat);
        [PreserveSig] int GetProcessingPeriod(string pszDeviceName, bool bDefault, IntPtr pmftDefaultPeriod, IntPtr pmftMinimumPeriod);
        [PreserveSig] int SetProcessingPeriod(string pszDeviceName, IntPtr pmftPeriod);
        [PreserveSig] int GetShareMode(string pszDeviceName, IntPtr pMode);
        [PreserveSig] int SetShareMode(string pszDeviceName, IntPtr mode);
        [PreserveSig] int GetPropertyValue(string pszDeviceName, bool bFxStore, IntPtr key, IntPtr pv);
        [PreserveSig] int SetPropertyValue(string pszDeviceName, bool bFxStore, IntPtr key, IntPtr pv);
        [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string wszDeviceId, int eRole);
        [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string wszDeviceId, bool bVisible);
    }
}

internal sealed class AudioRedirectSession(MMDevice sink, IReadOnlyDictionary<Role, string> previousDevicesByRole, Action<string> log) : IDisposable
{
    private bool disposed;
    public MMDevice SinkDevice => sink;

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        if (previousDevicesByRole.Count > 0)
        {
            if (AudioRouting.RestoreDefaultAudioDevices(previousDevicesByRole))
                log("PCの既定オーディオ出力を元に戻しました。");
            else
                log("PCの既定オーディオ出力の復元に失敗しました。サウンド設定を確認してください。");
        }
        sink.Dispose();
    }
}
