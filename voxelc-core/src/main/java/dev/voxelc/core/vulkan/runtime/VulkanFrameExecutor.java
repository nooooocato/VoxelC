package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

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
     * Records the full VoxelC compute pipeline for one frame and transitions {@code overlayColor} and
     * {@code overlayDepth} to {@code VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL} for Renderpearl's resolve pass.
     *
     * @param cmd                active Renderpearl {@link VkCommandBuffer}
     * @param pipelines          compiled {@link VulkanComputePipelineSet}
     * @param runtime            {@link VmaVulkanRuntime} owning arena pools and viewport resources
     * @param mode               active {@link DebugViewMode}
     * @param activeSectionSlots active section slot count ({@code >= 0})
     * @param frameUniformsBytes 272-byte {@code FrameUniforms} payload
     * @param shadingUniformsBytes 80-byte {@code ShadingUniforms} payload
     * @param blockAtlasView     Minecraft block atlas {@code VkImageView}
     * @param blockAtlasSampler  Minecraft block atlas {@code VkSampler}
     * @param lightmapView       Minecraft lightmap {@code VkImageView}
     * @param lightmapSampler    Minecraft lightmap {@code VkSampler}
     * @param dynamicQuadsBuffer optional Stream 2 SSBO handle ({@code 0L} if unused)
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
            long dynamicQuadsBuffer
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, null);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame with optional per-pass GPU timestamps.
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
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, 0, 0L, timestampSink);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame with Stream 2 dynamic quads,
     * bindless {@code set=1} descriptor set, and optional per-pass GPU timestamps.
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
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, bindlessDescriptorSet,
                null, timestampSink);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame with an explicit {@link ComputeOutputTarget}
     * (supporting zero-copy direct writes to host storage targets or internal VMA fallback).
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
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, bindlessDescriptorSet,
                outputTarget, BackendStrategyBundle.BASELINE, timestampSink);
    }

    /**
     * Records the full VoxelC compute pipeline for one frame using an initialization-time
     * assembled {@link BackendStrategyBundle} (zero capability branching in the hot loop).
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
            PassTimestampSink timestampSink
    ) {
        recordFrame(
                cmd, pipelines, runtime, mode, activeSectionSlots,
                frameUniformsBytes, shadingUniformsBytes,
                blockAtlasView, blockAtlasSampler, lightmapView, lightmapSampler,
                dynamicQuadsBuffer, dynamicQuadCount, bindlessDescriptorSet,
                outputTarget, strategies, null, timestampSink);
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
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(strategies, "strategies");
        if (strategies.visBufferStrategy().usesStorageImage()) {
            throw new UnsupportedOperationException(
                    "R64_UINT storage image visBuffer is not yet allocated in ViewportResources");
        }
        if (!shouldRecordMode(mode)) {
            return;
        }
        VmaVulkanRuntime.ViewportResources vr = runtime.viewportResources();
        if (vr == null) {
            throw new IllegalStateException("ViewportResources must be allocated before recordFrame");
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
        // vkCmdFillBuffer writes a GPU-side constant and moves no host data, so it is deliberately
        // not attributed to the PCIe ledger (FR-5 counts only vkCmdCopyBuffer/vkCmdUpdateBuffer).
        VK10.vkCmdFillBuffer(cmd, vr.occludedSectionList().buffer(), 0L, Integer.BYTES, 0);
        boolean runPhase2 = runtime.phase2SkipPolicy().shouldExecutePhase2(
                hiZMode, frameUniformsBytes, hadPendingUploads, dynamicQuadCount);
        emitTransferToComputeBarrier(cmd, runtime, vr, target);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSFER, false);

        long dynBuf = dynamicQuadsBuffer != 0L ? dynamicQuadsBuffer : poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, vr.visBuffer().buffer());
        long atlasView = blockAtlasView != 0L ? blockAtlasView : vr.hizPyramid().fullView();
        long atlasSmp = blockAtlasSampler != 0L ? blockAtlasSampler : vr.hizPyramid().sampler();
        long lmView = lightmapView != 0L ? lightmapView : vr.hizPyramid().fullView();
        long lmSmp = lightmapSampler != 0L ? lightmapSampler : vr.hizPyramid().sampler();

        int w = vr.sizing().width();
        int h = vr.sizing().height();

        // Pass 0: clear
        markTs(timestampSink, VulkanTimestampProfiler.Pass.CLEAR, true);
        pushDescriptors(cmd, pipelines.get(ComputePassId.CLEAR),
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.diagCounters().buffer())
                        .ssbo(vr.setupCountBuf().buffer())
                        .ssbo(vr.indirectDispatchArgs().buffer())
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(vr.occludedQuads().buffer()),
                false, 0L);
        VK10.vkCmdDispatch(cmd, Math.max(1, (w * h + 63) / 64), 1, 1);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.CLEAR, false);
        emitComputeBarrier(cmd);

        // Pass 1a: quad_setup
        markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP, true);
        recordQuadSetup(cmd, pipelines, runtime, vr, activeSectionSlots, atlasView, atlasSmp, bindlessDescriptorSet);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP, false);

        // Pass 1b: quad_setup_dynamic (Stream 2 dynamic entities, block entities, particles).
        // No barrier needed between 1a and 1b: both share buffers only via atomics and disjoint setupIdx.
        if (dynamicQuadCount > 0 && dynamicQuadsBuffer != 0L) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, true);
            recordQuadSetupDynamic(
                    cmd, pipelines, runtime, vr, dynBuf, dynamicQuadCount, atlasView, atlasSmp, bindlessDescriptorSet);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.QUAD_SETUP_DYNAMIC, false);
        }
        emitComputeBarrier(cmd);

        // Pass 2a: tile_prefix_sum
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM, true);
        bindTilePrefixSum(cmd, pipelines, runtime, vr);
        VK10.vkCmdDispatch(cmd, 2, 1, 1);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_PREFIX_SUM, false);
        emitComputeBarrier(cmd);

        // Pass 2b: tile_scatter (indirect [2] at +32)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_SCATTER, true);
        bindTileScatter(cmd, pipelines, runtime, vr);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.TILE_SCATTER, false);
        emitComputeBarrier(cmd);

        // Pass 3: raster_larrabee (indirect [0] at +0)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.RASTER_LARRABEE, true);
        recordRasterLarrabee(cmd, pipelines, runtime, vr, dynBuf, atlasView, atlasSmp, bindlessDescriptorSet);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.RASTER_LARRABEE, false);
        emitComputeBarrier(cmd);

        // Hi-Z build (Mip 0 + Mips 1..N-1)
        markTs(timestampSink, VulkanTimestampProfiler.Pass.HIZ_BUILD, true);
        recordHiZBuild(cmd, pipelines.get(ComputePassId.HIZ_BUILD), vr);
        markTs(timestampSink, VulkanTimestampProfiler.Pass.HIZ_BUILD, false);

        // Two-Phase Hi-Z Phase 2: re-test Phase-1 occluded sections against freshly built Hi-Z
        // and resurrect any newly visible sections into visBuffer before blit.
        // Safely skipped when stationary for >= 2 frames with zero uploads and zero dynamic quads.
        if (runPhase2) {
            markPhase2Timestamp(timestampSink, true);
            recordPhase2HiZResurrection(cmd, pipelines, runtime, vr, dynBuf, atlasView, atlasSmp, bindlessDescriptorSet);
            markPhase2Timestamp(timestampSink, false);
        }

        // Pass 4: Blit (Shaded split vs Debug)
        // BlitVoxel and BlitGeneral write strictly disjoint pixels (Stream 0 vs Stream 1/2) and neither
        // reads uOutColor/uOutDepth, so no compute barrier is needed between them in Path A.
        if (mode.isShaded()) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_VOXEL, true);
            recordBlitVoxel(cmd, pipelines.get(ComputePassId.BLIT_VOXEL), runtime, vr, target,
                    atlasView, atlasSmp, lmView, lmSmp);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_VOXEL, false);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_GENERAL, true);
            recordBlitGeneral(cmd, pipelines.get(ComputePassId.BLIT_GENERAL), runtime, vr, target,
                    dynBuf, atlasView, atlasSmp, lmView, lmSmp, bindlessDescriptorSet);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.BLIT_GENERAL, false);
        } else if (mode.isOverlay()) {
            markTs(timestampSink, VulkanTimestampProfiler.Pass.DEBUG_BLIT, true);
            recordDebugBlit(cmd, pipelines.get(ComputePassId.DEBUG_BLIT), runtime, vr, target, dynBuf);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.DEBUG_BLIT, false);
        }

        // Pass 5: raster_translucent (if mode dispatches translucent)
        if (mode.dispatchesTranslucent()) {
            emitComputeBarrier(cmd);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSLUCENT, true);
            recordRasterTranslucent(cmd, pipelines.get(ComputePassId.RASTER_TRANSLUCENT), runtime, vr, target,
                    dynBuf, atlasView, atlasSmp, lmView, lmSmp, bindlessDescriptorSet);
            markTs(timestampSink, VulkanTimestampProfiler.Pass.TRANSLUCENT, false);
        }

        // Final transition of output color & depth to declared final layout (e.g. SHADER_READ_ONLY_OPTIMAL)
        emitOverlayToShaderReadBarrier(cmd, target);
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

    private static void recordQuadSetup(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, int activeSectionSlots, long atlasView, long atlasSmp,
            long bindlessDescriptorSet
    ) {
        bindQuadSetup(cmd, pipelines, runtime, vr, atlasView, atlasSmp, bindlessDescriptorSet);
        VK10.vkCmdDispatch(cmd, Math.max(1, activeSectionSlots), 1, 1);
    }

    private static void recordQuadSetupDynamic(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, long dynBuf, int dynamicQuadCount,
            long atlasView, long atlasSmp, long bindlessDescriptorSet
    ) {
        VulkanComputePipelineSet.PassPipeline p = pipelines.get(ComputePassId.QUAD_SETUP_DYNAMIC);
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(dynBuf)
                        .ssbo(vr.rasterQuads().buffer())
                        .ssbo(vr.quadTileRects().buffer())
                        .ssbo(vr.setupCountBuf().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.diagCounters().buffer())
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.MATERIAL_TABLE, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.CUTOUT_ALPHA_MASK, fallback))
                        .sampler(atlasView, atlasSmp),
                true, bindlessDescriptorSet);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.ints(dynamicQuadCount);
            VK10.vkCmdPushConstants(cmd, p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        }
        VK10.vkCmdDispatch(cmd, Math.max(1, (dynamicQuadCount + 63) / 64), 1, 1);
    }

    private static void bindQuadSetup(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, long atlasView, long atlasSmp, long bindlessDescriptorSet
    ) {
        VulkanComputePipelineSet.PassPipeline p = pipelines.get(ComputePassId.QUAD_SETUP);
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.QUAD_DATA, fallback))
                        .ssbo(runtime.activeSectionOrder().buffer())
                        .ssbo(vr.rasterQuads().buffer())
                        .ssbo(vr.quadTileRects().buffer())
                        .ssbo(vr.setupCountBuf().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.occludedSectionList().buffer())
                        .ssbo(vr.diagCounters().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback))
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.MATERIAL_TABLE, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.CUTOUT_ALPHA_MASK, fallback))
                        .ssbo(vr.occludedQuads().buffer())
                        .sampler(vr.hizPyramid().fullView(), vr.hizPyramid().sampler())
                        .sampler(atlasView, atlasSmp),
                true, bindlessDescriptorSet);
    }

    private static void bindTilePrefixSum(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime, VmaVulkanRuntime.ViewportResources vr
    ) {
        pushDescriptors(cmd, pipelines.get(ComputePassId.TILE_PREFIX_SUM),
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.tileOffsets().buffer())
                        .ssbo(vr.tileCursors().buffer())
                        .ssbo(vr.activeTileWorkList().buffer())
                        .ssbo(vr.indirectDispatchArgs().buffer())
                        .ssbo(vr.diagCounters().buffer())
                        .ssbo(vr.setupCountBuf().buffer())
                        .ssbo(vr.occludedSectionList().buffer())
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(vr.occludedQuads().buffer()),
                false, 0L);
    }

    private static void bindTileScatter(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime, VmaVulkanRuntime.ViewportResources vr
    ) {
        pushDescriptors(cmd, pipelines.get(ComputePassId.TILE_SCATTER),
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(vr.quadTileRects().buffer())
                        .ssbo(vr.setupCountBuf().buffer())
                        .ssbo(vr.tileCursors().buffer())
                        .ssbo(vr.tileQuadIndices().buffer()),
                false, 0L);
    }

    private static void recordPhase2HiZResurrection(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, long dynBuf, long atlasView, long atlasSmp,
            long bindlessDescriptorSet
    ) {
        emitComputeToTransferBarrier(cmd);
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
            VK10.vkCmdUpdateBuffer(cmd, runtime.activeFrameUniforms().buffer(), FrameUniformsLayout.OFFSET_HIZ_PARAMS, phase2Mode);

            ByteBuffer zeroDispatch = stack.malloc(16);
            zeroDispatch.putInt(0, 0).putInt(4, 1).putInt(8, 1).putInt(12, 0);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_RASTER_LARRABEE_OFFSET, zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(),
                    indirectRasterLarrabeeCutoutOffset(vr.sizing().hiZMipCount()), zeroDispatch);
            VK10.vkCmdUpdateBuffer(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET, zeroDispatch);
        }
        emitPhase2TransferToComputeBarrier(cmd);

        // Phase 2a: quad_setup indirect over Phase-1 occluded sections (re-tested against fresh Hi-Z).
        bindQuadSetup(cmd, pipelines, runtime, vr, atlasView, atlasSmp, bindlessDescriptorSet);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_HIZ_RESURRECT_OFFSET);
        emitComputeBarrier(cmd);

        // Phase 2b: tile_prefix_sum for Bin 0 + Bin 1 (recomputes Bin 1 offsets/worklist if Bin 1 quads resurrected).
        bindTilePrefixSum(cmd, pipelines, runtime, vr);
        VK10.vkCmdDispatch(cmd, 2, 1, 1);
        emitComputeBarrier(cmd);

        // Phase 2c: tile_scatter (skips Phase-1 Bin 0 quads < setupCountBuf[1]; re-scatters all Bin 1 quads).
        bindTileScatter(cmd, pipelines, runtime, vr);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_TILE_SCATTER_OFFSET);
        emitComputeBarrier(cmd);

        // Phase 2d: raster_larrabee for resurrected opaque/cutout quads.
        recordRasterLarrabee(cmd, pipelines, runtime, vr, dynBuf, atlasView, atlasSmp, bindlessDescriptorSet);
        emitComputeBarrier(cmd);

        // Rebuild Hi-Z pyramid conditionally via indirect dispatch so 0-resurrection frames skip mip work.
        recordHiZBuildIndirect(cmd, pipelines.get(ComputePassId.HIZ_BUILD), vr);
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
     * Records a {@link VulkanTimestampProfiler.Pass#PHASE2} GPU timestamp boundary when a sink is present.
     *
     * @param sink    optional timestamp sink
     * @param isStart {@code true} for start, {@code false} for end
     */
    public static void markPhase2Timestamp(PassTimestampSink sink, boolean isStart) {
        markTs(sink, VulkanTimestampProfiler.Pass.PHASE2, isStart);
    }

    private static void recordRasterLarrabee(
            VkCommandBuffer cmd, VulkanComputePipelineSet pipelines, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, long dynBuf, long atlasView, long atlasSmp,
            long bindlessDescriptorSet
    ) {
        long indirectBuf = vr.indirectDispatchArgs().buffer();

        // 1. Opaque-only tiles (stripped bindings & zero Cutout branches for lower VGPR pressure).
        VulkanComputePipelineSet.PassPipeline opaquePipe = pipelines.get(ComputePassId.RASTER_LARRABEE);
        pushDescriptors(cmd, opaquePipe,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(vr.rasterQuads().buffer())
                        .ssbo(vr.tileOffsets().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.tileQuadIndices().buffer())
                        .ssbo(vr.activeTileWorkList().buffer())
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(vr.diagCounters().buffer()),
                false, 0L);
        VK10.vkCmdDispatchIndirect(cmd, indirectBuf, INDIRECT_RASTER_LARRABEE_OFFSET);

        // 2. Cutout-containing tiles (disjoint tile set from Opaque-only, so no barrier needed between them).
        VulkanComputePipelineSet.PassPipeline cutoutPipe = pipelines.get(ComputePassId.RASTER_LARRABEE_CUTOUT);
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, cutoutPipe,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(vr.rasterQuads().buffer())
                        .ssbo(vr.tileOffsets().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.tileQuadIndices().buffer())
                        .ssbo(vr.activeTileWorkList().buffer())
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback))
                        .ssbo(dynBuf)
                        .ssbo(vr.diagCounters().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.MATERIAL_TABLE, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.CUTOUT_ALPHA_MASK, fallback))
                        .sampler(atlasView, atlasSmp),
                true, bindlessDescriptorSet);
        VK10.vkCmdDispatchIndirect(cmd, indirectBuf, indirectRasterLarrabeeCutoutOffset(vr.sizing().hiZMipCount()));
    }

    private static void recordHiZBuild(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime.ViewportResources vr
    ) {
        recordHiZBuildInternal(cmd, p, vr, false);
    }

    private static void recordHiZBuildIndirect(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime.ViewportResources vr
    ) {
        recordHiZBuildInternal(cmd, p, vr, true);
    }

    private static void recordHiZBuildInternal(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            VmaVulkanRuntime.ViewportResources vr,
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
            pushDescriptors(cmd, p,
                    DESCRIPTOR_SCRATCH.get().reset()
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
            emitComputeBarrier(cmd);

            // Pass B: Mip 4 -> Mip 5..N-1 in a single 16x16 workgroup (1 dispatch + 1 barrier).
            if (mips > 5) {
                int passBMips = Math.min(mips - 5, 7);
                int mip4W = ViewportSizing.mipDim(w, 4);
                int mip4H = ViewportSizing.mipDim(h, 4);
                pushDescriptors(cmd, p,
                        DESCRIPTOR_SCRATCH.get().reset()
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
                emitComputeBarrier(cmd);
            }
        }
    }

    private static void recordBlitVoxel(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, ComputeOutputTarget target,
            long atlasView, long atlasSmp, long lmView, long lmSmp
    ) {
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(runtime.activeShadingUniforms().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.QUAD_DATA, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.MATERIAL_TABLE, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.BIOME_PALETTE, fallback))
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.LIGHT_GRID, fallback))
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.MATERIAL_VARIANTS, fallback))
                        .sampler(atlasView, atlasSmp)
                        .sampler(lmView, lmSmp)
                        .storageImg(target.colorView())
                        .storageImg(target.depthView()),
                false, 0L);
        VK10.vkCmdDispatch(cmd, Math.max(1, (vr.sizing().width() + 7) / 8),
                Math.max(1, (vr.sizing().height() + 7) / 8), 1);
    }

    private static void recordBlitGeneral(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, ComputeOutputTarget target,
            long dynBuf, long atlasView, long atlasSmp,
            long lmView, long lmSmp, long bindlessDescriptorSet
    ) {
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(runtime.activeShadingUniforms().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.LIGHT_GRID, fallback))
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback))
                        .ssbo(dynBuf)
                        .sampler(atlasView, atlasSmp)
                        .sampler(lmView, lmSmp)
                        .storageImg(target.colorView())
                        .storageImg(target.depthView()),
                false, bindlessDescriptorSet);
        VK10.vkCmdDispatch(cmd, Math.max(1, (vr.sizing().width() + 7) / 8),
                Math.max(1, (vr.sizing().height() + 7) / 8), 1);
    }

    private static void recordDebugBlit(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, ComputeOutputTarget target, long dynBuf
    ) {
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.QUAD_DATA, fallback))
                        .ssbo(vr.visBuffer().buffer())
                        .ssbo(vr.tileTotalCounts().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback))
                        .ssbo(dynBuf)
                        .sampler(vr.hizPyramid().fullView(), vr.hizPyramid().sampler())
                        .storageImg(target.colorView())
                        .storageImg(target.depthView()),
                false, 0L);
        VK10.vkCmdDispatch(cmd, Math.max(1, (vr.sizing().width() + 7) / 8),
                Math.max(1, (vr.sizing().height() + 7) / 8), 1);
    }

    private static void recordRasterTranslucent(
            VkCommandBuffer cmd, VulkanComputePipelineSet.PassPipeline p, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, ComputeOutputTarget target,
            long dynBuf, long atlasView, long atlasSmp,
            long lmView, long lmSmp, long bindlessDescriptorSet
    ) {
        long fallback = vr.visBuffer().buffer();
        pushDescriptors(cmd, p,
                DESCRIPTOR_SCRATCH.get().reset()
                        .ssbo(runtime.activeFrameUniforms().buffer())
                        .ssbo(runtime.activeShadingUniforms().buffer())
                        .ssbo(vr.rasterQuads().buffer())
                        .ssbo(vr.tileOffsets().buffer())
                        .ssbo(vr.tileCounts().buffer())
                        .ssbo(vr.tileQuadIndices().buffer())
                        .ssbo(vr.activeTileWorkList().buffer())
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.SECTION_META, fallback))
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.STATIC_GENERAL_QUAD, fallback))
                        .ssbo(dynBuf)
                        .ssbo(poolOrFallback(runtime, ArenaPoolId.LIGHT_GRID, fallback))
                        .ssbo(vr.diagCounters().buffer())
                        .sampler(atlasView, atlasSmp)
                        .sampler(lmView, lmSmp)
                        .sampler(vr.hizPyramid().fullView(), vr.hizPyramid().sampler())
                        .storageImg(target.depthView())
                        .storageImg(target.colorView()),
                false, bindlessDescriptorSet);
        VK10.vkCmdDispatchIndirect(cmd, vr.indirectDispatchArgs().buffer(), INDIRECT_RASTER_TRANSLUCENT_OFFSET);
    }

    private static final class DescriptorScratch {
        final long[] ssbos = new long[20];
        final long[] samplerViews = new long[4];
        final long[] samplers = new long[4];
        final long[] storageImages = new long[8];
        int ssboCount;
        int samplerCount;
        int storageImgCount;

        DescriptorScratch reset() {
            ssboCount = 0;
            samplerCount = 0;
            storageImgCount = 0;
            return this;
        }

        DescriptorScratch ssbo(long h) {
            ssbos[ssboCount++] = h;
            return this;
        }

        DescriptorScratch sampler(long view, long smp) {
            samplerViews[samplerCount] = view;
            samplers[samplerCount++] = smp;
            return this;
        }

        DescriptorScratch storageImg(long view) {
            storageImages[storageImgCount++] = view;
            return this;
        }
    }

    private static final ThreadLocal<DescriptorScratch> DESCRIPTOR_SCRATCH =
            ThreadLocal.withInitial(DescriptorScratch::new);

    private static void pushDescriptors(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet.PassPipeline p,
            DescriptorScratch desc,
            boolean imageSamplersAreReadOnly,
            long bindlessDescriptorSet
    ) {
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p.pipeline());
        int ssboCount = desc.ssboCount;
        int samplerCount = desc.samplerCount;
        int storageImgCount = desc.storageImgCount;
        int total = ssboCount + samplerCount + storageImgCount;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(total, stack);
            VkDescriptorBufferInfo.Buffer bufInfos = ssboCount > 0
                    ? VkDescriptorBufferInfo.calloc(ssboCount, stack)
                    : null;
            int totalImgInfos = samplerCount + storageImgCount;
            VkDescriptorImageInfo.Buffer imgInfos = totalImgInfos > 0
                    ? VkDescriptorImageInfo.calloc(totalImgInfos, stack)
                    : null;

            int idx = 0;
            for (int i = 0; i < ssboCount; i++) {
                bufInfos.get(i).set(desc.ssbos[i], 0L, VK10.VK_WHOLE_SIZE);
                writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                        .dstBinding(idx).descriptorCount(1)
                        .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(bufInfos.slice(i, 1));
                idx++;
            }
            int imgCursor = 0;
            if (samplerCount > 0) {
                int layout = imageSamplersAreReadOnly
                        ? VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                        : VK10.VK_IMAGE_LAYOUT_GENERAL;
                for (int i = 0; i < samplerCount; i++) {
                    imgInfos.get(imgCursor).set(desc.samplers[i], desc.samplerViews[i], layout);
                    writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                            .dstBinding(idx).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .pImageInfo(imgInfos.slice(imgCursor, 1));
                    imgCursor++;
                    idx++;
                }
            }
            if (storageImgCount > 0) {
                for (int i = 0; i < storageImgCount; i++) {
                    imgInfos.get(imgCursor).set(VK10.VK_NULL_HANDLE, desc.storageImages[i], VK10.VK_IMAGE_LAYOUT_GENERAL);
                    writes.get(idx).sType(VK10.VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                            .dstBinding(idx).descriptorCount(1)
                            .descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                            .pImageInfo(imgInfos.slice(imgCursor, 1));
                    imgCursor++;
                    idx++;
                }
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(
                    cmd, VK10.VK_PIPELINE_BIND_POINT_COMPUTE, p.pipelineLayout(), 0, writes);
            if (bindlessDescriptorSet != 0L && p.passId().descriptorPlan().usesBindlessSet1()) {
                VK10.vkCmdBindDescriptorSets(
                        cmd,
                        VK10.VK_PIPELINE_BIND_POINT_COMPUTE,
                        p.pipelineLayout(),
                        1,
                        stack.longs(bindlessDescriptorSet),
                        null);
            }
        }
    }

    private static void emitTransferToComputeBarrier(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime,
            VmaVulkanRuntime.ViewportResources vr, ComputeOutputTarget target
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT);

            VkImageMemoryBarrier2.Buffer imgBarriers = VkImageMemoryBarrier2.calloc(3, stack);
            boolean initialized = runtime.viewportImagesInitialized();
            int hizOldLayout = initialized
                    ? VK10.VK_IMAGE_LAYOUT_GENERAL : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
            initImageBarrier(imgBarriers.get(0), vr.hizPyramid().image(), vr.sizing().hiZMipCount(), hizOldLayout);
            initImageBarrier(imgBarriers.get(1), target.colorImage(), 1, target.initialColorLayout());
            initImageBarrier(imgBarriers.get(2), target.depthImage(), 1, target.initialDepthLayout());

            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem)
                    .pImageMemoryBarriers(imgBarriers);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
            runtime.markViewportImagesInitialized();
        }
    }

    private static void initImageBarrier(VkImageMemoryBarrier2 b, long image, int mips, int oldLayout) {
        b.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT)
                .srcAccessMask(VK13.VK_ACCESS_2_MEMORY_WRITE_BIT)
                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
                .oldLayout(oldLayout)
                .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(mips).baseArrayLayer(0).layerCount(1));
    }

    private static void emitComputeToTransferBarrier(VkCommandBuffer cmd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    private static void emitPhase2TransferToComputeBarrier(VkCommandBuffer cmd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                            | VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT
                            | VK13.VK_ACCESS_2_SHADER_WRITE_BIT
                            | VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT);
            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    private static void emitComputeBarrier(VkCommandBuffer cmd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                            | VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT
                            | VK13.VK_ACCESS_2_SHADER_WRITE_BIT
                            | VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT);
            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    private static void emitOverlayToShaderReadBarrier(
            VkCommandBuffer cmd, ComputeOutputTarget target
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer imgs = VkImageMemoryBarrier2.calloc(2, stack);
            transitionToFinalLayout(imgs.get(0), target.colorImage(), target.finalColorLayout());
            transitionToFinalLayout(imgs.get(1), target.depthImage(), target.finalDepthLayout());
            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pImageMemoryBarriers(imgs);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    private static void transitionToFinalLayout(VkImageMemoryBarrier2 b, long image, int newLayout) {
        b.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                .srcAccessMask(VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT)
                .dstAccessMask(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1));
    }

    private static long poolOrFallback(VmaVulkanRuntime runtime, ArenaPoolId pool, long fallback) {
        long h = runtime.poolBufferHandle(pool);
        return h != 0L ? h : fallback;
    }
}
