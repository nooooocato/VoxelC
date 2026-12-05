package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.ComputeOutputTarget;
import dev.voxelc.core.vulkan.runtime.ViewportSizing;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Zero-allocation production executor for compiled World and First-Person Hand {@link RenderGraph}s.
 *
 * <p>All pass resource arrays are flattened at compile/resize time; steady-state frame execution
 * performs zero heap allocations while computing exact Synchronization2 barriers against the
 * actual executed pass history in {@link RuntimeResourceStateTracker}.
 */
public final class RenderGraphExecutor {

    /**
     * Immutable per-frame runtime predicates &amp; dynamic dispatch parameters.
     *
     * @param mode                  active debug/shading view mode
     * @param activeSectionSlots    number of active section slots to dispatch
     * @param dynamicQuadCount      number of Stream 2 dynamic quads
     * @param dynamicQuadOffset     starting quad index in {@code dynamicGeneralQuads}
     * @param hasStaticGeneralQuads whether static Stream 1 general quads are resident
     * @param runPhase2             whether Phase-2 Hi-Z resurrection passes must run
     * @param dispatchSkyClouds     whether {@code ENV_SKY_CLOUDS} must run
     * @param preservePersistentHiZ whether persistent Hi-Z contents from prior frame are preserved
     * @param outputTarget          compute output color/depth target contract
     */
    public record ExecutionParams(
            DebugViewMode mode,
            int activeSectionSlots,
            int dynamicQuadCount,
            int dynamicQuadOffset,
            boolean hasStaticGeneralQuads,
            boolean runPhase2,
            boolean dispatchSkyClouds,
            boolean preservePersistentHiZ,
            ComputeOutputTarget outputTarget
    ) {
        public ExecutionParams {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(outputTarget, "outputTarget");
        }
    }

    private enum PassKind {
        WORLD_PRE_TRANSFER,
        HAND_PRE_TRANSFER,
        PHASE2_TRANSFER,
        CLEAR,
        PHASE1_QUAD_SETUP,
        PHASE1_QUAD_SETUP_GENERAL,
        QUAD_SETUP_DYNAMIC,
        PHASE1_TILE_PREFIX_SUM,
        PHASE1_TILE_SCATTER,
        PHASE1_RASTER_OPAQUE,
        PHASE1_RASTER_CUTOUT,
        PHASE1_HIZ_A,
        PHASE1_HIZ_B,
        PHASE2_QUAD_SETUP,
        PHASE2_QUAD_SETUP_GENERAL,
        PHASE2_TILE_PREFIX_SUM,
        PHASE2_TILE_SCATTER,
        PHASE2_RASTER_OPAQUE,
        PHASE2_RASTER_CUTOUT,
        PHASE2_HIZ_A,
        PHASE2_HIZ_B,
        BLIT_VOXEL,
        BLIT_GENERAL,
        DEBUG_BLIT,
        ENV_SKY_CLOUDS,
        RASTER_TRANSLUCENT
    }

    private static final class CompiledPass {
        final RenderPassSpec spec;
        final PassKind kind;
        final DispatchRule.WorkgroupDimensions staticDims;
        final int[] resOrdinals;
        final ResourceAccessMode[] resModes;
        final int usageCount;

        CompiledPass(RenderPassSpec spec, PassKind kind, int width, int height) {
            this.spec = spec;
            this.kind = kind;
            this.staticDims = switch (spec.dispatchRule()) {
                case DispatchRule.VisBufferClear clear -> clear.resolve(width, height);
                case DispatchRule.FullScreen8x8 f -> f.resolve(width, height);
                case DispatchRule.HalfScreen8x8 h -> h.resolve(width, height);
                case DispatchRule.Tile32 t -> t.resolve(width, height);
                case DispatchRule.HiZStageA16x16 hiz -> hiz.resolve(width, height);
                case DispatchRule.Custom c -> c.toDimensions();
                case DispatchRule.SectionSlots _, DispatchRule.DynamicQuads64 _,
                     DispatchRule.Indirect _, DispatchRule.ViewportIndirect _,
                     DispatchRule.Transfer _ -> null;
            };
            Map<String, ResourceAccessMode> coalesced = BarrierPlanner.coalescePassUsages(spec.usages());
            this.usageCount = coalesced.size();
            this.resOrdinals = new int[usageCount];
            this.resModes = new ResourceAccessMode[usageCount];
            int idx = 0;
            for (Map.Entry<String, ResourceAccessMode> e : coalesced.entrySet()) {
                EngineGraphResource res = EngineGraphResource.fromBindingName(e.getKey());
                if (res == null) {
                    throw new IllegalStateException("Unmapped RenderGraph resource: " + e.getKey());
                }
                this.resOrdinals[idx] = res.ordinal();
                this.resModes[idx] = e.getValue();
                idx++;
            }
        }
    }

    private final int width;
    private final int height;
    private final int hiZMipCount;
    private final boolean usesStorageImage;
    private final CompiledPass[] worldPasses;
    private final CompiledPass[] handPasses;
    private final RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();

    /** Creates a compiled production {@link RenderGraphExecutor} for the given viewport geometry. */
    public RenderGraphExecutor(int width, int height, boolean usesStorageImage) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Viewport must be positive, got " + width + "x" + height);
        }
        this.width = width;
        this.height = height;
        this.hiZMipCount = ViewportSizing.compute(width, height, 4096, 4096).hiZMipCount();
        this.usesStorageImage = usesStorageImage;
        this.worldPasses = flatten(ProductionRenderGraphBuilder.buildWorldGraph(width, height, usesStorageImage)
                .compile(width, height).livePasses(), width, height);
        this.handPasses = flatten(ProductionRenderGraphBuilder.buildHandSubGraph(width, height, usesStorageImage)
                .compile(width, height).livePasses(), width, height);
    }

    /** @return compiled viewport width in pixels. */
    public int width() {
        return width;
    }

    /** @return compiled viewport height in pixels. */
    public int height() {
        return height;
    }

    /** @return active {@link RuntimeResourceStateTracker} instance. */
    public RuntimeResourceStateTracker stateTracker() {
        return tracker;
    }

    /** Resets all tracked GPU resource layouts (e.g. after viewport reallocation). */
    public void resetTracker() {
        tracker.resetAll();
    }

    /** Executes the compiled World {@link RenderGraph} with zero per-frame heap allocations. */
    public void executeWorld(ExecutionParams params, RenderGraphCommandSink sink) {
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(sink, "sink");
        if (!params.mode().isEnabled()) {
            return;
        }
        tracker.beginFrame(params.preservePersistentHiZ());
        executeCompiledPasses(worldPasses, params, sink, false);
    }

    /** Executes the compiled First-Person Hand {@link RenderGraph} enclosed in {@code HAND_SUBFRAME} timestamps. */
    public void executeHand(ExecutionParams params, RenderGraphCommandSink sink) {
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(sink, "sink");
        if (!params.mode().isEnabled() || params.dynamicQuadCount() <= 0) {
            return;
        }
        tracker.beginFrame(true);
        sink.timestamp(VulkanTimestampProfiler.Pass.HAND_SUBFRAME, true);
        executeCompiledPasses(handPasses, params, sink, true);
        sink.timestamp(VulkanTimestampProfiler.Pass.HAND_SUBFRAME, false);
    }

    private void executeCompiledPasses(
            CompiledPass[] passes,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            boolean isHand
    ) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        ComputeOutputTarget target = params.outputTarget();

        tracker.primeImage(EngineGraphResource.BLOCK_ATLAS,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, false);
        tracker.primeImage(EngineGraphResource.LIGHTMAP,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, false);
        tracker.primeImage(EngineGraphResource.OUT_COLOR,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                target.initialColorLayout(), true);
        tracker.primeImage(EngineGraphResource.OUT_DEPTH,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                target.initialDepthLayout(), true);

        VulkanTimestampProfiler.Pass openGroupTs = null;
        for (int i = 0; i < passes.length; i++) {
            CompiledPass pass = passes[i];
            if (!shouldExecutePass(pass.kind, params, isHand)) {
                continue;
            }
            VulkanTimestampProfiler.Pass groupTs = groupTimestampPass(pass.kind, isHand);
            if (groupTs != openGroupTs) {
                if (openGroupTs != null) {
                    sink.timestamp(openGroupTs, false);
                }
                if (groupTs != null) {
                    sink.timestamp(groupTs, true);
                }
                openGroupTs = groupTs;
            }

            executePass(pass, params, sink, handles, isHand);
        }
        if (openGroupTs != null) {
            sink.timestamp(openGroupTs, false);
        }

        // Final transition of OUT_COLOR and OUT_DEPTH to declared ComputeOutputTarget final layouts
        sink.onPassBoundary("present_transition", true);
        tracker.transitionImages2(sink, handles,
                EngineGraphResource.OUT_COLOR, target.finalColorLayout(),
                EngineGraphResource.OUT_DEPTH, target.finalDepthLayout(),
                VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                false);
        sink.onPassBoundary("present_transition", false);
    }

    private void executePass(
            CompiledPass pass,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            RuntimeResourceStateTracker.ResourceHandleTable handles,
            boolean isHand
    ) {
        RenderPassSpec spec = pass.spec;
        VulkanTimestampProfiler.Pass ts = spec.timestampPass();
        sink.onPassBoundary(spec.id(), true);
        if (ts != null) {
            sink.timestamp(ts, true);
        }

        switch (pass.kind) {
            case WORLD_PRE_TRANSFER, HAND_PRE_TRANSFER -> {
                sink.performPreFrameTransfers(isHand);
                for (int i = 0; i < pass.usageCount; i++) {
                    tracker.recordTransferBufferWrite(pass.resOrdinals[i]);
                }
                tracker.publishTransferBuffersToCompute(sink, handles);
                if (isHand || params.mode().isShaded()) {
                    tracker.transitionImages2(sink, handles,
                            EngineGraphResource.OUT_COLOR, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            EngineGraphResource.OUT_DEPTH, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                            true);
                    sink.fastClearColorAndDepth(
                            handles.handle(EngineGraphResource.OUT_COLOR.ordinal()),
                            handles.handle(EngineGraphResource.OUT_DEPTH.ordinal()));
                }
            }
            case PHASE2_TRANSFER -> {
                tracker.prepareAndEmit(sink, handles, pass.resOrdinals, pass.resModes, pass.usageCount);
                sink.performPhase2Transfers();
                // Leave TRANSFER writes pending so phase2_quad_setup emits exact
                // TRANSFER -> DRAW_INDIRECT / COMPUTE Sync2 barriers.
            }
            default -> {
                tracker.prepareAndEmit(sink, handles, pass.resOrdinals, pass.resModes, pass.usageCount);
                dispatchComputePass(pass, params, sink, handles);
            }
        }

        if (ts != null) {
            sink.timestamp(ts, false);
        }
        sink.onPassBoundary(spec.id(), false);
    }

    private void dispatchComputePass(
            CompiledPass pass,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            RuntimeResourceStateTracker.ResourceHandleTable handles
    ) {
        ComputePassId passId = pass.spec.computePassId();
        int hiZStage = switch (pass.kind) {
            case PHASE1_HIZ_A, PHASE2_HIZ_A -> 0;
            case PHASE1_HIZ_B, PHASE2_HIZ_B -> 1;
            default -> -1;
        };
        sink.pushDescriptors(passId, hiZStage, tracker.currentImageLayout(EngineGraphResource.HIZ_PYRAMID));

        if (pass.kind == PassKind.QUAD_SETUP_DYNAMIC) {
            sink.pushConstants2i(passId, params.dynamicQuadCount(), params.dynamicQuadOffset());
        } else if (hiZStage == 0) {
            int passAMips = Math.min(hiZMipCount, 5);
            sink.pushConstants6i(passId, 0, width, height, passAMips, width, height);
        } else if (hiZStage == 1) {
            int passBMips = Math.min(hiZMipCount - 5, 7);
            int mip4W = ViewportSizing.mipDim(width, 4);
            int mip4H = ViewportSizing.mipDim(height, 4);
            sink.pushConstants6i(passId, 1, mip4W, mip4H, passBMips, width, height);
        }

        long indirectBuf = handles.handle(EngineGraphResource.INDIRECT_ARGS.ordinal());
        if (pass.staticDims != null) {
            sink.dispatch(pass.staticDims.x(), pass.staticDims.y(), pass.staticDims.z());
            return;
        }
        switch (pass.spec.dispatchRule()) {
            case DispatchRule.SectionSlots s -> sink.dispatch(s.resolveX(params.activeSectionSlots()), 1, 1);
            case DispatchRule.DynamicQuads64 q -> sink.dispatch(q.resolveX(params.dynamicQuadCount()), 1, 1);
            case DispatchRule.Indirect ind -> sink.dispatchIndirect(indirectBuf, ind.byteOffset());
            case DispatchRule.ViewportIndirect vind -> sink.dispatchIndirect(indirectBuf, vind.byteOffset(hiZMipCount));
            case DispatchRule.Transfer _ -> { }
            case DispatchRule.VisBufferClear _, DispatchRule.FullScreen8x8 _,
                 DispatchRule.HalfScreen8x8 _, DispatchRule.Tile32 _,
                 DispatchRule.HiZStageA16x16 _, DispatchRule.Custom _ ->
                    throw new IllegalStateException("Expected pre-resolved staticDims for " + pass.spec.id());
        }
    }

    private static boolean shouldExecutePass(PassKind kind, ExecutionParams params, boolean isHand) {
        return switch (kind) {
            case PHASE1_QUAD_SETUP_GENERAL -> params.hasStaticGeneralQuads();
            case PHASE2_QUAD_SETUP_GENERAL -> params.runPhase2() && params.hasStaticGeneralQuads();
            case QUAD_SETUP_DYNAMIC -> params.dynamicQuadCount() > 0;
            case PHASE2_TRANSFER, PHASE2_QUAD_SETUP, PHASE2_TILE_PREFIX_SUM, PHASE2_TILE_SCATTER,
                 PHASE2_RASTER_OPAQUE, PHASE2_RASTER_CUTOUT, PHASE2_HIZ_A, PHASE2_HIZ_B -> params.runPhase2();
            case BLIT_VOXEL -> !isHand && params.mode().isShaded();
            case BLIT_GENERAL -> params.mode().isShaded()
                    && (isHand || params.hasStaticGeneralQuads() || params.dynamicQuadCount() > 0);
            case ENV_SKY_CLOUDS -> !isHand && params.mode().isShaded() && params.dispatchSkyClouds();
            case DEBUG_BLIT -> !params.mode().isShaded() && params.mode().isOverlay();
            case RASTER_TRANSLUCENT -> params.mode().dispatchesTranslucent();
            default -> true;
        };
    }

    private static VulkanTimestampProfiler.Pass groupTimestampPass(PassKind kind, boolean isHand) {
        if (isHand) {
            return null;
        }
        return switch (kind) {
            case PHASE1_RASTER_OPAQUE, PHASE1_RASTER_CUTOUT -> VulkanTimestampProfiler.Pass.RASTER_LARRABEE;
            case PHASE1_HIZ_A, PHASE1_HIZ_B -> VulkanTimestampProfiler.Pass.HIZ_BUILD;
            case PHASE2_TRANSFER, PHASE2_QUAD_SETUP, PHASE2_QUAD_SETUP_GENERAL,
                 PHASE2_TILE_PREFIX_SUM, PHASE2_TILE_SCATTER, PHASE2_RASTER_OPAQUE,
                 PHASE2_RASTER_CUTOUT, PHASE2_HIZ_A, PHASE2_HIZ_B -> VulkanTimestampProfiler.Pass.PHASE2;
            default -> null;
        };
    }

    private static CompiledPass[] flatten(List<RenderPassSpec> specs, int width, int height) {
        CompiledPass[] out = new CompiledPass[specs.size()];
        for (int i = 0; i < specs.size(); i++) {
            RenderPassSpec s = specs.get(i);
            out[i] = new CompiledPass(s, classifyPassKind(s.id()), width, height);
        }
        return out;
    }

    private static PassKind classifyPassKind(String id) {
        return switch (id) {
            case "world_pre_transfer" -> PassKind.WORLD_PRE_TRANSFER;
            case "hand_pre_transfer" -> PassKind.HAND_PRE_TRANSFER;
            case "phase2_transfer" -> PassKind.PHASE2_TRANSFER;
            case "world_clear", "hand_clear" -> PassKind.CLEAR;
            case "phase1_quad_setup" -> PassKind.PHASE1_QUAD_SETUP;
            case "phase1_quad_setup_general" -> PassKind.PHASE1_QUAD_SETUP_GENERAL;
            case "phase1_quad_setup_dynamic", "hand_quad_setup_dynamic" -> PassKind.QUAD_SETUP_DYNAMIC;
            case "phase1_tile_prefix_sum", "hand_tile_prefix_sum" -> PassKind.PHASE1_TILE_PREFIX_SUM;
            case "phase1_tile_scatter", "hand_tile_scatter" -> PassKind.PHASE1_TILE_SCATTER;
            case "phase1_raster_larrabee", "hand_raster_larrabee" -> PassKind.PHASE1_RASTER_OPAQUE;
            case "phase1_raster_larrabee_cutout", "hand_raster_larrabee_cutout" -> PassKind.PHASE1_RASTER_CUTOUT;
            case "phase1_hiz_build_a" -> PassKind.PHASE1_HIZ_A;
            case "phase1_hiz_build_b" -> PassKind.PHASE1_HIZ_B;
            case "phase2_quad_setup" -> PassKind.PHASE2_QUAD_SETUP;
            case "phase2_quad_setup_general" -> PassKind.PHASE2_QUAD_SETUP_GENERAL;
            case "phase2_tile_prefix_sum" -> PassKind.PHASE2_TILE_PREFIX_SUM;
            case "phase2_tile_scatter" -> PassKind.PHASE2_TILE_SCATTER;
            case "phase2_raster_larrabee" -> PassKind.PHASE2_RASTER_OPAQUE;
            case "phase2_raster_larrabee_cutout" -> PassKind.PHASE2_RASTER_CUTOUT;
            case "phase2_hiz_build_a" -> PassKind.PHASE2_HIZ_A;
            case "phase2_hiz_build_b" -> PassKind.PHASE2_HIZ_B;
            case "blit_voxel" -> PassKind.BLIT_VOXEL;
            case "blit_general", "hand_blit_general" -> PassKind.BLIT_GENERAL;
            case "debug_blit", "hand_debug_blit" -> PassKind.DEBUG_BLIT;
            case "env_sky_clouds" -> PassKind.ENV_SKY_CLOUDS;
            case "raster_translucent", "hand_raster_translucent" -> PassKind.RASTER_TRANSLUCENT;
            default -> throw new IllegalArgumentException("Unclassified RenderGraph pass id: " + id);
        };
    }
}
