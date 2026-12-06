using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;

namespace PocketFit.Hosting;

public static class AudioRouting
{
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

            string? previousId = null;
            try
            {
                using var current = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                if (!string.Equals(current.ID, sink.ID, StringComparison.OrdinalIgnoreCase))
                    previousId = current.ID;
            }
            catch (COMException) { }

            if (previousId != null)
            {
                if (!SetDefaultAudioDevice(sink.ID))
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
                log($"仮想出力「{sink.FriendlyName}」から音声をキャプチャします。");
            }

            return new AudioRedirectSession(sink, previousId, log);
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

    internal static bool SetDefaultAudioDevice(string deviceId)
    {
        try
        {
            var policy = (IPolicyConfig)new PolicyConfigClient();
            try
            {
                int hr0 = policy.SetDefaultEndpoint(deviceId, 0); // eConsole
                int hr1 = policy.SetDefaultEndpoint(deviceId, 1); // eMultimedia
                int hr2 = policy.SetDefaultEndpoint(deviceId, 2); // eCommunications
                return hr0 == 0 || hr1 == 0 || hr2 == 0;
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

internal sealed class AudioRedirectSession(MMDevice sink, string? previousDeviceId, Action<string> log) : IDisposable
{
    private bool disposed;
    public MMDevice SinkDevice => sink;

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        if (previousDeviceId != null)
        {
            if (AudioRouting.SetDefaultAudioDevice(previousDeviceId))
                log("PCの既定オーディオ出力を元に戻しました。");
            else
                log("PCの既定オーディオ出力の復元に失敗しました。サウンド設定を確認してください。");
        }
        sink.Dispose();
    }
}
