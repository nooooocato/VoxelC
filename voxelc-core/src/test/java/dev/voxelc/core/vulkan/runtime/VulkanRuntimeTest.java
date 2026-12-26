package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.TileWorkItemLayout;
import dev.voxelc.core.layout.VisBuffer64;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import org.junit.jupiter.api.Test;

class VulkanRuntimeTest {

    @Test
    void viewportSizingComputesExactSpecBufferByteSizes() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 2_097_152, 2_097_152);
        assertEquals(60, sizing.numTilesX());
        assertEquals(34, sizing.numTilesY());
        assertEquals(2040, sizing.totalTiles());
        assertEquals(11, sizing.hiZMipCount());

        assertEquals(2040L * 1024L * VisBuffer64.BYTE_SIZE, sizing.visBufferBytes());
        ViewportSizing oddSizing = ViewportSizing.compute(1920, 1009, 2_097_152, 2_097_152);
        assertEquals(60 * 32 * 1024L * VisBuffer64.BYTE_SIZE, oddSizing.visBufferBytes());
        assertEquals(2L * 2040L * 4L, sizing.tileCountsBytes());
        assertEquals(2L * 2040L * 4L, sizing.tileOffsetsBytes());
        assertEquals(2L * 2040L * 4L, sizing.tileCursorsBytes());
        assertEquals(2040L * 4L, sizing.tileTotalCountsBytes());
        assertEquals(2L * 2_097_152L * 4L, sizing.tileQuadIndicesBytes());
        assertEquals(
                2L * sizing.maxWorkItemsPerBin() * TileWorkItemLayout.BYTE_SIZE,
                sizing.activeTileWorkListBytes());
        assertEquals(2_097_152L * 64L, sizing.rasterQuadsBytes());
        assertEquals(2_097_152L * 16L, sizing.quadTileRectsBytes());
        assertEquals(24L, sizing.setupCountBufBytes());
        assertEquals((1L + PrimId.MAX_RESIDENT_SECTIONS) * 4L, sizing.occludedSectionListBytes());
        assertEquals((long) PrimId.MAX_RESIDENT_SECTIONS * 4L, sizing.sectionOrderBytes());
        assertEquals((9L + 11L) * 16L, sizing.indirectDispatchArgsBytes());
        assertEquals(FrameUniformsLayout.BYTE_SIZE, sizing.frameUniformsBytes());
        assertEquals(ShadingUniformsLayout.BYTE_SIZE, sizing.shadingUniformsBytes());
        assertEquals(GpuDiagnosticCountersLayout.BYTE_SIZE, sizing.diagCountersBytes());

        assertThrows(
                IllegalArgumentException.class, () -> ViewportSizing.compute(0, 1080, 1024, 1024));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ViewportSizing.compute(
                                1920, 1080, FrameUniformsLayout.MAX_RASTER_QUADS + 1, 1024));

        // Low-budget viewport sizing must still satisfy the Hand fast-path dense tile bitmask floor
        // (8 * totalTiles * 4 B)
        ViewportSizing lowBudget = ViewportSizing.compute(1920, 1080, 64, 64);
        assertTrue(
                lowBudget.tileQuadIndicesBytes() >= 8L * lowBudget.totalTiles() * 4L,
                "tileQuadIndicesBytes must cover 8 words/tile for Hand fast-path");
    }

    @Test
    void descriptorBindingCountsMatchSet1PushContractAcrossAllPasses() {
        assertEquals(18, ComputePassId.values().length);
        assertEquals(7, ComputePassId.CLEAR.descriptorPlan().totalBindings());
        assertEquals(10, ComputePassId.QUAD_SETUP.descriptorPlan().totalBindings());
        assertEquals(10, ComputePassId.QUAD_SETUP_GENERAL.descriptorPlan().totalBindings());
        assertEquals(6, ComputePassId.RASTER_MICRO_CUTOUT.descriptorPlan().totalBindings());
        assertEquals(7, ComputePassId.QUAD_SETUP_DYNAMIC.descriptorPlan().totalBindings());
        assertEquals(10, ComputePassId.TILE_PREFIX_SUM.descriptorPlan().totalBindings());
        assertEquals(4, ComputePassId.TILE_SCATTER.descriptorPlan().totalBindings());
        assertEquals(7, ComputePassId.RASTER_LARRABEE.descriptorPlan().totalBindings());
        assertEquals(7, ComputePassId.RASTER_LARRABEE_CUTOUT.descriptorPlan().totalBindings());
        assertEquals(6, ComputePassId.HIZ_BUILD_PASS_A.descriptorPlan().totalBindings());
        assertEquals(8, ComputePassId.HIZ_BUILD_PASS_B.descriptorPlan().totalBindings());
        assertEquals(4, ComputePassId.SEED_VANILLA_SOLID.descriptorPlan().totalBindings());
        assertEquals(4, ComputePassId.TILE_CLASSIFY.descriptorPlan().totalBindings());
        assertEquals(4, ComputePassId.BLIT_VOXEL.descriptorPlan().totalBindings());
        assertEquals(5, ComputePassId.BLIT_GENERAL.descriptorPlan().totalBindings());
        assertEquals(4, ComputePassId.ENV_SKY_CLOUDS.descriptorPlan().totalBindings());
        assertEquals(5, ComputePassId.DEBUG_BLIT.descriptorPlan().totalBindings());
        assertEquals(9, ComputePassId.RASTER_TRANSLUCENT.descriptorPlan().totalBindings());
    }

    @Test
    void pipelineSetAndFrameExecutorRejectNullOrMissingPassesSafely() {
        assertThrows(NullPointerException.class, () -> new VmaVulkanRuntime(null));
        assertThrows(
                NullPointerException.class,
                () ->
                        new VulkanComputePipelineSet(
                                null, new EnumMap<>(ComputePassId.class), 0L, false));

        assertFalse(VulkanFrameExecutor.shouldRecordMode(DebugViewMode.OFF));
        assertTrue(VulkanFrameExecutor.shouldRecordMode(DebugViewMode.SHADED));
        assertTrue(VulkanFrameExecutor.shouldRecordMode(DebugViewMode.TILE_HEATMAP));
        assertFalse(DebugViewMode.TILE_HEATMAP.dispatchesTranslucent());
        assertTrue(DebugViewMode.SHADED.dispatchesTranslucent());
        assertEquals(
                (2040 * 1024 + 63) / 64,
                VulkanFrameExecutor.clearDispatchGroups(1920, 1080, false));
        assertEquals(
                (1920 * 1080 + 63) / 64, VulkanFrameExecutor.clearDispatchGroups(1920, 1080, true));
        assertEquals(
                (60 * 32 * 1024 + 63) / 64,
                VulkanFrameExecutor.clearDispatchGroups(1920, 1009, false));
        assertEquals(
                (1920 * 1009 + 63) / 64, VulkanFrameExecutor.clearDispatchGroups(1920, 1009, true));
    }

    @Test
    void requireSubgroupSize32RespectsDeviceSupportedRange() {
        assertFalse(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, true, 16, 16));
        assertFalse(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, true, 64, 64));
        assertFalse(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, true, 0, 0));
        assertFalse(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, false, 32, 32));
        assertFalse(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.CLEAR, true, 32, 32));
        assertTrue(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, true, 16, 32));
        assertTrue(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_LARRABEE, true, 32, 64));
        assertTrue(
                VulkanComputePipelineSet.shouldRequireSubgroupSize32(
                        ComputePassId.RASTER_TRANSLUCENT, true, 32, 32));
    }

    @Test
    void phase2HiZIndirectOffsetsAndTimestampPassMatchSpec() {
        for (int mip = 0; mip < 11; mip++) {
            assertEquals((4L + mip) * 16L, VulkanFrameExecutor.hiZBuildIndirectOffset(mip));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> VulkanFrameExecutor.hiZBuildIndirectOffset(-1));
        assertEquals((5L + 11L) * 16L, VulkanFrameExecutor.indirectPhase2PrefixSumOffset(11));
        assertThrows(
                IllegalArgumentException.class,
                () -> VulkanFrameExecutor.indirectPhase2PrefixSumOffset(-1));

        List<String> recorded = new ArrayList<>();
        VulkanFrameExecutor.PassTimestampSink sink =
                (pass, isStart) -> recorded.add(pass.name() + ":" + isStart);
        VulkanFrameExecutor.markPhase2Timestamp(sink, true);
        VulkanFrameExecutor.markPhase2Timestamp(sink, false);
        assertEquals(List.of("PHASE2:true", "PHASE2:false"), recorded);
    }
}
