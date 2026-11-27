package dev.voxelc.core.rendergraph;

import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;

/**
 * Translates a {@link BarrierBatch} into Vulkan Synchronization2 ({@code VK13.vkCmdPipelineBarrier2}
 * or {@code KHRSynchronization2.vkCmdPipelineBarrier2KHR}) commands per Spec Section 6.2.
 */
public final class Sync2BarrierEmitter {

    /**
     * Resolves logical RenderGraph resource names to native Vulkan handles and aspect masks.
     */
    public interface HandleResolver {
        /**
         * Returns the native {@code VkBuffer} handle for a buffer resource.
         *
         * @param resourceName logical buffer resource name
         * @return non-zero {@code VkBuffer} handle
         */
        long bufferHandle(String resourceName);

        /**
         * Returns the native {@code VkImage} handle for an image resource.
         *
         * @param resourceName logical image resource name
         * @return non-zero {@code VkImage} handle
         */
        long imageHandle(String resourceName);

        /**
         * Returns the mip level count for an image resource ({@code 1} for non-mipmapped images).
         *
         * @param resourceName logical image resource name
         * @return mip level count ({@code >= 1})
         */
        default int imageMipLevels(String resourceName) {
            return 1;
        }

        /**
         * Returns the {@code VkImageAspectFlags} for an image resource (defaults to {@code VK_IMAGE_ASPECT_COLOR_BIT}).
         *
         * @param resourceName logical image resource name
         * @return aspect mask
         */
        default int imageAspectMask(String resourceName) {
            return VK10.VK_IMAGE_ASPECT_COLOR_BIT;
        }
    }

    /**
     * Native command dispatch sink enabling GPU-free verification of populated Synchronization2 structs.
     */
    @FunctionalInterface
    public interface Sync2CommandSink {
        /**
         * Issues {@code vkCmdPipelineBarrier2} (core or KHR) with the populated {@link VkDependencyInfo}.
         *
         * @param commandBuffer  target Vulkan command buffer (may be {@code null} in headless tests)
         * @param dependencyInfo populated Synchronization2 dependency info struct
         */
        void cmdPipelineBarrier2(VkCommandBuffer commandBuffer, VkDependencyInfo dependencyInfo);
    }

    private final Sync2CommandSink sink;

    /**
     * Creates an emitter backed by real Vulkan {@code VK13} or {@code KHRSynchronization2} calls.
     *
     * @param useCoreVk13 {@code true} to invoke {@link VK13#vkCmdPipelineBarrier2};
     *                    {@code false} to invoke {@link KHRSynchronization2#vkCmdPipelineBarrier2KHR}
     */
    public Sync2BarrierEmitter(boolean useCoreVk13) {
        this(useCoreVk13
                ? VK13::vkCmdPipelineBarrier2
                : KHRSynchronization2::vkCmdPipelineBarrier2KHR);
    }

    /**
     * Creates an emitter with a custom {@link Sync2CommandSink} (useful for headless testing).
     *
     * @param sink barrier dispatch sink
     */
    public Sync2BarrierEmitter(Sync2CommandSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Emits all buffer and image barriers in {@code batch} as a single {@code vkCmdPipelineBarrier2} call.
     * Empty batches emit zero commands.
     *
     * @param commandBuffer target Vulkan command buffer
     * @param batch         planned barrier batch
     * @param resolver      resource-name-to-handle resolver
     * @return {@code true} if a barrier command was emitted, {@code false} if {@code batch} was empty
     */
    public boolean emit(VkCommandBuffer commandBuffer, BarrierBatch batch, HandleResolver resolver) {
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
                    long handle = resolver.bufferHandle(b.resourceName());
                    vkBufBarriers.get(i)
                            .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                            .srcStageMask(b.srcStageMask())
                            .srcAccessMask(b.srcAccessMask())
                            .dstStageMask(b.dstStageMask())
                            .dstAccessMask(b.dstAccessMask())
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .buffer(handle)
                            .offset(0L)
                            .size(VK10.VK_WHOLE_SIZE);
                }
            }

            VkImageMemoryBarrier2.Buffer vkImgBarriers = null;
            if (!imgBarriers.isEmpty()) {
                vkImgBarriers = VkImageMemoryBarrier2.calloc(imgBarriers.size(), stack);
                for (int i = 0; i < imgBarriers.size(); i++) {
                    BarrierBatch.ImageBarrier img = imgBarriers.get(i);
                    long handle = resolver.imageHandle(img.resourceName());
                    int mipLevels = img.mipmapped()
                            ? Math.max(1, resolver.imageMipLevels(img.resourceName()))
                            : 1;
                    int aspectMask = resolver.imageAspectMask(img.resourceName());
                    vkImgBarriers.get(i)
                            .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                            .srcStageMask(img.srcStageMask())
                            .srcAccessMask(img.srcAccessMask())
                            .dstStageMask(img.dstStageMask())
                            .dstAccessMask(img.dstAccessMask())
                            .oldLayout(img.oldLayout())
                            .newLayout(img.newLayout())
                            .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                            .image(handle)
                            .subresourceRange(r -> r
                                    .aspectMask(aspectMask)
                                    .baseMipLevel(0)
                                    .levelCount(mipLevels)
                                    .baseArrayLayer(0)
                                    .layerCount(1));
                }
            }

            VkDependencyInfo depInfo = VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pBufferMemoryBarriers(vkBufBarriers)
                    .pImageMemoryBarriers(vkImgBarriers);

            sink.cmdPipelineBarrier2(commandBuffer, depInfo);
        }
        return true;
    }
}
