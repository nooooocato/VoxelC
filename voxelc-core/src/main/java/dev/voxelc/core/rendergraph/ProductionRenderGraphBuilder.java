package dev.voxelc.core.rendergraph;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;

/**
 * Builds VoxelC's declarative production {@link RenderGraph}s for the World frame (Pre-Transfer,
 * Clear, Phase 1 Setup/Bin/Raster/Merged-SPD-HiZ, {@link RenderStageId#HIZ_PHASE2}, Blit,
 * Sky/Clouds, Translucent) and the reusable First-Person Hand sub-frame.
 *
 * <p>Both read AND write {@link ResourceUsage}s are derived automatically from {@link
 * ComputePassId#descriptorPlan()} (typed {@link EngineGraphResource} + {@link ResourceAccessMode}),
 * and every pass carries its declarative {@link RenderPassSpec.ExecutionKind}, {@link
 * RenderPassSpec.PassCondition}, {@link RenderPassSpec.PushConstantBinding}, and {@link GpuPassId}
 * timestamp brackets.
 */
public final class ProductionRenderGraphBuilder {

    /** Indirect slot indices in {@code indirectArgs} matching Spec Section 2.8. */
    public static final int INDIRECT_SLOT_RASTER_LARRABEE = 0;

    public static final int INDIRECT_SLOT_RASTER_TRANSLUCENT = 1;
    public static final int INDIRECT_SLOT_TILE_SCATTER = 2;
    public static final int INDIRECT_SLOT_HIZ_RESURRECT = 3;
    public static final int INDIRECT_SLOT_HIZ_STAGE_A = 4;
    public static final int INDIRECT_SLOT_HIZ_STAGE_B = 5;

    private static final List<ResourceUsage> INDIRECT_ARGS_READ =
            List.of(
                    ResourceUsage.of(
                            EngineGraphResource.INDIRECT_ARGS,
                            ResourceAccessMode.READ_INDIRECT_ARGS));

    private ProductionRenderGraphBuilder() {}

    /**
     * Builds the full World {@link RenderGraph} for the given viewport dimensions and storage
     * strategy.
     */
    public static RenderGraph buildWorldGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);
        int hiZMips = sizing.hiZMipCount();

        graph.addPass(preTransferPass("world_pre_transfer", GpuPassId.TRANSFER, false));
        graph.addPass(
                fromComputePass(
                        "world_clear",
                        RenderStageId.PREPARE,
                        HookPoint.REPLACE,
                        10,
                        false,
                        new DispatchRule.VisBufferClear(usesStorageImage),
                        ComputePassId.CLEAR,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.CLEAR,
                        null,
                        List.of()));

        // Phase 1: Geometry Setup & Tile Binning
        graph.addPass(
                fromComputePass(
                        "phase1_quad_setup",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        10,
                        false,
                        DispatchRule.SectionSlots.INSTANCE,
                        ComputePassId.QUAD_SETUP,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.QUAD_SETUP,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "phase1_quad_setup_general",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        20,
                        false,
                        DispatchRule.SectionSlots.INSTANCE,
                        ComputePassId.QUAD_SETUP_GENERAL,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.QUAD_SETUP_GENERAL,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "phase1_quad_setup_dynamic",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        30,
                        false,
                        DispatchRule.DynamicQuads64.INSTANCE,
                        ComputePassId.QUAD_SETUP_DYNAMIC,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                        GpuPassId.QUAD_SETUP_DYNAMIC,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "phase1_tile_prefix_sum",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        40,
                        false,
                        new DispatchRule.Custom(2, 1, 1),
                        ComputePassId.TILE_PREFIX_SUM,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.TILE_PREFIX_SUM,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "phase1_tile_scatter",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        50,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER),
                        ComputePassId.TILE_SCATTER,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.TILE_SCATTER,
                        null,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase1_raster_micro_cutout",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        55,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.RASTER_MICRO_CUTOUT),
                        ComputePassId.RASTER_MICRO_CUTOUT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.RASTER_MICRO_CUTOUT,
                        null,
                        INDIRECT_ARGS_READ));

        // Phase 1: Larrabee Rasterization + Merged-SPD Hi-Z Build
        graph.addPass(
                fromComputePass(
                        "phase1_raster_larrabee",
                        RenderStageId.LARRABEE_VBUFFER,
                        HookPoint.REPLACE,
                        10,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE),
                        ComputePassId.RASTER_LARRABEE,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.RASTER_LARRABEE,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase1_raster_larrabee_cutout",
                        RenderStageId.LARRABEE_VBUFFER,
                        HookPoint.REPLACE,
                        20,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                        ComputePassId.RASTER_LARRABEE_CUTOUT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.RASTER_LARRABEE,
                        INDIRECT_ARGS_READ));
        addMergedSpdHiZPasses(
                graph,
                RenderStageId.LARRABEE_VBUFFER,
                30,
                35,
                "phase1_",
                false,
                hiZMips,
                RenderPassSpec.PassCondition.ALWAYS,
                GpuPassId.HIZ_BUILD);

        // Phase 2: Dedicated RenderStageId.HIZ_PHASE2 (priorities 10..90)
        graph.addPass(phase2TransferPass("phase2_transfer", 10));
        graph.addPass(
                fromComputePass(
                        "phase2_quad_setup",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        20,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT),
                        ComputePassId.QUAD_SETUP,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_quad_setup_general",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        30,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT),
                        ComputePassId.QUAD_SETUP_GENERAL,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_tile_prefix_sum",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        40,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.PHASE2_TILE_PREFIX_SUM),
                        ComputePassId.TILE_PREFIX_SUM,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_tile_scatter",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        50,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER),
                        ComputePassId.TILE_SCATTER,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_raster_micro_cutout",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        55,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.RASTER_MICRO_CUTOUT),
                        ComputePassId.RASTER_MICRO_CUTOUT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_raster_larrabee",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        60,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE),
                        ComputePassId.RASTER_LARRABEE,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "phase2_raster_larrabee_cutout",
                        RenderStageId.HIZ_PHASE2,
                        HookPoint.REPLACE,
                        70,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                        ComputePassId.RASTER_LARRABEE_CUTOUT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        GpuPassId.PHASE2,
                        INDIRECT_ARGS_READ));
        addMergedSpdHiZPasses(
                graph,
                RenderStageId.HIZ_PHASE2,
                80,
                90,
                "phase2_",
                true,
                hiZMips,
                RenderPassSpec.PassCondition.ALWAYS,
                GpuPassId.PHASE2);

        // 8x8 Tile Classification, Shading, Sky/Clouds, and Translucent
        graph.addPass(
                fromComputePass(
                        "tile_classify",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        2,
                        true,
                        DispatchRule.FullScreen8x8.INSTANCE,
                        ComputePassId.TILE_CLASSIFY,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.TILE_CLASSIFY,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "seed_vanilla_solid",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        5,
                        true,
                        DispatchRule.FullScreen8x8.INSTANCE,
                        ComputePassId.SEED_VANILLA_SOLID,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.SEED_VANILLA_SOLID,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "blit_voxel",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        10,
                        true,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.BLIT_VOXEL),
                        ComputePassId.BLIT_VOXEL,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.BLIT_VOXEL,
                        null,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "blit_general",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        20,
                        true,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.BLIT_GENERAL),
                        ComputePassId.BLIT_GENERAL,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.BLIT_GENERAL,
                        null,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "debug_blit",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        30,
                        true,
                        DispatchRule.FullScreen8x8.INSTANCE,
                        ComputePassId.DEBUG_BLIT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.DEBUG_BLIT,
                        null,
                        List.of()));

        graph.addPass(
                fromComputePass(
                        "env_sky_clouds",
                        RenderStageId.DEFERRED_LIGHTING,
                        HookPoint.REPLACE,
                        10,
                        true,
                        DispatchRule.FullScreen8x8.INSTANCE,
                        ComputePassId.ENV_SKY_CLOUDS,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.ENV_SKY_CLOUDS,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "raster_translucent",
                        RenderStageId.TRANSLUCENT,
                        HookPoint.REPLACE,
                        10,
                        true,
                        new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_TRANSLUCENT),
                        ComputePassId.RASTER_TRANSLUCENT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        GpuPassId.TRANSLUCENT,
                        null,
                        INDIRECT_ARGS_READ));
        return graph;
    }

    /**
     * Builds the reusable ROI-scoped First-Person Hand sub-frame {@link RenderGraph} sharing the
     * exact same declarative pass specifications as the World pipeline while constraining {@code
     * hand_clear}, {@code hand_blit_general}, {@code hand_debug_blit}, and {@code
     * hand_raster_translucent} strictly to {@link HandTileRoi} inside the {@code Prev} slot of
     * {@code visBufferRing}.
     */
    public static RenderGraph buildHandSubGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);

        graph.addPass(preTransferPass("hand_pre_transfer", null, true));
        graph.addPass(
                fromComputePass(
                        "hand_clear",
                        RenderStageId.PREPARE,
                        HookPoint.REPLACE,
                        10,
                        false,
                        DispatchRule.HandRoiClear.INSTANCE,
                        ComputePassId.CLEAR,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        List.of()));

        graph.addPass(
                fromComputePass(
                        "hand_quad_setup_dynamic",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        10,
                        false,
                        DispatchRule.DynamicQuads64.INSTANCE,
                        ComputePassId.QUAD_SETUP_DYNAMIC,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                        null,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "hand_tile_prefix_sum",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        20,
                        false,
                        new DispatchRule.Custom(2, 1, 1),
                        ComputePassId.TILE_PREFIX_SUM,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "hand_tile_scatter",
                        RenderStageId.GEOMETRY_SETUP_BIN,
                        HookPoint.REPLACE,
                        30,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER),
                        ComputePassId.TILE_SCATTER,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        INDIRECT_ARGS_READ));

        graph.addPass(
                fromComputePass(
                        "hand_raster_larrabee",
                        RenderStageId.LARRABEE_VBUFFER,
                        HookPoint.REPLACE,
                        10,
                        false,
                        new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE),
                        ComputePassId.RASTER_LARRABEE,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        INDIRECT_ARGS_READ));
        graph.addPass(
                fromComputePass(
                        "hand_raster_larrabee_cutout",
                        RenderStageId.LARRABEE_VBUFFER,
                        HookPoint.REPLACE,
                        20,
                        false,
                        new DispatchRule.ViewportIndirect(
                                DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                        ComputePassId.RASTER_LARRABEE_CUTOUT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        INDIRECT_ARGS_READ));

        graph.addPass(
                fromComputePass(
                        "hand_blit_general",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        10,
                        true,
                        DispatchRule.HandRoi8x8.INSTANCE,
                        ComputePassId.BLIT_GENERAL,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "hand_debug_blit",
                        RenderStageId.GBUFFER_RESOLVE,
                        HookPoint.REPLACE,
                        20,
                        true,
                        DispatchRule.HandRoi8x8.INSTANCE,
                        ComputePassId.DEBUG_BLIT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        List.of()));
        graph.addPass(
                fromComputePass(
                        "hand_raster_translucent",
                        RenderStageId.TRANSLUCENT,
                        HookPoint.REPLACE,
                        10,
                        true,
                        new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_TRANSLUCENT),
                        ComputePassId.RASTER_TRANSLUCENT,
                        RenderPassSpec.PassCondition.ALWAYS,
                        RenderPassSpec.PushConstantBinding.NONE,
                        null,
                        null,
                        INDIRECT_ARGS_READ));
        return graph;
    }

    private static RenderGraph registerEngineResourceSpecs(
            RenderGraph graph, ViewportSizing sizing) {
        for (EngineGraphResource res : EngineGraphResource.values()) {
            graph.registerResourceSpec(res.toSpec(sizing));
        }
        return graph;
    }

    private static void addMergedSpdHiZPasses(
            RenderGraph graph,
            RenderStageId stage,
            int stageAPriority,
            int stageBPriority,
            String prefix,
            boolean indirect,
            int hiZMips,
            RenderPassSpec.PassCondition condition,
            GpuPassId groupTs) {
        List<ResourceUsage> extra = indirect ? INDIRECT_ARGS_READ : List.of();
        DispatchRule stageARule =
                indirect
                        ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_A)
                        : DispatchRule.HiZStageA16x16.INSTANCE;
        graph.addPass(
                fromComputePass(
                        prefix + "hiz_build_a",
                        stage,
                        HookPoint.REPLACE,
                        stageAPriority,
                        true,
                        stageARule,
                        ComputePassId.HIZ_BUILD_PASS_A,
                        condition,
                        RenderPassSpec.PushConstantBinding.HIZ_STAGE_A,
                        null,
                        groupTs,
                        extra));

        if (hiZMips > 5) {
            DispatchRule stageBRule =
                    indirect
                            ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_B)
                            : new DispatchRule.Custom(1, 1, 1);
            graph.addPass(
                    fromComputePass(
                            prefix + "hiz_build_b",
                            stage,
                            HookPoint.REPLACE,
                            stageBPriority,
                            true,
                            stageBRule,
                            ComputePassId.HIZ_BUILD_PASS_B,
                            condition,
                            RenderPassSpec.PushConstantBinding.HIZ_STAGE_B,
                            null,
                            groupTs,
                            extra));
        }
    }

    private static RenderPassSpec preTransferPass(String id, GpuPassId tsPass, boolean isHand) {
        List<ResourceUsage> usages = new ArrayList<>();
        for (EngineGraphResource res : EngineGraphResource.values()) {
            switch (res.storageClass()) {
                case FRAME_RING, ARENA_POOL, OUTPUT_TARGET ->
                        usages.add(ResourceUsage.of(res, ResourceAccessMode.WRITE_TRANSFER));
                default -> {}
            }
        }
        usages.add(
                ResourceUsage.of(
                        EngineGraphResource.DYNAMIC_GENERAL_QUADS,
                        ResourceAccessMode.WRITE_TRANSFER));
        usages.add(
                ResourceUsage.of(
                        EngineGraphResource.OCCLUDED_LIST, ResourceAccessMode.WRITE_TRANSFER));
        if (!isHand) {
            usages.add(
                    ResourceUsage.of(
                            EngineGraphResource.SECTION_VISIBLE_BITS,
                            ResourceAccessMode.WRITE_TRANSFER));
        }
        return new RenderPassSpec(
                id,
                RenderStageId.PREPARE,
                HookPoint.BEFORE,
                0,
                true,
                true,
                DispatchRule.Transfer.INSTANCE,
                usages,
                RenderPassSpec.ExecutionKind.PRE_TRANSFER,
                RenderPassSpec.PassCondition.ALWAYS,
                RenderPassSpec.PushConstantBinding.NONE,
                null,
                tsPass,
                null);
    }

    private static RenderPassSpec phase2TransferPass(String id, int priority) {
        List<ResourceUsage> usages =
                List.of(
                        ResourceUsage.of(
                                EngineGraphResource.SETUP_COUNT_BUF,
                                ResourceAccessMode.READ_TRANSFER),
                        ResourceUsage.of(
                                EngineGraphResource.SETUP_COUNT_BUF,
                                ResourceAccessMode.WRITE_TRANSFER),
                        ResourceUsage.of(
                                EngineGraphResource.TILE_COUNTS, ResourceAccessMode.WRITE_TRANSFER),
                        ResourceUsage.of(
                                EngineGraphResource.U_FRAME, ResourceAccessMode.WRITE_TRANSFER),
                        ResourceUsage.of(
                                EngineGraphResource.INDIRECT_ARGS,
                                ResourceAccessMode.WRITE_TRANSFER));
        return new RenderPassSpec(
                id,
                RenderStageId.HIZ_PHASE2,
                HookPoint.REPLACE,
                priority,
                true,
                false,
                DispatchRule.Transfer.INSTANCE,
                usages,
                RenderPassSpec.ExecutionKind.PHASE2_TRANSFER,
                RenderPassSpec.PassCondition.ALWAYS,
                RenderPassSpec.PushConstantBinding.NONE,
                null,
                null,
                GpuPassId.PHASE2);
    }

    /**
     * Auto-derives Set 1 read and write {@link ResourceUsage}s directly from {@link
     * ComputePassId#descriptorPlan()}, plus Set 0 {@link EngineGraphResource#U_FRAME} read tracking
     * (so {@code phase2_transfer -> phase2_quad_setup} emits the exact Sync2 barrier) and any
     * indirect dispatch argument reads.
     */
    public static RenderPassSpec fromComputePass(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            boolean hasSideEffect,
            DispatchRule rule,
            ComputePassId passId,
            RenderPassSpec.PassCondition condition,
            RenderPassSpec.PushConstantBinding pushConstantBinding,
            GpuPassId tsPass,
            GpuPassId groupTsPass,
            List<ResourceUsage> extraUsages) {
        Objects.requireNonNull(passId, "passId");
        DescriptorPlan plan = passId.descriptorPlan();
        boolean readsFrameUniforms =
                passId != ComputePassId.HIZ_BUILD_PASS_A
                        && passId != ComputePassId.HIZ_BUILD_PASS_B;
        boolean readsSkyCloudUniforms =
                passId == ComputePassId.BLIT_VOXEL || passId == ComputePassId.ENV_SKY_CLOUDS;
        boolean writesSectionVisibleBits =
                passId == ComputePassId.QUAD_SETUP || passId == ComputePassId.QUAD_SETUP_GENERAL;
        List<ResourceUsage> usages =
                new ArrayList<>(
                        plan.totalBindings()
                                + extraUsages.size()
                                + (readsFrameUniforms ? 1 : 0)
                                + (readsSkyCloudUniforms ? 1 : 0)
                                + (writesSectionVisibleBits ? 1 : 0));
        if (readsFrameUniforms) {
            ResourceAccessMode frameReadMode =
                    EngineGraphResource.U_FRAME.set0VkDescriptorType()
                                    == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                            ? ResourceAccessMode.READ_UNIFORM
                            : ResourceAccessMode.READ_STORAGE_AND_UNIFORM;
            usages.add(ResourceUsage.of(EngineGraphResource.U_FRAME, frameReadMode));
        }
        if (readsSkyCloudUniforms) {
            ResourceAccessMode skyReadMode =
                    EngineGraphResource.U_SKY_CLOUD.set0VkDescriptorType()
                                    == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                            ? ResourceAccessMode.READ_UNIFORM
                            : ResourceAccessMode.READ_STORAGE_AND_UNIFORM;
            usages.add(ResourceUsage.of(EngineGraphResource.U_SKY_CLOUD, skyReadMode));
        }
        if (writesSectionVisibleBits) {
            usages.add(
                    ResourceUsage.of(
                            EngineGraphResource.SECTION_VISIBLE_BITS,
                            ResourceAccessMode.CONCURRENT_ATOMIC_WRITE));
        }
        usages.addAll(extraUsages);
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            usages.add(ResourceUsage.of(binding.resource(), binding.accessMode()));
        }
        return new RenderPassSpec(
                id,
                stage,
                hookPoint,
                priority,
                true,
                hasSideEffect,
                rule,
                usages,
                RenderPassSpec.ExecutionKind.COMPUTE,
                condition,
                pushConstantBinding,
                passId,
                tsPass,
                groupTsPass);
    }
}
