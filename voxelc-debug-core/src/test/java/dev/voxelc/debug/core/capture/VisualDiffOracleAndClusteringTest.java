package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VisualDiffOracle} covering top-left (0,0) coordinates, PSNR/MAE, color
 * blocks, 1-pixel seams, depth inversions, 2x2 composite PNG, 256x256 8x zoomed crops, Top-K
 * anomaly clusters, and {@code depthDiffAvailable=false} graceful degradation.
 */
final class VisualDiffOracleAndClusteringTest {

    @TempDir Path tempDir;

    @Test
    void detectsColorBlockOnePixelSeamAndDepthInversionWith2x2And8xCrops() throws Exception {
        int w = 128;
        int h = 96;
        BufferedImage ref = solidImage(w, h, 0xFF406080);
        BufferedImage cand = solidImage(w, h, 0xFF406080);
        float[] refDepth = new float[w * h];
        float[] candDepth = new float[w * h];
        Arrays.fill(refDepth, 0.50f);
        Arrays.fill(candDepth, 0.50f);

        // 1. Artificial color-diff block at top-left (40..47, 20..25)
        for (int y = 20; y <= 25; y++) {
            for (int x = 40; x <= 47; x++) {
                cand.setRGB(x, y, 0xFFE02020);
            }
        }

        // 2. 1-pixel seam at exact top-left coordinate (12, 55)
        cand.setRGB(12, 55, 0xFFFFFFFF);

        // 3. Depth inversion block at (80..85, 10..15) (color identical, depth flipped from 0.50 ->
        // 0.05)
        for (int y = 10; y <= 15; y++) {
            for (int x = 80; x <= 85; x++) {
                candDepth[y * w + x] = 0.05f;
            }
        }

        VisualDiffOracle.DiffInput input =
                new VisualDiffOracle.DiffInput(
                        cand, ref, candDepth, refDepth, "VoxelC", "Vanilla", 8, 0.01f, 5, null);
        VisualDiffOracle.DiffReport report = VisualDiffOracle.compare(input);

        assertTrue(report.depthDiffAvailable());
        assertTrue(report.mae() > 0.0 && report.mae() < 255.0);
        assertTrue(
                Double.isFinite(report.psnrDb())
                        && report.psnrDb() > 10.0
                        && report.psnrDb() < 60.0);
        assertEquals(8 * 6 + 1, report.mismatchedColorPixels(), "Color block (48) + 1px seam (1)");
        assertEquals(6 * 6, report.mismatchedDepthPixels(), "Depth inversion block (36)");
        assertTrue(report.depthInversionPixels() >= 36);
        assertEquals(
                3,
                report.topClusters().size(),
                "Should find color block, depth inversion, and 1px seam");

        // Verify top-left coordinates of all 3 clusters
        boolean foundColorBlock =
                report.topClusters().stream()
                        .anyMatch(c ->
                                c.minX() == 40
                                        && c.maxX() == 47
                                        && c.minY() == 20
                                        && c.maxY() == 25
                                        && c.centroidX() >= 43
                                        && c.centroidX() <= 44
                                        && c.centroidY() >= 22
                                        && c.centroidY() <= 23);
        boolean foundSeam =
                report.topClusters().stream()
                        .anyMatch(c ->
                                c.pixelCount() == 1
                                        && c.centroidX() == 12
                                        && c.centroidY() == 55
                                        && c.kind() == VisualDiffOracle.ClusterKind.SEAM_1PX);
        boolean foundDepth =
                report.topClusters().stream()
                        .anyMatch(c ->
                                c.minX() == 80
                                        && c.maxX() == 85
                                        && c.minY() == 10
                                        && c.maxY() == 15
                                        && c.kind() == VisualDiffOracle.ClusterKind.DEPTH_ONLY);
        assertTrue(foundColorBlock, "Missing color block cluster: " + report.topClusters());
        assertTrue(foundSeam, "Missing 1px seam cluster: " + report.topClusters());
        assertTrue(foundDepth, "Missing depth inversion cluster: " + report.topClusters());

        // Write 2x2 composite PNG + signed diff + <=1280px LLM overview + Top-3 triplet 8x zoomed
        // crops + JSON report
        VisualDiffOracle.DiffArtifactFiles files =
                VisualDiffOracle.writeArtifacts(
                        input, report, tempDir, Map.of(1, "{\"blockState\":\"minecraft:stone\"}"));
        BufferedImage composite = ImageIO.read(files.composite2x2Path().toFile());
        assertEquals(w * 2, composite.getWidth(), "2x2 composite width must be 2*w");
        assertEquals(h * 2, composite.getHeight(), "2x2 composite height must be 2*h");

        assertTrue(Files.isRegularFile(files.signedDiffPath()), "diff_signed.png must be written");
        BufferedImage overview = ImageIO.read(files.llmOverviewPath().toFile());
        assertTrue(
                overview.getWidth() <= 1280 && overview.getHeight() <= 1280,
                "LLM overview must be <= 1280px");

        assertEquals(
                3,
                files.zoomedCropPaths().size(),
                "Top-3 clusters must produce 3 triplet zoomed crops");
        for (Path cropPath : files.zoomedCropPaths()) {
            assertTrue(Files.isRegularFile(cropPath));
            BufferedImage crop = ImageIO.read(cropPath.toFile());
            assertTrue(
                    crop.getWidth() >= VisualDiffOracle.ZOOM_CROP_SIZE * 3,
                    "Triplet zoom crop must fit REF | CAND | SIGNED DIFF (3x256px)");
            assertTrue(
                    crop.getHeight() >= VisualDiffOracle.ZOOM_CROP_SIZE,
                    "Triplet zoom crop height must be >= 256px");
        }

        String json = Files.readString(files.reportJsonPath());
        assertTrue(json.contains("\"depthDiffAvailable\": true"), json);
        assertTrue(json.contains("\"meanSignedLumaDelta\""), json);
        assertTrue(json.contains("\"meanSignedRgbDelta\""), json);
        assertTrue(json.contains("\"llmOverviewPath\""), json);
        assertTrue(json.contains("\"xraySummary\": {\"blockState\":\"minecraft:stone\"}"), json);
        assertTrue(json.contains("\"psnrDb\""), json);
        assertTrue(json.contains("\"topClusters\""), json);
        assertTrue(json.contains("\"centroidX\": 12"), json);
    }

    @Test
    void degradesGracefullyWhenDepthIsUnavailable() throws Exception {
        int w = 64;
        int h = 64;
        BufferedImage ref = solidImage(w, h, 0xFF203040);
        BufferedImage cand = solidImage(w, h, 0xFF203040);
        cand.setRGB(10, 15, 0xFFFF0000);

        VisualDiffOracle.DiffInput input =
                new VisualDiffOracle.DiffInput(
                        cand,
                        ref,
                        null,
                        null,
                        "VoxelC",
                        "Vanilla",
                        8,
                        0.01f,
                        5,
                        "Renderpearl depth texture lacks SAMPLED/TRANSFER_SRC access");
        VisualDiffOracle.DiffReport report = VisualDiffOracle.compare(input);

        assertFalse(report.depthDiffAvailable());
        assertTrue(report.depthFallbackReason().contains("Renderpearl"));
        assertEquals(1, report.mismatchedColorPixels());
        assertEquals(1, report.topClusters().size());
        assertEquals(10, report.topClusters().getFirst().centroidX());
        assertEquals(15, report.topClusters().getFirst().centroidY());

        VisualDiffOracle.DiffArtifactFiles files =
                VisualDiffOracle.writeArtifacts(input, report, tempDir);
        assertTrue(Files.isRegularFile(files.composite2x2Path()));
        assertEquals(1, files.zoomedCropPaths().size());
        String json = Files.readString(files.reportJsonPath());
        assertTrue(json.contains("\"depthDiffAvailable\": false"), json);
    }

    @Test
    void reportsZeroErrorForIdenticalImages() {
        BufferedImage img = solidImage(32, 32, 0xFF55AA77);
        float[] depth = new float[32 * 32];
        Arrays.fill(depth, 0.75f);

        VisualDiffOracle.DiffReport report =
                VisualDiffOracle.compare(
                        new VisualDiffOracle.DiffInput(
                                img, img, depth, depth, "VoxelC", "Golden", 8, 0.01f, 5, null));

        assertEquals(0, report.mismatchedColorPixels());
        assertEquals(0, report.mismatchedDepthPixels());
        assertEquals(0.0, report.mae(), 1e-9);
        assertTrue(Double.isInfinite(report.psnrDb()));
        assertTrue(report.topClusters().isEmpty());
    }

    @Test
    void detectsNonFiniteCandidateDepthOverSkyAsAnomalyAndInversion() {
        BufferedImage img = solidImage(16, 16, 0xFF102030);
        float[] refDepth = new float[16 * 16]; // sky = 0.0f
        float[] candDepth = new float[16 * 16];
        candDepth[5 * 16 + 7] = Float.NaN;

        VisualDiffOracle.DiffReport report =
                VisualDiffOracle.compare(
                        new VisualDiffOracle.DiffInput(
                                img, img, candDepth, refDepth, "VoxelC", "Vanilla", 8, 0.01f, 5,
                                null));

        assertTrue(report.depthDiffAvailable());
        assertEquals(1, report.mismatchedDepthPixels());
        assertEquals(1, report.depthInversionPixels());
        assertEquals(1, report.topClusters().size());
        assertEquals(7, report.topClusters().getFirst().centroidX());
        assertEquals(5, report.topClusters().getFirst().centroidY());
    }

    private static BufferedImage solidImage(int w, int h, int argb) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, argb);
            }
        }
        return img;
    }
}
