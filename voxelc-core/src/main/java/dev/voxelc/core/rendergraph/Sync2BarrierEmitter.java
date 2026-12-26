package dev.voxelc.core.rendergraph;

import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;

/**
 * Translates {@link BarrierBatch}es or flat primitive barrier arrays into Vulkan Synchronization2
 * commands delegated to a {@link Sync2CommandSink} (e.g. {@code VulkanSync2::cmdPipelineBarrier2})
 * per Spec Section 6.2.
 */
public final class Sync2BarrierEmitter {

    /** Resolves logical RenderGraph resource names to native Vulkan handles and aspect masks. */
    public interface HandleResolver {
        long bufferHandle(String resourceName);

        long imageHandle(String resourceName);

        default int imageMipLevels(String resourceName) {
            return 1;
        }

        default int imageAspectMask(String resourceName) {
            return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
        }
    }

    /**
     * Native command dispatch sink enabling GPU-free verification of populated Synchronization2
     * structs.
     */
    @FunctionalInterface
    public interface Sync2CommandSink {
        void cmdPipelineBarrier2(VkCommandBuffer commandBuffer, VkDependencyInfo dependencyInfo);
    }

    private final Sync2CommandSink sink;

    /**
     * Creates an emitter backed by {@code sink} (e.g. {@code VulkanSync2::cmdPipelineBarrier2}).
     */
    public Sync2BarrierEmitter(Sync2CommandSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Emits all buffer and image barriers in {@code batch} as a single {@code
     * vkCmdPipelineBarrier2} call.
     */
    public boolean emit(
            VkCommandBuffer commandBuffer, BarrierBatch batch, HandleResolver resolver) {
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(resolver, "resolver");
        if (batch.isEmpty()) {
            return false;
        }

        List<BarrierBatch.BufferBarrier> bufBarriers = batch.bufferBarriers();
        List<BarrierBatch.ImageBarrier> imgBarriers = batch.imageBarriers();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier2.Buffer vkBufBarriers = null;
            if (!bufBarriers.isEmpty()) {
                vkBufBarriers = VkBufferMemoryBarrier2.calloc(bufBarriers.size(), stack);
                for (int i = 0; i < bufBarriers.size(); i++) {
                    BarrierBatch.BufferBarrier b = bufBarriers.get(i);
                    initBufferBarrier(
                            vkBufBarriers.get(i),
                            resolver.bufferHandle(b.resourceName()),
                            b.srcStageMask(),
                            b.srcAccessMask(),
                            b.dstStageMask(),
                            b.dstAccessMask());
                }
            }

            VkImageMemoryBarrier2.Buffer vkImgBarriers = null;
            if (!imgBarriers.isEmpty()) {
                vkImgBarriers = VkImageMemoryBarrier2.calloc(imgBarriers.size(), stack);
                for (int i = 0; i < imgBarriers.size(); i++) {
                    BarrierBatch.ImageBarrier img = imgBarriers.get(i);
                    int mipLevels =
                            img.mipmapped()
                                    ? Math.max(1, resolver.imageMipLevels(img.resourceName()))
                                    : 1;
                    initImageBarrier(
                            vkImgBarriers.get(i),
                            resolver.imageHandle(img.resourceName()),
                            img.srcStageMask(),
                            img.srcAccessMask(),
                            img.dstStageMask(),
                            img.dstAccessMask(),
                            img.oldLayout(),
                            img.newLayout(),
                            mipLevels,
                            resolver.imageAspectMask(img.resourceName()));
                }
            }

            VkDependencyInfo depInfo =
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pBufferMemoryBarriers(vkBufBarriers)
                            .pImageMemoryBarriers(vkImgBarriers);
            sink.cmdPipelineBarrier2(commandBuffer, depInfo);
        }
        return true;
    }

    /**
     * Zero-allocation barrier emission from flat primitive scratch arrays populated by {@link
     * RuntimeResourceStateTracker}.
     */
    public boolean emitFromArrays(
            VkCommandBuffer commandBuffer,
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
        if (bufCount == 0 && imgCount == 0) {
            return false;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier2.Buffer vkBufBarriers = null;
            if (bufCount > 0) {
                vkBufBarriers = VkBufferMemoryBarrier2.calloc(bufCount, stack);
                for (int i = 0; i < bufCount; i++) {
                    initBufferBarrier(
                            vkBufBarriers.get(i),
                            bufHandles[i],
                            bufSrcStage[i],
                            bufSrcAccess[i],
                            bufDstStage[i],
                            bufDstAccess[i]);
                }
            }
            VkImageMemoryBarrier2.Buffer vkImgBarriers = null;
            if (imgCount > 0) {
                vkImgBarriers = VkImageMemoryBarrier2.calloc(imgCount, stack);
                for (int i = 0; i < imgCount; i++) {
                    initImageBarrier(
                            vkImgBarriers.get(i),
                            imgHandles[i],
                            imgSrcStage[i],
                            imgSrcAccess[i],
                            imgDstStage[i],
                            imgDstAccess[i],
                            imgOldLayout[i],
                            imgNewLayout[i],
                            imgMipLevels[i],
                            imgAspectMasks[i]);
                }
            }
            VkDependencyInfo depInfo =
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pBufferMemoryBarriers(vkBufBarriers)
                            .pImageMemoryBarriers(vkImgBarriers);
            sink.cmdPipelineBarrier2(commandBuffer, depInfo);
        }
        return true;
    }

    private static void initBufferBarrier(
            VkBufferMemoryBarrier2 dst,
            long handle,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess) {
        dst.sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .buffer(handle)
                .offset(0L)
                .size(VK10.VK_WHOLE_SIZE);
    }

    private static void initImageBarrier(
            VkImageMemoryBarrier2 dst,
            long handle,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess,
            int oldLayout,
            int newLayout,
            int mipLevels,
            int aspectMask) {
        dst.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(handle);
        dst.subresourceRange()
                .aspectMask(aspectMask)
                .baseMipLevel(0)
                .levelCount(mipLevels)
                .baseArrayLayer(0)
                .layerCount(1);
    }
}
