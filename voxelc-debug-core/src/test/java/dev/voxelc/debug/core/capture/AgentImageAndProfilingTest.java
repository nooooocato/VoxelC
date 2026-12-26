package dev.voxelc.debug.core.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ImageRoiAndGridComposer}, {@link PassTimingAggregator}, and {@link
 * CapturePreset#PROFILE_ONLY} readback-perturbation flags.
 */
final class AgentImageAndProfilingTest {

    @Test
    void cropsRoiWithZoomAndCoordinateRuler() {
        BufferedImage img = new BufferedImage(100, 80, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(10, 20, 0xFFFF0000);
        img.setRGB(11, 20, 0xFF00FF00);

        ImageRoiAndGridComposer.RoiRect roi = ImageRoiAndGridComposer.RoiRect.parse("10,20,8,8");
        BufferedImage cropped = ImageRoiAndGridComposer.cropAndZoom(img, roi, 8, true, true);
        assertTrue(
                cropped.getWidth() > 64 && cropped.getHeight() > 64,
                "Ruler adds header + left strip");

        BufferedImage ruled = ImageRoiAndGridComposer.addCoordinateRuler(img, 50);
        assertTrue(ruled.getWidth() > 100 && ruled.getHeight() > 80);

        BufferedImage shrunk =
                ImageRoiAndGridComposer.downscaleMaxEdge(
                        new BufferedImage(2560, 1440, BufferedImage.TYPE_INT_ARGB), 1280);
        assertEquals(1280, shrunk.getWidth());
        assertEquals(720, shrunk.getHeight());
    }

    @Test
    void aggregatesMultiSampleTimingsFilteringWddmOutlierSpike() {
        // 5 samples where sample #4 has a +0.35ms WDDM preemption spike on blit_voxel
        List<CaptureSnapshot> samples =
                List.of(
                        profileSnap(
                                1L,
                                Map.of("blit_voxel", 0.40, "env_sky_clouds", 0.20),
                                Map.of("hand_blit_general", 0.08)),
                        profileSnap(
                                2L,
                                Map.of("blit_voxel", 0.42, "env_sky_clouds", 0.21),
                                Map.of("hand_blit_general", 0.09)),
                        profileSnap(
                                3L,
                                Map.of("blit_voxel", 0.41, "env_sky_clouds", 0.19),
                                Map.of("hand_blit_general", 0.08)),
                        profileSnap(
                                4L,
                                Map.of("blit_voxel", 0.78, "env_sky_clouds", 0.20),
                                Map.of("hand_blit_general", 0.08)),
                        profileSnap(
                                5L,
                                Map.of("blit_voxel", 0.39, "env_sky_clouds", 0.20),
                                Map.of("hand_blit_general", 0.07)));

        PassTimingAggregator.AggregatedProfile agg = PassTimingAggregator.aggregate(samples);
        assertEquals(5, agg.sampleCount());
        PassTimingAggregator.PassStats blit = agg.worldPasses().get("blit_voxel");
        assertEquals(0.39, blit.minMs(), 1e-4);
        assertEquals(0.41, blit.medianMs(), 1e-4, "Median must reject +0.35ms WDDM outlier");
        assertTrue(blit.p90Ms() > 0.50, "p90 should reflect upper tail");
        assertTrue(
                blit.sharePct() > 60.0 && blit.sharePct() < 75.0,
                "Relative share should be ~67%: " + blit.sharePct());

        String profileJson = PassArtifactDecoder.formatCountersJson(samples.getFirst());
        assertTrue(profileJson.contains("\"timingsPerturbedByReadback\": false"), profileJson);

        CaptureSnapshot stageSnap =
                new CaptureSnapshot(
                        "stage",
                        CapturePreset.STAGE_STRIP,
                        10L,
                        16,
                        16,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                        1,
                        false,
                        false,
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        Map.of(),
                        null,
                        null,
                        0L,
                        null,
                        Map.of());
        String stageJson = PassArtifactDecoder.formatCountersJson(stageSnap);
        assertTrue(stageJson.contains("\"timingsPerturbedByReadback\": true"), stageJson);
        assertFalse(
                profileJson.contains("timingsNote"),
                "PROFILE_ONLY should not emit perturbation note");
    }

    private static CaptureSnapshot profileSnap(
            long frame, Map<String, Double> worldMs, Map<String, Double> handMs) {
        return new CaptureSnapshot(
                "prof",
                CapturePreset.PROFILE_ONLY,
                frame,
                1280,
                720,
                ComputeOutputTarget.ColorPrecision.LDR_RGBA8,
                1,
                false,
                !handMs.isEmpty(),
                Map.of(),
                Map.of(),
                null,
                null,
                Map.of(),
                Map.of(),
                Map.of(),
                worldMs,
                handMs,
                null,
                null,
                0L,
                null,
                Map.of());
    }
}
