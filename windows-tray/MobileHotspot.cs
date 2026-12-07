using System.Runtime.InteropServices;
using Windows.Networking.Connectivity;
using Windows.Networking.NetworkOperators;

namespace PocketFit.Tray;

internal sealed class MobileHotspot(Action<string> log)
{
    private readonly SemaphoreSlim gate = new(1, 1);
    private NetworkOperatorTetheringManager? owned;
    private bool requested;

    public static (string Ssid, string Passphrase)? TryGetCredentials()
    {
        try
        {
            var profile = NetworkInformation.GetInternetConnectionProfile();
            if (profile == null) return null;
            var manager = NetworkOperatorTetheringManager.CreateFromConnectionProfile(profile);
            var cfg = manager.GetCurrentAccessPointConfiguration();
            string ssid = cfg.Ssid?.Trim() ?? "";
            string pass = cfg.Passphrase ?? "";
            return ssid.Length > 0 ? (ssid, pass) : null;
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
            if (requested == enabled) return;
            requested = enabled;
            if (enabled) await StartAsync();
            else await StopAsync();
        }
        catch (Exception error) when (error is COMException or UnauthorizedAccessException or InvalidOperationException or NotSupportedException)
        {
            log($"モバイル ホットスポットを{(enabled ? "開始" : "停止")}できませんでした。{error.Message}");
        }
        finally { gate.Release(); }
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
