package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK13;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for production {@link RenderGraph} topology, {@link EngineGraphResource} catalog,
 * two-stage merged SPD {@code HIZ_BUILD}, indirect dispatch slots, Phase-2 {@code TRANSFER} ordering,
 * and Hand SubGraph reuse.
 */
class RenderGraphProductionPlanTest {

    @Test
    void visBufferCanonicalSizeMatchesTileSubblockMajorSizing() {
        ViewportSizing sizing1080 = ViewportSizing.compute(1920, 1080, 1024, 1024);
        assertEquals(sizing1080.visBufferBytes(), CanonicalResource.VIS_BUFFER.computeByteSize(1920, 1080));
        assertEquals(1920L * 1080L * 8L + 122_880L, CanonicalResource.VIS_BUFFER.computeByteSize(1920, 1080));

        ViewportSizing oddSizing = ViewportSizing.compute(1920, 1009, 1024, 1024);
        assertEquals(oddSizing.visBufferBytes(), CanonicalResource.VIS_BUFFER.computeByteSize(1920, 1009));
    }

    @Test
    void engineGraphResourceCatalogCoversAllIntermediatePersistentAndExternalResources() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        List<String> expectedIntermediateAndFrameBindings = List.of(
                "visBuffer", "rasterQuads", "quadTileRects", "setupCountBuf",
                "tileCounts", "tileOffsets", "tileCursors", "tileQuadIndices",
                "activeTileWorkList", "tileTotalCounts", "indirectArgs",
                "occludedList", "occludedQuads", "sectionOrder", "diagCounters",
                "dynamicGeneralQuads", "uFrame", "uShading", "uSkyCloud",
                "uOutColor", "uOutDepth", "uBlockAtlas", "uLightmap", "hizPyramid"
        );
        for (String binding : expectedIntermediateAndFrameBindings) {
            EngineGraphResource res = EngineGraphResource.fromBindingName(binding);
            assertNotNull(res, "Missing EngineGraphResource for binding " + binding);
            ResourceSpec spec = res.toSpec(sizing);
            assertNotNull(spec);
        }
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            EngineGraphResource res = EngineGraphResource.fromBindingName(pool.shaderBindingName());
            assertNotNull(res, "Missing EngineGraphResource for ArenaPoolId " + pool);
        }
    }

    @Test
    void accessModeSupportsReadIndirectArgsAndConcurrentDisjointWrites() {
        assertEquals(VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, ResourceAccessMode.READ_INDIRECT_ARGS.stageMask());
        assertEquals(VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT, ResourceAccessMode.READ_INDIRECT_ARGS.accessMask());
        assertTrue(ResourceAccessMode.READ_INDIRECT_ARGS.isRead());
        assertFalse(ResourceAccessMode.READ_INDIRECT_ARGS.isWrite());

        assertTrue(ResourceAccessMode.CONCURRENT_ATOMIC_WRITE.isWrite());
        assertTrue(ResourceAccessMode.CONCURRENT_ATOMIC_WRITE.isConcurrentWrite());
        assertFalse(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isRead());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isWrite());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isConcurrentWrite());
    }

    @Test
    void worldGraphOrdersPreTransferPhase1Phase2AndMergedSpdHiZCorrectly() {
        // 1920x1080 has hiZMipCount = 11 (> 5 -> Stage A + Stage B).
        RenderGraph world1080 = ProductionRenderGraphBuilder.buildWorldGraph(1920, 1080, false);
        RenderGraph.CompiledRenderGraph compiled1080 = world1080.compile(1920, 1080);
        List<String> ids1080 = compiled1080.livePasses().stream().map(RenderPassSpec::id).toList();

        assertEquals("world_pre_transfer", ids1080.getFirst());
        int idxPhase1Raster = ids1080.indexOf("phase1_raster_larrabee");
        int idxPhase1Cutout = ids1080.indexOf("phase1_raster_larrabee_cutout");
        int idxPhase1HiZA = ids1080.indexOf("phase1_hiz_build_a");
        int idxPhase1HiZB = ids1080.indexOf("phase1_hiz_build_b");
        int idxPhase2Transfer = ids1080.indexOf("phase2_transfer");
        int idxPhase2PrefixSum = ids1080.indexOf("phase2_tile_prefix_sum");
        int idxPhase2HiZA = ids1080.indexOf("phase2_hiz_build_a");
        int idxPhase2HiZB = ids1080.indexOf("phase2_hiz_build_b");
        int idxBlitVoxel = ids1080.indexOf("blit_voxel");
        int idxBlitGeneral = ids1080.indexOf("blit_general");
        int idxSky = ids1080.indexOf("env_sky_clouds");
        int idxTranslucent = ids1080.indexOf("raster_translucent");

        assertTrue(idxPhase1Raster > 0);
        assertEquals(idxPhase1Raster + 1, idxPhase1Cutout);
        assertTrue(idxPhase1HiZA > idxPhase1Cutout);
        assertEquals(idxPhase1HiZA + 1, idxPhase1HiZB);
        assertTrue(idxPhase2Transfer > idxPhase1HiZB,
                "Phase-2 transfer must never sort before Phase-1 raster/Hi-Z");
        assertTrue(idxPhase2PrefixSum > idxPhase2Transfer);
        assertTrue(idxPhase2HiZA > idxPhase2PrefixSum);
        assertEquals(idxPhase2HiZA + 1, idxPhase2HiZB);
        assertTrue(idxBlitVoxel > idxPhase2HiZB);
        assertEquals(idxBlitVoxel + 1, idxBlitGeneral);
        assertTrue(idxSky > idxBlitGeneral);
        assertTrue(idxTranslucent > idxSky);

        // Verify Stage A & Stage B dispatch rules + 24B push constants
        RenderPassSpec p1HiZA = findPass(compiled1080, "phase1_hiz_build_a");
        assertEquals(ComputePassId.HIZ_BUILD, p1HiZA.computePassId());
        assertEquals(new DispatchRule.WorkgroupDimensions(120, 68, 1),
                ((DispatchRule.HiZStageA16x16) p1HiZA.dispatchRule()).resolve(1920, 1080));

        RenderPassSpec p1HiZB = findPass(compiled1080, "phase1_hiz_build_b");
        assertEquals(new DispatchRule.Custom(1, 1, 1), p1HiZB.dispatchRule());

        // Small viewport (32x32 -> hiZMipCount = 6? Use 16x16 -> hiZMipCount = 5 <= 5 -> Stage B omitted!)
        RenderGraph.CompiledRenderGraph compiled16 = ProductionRenderGraphBuilder.buildWorldGraph(16, 16, false)
                .compile(16, 16);
        List<String> ids16 = compiled16.livePasses().stream().map(RenderPassSpec::id).toList();
        assertTrue(ids16.contains("phase1_hiz_build_a"));
        assertFalse(ids16.contains("phase1_hiz_build_b"));
        assertTrue(ids16.contains("phase2_hiz_build_a"));
        assertFalse(ids16.contains("phase2_hiz_build_b"));

        // Verify all indirect dispatch byte offsets including viewport-dependent (4+mips)*16 & (5+mips)*16
        assertIndirectOffset(compiled1080, "phase1_raster_larrabee", 11, 0L);
        assertIndirectOffset(compiled1080, "raster_translucent", 11, 16L);
        assertIndirectOffset(compiled1080, "phase1_tile_scatter", 11, 32L);
        assertIndirectOffset(compiled1080, "phase2_quad_setup", 11, 48L);
        assertIndirectOffset(compiled1080, "phase2_quad_setup_general", 11, 48L);
        assertIndirectOffset(compiled1080, "phase2_hiz_build_a", 11, 64L);
        assertIndirectOffset(compiled1080, "phase2_hiz_build_b", 11, 80L);
        assertIndirectOffset(compiled1080, "phase1_raster_larrabee_cutout", 11, (4L + 11L) * 16L);
        assertIndirectOffset(compiled1080, "phase2_tile_prefix_sum", 11, (5L + 11L) * 16L);

        // Verify the 3 intentional barrier-free chains emit zero intermediate barriers on shared setup/raster/blit resources
        List<String> atomicSetupBufs = compiled1080.steadyStatePlan().batchForPass("phase1_quad_setup_general")
                .bufferBarriers().stream().map(BarrierBatch.BufferBarrier::resourceName).toList();
        assertFalse(atomicSetupBufs.contains("vis_buffer"));
        assertFalse(atomicSetupBufs.contains("rasterQuads"));
        assertFalse(atomicSetupBufs.contains("setupCountBuf"));
        assertFalse(atomicSetupBufs.contains("tileCounts"));
        assertTrue(compiled1080.steadyStatePlan().batchForPass("phase1_quad_setup_general").imageBarriers().isEmpty());
        assertTrue(compiled1080.steadyStatePlan().batchForPass("phase1_quad_setup_dynamic").imageBarriers().isEmpty());
        assertTrue(compiled1080.steadyStatePlan().batchForPass("phase1_raster_larrabee_cutout").isEmpty());
        assertTrue(compiled1080.steadyStatePlan().batchForPass("blit_general").isEmpty());
    }

    @Test
    void handSubGraphReusesComposablePassTopology() {
        RenderGraph.CompiledRenderGraph compiledHand = ProductionRenderGraphBuilder.buildHandSubGraph(1920, 1080, false)
                .compile(1920, 1080);
        List<String> ids = compiledHand.livePasses().stream().map(RenderPassSpec::id).toList();
        assertEquals(List.of(
                "hand_pre_transfer",
                "hand_clear",
                "hand_quad_setup_dynamic",
                "hand_tile_prefix_sum",
                "hand_tile_scatter",
                "hand_raster_larrabee",
                "hand_raster_larrabee_cutout",
                "hand_blit_general",
                "hand_debug_blit",
                "hand_raster_translucent"
        ), ids);
        assertEquals(RenderStageId.PREPARE, findPass(compiledHand, "hand_pre_transfer").stage());
    }

    private static void assertIndirectOffset(
            RenderGraph.CompiledRenderGraph compiled, String passId, int hiZMipCount, long expectedOffset) {
        RenderPassSpec pass = findPass(compiled, passId);
        long actual = switch (pass.dispatchRule()) {
            case DispatchRule.Indirect ind -> ind.byteOffset();
            case DispatchRule.ViewportIndirect vind -> vind.byteOffset(hiZMipCount);
            default -> throw new AssertionError("Expected indirect dispatch rule for " + passId + ", got " + pass.dispatchRule());
        };
        assertEquals(expectedOffset, actual, "Unexpected indirect offset for " + passId);
    }

    private static RenderPassSpec findPass(RenderGraph.CompiledRenderGraph compiled, String id) {
        return compiled.livePasses().stream()
                .filter(p -> p.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing pass " + id));
    }
}
