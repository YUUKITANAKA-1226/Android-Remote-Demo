using System.Runtime.InteropServices;

namespace PocketFit.Hosting;

public sealed record DxgiMonitor(int AdapterIndex, int OutputIndex, uint VendorId, string DeviceName,
    int Left, int Top, int Width, int Height, bool IsPrimary, string FriendlyName = "")
{
    public bool IsNvidia => VendorId == 0x10DE;
    public bool IsAmd => VendorId == 0x1002;
    public bool IsIntel => VendorId == 0x8086;
    public string? GpuVendorName => IsNvidia ? "NVIDIA" : IsAmd ? "AMD" : IsIntel ? "Intel" : null;
    public string Id => $"{AdapterIndex}:{OutputIndex}";
    public string DisplayTitle => !string.IsNullOrWhiteSpace(FriendlyName) ? FriendlyName : DeviceName.Replace(@"\\.\", "");
    public string Label => GpuVendorName is { } gpu
        ? $"{DisplayTitle} · {gpu} · {Width}×{Height}{(IsPrimary ? "（メイン）" : "")}"
        : $"{DisplayTitle} · {Width}×{Height}{(IsPrimary ? "（メイン）" : "")}";
}

public static class DxgiDisplay
{
    private static readonly Guid IdxgiFactory1Iid = new("770aae78-f26f-4dba-a829-253c83d1b387");

    public static IReadOnlyList<DxgiMonitor> EnumerateMonitors()
    {
        var list = new List<DxgiMonitor>();
        var friendlyNames = GetFriendlyNames();
        try
        {
            Guid iid = IdxgiFactory1Iid;
            if (CreateDXGIFactory1(ref iid, out IntPtr factory) < 0 || factory == IntPtr.Zero) return list;
            try
            {
                var enumAdapters = Vtable<EnumAdapters1Delegate>(factory, 12);
                for (uint a = 0; enumAdapters(factory, a, out IntPtr adapter) == 0; a++)
                {
                    try
                    {
                        uint vendorId = 0;
                        var getAdapterDesc = Vtable<GetAdapterDesc1Delegate>(adapter, 10);
                        if (getAdapterDesc(adapter, out var adapterDesc) == 0) vendorId = adapterDesc.VendorId;

                        var enumOutputs = Vtable<EnumOutputsDelegate>(adapter, 7);
                        for (uint o = 0; enumOutputs(adapter, o, out IntPtr output) == 0; o++)
                        {
                            try
                            {
                                var getDesc = Vtable<GetOutputDescDelegate>(output, 7);
                                if (getDesc(output, out var desc) != 0 || desc.AttachedToDesktop == 0) continue;
                                var r = desc.DesktopCoordinates;
                                int width = Math.Max(0, r.Right - r.Left);
                                int height = Math.Max(0, r.Bottom - r.Top);
                                if (width < 2 || height < 2) continue;
                                bool isPrimary = r.Left == 0 && r.Top == 0;
                                friendlyNames.TryGetValue(desc.DeviceName, out string? friendly);
                                list.Add(new DxgiMonitor((int)a, (int)o, vendorId, desc.DeviceName,
                                    r.Left, r.Top, width, height, isPrimary, friendly ?? ""));
                            }
                            finally { Marshal.Release(output); }
                        }
                    }
                    finally { Marshal.Release(adapter); }
                }
            }
            finally { Marshal.Release(factory); }
        }
        catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or SEHException) { }
        return list.OrderByDescending(m => m.IsPrimary).ThenBy(m => m.AdapterIndex).ThenBy(m => m.OutputIndex).ToArray();
    }

    public static string FormatMonitorList(IReadOnlyList<DxgiMonitor> monitors, int maxUtf8Bytes = 220)
    {
        if (monitors.Count == 0) return "";
        var parts = new List<string>(Math.Min(monitors.Count, 8));
        int totalBytes = 0;
        for (int i = 0; i < monitors.Count && parts.Count < 8; i++)
        {
            string clean = SanitizeWireLabel(monitors[i].Label, 48);
            if (clean.Length == 0) clean = $"モニター{i + 1}";
            int partBytes = System.Text.Encoding.UTF8.GetByteCount(clean);
            int sepBytes = parts.Count > 0 ? 1 : 0;
            if (totalBytes + sepBytes + partBytes > maxUtf8Bytes) break;
            parts.Add(clean);
            totalBytes += sepBytes + partBytes;
        }
        return string.Join('|', parts);
    }

    private static string SanitizeWireLabel(string text, int maxChars)
    {
        if (string.IsNullOrWhiteSpace(text)) return "";
        var chars = text.Where(c => !char.IsControl(c) && c != '|').ToArray();
        string cleaned = new string(chars).Trim();
        return cleaned.Length > maxChars ? cleaned[..maxChars].TrimEnd() : cleaned;
    }

    private static Dictionary<string, string> GetFriendlyNames()
    {
        var map = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            const uint qdcOnlyActivePaths = 2;
            if (GetDisplayConfigBufferSizes(qdcOnlyActivePaths, out uint pathCount, out uint modeCount) != 0 || pathCount == 0)
                return map;
            var paths = new DisplayConfigPathInfo[pathCount];
            var modes = new DisplayConfigModeInfo[modeCount];
            if (QueryDisplayConfig(qdcOnlyActivePaths, ref pathCount, paths, ref modeCount, modes, IntPtr.Zero) != 0)
                return map;
            for (int i = 0; i < pathCount; i++)
            {
                var src = new DisplayConfigSourceDeviceName
                {
                    Header = new DisplayConfigDeviceInfoHeader
                    {
                        Type = 1,
                        Size = (uint)Marshal.SizeOf<DisplayConfigSourceDeviceName>(),
                        AdapterId = paths[i].SourceInfo.AdapterId,
                        Id = paths[i].SourceInfo.Id
                    }
                };
                if (DisplayConfigGetDeviceInfo(ref src) != 0 || string.IsNullOrWhiteSpace(src.ViewGdiDeviceName))
                    continue;
                if (map.ContainsKey(src.ViewGdiDeviceName)) continue;

                var tgt = new DisplayConfigTargetDeviceName
                {
                    Header = new DisplayConfigDeviceInfoHeader
                    {
                        Type = 2,
                        Size = (uint)Marshal.SizeOf<DisplayConfigTargetDeviceName>(),
                        AdapterId = paths[i].TargetInfo.AdapterId,
                        Id = paths[i].TargetInfo.Id
                    }
                };
                if (DisplayConfigGetDeviceInfo(ref tgt) != 0) continue;

                string name = SanitizeWireLabel(tgt.MonitorFriendlyDeviceName, 32);
                if (name.Length == 0 && IsInternalDisplay(tgt.OutputTechnology))
                    name = "内蔵ディスプレイ";
                if (name.Length > 0)
                    map[src.ViewGdiDeviceName] = name;
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or SEHException) { }
        return map;
    }

    private static bool IsInternalDisplay(uint outputTechnology) =>
        outputTechnology is 0x80000000u or 6u or 11u or 13u;

    public static IReadOnlyList<string> DetectAvailableEncoders()
    {
        bool hasNvidia = false, hasAmd = false, hasIntel = false;
        try
        {
            Guid iid = IdxgiFactory1Iid;
            if (CreateDXGIFactory1(ref iid, out IntPtr factory) >= 0 && factory != IntPtr.Zero)
            {
                try
                {
                    var enumAdapters = Vtable<EnumAdapters1Delegate>(factory, 12);
                    for (uint a = 0; enumAdapters(factory, a, out IntPtr adapter) == 0; a++)
                    {
                        try
                        {
                            var getAdapterDesc = Vtable<GetAdapterDesc1Delegate>(adapter, 10);
                            if (getAdapterDesc(adapter, out var desc) != 0) continue;
                            if ((desc.Flags & DxgiAdapterFlagSoftware) != 0) continue;
                            if (desc.VendorId == 0x10DE) hasNvidia = true;
                            else if (desc.VendorId == 0x1002) hasAmd = true;
                            else if (desc.VendorId == 0x8086) hasIntel = true;
                        }
                        finally { Marshal.Release(adapter); }
                    }
                }
                finally { Marshal.Release(factory); }
            }
        }
        catch (Exception ex) when (ex is DllNotFoundException or EntryPointNotFoundException or SEHException) { }

        var available = new List<string>(4);
        if (hasNvidia) available.Add("nvenc");
        if (hasAmd) available.Add("amf");
        if (hasIntel) available.Add("qsv");
        available.Add("cpu");
        return available;
    }

    public static string BestAvailableEncoder(IReadOnlyList<string>? available = null)
    {
        var list = available ?? DetectAvailableEncoders();
        return list.Count > 0 ? list[0] : "cpu";
    }

    public static DxgiMonitor? FindMonitor(string? monitorId) => FindMonitor(EnumerateMonitors(), monitorId);

    internal static DxgiMonitor? FindMonitor(IReadOnlyList<DxgiMonitor> monitors, string? monitorId)
    {
        if (monitors.Count == 0) return null;
        if (!string.IsNullOrWhiteSpace(monitorId))
        {
            var matched = monitors.FirstOrDefault(m => string.Equals(m.Id, monitorId, StringComparison.OrdinalIgnoreCase)
                || string.Equals(m.DeviceName, monitorId, StringComparison.OrdinalIgnoreCase));
            if (matched != null) return matched;
        }
        return monitors.FirstOrDefault(m => m.IsPrimary) ?? monitors[0];
    }

    public static bool TryGetMonitorBounds(string deviceName, out (int Left, int Top, int Width, int Height) bounds)
    {
        bounds = default;
        if (string.IsNullOrWhiteSpace(deviceName)) return false;
        if (!TryReadMode(deviceName, EnumCurrentSettings, out var mode)) return false;
        if (mode.PelsWidth < 2 || mode.PelsHeight < 2) return false;
        bounds = (mode.PositionX, mode.PositionY, mode.PelsWidth, mode.PelsHeight);
        return true;
    }

    internal static IDisposable? TryUse1080p(DxgiMonitor monitor, Action<string> log, out DxgiMonitor streamMonitor)
    {
        streamMonitor = monitor;
        string device = monitor.DeviceName;
        if (!TryReadMode(device, EnumCurrentSettings, out var original) ||
            original.PelsWidth <= original.PelsHeight || original.PelsWidth * 9 == original.PelsHeight * 16)
            return null;

        var candidates = new List<DevModeW>();
        for (int i = 0; TryReadMode(device, i, out var mode); i++)
        {
            if (mode.PelsWidth == 1920 && mode.PelsHeight == 1080 && mode.BitsPerPel == original.BitsPerPel &&
                mode.DisplayOrientation == original.DisplayOrientation && mode.DisplayFlags == original.DisplayFlags)
                candidates.Add(mode);
        }

        foreach (var candidate in candidates.OrderBy(mode => Math.Abs((long)mode.DisplayFrequency - original.DisplayFrequency)))
        {
            var target = candidate;
            if (ChangeMode(device, ref target, CdsTest) != 0) continue;

            var restore = original;
            if (ChangeMode(device, ref restore, CdsTest) != 0 ||
                !TryReadMode(device, EnumCurrentSettings, out var current) || !SameMode(current, original))
                break;
            if (ChangeMode(device, ref target, 0) != 0) continue;

            if (TryReadMode(device, EnumCurrentSettings, out var applied) && applied.PelsWidth == 1920 && applied.PelsHeight == 1080)
            {
                streamMonitor = monitor with { Left = applied.PositionX, Top = applied.PositionY, Width = 1920, Height = 1080 };
                log($"配信中の表示モードを 1920×1080 / {applied.DisplayFrequency} Hz に切り替えました。");
                return new DisplayModeRestore(device, original, applied, log);
            }

            // The driver accepted the change but the applied mode could not be verified.
            ChangeMode(device, ref restore, 0);
            break;
        }

        log("1080p の表示モードへ切り替えられなかったため、現在の解像度で配信します。");
        return null;
    }

    private static bool TryReadMode(string device, int index, out DevModeW mode)
    {
        mode = new DevModeW { Size = (ushort)Marshal.SizeOf<DevModeW>() };
        return EnumDisplaySettingsExW(device, index, ref mode, 0);
    }

    private static bool SameMode(DevModeW a, DevModeW b) =>
        a.PelsWidth == b.PelsWidth && a.PelsHeight == b.PelsHeight && a.DisplayFrequency == b.DisplayFrequency &&
        a.DisplayOrientation == b.DisplayOrientation && a.BitsPerPel == b.BitsPerPel && a.DisplayFlags == b.DisplayFlags;

    private static int ChangeMode(string device, ref DevModeW mode, uint flags)
    {
        // Keep positioning and other display properties outside the mode change.
        mode.Fields &= DmPelsWidth | DmPelsHeight | DmDisplayFrequency;
        return ChangeDisplaySettingsExW(device, ref mode, IntPtr.Zero, flags, IntPtr.Zero);
    }

    private sealed class DisplayModeRestore(string device, DevModeW original, DevModeW applied, Action<string> log) : IDisposable
    {
        public void Dispose()
        {
            if (!TryReadMode(device, EnumCurrentSettings, out var current) || !SameMode(current, applied)) return;

            var restore = original;
            int result = ChangeMode(device, ref restore, 0);
            log(result == 0
                ? $"表示モードを {original.PelsWidth}×{original.PelsHeight} / {original.DisplayFrequency} Hz に戻しました。"
                : $"配信前の表示モードに戻せませんでした（Windows エラー {result}）。");
        }
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DxgiAdapterDesc1
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Description;
        public uint VendorId, DeviceId, SubSysId, Revision;
        public UIntPtr DedicatedVideoMemory, DedicatedSystemMemory, SharedSystemMemory;
        public long AdapterLuid;
        public uint Flags;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Rect { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DxgiOutputDesc
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        public Rect DesktopCoordinates;
        public int AttachedToDesktop;
        public int Rotation;
        public IntPtr Monitor;
    }

    private delegate int EnumAdapters1Delegate(IntPtr factory, uint index, out IntPtr adapter);
    private delegate int GetAdapterDesc1Delegate(IntPtr adapter, out DxgiAdapterDesc1 desc);
    private delegate int EnumOutputsDelegate(IntPtr adapter, uint index, out IntPtr output);
    private delegate int GetOutputDescDelegate(IntPtr output, out DxgiOutputDesc desc);

    private static T Vtable<T>(IntPtr obj, int slot) where T : Delegate
    {
        IntPtr vt = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vt, slot * IntPtr.Size);
        return Marshal.GetDelegateForFunctionPointer<T>(fn);
    }

    private const uint DxgiAdapterFlagSoftware = 2;
    private const int EnumCurrentSettings = -1;
    private const uint CdsTest = 0x00000002;
    private const uint DmPelsWidth = 0x00080000;
    private const uint DmPelsHeight = 0x00100000;
    private const uint DmDisplayFrequency = 0x00400000;

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DevModeW
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        public ushort SpecVersion, DriverVersion, Size, DriverExtra;
        public uint Fields;
        public int PositionX, PositionY;
        public uint DisplayOrientation, DisplayFixedOutput;
        public short Color, Duplex, YResolution, TTOption, Collate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string FormName;
        public ushort LogPixels;
        public uint BitsPerPel;
        public int PelsWidth, PelsHeight;
        public uint DisplayFlags, DisplayFrequency;
        public uint ICMMethod, ICMIntent, MediaType, DitherType, Reserved1, Reserved2, PanningWidth, PanningHeight;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Luid { public uint LowPart; public int HighPart; }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigPathSourceInfo { public Luid AdapterId; public uint Id, ModeInfoIdx, StatusFlags; }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigRational { public uint Numerator, Denominator; }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigPathTargetInfo
    {
        public Luid AdapterId;
        public uint Id, ModeInfoIdx, OutputTechnology, Rotation, Scaling;
        public DisplayConfigRational RefreshRate;
        public uint ScanLineOrdering;
        public int TargetAvailable;
        public uint StatusFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigPathInfo
    {
        public DisplayConfigPathSourceInfo SourceInfo;
        public DisplayConfigPathTargetInfo TargetInfo;
        public uint Flags;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigModeInfo
    {
        public uint InfoType, Id;
        public Luid AdapterId;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 48)] public byte[] ModeInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct DisplayConfigDeviceInfoHeader { public uint Type, Size; public Luid AdapterId; public uint Id; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DisplayConfigSourceDeviceName
    {
        public DisplayConfigDeviceInfoHeader Header;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string ViewGdiDeviceName;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct DisplayConfigTargetDeviceName
    {
        public DisplayConfigDeviceInfoHeader Header;
        public uint Flags, OutputTechnology;
        public ushort EdidManufactureId, EdidProductCodeId;
        public uint ConnectorInstance;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string MonitorFriendlyDeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string MonitorDevicePath;
    }

    [DllImport("dxgi.dll")]
    private static extern int CreateDXGIFactory1(ref Guid riid, out IntPtr ppFactory);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool EnumDisplaySettingsExW(string lpszDeviceName, int iModeNum, ref DevModeW lpDevMode, uint dwFlags);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    private static extern int ChangeDisplaySettingsExW(string deviceName, ref DevModeW mode, IntPtr window, uint flags, IntPtr parameter);

    [DllImport("user32.dll")]
    private static extern int GetDisplayConfigBufferSizes(uint flags, out uint numPathArrayElements, out uint numModeInfoArrayElements);

    [DllImport("user32.dll")]
    private static extern int QueryDisplayConfig(uint flags, ref uint numPathArrayElements, [Out] DisplayConfigPathInfo[] pathArray,
        ref uint numModeInfoArrayElements, [Out] DisplayConfigModeInfo[] modeInfoArray, IntPtr currentTopologyId);

    [DllImport("user32.dll")]
    private static extern int DisplayConfigGetDeviceInfo(ref DisplayConfigSourceDeviceName requestPacket);

    [DllImport("user32.dll")]
    private static extern int DisplayConfigGetDeviceInfo(ref DisplayConfigTargetDeviceName requestPacket);
}
