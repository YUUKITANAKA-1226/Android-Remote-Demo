using System.Runtime.InteropServices;
using Windows.Networking.Connectivity;
using Windows.Networking.NetworkOperators;

namespace PocketFit.Tray;

internal sealed class MobileHotspot(Action<string> log)
{
    private const long RecheckIntervalMs = 15_000;
    private readonly SemaphoreSlim gate = new(1, 1);
    private NetworkOperatorTetheringManager? owned;
    private bool requested;
    private long nextRecheckAtMs;

    public static (string Ssid, string Passphrase, string? Authentication)? TryGetCredentials()
    {
        try
        {
            var profile = NetworkInformation.GetInternetConnectionProfile();
            if (profile == null) return null;
            var manager = NetworkOperatorTetheringManager.CreateFromConnectionProfile(profile);
            var cfg = manager.GetCurrentAccessPointConfiguration();
            string ssid = cfg.Ssid?.Trim() ?? "";
            string pass = cfg.Passphrase ?? "";
            if (ssid.Length == 0) return null;
            // Older Windows builds expose SSID and passphrase but not the auth mode.
            string? auth = null;
            if (OperatingSystem.IsWindowsVersionAtLeast(10, 0, 26100))
            {
                try
                {
                    auth = cfg.AuthenticationKind switch
                    {
                        TetheringWiFiAuthenticationKind.Wpa2 => "wpa2",
                        TetheringWiFiAuthenticationKind.Wpa3 => "wpa3",
                        TetheringWiFiAuthenticationKind.Wpa3TransitionMode => "transition",
                        _ => null
                    };
                }
                catch (Exception e) when (e is COMException or NotSupportedException or InvalidOperationException or UnauthorizedAccessException)
                {
                    // Preserve the legacy two-field sync if only the new getter fails.
                }
            }
            return (ssid, pass, auth);
        }
        catch (Exception error) when (error is COMException or UnauthorizedAccessException or InvalidOperationException or NotSupportedException)
        {
            return null;
        }
    }

    public async Task SetRequestedAsync(bool enabled)
    {
        await gate.WaitAsync();
        try
        {
            if (requested == enabled)
            {
                if (!enabled) return;
                long now = Environment.TickCount64;
                if (now < nextRecheckAtMs) return;
                nextRecheckAtMs = now + RecheckIntervalMs;
                await EnsureRunningAsync();
                return;
            }
            requested = enabled;
            if (enabled)
            {
                nextRecheckAtMs = Environment.TickCount64 + RecheckIntervalMs;
                await StartAsync();
            }
            else
            {
                nextRecheckAtMs = 0;
                await StopAsync();
            }
        }
        catch (Exception error) when (error is COMException or UnauthorizedAccessException or InvalidOperationException or NotSupportedException)
        {
            log($"モバイル ホットスポットを{(enabled ? "開始" : "停止")}できませんでした。{error.Message}");
        }
        finally { gate.Release(); }
    }

    private async Task EnsureRunningAsync()
    {
        var profile = NetworkInformation.GetInternetConnectionProfile();
        if (profile == null) return;
        var manager = NetworkOperatorTetheringManager.CreateFromConnectionProfile(profile);
        if (manager.TetheringOperationalState == TetheringOperationalState.Off)
        {
            await StartAsync();
        }
    }

    private async Task StartAsync()
    {
        var profile = NetworkInformation.GetInternetConnectionProfile();
        if (profile == null)
        {
            log("モバイル ホットスポットに使えるネットワーク接続がありません。Windows のネットワーク設定を確認してください。");
            return;
        }
        var capability = NetworkOperatorTetheringManager.GetTetheringCapabilityFromConnectionProfile(profile);
        if (capability != TetheringCapability.Enabled)
        {
            log($"このネットワークではモバイル ホットスポットを自動起動できません（{capability}）。");
            return;
        }

        var manager = NetworkOperatorTetheringManager.CreateFromConnectionProfile(profile);
        if (manager.TetheringOperationalState == TetheringOperationalState.On)
        {
            log("起動済みのモバイル ホットスポットを使います。");
            return;
        }
        if (manager.TetheringOperationalState != TetheringOperationalState.Off)
        {
            log("モバイル ホットスポットの状態を確認できません。Windows の設定を確認してください。");
            return;
        }

        owned = null;
        var result = await manager.StartTetheringAsync();
        if (result.Status == TetheringOperationStatus.Success)
        {
            owned = manager;
            log("モバイル ホットスポットを開始しました。");
        }
        else log($"モバイル ホットスポットを開始できませんでした（{result.Status}）。{result.AdditionalErrorMessage}");
    }

    private async Task StopAsync()
    {
        if (owned is not { } manager) return;
        owned = null;
        if (manager.TetheringOperationalState == TetheringOperationalState.Off) return;

        var result = await manager.StopTetheringAsync();
        if (result.Status == TetheringOperationStatus.Success) log("モバイル ホットスポットを停止しました。");
        else log($"モバイル ホットスポットを停止できませんでした（{result.Status}）。{result.AdditionalErrorMessage}");
    }
}
