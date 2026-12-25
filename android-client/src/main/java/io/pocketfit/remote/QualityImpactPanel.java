package io.pocketfit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Game-style real-time impact gauges pinned at the top of the quality settings dialog.
 * Shows how the current combination of resolution, FPS, bitrate, codec, audio buffer,
 * and post-processing affects visual quality, responsiveness, data usage, and device load.
 */
final class QualityImpactPanel {
    record Metrics(int qualityScore, String qualityText,
                   int latencyScore, String latencyText,
                   int dataScore, String dataText,
                   int loadScore, String loadText) { }

    private final LinearLayout root;
    private final GaugeRow qualityRow;
    private final GaugeRow latencyRow;
    private final GaugeRow dataRow;
    private final GaugeRow loadRow;

    QualityImpactPanel(UiKit ui) {
        Context context = ui.context();
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        int padH = ui.dp(10);
        int padV = ui.dp(6);
        root.setPadding(padH, padV, padH, padV);
        root.setBackground(ui.background(0xff15202b, 8));

        var row1 = new LinearLayout(context);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        var row2 = new LinearLayout(context);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        var row2Params = new LinearLayout.LayoutParams(-1, -2);
        row2Params.topMargin = ui.dp(4);

        qualityRow = new GaugeRow(ui, "画質", false);
        latencyRow = new GaugeRow(ui, "応答性", false);
        dataRow = new GaugeRow(ui, "通信量", true);
        loadRow = new GaugeRow(ui, "負荷", true);

        addHalf(row1, qualityRow.view, ui.dp(10));
        addHalf(row1, latencyRow.view, 0);
        addHalf(row2, dataRow.view, ui.dp(10));
        addHalf(row2, loadRow.view, 0);

        root.addView(row1, new LinearLayout.LayoutParams(-1, -2));
        root.addView(row2, row2Params);
    }

    View view() { return root; }

    void update(RemotePrefs.QualityProfile profile, boolean isUsb, boolean isDual, boolean fecSplit,
                boolean cqp, boolean ultraLow, boolean noAudio,
                boolean subframes, boolean localCursor, boolean fsr, boolean interp) {
        update(profile, isUsb, isDual, fecSplit, cqp, ultraLow, noAudio,
                RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS, subframes, localCursor, fsr, interp);
    }

    void update(RemotePrefs.QualityProfile profile, boolean isUsb, boolean isDual, boolean fecSplit,
                boolean cqp, boolean ultraLow, boolean noAudio, int opusBitrateKbps,
                boolean subframes, boolean localCursor, boolean fsr, boolean interp) {
        Metrics m = evaluate(profile, isUsb, isDual, fecSplit, cqp, ultraLow, noAudio, opusBitrateKbps,
                subframes, localCursor, fsr, interp);
        qualityRow.set(m.qualityScore(), m.qualityText());
        latencyRow.set(m.latencyScore(), m.latencyText());
        dataRow.set(m.dataScore(), m.dataText());
        loadRow.set(m.loadScore(), m.loadText());
    }

    static Metrics evaluate(RemotePrefs.QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                            boolean cqp, boolean ultraLow, boolean noAudio,
                            boolean subframes, boolean localCursor, boolean fsr, boolean interp) {
        return evaluate(p, isUsb, isDual, fecSplit, cqp, ultraLow, noAudio,
                RemotePrefs.DEFAULT_OPUS_BITRATE_KBPS, subframes, localCursor, fsr, interp);
    }

    static Metrics evaluate(RemotePrefs.QualityProfile p, boolean isUsb, boolean isDual, boolean fecSplit,
                            boolean cqp, boolean ultraLow, boolean noAudio, int opusBitrateKbps,
                            boolean subframes, boolean localCursor, boolean fsr, boolean interp) {
        boolean effectiveUltraLow = !isUsb && ultraLow;
        boolean effectiveInterp = interp && p.fps() >= 30;
        double effectiveMbps = effectiveUltraLow ? 0.5 : (p.bitrateKbps() / 1000.0);

        // 1. Visual quality & smoothness (0..100, higher is better)
        int resPts = switch (p.height()) {
            case 1440 -> 36;
            case 1080 -> 30;
            case 720 -> 22;
            case 540 -> 15;
            default -> 10;
        };
        int effFps = effectiveInterp && p.fps() == 30 ? 55 : p.fps();
        int fpsPts = effFps >= 120 ? 28
                : effFps >= 90 ? 25
                : effFps >= 60 ? 22
                : effFps >= 40 ? 17
                : effFps >= 30 ? 13
                : effFps >= 24 ? 10
                : effFps >= 20 ? 8 : 5;
        // Bitrate contribution scales logarithmically (0.5 -> 4, 2 -> 12, 10 -> 21, 25 -> 26, 50 -> 28)
        double rateNorm = Math.log(effectiveMbps / 0.5 + 1.0) / Math.log(50.0 / 0.5 + 1.0);
        int ratePts = (int) Math.round(4 + 24 * clamp01(rateNorm));
        int codecPts = p.videoCodec() == StreamMedia.CODEC_AV1 ? 7
                : p.videoCodec() == StreamMedia.CODEC_HEVC ? 4 : 0;
        int fsrPts = fsr ? (p.height() <= 720 ? 6 : 2) : 0;
        int qualityScore = clamp100(resPts + fpsPts + ratePts + codecPts + fsrPts);
        String qualityText = qualityScore >= 82 ? "最高"
                : qualityScore >= 65 ? "高画質"
                : qualityScore >= 45 ? "標準"
                : qualityScore >= 28 ? "軽め" : "最小";

        // 2. Responsiveness / low latency (0..100, higher is faster)
        int fpsResp = p.fps() >= 120 ? 52
                : p.fps() >= 90 ? 48
                : p.fps() >= 60 ? 44
                : p.fps() >= 40 ? 36
                : p.fps() >= 30 ? 30
                : p.fps() >= 24 ? 22
                : p.fps() >= 20 ? 18 : 13;
        int transportPts = isUsb ? 20 : (p.preferUdp() ? 15 : 6);
        int subframePts = subframes ? 12 : 0;
        int audioPts = noAudio ? 16 : (int) Math.round(16 * (1.0 - clamp01((p.audioBufferMs() - 10.0) / 140.0)));
        int interpPenalty = effectiveInterp ? -16 : 0;
        // Local cursor removes pointer overshoot at low FPS without changing video latency.
        int cursorBonus = localCursor ? (p.fps() < 30 ? 16 : p.fps() <= 40 ? 8 : 3) : 0;
        int latencyScore = clamp100(fpsResp + transportPts + subframePts + audioPts + interpPenalty + cursorBonus);
        String latencyText = latencyScore >= 82 ? "超低遅延"
                : latencyScore >= 65 ? "速い"
                : latencyScore >= 45 ? "標準"
                : latencyScore >= 28 ? "やや遅め" : "遅延大";

        // 3. Data usage (0..100, higher is heavier)
        double totalMbps = RemotePrefs.estimateTotalMbps(p, isUsb, isDual, fecSplit, effectiveUltraLow, noAudio, opusBitrateKbps);
        // CQP / ABR reduce actual average usage compared to the configured ceiling.
        double expectedFactor = (cqp ? 0.65 : 1.0) * (p.adaptiveBitrate() ? 0.90 : 1.0);
        double shownMbps = totalMbps * expectedFactor;
        double dataNorm = Math.log(shownMbps / 0.4 + 1.0) / Math.log(55.0 / 0.4 + 1.0);
        int dataScore = clamp100((int) Math.round(100.0 * clamp01(dataNorm)));
        String compactUsage = RemotePrefs.formatDataUsageCompact(p, isUsb, isDual, fecSplit, effectiveUltraLow, noAudio, opusBitrateKbps);
        String dataText = (cqp || p.adaptiveBitrate()) ? "最大 " + compactUsage : compactUsage;

        // 4. Device / PC load & battery drain (0..100, higher is heavier)
        double pixelsPerSec = (p.height() * 16.0 / 9.0) * p.height() * p.fps();
        // Reference: 1440p @ 120fps (~442M px/s) -> heavy, 480p @ 15fps (~6M px/s) -> tiny
        double pxNorm = Math.log(pixelsPerSec / 5_000_000.0 + 1.0) / Math.log(450_000_000.0 / 5_000_000.0 + 1.0);
        int pxLoad = (int) Math.round(68.0 * clamp01(pxNorm));
        int codecLoad = p.videoCodec() == StreamMedia.CODEC_AV1 ? 10
                : p.videoCodec() == StreamMedia.CODEC_HEVC ? 4 : 0;
        int fsrLoad = fsr ? 10 : 0;
        int interpLoad = effectiveInterp ? 12 : 0;
        int audioLoad = noAudio ? -5 : 0;
        int loadScore = clamp100(pxLoad + codecLoad + fsrLoad + interpLoad + audioLoad);
        String loadText = loadScore >= 80 ? "重い"
                : loadScore >= 60 ? "やや重い"
                : loadScore >= 40 ? "普通"
                : loadScore >= 22 ? "軽い" : "とても軽い";

        return new Metrics(qualityScore, qualityText, latencyScore, latencyText,
                dataScore, dataText, loadScore, loadText);
    }

    private static void addHalf(LinearLayout row, View child, int rightMargin) {
        var params = new LinearLayout.LayoutParams(0, -2, 1f);
        params.rightMargin = rightMargin;
        row.addView(child, params);
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static int clamp100(int v) {
        return Math.max(4, Math.min(100, v));
    }

    private static final class GaugeRow {
        final LinearLayout view;
        private final TextView valueLabel;
        private final GaugeBar bar;
        private final boolean invertColor;

        GaugeRow(UiKit ui, String title, boolean invertColor) {
            this.invertColor = invertColor;
            Context context = ui.context();
            view = new LinearLayout(context);
            view.setOrientation(LinearLayout.VERTICAL);

            var header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            var titleView = ui.label(title, 11, UiKit.TEXT);
            valueLabel = ui.label("", 11, UiKit.ACCENT);
            valueLabel.setGravity(Gravity.END);
            header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
            header.addView(valueLabel, new LinearLayout.LayoutParams(-2, -2));

            bar = new GaugeBar(context);
            var barParams = new LinearLayout.LayoutParams(-1, ui.dp(6));
            barParams.topMargin = ui.dp(3);

            view.addView(header, new LinearLayout.LayoutParams(-1, -2));
            view.addView(bar, barParams);
        }

        void set(int score, String text) {
            int color = pickColor(score, invertColor);
            valueLabel.setText(text);
            valueLabel.setTextColor(color);
            bar.setProgress(score, color);
        }

        private static int pickColor(int score, boolean invertColor) {
            // Normal (higher = better): green/mint -> yellow -> orange
            // Inverted (higher = heavier): green/mint -> yellow -> orange -> red
            if (!invertColor) {
                if (score >= 70) return 0xff6ce5b1; // mint green
                if (score >= 45) return 0xff67c8ff; // sky blue
                if (score >= 28) return 0xfff5c26b; // amber
                return 0xffff8a7a; // soft red
            } else {
                if (score <= 35) return 0xff6ce5b1; // light (green)
                if (score <= 60) return 0xfff5c26b; // moderate (amber)
                if (score <= 80) return 0xffffa060; // high (orange)
                return 0xffff6b6b; // heavy (red)
            }
        }
    }

    private static final class GaugeBar extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int progress = 50;

        GaugeBar(Context context) {
            super(context);
            trackPaint.setColor(0xff293846);
            fillPaint.setColor(0xff6ce5b1);
        }

        void setProgress(int score, int color) {
            progress = Math.max(0, Math.min(100, score));
            fillPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = h / 2f;
            rect.set(0f, 0f, w, h);
            canvas.drawRoundRect(rect, r, r, trackPaint);
            float fw = Math.max(h, w * (progress / 100f));
            rect.set(0f, 0f, Math.min(w, fw), h);
            canvas.drawRoundRect(rect, r, r, fillPaint);
        }
    }
}
