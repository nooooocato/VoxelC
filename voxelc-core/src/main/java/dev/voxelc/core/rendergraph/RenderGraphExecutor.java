package dev.voxelc.core.rendergraph;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.RenderStageId;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceAccessMode;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Pure generic, zero-allocation production executor for compiled World and First-Person Hand {@link
 * RenderGraph}s.
 *
 * <p>All pass resource arrays, execution primitives, skip predicates, push-constant bindings, and
 * timestamp brackets are read declaratively from {@link RenderPassSpec}; adding a new compute pass
 * requires zero edits to this class.
 */
public final class RenderGraphExecutor {

    /**
     * Immutable per-frame runtime activation mask &amp; dynamic dispatch parameters.
     *
     * @param mode active debug/shading view mode
     * @param activeSectionSlots number of active resident section slots ({@code >= 0})
     * @param dynamicQuadCount number of Stream 2 dynamic quads ({@code >= 0})
     * @param dynamicQuadOffset starting element offset in the dynamic quad buffer ({@code >= 0})
     * @param activePassMask exhaustive {@link FramePassActivation} bitmask over {@link
     *     ComputePassId}
     * @param preservePersistentHiZ whether the prior frame's Hi-Z pyramid layout is preserved
     *     across frames
     * @param outputTarget compute output color/depth target and layout transition contract
     * @param handTileRoi optional tile-aligned ROI for First-Person Hand sub-frames
     */
    public record ExecutionParams(
            DebugViewMode mode,
            int activeSectionSlots,
            int dynamicQuadCount,
            int dynamicQuadOffset,
            long activePassMask,
            boolean preservePersistentHiZ,
            ComputeOutputTarget outputTarget,
            HandTileRoi handTileRoi) {
        public ExecutionParams {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(outputTarget, "outputTarget");
            if (activeSectionSlots < 0) {
                throw new IllegalArgumentException(
                        "activeSectionSlots must be >= 0, got " + activeSectionSlots);
            }
            if (dynamicQuadCount < 0) {
                throw new IllegalArgumentException(
                        "dynamicQuadCount must be >= 0, got " + dynamicQuadCount);
            }
            if (dynamicQuadOffset < 0) {
                throw new IllegalArgumentException(
                        "dynamicQuadOffset must be >= 0, got " + dynamicQuadOffset);
            }
        }

        public ExecutionParams(
                DebugViewMode mode,
                int activeSectionSlots,
                int dynamicQuadCount,
                int dynamicQuadOffset,
                long activePassMask,
                boolean preservePersistentHiZ,
                ComputeOutputTarget outputTarget) {
            this(
                    mode,
                    activeSectionSlots,
                    dynamicQuadCount,
                    dynamicQuadOffset,
                    activePassMask,
                    preservePersistentHiZ,
                    outputTarget,
                    null);
        }
    }

    private static final class CompiledPass {
        final RenderPassSpec spec;
        final DispatchRule.WorkgroupDimensions staticDims;
        final int[] resOrdinals;
        final ResourceAccessMode[] resModes;
        final int usageCount;

        CompiledPass(RenderPassSpec spec, int width, int height) {
            this.spec = spec;
            this.staticDims =
                    switch (spec.dispatchRule()) {
                        case DispatchRule.VisBufferClear clear -> clear.resolve(width, height);
                        case DispatchRule.FullScreen8x8 f -> f.resolve(width, height);
                        case DispatchRule.HalfScreen8x8 h -> h.resolve(width, height);
                        case DispatchRule.Tile32 t -> t.resolve(width, height);
                        case DispatchRule.HiZStageA16x16 hiz -> hiz.resolve(width, height);
                        case DispatchRule.Custom c -> c.toDimensions();
                        case DispatchRule.SectionSlots _,
                                DispatchRule.DynamicQuads64 _,
                                DispatchRule.HandRoiClear _,
                                DispatchRule.HandRoi8x8 _,
                                DispatchRule.Indirect _,
                                DispatchRule.ViewportIndirect _,
                                DispatchRule.Transfer _ ->
                                null;
                    };
            Map<String, ResourceAccessMode> coalesced =
                    BarrierPlanner.coalescePassUsages(spec.usages());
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
    private final int totalTiles;
    private final int hiZMipCount;
    private final HandTileRoi fullScreenRoi;
    private final CompiledPass[] worldPasses;
    private final CompiledPass[] handPasses;
    private final RuntimeResourceStateTracker tracker = new RuntimeResourceStateTracker();
    private PassBoundaryCaptureHook captureHook;

    /**
     * Creates a compiled production {@link RenderGraphExecutor} for the given viewport geometry.
     */
    public RenderGraphExecutor(int width, int height, boolean usesStorageImage) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Viewport must be positive, got " + width + "x" + height);
        }
        this.width = width;
        this.height = height;
        ViewportSizing sizing = ViewportSizing.compute(width, height, 4096, 4096);
        this.totalTiles = sizing.totalTiles();
        this.hiZMipCount = sizing.hiZMipCount();
        this.fullScreenRoi = HandTileRoi.fullScreen(width, height);
        this.worldPasses =
                flatten(
                        ProductionRenderGraphBuilder.buildWorldGraph(
                                        width, height, usesStorageImage)
                                .compile(width, height)
                                .livePasses(),
                        width,
                        height);
        this.handPasses =
                flatten(
                        ProductionRenderGraphBuilder.buildHandSubGraph(
                                        width, height, usesStorageImage)
                                .compile(width, height)
                                .livePasses(),
                        width,
                        height);
    }

    /**
     * @return compiled viewport width in pixels.
     */
    public int width() {
        return width;
    }

    /**
     * @return compiled viewport height in pixels.
     */
    public int height() {
        return height;
    }

    /**
     * @return active {@link RuntimeResourceStateTracker} instance.
     */
    public RuntimeResourceStateTracker stateTracker() {
        return tracker;
    }

    /** Resets all tracked GPU resource layouts (e.g. after viewport reallocation). */
    public void resetTracker() {
        tracker.resetAll();
    }

    /**
     * Installs or clears the cold-path pass-boundary capture hook ({@code null} on normal frames).
     */
    public void setCaptureHook(PassBoundaryCaptureHook hook) {
        this.captureHook = hook;
    }

    /** Executes the compiled World {@link RenderGraph} with zero per-frame heap allocations. */
    public void executeWorld(ExecutionParams params, RenderGraphCommandSink sink) {
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(sink, "sink");
        if (!params.mode().isEnabled()) {
            return;
        }
        tracker.beginFrame(params.preservePersistentHiZ());
        tracker.selectVisBufferHandle(
                sink.handleTable().handle(EngineGraphResource.VIS_BUFFER.ordinal()));
        executeCompiledPasses(worldPasses, params, sink, false);
    }

    /**
     * Executes the compiled ROI-scoped First-Person Hand {@link RenderGraph} enclosed in {@code
     * HAND_SUBFRAME} timestamps.
     */
    public void executeHand(ExecutionParams params, RenderGraphCommandSink sink) {
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(sink, "sink");
        if (!params.mode().isEnabled() || params.dynamicQuadCount() <= 0) {
            return;
        }
        tracker.beginSubFramePreservingBuffers();
        tracker.selectVisBufferHandle(
                sink.handleTable().handle(EngineGraphResource.VIS_BUFFER.ordinal()));
        sink.timestamp(GpuPassId.HAND_SUBFRAME, true);
        executeCompiledPasses(handPasses, params, sink, true);
        sink.timestamp(GpuPassId.HAND_SUBFRAME, false);
    }

    private void executeCompiledPasses(
            CompiledPass[] passes,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            boolean isHand) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        ComputeOutputTarget target = params.outputTarget();

        tracker.primeImage(
                EngineGraphResource.BLOCK_ATLAS,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                false);
        tracker.primeImage(
                EngineGraphResource.LIGHTMAP,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                false);
        tracker.primeImage(
                EngineGraphResource.VANILLA_SOLID_COLOR,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                false);
        tracker.primeImage(
                EngineGraphResource.VANILLA_SOLID_DEPTH,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                false);
        tracker.primeImage(
                EngineGraphResource.OUT_COLOR,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                target.initialColorLayout(),
                true);
        tracker.primeImage(
                EngineGraphResource.OUT_DEPTH,
                VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT,
                VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                target.initialDepthLayout(),
                true);

        GpuPassId openGroupTs = null;
        for (int i = 0; i < passes.length; i++) {
            CompiledPass pass = passes[i];
            RenderPassSpec spec = pass.spec;
            if (!shouldExecutePass(spec, params, isHand)) {
                continue;
            }
            GpuPassId groupTs = isHand ? null : spec.groupTimestampPass();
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

        sink.onPassBoundary("present_transition", true);
        if (captureHook != null) {
            captureHook.onPassBoundary("present_transition", true, isHand, tracker, sink);
        }
        tracker.transitionImages2(
                sink,
                handles,
                EngineGraphResource.OUT_COLOR,
                target.finalColorLayout(),
                EngineGraphResource.OUT_DEPTH,
                target.finalDepthLayout(),
                VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                false);
        sink.onPassBoundary("present_transition", false);
        if (captureHook != null) {
            captureHook.onPassBoundary("present_transition", false, isHand, tracker, sink);
        }
    }

    private void executePass(
            CompiledPass pass,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            RuntimeResourceStateTracker.ResourceHandleTable handles,
            boolean isHand) {
        RenderPassSpec spec = pass.spec;
        GpuPassId ts = spec.timestampPass();
        sink.onPassBoundary(spec.id(), true);
        if (captureHook != null) {
            captureHook.onPassBoundary(spec.id(), true, isHand, tracker, sink);
        }
        if (ts != null) {
            sink.timestamp(ts, true);
        }

        switch (spec.executionKind()) {
            case PRE_TRANSFER -> {
                tracker.prepareBuffersForTransferWrite(
                        sink, handles, pass.resOrdinals, pass.usageCount);
                sink.performPreFrameTransfers(isHand);
                for (int i = 0; i < pass.usageCount; i++) {
                    tracker.recordTransferBufferWrite(pass.resOrdinals[i]);
                }
                tracker.publishTransferBuffersToCompute(sink, handles);
                boolean seedVanillaSolid =
                        !isHand
                                && FramePassActivation.isActive(
                                        params.activePassMask(), ComputePassId.SEED_VANILLA_SOLID);
                if ((isHand || params.mode().isShaded()) && !seedVanillaSolid) {
                    tracker.transitionImages2(
                            sink,
                            handles,
                            EngineGraphResource.OUT_COLOR,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            EngineGraphResource.OUT_DEPTH,
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                            true);
                    sink.fastClearColorAndDepth(
                            handles.handle(EngineGraphResource.OUT_COLOR.ordinal()),
                            handles.handle(EngineGraphResource.OUT_DEPTH.ordinal()));
                }
            }
            case PHASE2_TRANSFER -> {
                tracker.prepareAndEmit(
                        sink, handles, pass.resOrdinals, pass.resModes, pass.usageCount);
                sink.performPhase2Transfers();
            }
            case COMPUTE -> {
                tracker.prepareAndEmit(
                        sink, handles, pass.resOrdinals, pass.resModes, pass.usageCount);
                dispatchComputePass(pass, params, sink, handles);
            }
        }

        if (ts != null) {
            sink.timestamp(ts, false);
        }
        sink.onPassBoundary(spec.id(), false);
        if (captureHook != null) {
            captureHook.onPassBoundary(spec.id(), false, isHand, tracker, sink);
        }
    }

    private void dispatchComputePass(
            CompiledPass pass,
            ExecutionParams params,
            RenderGraphCommandSink sink,
            RuntimeResourceStateTracker.ResourceHandleTable handles) {
        RenderPassSpec spec = pass.spec;
        ComputePassId passId = spec.computePassId();
        RenderPassSpec.PushConstantBinding pcBinding = spec.pushConstantBinding();
        sink.pushDescriptors(
                passId,
                pcBinding.hiZStage(),
                tracker.currentImageLayout(EngineGraphResource.HIZ_PYRAMID));

        switch (pcBinding) {
            case NONE -> {}
            case DYNAMIC_QUADS ->
                    sink.pushConstants2i(
                            passId, params.dynamicQuadCount(), params.dynamicQuadOffset());
            case HIZ_STAGE_A -> {
                int passAMips = Math.min(hiZMipCount, 5);
                sink.pushConstants6i(passId, 0, width, height, passAMips, width, height);
            }
            case HIZ_STAGE_B -> {
                int passBMips = Math.min(hiZMipCount - 5, 7);
                int mip4W = ViewportSizing.mipDim(width, 4);
                int mip4H = ViewportSizing.mipDim(height, 4);
                sink.pushConstants6i(passId, 1, mip4W, mip4H, passBMips, width, height);
            }
        }

        long indirectBuf = handles.handle(EngineGraphResource.INDIRECT_ARGS.ordinal());
        if (pass.staticDims != null) {
            sink.dispatch(pass.staticDims.x(), pass.staticDims.y(), pass.staticDims.z());
            return;
        }
        switch (spec.dispatchRule()) {
            case DispatchRule.SectionSlots s ->
                    sink.dispatch(s.resolveX(params.activeSectionSlots()), 1, 1);
            case DispatchRule.DynamicQuads64 q ->
                    sink.dispatch(q.resolveX(params.dynamicQuadCount()), 1, 1);
            case DispatchRule.HandRoiClear hc -> {
                HandTileRoi roi = resolveHandRoi(params);
                sink.dispatch(hc.resolveX(roi, totalTiles), 1, 1);
            }
            case DispatchRule.HandRoi8x8 _ -> {
                HandTileRoi roi = resolveHandRoi(params);
                sink.dispatch(roi.blit8x8WorkgroupsX(), roi.blit8x8WorkgroupsY(), 1);
            }
            case DispatchRule.Indirect ind -> sink.dispatchIndirect(indirectBuf, ind.byteOffset());
            case DispatchRule.ViewportIndirect vind ->
                    sink.dispatchIndirect(indirectBuf, vind.byteOffset(hiZMipCount));
            case DispatchRule.Transfer _ -> {}
            case DispatchRule.VisBufferClear _,
                    DispatchRule.FullScreen8x8 _,
                    DispatchRule.HalfScreen8x8 _,
                    DispatchRule.Tile32 _,
                    DispatchRule.HiZStageA16x16 _,
                    DispatchRule.Custom _ ->
                    throw new IllegalStateException(
                            "Expected pre-resolved staticDims for " + spec.id());
        }
    }

    private HandTileRoi resolveHandRoi(ExecutionParams params) {
        return params.handTileRoi() != null
                ? params.handTileRoi().clampToViewport(width, height)
                : fullScreenRoi;
    }

    static boolean shouldExecutePass(RenderPassSpec spec, ExecutionParams params, boolean isHand) {
        if (spec.stage() == RenderStageId.HIZ_PHASE2
                && !FramePassActivation.isPhase2Active(params.activePassMask())) {
            return false;
        }
        if (spec.computePassId() != null
                && !FramePassActivation.isActive(params.activePassMask(), spec.computePassId())) {
            return false;
        }
        return spec.condition().shouldExecute(params, isHand);
    }

    private static CompiledPass[] flatten(List<RenderPassSpec> specs, int width, int height) {
        CompiledPass[] out = new CompiledPass[specs.size()];
        for (int i = 0; i < specs.size(); i++) {
            out[i] = new CompiledPass(specs.get(i), width, height);
        }
        return out;
    }
}
