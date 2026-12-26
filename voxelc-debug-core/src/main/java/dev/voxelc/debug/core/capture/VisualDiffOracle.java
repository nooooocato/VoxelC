package dev.voxelc.debug.core.capture;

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
import java.util.Map;
import java.util.Objects;
import javax.imageio.ImageIO;

/**
 * Dual-oracle (Vanilla / Golden) visual and depth comparison engine operating strictly in top-left
 * {@code (0, 0)} screen-space coordinates. Computes PSNR/MAE, signed luminance/RGB deltas,
 * connected anomaly clusters (including 1-pixel seams and depth inversions), and delegates
 * rendering of {@code diff_2x2.png}, {@code diff_signed.png}, {@code diff_llm_overview.png}, and
 * triplet {@code REF | CAND | SIGNED DIFF} 8x zoomed strips to {@link SignedDiffRenderer}.
 */
public final class VisualDiffOracle {

    /**
     * Side length in pixels of each zoomed tile inside a triplet anomaly crop ({@code 32 * 8 =
     * 256}).
     */
    public static final int ZOOM_CROP_SIZE = 256;

    /** Integer nearest-neighbor magnification factor for anomaly crops. */
    public static final int ZOOM_FACTOR = 8;

    /** Source patch side length ({@code 32x32}) magnified into {@link #ZOOM_CROP_SIZE}. */
    public static final int ZOOM_WINDOW_PIXELS = ZOOM_CROP_SIZE / ZOOM_FACTOR;

    /** Default maximum number of triplet zoomed crops written per comparison. */
    public static final int DEFAULT_MAX_CROPS = 3;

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
            String depthFallbackReason) {
        public DiffInput {
            Objects.requireNonNull(candidateColor, "candidateColor");
            Objects.requireNonNull(referenceColor, "referenceColor");
            if (candidateColor.getWidth() != referenceColor.getWidth()
                    || candidateColor.getHeight() != referenceColor.getHeight()) {
                throw new IllegalArgumentException(
                        "Image dimension mismatch: candidate="
                                + candidateColor.getWidth()
                                + "x"
                                + candidateColor.getHeight()
                                + " vs reference="
                                + referenceColor.getWidth()
                                + "x"
                                + referenceColor.getHeight());
            }
            candidateLabel =
                    (candidateLabel == null || candidateLabel.isBlank())
                            ? "VoxelC"
                            : candidateLabel;
            referenceLabel =
                    (referenceLabel == null || referenceLabel.isBlank())
                            ? "Reference"
                            : referenceLabel;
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
            ClusterKind kind,
            double meanSignedLumaDelta,
            double meanSignedR,
            double meanSignedG,
            double meanSignedB) {}

    /**
     * Structured diff statistics including signed luminance/RGB deltas and Top-K anomaly clusters.
     */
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
            double meanSignedLumaDelta,
            double meanSignedR,
            double meanSignedG,
            double meanSignedB,
            int brighterPixels,
            int darkerPixels,
            List<AnomalyCluster> topClusters) {}

    /** Paths to written diff artifacts. */
    public record DiffArtifactFiles(
            Path composite2x2Path,
            Path signedDiffPath,
            Path llmOverviewPath,
            List<Path> zoomedCropPaths,
            Path reportJsonPath) {}

    private VisualDiffOracle() {}

    /**
     * Computes full PSNR, MAE, signed luminance/RGB stats, depth diff, and Top-K anomaly clusters.
     */
    public static DiffReport compare(DiffInput input) {
        Objects.requireNonNull(input, "input");
        int w = input.candidateColor().getWidth();
        int h = input.candidateColor().getHeight();
        int totalPixels = w * h;

        boolean depthAvailable =
                input.candidateDepthOrNull() != null
                        && input.referenceDepthOrNull() != null
                        && input.candidateDepthOrNull().length >= totalPixels
                        && input.referenceDepthOrNull().length >= totalPixels;
        String fallbackReason =
                depthAvailable
                        ? ""
                        : (input.depthFallbackReason() != null
                                        && !input.depthFallbackReason().isBlank()
                                ? input.depthFallbackReason()
                                : "Depth buffer unavailable for reference or candidate");

        byte[] anomalyMask = new byte[totalPixels];
        int[] pixelColorDelta = new int[totalPixels];
        short[] signedR = new short[totalPixels];
        short[] signedG = new short[totalPixels];
        short[] signedB = new short[totalPixels];
        float[] pixelDepthDelta = depthAvailable ? new float[totalPixels] : null;

        double sumAbsRgb = 0.0;
        double sumSqRgb = 0.0;
        double sumSignedR = 0.0;
        double sumSignedG = 0.0;
        double sumSignedB = 0.0;
        int mismatchedColor = 0;
        int brighterPixels = 0;
        int darkerPixels = 0;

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
                int sdr = ((cRgb >>> 16) & 0xFF) - ((rRgb >>> 16) & 0xFF);
                int sdg = ((cRgb >>> 8) & 0xFF) - ((rRgb >>> 8) & 0xFF);
                int sdb = (cRgb & 0xFF) - (rRgb & 0xFF);
                signedR[idx] = (short) sdr;
                signedG[idx] = (short) sdg;
                signedB[idx] = (short) sdb;
                sumSignedR += sdr;
                sumSignedG += sdg;
                sumSignedB += sdb;

                int dr = Math.abs(sdr);
                int dg = Math.abs(sdg);
                int db = Math.abs(sdb);
                sumAbsRgb += dr + dg + db;
                sumSqRgb += (double) dr * dr + (double) dg * dg + (double) db * db;
                int maxCh = Math.max(dr, Math.max(dg, db));
                pixelColorDelta[idx] = maxCh;
                if (maxCh >= input.colorDeltaThreshold()) {
                    anomalyMask[idx] |= 1;
                    mismatchedColor++;
                    int signedSum = sdr + sdg + sdb;
                    if (signedSum > 0) {
                        brighterPixels++;
                    } else if (signedSum < 0) {
                        darkerPixels++;
                    }
                }

                if (depthAvailable) {
                    float rawCd = input.candidateDepthOrNull()[idx];
                    float rawRd = input.referenceDepthOrNull()[idx];
                    boolean nonFiniteCand = !Float.isFinite(rawCd);
                    boolean nonFiniteMismatch = nonFiniteCand || !Float.isFinite(rawRd);
                    float cd = sanitizeDepth(rawCd);
                    float rd = sanitizeDepth(rawRd);
                    float dd = nonFiniteMismatch ? 1.0f : Math.abs(cd - rd);
                    pixelDepthDelta[idx] = dd;
                    sumAbsDepth += dd;
                    if (dd > maxDepthDiff) {
                        maxDepthDiff = dd;
                    }
                    if (nonFiniteMismatch || dd >= input.depthDeltaThreshold()) {
                        anomalyMask[idx] |= 2;
                        mismatchedDepth++;
                        if (nonFiniteCand
                                || isDepthInversion(cd, rd, input.depthDeltaThreshold())) {
                            depthInversions++;
                        }
                    }
                }
            }
        }

        double mae = totalPixels > 0 ? sumAbsRgb / (totalPixels * 3.0) : 0.0;
        double mse = totalPixels > 0 ? sumSqRgb / (totalPixels * 3.0) : 0.0;
        double psnr =
                mse <= 0.0 ? Double.POSITIVE_INFINITY : 10.0 * Math.log10((255.0 * 255.0) / mse);
        double depthMae = (depthAvailable && totalPixels > 0) ? (sumAbsDepth / totalPixels) : 0.0;
        double mismatchRatio = totalPixels > 0 ? (double) mismatchedColor / totalPixels : 0.0;
        double meanSR = totalPixels > 0 ? sumSignedR / totalPixels : 0.0;
        double meanSG = totalPixels > 0 ? sumSignedG / totalPixels : 0.0;
        double meanSB = totalPixels > 0 ? sumSignedB / totalPixels : 0.0;
        double meanSLuma = (meanSR + meanSG + meanSB) / 3.0;

        List<AnomalyCluster> clusters =
                extractTopClusters(
                        w,
                        h,
                        anomalyMask,
                        pixelColorDelta,
                        signedR,
                        signedG,
                        signedB,
                        pixelDepthDelta,
                        input.topKClusters());

        return new DiffReport(
                w,
                h,
                psnr,
                mae,
                mismatchedColor,
                mismatchRatio,
                depthAvailable,
                fallbackReason,
                depthMae,
                maxDepthDiff,
                mismatchedDepth,
                depthInversions,
                meanSLuma,
                meanSR,
                meanSG,
                meanSB,
                brighterPixels,
                darkerPixels,
                clusters);
    }

    /** Writes all visual diff artifacts without inline X-ray summaries. */
    public static DiffArtifactFiles writeArtifacts(
            DiffInput input, DiffReport report, Path outputDir) throws IOException {
        return writeArtifacts(input, report, outputDir, Map.of());
    }

    /**
     * Writes {@code diff_2x2.png}, {@code diff_signed.png}, {@code diff_llm_overview.png}, Top-3
     * triplet {@code REF | CAND | SIGNED DIFF} zoomed strips, and {@code diff_report.json}
     * (optionally embedding per-cluster X-ray JSON summaries keyed by cluster rank {@code 1..K}).
     */
    public static DiffArtifactFiles writeArtifacts(
            DiffInput input,
            DiffReport report,
            Path outputDir,
            Map<Integer, String> clusterXRayJsonByRank)
            throws IOException {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(outputDir, "outputDir");
        Files.createDirectories(outputDir);

        BufferedImage signedDiff = SignedDiffRenderer.buildSignedDiffImage(input, report);
        Path signedDiffPath = outputDir.resolve("diff_signed.png");
        ImageIO.write(signedDiff, "png", signedDiffPath.toFile());

        BufferedImage composite = SignedDiffRenderer.buildComposite2x2(input, report, signedDiff);
        Path compositePath = outputDir.resolve("diff_2x2.png");
        ImageIO.write(composite, "png", compositePath.toFile());

        BufferedImage llmOverview = SignedDiffRenderer.buildLlmOverview(input, report, signedDiff);
        Path llmOverviewPath = outputDir.resolve("diff_llm_overview.png");
        ImageIO.write(llmOverview, "png", llmOverviewPath.toFile());

        List<Path> cropPaths = new ArrayList<>();
        int cropCount = Math.min(DEFAULT_MAX_CROPS, report.topClusters().size());
        for (int i = 0; i < cropCount; i++) {
            AnomalyCluster cluster = report.topClusters().get(i);
            BufferedImage crop = SignedDiffRenderer.buildTripletCrop(input, signedDiff, cluster);
            Path cropPath = outputDir.resolve("crop_cluster_" + (i + 1) + ".png");
            ImageIO.write(crop, "png", cropPath.toFile());
            cropPaths.add(cropPath);
        }

        Path reportPath = outputDir.resolve("diff_report.json");
        Files.writeString(
                reportPath,
                formatReportJson(
                        report,
                        compositePath,
                        signedDiffPath,
                        llmOverviewPath,
                        cropPaths,
                        clusterXRayJsonByRank),
                StandardCharsets.UTF_8);
        return new DiffArtifactFiles(
                compositePath, signedDiffPath, llmOverviewPath, List.copyOf(cropPaths), reportPath);
    }

    /**
     * Formats {@link DiffReport} as structured JSON including signed deltas and optional X-ray
     * summaries.
     */
    public static String formatReportJson(
            DiffReport report,
            Path compositePath,
            Path signedDiffPath,
            Path llmOverviewPath,
            List<Path> cropPaths,
            Map<Integer, String> clusterXRayJsonByRank) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\n");
        sb.append("  \"viewport\": {\"width\": ")
                .append(report.width())
                .append(", \"height\": ")
                .append(report.height())
                .append("},\n");
        sb.append("  \"coordinateOrigin\": \"top-left (0, 0)\",\n");
        sb.append(
                String.format(
                        Locale.ROOT,
                        "  \"psnrDb\": %.4f,\n",
                        Double.isFinite(report.psnrDb()) ? report.psnrDb() : 99.99));
        sb.append(String.format(Locale.ROOT, "  \"mae\": %.6f,\n", report.mae()));
        sb.append("  \"mismatchedColorPixels\": ")
                .append(report.mismatchedColorPixels())
                .append(",\n");
        sb.append(
                String.format(
                        Locale.ROOT,
                        "  \"mismatchedColorRatio\": %.6f,\n",
                        report.mismatchedColorRatio()));
        sb.append(
                String.format(
                        Locale.ROOT,
                        "  \"meanSignedLumaDelta\": %.4f,\n",
                        report.meanSignedLumaDelta()));
        sb.append(
                String.format(
                        Locale.ROOT,
                        "  \"meanSignedRgbDelta\": [%.4f, %.4f, %.4f],\n",
                        report.meanSignedR(),
                        report.meanSignedG(),
                        report.meanSignedB()));
        sb.append("  \"brighterPixels\": ").append(report.brighterPixels()).append(",\n");
        sb.append("  \"darkerPixels\": ").append(report.darkerPixels()).append(",\n");
        sb.append("  \"depthDiffAvailable\": ").append(report.depthDiffAvailable()).append(",\n");
        sb.append("  \"depthFallbackReason\": ")
                .append(jsonString(report.depthFallbackReason()))
                .append(",\n");
        sb.append(String.format(Locale.ROOT, "  \"depthMae\": %.6f,\n", report.depthMae()));
        sb.append(
                String.format(
                        Locale.ROOT, "  \"depthMaxAbsDiff\": %.6f,\n", report.depthMaxAbsDiff()));
        sb.append("  \"mismatchedDepthPixels\": ")
                .append(report.mismatchedDepthPixels())
                .append(",\n");
        sb.append("  \"depthInversionPixels\": ")
                .append(report.depthInversionPixels())
                .append(",\n");
        sb.append("  \"composite2x2Path\": ")
                .append(jsonString(pathStr(compositePath)))
                .append(",\n");
        sb.append("  \"signedDiffPath\": ")
                .append(jsonString(pathStr(signedDiffPath)))
                .append(",\n");
        sb.append("  \"llmOverviewPath\": ")
                .append(jsonString(pathStr(llmOverviewPath)))
                .append(",\n");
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
            sb.append("    {\"rank\": ")
                    .append(c.rank())
                    .append(", \"kind\": ")
                    .append(jsonString(c.kind().name()))
                    .append(", \"pixelCount\": ")
                    .append(c.pixelCount())
                    .append(", \"centroidX\": ")
                    .append(c.centroidX())
                    .append(", \"centroidY\": ")
                    .append(c.centroidY())
                    .append(", \"bbox\": {\"minX\": ")
                    .append(c.minX())
                    .append(", \"minY\": ")
                    .append(c.minY())
                    .append(", \"maxX\": ")
                    .append(c.maxX())
                    .append(", \"maxY\": ")
                    .append(c.maxY())
                    .append("}")
                    .append(", \"maxColorDelta\": ")
                    .append(c.maxColorDelta())
                    .append(
                            String.format(
                                    Locale.ROOT, ", \"meanColorDelta\": %.2f", c.meanColorDelta()))
                    .append(
                            String.format(
                                    Locale.ROOT,
                                    ", \"meanSignedLumaDelta\": %.2f",
                                    c.meanSignedLumaDelta()))
                    .append(
                            String.format(
                                    Locale.ROOT,
                                    ", \"meanSignedRgbDelta\": [%.2f, %.2f, %.2f]",
                                    c.meanSignedR(),
                                    c.meanSignedG(),
                                    c.meanSignedB()))
                    .append(
                            String.format(
                                    Locale.ROOT, ", \"maxDepthDelta\": %.6f", c.maxDepthDelta()));
            String xrayJson =
                    clusterXRayJsonByRank != null ? clusterXRayJsonByRank.get(c.rank()) : null;
            if (xrayJson != null && !xrayJson.isBlank()) {
                sb.append(", \"xraySummary\": ").append(xrayJson);
            }
            sb.append('}');
        }
        sb.append("\n  ]\n}\n");
        return sb.toString();
    }

    private static List<AnomalyCluster> extractTopClusters(
            int w,
            int h,
            byte[] anomalyMask,
            int[] colorDelta,
            short[] signedR,
            short[] signedG,
            short[] signedB,
            float[] depthDelta,
            int topK) {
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
                long sumSR = 0L;
                long sumSG = 0L;
                long sumSB = 0L;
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
                    sumSR += signedR[idx];
                    sumSG += signedG[idx];
                    sumSB += signedB[idx];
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

                int bboxW = maxX - minX + 1;
                int bboxH = maxY - minY + 1;
                ClusterKind kind;
                if ((bboxW == 1 || bboxH == 1) && count <= 32 && (maskUnion & 1) != 0) {
                    kind = ClusterKind.SEAM_1PX;
                } else if ((maskUnion & 3) == 3) {
                    kind = ClusterKind.COLOR_AND_DEPTH;
                } else if ((maskUnion & 2) != 0) {
                    kind = ClusterKind.DEPTH_ONLY;
                } else {
                    kind = ClusterKind.COLOR_ONLY;
                }

                double mSR = (double) sumSR / count;
                double mSG = (double) sumSG / count;
                double mSB = (double) sumSB / count;
                rawClusters.add(
                        new AnomalyCluster(
                                0,
                                count,
                                (int) Math.round((double) sumX / count),
                                (int) Math.round((double) sumY / count),
                                minX,
                                minY,
                                maxX,
                                maxY,
                                maxC,
                                (double) sumC / count,
                                maxD,
                                kind,
                                (mSR + mSG + mSB) / 3.0,
                                mSR,
                                mSG,
                                mSB));
            }
        }

        rawClusters.sort(Comparator.comparingDouble(VisualDiffOracle::clusterScore).reversed());
        int limit = Math.min(topK, rawClusters.size());
        List<AnomalyCluster> ranked = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            AnomalyCluster c = rawClusters.get(i);
            ranked.add(
                    new AnomalyCluster(
                            i + 1,
                            c.pixelCount(),
                            c.centroidX(),
                            c.centroidY(),
                            c.minX(),
                            c.minY(),
                            c.maxX(),
                            c.maxY(),
                            c.maxColorDelta(),
                            c.meanColorDelta(),
                            c.maxDepthDelta(),
                            c.kind(),
                            c.meanSignedLumaDelta(),
                            c.meanSignedR(),
                            c.meanSignedG(),
                            c.meanSignedB()));
        }
        return List.copyOf(ranked);
    }

    private static double clusterScore(AnomalyCluster c) {
        double colorWeight = c.meanColorDelta() + c.maxColorDelta() * 0.5;
        double depthWeight = c.maxDepthDelta() * 255.0;
        return Math.sqrt(c.pixelCount()) * Math.max(1.0, colorWeight + depthWeight);
    }

    static float sanitizeDepth(float d) {
        return Float.isFinite(d) ? d : 0.0f;
    }

    static boolean isDepthInversion(float cand, float ref, float threshold) {
        boolean oneSky = (cand <= 0.0f) != (ref <= 0.0f);
        return oneSky || Math.abs(cand - ref) >= Math.max(0.05f, threshold * 5.0f);
    }

    private static String pathStr(Path p) {
        return p != null ? p.toString() : "";
    }

    static String jsonString(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
