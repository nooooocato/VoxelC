package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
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
 * {@link Sync2BarrierEmitter} ({@code -> VulkanSync2::cmdPipelineBarrier2}), and
 * {@link VulkanFrameDescriptorBinder}.
 */
final class VulkanRenderGraphCommandSink implements RenderGraphCommandSink {

    private static final EngineGraphResource[] RESOURCES = EngineGraphResource.values();

    private final Sync2BarrierEmitter barrierEmitter =
            new Sync2BarrierEmitter(VulkanSync2::cmdPipelineBarrier2);
    private final ByteBuffer frameUniformsUploadScratch =
            ByteBuffer.allocateDirect(FrameUniformsLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
    private VulkanFrameExecutor.FrameRecordContext ctx;
    private ByteBuffer frameUniformsBytes;
    private ByteBuffer shadingUniformsBytes;
    private ByteBuffer skyCloudUniformsBytes;
    private boolean dispatchSkyClouds;
    private boolean hasVanillaSolidSeed;
    private Runnable preBarrierTransfers;

    private final RuntimeResourceStateTracker.ResourceHandleTable handleTable =
            new RuntimeResourceStateTracker.ResourceHandleTable() {
                @Override
                public long handle(int ord) {
                    return VulkanFrameDescriptorBinder.resolveBarrierHandle(RESOURCES[ord], ctx);
                }

                @Override
                public int mipLevels(int ord) {
                    return RESOURCES[ord].computeMipCount(ctx.vr().sizing());
                }

                @Override
                public int aspectMask(int ord) {
                    return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
                }
            };

    void bind(
            VulkanFrameExecutor.FrameRecordContext ctx,
            ByteBuffer frameUniformsBytes,
            ByteBuffer shadingUniformsBytes,
            ByteBuffer skyCloudUniformsBytes,
            boolean dispatchSkyClouds,
            boolean hasVanillaSolidSeed,
            Runnable preBarrierTransfers
    ) {
        this.ctx = ctx;
        this.frameUniformsBytes = frameUniformsBytes;
        this.shadingUniformsBytes = shadingUniformsBytes;
        this.skyCloudUniformsBytes = skyCloudUniformsBytes;
        this.dispatchSkyClouds = dispatchSkyClouds;
        this.hasVanillaSolidSeed = hasVanillaSolidSeed;
        this.preBarrierTransfers = preBarrierTransfers;
    }

    @Override
    public RuntimeResourceStateTracker.ResourceHandleTable handleTable() {
        return handleTable;
    }

    @Override
    public void emitSync2Barriers(
            int bufCount, long[] bufHandles, long[] bufSrcStage, long[] bufSrcAccess,
            long[] bufDstStage, long[] bufDstAccess,
            int imgCount, long[] imgHandles, long[] imgSrcStage, long[] imgSrcAccess,
            long[] imgDstStage, long[] imgDstAccess, int[] imgOldLayout, int[] imgNewLayout,
            int[] imgMipLevels, int[] imgAspectMasks) {
        barrierEmitter.emitFromArrays(
                ctx.cmd(),
                bufCount, bufHandles, bufSrcStage, bufSrcAccess, bufDstStage, bufDstAccess,
                imgCount, imgHandles, imgSrcStage, imgSrcAccess, imgDstStage, imgDstAccess,
                imgOldLayout, imgNewLayout, imgMipLevels, imgAspectMasks);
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
        if (!isHand) {
            runtime.flushPendingUploads(ctx.cmd(), runtime.activeFrameIndex());
            ByteBuffer patchedFrame = patchFrameFlags(frameUniformsBytes, dispatchSkyClouds, hasVanillaSolidSeed);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeFrameUniforms(), 0L, patchedFrame);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeShadingUniforms(), 0L, shadingUniformsBytes);
            if (dispatchSkyClouds) {
                runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeSkyCloudUniforms(), 0L, skyCloudUniformsBytes);
            }
            VK10.vkCmdFillBuffer(
                    ctx.cmd(), ctx.vr().buffer(EngineGraphResource.OCCLUDED_LIST).buffer(), 0L, Integer.BYTES, 0);
        } else {
            ByteBuffer patchedHandFrame = patchFrameFlags(frameUniformsBytes, false, false);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeHandFrameUniforms(), 0L, patchedHandFrame);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeHandShadingUniforms(), 0L, shadingUniformsBytes);
        }
        runtime.markViewportImagesInitialized();
        runtime.globalDescriptorSet().updateAndBind(
                ctx.cmd(),
                ctx.pipelines().globalPipelineLayout(),
                runtime.activeUniformSlot(),
                isHand,
                ctx);
    }

    private ByteBuffer patchFrameFlags(ByteBuffer src, boolean cloudLayerActive, boolean vanillaSolidFallback) {
        frameUniformsUploadScratch.clear();
        frameUniformsUploadScratch.put(src.duplicate());
        int flagOff = FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 8;
        int rawFlags = frameUniformsUploadScratch.getInt(flagOff);
        int patchedFlags = cloudLayerActive
                ? (rawFlags | FrameUniformsLayout.FRAME_FLAG_CLOUD_LAYER_ACTIVE)
                : (rawFlags & ~FrameUniformsLayout.FRAME_FLAG_CLOUD_LAYER_ACTIVE);
        patchedFlags = vanillaSolidFallback
                ? (patchedFlags | FrameUniformsLayout.FRAME_FLAG_VANILLA_SOLID_FALLBACK)
                : (patchedFlags & ~FrameUniformsLayout.FRAME_FLAG_VANILLA_SOLID_FALLBACK);
        frameUniformsUploadScratch.putInt(flagOff, patchedFlags);
        frameUniformsUploadScratch.flip();
        return frameUniformsUploadScratch;
    }

    private static void emitFallbackImageInitBarrier(VkCommandBuffer cmd, long image) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer imgBarrier = VkImageMemoryBarrier2.calloc(1, stack)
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
            imgBarrier.get(0).subresourceRange()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1);
            VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pImageMemoryBarriers(imgBarrier);
            VulkanSync2.cmdPipelineBarrier2(cmd, dep);
        }
    }

    @Override
    public void performHandFastPreTransfers(int dynamicQuadCount) {
        performPreFrameTransfers(true);
        ViewportResourceSet vr = ctx.vr();
        VkCommandBuffer cmd = ctx.cmd();
        long totalTiles = Math.max(1L, vr.sizing().totalTiles());
        long wordsPerTile = Math.max(1L, Math.min(8L, (dynamicQuadCount + 31L) >>> 5));

        VK10.vkCmdFillBuffer(cmd, vr.buffer(EngineGraphResource.SETUP_COUNT_BUF).buffer(), 0L, 16L, 0);
        long diagBuf = vr.buffer(EngineGraphResource.DIAG_COUNTERS).buffer();
        VK10.vkCmdFillBuffer(cmd, diagBuf, 0L, GpuDiagnosticCountersLayout.BYTE_SIZE, 0);
        VK10.vkCmdFillBuffer(
                cmd,
                diagBuf,
                (long) GpuDiagnosticCountersLayout.IDX_MIN_ACTIVE_TILE_QUADS * Integer.BYTES,
                2L * Integer.BYTES,
                GpuDiagnosticCountersLayout.UNSET_SENTINEL);
        VK10.vkCmdFillBuffer(cmd, vr.buffer(EngineGraphResource.TILE_COUNTS).buffer(), 0L, totalTiles * Integer.BYTES, 0);
        VK10.vkCmdFillBuffer(cmd, vr.buffer(EngineGraphResource.TILE_TOTAL_COUNTS).buffer(), 0L, totalTiles * Integer.BYTES, 0);
        VmaVulkanRuntime.GpuBuffer bitmaskBuf = vr.buffer(EngineGraphResource.TILE_QUAD_INDICES);
        long maskBytes = Math.min(totalTiles * wordsPerTile * Integer.BYTES, bitmaskBuf.byteSize() & ~3L);
        if (maskBytes > 0L) {
            VK10.vkCmdFillBuffer(cmd, bitmaskBuf.buffer(), 0L, maskBytes, 0);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer initIndirect = stack.malloc(16);
            initIndirect.putInt(0, 0).putInt(4, 16).putInt(8, 1).putInt(12, 0);
            VK10.vkCmdUpdateBuffer(cmd, vr.buffer(EngineGraphResource.INDIRECT_ARGS).buffer(), 0L, initIndirect);
        }
    }

    @Override
    public void performPhase2Transfers() {
        ViewportResourceSet vr = ctx.vr();
        long setupCountBuf = vr.buffer(EngineGraphResource.SETUP_COUNT_BUF).buffer();
        long tileCountsBuf = vr.buffer(EngineGraphResource.TILE_COUNTS).buffer();
        long indirectBuf = vr.buffer(EngineGraphResource.INDIRECT_ARGS).buffer();
        long bin0ByteSize = (long) vr.sizing().totalTiles() * Integer.BYTES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                    .srcOffset(0L).dstOffset(Integer.BYTES).size(Integer.BYTES);
            VK10.vkCmdCopyBuffer(ctx.cmd(), setupCountBuf, setupCountBuf, copy);
            VK10.vkCmdFillBuffer(ctx.cmd(), tileCountsBuf, 0L, bin0ByteSize, 0);

            ByteBuffer phase2Mode = stack.malloc(Integer.BYTES);
            phase2Mode.putInt(0, 2);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), ctx.frameUniformsBuffer(),
                    FrameUniformsLayout.OFFSET_HIZ_PARAMS, phase2Mode);

            ByteBuffer zeroDispatch = stack.malloc(16);
            zeroDispatch.putInt(0, 0).putInt(4, 1).putInt(8, 1).putInt(12, 0);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, 0L, zeroDispatch);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf,
                    VulkanFrameExecutor.indirectRasterLarrabeeCutoutOffset(vr.sizing().hiZMipCount()), zeroDispatch);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, 32L, zeroDispatch);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, VulkanFrameExecutor.hiZBuildIndirectOffset(0), zeroDispatch);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), indirectBuf, VulkanFrameExecutor.hiZBuildIndirectOffset(1), zeroDispatch);
        }
    }

    @Override
    public void fastClearColorAndDepth(long colorImage, long depthImage) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkClearColorValue zeroClear = VkClearColorValue.calloc(stack)
                    .float32(0, 0.0f).float32(1, 0.0f).float32(2, 0.0f).float32(3, 0.0f);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VK10.vkCmdClearColorImage(ctx.cmd(), colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, zeroClear, range);
            VK10.vkCmdClearColorImage(ctx.cmd(), depthImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, zeroClear, range);
        }
    }

    @Override
    public void fastClearColorOnly(long colorImage) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkClearColorValue zeroClear = VkClearColorValue.calloc(stack)
                    .float32(0, 0.0f).float32(1, 0.0f).float32(2, 0.0f).float32(3, 0.0f);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VK10.vkCmdClearColorImage(ctx.cmd(), colorImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, zeroClear, range);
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
            VK10.vkCmdPushConstants(ctx.cmd(), p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
        }
    }

    @Override
    public void pushConstants6i(ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {
        VulkanComputePipelineSet.PassPipeline p = ctx.pipelines().get(passId);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer pc = stack.mallocInt(6);
            pc.put(0, p0).put(1, p1).put(2, p2).put(3, p3).put(4, p4).put(5, p5);
            VK10.vkCmdPushConstants(ctx.cmd(), p.pipelineLayout(), VK10.VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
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
