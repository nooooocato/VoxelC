package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.layout.FrameFlagBit;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.SkyAndCloudUniformsLayout;
import dev.voxelc.core.rendergraph.HandTileRoi;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.Sync2BarrierEmitter;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;

/**
 * Reusable zero-allocation {@link RenderGraphCommandSink} backed by live LWJGL Vulkan commands,
 * {@link Sync2BarrierEmitter} ({@code -> VulkanSync2::cmdPipelineBarrier2}), and {@link
 * VulkanFrameDescriptorBinder}.
 */
final class VulkanRenderGraphCommandSink implements RenderGraphCommandSink {

    private final Sync2BarrierEmitter barrierEmitter =
            new Sync2BarrierEmitter(VulkanSync2::cmdPipelineBarrier2);
    private final ByteBuffer frameUniformsUploadScratch =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer skyCloudFallbackScratch =
            ByteBuffer.allocateDirect(SkyAndCloudUniformsLayout.BYTE_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer phase2ModeScratch =
            ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 2);
    private final ByteBuffer zeroDispatchScratch =
            ByteBuffer.allocateDirect(16)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(0, 0)
                    .putInt(4, 1)
                    .putInt(8, 1)
                    .putInt(12, 0);
    private final float[] camMatScratch = new float[16];
    private final float[] invCamMatScratch = new float[16];
    private VulkanFrameExecutor.FrameRecordContext ctx;
    private ByteBuffer frameUniformsBytes;
    private ByteBuffer shadingUniformsBytes;
    private ByteBuffer skyCloudUniformsBytes;
    private boolean dispatchSkyClouds;
    private boolean hasVanillaSolidSeed;
    private HandTileRoi handTileRoi;
    private Runnable preBarrierTransfers;

    void bind(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            ByteBuffer skyCloudUniformsBytes,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed,
            HandTileRoi handTileRoi,
            Runnable preBarrierTransfers) {
        this.ctx = ctx;
        this.frameUniformsBytes = frameUniformsBytes;
        this.shadingUniformsBytes = shadingUniformsBytes;
        this.skyCloudUniformsBytes = skyCloudUniformsBytes;
        this.dispatchSkyClouds = dispatchSkyClouds;
        this.hasVanillaSolidSeed = hasVanillaSolidSeed;
        this.handTileRoi = handTileRoi;
        this.preBarrierTransfers = preBarrierTransfers;
    }

    @Override
    public RuntimeResourceStateTracker.ResourceHandleTable handleTable() {
        return ctx.table();
    }

    @Override
    public void emitSync2Barriers(
            int bufCount,
            long[] bufHandles,
            long[] bufSrcStage,
            long[] bufSrcAccess,
            long[] bufDstStage,
            long[] bufDstAccess,
            int imgCount,
            long[] imgHandles,
            long[] imgSrcStage,
            long[] imgSrcAccess,
            long[] imgDstStage,
            long[] imgDstAccess,
            int[] imgOldLayout,
            int[] imgNewLayout,
            int[] imgMipLevels,
            int[] imgAspectMasks) {
        barrierEmitter.emitFromArrays(
                ctx.cmd(),
                bufCount,
                bufHandles,
                bufSrcStage,
                bufSrcAccess,
                bufDstStage,
                bufDstAccess,
                imgCount,
                imgHandles,
                imgSrcStage,
                imgSrcAccess,
                imgDstStage,
                imgDstAccess,
                imgOldLayout,
                imgNewLayout,
                imgMipLevels,
                imgAspectMasks);
    }

    private boolean activePassLabelOpen;

    @Override
    public void onPassBoundary(String passId, boolean begin) {
        if (begin) {
            activePassLabelOpen = VulkanDebugUtils.beginPassLabel(ctx.cmd(), passId);
        } else if (activePassLabelOpen) {
            VulkanDebugUtils.endLabel(ctx.cmd(), true);
            activePassLabelOpen = false;
        }
    }

    @Override
    public void timestamp(GpuPassId pass, boolean isStart) {
        if (ctx.timestampSink() != null) {
            ctx.timestampSink().record(pass, isStart);
        }
    }

    @Override
    public void performPreFrameTransfers(boolean isHand) {
        if (preBarrierTransfers != null) {
            preBarrierTransfers.run();
        }
        VmaVulkanRuntime runtime = ctx.runtime();
        long fallbackImageToInit = runtime.consumeFallbackImageNeedsInit();
        if (fallbackImageToInit != 0L) {
            emitFallbackImageInitBarrier(ctx.cmd(), fallbackImageToInit);
        }
        long clipmapVolToInit = runtime.consumeClipmapVolume3DNeedsInit();
        if (clipmapVolToInit != 0L) {
            emitFallbackImageInitBarrier(ctx.cmd(), clipmapVolToInit);
        }
        if (!isHand) {
            runtime.flushPendingUploads(ctx.cmd(), runtime.activeFrameIndex());
            ByteBuffer patchedFrame =
                    patchFrameFlags(
                            frameUniformsBytes,
                            frameUniformsUploadScratch,
                            dispatchSkyClouds,
                            hasVanillaSolidSeed,
                            null);
            runtime.writeBufferOrUpdate(
                    ctx.cmd(),
                    runtime.activeRingBuffer(EngineGraphResource.U_FRAME, false),
                    0L,
                    patchedFrame);
            runtime.writeBufferOrUpdate(
                    ctx.cmd(),
                    runtime.activeRingBuffer(EngineGraphResource.U_SHADING, false),
                    0L,
                    shadingUniformsBytes);
            ByteBuffer skyUpload =
                    resolveSkyCloudUniformsUpload(skyCloudUniformsBytes, frameUniformsBytes);
            runtime.writeBufferOrUpdate(
                    ctx.cmd(),
                    runtime.activeRingBuffer(EngineGraphResource.U_SKY_CLOUD, false),
                    0L,
                    skyUpload);
            VK10.vkCmdFillBuffer(
                    ctx.cmd(),
                    ctx.table().bufferHandle(EngineGraphResource.OCCLUDED_LIST.ordinal()),
                    0L,
                    Integer.BYTES,
                    0);
            long visBitsBuf =
                    ctx.table().handle(EngineGraphResource.SECTION_VISIBLE_BITS.ordinal());
            long fallbackBuf = runtime.fallbackStorageBufferHandle();
            if (visBitsBuf != 0L && visBitsBuf != fallbackBuf) {
                VK10.vkCmdFillBuffer(
                        ctx.cmd(), visBitsBuf, 0L, VmaVulkanRuntime.SECTION_VISIBLE_BITS_BYTES, 0);
            }
        } else {
            ByteBuffer patchedHandFrame =
                    patchFrameFlags(
                            frameUniformsBytes,
                            frameUniformsUploadScratch,
                            false,
                            false,
                            handTileRoi);
            runtime.writeBufferOrUpdate(
                    ctx.cmd(),
                    runtime.activeRingBuffer(EngineGraphResource.U_FRAME, true),
                    0L,
                    patchedHandFrame);
            runtime.writeBufferOrUpdate(
                    ctx.cmd(),
                    runtime.activeRingBuffer(EngineGraphResource.U_SHADING, true),
                    0L,
                    shadingUniformsBytes);
        }
        runtime.markViewportImagesInitialized();
        runtime.globalDescriptorSet()
                .updateAndBind(
                        ctx.cmd(),
                        ctx.pipelines().globalPipelineLayout(),
                        runtime.activeUniformSlot(),
                        isHand,
                        ctx.table());
    }

    static ByteBuffer patchFrameFlags(
            ByteBuffer src,
            ByteBuffer dstScratch,
            boolean cloudLayerActive,
            boolean vanillaSolidFallback,
            HandTileRoi roi) {
        dstScratch.clear();
        dstScratch.put(0, src, src.position(), FrameUniformsLayout.BYTE_SIZE);
        int flagOff = FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 8;
        int patchedFlags =
                FrameFlagBit.CLOUD_LAYER_ACTIVE.set(dstScratch.getInt(flagOff), cloudLayerActive);
        patchedFlags = FrameFlagBit.VANILLA_SOLID_FALLBACK.set(patchedFlags, vanillaSolidFallback);
        patchedFlags = FrameFlagBit.TILE_ROI_ACTIVE.set(patchedFlags, roi != null);
        if (roi != null) {
            dstScratch.putInt(FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS, roi.packedMin());
            dstScratch.putInt(
                    FrameUniformsLayout.OFFSET_CAM_SECTION_AND_SLOTS + 4, roi.packedMax());
        }
        dstScratch.putInt(flagOff, patchedFlags);
        dstScratch.position(0).limit(FrameUniformsLayout.BYTE_SIZE);
        return dstScratch;
    }

    private ByteBuffer resolveSkyCloudUniformsUpload(
            ByteBuffer providedSkyBytes, ByteBuffer frameBytes) {
        if (providedSkyBytes != null) {
            return providedSkyBytes;
        }
        SkyAndCloudUniformsLayout.writeMinimalInvViewProj(
                frameBytes, skyCloudFallbackScratch, camMatScratch, invCamMatScratch);
        return skyCloudFallbackScratch;
    }

    private static void emitFallbackImageInitBarrier(VkCommandBuffer cmd, long image) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer imgBarrier =
                    VkImageMemoryBarrier2.calloc(1, stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                            .srcStageMask(VK13.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT)
                            .srcAccessMask(0L)
                            .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                            .dstAccessMask(VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                            .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                            .newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .image(image);
            imgBarrier
                    .get(0)
                    .subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);
            VkDependencyInfo dep =
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pImageMemoryBarriers(imgBarrier);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    @Override
    public void performPhase2Transfers() {
        ViewportResourceSet vr = ctx.vr();
        FrameResourceTable table = ctx.table();
        long setupCountBuf = table.bufferHandle(EngineGraphResource.SETUP_COUNT_BUF.ordinal());
        long tileCountsBuf = table.bufferHandle(EngineGraphResource.TILE_COUNTS.ordinal());
        long indirectBuf = table.bufferHandle(EngineGraphResource.INDIRECT_ARGS.ordinal());
        long uFrameBuf = table.bufferHandle(EngineGraphResource.U_FRAME.ordinal());
        long bin0ByteSize = (long) vr.sizing().totalTiles() * Integer.BYTES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(2, stack);
            copy.get(0).srcOffset(0L).dstOffset(Integer.BYTES).size(Integer.BYTES);
            copy.get(1)
                    .srcOffset(4L * Integer.BYTES)
                    .dstOffset(5L * Integer.BYTES)
                    .size(Integer.BYTES);
            VK10.vkCmdCopyBuffer(ctx.cmd(), setupCountBuf, setupCountBuf, copy);
            VK10.vkCmdFillBuffer(ctx.cmd(), tileCountsBuf, 0L, bin0ByteSize, 0);

            VK10.vkCmdUpdateBuffer(
                    ctx.cmd(), uFrameBuf, FrameUniformsLayout.OFFSET_HIZ_PARAMS, phase2ModeScratch);

            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, 0L, zeroDispatchScratch);
            VK10.vkCmdUpdateBuffer(
                    ctx.cmd(),
                    indirectBuf,
                    VulkanFrameExecutor.indirectRasterLarrabeeCutoutOffset(
                            vr.sizing().hiZMipCount()),
                    zeroDispatchScratch);
            VK10.vkCmdUpdateBuffer(
                    ctx.cmd(),
                    indirectBuf,
                    VulkanFrameExecutor.indirectRasterMicroCutoutOffset(vr.sizing().hiZMipCount()),
                    zeroDispatchScratch);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, 32L, zeroDispatchScratch);
            VK10.vkCmdUpdateBuffer(
                    ctx.cmd(),
                    indirectBuf,
                    VulkanFrameExecutor.hiZBuildIndirectOffset(0),
                    zeroDispatchScratch);
            VK10.vkCmdUpdateBuffer(
                    ctx.cmd(),
                    indirectBuf,
                    VulkanFrameExecutor.hiZBuildIndirectOffset(1),
                    zeroDispatchScratch);
        }
    }

    @Override
    public void fastClearColorAndDepth(long colorImage, long depthImage) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkClearColorValue zeroClear =
                    VkClearColorValue.calloc(stack)
                            .float32(0, 0.0f)
                            .float32(1, 0.0f)
                            .float32(2, 0.0f)
                            .float32(3, 0.0f);
            VkImageSubresourceRange range =
                    VkImageSubresourceRange.calloc(stack)
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0)
                            .levelCount(1)
                            .baseArrayLayer(0)
                            .layerCount(1);
            VK10.vkCmdClearColorImage(
                    ctx.cmd(),
                    colorImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    zeroClear,
                    range);
            VK10.vkCmdClearColorImage(
                    ctx.cmd(),
                    depthImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    zeroClear,
                    range);
        }
    }

    @Override
    public void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout) {
        VulkanFrameDescriptorBinder.pushPlanDescriptors(ctx, passId, hiZStage, hiZSamplerLayout);
    }

    @Override
    public void pushConstants2i(ComputePassId passId, int p0, int p1) {
        VulkanComputePipelineSet.PassPipeline p = ctx.pipelines().get(passId);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.ints(p0, p1);
            VK10.vkCmdPushConstants(
                    ctx.cmd(), p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        }
    }

    @Override
    public void pushConstants6i(
            ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {
        VulkanComputePipelineSet.PassPipeline p = ctx.pipelines().get(passId);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.mallocInt(6);
            pc.put(0, p0).put(1, p1).put(2, p2).put(3, p3).put(4, p4).put(5, p5);
            VK10.vkCmdPushConstants(
                    ctx.cmd(), p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        }
    }

    @Override
    public void dispatch(int x, int y, int z) {
        VK10.vkCmdDispatch(ctx.cmd(), x, y, z);
    }

    @Override
    public void dispatchIndirect(long indirectBuffer, long byteOffset) {
        VK10.vkCmdDispatchIndirect(ctx.cmd(), indirectBuffer, byteOffset);
    }
}
