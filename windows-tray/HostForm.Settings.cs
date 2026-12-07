using System.Net;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed partial class HostForm
{
    private void LoadSettings()
    {
        var settings = TraySettings.Load(Log);
        PopulateAddresses(settings.Address, null);
        PopulateMonitors(settings.MonitorId, null);
        bluetooth.Checked = settings.Bluetooth;
        video.Checked = settings.Video;
        auto1080pSingleMonitor.Checked = settings.Auto1080pSingleMonitor;
        UpdateAudioCheckboxLabel(AudioRouting.FindVirtualSinkName(), settings.MutePcSpeaker);
        ffmpeg.Text = settings.Ffmpeg;
        PopulateEncoders(settings.Encoder, null);
        try
        {
            startup.Checked = TraySettings.StartsWithWindows();
            autoHotspot.Checked = TraySettings.AutoHotspotEnabled();
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.Security.SecurityException) { Log(error.Message); }
    }

    private void SyncControlsFromService(ServiceSnapshot snapshot)
    {
        bluetooth.Checked = snapshot.Settings.Bluetooth;
        video.Checked = snapshot.Settings.Video;
        auto1080pSingleMonitor.Checked = snapshot.Settings.Auto1080pSingleMonitor;
        PopulateAddresses(snapshot.Settings.Address, snapshot.LocalAddresses);
        PopulateMonitors(snapshot.Settings.MonitorId, snapshot.Monitors);
        PopulateEncoders(snapshot.Settings.Encoder, snapshot.AvailableEncoders);
        UpdateAudioCheckboxLabel(snapshot.VirtualAudioSinkName, snapshot.Settings.MutePcSpeaker);
        ffmpeg.Text = snapshot.FfmpegPath ?? HostStorage.MachineFfmpegPath;
    }

    private void PopulateEncoders(string? selectedCode, IReadOnlyList<string>? availableOverride)
    {
        var available = availableOverride is { Count: > 0 } ? availableOverride : DxgiDisplay.DetectAvailableEncoders();
        encoders.Items.Clear();
        foreach (var choice in EncoderPresentation.BuildChoices(available)) encoders.Items.Add(choice);
        encoders.SelectedItem = encoders.Items.Cast<EncoderChoice>().FirstOrDefault(choice => choice.Code == selectedCode)
            ?? encoders.Items[0];
        UpdateEncoderHint();
    }

    private void UpdateEncoderHint()
    {
        var codes = encoders.Items.Cast<EncoderChoice>().Select(choice => choice.Code).ToHashSet(StringComparer.OrdinalIgnoreCase);
        string code = (encoders.SelectedItem as EncoderChoice)?.Code ?? "cpu";
        encoderHint.Text = EncoderPresentation.FormatHint(code, codes);
    }

    private void UpdateAudioCheckboxLabel(string? sinkName, bool? desiredChecked = null)
    {
        mutePcSpeaker.Text = sinkName != null
            ? $"配信中はPCスピーカーから音を出さない（{sinkName} 使用）"
            : "配信中はPCスピーカーから音を出さない（Steam Streaming Speakers / VB-Cable が必要）";
        if (desiredChecked.HasValue)
            mutePcSpeaker.Checked = desiredChecked.Value && sinkName != null;
    }

    private void PopulateAddresses(string? selected, IReadOnlyList<string>? overrideList)
    {
        addresses.Items.Clear();
        var automatically = new AddressChoice("自動（同じLANのIPv4）", null);
        addresses.Items.Add(automatically);
        var available = overrideList != null
            ? overrideList.Select(s => IPAddress.TryParse(s, out var parsed) ? parsed : null).Where(ip => ip != null).Cast<IPAddress>().ToArray()
            : HostNetwork.GetLocalAddresses().Where(address => !IPAddress.IsLoopback(address)).ToArray();
        foreach (var address in available) addresses.Items.Add(new AddressChoice(address.ToString(), address));
        addresses.SelectedItem = addresses.Items.Cast<AddressChoice>().FirstOrDefault(choice => choice.Address?.ToString() == selected && selected != null)
            ?? automatically;
    }

    private void PopulateMonitors(string? selectedId, IReadOnlyList<ServiceMonitorInfo>? overrideList)
    {
        monitors.Items.Clear();
        var primaryAuto = new MonitorChoice("プライマリモニター（自動）", null);
        monitors.Items.Add(primaryAuto);
        if (overrideList != null)
        {
            foreach (var monitor in overrideList) monitors.Items.Add(new MonitorChoice(monitor.Label, monitor.Id));
        }
        else
        {
            foreach (var monitor in DxgiDisplay.EnumerateMonitors())
                monitors.Items.Add(new MonitorChoice(monitor.Label, monitor.Id));
        }
        monitors.SelectedItem = monitors.Items.Cast<MonitorChoice>().FirstOrDefault(choice => choice.Id == selectedId && selectedId != null)
            ?? primaryAuto;
    }

    private ServiceSettings ReadServiceSettingsFromUi() => new()
    {
        Bluetooth = bluetooth.Checked,
        Video = video.Checked,
        Address = (addresses.SelectedItem as AddressChoice)?.Address?.ToString(),
        Encoder = ((EncoderChoice)encoders.SelectedItem!).Code,
        MonitorId = (monitors.SelectedItem as MonitorChoice)?.Id,
        MutePcSpeaker = mutePcSpeaker.Checked,
        Auto1080pSingleMonitor = auto1080pSingleMonitor.Checked,
        AutoStart = serviceSnapshot?.Settings.AutoStart ?? true
    };

    private void ChangeStartup()
    {
        if (updatingStartup) return;
        try { TraySettings.SetStartup(startup.Checked); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or InvalidOperationException or System.Security.SecurityException)
        {
            updatingStartup = true;
            startup.Checked = !startup.Checked;
            updatingStartup = false;
            MessageBox.Show(this, error.Message, "自動起動を設定できませんでした", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }

    private void ChangeHotspotSetting()
    {
        try { TraySettings.SetAutoHotspot(autoHotspot.Checked); }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
            Log($"ホットスポットの設定を保存できませんでした。{error.Message}");
        }
        if (serviceConnected) _ = UpdateServiceHotspotAsync();
        else if (runTask != null) _ = hotspot.SetRequestedAsync(autoHotspot.Checked && video.Checked && (addresses.SelectedItem as AddressChoice)?.Address == null);
    }

    private void BrowseFfmpeg()
    {
        using var dialog = new OpenFileDialog { Title = "ffmpeg.exe を選択", Filter = "FFmpeg (ffmpeg.exe)|ffmpeg.exe|実行ファイル (*.exe)|*.exe" };
        if (dialog.ShowDialog(this) == DialogResult.OK) ffmpeg.Text = dialog.FileName;
    }

    private sealed record AddressChoice(string Label, IPAddress? Address) { public override string ToString() => Label; }
    private sealed record MonitorChoice(string Label, string? Id) { public override string ToString() => Label; }
}
