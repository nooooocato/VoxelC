package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.TierATextureArrayPoolManager;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Native Vulkan 1.2+ / VMA {@link TierATextureArrayPoolManager.TierAArrayBackend} owning
 * {@code VK_IMAGE_TYPE_2D} mipmapped texture array pools, staging-belt layer/mip uploads,
 * GPU-to-GPU array growth copies, and 3-frame deferred pool retirement.
 */
public final class VulkanTierAArrayBackend implements TierATextureArrayPoolManager.TierAArrayBackend, AutoCloseable {

    private record AllocatedArray(
            long image,
            long allocation,
            long imageView,
            long sampler,
            int width,
            int height,
            int mipLevels,
            int layerCapacity,
            boolean ownsSampler
    ) implements AutoCloseable {
        void destroy(VkDevice device, long allocator) {
            if (ownsSampler && sampler != 0L) {
                VK10.vkDestroySampler(device, sampler, null);
            }
            if (imageView != 0L) {
                VK10.vkDestroyImageView(device, imageView, null);
            }
            if (image != 0L) {
                Vma.vmaDestroyImage(allocator, image, allocation);
            }
        }

        @Override
        public void close() {
            // Destroyed explicitly via retire queue with device/allocator context.
        }
    }

    private final VmaVulkanRuntime runtime;
    private final VkDevice device;
    private final long allocator;
    private final Map<Long, AllocatedArray> liveByImage = new HashMap<>();
    private final DeferredCloseQueue<AutoCloseable> retiredArrays = new DeferredCloseQueue<>(3);
    private VkCommandBuffer pendingCmd;
    private boolean closed;

    /** Creates a Vulkan Tier A array backend bound to {@code runtime}. */
    public VulkanTierAArrayBackend(VmaVulkanRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.device = runtime.vkDevice();
        this.allocator = runtime.vmaAllocator();
    }

    /** Binds the active frame command buffer used for array growth copies and layer uploads. */
    public void beginFrame(VkCommandBuffer cmd, long frameIndex) {
        this.pendingCmd = cmd;
        retiredArrays.drainExpired(frameIndex);
    }

    @Override
    public TierATextureArrayPoolManager.PoolGpuHandle createPool(
            TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
        ensureOpen();
        return allocateArray(key, mipLevels, layerCapacity, 0L);
    }

    @Override
    public TierATextureArrayPoolManager.PoolGpuHandle growAndCopyPool(
            TierATextureArrayPoolManager.PoolKey key,
            TierATextureArrayPoolManager.PoolGpuHandle oldPool,
            int newLayerCapacity,
            int copyLayerCount,
            long currentFrame) {
        ensureOpen();
        TierATextureArrayPoolManager.PoolGpuHandle grown =
                allocateArray(key, oldPool.mipLevels(), newLayerCapacity, oldPool.samplerHandle());
        if (pendingCmd != null && copyLayerCount > 0 && oldPool.imageHandle() != 0L) {
            recordCopyArrayLayers(pendingCmd, oldPool.imageHandle(), grown.imageHandle(),
                    key.width(), key.height(), oldPool.mipLevels(), copyLayerCount);
        }
        retirePoolInternal(oldPool.imageHandle(), false, currentFrame);
        return grown;
    }

    @Override
    public void retirePool(TierATextureArrayPoolManager.PoolGpuHandle pool, long currentFrame) {
        if (pool != null) {
            retirePoolInternal(pool.imageHandle(), true, currentFrame);
        }
    }

    /**
     * Records a staging-buffer-to-image upload for one mip level of one layer inside a Tier A pool
     * and transitions the subresource to {@code VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL}.
     */
    public void uploadLayerMip(
            VkCommandBuffer cmd,
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            long stagingBufferHandle,
            long stagingByteOffset) {
        ensureOpen();
        Objects.requireNonNull(cmd, "cmd");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            transitionSubresource(cmd, stack, poolImageHandle,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    mipLevel, 1, layerIndex, 1);

            VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack)
                    .bufferOffset(stagingByteOffset)
                    .bufferRowLength(0)
                    .bufferImageHeight(0)
                    .imageSubresource(s -> s
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .mipLevel(mipLevel)
                            .baseArrayLayer(layerIndex)
                            .layerCount(1))
                    .imageOffset(o -> o.set(0, 0, 0))
                    .imageExtent(e -> e.set(mipWidth, mipHeight, 1));
            VK10.vkCmdCopyBufferToImage(
                    cmd, stagingBufferHandle, poolImageHandle,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);

            transitionSubresource(cmd, stack, poolImageHandle,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    mipLevel, 1, layerIndex, 1);
        }
    }

    /** Convenience overload staging {@code mipBytes} through a transient host-visible buffer. */
    public void uploadLayerMipFromBytes(
            VkCommandBuffer cmd,
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            ByteBuffer mipBytes,
            long currentFrame) {
        ensureOpen();
        Objects.requireNonNull(mipBytes, "mipBytes");
        int len = mipBytes.remaining();
        if (len <= 0) {
            return;
        }
        VmaVulkanRuntime.GpuBuffer staging = runtime.createHostStagingBuffer(len);
        runtime.copyToMappedBuffer(staging, mipBytes);
        uploadLayerMip(cmd, poolImageHandle, layerIndex, mipLevel, mipWidth, mipHeight, staging.buffer(), 0L);
        retiredArrays.retire(() -> runtime.destroyBuffer(staging), currentFrame);
    }

    private TierATextureArrayPoolManager.PoolGpuHandle allocateArray(
            TierATextureArrayPoolManager.PoolKey key,
            int mipLevels,
            int layerCapacity,
            long reusedSampler) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(key.vkFormat())
                    .extent(e -> e.width(key.width()).height(key.height()).depth(1))
                    .mipLevels(mipLevels)
                    .arrayLayers(layerCapacity)
                    .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
                    .usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("Tier A vmaCreateImage failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long alloc = pAlloc.get(0);

            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                    .image(image)
                    .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY)
                    .format(key.vkFormat())
                    .subresourceRange(r -> r
                            .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                            .baseMipLevel(0)
                            .levelCount(mipLevels)
                            .baseArrayLayer(0)
                            .layerCount(layerCapacity));
            LongBuffer pView = stack.mallocLong(1);
            err = VK10.vkCreateImageView(device, viewInfo, null, pView);
            if (err != VK10.VK_SUCCESS) {
                Vma.vmaDestroyImage(allocator, image, alloc);
                throw new IllegalStateException("Tier A vkCreateImageView failed with VkResult " + err);
            }
            long view = pView.get(0);

            boolean ownsSampler = reusedSampler == 0L;
            long sampler = ownsSampler ? createArraySampler(stack, mipLevels) : reusedSampler;
            AllocatedArray entry = new AllocatedArray(
                    image, alloc, view, sampler, key.width(), key.height(), mipLevels, layerCapacity, ownsSampler);
            liveByImage.put(image, entry);
            return new TierATextureArrayPoolManager.PoolGpuHandle(image, view, sampler, layerCapacity, mipLevels);
        }
    }

    private long createArraySampler(MemoryStack stack, int mipLevels) {
        VkSamplerCreateInfo info = VkSamplerCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(VK10.VK_FILTER_NEAREST)
                .minFilter(VK10.VK_FILTER_NEAREST)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .minLod(0.0f)
                .maxLod(Math.max(0.0f, mipLevels - 1.0f));
        LongBuffer pSampler = stack.mallocLong(1);
        int err = VK10.vkCreateSampler(device, info, null, pSampler);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("Tier A vkCreateSampler failed with VkResult " + err);
        }
        return pSampler.get(0);
    }

    private static void recordCopyArrayLayers(
            VkCommandBuffer cmd,
            long srcImage,
            long dstImage,
            int baseWidth,
            int baseHeight,
            int mipLevels,
            int layerCount) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            transitionSubresource(cmd, stack, srcImage,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    0, mipLevels, 0, layerCount);
            transitionSubresource(cmd, stack, dstImage,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_NONE, 0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    0, mipLevels, 0, layerCount);

            VkImageCopy.Buffer regions = VkImageCopy.calloc(mipLevels, stack);
            for (int m = 0; m < mipLevels; m++) {
                int mw = Math.max(1, baseWidth >> m);
                int mh = Math.max(1, baseHeight >> m);
                int mip = m;
                regions.get(m)
                        .srcSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                .mipLevel(mip).baseArrayLayer(0).layerCount(layerCount))
                        .dstSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                .mipLevel(mip).baseArrayLayer(0).layerCount(layerCount))
                        .extent(e -> e.set(mw, mh, 1));
            }
            VK10.vkCmdCopyImage(
                    cmd, srcImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, regions);

            transitionSubresource(cmd, stack, dstImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    0, mipLevels, 0, layerCount);
        }
    }

    private static void transitionSubresource(
            VkCommandBuffer cmd,
            MemoryStack stack,
            long image,
            int oldLayout,
            int newLayout,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess,
            int baseMip,
            int mipCount,
            int baseLayer,
            int layerCount) {
        VkImageMemoryBarrier2.Buffer barrier = VkImageMemoryBarrier2.calloc(1, stack)
                .sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r
                        .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(baseMip)
                        .levelCount(mipCount)
                        .baseArrayLayer(baseLayer)
                        .layerCount(layerCount));
        VkDependencyInfo dep = VkDependencyInfo.calloc(stack)
                .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                .pImageMemoryBarriers(barrier);
        VulkanSync2.cmdPipelineBarrier2(cmd, dep);
    }

    private void retirePoolInternal(long imageHandle, boolean destroySampler, long currentFrame) {
        AllocatedArray removed = liveByImage.remove(imageHandle);
        if (removed == null) {
            return;
        }
        AllocatedArray toDestroy = destroySampler
                ? removed
                : new AllocatedArray(removed.image(), removed.allocation(), removed.imageView(),
                        0L, removed.width(), removed.height(), removed.mipLevels(), removed.layerCapacity(), false);
        retiredArrays.retire(() -> toDestroy.destroy(device, allocator), currentFrame);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("VulkanTierAArrayBackend is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        retiredArrays.close();
        for (AllocatedArray array : liveByImage.values()) {
            array.destroy(device, allocator);
        }
        liveByImage.clear();
    }
}
