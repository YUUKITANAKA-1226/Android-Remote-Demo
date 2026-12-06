using PocketFit.Hosting;

namespace PocketFit.Tray;

internal sealed record EncoderChoice(string Label, string Code)
{
    public override string ToString() => Label;
}

internal static class EncoderPresentation
{
    public static IReadOnlyList<EncoderChoice> BuildChoices(IReadOnlyList<string> available)
    {
        string best = DxgiDisplay.BestAvailableEncoder(available);
        var result = new List<EncoderChoice>(available.Count);
        foreach (string code in available)
        {
            bool isBest = string.Equals(code, best, StringComparison.OrdinalIgnoreCase);
            string label = code switch
            {
                "nvenc" => "NVIDIA NVENC（推奨・最軽負荷 / AV1・HEVC・H.264）",
                "amf" => isBest
                    ? "AMD AMF（このPCの推奨・GPU専用回路で低〜中負荷 / H.264）"
                    : "AMD AMF（GPU専用回路・低〜中負荷 / H.264）",
                "qsv" => isBest
                    ? "Intel Quick Sync（このPCの推奨・GPU専用回路で低負荷 / H.264）"
                    : "Intel Quick Sync（GPU専用回路・低負荷 / H.264）",
                _ => isBest
                    ? "CPU (H.264)（CPU負荷が高い・GPUエンコーダー非検出）"
                    : "CPU (H.264)（CPU負荷が最も高い・非推奨）"
            };
            result.Add(new EncoderChoice(label, code));
        }
        return result;
    }

    public static string FormatHint(string selectedCode, IReadOnlySet<string> availableCodes)
    {
        bool hasNvenc = availableCodes.Contains("nvenc");
        bool hasAmf = availableCodes.Contains("amf");
        bool hasQsv = availableCodes.Contains("qsv");

        string selectedNote = selectedCode switch
        {
            "nvenc" => "負荷の目安: 最も軽い（NVENC 専用回路を使用するため 3D GPU・CPU への影響最小、AV1 / HEVC / H.264 対応）。",
            "amf" => hasNvenc
                ? "負荷の目安: 低〜中（AMD GPU 専用メディアエンジン使用・H.264）。このPCでは NVIDIA NVENC の方が低負荷かつ AV1/HEVC 対応です。"
                : "負荷の目安: 低〜中（このPCでは最軽負荷 / AMD GPU 専用メディアエンジン使用）。※ NVIDIA GPU 非搭載のため NVENC・AV1/HEVC は無効（H.264 で自動配信）。",
            "qsv" => hasNvenc
                ? "負荷の目安: 低（Intel iGPU 専用回路使用・H.264）。このPCでは NVIDIA NVENC の方がゼロコピーで低遅延です。"
                : "負荷の目安: 低（このPCでは最軽負荷 / Intel iGPU 専用回路使用）。※ NVIDIA GPU 非搭載のため NVENC・AV1/HEVC は無効（H.264 で自動配信）。",
            _ => hasNvenc || hasAmf || hasQsv
                ? "負荷の目安: 最も高い（CPU のみで処理するため CPU 使用率・発熱が大きく、ゲームの FPS 低下に注意）。搭載 GPU エンコーダーの使用を推奨します。"
                : "負荷の目安: 最も高い（CPU のみで処理するため CPU 使用率・発熱大）。ハードウェア GPU エンコーダー非検出のため H.264 (CPU) で配信します。"
        };

        var ranking = new List<string> { "CPU（最重）" };
        if (hasAmf) ranking.Add(hasNvenc ? "AMD AMF" : "AMD AMF（推奨）");
        if (hasQsv) ranking.Add(hasNvenc || hasAmf ? "Intel QSV" : "Intel QSV（推奨）");
        if (hasNvenc) ranking.Add("NVIDIA NVENC（最軽・推奨）");

        return selectedNote + "\nこのPCで選択可能（負荷が高い順）: " + string.Join(" ＞ ", ranking);
    }
}
