package dev.voxelc.debug.core.capture;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.Locale;

/**
 * Renders LLM-friendly visual diff artifacts for {@link VisualDiffOracle}:
 *
 * <ul>
 *   <li>Signed red/green luminance diff images matching {@code resolve.slang}'s {@code F11} Diff
 *       View (red = VoxelC brighter, green = VoxelC darker, magenta = depth inversion or non-finite
 *       depth) over a 28% grayscale reference silhouette;
 *   <li>Triplet {@code REF | CAND | SIGNED DIFF} 8x nearest-neighbor zoomed anomaly strips;
 *   <li>Anti-downsampling {@code <= 1280px} wide {@code diff_llm_overview.png} with top-left
 *       coordinate rulers and numbered anomaly cluster boxes.
 * </ul>
 */
public final class SignedDiffRenderer {

    private static final int LLM_OVERVIEW_MAX_EDGE = 1280;
    private static final int DIFF_NOISE_FLOOR = 3;

    private SignedDiffRenderer() {}

    /**
     * Builds a signed luminance/color diff visualization matching {@code resolve.slang}: red =
     * VoxelC brighter, green = VoxelC darker, magenta = depth inversion, over 28% luma silhouette.
     */
    public static BufferedImage buildSignedDiffImage(
            VisualDiffOracle.DiffInput input, VisualDiffOracle.DiffReport report) {
        int w = report.width();
        int h = report.height();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        float[] cd = report.depthDiffAvailable() ? input.candidateDepthOrNull() : null;
        float[] rd = report.depthDiffAvailable() ? input.referenceDepthOrNull() : null;

        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int c = input.candidateColor().getRGB(x, y);
                int r = input.referenceColor().getRGB(x, y);
                int cr = (c >>> 16) & 0xFF;
                int cg = (c >>> 8) & 0xFF;
                int cb = c & 0xFF;
                int rr = (r >>> 16) & 0xFF;
                int rg = (r >>> 8) & 0xFF;
                int rb = r & 0xFF;

                int bg =
                        Math.clamp(
                                (int) Math.round((0.299 * rr + 0.587 * rg + 0.114 * rb) * 0.28),
                                0,
                                255);
                if (cd != null
                        && rd != null
                        && (!Float.isFinite(cd[row + x])
                                || VisualDiffOracle.isDepthInversion(
                                        VisualDiffOracle.sanitizeDepth(cd[row + x]),
                                        VisualDiffOracle.sanitizeDepth(rd[row + x]),
                                        input.depthDeltaThreshold()))) {
                    img.setRGB(x, y, 0xFFFF20D0);
                    continue;
                }

                int dr = cr - rr;
                int dg = cg - rg;
                int db = cb - rb;
                int maxErr = Math.max(Math.abs(dr), Math.max(Math.abs(dg), Math.abs(db)));
                if (maxErr <= DIFF_NOISE_FLOOR) {
                    img.setRGB(x, y, 0xFF000000 | (bg << 16) | (bg << 8) | bg);
                    continue;
                }

                double signedLuma = (dr + dg + db) / 3.0;
                double intensity = Math.clamp((maxErr - DIFF_NOISE_FLOOR) / 25.5, 0.0, 1.0);
                double blend = 0.55 + 0.45 * intensity;
                double tr;
                double tg;
                double tb;
                if (signedLuma >= 0.0) {
                    // Red/crimson = VoxelC brighter than reference
                    tr = lerp(217.0, 255.0, intensity);
                    tg = lerp(13.0, 38.0, intensity);
                    tb = lerp(13.0, 89.0, intensity);
                } else {
                    // Green/emerald = VoxelC darker than reference
                    tr = lerp(13.0, 51.0, intensity);
                    tg = lerp(191.0, 255.0, intensity);
                    tb = lerp(38.0, 89.0, intensity);
                }
                int or = Math.clamp((int) Math.round(lerp(bg, tr, blend)), 0, 255);
                int og = Math.clamp((int) Math.round(lerp(bg, tg, blend)), 0, 255);
                int ob = Math.clamp((int) Math.round(lerp(bg, tb, blend)), 0, 255);
                img.setRGB(x, y, 0xFF000000 | (or << 16) | (og << 8) | ob);
            }
        }
        return img;
    }

    /**
     * Builds the full-resolution 2x2 composite for human inspection (using signed red/green diff).
     */
    public static BufferedImage buildComposite2x2(
            VisualDiffOracle.DiffInput input,
            VisualDiffOracle.DiffReport report,
            BufferedImage signedDiff) {
        int w = report.width();
        int h = report.height();
        BufferedImage out = new BufferedImage(w * 2, h * 2, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.drawImage(input.referenceColor(), 0, 0, null);
            g.drawImage(input.candidateColor(), w, 0, null);
            g.drawImage(signedDiff, 0, h, null);
            g.drawImage(buildDepthDiffPanel(input, report), w, h, null);

            drawClusterBoxes(g, 0, h, 1.0, 1.0, report);

            drawBanner(g, 0, 0, w, "REF: " + input.referenceLabel());
            drawBanner(g, w, 0, w, "CAND: " + input.candidateLabel());
            drawBanner(
                    g,
                    0,
                    h,
                    w,
                    String.format(
                            Locale.ROOT,
                            "SIGNED DIFF (RED=+bright GRN=-dark MAE=%.2f PSNR=%.1fdB dLuma=%+.2f)",
                            report.mae(),
                            Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.9,
                            report.meanSignedLumaDelta()));
            drawBanner(
                    g,
                    w,
                    h,
                    w,
                    report.depthDiffAvailable()
                            ? String.format(
                                    Locale.ROOT,
                                    "DEPTH DIFF (inv=%d)",
                                    report.depthInversionPixels())
                            : "DEPTH DIFF UNAVAILABLE");
        } finally {
            g.dispose();
        }
        return out;
    }

    /**
     * Builds an anti-downsampling {@code <= 1280px} wide 2x2 overview with top-left coordinate
     * rulers around the signed diff panel and numbered {@code #1/#2/#3} anomaly markers for LLM
     * consumption.
     */
    public static BufferedImage buildLlmOverview(
            VisualDiffOracle.DiffInput input,
            VisualDiffOracle.DiffReport report,
            BufferedImage signedDiff) {
        int panelW = Math.min(600, Math.max(1, report.width()));
        int panelH =
                Math.max(
                        1,
                        (int)
                                Math.round(
                                        report.height()
                                                * (panelW / (double) Math.max(1, report.width()))));
        int rulerLeft = 36;
        int rulerTop = 18;
        int pad = 6;
        int bannerH = 18;

        int cellW = panelW + rulerLeft;
        int cellH = panelH + rulerTop + bannerH;
        int totalW = cellW * 2 + pad * 3;
        int totalH = cellH * 2 + pad * 3;

        BufferedImage out = new BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setColor(new Color(ImageRoiAndGridComposer.SHEET_BG_ARGB, true));
            g.fillRect(0, 0, totalW, totalH);
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

            drawOverviewCell(
                    g,
                    pad,
                    pad,
                    panelW,
                    panelH,
                    rulerLeft,
                    rulerTop,
                    bannerH,
                    "REF: " + input.referenceLabel(),
                    input.referenceColor(),
                    report.width(),
                    report.height());
            drawOverviewCell(
                    g,
                    pad * 2 + cellW,
                    pad,
                    panelW,
                    panelH,
                    rulerLeft,
                    rulerTop,
                    bannerH,
                    "CAND: " + input.candidateLabel(),
                    input.candidateColor(),
                    report.width(),
                    report.height());
            drawOverviewCell(
                    g,
                    pad,
                    pad * 2 + cellH,
                    panelW,
                    panelH,
                    rulerLeft,
                    rulerTop,
                    bannerH,
                    String.format(
                            Locale.ROOT,
                            "SIGNED DIFF (RED=+ GRN=- PSNR=%.1fdB MAE=%.2f)",
                            Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.9,
                            report.mae()),
                    signedDiff,
                    report.width(),
                    report.height());

            double sx = panelW / (double) Math.max(1, report.width());
            double sy = panelH / (double) Math.max(1, report.height());
            drawClusterBoxes(
                    g, pad + rulerLeft, pad * 2 + cellH + bannerH + rulerTop, sx, sy, report);

            BufferedImage brPanel =
                    report.depthDiffAvailable()
                            ? buildDepthDiffPanel(input, report)
                            : buildAbsDiff4xPanel(input);
            String brTitle =
                    report.depthDiffAvailable()
                            ? String.format(
                                    Locale.ROOT,
                                    "DEPTH DIFF (inv=%d)",
                                    report.depthInversionPixels())
                            : "ABS RGB DIFF 4x (depth unavailable)";
            drawOverviewCell(
                    g,
                    pad * 2 + cellW,
                    pad * 2 + cellH,
                    panelW,
                    panelH,
                    rulerLeft,
                    rulerTop,
                    bannerH,
                    brTitle,
                    brPanel,
                    report.width(),
                    report.height());
        } finally {
            g.dispose();
        }
        return ImageRoiAndGridComposer.downscaleMaxEdge(out, LLM_OVERVIEW_MAX_EDGE);
    }

    /**
     * Builds a side-by-side {@code REF | CAND | SIGNED DIFF} 8x nearest-neighbor zoomed triplet
     * strip ({@code 792x284}) centered on {@code cluster} with pixel grid, red centroid crosshair,
     * and exact screen-space origin coordinates.
     */
    public static BufferedImage buildTripletCrop(
            VisualDiffOracle.DiffInput input,
            BufferedImage signedDiff,
            VisualDiffOracle.AnomalyCluster cluster) {
        int win = VisualDiffOracle.ZOOM_WINDOW_PIXELS;
        int zoom = VisualDiffOracle.ZOOM_FACTOR;
        int tileSize = VisualDiffOracle.ZOOM_CROP_SIZE;
        int w = input.candidateColor().getWidth();
        int h = input.candidateColor().getHeight();
        int half = win / 2;
        int startX = Math.clamp(cluster.centroidX() - half, 0, Math.max(0, w - win));
        int startY = Math.clamp(cluster.centroidY() - half, 0, Math.max(0, h - win));

        int pad = 6;
        int headerH = 22;
        int subBannerH = 16;
        int totalW = tileSize * 3 + pad * 4;
        int totalH = headerH + subBannerH + tileSize + pad * 2;

        BufferedImage strip = new BufferedImage(totalW, totalH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = strip.createGraphics();
        try {
            g.setColor(new Color(ImageRoiAndGridComposer.SHEET_BG_ARGB, true));
            g.fillRect(0, 0, totalW, totalH);

            String title =
                    String.format(
                            Locale.ROOT,
                            "#%d %s @ (%d,%d) [%dpx] ROI=[%d..%d, %d..%d] dLuma=%+.1f (dRGB=%+.0f,%+.0f,%+.0f)",
                            cluster.rank(),
                            cluster.kind().name(),
                            cluster.centroidX(),
                            cluster.centroidY(),
                            cluster.pixelCount(),
                            startX,
                            startX + win - 1,
                            startY,
                            startY + win - 1,
                            cluster.meanSignedLumaDelta(),
                            cluster.meanSignedR(),
                            cluster.meanSignedG(),
                            cluster.meanSignedB());
            drawBanner(g, 0, 0, totalW, title);

            int yTop = headerH + pad;
            drawZoomTile(
                    g,
                    pad,
                    yTop,
                    subBannerH,
                    tileSize,
                    startX,
                    startY,
                    win,
                    zoom,
                    "REF: " + input.referenceLabel(),
                    input.referenceColor(),
                    cluster);
            drawZoomTile(
                    g,
                    pad * 2 + tileSize,
                    yTop,
                    subBannerH,
                    tileSize,
                    startX,
                    startY,
                    win,
                    zoom,
                    "CAND: " + input.candidateLabel(),
                    input.candidateColor(),
                    cluster);
            drawZoomTile(
                    g,
                    pad * 3 + tileSize * 2,
                    yTop,
                    subBannerH,
                    tileSize,
                    startX,
                    startY,
                    win,
                    zoom,
                    "SIGNED DIFF (RED=+ GRN=-)",
                    signedDiff,
                    cluster);
        } finally {
            g.dispose();
        }
        return strip;
    }

    private static void drawZoomTile(
            Graphics2D g,
            int ox,
            int oy,
            int subBannerH,
            int tileSize,
            int startX,
            int startY,
            int win,
            int zoom,
            String label,
            BufferedImage src,
            VisualDiffOracle.AnomalyCluster cluster) {
        drawBanner(g, ox, oy, tileSize, label);
        int imgY = oy + subBannerH;
        int w = src.getWidth();
        int h = src.getHeight();
        for (int py = 0; py < win; py++) {
            int sy = startY + py;
            for (int px = 0; px < win; px++) {
                int sx = startX + px;
                int argb =
                        (sx >= 0 && sx < w && sy >= 0 && sy < h) ? src.getRGB(sx, sy) : 0xFF101014;
                g.setColor(new Color(argb, true));
                g.fillRect(ox + px * zoom, imgY + py * zoom, zoom, zoom);
            }
        }
        g.setColor(new Color(255, 255, 255, 28));
        for (int i = 0; i <= win; i++) {
            int p = i * zoom;
            g.drawLine(ox + p, imgY, ox + p, imgY + tileSize);
            g.drawLine(ox, imgY + p, ox + tileSize, imgY + p);
        }
        int relX = Math.clamp(cluster.centroidX() - startX, 0, win - 1);
        int relY = Math.clamp(cluster.centroidY() - startY, 0, win - 1);
        int cx = ox + relX * zoom + zoom / 2;
        int cy = imgY + relY * zoom + zoom / 2;
        g.setColor(new Color(255, 48, 48, 225));
        g.drawLine(cx - 12, cy, cx + 12, cy);
        g.drawLine(cx, cy - 12, cx, cy + 12);
        g.drawRect(ox + relX * zoom, imgY + relY * zoom, zoom, zoom);
    }

    private static void drawOverviewCell(
            Graphics2D g,
            int x,
            int y,
            int panelW,
            int panelH,
            int rulerLeft,
            int rulerTop,
            int bannerH,
            String title,
            BufferedImage src,
            int origW,
            int origH) {
        drawBanner(g, x, y, panelW + rulerLeft, title);
        int rx = x;
        int ry = y + bannerH;
        g.setColor(new Color(ImageRoiAndGridComposer.RULER_BG_ARGB, true));
        g.fillRect(rx, ry, panelW + rulerLeft, panelH + rulerTop);
        g.drawImage(src, rx + rulerLeft, ry + rulerTop, panelW, panelH, null);
        int step = Math.max(origW, origH) >= 800 ? 200 : 100;
        ImageRoiAndGridComposer.drawRulerStrips(
                g, rx + rulerLeft, ry + rulerTop, panelW, panelH, 0, 0, origW, origH, step);
    }

    private static void drawClusterBoxes(
            Graphics2D g,
            int ox,
            int oy,
            double sx,
            double sy,
            VisualDiffOracle.DiffReport report) {
        g.setStroke(new BasicStroke(1.5f));
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
        for (VisualDiffOracle.AnomalyCluster c : report.topClusters()) {
            int bx = ox + (int) Math.floor(Math.max(0, c.minX() - 2) * sx);
            int by = oy + (int) Math.floor(Math.max(0, c.minY() - 2) * sy);
            int bw = Math.max(8, (int) Math.ceil((c.maxX() - c.minX() + 5) * sx));
            int bh = Math.max(8, (int) Math.ceil((c.maxY() - c.minY() + 5) * sy));
            g.setColor(new Color(0, 240, 255));
            g.drawRect(bx, by, bw, bh);
            String tag = "#" + c.rank();
            g.setColor(new Color(0, 0, 0, 190));
            g.fillRect(bx, Math.max(oy, by - 13), 18, 13);
            g.setColor(new Color(0, 255, 255));
            g.drawString(tag, bx + 2, Math.max(oy + 10, by - 2));
        }
    }

    private static BufferedImage buildAbsDiff4xPanel(VisualDiffOracle.DiffInput input) {
        int w = input.candidateColor().getWidth();
        int h = input.candidateColor().getHeight();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = input.candidateColor().getRGB(x, y);
                int r = input.referenceColor().getRGB(x, y);
                int dr = Math.min(255, Math.abs(((c >>> 16) & 0xFF) - ((r >>> 16) & 0xFF)) * 4);
                int dg = Math.min(255, Math.abs(((c >>> 8) & 0xFF) - ((r >>> 8) & 0xFF)) * 4);
                int db = Math.min(255, Math.abs((c & 0xFF) - (r & 0xFF)) * 4);
                img.setRGB(x, y, 0xFF000000 | (dr << 16) | (dg << 8) | db);
            }
        }
        return img;
    }

    private static BufferedImage buildDepthDiffPanel(
            VisualDiffOracle.DiffInput input, VisualDiffOracle.DiffReport report) {
        int w = report.width();
        int h = report.height();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        if (!report.depthDiffAvailable()) {
            Graphics2D g = img.createGraphics();
            try {
                g.setColor(new Color(28, 28, 36));
                g.fillRect(0, 0, w, h);
                g.setColor(new Color(220, 180, 90));
                g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
                g.drawString("depthDiffAvailable=false", 8, Math.max(24, h / 2));
            } finally {
                g.dispose();
            }
            return img;
        }
        float[] cd = input.candidateDepthOrNull();
        float[] rd = input.referenceDepthOrNull();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                float cVal = VisualDiffOracle.sanitizeDepth(cd[idx]);
                float rVal = VisualDiffOracle.sanitizeDepth(rd[idx]);
                float diff = Math.abs(cVal - rVal);
                int intensity =
                        Math.clamp(Math.round(Math.min(1.0f, diff * 10.0f) * 255.0f), 0, 255);
                boolean inv =
                        VisualDiffOracle.isDepthInversion(cVal, rVal, input.depthDeltaThreshold());
                int argb =
                        inv
                                ? (0xFF000000 | (intensity << 16) | intensity)
                                : (0xFF000000 | (intensity << 16) | ((intensity / 2) << 8));
                img.setRGB(x, y, argb);
            }
        }
        return img;
    }

    private static void drawBanner(Graphics2D g, int x, int y, int width, String text) {
        int bh = 18;
        g.setColor(new Color(0, 0, 0, 190));
        g.fillRect(x, y, width, bh);
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
        g.drawString(text, x + 5, y + 13);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }
}
