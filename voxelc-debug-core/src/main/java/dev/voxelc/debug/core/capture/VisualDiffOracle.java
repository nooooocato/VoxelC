package dev.voxelc.debug.core.capture;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import javax.imageio.ImageIO;

/**
 * Dual-oracle (Vanilla / Golden) visual and depth comparison engine operating strictly in
 * top-left {@code (0, 0)} screen-space coordinates. Computes PSNR/MAE, clusters color and depth
 * anomalies (including 1-pixel seams and depth inversions), and exports {@code 2x2} composite
 * PNGs plus {@code 256x256} {@code 8x} nearest-neighbor zoomed anomaly crops for Top-2 clusters.
 */
public final class VisualDiffOracle {

    /** Side length in pixels of each {@code 8x} zoomed anomaly crop ({@code 32 * 8 = 256}). */
    public static final int ZOOM_CROP_SIZE = 256;
    /** Integer nearest-neighbor magnification factor for anomaly crops. */
    public static final int ZOOM_FACTOR = 8;
    /** Source patch side length ({@code 32x32}) magnified into {@link #ZOOM_CROP_SIZE}. */
    public static final int ZOOM_WINDOW_PIXELS = ZOOM_CROP_SIZE / ZOOM_FACTOR;
    /** Default maximum number of zoomed crops written per comparison. */
    public static final int DEFAULT_MAX_CROPS = 2;

    /** Classification of an anomaly cluster. */
    public enum ClusterKind {
        COLOR_ONLY,
        DEPTH_ONLY,
        COLOR_AND_DEPTH,
        SEAM_1PX
    }

    /** Inputs for one visual/depth diff run (top-left {@code (0, 0)} coordinates). */
    public record DiffInput(
            BufferedImage candidateColor,
            BufferedImage referenceColor,
            float[] candidateDepthOrNull,
            float[] referenceDepthOrNull,
            String candidateLabel,
            String referenceLabel,
            int colorDeltaThreshold,
            float depthDeltaThreshold,
            int topKClusters,
            String depthFallbackReason
    ) {
        public DiffInput {
            Objects.requireNonNull(candidateColor, "candidateColor");
            Objects.requireNonNull(referenceColor, "referenceColor");
            if (candidateColor.getWidth() != referenceColor.getWidth()
                    || candidateColor.getHeight() != referenceColor.getHeight()) {
                throw new IllegalArgumentException(
                        "Image dimension mismatch: candidate=" + candidateColor.getWidth() + "x"
                                + candidateColor.getHeight() + " vs reference="
                                + referenceColor.getWidth() + "x" + referenceColor.getHeight());
            }
            candidateLabel = (candidateLabel == null || candidateLabel.isBlank()) ? "VoxelC" : candidateLabel;
            referenceLabel = (referenceLabel == null || referenceLabel.isBlank()) ? "Reference" : referenceLabel;
            colorDeltaThreshold = Math.max(1, colorDeltaThreshold);
            depthDeltaThreshold = depthDeltaThreshold > 0.0f ? depthDeltaThreshold : 0.002f;
            topKClusters = Math.max(1, topKClusters);
        }
    }

    /** Single connected anomaly cluster in top-left {@code (0, 0)} screen-space coordinates. */
    public record AnomalyCluster(
            int rank,
            int pixelCount,
            int centroidX,
            int centroidY,
            int minX,
            int minY,
            int maxX,
            int maxY,
            int maxColorDelta,
            double meanColorDelta,
            float maxDepthDelta,
            ClusterKind kind
    ) {
    }

    /** Structured diff statistics and Top-K anomaly clusters. */
    public record DiffReport(
            int width,
            int height,
            double psnrDb,
            double mae,
            int mismatchedColorPixels,
            double mismatchedColorRatio,
            boolean depthDiffAvailable,
            String depthFallbackReason,
            double depthMae,
            float depthMaxAbsDiff,
            int mismatchedDepthPixels,
            int depthInversionPixels,
            List<AnomalyCluster> topClusters
    ) {
    }

    /** Paths to written diff artifacts. */
    public record DiffArtifactFiles(
            Path composite2x2Path,
            List<Path> zoomedCropPaths,
            Path reportJsonPath
    ) {
    }

    private VisualDiffOracle() {
    }

    /** Computes full PSNR, MAE, depth diff (when available), and Top-K anomaly clusters. */
    public static DiffReport compare(DiffInput input) {
        Objects.requireNonNull(input, "input");
        int w = input.candidateColor().getWidth();
        int h = input.candidateColor().getHeight();
        int totalPixels = w * h;

        boolean depthAvailable = input.candidateDepthOrNull() != null
                && input.referenceDepthOrNull() != null
                && input.candidateDepthOrNull().length >= totalPixels
                && input.referenceDepthOrNull().length >= totalPixels;
        String fallbackReason = depthAvailable
                ? ""
                : (input.depthFallbackReason() != null && !input.depthFallbackReason().isBlank()
                        ? input.depthFallbackReason()
                        : "Depth buffer unavailable for reference or candidate");

        byte[] anomalyMask = new byte[totalPixels]; // bit0=color, bit1=depth
        int[] pixelColorDelta = new int[totalPixels];
        float[] pixelDepthDelta = depthAvailable ? new float[totalPixels] : null;

        double sumAbsRgb = 0.0;
        double sumSqRgb = 0.0;
        int mismatchedColor = 0;

        double sumAbsDepth = 0.0;
        float maxDepthDiff = 0.0f;
        int mismatchedDepth = 0;
        int depthInversions = 0;

        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int idx = row + x;
                int cRgb = input.candidateColor().getRGB(x, y);
                int rRgb = input.referenceColor().getRGB(x, y);
                int dr = Math.abs(((cRgb >>> 16) & 0xFF) - ((rRgb >>> 16) & 0xFF));
                int dg = Math.abs(((cRgb >>> 8) & 0xFF) - ((rRgb >>> 8) & 0xFF));
                int db = Math.abs((cRgb & 0xFF) - (rRgb & 0xFF));
                sumAbsRgb += dr + dg + db;
                sumSqRgb += (double) dr * dr + (double) dg * dg + (double) db * db;
                int maxCh = Math.max(dr, Math.max(dg, db));
                pixelColorDelta[idx] = maxCh;
                if (maxCh >= input.colorDeltaThreshold()) {
                    anomalyMask[idx] |= 1;
                    mismatchedColor++;
                }

                if (depthAvailable) {
                    float cd = sanitizeDepth(input.candidateDepthOrNull()[idx]);
                    float rd = sanitizeDepth(input.referenceDepthOrNull()[idx]);
                    float dd = Math.abs(cd - rd);
                    pixelDepthDelta[idx] = dd;
                    sumAbsDepth += dd;
                    if (dd > maxDepthDiff) {
                        maxDepthDiff = dd;
                    }
                    if (dd >= input.depthDeltaThreshold()) {
                        anomalyMask[idx] |= 2;
                        mismatchedDepth++;
                        if (isDepthInversion(cd, rd, input.depthDeltaThreshold())) {
                            depthInversions++;
                        }
                    }
                }
            }
        }

        double mae = totalPixels > 0 ? sumAbsRgb / (totalPixels * 3.0) : 0.0;
        double mse = totalPixels > 0 ? sumSqRgb / (totalPixels * 3.0) : 0.0;
        double psnr = mse <= 0.0 ? Double.POSITIVE_INFINITY : 10.0 * Math.log10((255.0 * 255.0) / mse);
        double depthMae = (depthAvailable && totalPixels > 0) ? (sumAbsDepth / totalPixels) : 0.0;
        double mismatchRatio = totalPixels > 0 ? (double) mismatchedColor / totalPixels : 0.0;

        List<AnomalyCluster> clusters = extractTopClusters(
                w, h, anomalyMask, pixelColorDelta, pixelDepthDelta, input.topKClusters());

        return new DiffReport(
                w, h, psnr, mae, mismatchedColor, mismatchRatio,
                depthAvailable, fallbackReason, depthMae, maxDepthDiff,
                mismatchedDepth, depthInversions, clusters);
    }

    /** Writes {@code diff_2x2.png}, Top-2 {@code 256x256} {@code 8x} zoomed anomaly crops, and {@code diff_report.json}. */
    public static DiffArtifactFiles writeArtifacts(
            DiffInput input, DiffReport report, Path outputDir) throws IOException {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(outputDir, "outputDir");
        Files.createDirectories(outputDir);

        BufferedImage composite = buildComposite2x2(input, report);
        Path compositePath = outputDir.resolve("diff_2x2.png");
        ImageIO.write(composite, "png", compositePath.toFile());

        List<Path> cropPaths = new ArrayList<>();
        int cropCount = Math.min(DEFAULT_MAX_CROPS, report.topClusters().size());
        for (int i = 0; i < cropCount; i++) {
            AnomalyCluster cluster = report.topClusters().get(i);
            BufferedImage crop = buildZoomedCrop256(input.candidateColor(), cluster);
            Path cropPath = outputDir.resolve("crop_cluster_" + (i + 1) + ".png");
            ImageIO.write(crop, "png", cropPath.toFile());
            cropPaths.add(cropPath);
        }

        Path reportPath = outputDir.resolve("diff_report.json");
        Files.writeString(reportPath, formatReportJson(report, compositePath, cropPaths), StandardCharsets.UTF_8);
        return new DiffArtifactFiles(compositePath, List.copyOf(cropPaths), reportPath);
    }

    /** Formats {@link DiffReport} as structured JSON. */
    public static String formatReportJson(DiffReport report, Path compositePath, List<Path> cropPaths) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"viewport\": {\"width\": ").append(report.width())
                .append(", \"height\": ").append(report.height()).append("},\n");
        sb.append("  \"coordinateOrigin\": \"top-left (0, 0)\",\n");
        sb.append(String.format(Locale.ROOT, "  \"psnrDb\": %.4f,\n",
                Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.99));
        sb.append(String.format(Locale.ROOT, "  \"mae\": %.6f,\n", report.mae()));
        sb.append("  \"mismatchedColorPixels\": ").append(report.mismatchedColorPixels()).append(",\n");
        sb.append(String.format(Locale.ROOT, "  \"mismatchedColorRatio\": %.6f,\n", report.mismatchedColorRatio()));
        sb.append("  \"depthDiffAvailable\": ").append(report.depthDiffAvailable()).append(",\n");
        sb.append("  \"depthFallbackReason\": ").append(jsonString(report.depthFallbackReason())).append(",\n");
        sb.append(String.format(Locale.ROOT, "  \"depthMae\": %.6f,\n", report.depthMae()));
        sb.append(String.format(Locale.ROOT, "  \"depthMaxAbsDiff\": %.6f,\n", report.depthMaxAbsDiff()));
        sb.append("  \"mismatchedDepthPixels\": ").append(report.mismatchedDepthPixels()).append(",\n");
        sb.append("  \"depthInversionPixels\": ").append(report.depthInversionPixels()).append(",\n");
        sb.append("  \"composite2x2Path\": ").append(jsonString(compositePath != null ? compositePath.toString() : "")).append(",\n");
        sb.append("  \"zoomedCropPaths\": [");
        if (cropPaths != null) {
            for (int i = 0; i < cropPaths.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(jsonString(cropPaths.get(i).toString()));
            }
        }
        sb.append("],\n");
        sb.append("  \"topClusters\": [\n");
        for (int i = 0; i < report.topClusters().size(); i++) {
            AnomalyCluster c = report.topClusters().get(i);
            if (i > 0) {
                sb.append(",\n");
            }
            sb.append("    {\"rank\": ").append(c.rank())
                    .append(", \"kind\": ").append(jsonString(c.kind().name()))
                    .append(", \"pixelCount\": ").append(c.pixelCount())
                    .append(", \"centroidX\": ").append(c.centroidX())
                    .append(", \"centroidY\": ").append(c.centroidY())
                    .append(", \"bbox\": {\"minX\": ").append(c.minX())
                    .append(", \"minY\": ").append(c.minY())
                    .append(", \"maxX\": ").append(c.maxX())
                    .append(", \"maxY\": ").append(c.maxY()).append("}")
                    .append(", \"maxColorDelta\": ").append(c.maxColorDelta())
                    .append(String.format(Locale.ROOT, ", \"meanColorDelta\": %.2f", c.meanColorDelta()))
                    .append(String.format(Locale.ROOT, ", \"maxDepthDelta\": %.6f}", c.maxDepthDelta()));
        }
        sb.append("\n  ]\n}\n");
        return sb.toString();
    }

    private static List<AnomalyCluster> extractTopClusters(
            int w, int h, byte[] anomalyMask, int[] colorDelta, float[] depthDelta, int topK) {
        boolean[] visited = new boolean[w * h];
        List<AnomalyCluster> rawClusters = new ArrayList<>();
        ArrayDeque<Integer> queue = new ArrayDeque<>();

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int start = y * w + x;
                if (anomalyMask[start] == 0 || visited[start]) {
                    continue;
                }
                visited[start] = true;
                queue.addLast(start);

                int count = 0;
                long sumX = 0L;
                long sumY = 0L;
                int minX = x;
                int maxX = x;
                int minY = y;
                int maxY = y;
                int maxC = 0;
                long sumC = 0L;
                float maxD = 0.0f;
                int maskUnion = 0;

                while (!queue.isEmpty()) {
                    int idx = queue.pollFirst();
                    int cx = idx % w;
                    int cy = idx / w;
                    count++;
                    sumX += cx;
                    sumY += cy;
                    minX = Math.min(minX, cx);
                    maxX = Math.max(maxX, cx);
                    minY = Math.min(minY, cy);
                    maxY = Math.max(maxY, cy);
                    maskUnion |= anomalyMask[idx];
                    int cd = colorDelta[idx];
                    sumC += cd;
                    if (cd > maxC) {
                        maxC = cd;
                    }
                    if (depthDelta != null && depthDelta[idx] > maxD) {
                        maxD = depthDelta[idx];
                    }
                    for (int dy = -1; dy <= 1; dy++) {
                        int ny = cy + dy;
                        if (ny < 0 || ny >= h) {
                            continue;
                        }
                        for (int dx = -1; dx <= 1; dx++) {
                            int nx = cx + dx;
                            if ((dx == 0 && dy == 0) || nx < 0 || nx >= w) {
                                continue;
                            }
                            int nIdx = ny * w + nx;
                            if (anomalyMask[nIdx] != 0 && !visited[nIdx]) {
                                visited[nIdx] = true;
                                queue.addLast(nIdx);
                            }
                        }
                    }
                }

                ClusterKind kind;
                if (count == 1 && (maskUnion & 1) != 0 && (maskUnion & 2) == 0) {
                    kind = ClusterKind.SEAM_1PX;
                } else if ((maskUnion & 3) == 3) {
                    kind = ClusterKind.COLOR_AND_DEPTH;
                } else if ((maskUnion & 2) != 0) {
                    kind = ClusterKind.DEPTH_ONLY;
                } else {
                    kind = ClusterKind.COLOR_ONLY;
                }

                rawClusters.add(new AnomalyCluster(
                        0,
                        count,
                        (int) Math.round((double) sumX / count),
                        (int) Math.round((double) sumY / count),
                        minX, minY, maxX, maxY,
                        maxC,
                        (double) sumC / count,
                        maxD,
                        kind));
            }
        }

        rawClusters.sort(Comparator.comparingDouble(VisualDiffOracle::clusterScore).reversed());
        int limit = Math.min(topK, rawClusters.size());
        List<AnomalyCluster> ranked = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            AnomalyCluster c = rawClusters.get(i);
            ranked.add(new AnomalyCluster(
                    i + 1, c.pixelCount(), c.centroidX(), c.centroidY(),
                    c.minX(), c.minY(), c.maxX(), c.maxY(),
                    c.maxColorDelta(), c.meanColorDelta(), c.maxDepthDelta(), c.kind()));
        }
        return List.copyOf(ranked);
    }

    private static double clusterScore(AnomalyCluster c) {
        double colorWeight = c.meanColorDelta() + c.maxColorDelta() * 0.5;
        double depthWeight = c.maxDepthDelta() * 255.0;
        return Math.sqrt(c.pixelCount()) * Math.max(1.0, colorWeight + depthWeight);
    }

    private static BufferedImage buildComposite2x2(DiffInput input, DiffReport report) {
        int w = report.width();
        int h = report.height();
        BufferedImage out = new BufferedImage(w * 2, h * 2, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        try {
            g.drawImage(input.referenceColor(), 0, 0, null);
            g.drawImage(input.candidateColor(), w, 0, null);
            g.drawImage(buildColorDiffHeatmap(input), 0, h, null);
            g.drawImage(buildDepthDiffPanel(input, report), w, h, null);

            // Overlay Top-K anomaly boxes on bottom-left RGB diff panel
            g.setColor(new Color(0, 255, 255));
            g.setStroke(new BasicStroke(1.5f));
            for (AnomalyCluster c : report.topClusters()) {
                int bx = Math.max(0, c.minX() - 1);
                int by = Math.max(0, c.minY() - 1);
                int bw = Math.max(3, c.maxX() - c.minX() + 3);
                int bh = Math.max(3, c.maxY() - c.minY() + 3);
                g.drawRect(bx, h + by, bw, bh);
            }

            drawBanner(g, 0, 0, w, "REF: " + input.referenceLabel());
            drawBanner(g, w, 0, w, "CAND: " + input.candidateLabel());
            drawBanner(g, 0, h, w, String.format(Locale.ROOT, "RGB DIFF 4x (MAE=%.2f PSNR=%.1fdB)",
                    report.mae(), Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.9));
            drawBanner(g, w, h, w, report.depthDiffAvailable()
                    ? String.format(Locale.ROOT, "DEPTH DIFF (inv=%d)", report.depthInversionPixels())
                    : "DEPTH DIFF UNAVAILABLE");
        } finally {
            g.dispose();
        }
        return out;
    }

    private static BufferedImage buildColorDiffHeatmap(DiffInput input) {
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

    private static BufferedImage buildDepthDiffPanel(DiffInput input, DiffReport report) {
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
                float diff = Math.abs(sanitizeDepth(cd[idx]) - sanitizeDepth(rd[idx]));
                int intensity = Math.clamp((int) Math.round(Math.min(1.0f, diff * 10.0f) * 255.0f), 0, 255);
                boolean inv = isDepthInversion(sanitizeDepth(cd[idx]), sanitizeDepth(rd[idx]), input.depthDeltaThreshold());
                int argb = inv
                        ? (0xFF000000 | (intensity << 16) | (intensity)) // magenta tint for inversions
                        : (0xFF000000 | (intensity << 16) | ((intensity / 2) << 8));
                img.setRGB(x, y, argb);
            }
        }
        return img;
    }

    private static BufferedImage buildZoomedCrop256(BufferedImage src, AnomalyCluster cluster) {
        int w = src.getWidth();
        int h = src.getHeight();
        int half = ZOOM_WINDOW_PIXELS / 2;
        int startX = Math.clamp(cluster.centroidX() - half, 0, Math.max(0, w - ZOOM_WINDOW_PIXELS));
        int startY = Math.clamp(cluster.centroidY() - half, 0, Math.max(0, h - ZOOM_WINDOW_PIXELS));

        BufferedImage crop = new BufferedImage(ZOOM_CROP_SIZE, ZOOM_CROP_SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = crop.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            for (int py = 0; py < ZOOM_WINDOW_PIXELS; py++) {
                int sy = startY + py;
                for (int px = 0; px < ZOOM_WINDOW_PIXELS; px++) {
                    int sx = startX + px;
                    int argb = (sx >= 0 && sx < w && sy >= 0 && sy < h) ? src.getRGB(sx, sy) : 0xFF101014;
                    g.setColor(new Color(argb, true));
                    g.fillRect(px * ZOOM_FACTOR, py * ZOOM_FACTOR, ZOOM_FACTOR, ZOOM_FACTOR);
                }
            }
            // Subtle pixel grid
            g.setColor(new Color(255, 255, 255, 28));
            for (int i = 0; i <= ZOOM_WINDOW_PIXELS; i++) {
                int p = i * ZOOM_FACTOR;
                g.drawLine(p, 0, p, ZOOM_CROP_SIZE);
                g.drawLine(0, p, ZOOM_CROP_SIZE, p);
            }
            // Red crosshair on anomaly centroid pixel
            int relX = Math.clamp(cluster.centroidX() - startX, 0, ZOOM_WINDOW_PIXELS - 1);
            int relY = Math.clamp(cluster.centroidY() - startY, 0, ZOOM_WINDOW_PIXELS - 1);
            int cx = relX * ZOOM_FACTOR + ZOOM_FACTOR / 2;
            int cy = relY * ZOOM_FACTOR + ZOOM_FACTOR / 2;
            g.setColor(new Color(255, 48, 48, 220));
            g.drawLine(cx - 12, cy, cx + 12, cy);
            g.drawLine(cx, cy - 12, cx, cy + 12);
            g.drawRect(relX * ZOOM_FACTOR, relY * ZOOM_FACTOR, ZOOM_FACTOR, ZOOM_FACTOR);

            // Coordinate label banner
            String label = String.format(Locale.ROOT, "#%d %s @ (%d,%d) [%dpx]",
                    cluster.rank(), cluster.kind().name(),
                    cluster.centroidX(), cluster.centroidY(), cluster.pixelCount());
            drawBanner(g, 0, 0, ZOOM_CROP_SIZE, label);
        } finally {
            g.dispose();
        }
        return crop;
    }

    private static void drawBanner(Graphics2D g, int x, int y, int width, String text) {
        int bh = 16;
        g.setColor(new Color(0, 0, 0, 170));
        g.fillRect(x, y, width, bh);
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
        g.drawString(text, x + 4, y + 12);
    }

    private static float sanitizeDepth(float d) {
        return Float.isFinite(d) ? d : 0.0f;
    }

    private static boolean isDepthInversion(float cand, float ref, float threshold) {
        boolean oneSky = (cand <= 0.0f) != (ref <= 0.0f);
        return oneSky || Math.abs(cand - ref) >= Math.max(0.05f, threshold * 5.0f);
    }

    private static String jsonString(String s) {
        if (s == null) {
            return "\"\"";
        }
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
