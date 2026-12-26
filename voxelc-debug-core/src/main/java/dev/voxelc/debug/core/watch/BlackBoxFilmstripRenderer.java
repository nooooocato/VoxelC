package dev.voxelc.debug.core.watch;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import javax.imageio.ImageIO;

/**
 * Renders a triggered {@link BlackBoxFlightRecorder} dump into a single scannable 4-column {@code
 * filmstrip.png} contact sheet with per-tile LOD/trigger HUD labels, full-resolution {@code
 * trigger_frame.png}, and structured {@code timeline.json}.
 */
public final class BlackBoxFilmstripRenderer {

    public static final int TILE_W = 320;
    public static final int TILE_H = 180;
    public static final int HEADER_H = 34;
    public static final int COLS = 4;
    public static final int PAD = 6;

    private BlackBoxFilmstripRenderer() {}

    /** Captured frame ready for off-thread filmstrip/JSON export. */
    public record ExportFrame(
            int sequenceIndex,
            boolean isTriggerFrame,
            int width,
            int height,
            int[] argbPixels,
            BlackBoxFrameMeta meta,
            BlackBoxTriggerEvaluator.VisualStats visual) {}

    /** Written artifact paths returned in watch dump status. */
    public record ExportArtifacts(
            Path outputDir,
            Path filmstripPng,
            Path triggerFramePng,
            Path timelineJson,
            String triggerReason,
            int frameCount) {}

    /**
     * Writes {@code filmstrip.png}, {@code trigger_frame.png}, and {@code timeline.json} into
     * {@code outDir}.
     */
    public static ExportArtifacts writeDump(
            Path outDir, String label, String triggerReason, List<ExportFrame> frames)
            throws IOException {
        Files.createDirectories(outDir);
        Path filmstripPath = outDir.resolve("filmstrip.png");
        Path triggerPath = outDir.resolve("trigger_frame.png");
        Path timelinePath = outDir.resolve("timeline.json");

        BufferedImage sheet = composeFilmstrip(label, triggerReason, frames);
        ImageIO.write(sheet, "png", filmstripPath.toFile());

        ExportFrame trig = selectTriggerFrame(frames);
        if (trig != null) {
            BufferedImage full = toBufferedImage(trig.width(), trig.height(), trig.argbPixels());
            ImageIO.write(full, "png", triggerPath.toFile());
        }

        String json = buildTimelineJson(label, triggerReason, filmstripPath, triggerPath, frames);
        Files.writeString(timelinePath, json, StandardCharsets.UTF_8);
        return new ExportArtifacts(
                outDir, filmstripPath, triggerPath, timelinePath, triggerReason, frames.size());
    }

    private static ExportFrame selectTriggerFrame(List<ExportFrame> frames) {
        for (ExportFrame f : frames) {
            if (f.isTriggerFrame()) {
                return f;
            }
        }
        return frames.isEmpty() ? null : frames.getLast();
    }

    private static BufferedImage composeFilmstrip(
            String label, String triggerReason, List<ExportFrame> frames) {
        int n = Math.max(1, frames.size());
        int cols = Math.min(COLS, n);
        int rows = (n + cols - 1) / cols;
        int bannerH = 26;
        int cellW = TILE_W + PAD;
        int cellH = TILE_H + HEADER_H + PAD;
        int imgW = cols * cellW + PAD;
        int imgH = bannerH + rows * cellH + PAD;

        BufferedImage sheet = new BufferedImage(imgW, imgH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = sheet.createGraphics();
        try {
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(
                    RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(new Color(18, 20, 26));
            g.fillRect(0, 0, imgW, imgH);

            g.setColor(new Color(235, 240, 250));
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 12));
            String title =
                    String.format(
                            Locale.ROOT,
                            "VoxelC BlackBox [%s] | trigger: %s | frames=%d",
                            label,
                            triggerReason,
                            frames.size());
            g.drawString(title, PAD + 2, 17);

            Font tileFont = new Font(Font.MONOSPACED, Font.PLAIN, 10);
            g.setFont(tileFont);
            for (int i = 0; i < frames.size(); i++) {
                ExportFrame ef = frames.get(i);
                int col = i % cols;
                int row = i / cols;
                int x = PAD + col * cellW;
                int y = bannerH + PAD + row * cellH;

                g.setColor(ef.isTriggerFrame() ? new Color(160, 28, 28) : new Color(34, 38, 48));
                g.fillRect(x, y, TILE_W, HEADER_H);

                BlackBoxFrameMeta m = ef.meta();
                BlackBoxTriggerEvaluator.VisualStats v = ef.visual();
                String line1 =
                        String.format(
                                Locale.ROOT,
                                "#%02d f=%d +%dms%s | dw=%d rev=%d",
                                i,
                                m.frameIndex(),
                                m.elapsedMs(),
                                ef.isTriggerFrame() ? " [TRIG]" : "",
                                m.vclodDiskWrites(),
                                m.dataRevision());
                String line2 =
                        String.format(
                                Locale.ROOT,
                                "L0:%d L1:%d/%d L2:%d L3:%d L4:%d | sky:%.0f%% dk:%.1f%%",
                                m.l0Approx(),
                                m.l1_2m(),
                                m.l1_1m(),
                                m.l2(),
                                m.l3(),
                                m.l4(),
                                v.skyFrac() * 100.0,
                                v.darkTerrainFrac() * 100.0);
                g.setColor(Color.WHITE);
                g.drawString(line1, x + 4, y + 13);
                g.setColor(new Color(195, 225, 255));
                g.drawString(line2, x + 4, y + 27);

                BufferedImage raw = toBufferedImage(ef.width(), ef.height(), ef.argbPixels());
                g.drawImage(raw, x, y + HEADER_H, TILE_W, TILE_H, null);

                if (ef.isTriggerFrame()) {
                    g.setColor(new Color(255, 70, 70));
                    g.drawRect(x, y, TILE_W - 1, TILE_H + HEADER_H - 1);
                    g.drawRect(x + 1, y + 1, TILE_W - 3, TILE_H + HEADER_H - 3);
                }
            }
        } finally {
            g.dispose();
        }
        return sheet;
    }

    private static BufferedImage toBufferedImage(int w, int h, int[] argb) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        int[] dst = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        System.arraycopy(argb, 0, dst, 0, Math.min(argb.length, dst.length));
        return img;
    }

    private static String buildTimelineJson(
            String label,
            String triggerReason,
            Path filmstrip,
            Path triggerFrame,
            List<ExportFrame> frames) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");
        sb.append("  \"ok\": true,\n");
        sb.append("  \"label\": ").append(quote(label)).append(",\n");
        sb.append("  \"triggerReason\": ").append(quote(triggerReason)).append(",\n");
        sb.append("  \"frameCount\": ").append(frames.size()).append(",\n");
        sb.append("  \"filmstripPng\": ").append(quote(filmstrip.toString())).append(",\n");
        sb.append("  \"triggerFramePng\": ").append(quote(triggerFrame.toString())).append(",\n");
        sb.append("  \"frames\": [\n");
        for (int i = 0; i < frames.size(); i++) {
            ExportFrame ef = frames.get(i);
            BlackBoxFrameMeta m = ef.meta();
            BlackBoxTriggerEvaluator.VisualStats v = ef.visual();
            sb.append("    {");
            sb.append("\"seq\":").append(i);
            sb.append(",\"trigger\":").append(ef.isTriggerFrame());
            sb.append(",\"frameIndex\":").append(m.frameIndex());
            sb.append(",\"elapsedMs\":").append(m.elapsedMs());
            sb.append(",\"worldEpoch\":").append(m.worldEpoch());
            sb.append(
                    String.format(
                            Locale.ROOT,
                            ",\"cam\":[%.2f,%.2f,%.2f],\"yaw\":%.1f,\"pitch\":%.1f",
                            m.camX(),
                            m.camY(),
                            m.camZ(),
                            m.yawDeg(),
                            m.pitchDeg()));
            sb.append(",\"residentSections\":").append(m.residentSections());
            sb.append(",\"l0Approx\":").append(m.l0Approx());
            sb.append(",\"l1_2m\":").append(m.l1_2m());
            sb.append(",\"l1_1m\":").append(m.l1_1m());
            sb.append(",\"l2\":").append(m.l2());
            sb.append(",\"l3\":").append(m.l3());
            sb.append(",\"l4\":").append(m.l4());
            sb.append(",\"dormant\":").append(m.dormantNodes());
            sb.append(",\"quarantine\":").append(m.quarantineNodes());
            sb.append(",\"cutSet\":{\"up\":")
                    .append(m.cutSetUploads())
                    .append(",\"hide\":")
                    .append(m.cutSetHides())
                    .append(",\"unhide\":")
                    .append(m.cutSetUnhides())
                    .append(",\"retire\":")
                    .append(m.cutSetRetires())
                    .append('}');
            sb.append(",\"vclodDiskWrites\":").append(m.vclodDiskWrites());
            sb.append(",\"vclodDirtyRegions\":").append(m.vclodDirtyRegions());
            sb.append(",\"asyncLoadsPending\":").append(m.asyncLoadsPending());
            sb.append(",\"dataRevision\":").append(m.dataRevision());
            sb.append(",\"l0LiveCols\":").append(m.l0LiveCols());
            sb.append(",\"uploadFailedCount\":").append(m.uploadFailedCount());
            sb.append(",\"arenaPaused\":").append(m.arenaPaused());
            sb.append(
                    String.format(
                            Locale.ROOT,
                            ",\"skyFrac\":%.4f,\"darkTerrainFrac\":%.4f,\"meanLuma\":%.4f",
                            v.skyFrac(),
                            v.darkTerrainFrac(),
                            v.meanLuma()));
            sb.append('}');
            if (i + 1 < frames.size()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  ]\n}\n");
        return sb.toString();
    }

    private static String quote(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
