package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DriverIsaMetrics;
import dev.voxelc.api.GpuOccupancyModel;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Stage 1 Phase 1 Task 3:
 *
 * <ul>
 *   <li>{@code quad_clip_homography.slang} uses zero-array streaming near-plane clipping (no {@code
 *       float4 polyIn[4]} / {@code float4 clipped[5]} stack arrays that cause NVIDIA Local Memory
 *       allocation).
 *   <li>{@code quad_setup_general.slang} eliminates duplicate {@code
 *       uStaticGeneralQuads[globalIdx]} memory fetches ({@code postClipGq}).
 *   <li>{@link DriverIsaMetrics} enforces a repo-wide {@code 0 B} Local Memory / Scratch cap across
 *       100% of compute passes and architectures.
 * </ul>
 */
@Tag("contract")
final class ZeroLocalMemAndStreamingClipTest {

    @Test
    void quadClipHomographyUsesZeroArrayStreamingNearClip() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                src.contains("float4 polyIn[4]"),
                "preSetupClipQuadFromBasis must not allocate float4 polyIn[4] stack array");
        assertFalse(
                src.contains("float4 clipped[5]"),
                "preSetupClipQuadFromBasis must not allocate float4 clipped[5] stack array");
        assertFalse(
                src.contains("clipPolygonNearW("),
                "preSetupClipQuadFromBasis must replace array-backed clipPolygonNearW with zero-array streaming clip");
        assertTrue(
                src.contains("streamNearClipEdge("),
                "quad_clip_homography.slang must implement zero-array streamNearClipEdge helper");
    }

    @Test
    void quadSetupGeneralReadsGeneralQuadOnceWithoutDuplicatePostClipLoad() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                src.contains("postClipGq"),
                "quad_setup_general.slang must not perform a duplicate postClipGq global buffer load");
        int rasterMain = src.indexOf("void rasterMicroCutoutMain");
        assertTrue(
                rasterMain > 0,
                "Expected rasterMicroCutoutMain entry point in quad_setup_general.slang");
        int first = src.indexOf("uStaticGeneralQuads[");
        assertTrue(
                first >= 0 && first < rasterMain,
                "Expected single uStaticGeneralQuads read inside processStream1Quad before rasterMicroCutoutMain");
        int second = src.indexOf("uStaticGeneralQuads[", first + 1);
        assertTrue(
                second > rasterMain,
                "Expected second uStaticGeneralQuads read only in indirect rasterMicroCutoutMain");
        assertEquals(
                -1,
                src.indexOf("uStaticGeneralQuads[", second + 1),
                "quad_setup_general.slang must read uStaticGeneralQuads at most once per pass entry point");
    }

    @Test
    void driverIsaMetricsEnforcesStrictZeroByteLocalMemoryGateAcrossAllPasses() {
        assertTrue(DriverIsaMetrics.KNOWN_DYNAMIC_LOCAL_ARRAY_PASSES.isEmpty());
        for (ComputePassId pass : ComputePassId.values()) {
            for (GpuOccupancyModel.ArchProfile profile : GpuOccupancyModel.ArchProfile.values()) {
                assertEquals(
                        0L,
                        DriverIsaMetrics.maxAllowedLocalScratchBytes(pass.name(), profile),
                        "Expected strict 0 B local/scratch cap for " + pass + " on " + profile);
            }
        }
    }
}
