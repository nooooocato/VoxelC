package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Objects;

/**
 * Records the live Vulkan compute pass sequence onto a Renderpearl {@link VkCommandBuffer}
 * matching Spec Sections 3.4 and 4.4.
 */
public final class VulkanFrameExecutor {

    private static final long INDIRECT_RASTER_LARRABEE_OFFSET = 0L;
    private static final long INDIRECT_RASTER_TRANSLUCENT_OFFSET = 16L;
    private static final long INDIRECT_TILE_SCATTER_OFFSET = 32L;
    private static final long INDIRECT_HIZ_RESURRECT_OFFSET = 48L;

    /** Callback for recording per-pass Vulkan GPU timestamp queries around each compute pass. */
    @FunctionalInterface
    public interface PassTimestampSink {
        void record(VulkanTimestampProfiler.Pass pass, boolean isStart);
    }

    private VulkanFrameExecutor() {
    }

    /**
     * Returns {@code true} if {@code mode} should execute the compute pipeline.
     *
     * @param mode active {@link DebugViewMode}
     * @return {@code true} when active
     */
    public static boolean shouldRecordMode(DebugViewMode mode) {
        return mode != null && mode.isEnabled();
    }

    /**
     * Returns {@code true} when full-screen {@code blit_general} must be dispatched because at least
     * one Stream 1 static general quad or Stream 2 dynamic quad is active this frame (FR-3.1).
     */
    public static boolean shouldDispatchBlitGeneral(boolean hasStaticGeneralQuads, int dynamicQuadCount) {
        return hasStaticGeneralQuads || dynamicQuadCount > 0;
    }

    /**
     * Computes the workgroup count for {@code clearMain} ({@code localX = 64}), covering padded
     * {@code totalTiles * 1024} entries for Tile-Subblock-Major SSBO or {@code width * height} for R64 image.
     */
    public static int clearDispatchGroups(int width, int height, boolean usesStorageImage) {
        long count = usesStorageImage
                ? (long) width * height
                : (long) FrameUniformsLayout.tileCount(width)
                        * FrameUniformsLayout.tileCount(height)
                        * 1024L;
        return Math.max(1, (int) ((count + 63L) / 64L));
    }

    /**
     * Records the full VoxelC compute pipeline for one frame using an initialization-time
     * assembled {@link BackendStrategyBundle} and an optional pre-barrier transfer hook executed
     * inside the {@link VulkanTimestampProfiler.Pass#TRANSFER} window.
     */
    public static void recordFrame(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            int activeSectionSlots,
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            long blockAtlasView,
            long blockAtlasSampler,
            long lightmapView,
            long lightmapSampler,
            long dynamicQuadsBuffer,
            int dynamicQuadCount,
            long bindlessDescriptorSet,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes, null,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, true,
                bindlessDescriptorSet, outputTarget, strategies,
                preBarrierTransfers, timestampSink);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame, conditionally skipping
     * {@code blit_general} when neither Stream 1 nor Stream 2 quads are active.
     */
    public static void recordFrame(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            int activeSectionSlots,
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            long blockAtlasView,
            long blockAtlasSampler,
            long lightmapView,
            long lightmapSampler,
            long dynamicQuadsBuffer,
            int dynamicQuadCount,
            boolean hasStaticGeneralQuads,
            long bindlessDescriptorSet,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes, null,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, hasStaticGeneralQuads,
                bindlessDescriptorSet, outputTarget, strategies,
                preBarrierTransfers, timestampSink);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame, including optional GPU skybox &amp;
     * clouds raymarching ({@code ENV_SKY_CLOUDS}) when {@code skyCloudUniformsBytes != null}.
     */
    public static void recordFrame(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            int activeSectionSlots,
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            ByteBuffer skyCloudUniformsBytes,
            long blockAtlasView,
            long blockAtlasSampler,
            long lightmapView,
            long lightmapSampler,
            long dynamicQuadsBuffer,
            int dynamicQuadCount,
            boolean hasStaticGeneralQuads,
            long bindlessDescriptorSet,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            PassTimestampSink timestampSink
    ) {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(strategies, "strategies");
        if (strategies.visBufferStrategy().usesStorageImage()) {
            throw new UnsupportedOperationException(
                    "R64_UINT storage image visBuffer is not yet allocated in ViewportResourceSet");
        }
        if (!shouldRecordMode(mode)) {
            return;
        }
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            throw new IllegalStateException("ViewportResourceSet must be allocated before recordFrame");
        }
        ComputeOutputTarget target = outputTarget != null
                ? outputTarget
                : ComputeOutputTarget.fromViewportResources(
                        vr, runtime.viewportImagesInitialized(), ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        if (frameUniformsBytes.remaining() != FrameUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + FrameUniformsLayout.BYTE_SIZE
                    + "B FrameUniforms, got " + frameUniformsBytes.remaining());
        }
        if (shadingUniformsBytes.remaining() != ShadingUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected 80B ShadingUniforms, got " + shadingUniformsBytes.remaining());
        }
        boolean dispatchSkyClouds = skyCloudUniformsBytes != null
                && pipelines.get(ComputePassId.ENV_SKY_CLOUDS) != null;
        if (dispatchSkyClouds && skyCloudUniformsBytes.remaining() != SkyAndCloudUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException("Expected " + SkyAndCloudUniformsLayout.BYTE_SIZE
                    + "B SkyAndCloudUniforms, got " + skyCloudUniformsBytes.remaining());
        }

        int hiZMode = frameUniformsBytes.getInt(frameUniformsBytes.position() + FrameUniformsLayout.OFFSET_HIZ_PARAMS);

        // FR-5: the TRANSFER window covers every PCIe staging/update copy plus the transfer->compute
        // barrier that publishes them. It is opened before the first byte is staged and closed right
        // after the barrier, so all host-to-device traffic is attributed to exactly one GPU window.
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSFER, true);
        if (preBarrierTransfers != null) {
            preBarrierTransfers.run();
        }
        boolean hadPendingUploads = runtime.flushPendingUploads(cmd);
        markStagingUpdate(cmd, runtime, runtime.activeFrameUniforms(), frameUniformsBytes);
        markStagingUpdate(cmd, runtime, runtime.activeShadingUniforms(), shadingUniformsBytes);
        if (dispatchSkyClouds) {
            markStagingUpdate(cmd, runtime, runtime.activeSkyCloudUniforms(), skyCloudUniformsBytes);
        }
        // vkCmdFillBuffer writes a GPU-side constant and moves no host data, so it is deliberately
        // not attributed to the PCIe ledger (FR-5 counts only vkCmdCopyBuffer/vkCmdUpdateBuffer).
        VK10.vkCmdFillBuffer(cmd, vr.occludedSectionList().buffer(), 0L, Integer.BYTES, 0);
        boolean runPhase2 = runtime.phase2SkipPolicy().shouldExecutePhase2(
                hiZMode, frameUniformsBytes, hadPendingUploads, dynamicQuadCount);
        VulkanSync2.emitTransferToComputeBarrier(cmd, runtime, vr, target, mode.isShaded());
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSFER, false);

        long dynBuf = dynamicQuadsBuffer != 0L ? dynamicQuadsBuffer
                : VulkanFrameDescriptorBinder.poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, vr.visBuffer().buffer());
        long atlasView = blockAtlasView != 0L ? blockAtlasView : vr.hizPyramid().fullView();
        long atlasSmp = blockAtlasSampler != 0L ? blockAtlasSampler : vr.hizPyramid().sampler();
        long lmView = lightmapView != 0L ? lightmapView : vr.hizPyramid().fullView();
        long lmSmp = lightmapSampler != 0L ? lightmapSampler : vr.hizPyramid().sampler();
        FrameRecordContext ctx = new FrameRecordContext(
                cmd, pipelines, runtime, vr, target,
                runtime.activeFrameUniforms().buffer(),
                runtime.activeShadingUniforms().buffer(),
                dynBuf, atlasView, atlasSmp, lmView, lmSmp, bindlessDescriptorSet, timestampSink);

        int w = vr.sizing().width();
        int h = vr.sizing().height();

        // Pass 0: clear
        markTs(timestampSink, VulkanTimestampProfiler.Pass.CLEAR, true);
        pushPlanDescriptors(ctx, ComputePassId.CLEAR, false);
        VK10.vkCmdDispatch(
                cmd,
                clearDispatchGroups(w, h, strategies.visBufferStrategy().usesStorageImage()),
                1,
                1);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.CLEAR, false);
        VulkanSync2.emitComputeBarrier(cmd);

        // Pass 1a: quad_setup (Stream 0 Voxel) + quad_setup_general (Stream 1 General/Cutout, barrier-free)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP, true);
        recordQuadSetup(ctx, activeSectionSlots);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP, false);
        if (hasStaticGeneralQuads) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_GENERAL, true);
            recordQuadSetupGeneral(ctx, activeSectionSlots);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_GENERAL, false);
        }

        // Pass 1b: quad_setup_dynamic (Stream 2 dynamic entities, block entities, particles).
        // No barrier needed between 1a and 1b: both share buffers only via atomics and disjoint setupIdx.
        if (dynamicQuadCount > 0 && dynamicQuadsBuffer != 0L) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, true);
            recordQuadSetupDynamic(ctx, 0, dynamicQuadCount);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, false);
        }
        VulkanSync2.emitComputeBarrier(cmd);

        // Pass 2a: tile_prefix_sum
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM, true);
        pushPlanDescriptors(ctx, ComputePassId.TILE_PREFIX_SUM, false);
        VK10.vkCmdDispatch(cmd, 2, 1, 1);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM, false);
        VulkanSync2.emitComputeBarrier(cmd);

        // Pass 2b: tile_scatter (indirect [2] at +32)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_SCATTER, true);
        pushPlanDescriptors(ctx, ComputePassId.TILE_SCATTER, false);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_SCATTER, false);
        VulkanSync2.emitComputeBarrier(cmd);

        // Pass 3: raster_larrabee (indirect [0] at +0)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.RASTER_LARRABEE, true);
        recordRasterLarrabee(ctx);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.RASTER_LARRABEE, false);
        VulkanSync2.emitComputeBarrier(cmd);

        // Hi-Z build (Mip 0 + Mips 1..N-1)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.HIZ_BUILD, true);
        recordHiZBuild(cmd, pipelines.get(ComputePassId.HIZ_BUILD), vr);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.HIZ_BUILD, false);

        // Two-Phase Hi-Z Phase 2: re-test Phase-1 occluded sections against freshly built Hi-Z
        if (runPhase2) {
            markPhase2Timestamp(timestampSink, true);
            recordPhase2HiZResurrection(ctx, hasStaticGeneralQuads);
            markPhase2Timestamp(timestampSink, false);
        }

        // Pass 4: Blit (Shaded split vs Debug)
        // BlitVoxel and BlitGeneral write strictly disjoint pixels (Stream 0 vs Stream 1/2) and neither
        // reads uOutColor/uOutDepth, so no compute barrier is needed between them in Path A.
        if (mode.isShaded()) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_VOXEL, true);
            recordBlitVoxel(ctx);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_VOXEL, false);
            if (shouldDispatchBlitGeneral(hasStaticGeneralQuads, dynamicQuadCount)) {
                markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_GENERAL, true);
                recordBlitGeneral(ctx);
                markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_GENERAL, false);
            }
            if (dispatchSkyClouds) {
                VulkanSync2.emitComputeBarrier(cmd);
                recordSkyAndClouds(ctx);
            }
        } else if (mode.isOverlay()) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.DEBUG_BLIT, true);
            recordDebugBlit(ctx);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.DEBUG_BLIT, false);
        }

        // Pass 5: raster_translucent (if mode dispatches translucent)
        if (mode.dispatchesTranslucent()) {
            VulkanSync2.emitComputeBarrier(cmd);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSLUCENT, true);
            recordRasterTranslucent(ctx);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSLUCENT, false);
        }

        // Final transition of output color & depth to declared final layout (e.g. SHADER_READ_ONLY_OPTIMAL)
        VulkanSync2.emitOverlayToShaderReadBarrier(cmd, target);
    }

    /**
     * Records an isolated Stream 2 compute sub-frame (used for First-Person Hand / held items in
     * {@code GameRenderer.render3dHud}) using separate ReBAR-safe uniform buffers and clearing
     * {@code outputTarget} to transparent {@code (0,0,0,0)} before rasterization.
     */
    public static void recordDynamicSubFrame(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            ByteBuffer handFrameUniformsBytes,
            ByteBuffer handShadingUniformsBytes,
            long blockAtlasView,
            long blockAtlasSampler,
            long lightmapView,
            long lightmapSampler,
            long dynamicQuadsBuffer,
            int dynamicQuadOffset,
            int dynamicQuadCount,
            long bindlessDescriptorSet,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers
    ) {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(strategies, "strategies");
        Objects.requireNonNull(outputTarget, "outputTarget");
        if (dynamicQuadCount <= 0 || dynamicQuadsBuffer == 0L || !shouldRecordMode(mode)) {
            return;
        }
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return;
        }
        if (preBarrierTransfers != null) {
            preBarrierTransfers.run();
        }
        markStagingUpdate(cmd, runtime, runtime.activeHandFrameUniforms(), handFrameUniformsBytes);
        markStagingUpdate(cmd, runtime, runtime.activeHandShadingUniforms(), handShadingUniformsBytes);
        VulkanSync2.emitTransferToComputeBarrier(cmd, runtime, vr, outputTarget, true);

        long atlasView = blockAtlasView != 0L ? blockAtlasView : vr.hizPyramid().fullView();
        long atlasSmp = blockAtlasSampler != 0L ? blockAtlasSampler : vr.hizPyramid().sampler();
        long lmView = lightmapView != 0L ? lightmapView : vr.hizPyramid().fullView();
        long lmSmp = lightmapSampler != 0L ? lightmapSampler : vr.hizPyramid().sampler();
        FrameRecordContext ctx = new FrameRecordContext(
                cmd, pipelines, runtime, vr, outputTarget,
                runtime.activeHandFrameUniforms().buffer(),
                runtime.activeHandShadingUniforms().buffer(),
                dynamicQuadsBuffer, atlasView, atlasSmp, lmView, lmSmp, bindlessDescriptorSet, null);

        int w = vr.sizing().width();
        int h = vr.sizing().height();
        pushPlanDescriptors(ctx, ComputePassId.CLEAR, false);
        VK10.vkCmdDispatch(
                cmd, clearDispatchGroups(w, h, strategies.visBufferStrategy().usesStorageImage()), 1, 1);
        VulkanSync2.emitComputeBarrier(cmd);

        recordQuadSetupDynamic(ctx, dynamicQuadOffset, dynamicQuadCount);
        VulkanSync2.emitComputeBarrier(cmd);

        pushPlanDescriptors(ctx, ComputePassId.TILE_PREFIX_SUM, false);
        VK10.vkCmdDispatch(cmd, 2, 1, 1);
        VulkanSync2.emitComputeBarrier(cmd);

        pushPlanDescriptors(ctx, ComputePassId.TILE_SCATTER, false);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET);
        VulkanSync2.emitComputeBarrier(cmd);

        recordRasterLarrabee(ctx);
        VulkanSync2.emitComputeBarrier(cmd);

        if (mode.isShaded()) {
            recordBlitGeneral(ctx);
        } else if (mode.isOverlay()) {
            recordDebugBlit(ctx);
        }
        if (mode.dispatchesTranslucent()) {
            VulkanSync2.emitComputeBarrier(cmd);
            recordRasterTranslucent(ctx);
        }
        VulkanSync2.emitOverlayToShaderReadBarrier(cmd, outputTarget);
    }

    private static void markTs(PassTimestampSink sink, VulkanTimestampProfiler.Pass pass, boolean isStart) {
        if (sink != null) {
            sink.record(pass, isStart);
        }
    }

    /** Writes a uniform/SSBO buffer via ReBAR direct-write when mapped, or {@code vkCmdUpdateBuffer} fallback. */
    private static void markStagingUpdate(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime, VmaVulkanRuntime.GpuBuffer dst, ByteBuffer src) {
        runtime.writeBufferOrUpdate(cmd, dst, 0L, src);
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

    private static void recordQuadSetup(FrameRecordContext ctx, int activeSectionSlots) {
        pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP, true);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, activeSectionSlots), 1, 1);
    }

    private static void recordQuadSetupGeneral(FrameRecordContext ctx, int activeSectionSlots) {
        pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP_GENERAL, true);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, activeSectionSlots), 1, 1);
    }

    private static void recordQuadSetupDynamic(
            FrameRecordContext ctx, int dynamicQuadOffset, int dynamicQuadCount) {
        VulkanComputePipelineSet.PassPipeline p = ctx.pipelines().get(ComputePassId.QUAD_SETUP_DYNAMIC);
        pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP_DYNAMIC, true);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.ints(dynamicQuadCount, dynamicQuadOffset);
            VK10.vkCmdPushConstants(ctx.cmd(), p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        }
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, (dynamicQuadCount + 63) / 64), 1, 1);
    }

    private static void recordSkyAndClouds(FrameRecordContext ctx) {
        pushPlanDescriptors(ctx, ComputePassId.ENV_SKY_CLOUDS, false);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, (ctx.vr().sizing().width() + 7) / 8),
                Math.max(1, (ctx.vr().sizing().height() + 7) / 8), 1);
    }

    private static void recordPhase2HiZResurrection(FrameRecordContext ctx, boolean hasStaticGeneralQuads) {
        VkCommandBuffer cmd = ctx.cmd();
        ViewportResourceSet vr = ctx.vr();
        VulkanSync2.emitComputeToTransferBarrier(cmd);
        long bin0ByteSize = (long) vr.sizing().totalTiles() * Integer.BYTES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Watermark Phase-1 setupCountBuf[0] -> setupCountBuf[1] so Phase-2 tile_scatter skips Phase-1 Bin 0 quads.
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                    .srcOffset(0L).dstOffset(Integer.BYTES).size(Integer.BYTES);
            VK10.vkCmdCopyBuffer(cmd, vr.setupCountBuf().buffer(), vr.setupCountBuf().buffer(), copy);

            // Clear Bin 0 tileCounts only (preserving Bin 1 translucent counts from Phase 1).
            VK10.vkCmdFillBuffer(cmd, vr.tileCounts().buffer(), 0L, bin0ByteSize, 0);

            // Patch hiZParams.x = 2 in FrameUniforms and reset Bin 0 / tile_scatter indirect dispatch counts.
            ByteBuffer phase2Mode = stack.malloc(Integer.BYTES);
            phase2Mode.putInt(0, 2);
            VK10.vkCmdUpdateBuffer(cmd, ctx.runtime().activeFrameUniforms().buffer(), FrameUniformsLayout.OFFSET_HIZ_PARAMS, phase2Mode);

            ByteBuffer zeroDispatch = stack.malloc(16);
            zeroDispatch.putInt(0, 0).putInt(4, 1).putInt(8, 1).putInt(12, 0);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_RASTER_LARRABEE_OFFSET, zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(),
                    indirectRasterLarrabeeCutoutOffset(vr.sizing().hiZMipCount()), zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET, zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), hiZBuildIndirectOffset(0), zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), hiZBuildIndirectOffset(1), zeroDispatch);
        }
        VulkanSync2.emitPhase2TransferToComputeBarrier(cmd);

        // Phase 2a: quad_setup (Stream 0) + quad_setup_general (Stream 1, barrier-free) indirect over Phase-1 occluded sections.
        pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP, true);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_HIZ_RESURRECT_OFFSET);
        if (hasStaticGeneralQuads) {
            pushPlanDescriptors(ctx, ComputePassId.QUAD_SETUP_GENERAL, true);
            VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_HIZ_RESURRECT_OFFSET);
        }
        VulkanSync2.emitComputeBarrier(cmd);

        // Phase 2b: tile_prefix_sum for Bin 0 + Bin 1 (indirect-gated so 0-occluded frames execute zero workgroups).
        pushPlanDescriptors(ctx, ComputePassId.TILE_PREFIX_SUM, false);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(),
                indirectPhase2PrefixSumOffset(vr.sizing().hiZMipCount()));
        VulkanSync2.emitComputeBarrier(cmd);

        // Phase 2c: tile_scatter (skips Phase-1 Bin 0 quads < setupCountBuf[1]; re-scatters all Bin 1 quads).
        pushPlanDescriptors(ctx, ComputePassId.TILE_SCATTER, false);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET);
        VulkanSync2.emitComputeBarrier(cmd);

        // Phase 2d: raster_larrabee for resurrected opaque/cutout quads.
        recordRasterLarrabee(ctx);
        VulkanSync2.emitComputeBarrier(cmd);

        // Rebuild Hi-Z pyramid conditionally via indirect dispatch so 0-resurrection frames skip mip work.
        recordHiZBuildIndirect(cmd, ctx.pipelines().get(ComputePassId.HIZ_BUILD), vr);
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for Phase 2 conditional Hi-Z mip {@code mip}.
     *
     * @param mip Hi-Z mip level ({@code >= 0})
     * @return byte offset {@code (4L + mip) * 16L}
     */
    public static long hiZBuildIndirectOffset(int mip) {
        if (mip < 0) {
            throw new IllegalArgumentException("mip must be >= 0: " + mip);
        }
        return (4L + mip) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for {@link ComputePassId#RASTER_LARRABEE_CUTOUT}.
     *
     * @param hiZMipCount Hi-Z mip level count ({@code >= 0})
     * @return byte offset {@code (4L + hiZMipCount) * 16L}
     */
    public static long indirectRasterLarrabeeCutoutOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (4L + hiZMipCount) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for Phase-2 indirect {@link ComputePassId#TILE_PREFIX_SUM}.
     *
     * @param hiZMipCount Hi-Z mip level count ({@code >= 0})
     * @return byte offset {@code (5L + hiZMipCount) * 16L}
     */
    public static long indirectPhase2PrefixSumOffset(int hiZMipCount) {
        if (hiZMipCount < 0) {
            throw new IllegalArgumentException("hiZMipCount must be >= 0: " + hiZMipCount);
        }
        return (5L + hiZMipCount) * 16L;
    }

    /**
     * Records a {@link VulkanTimestampProfiler.Pass#PHASE2} GPU timestamp boundary when a sink is present.
     *
     * @param sink    optional timestamp sink
     * @param isStart {@code true} for start, {@code false} for end
     */
    public static void markPhase2Timestamp(PassTimestampSink sink, boolean isStart) {
        markTs(sink, VulkanTimestampProfiler.Pass.PHASE2, isStart);
    }

    private static void recordRasterLarrabee(FrameRecordContext ctx) {
        long indirectBuf = ctx.vr().indirectDispatchArgs().buffer();
        // 1. Opaque-only tiles (stripped bindings & zero Cutout branches for lower VGPR pressure).
        pushPlanDescriptors(ctx, ComputePassId.RASTER_LARRABEE, false);
        VK10.vkCmdDispatchIndirect(ctx.cmd(), indirectBuf, INDIRECT_RASTER_LARRABEE_OFFSET);
        // 2. Cutout-containing tiles (disjoint tile set from Opaque-only, so no barrier needed between them).
        pushPlanDescriptors(ctx, ComputePassId.RASTER_LARRABEE_CUTOUT, true);
        VK10.vkCmdDispatchIndirect(ctx.cmd(), indirectBuf,
                indirectRasterLarrabeeCutoutOffset(ctx.vr().sizing().hiZMipCount()));
    }

    private static void recordHiZBuild(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, ViewportResourceSet vr
    ) {
        recordHiZBuildInternal(cmd, p, vr, false);
    }

    private static void recordHiZBuildIndirect(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, ViewportResourceSet vr
    ) {
        recordHiZBuildInternal(cmd, p, vr, true);
    }

    private static void recordHiZBuildInternal(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            ViewportResourceSet vr,
            boolean indirect
    ) {
        int w = vr.sizing().width();
        int h = vr.sizing().height();
        int mips = vr.sizing().hiZMipCount();
        long[] mipViews = vr.hizPyramid().mipViews();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.mallocInt(6);
            int lastMip = Math.max(0, mips - 1);

            // Pass A: visBuffer -> Mip 0..4 in 16x16 workgroups (1 dispatch + 1 barrier).
            int passAMips = Math.min(mips, 5);
            PushDescriptorWriter.pushDescriptors(cmd, p,
                    PushDescriptorWriter.scratch()
                            .ssbo(vr.visBuffer().buffer())
                            .storageImg(mipViews[0])
                            .storageImg(mipViews[0])
                            .storageImg(mipViews[Math.min(1, lastMip)])
                            .storageImg(mipViews[Math.min(2, lastMip)])
                            .storageImg(mipViews[Math.min(3, lastMip)])
                            .storageImg(mipViews[Math.min(4, lastMip)])
                            .storageImg(mipViews[Math.min(4, lastMip)])
                            .storageImg(mipViews[Math.min(4, lastMip)]),
                    false, 0L);
            pc.put(0, 0).put(1, w).put(2, h).put(3, passAMips).put(4, w).put(5, h);
            VK10.vkCmdPushConstants(cmd, p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
            if (indirect) {
                VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), hiZBuildIndirectOffset(0));
            } else {
                VK10.vkCmdDispatch(cmd, Math.max(1, (w + 15) / 16), Math.max(1, (h + 15) / 16), 1);
            }
            VulkanSync2.emitComputeBarrier(cmd);

            // Pass B: Mip 4 -> Mip 5..N-1 in a single 16x16 workgroup (1 dispatch + 1 barrier).
            if (mips > 5) {
                int passBMips = Math.min(mips - 5, 7);
                int mip4W = ViewportSizing.mipDim(w, 4);
                int mip4H = ViewportSizing.mipDim(h, 4);
                PushDescriptorWriter.pushDescriptors(cmd, p,
                        PushDescriptorWriter.scratch()
                                .ssbo(vr.visBuffer().buffer())
                                .storageImg(mipViews[4])
                                .storageImg(mipViews[5])
                                .storageImg(mipViews[Math.min(6, lastMip)])
                                .storageImg(mipViews[Math.min(7, lastMip)])
                                .storageImg(mipViews[Math.min(8, lastMip)])
                                .storageImg(mipViews[Math.min(9, lastMip)])
                                .storageImg(mipViews[Math.min(10, lastMip)])
                                .storageImg(mipViews[Math.min(11, lastMip)]),
                        false, 0L);
                pc.put(0, 1).put(1, mip4W).put(2, mip4H).put(3, passBMips).put(4, w).put(5, h);
                VK10.vkCmdPushConstants(cmd, p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                if (indirect) {
                    VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), hiZBuildIndirectOffset(1));
                } else {
                    VK10.vkCmdDispatch(cmd, 1, 1, 1);
                }
                VulkanSync2.emitComputeBarrier(cmd);
            }
        }
    }

    private static void recordBlitVoxel(FrameRecordContext ctx) {
        pushPlanDescriptors(ctx, ComputePassId.BLIT_VOXEL, false);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, (ctx.vr().sizing().width() + 7) / 8),
                Math.max(1, (ctx.vr().sizing().height() + 7) / 8), 1);
    }

    private static void recordBlitGeneral(FrameRecordContext ctx) {
        pushPlanDescriptors(ctx, ComputePassId.BLIT_GENERAL, false);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, (ctx.vr().sizing().width() + 7) / 8),
                Math.max(1, (ctx.vr().sizing().height() + 7) / 8), 1);
    }

    private static void recordDebugBlit(FrameRecordContext ctx) {
        pushPlanDescriptors(ctx, ComputePassId.DEBUG_BLIT, false);
        VK10.vkCmdDispatch(ctx.cmd(), Math.max(1, (ctx.vr().sizing().width() + 7) / 8),
                Math.max(1, (ctx.vr().sizing().height() + 7) / 8), 1);
    }

    private static void recordRasterTranslucent(FrameRecordContext ctx) {
        pushPlanDescriptors(ctx, ComputePassId.RASTER_TRANSLUCENT, false);
        VK10.vkCmdDispatchIndirect(ctx.cmd(), ctx.vr().indirectDispatchArgs().buffer(), INDIRECT_RASTER_TRANSLUCENT_OFFSET);
    }

    private static void pushPlanDescriptors(
            FrameRecordContext ctx,
            ComputePassId passId,
            boolean imageSamplersAreReadOnly) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, passId, imageSamplersAreReadOnly);
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.BindingType type, String name) {
        return VulkanFrameDescriptorBinder.isKnownDescriptorBinding(type, name);
    }
}
