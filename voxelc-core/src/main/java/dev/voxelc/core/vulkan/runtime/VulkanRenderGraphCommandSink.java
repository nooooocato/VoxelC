package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.rendergraph.EngineGraphResource;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.Sync2BarrierEmitter;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkClearColorValue;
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
    private Runnable preBarrierTransfers;
    private boolean hadPendingUploads;

    private final RuntimeResourceStateTracker.ResourceHandleTable handleTable =
            new RuntimeResourceStateTracker.ResourceHandleTable() {
                @Override
                public long handle(int ord) {
                    EngineGraphResource res = RESOURCES[ord];
                    ViewportResourceSet vr = ctx.vr();
                    ViewportResourceSet.WorldComputeBuffers wb = vr.worldBuffers();
                    return switch (res) {
                        case VIS_BUFFER -> wb.visBuffer().buffer();
                        case TILE_COUNTS -> wb.tileCounts().buffer();
                        case TILE_OFFSETS -> wb.tileOffsets().buffer();
                        case TILE_CURSORS -> wb.tileCursors().buffer();
                        case TILE_TOTAL_COUNTS -> wb.tileTotalCounts().buffer();
                        case TILE_QUAD_INDICES -> wb.tileQuadIndices().buffer();
                        case ACTIVE_TILE_WORK_LIST -> wb.activeTileWorkList().buffer();
                        case RASTER_QUADS -> wb.rasterQuads().buffer();
                        case QUAD_TILE_RECTS -> wb.quadTileRects().buffer();
                        case SETUP_COUNT_BUF -> wb.setupCountBuf().buffer();
                        case INDIRECT_ARGS -> wb.indirectDispatchArgs().buffer();
                        case OCCLUDED_LIST -> wb.occludedSectionList().buffer();
                        case OCCLUDED_QUADS -> wb.occludedQuads().buffer();
                        case DIAG_COUNTERS -> wb.diagCounters().buffer();
                        case U_FRAME -> ctx.frameUniformsBuffer();
                        case U_SHADING -> ctx.shadingUniformsBuffer();
                        case U_SKY_CLOUD -> ctx.runtime().activeSkyCloudUniforms().buffer();
                        case SECTION_ORDER -> ctx.runtime().activeSectionOrder().buffer();
                        case DYNAMIC_GENERAL_QUADS -> ctx.dynBuf();
                        case QUADS -> ctx.runtime().poolBufferHandle(ArenaPoolId.QUAD_DATA);
                        case STATIC_GENERAL_QUADS -> ctx.runtime().poolBufferHandle(ArenaPoolId.STATIC_GENERAL_QUAD);
                        case STATIC_GENERAL_LOD_SIDECARS -> ctx.runtime().poolBufferHandle(ArenaPoolId.STATIC_GENERAL_LOD_SIDECAR);
                        case SECTION_METAS -> ctx.runtime().poolBufferHandle(ArenaPoolId.SECTION_META);
                        case OCCUPANCY_BITMAPS -> ctx.runtime().poolBufferHandle(ArenaPoolId.OCCUPANCY_BITMAP);
                        case LIGHT_GRID_WORDS -> ctx.runtime().poolBufferHandle(ArenaPoolId.LIGHT_GRID);
                        case BIOME_PALETTES -> ctx.runtime().poolBufferHandle(ArenaPoolId.BIOME_PALETTE);
                        case MATERIALS -> ctx.runtime().poolBufferHandle(ArenaPoolId.MATERIAL_TABLE);
                        case MATERIAL_VARIANTS -> ctx.runtime().poolBufferHandle(ArenaPoolId.MATERIAL_VARIANTS);
                        case CUTOUT_ALPHA_MASKS -> ctx.runtime().poolBufferHandle(ArenaPoolId.CUTOUT_ALPHA_MASK);
                        case DYNAMIC_ANIM_FRAMES -> ctx.runtime().poolBufferHandle(ArenaPoolId.DYNAMIC_ANIM_FRAME);
                        case HIZ_PYRAMID -> vr.images().hizPyramid().image();
                        case CLOUD_LAYER -> vr.images().cloudLayer() != null ? vr.images().cloudLayer().image() : 0L;
                        case OUT_COLOR -> ctx.target().colorImage();
                        case OUT_DEPTH -> ctx.target().depthImage();
                        case BLOCK_ATLAS, LIGHTMAP -> 0L;
                    };
                }

                @Override
                public int mipLevels(int ord) {
                    return RESOURCES[ord] == EngineGraphResource.HIZ_PYRAMID
                            ? ctx.vr().sizing().hiZMipCount()
                            : 1;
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
            Runnable preBarrierTransfers
    ) {
        this.ctx = ctx;
        this.frameUniformsBytes = frameUniformsBytes;
        this.shadingUniformsBytes = shadingUniformsBytes;
        this.skyCloudUniformsBytes = skyCloudUniformsBytes;
        this.dispatchSkyClouds = dispatchSkyClouds;
        this.preBarrierTransfers = preBarrierTransfers;
        this.hadPendingUploads = false;
    }

    boolean hadPendingUploads() {
        return hadPendingUploads;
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
    public void timestamp(VulkanTimestampProfiler.Pass pass, boolean isStart) {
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
        if (!isHand) {
            hadPendingUploads = runtime.flushPendingUploads(ctx.cmd(), runtime.activeFrameIndex());
            ByteBuffer patchedFrame = patchCloudLayerFlag(frameUniformsBytes, dispatchSkyClouds);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeFrameUniforms(), 0L, patchedFrame);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeShadingUniforms(), 0L, shadingUniformsBytes);
            if (dispatchSkyClouds) {
                runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeSkyCloudUniforms(), 0L, skyCloudUniformsBytes);
            }
            VK10.vkCmdFillBuffer(ctx.cmd(), ctx.vr().worldBuffers().occludedSectionList().buffer(), 0L, Integer.BYTES, 0);
        } else {
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeHandFrameUniforms(), 0L, frameUniformsBytes);
            runtime.writeBufferOrUpdate(ctx.cmd(), runtime.activeHandShadingUniforms(), 0L, shadingUniformsBytes);
        }
        runtime.markViewportImagesInitialized();
    }

    private ByteBuffer patchCloudLayerFlag(ByteBuffer src, boolean cloudLayerActive) {
        frameUniformsUploadScratch.clear();
        frameUniformsUploadScratch.put(src.duplicate());
        int flagOff = FrameUniformsLayout.OFFSET_BIN_AND_DEBUG + 8;
        int rawFlags = frameUniformsUploadScratch.getInt(flagOff);
        int patchedFlags = cloudLayerActive
                ? (rawFlags | FrameUniformsLayout.FRAME_FLAG_CLOUD_LAYER_ACTIVE)
                : (rawFlags & ~FrameUniformsLayout.FRAME_FLAG_CLOUD_LAYER_ACTIVE);
        frameUniformsUploadScratch.putInt(flagOff, patchedFlags);
        frameUniformsUploadScratch.flip();
        return frameUniformsUploadScratch;
    }

    @Override
    public void performPhase2Transfers() {
        ViewportResourceSet vr = ctx.vr();
        ViewportResourceSet.WorldComputeBuffers wb = vr.worldBuffers();
        long bin0ByteSize = (long) vr.sizing().totalTiles() * Integer.BYTES;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                    .srcOffset(0L).dstOffset(Integer.BYTES).size(Integer.BYTES);
            VK10.vkCmdCopyBuffer(ctx.cmd(), wb.setupCountBuf().buffer(), wb.setupCountBuf().buffer(), copy);
            VK10.vkCmdFillBuffer(ctx.cmd(), wb.tileCounts().buffer(), 0L, bin0ByteSize, 0);

            ByteBuffer phase2Mode = stack.malloc(Integer.BYTES);
            phase2Mode.putInt(0, 2);
            VK10.vkCmdUpdateBuffer(ctx.cmd(), ctx.frameUniformsBuffer(),
                    FrameUniformsLayout.OFFSET_HIZ_PARAMS, phase2Mode);

            ByteBuffer zeroDispatch = stack.malloc(16);
            zeroDispatch.putInt(0, 0).putInt(4, 1).putInt(8, 1).putInt(12, 0);
            long indirectBuf = wb.indirectDispatchArgs().buffer();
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
