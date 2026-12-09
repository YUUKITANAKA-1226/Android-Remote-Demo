using System.Globalization;
using System.Net;
using System.Numerics;
using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed partial class HostForm
{
    private volatile ServiceSettings localTuning = new();
    private readonly TextBox keyframeThrottle = new() { Width = 96 };
    private readonly TextBox keyframeInterval = new() { Width = 96 };
    private readonly TextBox udpBurst = new() { Width = 96 };
    private readonly TextBox udpPace = new() { Width = 96 };
    private readonly TextBox udpPaceThreshold = new() { Width = 96 };
    private readonly TextBox minButtonHold = new() { Width = 96 };
    private readonly TextBox abrMin = new() { Width = 96 };
    private readonly TextBox abrRecoveryDelay = new() { Width = 96 };
    private readonly CheckBox nvencEventCapture = new() { AutoSize = true, ThreeState = true };
    private readonly CheckBox viiperDeferRelease = new() { AutoSize = true, ThreeState = true };
    private readonly Button saveTuning = UiBuilder.NewButton("詳細調整を保存", ButtonTone.Primary);

    private void AddTuningSettings(TableLayoutPanel page)
    {
        var panel = UiBuilder.CreatePanel(page, "詳細調整");
        UiBuilder.AddWide(panel, new Label { AutoSize = true, Text = "変更は次回の接続から適用されます。" });
        AddTuningField(panel, "キーフレーム要求スロットル (ms)", keyframeThrottle, ServiceSettings.KeyframeThrottleMsRange);
        AddTuningField(panel, "キーフレーム間隔 (ms)", keyframeInterval, ServiceSettings.KeyframeIntervalMsRange);
        AddTuningField(panel, "UDP 送信バースト (パケット)", udpBurst, ServiceSettings.UdpBurstPacketsRange);
        AddTuningField(panel, "UDP ペーシング (µs)", udpPace, ServiceSettings.UdpPaceUsRange);
        AddTuningField(panel, "UDP ペーシングのしきい値 (シャード)", udpPaceThreshold, ServiceSettings.UdpPaceThresholdShardsRange);
        AddTuningField(panel, "VIIPER 最小ボタン保持 (ms)", minButtonHold, ServiceSettings.MinButtonHoldMsRange);
        AddTuningField(panel, "ABR 最小ビットレート (Mbps)", abrMin, ServiceSettings.AbrMinMbpsRange);
        AddTuningField(panel, "ABR 復帰待ち (ms)", abrRecoveryDelay, ServiceSettings.AbrRecoveryDelayMsRange);
        UiBuilder.AddField(panel, "NVENC イベントキャプチャ", nvencEventCapture);
        UiBuilder.AddField(panel, "VIIPER ボタン解放の遅延処理", viiperDeferRelease);
        UiBuilder.AddWide(panel, new Label { AutoSize = true, Text = "チェックなし＝無効、チェックあり＝有効、中間状態＝既定（イベントキャプチャOFF / ボタン解放遅延ON）" });
        saveTuning.Click += async (_, _) => await SaveTuningAsync();
        UiBuilder.AddWide(panel, saveTuning);
    }

    private static void AddTuningField(TableLayoutPanel panel, string label, TextBox field, ServiceSettings.TuningRange range)
    {
        UiBuilder.AddField(panel, $"{label} ／ 既定 {range.Default}", field);
    }

    private void ShowTuning(ServiceSettings settings)
    {
        keyframeThrottle.Text = ServiceSettings.KeyframeThrottleMsRange.Clamp(settings.KeyframeThrottleMs).ToString();
        keyframeInterval.Text = ServiceSettings.KeyframeIntervalMsRange.Clamp(settings.KeyframeIntervalMs).ToString();
        udpBurst.Text = ServiceSettings.UdpBurstPacketsRange.Clamp(settings.UdpBurstPackets).ToString();
        udpPace.Text = ServiceSettings.UdpPaceUsRange.Clamp(settings.UdpPaceUs).ToString();
        udpPaceThreshold.Text = ServiceSettings.UdpPaceThresholdShardsRange.Clamp(settings.UdpPaceThresholdShards).ToString();
        minButtonHold.Text = ServiceSettings.MinButtonHoldMsRange.Clamp(settings.MinButtonHoldMs).ToString();
        abrMin.Text = ServiceSettings.AbrMinMbpsRange.Clamp(settings.AbrMinMbps).ToString();
        abrRecoveryDelay.Text = ServiceSettings.AbrRecoveryDelayMsRange.Clamp(settings.AbrRecoveryDelayMs).ToString();
        nvencEventCapture.CheckState = TuningCheckState(settings.NvencEventCapture);
        viiperDeferRelease.CheckState = TuningCheckState(settings.ViiperDeferRelease);
    }

    private ServiceSettings ReadTuning(ServiceSettings settings) => settings with
    {
        KeyframeThrottleMs = ReadTuningNumber(keyframeThrottle, ServiceSettings.KeyframeThrottleMsRange),
        KeyframeIntervalMs = ReadTuningNumber(keyframeInterval, ServiceSettings.KeyframeIntervalMsRange),
        UdpBurstPackets = ReadTuningNumber(udpBurst, ServiceSettings.UdpBurstPacketsRange),
        UdpPaceUs = ReadTuningNumber(udpPace, ServiceSettings.UdpPaceUsRange),
        UdpPaceThresholdShards = ReadTuningNumber(udpPaceThreshold, ServiceSettings.UdpPaceThresholdShardsRange),
        MinButtonHoldMs = ReadTuningNumber(minButtonHold, ServiceSettings.MinButtonHoldMsRange),
        AbrMinMbps = ReadTuningNumber(abrMin, ServiceSettings.AbrMinMbpsRange),
        AbrRecoveryDelayMs = ReadTuningNumber(abrRecoveryDelay, ServiceSettings.AbrRecoveryDelayMsRange),
        NvencEventCapture = ReadTuningCheckState(nvencEventCapture),
        ViiperDeferRelease = ReadTuningCheckState(viiperDeferRelease)
    };

    private static int ReadTuningNumber(TextBox field, ServiceSettings.TuningRange range) =>
        BigInteger.TryParse(field.Text, NumberStyles.Integer, CultureInfo.CurrentCulture, out var value)
            ? (int)BigInteger.Max(range.Min, BigInteger.Min(range.Max, value))
            : range.Default;

    private static CheckState TuningCheckState(bool? value) => value switch
    {
        true => CheckState.Checked,
        false => CheckState.Unchecked,
        null => CheckState.Indeterminate
    };

    private static bool? ReadTuningCheckState(CheckBox box) => box.CheckState switch
    {
        CheckState.Checked => true,
        CheckState.Unchecked => false,
        _ => null
    };

    private async Task SaveTuningAsync()
    {
        if (stopping || exiting || startingLocalHost || changingServiceHost || managingService) return;
        if (serviceConnected && serviceSnapshot is { } snapshot)
        {
            var desired = ReadTuning(snapshot.Settings);
            if (desired != snapshot.Settings)
            {
                changingServiceHost = true;
                UpdateStatus();
                try
                {
                    await SendPrivilegedServiceCommandAsync(
                        new ServiceRequest(ServiceActions.UpdateSettings, Settings: desired),
                        TrayIpcCli.UpdateSettings, "詳細調整を保存", timeoutMs: 5000);
                }
                finally
                {
                    changingServiceHost = false;
                    UpdateStatus();
                }
            }
            if (serviceSnapshot?.Settings is { } applied && applied == desired) ShowTuning(applied);
            return;
        }

        try
        {
            var desired = ReadTuning(localTuning);
            (TraySettings.Load(Log) with { Tuning = desired }).Save();
            localTuning = desired;
            ShowTuning(desired);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            Log($"詳細調整を保存できませんでした。{error.Message}");
        }
    }

    private void LoadSettings()
    {
        var settings = TraySettings.Load(Log);
        localTuning = settings.Tuning?.ClampTuning() ?? new ServiceSettings();
        ShowTuning(localTuning);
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
        ShowTuning(snapshot.Settings);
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

    private ServiceSettings ReadServiceSettingsFromUi() => ReadTuning(new ServiceSettings
    {
        Bluetooth = bluetooth.Checked,
        Video = video.Checked,
        Address = (addresses.SelectedItem as AddressChoice)?.Address?.ToString(),
        Encoder = ((EncoderChoice)encoders.SelectedItem!).Code,
        MonitorId = (monitors.SelectedItem as MonitorChoice)?.Id,
        MutePcSpeaker = mutePcSpeaker.Checked,
        Auto1080pSingleMonitor = auto1080pSingleMonitor.Checked,
        AutoStart = serviceSnapshot?.Settings.AutoStart ?? true
    });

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
