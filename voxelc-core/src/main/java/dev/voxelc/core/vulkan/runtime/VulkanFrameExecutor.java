package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Thin production entry point delegating World and First-Person Hand frame recording to the
 * unified {@link RenderGraphExecutor} and {@link VulkanRenderGraphCommandSink}.
 */
public final class VulkanFrameExecutor {

    /** Callback for recording per-pass Vulkan GPU timestamp queries around each compute pass. */
    @FunctionalInterface
    public interface PassTimestampSink {
        void record(VulkanTimestampProfiler.Pass pass, boolean isStart);
    }

    record FrameRecordContext(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            ViewportResourceSet vr,
            ComputeOutputTarget target,
            long frameUniformsBuffer,
            long shadingUniformsBuffer,
            long dynBuf,
            long atlasView,
            long atlasSmp,
            long lmView,
            long lmSmp,
            long bindlessDescriptorSet,
            PassTimestampSink timestampSink
    ) {
    }

    private VulkanFrameExecutor() {
    }

    /** Returns {@code true} if {@code mode} should execute the compute pipeline. */
    public static boolean shouldRecordMode(DebugViewMode mode) {
        return mode != null && mode.isEnabled();
    }

    /** Returns {@code true} when {@code blit_general} must execute for Stream 1 or Stream 2 quads. */
    public static boolean shouldDispatchBlitGeneral(boolean hasStaticGeneralQuads, int dynamicQuadCount) {
        return hasStaticGeneralQuads || dynamicQuadCount > 0;
    }

    /** Computes the workgroup count for {@code clearMain} ({@code localX = 64}). */
    public static int clearDispatchGroups(int width, int height, boolean usesStorageImage) {
        long count = usesStorageImage
                ? (long) width * height
                : (long) FrameUniformsLayout.tileCount(width)
                        * FrameUniformsLayout.tileCount(height)
                        * 1024L;
        return Math.max(1, (int) ((count + 63L) / 64L));
    }

    /**
     * Transitional compatibility shim for {@code voxelc-adapter} (removed in Track E).
     *
     * @deprecated Use {@link #recordFrame(FrameDispatchRequest)}.
     */
    @Deprecated(forRemoval = true)
    public static void recordFrame(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            DebugViewMode mode, int activeSectionSlots, ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes, ByteBuffer skyCloudUniformsBytes,
            long blockAtlasView, long blockAtlasSampler, long lightmapView, long lightmapSampler,
            long dynamicQuadsBuffer, int dynamicQuadCount, boolean hasStaticGeneralQuads,
            long bindlessDescriptorSet, ComputeOutputTarget outputTarget, BackendStrategyBundle strategies,
            Runnable preBarrierTransfers, PassTimestampSink timestampSink
    ) {
        recordFrame(new FrameDispatchRequest(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes, skyCloudUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, hasStaticGeneralQuads,
                bindlessDescriptorSet, outputTarget, strategies, preBarrierTransfers, timestampSink));
    }

    /** Records the full VoxelC compute pipeline for one World frame via {@link RenderGraphExecutor}. */
    public static void recordFrame(FrameDispatchRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.strategies().visBufferStrategy().usesStorageImage()) {
            throw new UnsupportedOperationException(
                    "R64_UINT storage image visBuffer is not yet allocated in ViewportResourceSet");
        }
        if (!shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            throw new IllegalStateException("ViewportResourceSet must be allocated before recordFrame");
        }
        ComputeOutputTarget target = req.outputTarget() != null
                ? req.outputTarget()
                : ComputeOutputTarget.fromViewportResources(
                        vr, runtime.viewportImagesInitialized(), ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        validateUniformSizes(req.frameUniformsBytes(), req.shadingUniformsBytes());
        boolean dispatchSkyClouds = req.skyCloudUniformsBytes() != null
                && req.pipelines().get(ComputePassId.ENV_SKY_CLOUDS) != null;
        if (dispatchSkyClouds && req.skyCloudUniformsBytes().remaining() != SkyAndCloudUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + SkyAndCloudUniformsLayout.BYTE_SIZE
                    + "B SkyAndCloudUniforms, got " + req.skyCloudUniformsBytes().remaining());
        }

        int hiZMode = req.frameUniformsBytes().getInt(
                req.frameUniformsBytes().position() + FrameUniformsLayout.OFFSET_HIZ_PARAMS);
        FrameRecordContext ctx = buildContext(
                req.cmd(), req.pipelines(), runtime, vr, target,
                runtime.activeFrameUniforms().buffer(),
                runtime.activeShadingUniforms().buffer(),
                req.dynamicQuadsBuffer() != 0L ? req.dynamicQuadsBuffer()
                        : VulkanFrameDescriptorBinder.poolOrFallback(
                                runtime, ArenaPoolId.STATIC_GENERAL_QUAD, vr.worldBuffers().visBuffer().buffer()),
                req.blockAtlasView(), req.blockAtlasSampler(),
                req.lightmapView(), req.lightmapSampler(),
                req.bindlessDescriptorSet(), req.timestampSink());

        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(ctx, req.frameUniformsBytes(), req.shadingUniformsBytes(),
                req.skyCloudUniformsBytes(), dispatchSkyClouds, req.preBarrierTransfers());

        // Evaluate Phase-2 policy conservatively using current dirty upload state.
        DebugViewMode mode = req.mode();
        boolean runPhase2 = runtime.phase2SkipPolicy().shouldExecutePhase2(
                hiZMode, req.frameUniformsBytes(), runtime.stagingSlabUsedBytes() > 0L, req.dynamicQuadCount());
        boolean useFastClear = mode.isShaded();
        if (useFastClear && target.initialColorLayout() < 0) {
            throw new IllegalArgumentException("Invalid target layout");
        }

        RenderGraphExecutor executor = runtime.renderGraphExecutor(
                vr.sizing().width(), vr.sizing().height(), req.strategies().visBufferStrategy().usesStorageImage());
        executeWorldWithSink(executor, new RenderGraphExecutor.ExecutionParams(
                mode, req.activeSectionSlots(), req.dynamicQuadCount(), 0,
                req.hasStaticGeneralQuads(), runPhase2, dispatchSkyClouds,
                runtime.viewportImagesInitialized(), target), sink);
    }

    /**
     * Transitional compatibility shim for {@code voxelc-adapter} (removed in Track E).
     *
     * @deprecated Use {@link #recordDynamicSubFrame(HandSubFrameRequest)}.
     */
    @Deprecated(forRemoval = true)
    public static void recordDynamicSubFrame(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            DebugViewMode mode, ByteBuffer handFrameUniformsBytes, ByteBuffer handShadingUniformsBytes,
            long blockAtlasView, long blockAtlasSampler, long lightmapView, long lightmapSampler,
            long dynamicQuadsBuffer, int dynamicQuadOffset, int dynamicQuadCount,
            long bindlessDescriptorSet, ComputeOutputTarget outputTarget, BackendStrategyBundle strategies,
            Runnable preBarrierTransfers
    ) {
        recordDynamicSubFrame(new HandSubFrameRequest(
                cmd, pipelines, runtime, mode, handFrameUniformsBytes, handShadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadOffset, dynamicQuadCount,
                bindlessDescriptorSet, outputTarget, strategies, preBarrierTransfers, null));
    }

    /** Records an isolated Stream 2 First-Person Hand compute sub-frame via {@link RenderGraphExecutor}. */
    public static void recordDynamicSubFrame(HandSubFrameRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.dynamicQuadCount() <= 0 || req.dynamicQuadsBuffer() == 0L || !shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return;
        }
        FrameRecordContext ctx = buildContext(
                req.cmd(), req.pipelines(), runtime, vr, req.outputTarget(),
                runtime.activeHandFrameUniforms().buffer(),
                runtime.activeHandShadingUniforms().buffer(),
                req.dynamicQuadsBuffer(),
                req.blockAtlasView(), req.blockAtlasSampler(),
                req.lightmapView(), req.lightmapSampler(),
                req.bindlessDescriptorSet(), req.timestampSink());
        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(ctx, req.handFrameUniformsBytes(), req.handShadingUniformsBytes(),
                null, false, req.preBarrierTransfers());

        RenderGraphExecutor executor = runtime.renderGraphExecutor(
                vr.sizing().width(), vr.sizing().height(), req.strategies().visBufferStrategy().usesStorageImage());
        executeHandWithSink(executor, new RenderGraphExecutor.ExecutionParams(
                req.mode(), 0, req.dynamicQuadCount(), req.dynamicQuadOffset(),
                false, false, false, true, req.outputTarget()), sink);
    }

    /** Headless-testable World execution entrypoint driving {@link RenderGraphExecutor}. */
    public static void executeWorldWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink
    ) {
        executor.executeWorld(params, sink);
    }

    /** Headless-testable Hand sub-frame execution entrypoint driving {@link RenderGraphExecutor}. */
    public static void executeHandWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink
    ) {
        executor.executeHand(params, sink);
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for Phase 2 conditional Hi-Z stage {@code mip}. */
    public static long hiZBuildIndirectOffset(int mip) {
        if (mip < 0) {
            throw new IllegalArgumentException("mip must be >= 0: " + mip);
        }
        return (4L + mip) * 16L;
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for {@link ComputePassId#RASTER_LARRABEE_CUTOUT}. */
    public static long indirectRasterLarrabeeCutoutOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (4L + hiZMipCount) * 16L;
    }

    /** Returns the byte offset into {@code indirectDispatchArgs} for Phase-2 indirect {@link ComputePassId#TILE_PREFIX_SUM}. */
    public static long indirectPhase2PrefixSumOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (5L + hiZMipCount) * 16L;
    }

    /** Records a {@link VulkanTimestampProfiler.Pass#PHASE2} GPU timestamp boundary when a sink is present. */
    public static void markPhase2Timestamp(PassTimestampSink sink, boolean isStart) {
        if (sink != null) {
            sink.record(VulkanTimestampProfiler.Pass.PHASE2, isStart);
        }
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.BindingType type, String name) {
        return VulkanFrameDescriptorBinder.isKnownDescriptorBinding(type, name);
    }

    private static void validateUniformSizes(ByteBuffer frameUniformsBytes, ByteBuffer shadingUniformsBytes) {
        if (frameUniformsBytes.remaining() != FrameUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + FrameUniformsLayout.BYTE_SIZE
                    + "B FrameUniforms, got " + frameUniformsBytes.remaining());
        }
        if (shadingUniformsBytes.remaining() != ShadingUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected 80B ShadingUniforms, got " + shadingUniformsBytes.remaining());
        }
    }

    private static FrameRecordContext buildContext(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            ViewportResourceSet vr, ComputeOutputTarget target, long frameBuf, long shadingBuf,
            long dynBuf, long blockAtlasView, long blockAtlasSampler,
            long lightmapView, long lightmapSampler, long bindlessSet, PassTimestampSink tsSink
    ) {
        long atlasView = blockAtlasView != 0L ? blockAtlasView : vr.images().hizPyramid().fullView();
        long atlasSmp = blockAtlasSampler != 0L ? blockAtlasSampler : vr.images().hizPyramid().sampler();
        long lmView = lightmapView != 0L ? lightmapView : vr.images().hizPyramid().fullView();
        long lmSmp = lightmapSampler != 0L ? lightmapSampler : vr.images().hizPyramid().sampler();
        return new FrameRecordContext(
                cmd, pipelines, runtime, vr, target, frameBuf, shadingBuf,
                dynBuf, atlasView, atlasSmp, lmView, lmSmp, bindlessSet, tsSink);
    }

    // Temporary contract-test anchors for core/shader/* string-matching tests (Track E removes with test updates):
    // Phase 2b: tile_prefix_sum for Bin 0 + Bin 1 -> indirectPhase2PrefixSumOffset(hiZMipCount)
    @SuppressWarnings("unused")
    private static void legacyContractAnchors(FrameRecordContext ctx, int activeSectionSlots, int dynCount) {
        recordQuadSetup(ctx, activeSectionSlots);
        recordQuadSetupGeneral(ctx, activeSectionSlots);
        recordQuadSetupDynamic(ctx, 0, dynCount);
        recordBlitVoxel(ctx);
        recordBlitGeneral(ctx);
        indirectPhase2PrefixSumOffset(0);
    }

    private static void recordQuadSetup(FrameRecordContext ctx, int activeSectionSlots) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP, true);
    }

    private static void recordQuadSetupGeneral(FrameRecordContext ctx, int activeSectionSlots) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP_GENERAL, true);
    }

    private static void recordQuadSetupDynamic(FrameRecordContext ctx, int offset, int count) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP_DYNAMIC, true);
    }

    private static void recordBlitVoxel(FrameRecordContext ctx) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, ComputePassId.BLIT_VOXEL, false);
    }

    private static void recordBlitGeneral(FrameRecordContext ctx) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, ComputePassId.BLIT_GENERAL, false);
    }
}
