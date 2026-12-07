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

/**
 * Builds VoxelC's declarative production {@link RenderGraph}s for the World frame
 * (Pre-Transfer, Clear, Phase 1 Setup/Bin/Raster/Merged-SPD-HiZ, {@link RenderStageId#HIZ_PHASE2},
 * Blit, Sky/Clouds, Translucent) and the reusable First-Person Hand sub-frame.
 *
 * <p>Both read AND write {@link ResourceUsage}s are derived automatically from
 * {@link ComputePassId#descriptorPlan()} (typed {@link EngineGraphResource} +
 * {@link ResourceAccessMode}), and every pass carries its declarative {@link RenderPassSpec.ExecutionKind},
 * {@link RenderPassSpec.PassCondition}, {@link RenderPassSpec.PushConstantBinding}, and
 * {@link GpuPassId} timestamp brackets.
 */
public final class ProductionRenderGraphBuilder {

    /** Maximum Stream 2 hand quad count handled by the 2-pass {@link #buildHandFastSubGraph} fast-path. */
    public static final int HAND_FAST_MAX_QUADS = 256;

    /** Indirect slot indices in {@code indirectArgs} matching Spec Section 2.8. */
    public static final int INDIRECT_SLOT_RASTER_LARRABEE = 0;
    public static final int INDIRECT_SLOT_RASTER_TRANSLUCENT = 1;
    public static final int INDIRECT_SLOT_TILE_SCATTER = 2;
    public static final int INDIRECT_SLOT_HIZ_RESURRECT = 3;
    public static final int INDIRECT_SLOT_HIZ_STAGE_A = 4;
    public static final int INDIRECT_SLOT_HIZ_STAGE_B = 5;

    private static final RenderPassSpec.PassCondition IF_STATIC_GENERAL =
            (p, _) -> p.hasStaticGeneralQuads();
    private static final RenderPassSpec.PassCondition IF_DYNAMIC =
            (p, _) -> p.dynamicQuadCount() > 0;
    private static final RenderPassSpec.PassCondition IF_PHASE2 =
            (p, _) -> p.runPhase2();
    private static final RenderPassSpec.PassCondition IF_PHASE2_AND_STATIC_GENERAL =
            (p, _) -> p.runPhase2() && p.hasStaticGeneralQuads();
    private static final RenderPassSpec.PassCondition IF_WORLD_SHADED =
            (p, isHand) -> !isHand && p.mode().isShaded();
    private static final RenderPassSpec.PassCondition IF_VANILLA_SOLID_SEED =
            (p, isHand) -> !isHand && p.mode().isShaded() && p.hasVanillaSolidSeed();
    private static final RenderPassSpec.PassCondition IF_BLIT_GENERAL =
            (p, isHand) -> p.mode().isShaded()
                    && (isHand || p.hasStaticGeneralQuads() || p.dynamicQuadCount() > 0);
    private static final RenderPassSpec.PassCondition IF_DEBUG_OVERLAY =
            (p, _) -> !p.mode().isShaded() && p.mode().isOverlay();
    private static final RenderPassSpec.PassCondition IF_SKY_CLOUDS =
            (p, isHand) -> !isHand && p.mode().isShaded() && p.dispatchSkyClouds();
    private static final RenderPassSpec.PassCondition IF_TRANSLUCENT =
            (p, _) -> p.mode().dispatchesTranslucent();

    private static final List<ResourceUsage> INDIRECT_ARGS_READ = List.of(
            ResourceUsage.of(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.READ_INDIRECT_ARGS));

    private ProductionRenderGraphBuilder() {
    }

    /**
     * Builds the full World {@link RenderGraph} for the given viewport dimensions and storage strategy.
     */
    public static RenderGraph buildWorldGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);
        int hiZMips = sizing.hiZMipCount();

        graph.addPass(preTransferPass("world_pre_transfer", GpuPassId.TRANSFER));
        graph.addPass(fromComputePass("world_clear", RenderStageId.PREPARE, HookPoint.REPLACE, 10, false,
                new DispatchRule.VisBufferClear(usesStorageImage), ComputePassId.CLEAR,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.CLEAR, null, List.of()));

        // Phase 1: Geometry Setup & Tile Binning
        graph.addPass(fromComputePass("phase1_quad_setup", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 10,
                false, DispatchRule.SectionSlots.INSTANCE, ComputePassId.QUAD_SETUP,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.QUAD_SETUP, null, List.of()));
        graph.addPass(fromComputePass("phase1_quad_setup_general", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 20,
                false, DispatchRule.SectionSlots.INSTANCE, ComputePassId.QUAD_SETUP_GENERAL,
                IF_STATIC_GENERAL, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.QUAD_SETUP_GENERAL, null, List.of()));
        graph.addPass(fromComputePass("phase1_quad_setup_dynamic", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 30,
                false, DispatchRule.DynamicQuads64.INSTANCE, ComputePassId.QUAD_SETUP_DYNAMIC,
                IF_DYNAMIC, RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                GpuPassId.QUAD_SETUP_DYNAMIC, null, List.of()));
        graph.addPass(fromComputePass("phase1_tile_prefix_sum", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 40,
                false, new DispatchRule.Custom(2, 1, 1), ComputePassId.TILE_PREFIX_SUM,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.TILE_PREFIX_SUM, null, List.of()));
        graph.addPass(fromComputePass("phase1_tile_scatter", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 50,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER), ComputePassId.TILE_SCATTER,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.TILE_SCATTER, null, INDIRECT_ARGS_READ));

        // Phase 1: Larrabee Rasterization + Merged-SPD Hi-Z Build
        graph.addPass(fromComputePass("phase1_raster_larrabee", RenderStageId.LARRABEE_VBUFFER, HookPoint.REPLACE, 10,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), ComputePassId.RASTER_LARRABEE,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.RASTER_LARRABEE, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase1_raster_larrabee_cutout", RenderStageId.LARRABEE_VBUFFER, HookPoint.REPLACE, 20,
                false, new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                ComputePassId.RASTER_LARRABEE_CUTOUT,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.RASTER_LARRABEE, INDIRECT_ARGS_READ));
        addMergedSpdHiZPasses(graph, RenderStageId.LARRABEE_VBUFFER, 30, 35, "phase1_",
                false, hiZMips, RenderPassSpec.PassCondition.ALWAYS, GpuPassId.HIZ_BUILD);

        // Phase 2: Dedicated RenderStageId.HIZ_PHASE2 (priorities 10..90)
        graph.addPass(phase2TransferPass("phase2_transfer", 10));
        graph.addPass(fromComputePass("phase2_quad_setup", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 20,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT), ComputePassId.QUAD_SETUP,
                IF_PHASE2, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase2_quad_setup_general", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 30,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT), ComputePassId.QUAD_SETUP_GENERAL,
                IF_PHASE2_AND_STATIC_GENERAL, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase2_tile_prefix_sum", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 40,
                false, new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.PHASE2_TILE_PREFIX_SUM),
                ComputePassId.TILE_PREFIX_SUM,
                IF_PHASE2, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase2_tile_scatter", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 50,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER), ComputePassId.TILE_SCATTER,
                IF_PHASE2, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase2_raster_larrabee", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 60,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), ComputePassId.RASTER_LARRABEE,
                IF_PHASE2, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("phase2_raster_larrabee_cutout", RenderStageId.HIZ_PHASE2, HookPoint.REPLACE, 70,
                false, new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                ComputePassId.RASTER_LARRABEE_CUTOUT,
                IF_PHASE2, RenderPassSpec.PushConstantBinding.NONE,
                null, GpuPassId.PHASE2, INDIRECT_ARGS_READ));
        addMergedSpdHiZPasses(graph, RenderStageId.HIZ_PHASE2, 80, 90, "phase2_",
                true, hiZMips, IF_PHASE2, GpuPassId.PHASE2);

        // Shading, Sky/Clouds, and Translucent
        graph.addPass(fromComputePass("seed_vanilla_solid", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 5,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.SEED_VANILLA_SOLID,
                IF_VANILLA_SOLID_SEED, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.SEED_VANILLA_SOLID, null, List.of()));
        graph.addPass(fromComputePass("blit_voxel", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 10,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.BLIT_VOXEL,
                IF_WORLD_SHADED, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.BLIT_VOXEL, null, List.of()));
        graph.addPass(fromComputePass("blit_general", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 20,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.BLIT_GENERAL,
                IF_BLIT_GENERAL, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.BLIT_GENERAL, null, List.of()));
        graph.addPass(fromComputePass("debug_blit", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 30,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.DEBUG_BLIT,
                IF_DEBUG_OVERLAY, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.DEBUG_BLIT, null, List.of()));

        graph.addPass(fromComputePass("env_sky_clouds", RenderStageId.DEFERRED_LIGHTING, HookPoint.REPLACE, 10,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.ENV_SKY_CLOUDS,
                IF_SKY_CLOUDS, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.ENV_SKY_CLOUDS, null, List.of()));
        graph.addPass(fromComputePass("raster_translucent", RenderStageId.TRANSLUCENT, HookPoint.REPLACE, 10,
                true, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_TRANSLUCENT), ComputePassId.RASTER_TRANSLUCENT,
                IF_TRANSLUCENT, RenderPassSpec.PushConstantBinding.NONE,
                GpuPassId.TRANSLUCENT, null, INDIRECT_ARGS_READ));
        return graph;
    }

    /**
     * Builds the reusable First-Person Hand sub-frame {@link RenderGraph} sharing the exact same
     * declarative pass specifications as the World pipeline.
     */
    public static RenderGraph buildHandSubGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);

        graph.addPass(preTransferPass("hand_pre_transfer", null));
        graph.addPass(fromComputePass("hand_clear", RenderStageId.PREPARE, HookPoint.REPLACE, 10, false,
                new DispatchRule.VisBufferClear(usesStorageImage), ComputePassId.CLEAR,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, null, List.of()));

        graph.addPass(fromComputePass("hand_quad_setup_dynamic", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 10,
                false, DispatchRule.DynamicQuads64.INSTANCE, ComputePassId.QUAD_SETUP_DYNAMIC,
                IF_DYNAMIC, RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                null, null, List.of()));
        graph.addPass(fromComputePass("hand_tile_prefix_sum", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 20,
                false, new DispatchRule.Custom(2, 1, 1), ComputePassId.TILE_PREFIX_SUM,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, null, List.of()));
        graph.addPass(fromComputePass("hand_tile_scatter", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 30,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER), ComputePassId.TILE_SCATTER,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, null, INDIRECT_ARGS_READ));

        graph.addPass(fromComputePass("hand_raster_larrabee", RenderStageId.LARRABEE_VBUFFER, HookPoint.REPLACE, 10,
                false, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), ComputePassId.RASTER_LARRABEE,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, null, INDIRECT_ARGS_READ));
        graph.addPass(fromComputePass("hand_raster_larrabee_cutout", RenderStageId.LARRABEE_VBUFFER, HookPoint.REPLACE, 20,
                false, new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                ComputePassId.RASTER_LARRABEE_CUTOUT,
                RenderPassSpec.PassCondition.ALWAYS, RenderPassSpec.PushConstantBinding.NONE,
                null, null, INDIRECT_ARGS_READ));

        graph.addPass(fromComputePass("hand_blit_general", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 10,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.BLIT_GENERAL,
                IF_BLIT_GENERAL, RenderPassSpec.PushConstantBinding.NONE,
                null, null, List.of()));
        graph.addPass(fromComputePass("hand_debug_blit", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 20,
                true, DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.DEBUG_BLIT,
                IF_DEBUG_OVERLAY, RenderPassSpec.PushConstantBinding.NONE,
                null, null, List.of()));
        graph.addPass(fromComputePass("hand_raster_translucent", RenderStageId.TRANSLUCENT, HookPoint.REPLACE, 10,
                true, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_TRANSLUCENT), ComputePassId.RASTER_TRANSLUCENT,
                IF_TRANSLUCENT, RenderPassSpec.PushConstantBinding.NONE,
                null, null, INDIRECT_ARGS_READ));
        return graph;
    }

    /**
     * Builds the dedicated 2-pass First-Person Hand fast-path {@link RenderGraph} for shaded modes
     * with {@code dynamicQuadCount <= HAND_FAST_MAX_QUADS}, eliminating full-screen {@code uVisBuffer}
     * clear, {@code tile_prefix_sum}, {@code tile_scatter}, and full-screen {@code blit_general}.
     */
    public static RenderGraph buildHandFastSubGraph(int width, int height) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);

        graph.addPass(handFastPreTransferPass("hand_fast_pre_transfer"));
        graph.addPass(fromComputePass("hand_fast_setup", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 10,
                false, DispatchRule.DynamicQuads64.INSTANCE, ComputePassId.HAND_FAST_SETUP,
                IF_DYNAMIC, RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                null, null, List.of()));
        graph.addPass(fromComputePass("hand_fast_raster", RenderStageId.GBUFFER_RESOLVE, HookPoint.REPLACE, 10,
                true, new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), ComputePassId.HAND_FAST_RASTER,
                IF_DYNAMIC, RenderPassSpec.PushConstantBinding.DYNAMIC_QUADS,
                null, null, INDIRECT_ARGS_READ));
        return graph;
    }

    private static RenderGraph registerEngineResourceSpecs(RenderGraph graph, ViewportSizing sizing) {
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
            GpuPassId groupTs
    ) {
        List<ResourceUsage> extra = indirect ? INDIRECT_ARGS_READ : List.of();
        DispatchRule stageARule = indirect
                ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_A)
                : DispatchRule.HiZStageA16x16.INSTANCE;
        graph.addPass(fromComputePass(
                prefix + "hiz_build_a", stage, HookPoint.REPLACE, stageAPriority, true,
                stageARule, ComputePassId.HIZ_BUILD_PASS_A, condition, RenderPassSpec.PushConstantBinding.HIZ_STAGE_A,
                null, groupTs, extra));

        if (hiZMips > 5) {
            DispatchRule stageBRule = indirect
                    ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_B)
                    : new DispatchRule.Custom(1, 1, 1);
            graph.addPass(fromComputePass(
                    prefix + "hiz_build_b", stage, HookPoint.REPLACE, stageBPriority, true,
                    stageBRule, ComputePassId.HIZ_BUILD_PASS_B, condition, RenderPassSpec.PushConstantBinding.HIZ_STAGE_B,
                    null, groupTs, extra));
        }
    }

    private static RenderPassSpec preTransferPass(String id, GpuPassId tsPass) {
        List<ResourceUsage> usages = new ArrayList<>();
        for (EngineGraphResource res : EngineGraphResource.values()) {
            switch (res.storageClass()) {
                case FRAME_RING, ARENA_POOL, OUTPUT_TARGET ->
                        usages.add(ResourceUsage.of(res, ResourceAccessMode.WRITE_TRANSFER));
                default -> { }
            }
        }
        usages.add(ResourceUsage.of(EngineGraphResource.DYNAMIC_GENERAL_QUADS, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.OCCLUDED_LIST, ResourceAccessMode.WRITE_TRANSFER));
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
                null
        );
    }

    private static RenderPassSpec handFastPreTransferPass(String id) {
        List<ResourceUsage> usages = new ArrayList<>();
        for (EngineGraphResource res : EngineGraphResource.values()) {
            switch (res.storageClass()) {
                case FRAME_RING, ARENA_POOL, OUTPUT_TARGET ->
                        usages.add(ResourceUsage.of(res, ResourceAccessMode.WRITE_TRANSFER));
                default -> { }
            }
        }
        usages.add(ResourceUsage.of(EngineGraphResource.DYNAMIC_GENERAL_QUADS, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.TILE_TOTAL_COUNTS, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.TILE_QUAD_INDICES, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.WRITE_TRANSFER));
        usages.add(ResourceUsage.of(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_TRANSFER));
        return new RenderPassSpec(
                id,
                RenderStageId.PREPARE,
                HookPoint.BEFORE,
                0,
                true,
                true,
                DispatchRule.Transfer.INSTANCE,
                usages,
                RenderPassSpec.ExecutionKind.HAND_FAST_PRE_TRANSFER,
                RenderPassSpec.PassCondition.ALWAYS,
                RenderPassSpec.PushConstantBinding.NONE,
                null,
                null,
                null
        );
    }

    private static RenderPassSpec phase2TransferPass(String id, int priority) {
        List<ResourceUsage> usages = List.of(
                ResourceUsage.of(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.READ_TRANSFER),
                ResourceUsage.of(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.WRITE_TRANSFER),
                ResourceUsage.of(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.WRITE_TRANSFER),
                ResourceUsage.of(EngineGraphResource.U_FRAME, ResourceAccessMode.WRITE_TRANSFER),
                ResourceUsage.of(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_TRANSFER)
        );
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
                IF_PHASE2,
                RenderPassSpec.PushConstantBinding.NONE,
                null,
                null,
                GpuPassId.PHASE2
        );
    }

    /**
     * Auto-derives Set 1 read and write {@link ResourceUsage}s directly from
     * {@link ComputePassId#descriptorPlan()}, plus Set 0 {@link EngineGraphResource#U_FRAME} read
     * tracking (so {@code phase2_transfer -> phase2_quad_setup} emits the exact Sync2 barrier) and
     * any indirect dispatch argument reads.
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
            List<ResourceUsage> extraUsages
    ) {
        Objects.requireNonNull(passId, "passId");
        DescriptorPlan plan = passId.descriptorPlan();
        boolean readsFrameUniforms =
                passId != ComputePassId.HIZ_BUILD_PASS_A && passId != ComputePassId.HIZ_BUILD_PASS_B;
        List<ResourceUsage> usages = new ArrayList<>(
                plan.totalBindings() + extraUsages.size() + (readsFrameUniforms ? 1 : 0));
        if (readsFrameUniforms) {
            ResourceAccessMode frameReadMode =
                    EngineGraphResource.U_FRAME.set0VkDescriptorType() == org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                            ? ResourceAccessMode.READ_UNIFORM
                            : ResourceAccessMode.READ_STORAGE_AND_UNIFORM;
            usages.add(ResourceUsage.of(EngineGraphResource.U_FRAME, frameReadMode));
        }
        usages.addAll(extraUsages);
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            usages.add(ResourceUsage.of(binding.resource(), binding.accessMode()));
        }
        return new RenderPassSpec(
                id, stage, hookPoint, priority, true, hasSideEffect, rule, usages,
                RenderPassSpec.ExecutionKind.COMPUTE, condition, pushConstantBinding,
                passId, tsPass, groupTsPass);
    }
}
