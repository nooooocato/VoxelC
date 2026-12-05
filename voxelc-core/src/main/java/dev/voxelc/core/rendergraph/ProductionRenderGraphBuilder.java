package dev.voxelc.core.rendergraph;

import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Builds VoxelC's declarative production {@link RenderGraph}s for the World frame
 * (Pre-Transfer, Clear, Phase 1 Setup/Bin/Raster/Merged-SPD-HiZ, Phase 2 Transfer/Resurrection,
 * Blit, Sky/Clouds, Translucent) and the reusable First-Person Hand sub-frame.
 *
 * <p>All read dependencies are derived dynamically from {@link ComputePassId#descriptorPlan()} so
 * pass resource graphs stay automatically synchronized with shader descriptor changes.
 */
public final class ProductionRenderGraphBuilder {

    /** Indirect slot indices in {@code indirectArgs} matching Spec Section 2.8. */
    public static final int INDIRECT_SLOT_RASTER_LARRABEE = 0;
    public static final int INDIRECT_SLOT_RASTER_TRANSLUCENT = 1;
    public static final int INDIRECT_SLOT_TILE_SCATTER = 2;
    public static final int INDIRECT_SLOT_HIZ_RESURRECT = 3;
    public static final int INDIRECT_SLOT_HIZ_STAGE_A = 4;
    public static final int INDIRECT_SLOT_HIZ_STAGE_B = 5;

    private ProductionRenderGraphBuilder() {
    }

    /**
     * Builds the full World {@link RenderGraph} for the given viewport dimensions and storage strategy.
     *
     * @param width            viewport width in pixels ({@code > 0})
     * @param height           viewport height in pixels ({@code > 0})
     * @param usesStorageImage whether visibility buffer uses {@code R64_UINT} storage image
     * @return uncompiled {@link RenderGraph} ready for compilation or shader-pack hook composition
     */
    public static RenderGraph buildWorldGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);
        int hiZMips = sizing.hiZMipCount();

        graph.addPass(preTransferPass("world_pre_transfer", VulkanTimestampProfiler.Pass.TRANSFER));
        graph.addPass(clearPass("world_clear", usesStorageImage, VulkanTimestampProfiler.Pass.CLEAR));

        addSetupAndBinPasses(graph, RenderStageId.GEOMETRY_SETUP_BIN, "phase1_", 10, true, true);

        graph.addPass(rasterPass("phase1_raster_larrabee", RenderStageId.LARRABEE_VBUFFER,
                HookPoint.REPLACE, 10, ComputePassId.RASTER_LARRABEE,
                new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE),
                null));
        graph.addPass(rasterPass("phase1_raster_larrabee_cutout", RenderStageId.LARRABEE_VBUFFER,
                HookPoint.REPLACE, 20, ComputePassId.RASTER_LARRABEE_CUTOUT,
                new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT),
                null));

        addMergedSpdHiZPasses(graph, RenderStageId.LARRABEE_VBUFFER, HookPoint.REPLACE, 30, "phase1_", false, hiZMips);

        // Phase 2 uses GBUFFER_RESOLVE + HookPoint.BEFORE (ordinal 4 > Phase-1 ordinal 3) so it never sorts before Phase 1.
        graph.addPass(phase2TransferPass("phase2_transfer", RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -100));
        graph.addPass(quadSetupPass("phase2_quad_setup", RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -90,
                ComputePassId.QUAD_SETUP, new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT), null));
        graph.addPass(quadSetupPass("phase2_quad_setup_general", RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -80,
                ComputePassId.QUAD_SETUP_GENERAL, new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_RESURRECT), null));
        graph.addPass(tilePrefixSumPass("phase2_tile_prefix_sum", RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -70,
                new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.PHASE2_TILE_PREFIX_SUM), null));
        graph.addPass(tileScatterPass("phase2_tile_scatter", RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -60, null));
        graph.addPass(rasterPass("phase2_raster_larrabee", RenderStageId.GBUFFER_RESOLVE,
                HookPoint.BEFORE, -50, ComputePassId.RASTER_LARRABEE,
                new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), null));
        graph.addPass(rasterPass("phase2_raster_larrabee_cutout", RenderStageId.GBUFFER_RESOLVE,
                HookPoint.BEFORE, -40, ComputePassId.RASTER_LARRABEE_CUTOUT,
                new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT), null));
        addMergedSpdHiZPasses(graph, RenderStageId.GBUFFER_RESOLVE, HookPoint.BEFORE, -30, "phase2_", true, hiZMips);

        graph.addPass(blitPass("blit_voxel", RenderStageId.GBUFFER_RESOLVE, 10, ComputePassId.BLIT_VOXEL,
                ResourceAccessMode.DISJOINT_STORAGE_WRITE, VulkanTimestampProfiler.Pass.BLIT_VOXEL));
        graph.addPass(blitPass("blit_general", RenderStageId.GBUFFER_RESOLVE, 20, ComputePassId.BLIT_GENERAL,
                ResourceAccessMode.DISJOINT_STORAGE_WRITE, VulkanTimestampProfiler.Pass.BLIT_GENERAL));
        graph.addPass(blitPass("debug_blit", RenderStageId.GBUFFER_RESOLVE, 30, ComputePassId.DEBUG_BLIT,
                ResourceAccessMode.WRITE_STORAGE, VulkanTimestampProfiler.Pass.DEBUG_BLIT));

        graph.addPass(skyCloudsPass("env_sky_clouds"));
        graph.addPass(translucentPass("raster_translucent", VulkanTimestampProfiler.Pass.TRANSLUCENT));
        return graph;
    }

    /**
     * Builds the reusable First-Person Hand sub-frame {@link RenderGraph} sharing the exact same
     * composable pass specifications as the World pipeline.
     */
    public static RenderGraph buildHandSubGraph(int width, int height, boolean usesStorageImage) {
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        RenderGraph graph = registerEngineResourceSpecs(new RenderGraph(), sizing);

        graph.addPass(preTransferPass("hand_pre_transfer", null));
        graph.addPass(clearPass("hand_clear", usesStorageImage, null));

        graph.addPass(quadSetupDynamicPass("hand_quad_setup_dynamic", RenderStageId.GEOMETRY_SETUP_BIN, 10, null));
        graph.addPass(tilePrefixSumPass("hand_tile_prefix_sum", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 20,
                new DispatchRule.Custom(2, 1, 1), null));
        graph.addPass(tileScatterPass("hand_tile_scatter", RenderStageId.GEOMETRY_SETUP_BIN, HookPoint.REPLACE, 30, null));

        graph.addPass(rasterPass("hand_raster_larrabee", RenderStageId.LARRABEE_VBUFFER,
                HookPoint.REPLACE, 10, ComputePassId.RASTER_LARRABEE,
                new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_LARRABEE), null));
        graph.addPass(rasterPass("hand_raster_larrabee_cutout", RenderStageId.LARRABEE_VBUFFER,
                HookPoint.REPLACE, 20, ComputePassId.RASTER_LARRABEE_CUTOUT,
                new DispatchRule.ViewportIndirect(DispatchRule.ViewportIndirect.Kind.RASTER_LARRABEE_CUTOUT), null));

        graph.addPass(blitPass("hand_blit_general", RenderStageId.GBUFFER_RESOLVE, 10, ComputePassId.BLIT_GENERAL,
                ResourceAccessMode.DISJOINT_STORAGE_WRITE, null));
        graph.addPass(blitPass("hand_debug_blit", RenderStageId.GBUFFER_RESOLVE, 20, ComputePassId.DEBUG_BLIT,
                ResourceAccessMode.WRITE_STORAGE, null));
        graph.addPass(translucentPass("hand_raster_translucent", null));
        return graph;
    }

    private static RenderGraph registerEngineResourceSpecs(RenderGraph graph, ViewportSizing sizing) {
        for (EngineGraphResource res : EngineGraphResource.values()) {
            graph.registerResourceSpec(res.toSpec(sizing));
        }
        return graph;
    }

    private static void addSetupAndBinPasses(
            RenderGraph graph,
            RenderStageId stage,
            String prefix,
            int basePriority,
            boolean includeStatic,
            boolean includeDynamic
    ) {
        int prio = basePriority;
        if (includeStatic) {
            graph.addPass(quadSetupPass(prefix + "quad_setup", stage, HookPoint.REPLACE, prio,
                    ComputePassId.QUAD_SETUP, DispatchRule.SectionSlots.INSTANCE,
                    VulkanTimestampProfiler.Pass.QUAD_SETUP));
            prio += 10;
            graph.addPass(quadSetupPass(prefix + "quad_setup_general", stage, HookPoint.REPLACE, prio,
                    ComputePassId.QUAD_SETUP_GENERAL, DispatchRule.SectionSlots.INSTANCE,
                    VulkanTimestampProfiler.Pass.QUAD_SETUP_GENERAL));
            prio += 10;
        }
        if (includeDynamic) {
            graph.addPass(quadSetupDynamicPass(prefix + "quad_setup_dynamic", stage, prio,
                    VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC));
            prio += 10;
        }
        graph.addPass(tilePrefixSumPass(prefix + "tile_prefix_sum", stage, HookPoint.REPLACE, prio,
                new DispatchRule.Custom(2, 1, 1), VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM));
        prio += 10;
        graph.addPass(tileScatterPass(prefix + "tile_scatter", stage, HookPoint.REPLACE, prio,
                VulkanTimestampProfiler.Pass.TILE_SCATTER));
    }

    private static void addMergedSpdHiZPasses(
            RenderGraph graph,
            RenderStageId stage,
            HookPoint hookPoint,
            int basePriority,
            String prefix,
            boolean indirect,
            int hiZMips
    ) {
        DispatchRule stageARule = indirect
                ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_A)
                : DispatchRule.HiZStageA16x16.INSTANCE;
        List<ResourceUsage> stageAUsages = new ArrayList<>();
        if (indirect) {
            stageAUsages.add(new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(),
                    ResourceAccessMode.READ_INDIRECT_ARGS));
        }
        stageAUsages.add(new ResourceUsage(EngineGraphResource.VIS_BUFFER.resourceName(),
                ResourceAccessMode.READ_STORAGE));
        stageAUsages.add(new ResourceUsage(EngineGraphResource.HIZ_PYRAMID.resourceName(),
                ResourceAccessMode.WRITE_STORAGE));
        graph.addPass(new RenderPassSpec(
                prefix + "hiz_build_a",
                stage,
                hookPoint,
                basePriority,
                true,
                true,
                stageARule,
                stageAUsages,
                ComputePassId.HIZ_BUILD,
                null
        ));

        if (hiZMips > 5) {
            DispatchRule stageBRule = indirect
                    ? new DispatchRule.Indirect(INDIRECT_SLOT_HIZ_STAGE_B)
                    : new DispatchRule.Custom(1, 1, 1);
            List<ResourceUsage> stageBUsages = new ArrayList<>();
            if (indirect) {
                stageBUsages.add(new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(),
                        ResourceAccessMode.READ_INDIRECT_ARGS));
            }
            stageBUsages.add(new ResourceUsage(EngineGraphResource.VIS_BUFFER.resourceName(),
                    ResourceAccessMode.READ_STORAGE));
            stageBUsages.add(new ResourceUsage(EngineGraphResource.HIZ_PYRAMID.resourceName(),
                    ResourceAccessMode.READ_WRITE_STORAGE));
            graph.addPass(new RenderPassSpec(
                    prefix + "hiz_build_b",
                    stage,
                    hookPoint,
                    basePriority + 5,
                    true,
                    true,
                    stageBRule,
                    stageBUsages,
                    ComputePassId.HIZ_BUILD,
                    null
            ));
        }
    }

    private static RenderPassSpec preTransferPass(String id, VulkanTimestampProfiler.Pass tsPass) {
        List<ResourceUsage> usages = new ArrayList<>();
        usages.add(new ResourceUsage(EngineGraphResource.U_FRAME.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.U_SHADING.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.U_SKY_CLOUD.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.SECTION_ORDER.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.DYNAMIC_GENERAL_QUADS.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.OCCLUDED_LIST.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        for (ArenaPoolId pool : ArenaPoolId.values()) {
            usages.add(new ResourceUsage(pool.shaderBindingName(), ResourceAccessMode.WRITE_TRANSFER));
        }
        usages.add(new ResourceUsage(EngineGraphResource.OUT_COLOR.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        usages.add(new ResourceUsage(EngineGraphResource.OUT_DEPTH.resourceName(), ResourceAccessMode.WRITE_TRANSFER));
        return new RenderPassSpec(
                id,
                RenderStageId.PREPARE,
                HookPoint.BEFORE,
                0,
                true,
                true,
                DispatchRule.Transfer.INSTANCE,
                usages,
                null,
                tsPass
        );
    }

    private static RenderPassSpec phase2TransferPass(String id, RenderStageId stage, HookPoint hookPoint, int priority) {
        List<ResourceUsage> usages = List.of(
                new ResourceUsage(EngineGraphResource.SETUP_COUNT_BUF.resourceName(), ResourceAccessMode.READ_TRANSFER),
                new ResourceUsage(EngineGraphResource.SETUP_COUNT_BUF.resourceName(), ResourceAccessMode.WRITE_TRANSFER),
                new ResourceUsage(EngineGraphResource.TILE_COUNTS.resourceName(), ResourceAccessMode.WRITE_TRANSFER),
                new ResourceUsage(EngineGraphResource.U_FRAME.resourceName(), ResourceAccessMode.WRITE_TRANSFER),
                new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.WRITE_TRANSFER)
        );
        return new RenderPassSpec(
                id, stage, hookPoint, priority, true, false,
                DispatchRule.Transfer.INSTANCE, usages, null, null
        );
    }

    private static RenderPassSpec clearPass(String id, boolean usesStorageImage, VulkanTimestampProfiler.Pass tsPass) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.TILE_TOTAL_COUNTS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.OCCLUDED_QUADS, ResourceAccessMode.WRITE_STORAGE);
        return fromComputePass(
                id, RenderStageId.PREPARE, HookPoint.REPLACE, 10, false,
                new DispatchRule.VisBufferClear(usesStorageImage), ComputePassId.CLEAR,
                tsPass, overrides, List.of());
    }

    private static RenderPassSpec quadSetupPass(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            ComputePassId passId,
            DispatchRule rule,
            VulkanTimestampProfiler.Pass tsPass
    ) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.RASTER_QUADS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.QUAD_TILE_RECTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.OCCLUDED_LIST, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.TILE_TOTAL_COUNTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.OCCLUDED_QUADS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        List<ResourceUsage> extra = rule instanceof DispatchRule.Indirect
                ? List.of(new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.READ_INDIRECT_ARGS))
                : List.of();
        return fromComputePass(id, stage, hookPoint, priority, false, rule, passId, tsPass, overrides, extra);
    }

    private static RenderPassSpec quadSetupDynamicPass(
            String id, RenderStageId stage, int priority, VulkanTimestampProfiler.Pass tsPass) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.RASTER_QUADS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.QUAD_TILE_RECTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.SETUP_COUNT_BUF, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.TILE_COUNTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        overrides.put(EngineGraphResource.TILE_TOTAL_COUNTS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        return fromComputePass(id, stage, HookPoint.REPLACE, priority, false,
                DispatchRule.DynamicQuads64.INSTANCE, ComputePassId.QUAD_SETUP_DYNAMIC, tsPass, overrides, List.of());
    }

    private static RenderPassSpec tilePrefixSumPass(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            DispatchRule rule,
            VulkanTimestampProfiler.Pass tsPass
    ) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.TILE_OFFSETS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.TILE_CURSORS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.ACTIVE_TILE_WORK_LIST, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.INDIRECT_ARGS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.WRITE_STORAGE);
        overrides.put(EngineGraphResource.OCCLUDED_LIST, ResourceAccessMode.READ_WRITE_STORAGE);
        List<ResourceUsage> extra = (rule instanceof DispatchRule.Indirect || rule instanceof DispatchRule.ViewportIndirect)
                ? List.of(new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.READ_INDIRECT_ARGS))
                : List.of();
        return fromComputePass(id, stage, hookPoint, priority, false, rule,
                ComputePassId.TILE_PREFIX_SUM, tsPass, overrides, extra);
    }

    private static RenderPassSpec tileScatterPass(
            String id, RenderStageId stage, HookPoint hookPoint, int priority, VulkanTimestampProfiler.Pass tsPass) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.TILE_QUAD_INDICES, ResourceAccessMode.WRITE_STORAGE);
        List<ResourceUsage> extra = List.of(
                new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.READ_INDIRECT_ARGS));
        return fromComputePass(id, stage, hookPoint, priority, false,
                new DispatchRule.Indirect(INDIRECT_SLOT_TILE_SCATTER), ComputePassId.TILE_SCATTER,
                tsPass, overrides, extra);
    }

    private static RenderPassSpec rasterPass(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            ComputePassId passId,
            DispatchRule rule,
            VulkanTimestampProfiler.Pass tsPass
    ) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.VIS_BUFFER, ResourceAccessMode.DISJOINT_STORAGE_WRITE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        List<ResourceUsage> extra = List.of(
                new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.READ_INDIRECT_ARGS));
        return fromComputePass(id, stage, hookPoint, priority, false, rule, passId, tsPass, overrides, extra);
    }

    private static RenderPassSpec blitPass(
            String id,
            RenderStageId stage,
            int priority,
            ComputePassId passId,
            ResourceAccessMode outputWriteMode,
            VulkanTimestampProfiler.Pass tsPass
    ) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.OUT_COLOR, outputWriteMode);
        overrides.put(EngineGraphResource.OUT_DEPTH, outputWriteMode);
        return fromComputePass(id, stage, HookPoint.REPLACE, priority, true,
                DispatchRule.FullScreen8x8.INSTANCE, passId, tsPass, overrides, List.of());
    }

    private static RenderPassSpec skyCloudsPass(String id) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.OUT_COLOR, ResourceAccessMode.READ_WRITE_STORAGE);
        overrides.put(EngineGraphResource.OUT_DEPTH, ResourceAccessMode.READ_WRITE_STORAGE);
        overrides.put(EngineGraphResource.CLOUD_LAYER, ResourceAccessMode.WRITE_STORAGE);
        return fromComputePass(id, RenderStageId.DEFERRED_LIGHTING, HookPoint.REPLACE, 10, true,
                DispatchRule.FullScreen8x8.INSTANCE, ComputePassId.ENV_SKY_CLOUDS,
                VulkanTimestampProfiler.Pass.ENV_SKY_CLOUDS, overrides, List.of());
    }

    private static RenderPassSpec translucentPass(String id, VulkanTimestampProfiler.Pass tsPass) {
        Map<EngineGraphResource, ResourceAccessMode> overrides = new EnumMap<>(EngineGraphResource.class);
        overrides.put(EngineGraphResource.OUT_COLOR, ResourceAccessMode.READ_WRITE_STORAGE);
        overrides.put(EngineGraphResource.OUT_DEPTH, ResourceAccessMode.READ_WRITE_STORAGE);
        overrides.put(EngineGraphResource.DIAG_COUNTERS, ResourceAccessMode.CONCURRENT_ATOMIC_WRITE);
        List<ResourceUsage> extra = List.of(
                new ResourceUsage(EngineGraphResource.INDIRECT_ARGS.resourceName(), ResourceAccessMode.READ_INDIRECT_ARGS));
        return fromComputePass(id, RenderStageId.TRANSLUCENT, HookPoint.REPLACE, 10, true,
                new DispatchRule.Indirect(INDIRECT_SLOT_RASTER_TRANSLUCENT), ComputePassId.RASTER_TRANSLUCENT,
                tsPass, overrides, extra);
    }

    /**
     * Derives read usages dynamically from {@link ComputePassId#descriptorPlan()}, overlaying explicit
     * write modes and indirect read declarations.
     */
    public static RenderPassSpec fromComputePass(
            String id,
            RenderStageId stage,
            HookPoint hookPoint,
            int priority,
            boolean hasSideEffect,
            DispatchRule rule,
            ComputePassId passId,
            VulkanTimestampProfiler.Pass tsPass,
            Map<EngineGraphResource, ResourceAccessMode> writeOverrides,
            List<ResourceUsage> extraUsages
    ) {
        Objects.requireNonNull(passId, "passId");
        DescriptorPlan plan = passId.descriptorPlan();
        List<ResourceUsage> usages = new ArrayList<>(plan.totalBindings() + extraUsages.size());
        usages.addAll(extraUsages);
        for (DescriptorPlan.DescriptorBinding binding : plan.bindings()) {
            EngineGraphResource res = EngineGraphResource.fromBindingName(binding.name());
            if (res == null) {
                throw new IllegalStateException("Unmapped ComputePassId binding: " + binding.name());
            }
            ResourceAccessMode override = writeOverrides.get(res);
            if (override != null) {
                usages.add(new ResourceUsage(res.resourceName(), override));
                continue;
            }
            ResourceAccessMode derived = switch (binding.type()) {
                case STORAGE_BUFFER, STORAGE_IMAGE -> ResourceAccessMode.READ_STORAGE;
                case COMBINED_IMAGE_SAMPLER -> ResourceAccessMode.READ_SAMPLED;
            };
            usages.add(new ResourceUsage(res.resourceName(), derived));
        }
        return new RenderPassSpec(id, stage, hookPoint, priority, true, hasSideEffect, rule, usages, passId, tsPass);
    }
}
