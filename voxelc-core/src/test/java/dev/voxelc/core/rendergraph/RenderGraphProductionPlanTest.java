package dev.voxelc.core.rendergraph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ResourceSpec;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.FrameDispatchRequest;
import dev.voxelc.core.vulkan.runtime.HandSubFrameRequest;
import dev.voxelc.core.vulkan.runtime.PushDescriptorWriter;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Unit tests for production {@link RenderGraph} topology, {@link EngineGraphResource} catalog,
 * two-stage merged SPD {@code HIZ_BUILD}, indirect dispatch slots, Phase-2 {@code TRANSFER}
 * ordering, and Hand SubGraph reuse.
 */
@Tag("integration")
class RenderGraphProductionPlanTest {

    @Test
    void visBufferCanonicalSizeMatchesTileSubblockMajorSizing() {
        ViewportSizing sizing1080 = ViewportSizing.compute(1920, 1080, 1024, 1024);
        assertEquals(
                sizing1080.visBufferBytes(),
                EngineGraphResource.VIS_BUFFER.computeByteSize(sizing1080));
        assertEquals(
                1920L * 1080L * 8L + 122_880L,
                EngineGraphResource.VIS_BUFFER.computeByteSize(sizing1080));

        ViewportSizing oddSizing = ViewportSizing.compute(1920, 1009, 1024, 1024);
        assertEquals(
                oddSizing.visBufferBytes(),
                EngineGraphResource.VIS_BUFFER.computeByteSize(oddSizing));
    }

    @Test
    void engineGraphResourceCatalogCoversAllIntermediatePersistentAndExternalResources() {
        ViewportSizing sizing = ViewportSizing.compute(1920, 1080, 4096, 4096);
        List<String> expectedIntermediateAndFrameBindings =
                List.of(
                        "uVisBuffer",
                        "uRasterQuads",
                        "uQuadTileRects",
                        "uSetupCountBuf",
                        "uTileCounts",
                        "uTileOffsets",
                        "uTileCursors",
                        "uTileQuadIndices",
                        "uActiveTileWorkList",
                        "uTileTotalCounts",
                        "uIndirectArgs",
                        "uOccludedList",
                        "uOccludedQuads",
                        "uSectionOrder",
                        "uDiagCounters",
                        "uDynamicGeneralQuads",
                        "uFrame",
                        "uShading",
                        "uSkyCloud",
                        "uOutColor",
                        "uOutDepth",
                        "uCloudLayer",
                        "uBlockAtlas",
                        "uLightmap",
                        "uHiZSampler");
        for (String binding : expectedIntermediateAndFrameBindings) {
            EngineGraphResource res = EngineGraphResource.fromBindingName(binding);
            assertNotNull(res, "Missing EngineGraphResource for binding " + binding);
            ResourceSpec spec = res.toSpec(sizing);
            assertNotNull(spec);
        }
        Set<Integer> poolBindings = new HashSet<>();
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            EngineGraphResource res = EngineGraphResource.fromBindingName(pool.shaderBindingName());
            assertNotNull(res, "Missing EngineGraphResource for ArenaPoolId " + pool);
            assertEquals(pool, res.arenaPoolId());
            assertTrue(res.set0Binding() >= 5 && res.set0Binding() <= 15);
            assertTrue(poolBindings.add(res.set0Binding()), "Duplicate Set 0 binding for " + pool);
            assertEquals(res, EngineGraphResource.bySet0Binding(res.set0Binding()));
        }
        assertEquals(EngineGraphResource.MACRO_MASK_WORDS, EngineGraphResource.bySet0Binding(9));
        assertEquals(EngineGraphResource.MACRO_MASK_HEADERS, EngineGraphResource.bySet0Binding(14));
    }

    @Test
    void accessModeSupportsReadIndirectArgsAndConcurrentDisjointWrites() {
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                ResourceAccessMode.READ_INDIRECT_ARGS.stageMask());
        assertEquals(
                VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT,
                ResourceAccessMode.READ_INDIRECT_ARGS.accessMask());
        assertTrue(ResourceAccessMode.READ_INDIRECT_ARGS.isRead());
        assertFalse(ResourceAccessMode.READ_INDIRECT_ARGS.isWrite());

        assertTrue(ResourceAccessMode.CONCURRENT_ATOMIC_WRITE.isWrite());
        assertTrue(ResourceAccessMode.CONCURRENT_ATOMIC_WRITE.isConcurrentWrite());
        assertFalse(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isRead());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isWrite());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_WRITE.isConcurrentWrite());

        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE.isRead());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE.isWrite());
        assertTrue(ResourceAccessMode.DISJOINT_STORAGE_READ_WRITE.isConcurrentWrite());
        assertTrue(ResourceAccessMode.READ_SAMPLED_GENERAL.isRead());
        assertFalse(ResourceAccessMode.READ_SAMPLED_GENERAL.isWrite());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                ResourceAccessMode.READ_SAMPLED_GENERAL.imageLayout());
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
        assertTrue(
                idxPhase2Transfer > idxPhase1HiZB,
                "Phase-2 transfer must never sort before Phase-1 raster/Hi-Z");
        assertTrue(idxPhase2PrefixSum > idxPhase2Transfer);
        assertTrue(idxPhase2HiZA > idxPhase2PrefixSum);
        assertEquals(idxPhase2HiZA + 1, idxPhase2HiZB);
        assertTrue(idxBlitVoxel > idxPhase2HiZB);
        assertEquals(idxBlitVoxel + 1, idxBlitGeneral);
        assertTrue(idxSky > idxBlitGeneral);
        assertTrue(idxTranslucent > idxSky);
        assertEquals(RenderStageId.HIZ_PHASE2, findPass(compiled1080, "phase2_transfer").stage());
        assertEquals(
                RenderStageId.HIZ_PHASE2, findPass(compiled1080, "phase2_hiz_build_b").stage());

        // Verify Stage A & Stage B dispatch rules + 24B push constants
        RenderPassSpec p1HiZA = findPass(compiled1080, "phase1_hiz_build_a");
        assertEquals(ComputePassId.HIZ_BUILD_PASS_A, p1HiZA.computePassId());
        assertEquals(
                new DispatchRule.WorkgroupDimensions(120, 68, 1),
                ((DispatchRule.HiZStageA16x16) p1HiZA.dispatchRule()).resolve(1920, 1080));

        RenderPassSpec p1HiZB = findPass(compiled1080, "phase1_hiz_build_b");
        assertEquals(ComputePassId.HIZ_BUILD_PASS_B, p1HiZB.computePassId());
        assertEquals(new DispatchRule.Custom(1, 1, 1), p1HiZB.dispatchRule());

        // Small viewport (32x32 -> hiZMipCount = 6? Use 16x16 -> hiZMipCount = 5 <= 5 -> Stage B
        // omitted!)
        RenderGraph.CompiledRenderGraph compiled16 =
                ProductionRenderGraphBuilder.buildWorldGraph(16, 16, false).compile(16, 16);
        List<String> ids16 = compiled16.livePasses().stream().map(RenderPassSpec::id).toList();
        assertTrue(ids16.contains("phase1_hiz_build_a"));
        assertFalse(ids16.contains("phase1_hiz_build_b"));
        assertTrue(ids16.contains("phase2_hiz_build_a"));
        assertFalse(ids16.contains("phase2_hiz_build_b"));

        // Verify all indirect dispatch byte offsets including viewport-dependent (4+mips)*16 &
        // (5+mips)*16
        assertIndirectOffset(compiled1080, "phase1_raster_larrabee", 11, 0L);
        assertIndirectOffset(compiled1080, "raster_translucent", 11, 16L);
        assertIndirectOffset(compiled1080, "phase1_tile_scatter", 11, 32L);
        assertIndirectOffset(compiled1080, "phase2_quad_setup", 11, 48L);
        assertIndirectOffset(compiled1080, "phase2_quad_setup_general", 11, 48L);
        assertIndirectOffset(compiled1080, "phase2_hiz_build_a", 11, 64L);
        assertIndirectOffset(compiled1080, "phase2_hiz_build_b", 11, 80L);
        assertIndirectOffset(compiled1080, "phase1_raster_larrabee_cutout", 11, (4L + 11L) * 16L);
        assertIndirectOffset(compiled1080, "phase2_tile_prefix_sum", 11, (5L + 11L) * 16L);

        // Verify the 3 intentional barrier-free chains emit zero intermediate barriers on shared
        // setup/raster/blit resources
        BarrierPlanner.BarrierPlan steady1080 = compiled1080.planStaticBarriers().steadyStatePlan();
        List<String> atomicSetupBufs =
                steady1080.batchForPass("phase1_quad_setup_general").bufferBarriers().stream()
                        .map(BarrierBatch.BufferBarrier::resourceName)
                        .toList();
        assertFalse(atomicSetupBufs.contains("vis_buffer"));
        assertFalse(atomicSetupBufs.contains("rasterQuads"));
        assertFalse(atomicSetupBufs.contains("setupCountBuf"));
        assertFalse(atomicSetupBufs.contains("tileCounts"));
        assertTrue(steady1080.batchForPass("phase1_quad_setup_general").imageBarriers().isEmpty());
        assertTrue(steady1080.batchForPass("phase1_quad_setup_dynamic").imageBarriers().isEmpty());
        assertTrue(steady1080.batchForPass("phase1_raster_larrabee_cutout").isEmpty());
        assertTrue(steady1080.batchForPass("blit_general").isEmpty());
    }

    @Test
    void handSubGraphReusesComposablePassTopology() {
        RenderGraph.CompiledRenderGraph compiledHand =
                ProductionRenderGraphBuilder.buildHandSubGraph(1920, 1080, false)
                        .compile(1920, 1080);
        List<String> ids = compiledHand.livePasses().stream().map(RenderPassSpec::id).toList();
        assertEquals(
                List.of(
                        "hand_pre_transfer",
                        "hand_clear",
                        "hand_quad_setup_dynamic",
                        "hand_tile_prefix_sum",
                        "hand_tile_scatter",
                        "hand_raster_larrabee",
                        "hand_raster_larrabee_cutout",
                        "hand_blit_general",
                        "hand_debug_blit",
                        "hand_raster_translucent"),
                ids);
        assertEquals(RenderStageId.PREPARE, findPass(compiledHand, "hand_pre_transfer").stage());
    }

    @Test
    void runtimeStateTrackerMaintainsExactBarriersAndLayoutsAcrossDynamicSkips() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        // 1. Full shaded World frame with Phase 2 + Sky/Clouds + StaticGeneral + Dynamic
        RenderGraphExecutor.ExecutionParams fullWorld =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        128,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 128, true, true, false),
                        false,
                        target);
        executor.executeWorld(fullWorld, sink);

        // Verify intentional 0-barrier chains: no barrier before quad_setup_general,
        // quad_setup_dynamic,
        // raster_larrabee_cutout, or blit_general
        assertEquals(0, sink.barrierCountBefore("phase1_quad_setup_general"));
        assertEquals(0, sink.barrierCountBefore("phase1_quad_setup_dynamic"));
        assertEquals(0, sink.barrierCountBefore("phase1_raster_larrabee_cutout"));
        assertEquals(0, sink.barrierCountBefore("blit_general"));

        // Verify fast-clear happened and blit_voxel transitioned TRANSFER_DST_OPTIMAL -> GENERAL
        assertTrue(sink.fastClearedOutput());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                sink.imageOldLayoutBefore("blit_voxel", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("blit_voxel", EngineGraphResource.OUT_COLOR));

        // Verify Hi-Z layout transitions across Phase 1 & Phase 2
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                sink.imageOldLayoutBefore("phase1_quad_setup", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageNewLayoutBefore("phase1_quad_setup", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageOldLayoutBefore("phase1_hiz_build_a", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("phase1_hiz_build_a", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageOldLayoutBefore("phase2_quad_setup", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageNewLayoutBefore("phase2_quad_setup", EngineGraphResource.HIZ_PYRAMID));

        // Verify ENV_SKY_CLOUDS timestamp was emitted
        assertTrue(sink.recordedTimestampPasses().contains(GpuPassId.ENV_SKY_CLOUDS));

        // 2. Skip QUAD_SETUP_GENERAL, QUAD_SETUP_DYNAMIC, Phase 2, BLIT_GENERAL, and ENV_SKY_CLOUDS
        sink.reset();
        RenderGraphExecutor.ExecutionParams minimalWorld =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        32,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, false, 0, false, false, false),
                        true,
                        target);
        executor.executeWorld(minimalWorld, sink);

        assertFalse(sink.executedPasses().contains("phase1_quad_setup_general"));
        assertFalse(sink.executedPasses().contains("phase1_quad_setup_dynamic"));
        assertFalse(sink.executedPasses().contains("phase2_transfer"));
        assertFalse(sink.executedPasses().contains("blit_general"));
        assertFalse(sink.executedPasses().contains("env_sky_clouds"));
        // phase1_hiz_build_a always transitions HIZ_PYRAMID from SHADER_READ_ONLY_OPTIMAL ->
        // GENERAL
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageOldLayoutBefore("phase1_hiz_build_a", EngineGraphResource.HIZ_PYRAMID));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("phase1_hiz_build_a", EngineGraphResource.HIZ_PYRAMID));
        // RASTER_TRANSLUCENT still gets barrier from BLIT_VOXEL even though BLIT_GENERAL and
        // ENV_SKY_CLOUDS were skipped
        assertTrue(sink.barrierCountBefore("raster_translucent") > 0);

        // 3. DebugViewMode.TILE_HEATMAP (no fast-clear; DEBUG_BLIT transitions from
        // initialColorLayout -> GENERAL)
        sink.reset();
        ComputeOutputTarget steadyTarget =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        RenderGraphExecutor.ExecutionParams debugWorld =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.TILE_HEATMAP,
                        32,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.TILE_HEATMAP, true, 0, false, false, false),
                        true,
                        steadyTarget);
        executor.executeWorld(debugWorld, sink);

        assertFalse(sink.fastClearedOutput());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageOldLayoutBefore("debug_blit", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("debug_blit", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageOldLayoutBefore("present_transition", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                sink.imageNewLayoutBefore("present_transition", EngineGraphResource.OUT_COLOR));

        // 4. Hand sub-frame routes through the unified ROI-scoped general hand subgraph and
        // transitions outputs cleanly
        sink.reset();
        RenderGraphExecutor.ExecutionParams handParams =
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        12,
                        4,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 12),
                        true,
                        steadyTarget);
        executor.executeHand(handParams, sink);

        assertTrue(sink.recordedTimestampPasses().contains(GpuPassId.HAND_SUBFRAME));
        assertTrue(sink.fastClearedOutput());
        assertEquals(
                List.of(
                        "hand_pre_transfer",
                        "hand_clear",
                        "hand_quad_setup_dynamic",
                        "hand_tile_prefix_sum",
                        "hand_tile_scatter",
                        "hand_raster_larrabee",
                        "hand_raster_larrabee_cutout",
                        "hand_blit_general",
                        "hand_raster_translucent"),
                sink.executedPasses());
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                sink.findBufferBarrier("hand_tile_scatter", EngineGraphResource.INDIRECT_ARGS)
                        .dstStageMask());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                sink.imageOldLayoutBefore("hand_blit_general", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("hand_blit_general", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                sink.imageOldLayoutBefore("hand_blit_general", EngineGraphResource.OUT_DEPTH));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("hand_blit_general", EngineGraphResource.OUT_DEPTH));
    }

    @Test
    void pushDescriptorScratchStoresPerBindingImageLayouts() {
        PushDescriptorWriter.DescriptorScratch scratch =
                PushDescriptorWriter.scratch()
                        .sampler(11L, 21L, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                        .sampler(12L, 22L, VK10.VK_IMAGE_LAYOUT_GENERAL);
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, scratch.samplerLayout(0));
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, scratch.samplerLayout(1));
    }

    @Test
    void frameExecutorDrivesWorldAndHandSubFramesViaRenderGraphCommandSink() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        VulkanFrameExecutor.executeWorldWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, true, true, false),
                        false,
                        target),
                sink);
        assertEquals(
                List.of(
                        "world_pre_transfer",
                        "world_clear",
                        "phase1_quad_setup",
                        "phase1_quad_setup_general",
                        "phase1_quad_setup_dynamic",
                        "phase1_tile_prefix_sum",
                        "phase1_tile_scatter",
                        "phase1_raster_micro_cutout",
                        "phase1_raster_larrabee",
                        "phase1_raster_larrabee_cutout",
                        "phase1_hiz_build_a",
                        "phase1_hiz_build_b",
                        "phase2_transfer",
                        "phase2_quad_setup",
                        "phase2_quad_setup_general",
                        "phase2_tile_prefix_sum",
                        "phase2_tile_scatter",
                        "phase2_raster_micro_cutout",
                        "phase2_raster_larrabee",
                        "phase2_raster_larrabee_cutout",
                        "phase2_hiz_build_a",
                        "phase2_hiz_build_b",
                        "tile_classify",
                        "blit_voxel",
                        "blit_general",
                        "env_sky_clouds",
                        "raster_translucent"),
                sink.executedPasses());
        assertTrue(sink.fastClearedOutput());
        assertTrue(sink.phase2Transferred());

        sink.reset();
        VulkanFrameExecutor.executeHandWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        8,
                        4,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 8),
                        true,
                        target),
                sink);
        assertEquals(
                List.of(
                        "hand_pre_transfer",
                        "hand_clear",
                        "hand_quad_setup_dynamic",
                        "hand_tile_prefix_sum",
                        "hand_tile_scatter",
                        "hand_raster_larrabee",
                        "hand_raster_larrabee_cutout",
                        "hand_blit_general",
                        "hand_raster_translucent"),
                sink.executedPasses());
        assertTrue(sink.recordedTimestampPasses().contains(GpuPassId.HAND_SUBFRAME));
        assertTrue(FrameDispatchRequest.class.isRecord());
        assertTrue(HandSubFrameRequest.class.isRecord());

        // Migrated Phase 1 direct & Phase 2 indirect offset assertions (16x16 -> hiZMipCount = 5)
        RenderGraphExecutor exec16 = new RenderGraphExecutor(16, 16, false);
        sink.reset();
        VulkanFrameExecutor.executeWorldWithSink(
                exec16,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 0, true, false, false),
                        false,
                        target),
                sink);
        List<Long> indirectOffsets =
                sink.commands().stream()
                        .filter(c -> "DISPATCH_INDIRECT".equals(c.type()))
                        .map(RecordingRenderGraphCommandSink.RecordedCommand::arg1)
                        .toList();
        assertTrue(indirectOffsets.contains(48L)); // Phase 2 quad_setup & quad_setup_general
        assertTrue(indirectOffsets.contains(160L)); // Phase 2 tile_prefix_sum (5 + 5) * 16
        assertTrue(indirectOffsets.contains(32L)); // tile_scatter
        assertTrue(indirectOffsets.contains(0L)); // raster_larrabee
        assertTrue(indirectOffsets.contains(144L)); // raster_larrabee_cutout (4 + 5) * 16
    }

    @Test
    void phase2TransferAndQuadSetupEmitExactTransferAndDrawIndirectSync2Barriers() {
        RenderGraph graph = ProductionRenderGraphBuilder.buildWorldGraph(1920, 1080, false);
        RenderGraph.CompiledRenderGraph compiled = graph.compile(1920, 1080);

        // Coalesced intra-pass modes must preserve TRANSFER for SETUP_COUNT_BUF and DRAW_INDIRECT
        // for INDIRECT_ARGS
        RenderPassSpec phase2Transfer = findPass(compiled, "phase2_transfer");
        assertEquals(
                ResourceAccessMode.READ_WRITE_TRANSFER,
                BarrierPlanner.coalescePassUsages(phase2Transfer.usages())
                        .get(EngineGraphResource.SETUP_COUNT_BUF.resourceName()));

        RenderPassSpec phase2PrefixSum = findPass(compiled, "phase2_tile_prefix_sum");
        ResourceAccessMode prefixIndirectMode =
                BarrierPlanner.coalescePassUsages(phase2PrefixSum.usages())
                        .get(EngineGraphResource.INDIRECT_ARGS.resourceName());
        assertEquals(ResourceAccessMode.READ_INDIRECT_WRITE_STORAGE, prefixIndirectMode);
        assertTrue(
                (prefixIndirectMode.stageMask() & VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT)
                        != 0L);
        assertTrue(
                (prefixIndirectMode.accessMask() & VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT)
                        != 0L);

        // Runtime execution emits TRANSFER -> DRAW_INDIRECT on INDIRECT_ARGS and
        // TRANSFER -> COMPUTE on SETUP_COUNT_BUF before phase2_quad_setup.
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, true, true, false),
                        false,
                        target),
                sink);

        RecordingRenderGraphCommandSink.RecordedBufferBarrier setupPreTransfer =
                sink.findBufferBarrier("phase2_transfer", EngineGraphResource.SETUP_COUNT_BUF);
        assertEquals(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, setupPreTransfer.dstStageMask());
        assertEquals(
                VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                setupPreTransfer.dstAccessMask());

        RecordingRenderGraphCommandSink.RecordedBufferBarrier indirectPostTransfer =
                sink.findBufferBarrier("phase2_quad_setup", EngineGraphResource.INDIRECT_ARGS);
        assertEquals(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, indirectPostTransfer.srcStageMask());
        assertEquals(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT, indirectPostTransfer.srcAccessMask());
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT, indirectPostTransfer.dstStageMask());
        assertEquals(
                VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT, indirectPostTransfer.dstAccessMask());

        RecordingRenderGraphCommandSink.RecordedBufferBarrier setupPostTransfer =
                sink.findBufferBarrier("phase2_quad_setup", EngineGraphResource.SETUP_COUNT_BUF);
        assertEquals(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, setupPostTransfer.srcStageMask());
        assertEquals(
                VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                setupPostTransfer.srcAccessMask());
        assertEquals(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, setupPostTransfer.dstStageMask());

        RecordingRenderGraphCommandSink.RecordedBufferBarrier uFramePostTransfer =
                sink.findBufferBarrier("phase2_quad_setup", EngineGraphResource.U_FRAME);
        assertEquals(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, uFramePostTransfer.srcStageMask());
        assertEquals(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT, uFramePostTransfer.srcAccessMask());
        assertEquals(
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, uFramePostTransfer.dstStageMask());
    }

    @Test
    void worldGraphBindsSectionVisibleBitsAtSlot7InSet0AndRemovesDeadTranslucentHiZ() {
        assertEquals(7, EngineGraphResource.SECTION_VISIBLE_BITS.set0Binding());
        assertEquals(
                EngineGraphResource.SECTION_VISIBLE_BITS, EngineGraphResource.bySet0Binding(7));

        RenderGraph world = ProductionRenderGraphBuilder.buildWorldGraph(1920, 1080, false);
        RenderGraph.CompiledRenderGraph compiled = world.compile(1920, 1080);

        RenderPassSpec translucent = findPass(compiled, "raster_translucent");
        assertFalse(
                BarrierPlanner.coalescePassUsages(translucent.usages())
                        .containsKey(EngineGraphResource.HIZ_PYRAMID.resourceName()),
                "raster_translucent must not declare dead hiZSampler / hizPyramid dependency");

        RenderGraph hand = ProductionRenderGraphBuilder.buildHandSubGraph(1920, 1080, false);
        RenderGraph.CompiledRenderGraph compiledHand = hand.compile(1920, 1080);
        RenderPassSpec handTranslucent = findPass(compiledHand, "hand_raster_translucent");
        assertFalse(
                BarrierPlanner.coalescePassUsages(handTranslucent.usages())
                        .containsKey(EngineGraphResource.HIZ_PYRAMID.resourceName()),
                "hand_raster_translucent must not declare dead hiZSampler / hizPyramid dependency");
    }

    @Test
    void
            handSubFrameEmitsOnlyHandSubframeTimestampAndGuardsPhase2QuadSetupAndBatchesOutputBarriers() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        // 1. Hand sub-frame must only emit HAND_SUBFRAME timestamps (never overwrite
        // TRANSFER/CLEAR/TRANSLUCENT)
        executor.executeHand(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        8,
                        0,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 8),
                        true,
                        target),
                sink);
        assertEquals(List.of(GpuPassId.HAND_SUBFRAME), sink.recordedTimestampPasses());
        assertEquals(1, sink.barrierCallCountBefore("present_transition"));

        // 2. runPhase2=false with hasStaticGeneralQuads=true must NOT run phase2_quad_setup_general
        // or emit PHASE2
        sink.reset();
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 0, false, false, false),
                        false,
                        target),
                sink);
        assertFalse(
                sink.executedPasses().contains("phase2_quad_setup_general"),
                "phase2_quad_setup_general must be skipped when runPhase2 == false");
        assertFalse(
                sink.recordedTimestampPasses().contains(GpuPassId.PHASE2),
                "GpuPassId.PHASE2 must not be emitted when runPhase2 == false");

        // 3. Multi-pass RASTER_LARRABEE and HIZ_BUILD spans wrap opaque+cutout and Hi-Z stage A+B
        // cleanly
        List<String> timeline = sink.timestampTimeline();
        int rasterBegin = timeline.indexOf("TS_BEGIN:RASTER_LARRABEE");
        int p1Opaque = timeline.indexOf("PASS:phase1_raster_larrabee");
        int p1Cutout = timeline.indexOf("PASS:phase1_raster_larrabee_cutout");
        int rasterEnd = timeline.indexOf("TS_END:RASTER_LARRABEE");
        assertTrue(
                rasterBegin >= 0
                        && rasterBegin < p1Opaque
                        && p1Opaque < p1Cutout
                        && p1Cutout < rasterEnd,
                "RASTER_LARRABEE span must wrap both phase1_raster_larrabee and phase1_raster_larrabee_cutout: "
                        + timeline);

        int hizBegin = timeline.indexOf("TS_BEGIN:HIZ_BUILD");
        int hizA = timeline.indexOf("PASS:phase1_hiz_build_a");
        int hizB = timeline.indexOf("PASS:phase1_hiz_build_b");
        int hizEnd = timeline.indexOf("TS_END:HIZ_BUILD");
        assertTrue(
                hizBegin > rasterEnd && hizBegin < hizA && hizA < hizB && hizB < hizEnd,
                "HIZ_BUILD span must wrap both phase1_hiz_build_a and phase1_hiz_build_b: "
                        + timeline);

        // 4. world_pre_transfer (1 buffer publish + 1 batched 2-image transition = 2 calls) and
        // present_transition (1 batched 2-image call)
        assertEquals(
                2,
                sink.barrierCallCountBefore("world_pre_transfer"),
                "world_pre_transfer must batch OUT_COLOR+OUT_DEPTH fast-clear transition into a single barrier call");
        assertEquals(
                1,
                sink.barrierCallCountBefore("present_transition"),
                "present_transition must batch OUT_COLOR+OUT_DEPTH final transition into a single barrier call");
        assertEquals(
                2,
                sink.barrierCountBefore("present_transition"),
                "present_transition must emit 2 image barriers inside the single call");
    }

    @Test
    void vanillaSolidSeedSkipsFastClearSeedsBeforeBlitAndPreservesZeroBarrierBlitChain() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        // 1. Fast path (hasVanillaSolidSeed=false): seed_vanilla_solid skipped (zero timestamp
        // overhead), fastClear runs.
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, false, true, false),
                        false,
                        target),
                sink);
        assertFalse(sink.executedPasses().contains("seed_vanilla_solid"));
        assertFalse(sink.recordedTimestampPasses().contains(GpuPassId.SEED_VANILLA_SOLID));
        assertTrue(sink.fastClearedOutput());
        assertEquals(0, sink.barrierCountBefore("blit_general"));

        // 2. Vanilla solid fallback active (End Portal / Gateway / custom solid BlockEntity):
        //    fastClear skipped, seed_vanilla_solid initializes OUT_COLOR & OUT_DEPTH right before
        // blit_voxel,
        //    and blit_voxel -> blit_general still executes with zero intermediate barrier.
        sink.reset();
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, false, true, true),
                        true,
                        target),
                sink);
        assertFalse(
                sink.fastClearedOutput(),
                "seed_vanilla_solid writes every pixel so fastClear must be skipped");
        int idxSeed = sink.executedPasses().indexOf("seed_vanilla_solid");
        int idxBlitVoxel = sink.executedPasses().indexOf("blit_voxel");
        int idxBlitGeneral = sink.executedPasses().indexOf("blit_general");
        int idxSky = sink.executedPasses().indexOf("env_sky_clouds");
        int idxTrans = sink.executedPasses().indexOf("raster_translucent");
        assertTrue(idxSeed > 0, "seed_vanilla_solid must execute when hasVanillaSolidSeed=true");
        assertEquals(
                idxSeed + 1,
                idxBlitVoxel,
                "seed_vanilla_solid must immediately precede blit_voxel");
        assertEquals(idxBlitVoxel + 1, idxBlitGeneral);
        assertTrue(idxSky > idxBlitGeneral && idxTrans > idxSky);
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                sink.imageOldLayoutBefore("seed_vanilla_solid", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("seed_vanilla_solid", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                sink.imageOldLayoutBefore("seed_vanilla_solid", EngineGraphResource.OUT_DEPTH));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("seed_vanilla_solid", EngineGraphResource.OUT_DEPTH));
        assertTrue(
                sink.recordedTimestampPasses().contains(GpuPassId.SEED_VANILLA_SOLID),
                "seed_vanilla_solid must emit GpuPassId.SEED_VANILLA_SOLID timestamps when active");
        assertTrue(
                sink.barrierCountBefore("blit_voxel") > 0,
                "blit_voxel must wait for seed_vanilla_solid writes to OUT_COLOR and OUT_DEPTH");
        assertEquals(
                0,
                sink.barrierCountBefore("blit_general"),
                "blit_voxel and blit_general must stay barrier-free concurrent via DISJOINT_STORAGE_READ_WRITE");
    }

    @Test
    void
            worldToHandSubFrameEmitsIntraCommandBufferSync2BarriersOnScratchBuffersWithoutVisBufferHazard() {
        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);

        // World -> unified ROI Hand path: shared scratch buffers synchronize against World,
        // while Prev visBufferRing slot is physically disjoint from World's Curr slot (zero
        // VIS_BUFFER barrier).
        sink.setVisBufferHandle(0x20000L);
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, true, true, false),
                        false,
                        target),
                sink);
        sink.reset();
        sink.setVisBufferHandle(0x20001L);
        executor.executeHand(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        0,
                        12,
                        4,
                        FramePassActivation.handMask(DebugViewMode.SHADED, 12),
                        true,
                        target),
                sink);

        assertTrue(sink.executedPasses().contains("hand_clear"));
        assertTrue(
                sink.findBufferBarrierOrNull("hand_clear", EngineGraphResource.VIS_BUFFER) == null,
                "hand_clear writes Prev visBufferRing slot and must not emit World -> Hand VIS_BUFFER barrier");
        RecordingRenderGraphCommandSink.RecordedBufferBarrier countsBar =
                sink.findBufferBarrier("hand_clear", EngineGraphResource.TILE_COUNTS);
        assertTrue(
                (countsBar.dstStageMask() & VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT) != 0L,
                "hand_clear must emit World -> COMPUTE_SHADER barrier on shared TILE_COUNTS");
        RecordingRenderGraphCommandSink.RecordedBufferBarrier indirectBar =
                sink.findBufferBarrier("hand_clear", EngineGraphResource.INDIRECT_ARGS);
        assertTrue(
                (indirectBar.dstStageMask() & VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT) != 0L,
                "hand_clear must emit World -> COMPUTE_SHADER barrier on shared INDIRECT_ARGS");
    }

    @Test
    void bufferReadbackPreBarrierClearsConcurrentModeSoSubsequentAtomicWriteSynchronizesWar() {
        RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        int[] ord = {EngineGraphResource.RASTER_QUADS.ordinal()};
        ResourceAccessMode[] mode = {ResourceAccessMode.CONCURRENT_ATOMIC_WRITE};

        tracker.beginFrame(false);
        tracker.prepareAndEmit(sink, handles, ord, mode, 1);
        sink.reset();

        assertTrue(
                tracker.emitBufferReadbackPreBarrier(
                        sink, handles, EngineGraphResource.RASTER_QUADS));
        assertTrue(
                tracker.prepareAndEmit(sink, handles, ord, mode, 1),
                "Subsequent CONCURRENT_ATOMIC_WRITE after TRANSFER_READ must NOT elide WAR barrier");
    }

    private static void assertIndirectOffset(
            RenderGraph.CompiledRenderGraph compiled,
            String passId,
            int hiZMipCount,
            long expectedOffset) {
        RenderPassSpec pass = findPass(compiled, passId);
        long actual =
                switch (pass.dispatchRule()) {
                    case DispatchRule.Indirect ind -> ind.byteOffset();
                    case DispatchRule.ViewportIndirect vind -> vind.byteOffset(hiZMipCount);
                    default ->
                            throw new AssertionError(
                                    "Expected indirect dispatch rule for "
                                            + passId
                                            + ", got "
                                            + pass.dispatchRule());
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
