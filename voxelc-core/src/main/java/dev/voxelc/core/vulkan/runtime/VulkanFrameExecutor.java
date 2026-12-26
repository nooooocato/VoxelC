package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.ShadingUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.DispatchRule;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;

/**
 * Thin production entry point delegating World and First-Person Hand frame recording to the unified
 * {@link RenderGraphExecutor}, {@link FrameResourceTableFiller}, and {@link
 * VulkanRenderGraphCommandSink}.
 */
public final class VulkanFrameExecutor {

    /** Callback for recording per-pass Vulkan GPU timestamp queries around each compute pass. */
    @FunctionalInterface
    public interface PassTimestampSink {
        void record(GpuPassId pass, boolean isStart);
    }

    /** Reusable zero-allocation recording context backed by {@link FrameResourceTable}. */
    static final class FrameRecordContext {
        private VkCommandBuffer cmd;
        private VulkanComputePipelineSet pipelines;
        private VmaVulkanRuntime runtime;
        private ViewportResourceSet vr;
        private final FrameResourceTable table;
        private int effectiveShaderModeId;
        private long bindlessDescriptorSet;
        private PassTimestampSink timestampSink;

        FrameRecordContext(FrameResourceTable table) {
            this.table = Objects.requireNonNull(table, "table");
        }

        void rebind(
                VkCommandBuffer cmd,
                VulkanComputePipelineSet pipelines,
                VmaVulkanRuntime runtime,
                ViewportResourceSet vr,
                int effectiveShaderModeId,
                long bindlessDescriptorSet,
                PassTimestampSink timestampSink) {
            this.cmd = cmd;
            this.pipelines = pipelines;
            this.runtime = runtime;
            this.vr = vr;
            this.effectiveShaderModeId = effectiveShaderModeId;
            this.bindlessDescriptorSet = bindlessDescriptorSet;
            this.timestampSink = timestampSink;
        }

        VkCommandBuffer cmd() {
            return cmd;
        }

        VulkanComputePipelineSet pipelines() {
            return pipelines;
        }

        VmaVulkanRuntime runtime() {
            return runtime;
        }

        ViewportResourceSet vr() {
            return vr;
        }

        FrameResourceTable table() {
            return table;
        }

        int effectiveShaderModeId() {
            return effectiveShaderModeId;
        }

        long bindlessDescriptorSet() {
            return bindlessDescriptorSet;
        }

        PassTimestampSink timestampSink() {
            return timestampSink;
        }
    }

    private VulkanFrameExecutor() {}

    /** Returns {@code true} if {@code mode} should execute the compute pipeline. */
    public static boolean shouldRecordMode(DebugViewMode mode) {
        return mode != null && mode.isEnabled();
    }

    /**
     * Returns {@code true} when {@code blit_general} must execute for Stream 1 or Stream 2 quads.
     */
    public static boolean shouldDispatchBlitGeneral(
            boolean hasStaticGeneralQuads, int dynamicQuadCount) {
        return hasStaticGeneralQuads || dynamicQuadCount > 0;
    }

    /** Computes the workgroup count for {@code clearMain} ({@code localX = 64}). */
    public static int clearDispatchGroups(int width, int height, boolean usesStorageImage) {
        return DispatchRule.clearDispatchGroups(width, height, usesStorageImage);
    }

    /**
     * Records the full VoxelC compute pipeline for one World frame via {@link RenderGraphExecutor}.
     */
    public static void recordFrame(FrameDispatchRequest req) {
        Objects.requireNonNull(req, "req");
        if (!shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            throw new IllegalStateException(
                    "ViewportResourceSet must be allocated before recordFrame");
        }
        ComputeOutputTarget target =
                req.outputTarget() != null
                        ? req.outputTarget()
                        : vr.toComputeOutputTarget(
                                runtime.viewportImagesInitialized(),
                                ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        validateUniformSizes(req.frameUniformsBytes(), req.shadingUniformsBytes());
        boolean dispatchSkyClouds =
                req.skyCloudUniformsBytes() != null
                        && req.pipelines().get(ComputePassId.ENV_SKY_CLOUDS) != null;
        if (req.skyCloudUniformsBytes() != null
                && req.skyCloudUniformsBytes().remaining() != SkyAndCloudUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException(
                    "Expected "
                            + SkyAndCloudUniformsLayout.BYTE_SIZE
                            + "B SkyAndCloudUniforms, got "
                            + req.skyCloudUniformsBytes().remaining());
        }

        int hiZMode =
                req.frameUniformsBytes()
                        .getInt(
                                req.frameUniformsBytes().position()
                                        + FrameUniformsLayout.OFFSET_HIZ_PARAMS);
        FrameDispatchRequest.VanillaSolidSeedInput vanillaSeed = req.vanillaSolidSeed();
        boolean hasVanillaSolidSeed =
                req.mode().isShaded()
                        && vanillaSeed.isActive()
                        && req.pipelines().get(ComputePassId.SEED_VANILLA_SOLID) != null;
        int effectiveShaderModeId =
                req.frameUniformsBytes()
                        .getInt(
                                req.frameUniformsBytes().position()
                                        + FrameUniformsLayout.OFFSET_BIN_AND_DEBUG
                                        + 4);
        long worldVisBuf = vr.worldVisBuffer(runtime.activeFrameIndex()).buffer();
        FrameRecordContext ctx = runtime.reusableRecordContext();
        FrameResourceTableFiller.fill(
                ctx.table(),
                runtime,
                vr,
                target,
                worldVisBuf,
                req.dynamicQuadsBuffer(),
                req.externalTextures(),
                vanillaSeed,
                false);
        ctx.table()
                .validateRequired(
                        computeRequiredResourceMask(
                                false,
                                dispatchSkyClouds,
                                hasVanillaSolidSeed,
                                req.mode().dispatchesTranslucent()));
        ctx.rebind(
                req.cmd(),
                req.pipelines(),
                runtime,
                vr,
                effectiveShaderModeId,
                req.externalTextures().bindlessDescriptorSet(),
                req.timestampSink());

        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(
                ctx,
                req.frameUniformsBytes(),
                req.shadingUniformsBytes(),
                req.skyCloudUniformsBytes(),
                dispatchSkyClouds,
                hasVanillaSolidSeed,
                null,
                req.preBarrierTransfers());

        DebugViewMode mode = req.mode();
        boolean runPhase2 =
                runtime.phase2SkipPolicy()
                        .shouldExecutePhase2(
                                hiZMode,
                                req.frameUniformsBytes(),
                                runtime.hasPendingUploads(),
                                req.dynamicQuadCount());
        if (mode.isShaded() && target.initialColorLayout() < 0) {
            throw new IllegalArgumentException("Invalid target layout");
        }

        RenderGraphExecutor executor =
                runtime.renderGraphExecutor(vr.sizing().width(), vr.sizing().height(), false);
        long activePassMask =
                FramePassActivation.worldMask(
                        mode,
                        req.hasStaticGeneralQuads(),
                        req.dynamicQuadCount(),
                        runPhase2,
                        dispatchSkyClouds,
                        hasVanillaSolidSeed,
                        req.renderDebugFilter());
        boolean labeled = VulkanDebugUtils.beginLabel(req.cmd(), "World");
        try {
            executeWorldWithSink(
                    executor,
                    new RenderGraphExecutor.ExecutionParams(
                            mode,
                            req.activeSectionSlots(),
                            req.dynamicQuadCount(),
                            0,
                            activePassMask,
                            runtime.viewportImagesInitialized(),
                            target),
                    sink);
            recordAsyncSectionVisibilityReadback(req.cmd(), runtime);
        } finally {
            VulkanDebugUtils.endLabel(req.cmd(), labeled);
        }
    }

    private static void recordAsyncSectionVisibilityReadback(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime) {
        long srcBuf = runtime.sectionVisibleBitsBufferHandle();
        VmaVulkanRuntime.GpuBuffer dstRing =
                runtime.sectionVisibleReadbackBuffer(runtime.activeUniformSlot());
        if (srcBuf == 0L || dstRing == null || dstRing.buffer() == 0L) {
            return;
        }
        long byteSize = VmaVulkanRuntime.SECTION_VISIBLE_BITS_BYTES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier2.Buffer barriers = VkBufferMemoryBarrier2.calloc(2, stack);
            barriers.get(0)
                    .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                    .srcStageMask(
                            VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
                                    | VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .srcAccessMask(
                            VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT
                                    | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(srcBuf)
                    .offset(0L)
                    .size(byteSize);
            barriers.get(1)
                    .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                    .srcStageMask(
                            VK13.VK_PIPELINE_STAGE_2_COPY_BIT | VK13.VK_PIPELINE_STAGE_2_HOST_BIT)
                    .srcAccessMask(
                            VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT | VK13.VK_ACCESS_2_HOST_READ_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(dstRing.buffer())
                    .offset(0L)
                    .size(byteSize);
            VkDependencyInfo dep =
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pBufferMemoryBarriers(barriers);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);

            VkBufferCopy.Buffer copy =
                    VkBufferCopy.malloc(1, stack).srcOffset(0L).dstOffset(0L).size(byteSize);
            VK10.vkCmdCopyBuffer(cmd, srcBuf, dstRing.buffer(), copy);
            runtime.transferStats().recordReadback(byteSize, 1);

            barriers.get(0)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_READ_BIT)
                    .dstStageMask(
                            VK13.VK_PIPELINE_STAGE_2_CLEAR_BIT
                                    | VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
            barriers.get(1)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COPY_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_HOST_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_HOST_READ_BIT);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    /**
     * Records an isolated Stream 2 First-Person Hand compute sub-frame via {@link
     * RenderGraphExecutor}.
     */
    public static void recordHandSubFrame(HandSubFrameRequest req) {
        Objects.requireNonNull(req, "req");
        if (req.dynamicQuadCount() <= 0
                || req.dynamicQuadsBuffer() == 0L
                || !shouldRecordMode(req.mode())) {
            return;
        }
        VmaVulkanRuntime runtime = req.runtime();
        ViewportResourceSet vr = runtime.viewportResources();
        if (vr == null) {
            return;
        }
        validateUniformSizes(req.handFrameUniformsBytes(), req.handShadingUniformsBytes());
        HandTileRoi resolvedRoi =
                req.handTileRoi() != null
                        ? req.handTileRoi()
                                .clampToViewport(vr.sizing().width(), vr.sizing().height())
                        : HandTileRoi.fullScreen(vr.sizing().width(), vr.sizing().height());
        int effectiveShaderModeId =
                req.handFrameUniformsBytes()
                        .getInt(
                                req.handFrameUniformsBytes().position()
                                        + FrameUniformsLayout.OFFSET_BIN_AND_DEBUG
                                        + 4);
        long handVisBuf = vr.handVisBuffer(runtime.activeFrameIndex()).buffer();
        FrameRecordContext ctx = runtime.reusableRecordContext();
        FrameResourceTableFiller.fill(
                ctx.table(),
                runtime,
                vr,
                req.outputTarget(),
                handVisBuf,
                req.dynamicQuadsBuffer(),
                req.externalTextures(),
                FrameDispatchRequest.VanillaSolidSeedInput.NONE,
                true);
        ctx.table()
                .validateRequired(
                        computeRequiredResourceMask(
                                true, false, false, req.mode().dispatchesTranslucent()));
        ctx.rebind(
                req.cmd(),
                req.pipelines(),
                runtime,
                vr,
                effectiveShaderModeId,
                req.externalTextures().bindlessDescriptorSet(),
                req.timestampSink());
        VulkanRenderGraphCommandSink sink = runtime.commandSink();
        sink.bind(
                ctx,
                req.handFrameUniformsBytes(),
                req.handShadingUniformsBytes(),
                null,
                false,
                false,
                resolvedRoi,
                req.preBarrierTransfers());

        RenderGraphExecutor executor =
                runtime.renderGraphExecutor(vr.sizing().width(), vr.sizing().height(), false);
        long activePassMask = FramePassActivation.handMask(req.mode(), req.dynamicQuadCount());
        boolean labeled = VulkanDebugUtils.beginLabel(req.cmd(), "Hand");
        try {
            executeHandWithSink(
                    executor,
                    new RenderGraphExecutor.ExecutionParams(
                            req.mode(),
                            0,
                            req.dynamicQuadCount(),
                            req.dynamicQuadOffset(),
                            activePassMask,
                            true,
                            req.outputTarget(),
                            resolvedRoi),
                    sink);
        } finally {
            VulkanDebugUtils.endLabel(req.cmd(), labeled);
        }
    }

    /** Headless-testable World execution entrypoint driving {@link RenderGraphExecutor}. */
    public static void executeWorldWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink) {
        executor.executeWorld(params, sink);
    }

    /**
     * Headless-testable Hand sub-frame execution entrypoint driving {@link RenderGraphExecutor}.
     */
    public static void executeHandWithSink(
            RenderGraphExecutor executor,
            RenderGraphExecutor.ExecutionParams params,
            RenderGraphCommandSink sink) {
        executor.executeHand(params, sink);
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for Phase 2 conditional Hi-Z stage
     * {@code mip}.
     */
    public static long hiZBuildIndirectOffset(int mip) {
        if (mip < 0) {
            throw new IllegalArgumentException("mip must be >= 0: " + mip);
        }
        return (4L + mip) * 16L;
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for {@link
     * ComputePassId#RASTER_LARRABEE_CUTOUT}.
     */
    public static long indirectRasterLarrabeeCutoutOffset(int hiZMipCount) {
        return DispatchRule.indirectRasterLarrabeeCutoutOffset(hiZMipCount);
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for {@link
     * ComputePassId#RASTER_MICRO_CUTOUT}.
     */
    public static long indirectRasterMicroCutoutOffset(int hiZMipCount) {
        return DispatchRule.indirectRasterMicroCutoutOffset(hiZMipCount);
    }

    /**
     * Returns the byte offset into {@code indirectDispatchArgs} for Phase-2 indirect {@link
     * ComputePassId#TILE_PREFIX_SUM}.
     */
    public static long indirectPhase2PrefixSumOffset(int hiZMipCount) {
        return DispatchRule.indirectPhase2PrefixSumOffset(hiZMipCount);
    }

    /** Records a {@link GpuPassId#PHASE2} GPU timestamp boundary when a sink is present. */
    public static void markPhase2Timestamp(PassTimestampSink sink, boolean isStart) {
        if (sink != null) {
            sink.record(GpuPassId.PHASE2, isStart);
        }
    }

    static boolean isKnownDescriptorBinding(DescriptorPlan.DescriptorBinding binding) {
        return VulkanFrameDescriptorBinder.isKnownDescriptorBinding(binding);
    }

    private static void validateUniformSizes(
            ByteBuffer frameUniformsBytes, ByteBuffer shadingUniformsBytes) {
        if (frameUniformsBytes.remaining() != FrameUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException(
                    "Expected "
                            + FrameUniformsLayout.BYTE_SIZE
                            + "B FrameUniforms, got "
                            + frameUniformsBytes.remaining());
        }
        if (shadingUniformsBytes.remaining() != ShadingUniformsLayout.BYTE_SIZE) {
            throw new IllegalArgumentException(
                    "Expected "
                            + ShadingUniformsLayout.BYTE_SIZE
                            + "B ShadingUniforms, got "
                            + shadingUniformsBytes.remaining());
        }
    }

    private static long computeRequiredResourceMask(
            boolean isHand,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed,
            boolean dispatchesTranslucent) {
        long mask =
                (1L << EngineGraphResource.VIS_BUFFER.ordinal())
                        | (1L << EngineGraphResource.TILE_COUNTS.ordinal())
                        | (1L << EngineGraphResource.TILE_OFFSETS.ordinal())
                        | (1L << EngineGraphResource.TILE_CURSORS.ordinal())
                        | (1L << EngineGraphResource.TILE_TOTAL_COUNTS.ordinal())
                        | (1L << EngineGraphResource.TILE_QUAD_INDICES.ordinal())
                        | (1L << EngineGraphResource.ACTIVE_TILE_WORK_LIST.ordinal())
                        | (1L << EngineGraphResource.TILE_META.ordinal())
                        | (1L << EngineGraphResource.RASTER_QUADS.ordinal())
                        | (1L << EngineGraphResource.QUAD_TILE_RECTS.ordinal())
                        | (1L << EngineGraphResource.SETUP_COUNT_BUF.ordinal())
                        | (1L << EngineGraphResource.INDIRECT_ARGS.ordinal())
                        | (1L << EngineGraphResource.OCCLUDED_LIST.ordinal())
                        | (1L << EngineGraphResource.OCCLUDED_QUADS.ordinal())
                        | (1L << EngineGraphResource.DIAG_COUNTERS.ordinal())
                        | (1L << EngineGraphResource.U_FRAME.ordinal())
                        | (1L << EngineGraphResource.U_SHADING.ordinal())
                        | (1L << EngineGraphResource.U_SKY_CLOUD.ordinal())
                        | (1L << EngineGraphResource.SECTION_ORDER.ordinal())
                        | (1L << EngineGraphResource.DYNAMIC_GENERAL_QUADS.ordinal())
                        | (1L << EngineGraphResource.MACRO_MASK_WORDS.ordinal())
                        | (1L << EngineGraphResource.MACRO_MASK_HEADERS.ordinal())
                        | (1L << EngineGraphResource.HIZ_PYRAMID.ordinal())
                        | (1L << EngineGraphResource.OUT_COLOR.ordinal())
                        | (1L << EngineGraphResource.OUT_DEPTH.ordinal())
                        | (1L << EngineGraphResource.BLOCK_ATLAS.ordinal())
                        | (1L << EngineGraphResource.LIGHTMAP.ordinal())
                        | (1L << EngineGraphResource.CLIPMAP_VOLUME_3D.ordinal())
                        | (1L << EngineGraphResource.CLIPMAP_VOLUME_3D_MAX.ordinal());
        if (dispatchSkyClouds || dispatchesTranslucent) {
            mask |= 1L << EngineGraphResource.CLOUD_LAYER.ordinal();
        }
        if (!isHand && hasVanillaSolidSeed) {
            mask |=
                    (1L << EngineGraphResource.VANILLA_SOLID_COLOR.ordinal())
                            | (1L << EngineGraphResource.VANILLA_SOLID_DEPTH.ordinal());
        }
        return mask;
    }
}
