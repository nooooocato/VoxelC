package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.TierATextureArrayPoolManager;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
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
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

/**
 * Live LWJGL/VMA implementation of {@link VulkanTierAArrayBackend.VulkanOps} using {@link
 * VulkanSync2} for all image layout transitions and coalesced batched uploads.
 */
final class LiveTierAVulkanOps implements VulkanTierAArrayBackend.VulkanOps {

    private final VmaVulkanRuntime runtime;
    private final VkDevice device;
    private final long allocator;
    private final boolean samplerAnisotropyEnabled;
    private final float maxDeviceAnisotropy;

    LiveTierAVulkanOps(VmaVulkanRuntime runtime) {
        this(runtime, false);
    }

    LiveTierAVulkanOps(VmaVulkanRuntime runtime, boolean samplerAnisotropyEnabled) {
        this.runtime = runtime;
        this.device = runtime.device();
        this.allocator = runtime.allocatorHandle();
        this.samplerAnisotropyEnabled = samplerAnisotropyEnabled;
        this.maxDeviceAnisotropy = queryMaxSamplerAnisotropy(this.device);
    }

    private static float queryMaxSamplerAnisotropy(VkDevice device) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
            return Math.max(1.0f, props.limits().maxSamplerAnisotropy());
        }
    }

    /**
     * Resolves VVL-safe effective {@code maxAnisotropy} gated on device feature &amp; hardware
     * limit.
     */
    static float resolveEffectiveAnisotropy(
            int requested, float deviceMaxAnisotropy, boolean featureEnabled) {
        if (!featureEnabled || requested <= 1) {
            return 1.0f;
        }
        float deviceCap = Math.max(1.0f, deviceMaxAnisotropy);
        return Math.min(Math.clamp(requested, 1, 16), deviceCap);
    }

    /**
     * Returns Vulkan image creation flags for {@code kind}: {@code COLOR} pools request {@code
     * VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT} to enable zero-copy dual {@code UNORM}/{@code SRGB} image
     * views in Stage 3, while {@code ALPHA} pools remain strictly linear/non-mutable.
     */
    static int imageCreateFlagsFor(TierATextureArrayPoolManager.PoolKind kind) {
        return kind == TierATextureArrayPoolManager.PoolKind.COLOR
                ? VK10.VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT
                : 0;
    }

    @Override
    public VulkanTierAArrayBackend.ImageAndView createArrayImageAndView(
            TierATextureArrayPoolManager.PoolKey key, int mipLevels, int layerCapacity) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo =
                    VkImageCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                            .flags(imageCreateFlagsFor(key.kind()))
                            .imageType(VK10.VK_IMAGE_TYPE_2D)
                            .format(key.vkFormat())
                            .extent(e -> e.width(key.width()).height(key.height()).depth(1))
                            .mipLevels(mipLevels)
                            .arrayLayers(layerCapacity)
                            .samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                            .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                            .usage(
                                    VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                                            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
                            .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                            .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo =
                    VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "Tier A vmaCreateImage failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long alloc = pAlloc.get(0);
            VulkanDebugUtils.nameImage(
                    device, image, "tierA/" + key.kind() + "_" + key.width() + "x" + key.height());

            VkImageViewCreateInfo viewInfo =
                    VkImageViewCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                            .image(image)
                            .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D_ARRAY)
                            .format(key.vkFormat())
                            .subresourceRange(r ->
                                    r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                            .baseMipLevel(0)
                                            .levelCount(mipLevels)
                                            .baseArrayLayer(0)
                                            .layerCount(layerCapacity));
            LongBuffer pView = stack.mallocLong(1);
            err = VK10.vkCreateImageView(device, viewInfo, null, pView);
            if (err != VK10.VK_SUCCESS) {
                Vma.vmaDestroyImage(allocator, image, alloc);
                throw new IllegalStateException(
                        "Tier A vkCreateImageView failed with VkResult " + err);
            }
            return new VulkanTierAArrayBackend.ImageAndView(image, alloc, pView.get(0));
        }
    }

    @Override
    public long createArraySampler(int mipLevels, float mipLodBias, int maxAnisotropy) {
        float effectiveBias =
                Float.isFinite(mipLodBias) ? Math.clamp(mipLodBias, -2.0f, 2.0f) : 0.0f;
        float effectiveAniso =
                resolveEffectiveAnisotropy(
                        maxAnisotropy, maxDeviceAnisotropy, samplerAnisotropyEnabled);
        boolean enableAniso = effectiveAniso > 1.0f;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSamplerCreateInfo info =
                    VkSamplerCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                            .magFilter(VK10.VK_FILTER_NEAREST)
                            .minFilter(VK10.VK_FILTER_NEAREST)
                            .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                            .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                            .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                            .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                            .mipLodBias(effectiveBias)
                            .anisotropyEnable(enableAniso)
                            .maxAnisotropy(effectiveAniso)
                            .minLod(0.0f)
                            .maxLod(Math.max(0.0f, mipLevels - 1.0f));
            LongBuffer pSampler = stack.mallocLong(1);
            int err = VK10.vkCreateSampler(device, info, null, pSampler);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException(
                        "Tier A vkCreateSampler failed with VkResult " + err);
            }
            return pSampler.get(0);
        }
    }

    @Override
    public void destroyImageAndView(long image, long allocation, long imageView) {
        if (imageView != 0L) {
            VK10.vkDestroyImageView(device, imageView, null);
        }
        if (image != 0L) {
            Vma.vmaDestroyImage(allocator, image, allocation);
        }
    }

    @Override
    public void destroySampler(long sampler) {
        if (sampler != 0L) {
            VK10.vkDestroySampler(device, sampler, null);
        }
    }

    @Override
    public VulkanTierAArrayBackend.StagingAllocation stageCoalescedBytes(
            List<VulkanTierAArrayBackend.StagedUploadRegion> regions, int totalBytes) {
        VmaVulkanRuntime.GpuBuffer staging = runtime.createHostStagingBuffer(totalBytes);
        if (staging.mappedPtr() == 0L) {
            runtime.destroyBuffer(staging);
            throw new IllegalStateException(
                    "Tier A host staging buffer ("
                            + totalBytes
                            + " bytes) is not persistently mapped");
        }
        ByteBuffer mapped = MemoryUtil.memByteBuffer(staging.mappedPtr(), totalBytes);
        for (VulkanTierAArrayBackend.StagedUploadRegion region : regions) {
            mapped.position(Math.toIntExact(region.stagingByteOffset()));
            mapped.put(region.payload().slice());
        }
        Vma.vmaFlushAllocation(allocator, staging.allocation(), 0L, totalBytes);
        return new VulkanTierAArrayBackend.StagingAllocation(
                staging.buffer(), () -> runtime.destroyBuffer(staging));
    }

    @Override
    public void recordCopyArrayLayers(
            Object cmdToken,
            long srcImage,
            long dstImage,
            int baseWidth,
            int baseHeight,
            int mipLevels,
            int layerCount) {
        VkCommandBuffer cmd = (VkCommandBuffer) cmdToken;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(2, stack);
            fillBarrier(
                    preBarriers.get(0),
                    srcImage,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    0,
                    mipLevels,
                    0,
                    layerCount);
            fillBarrier(
                    preBarriers.get(1),
                    dstImage,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_NONE,
                    0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    0,
                    mipLevels,
                    0,
                    layerCount);
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pImageMemoryBarriers(preBarriers));

            VkImageCopy.Buffer regions = VkImageCopy.calloc(mipLevels, stack);
            for (int m = 0; m < mipLevels; m++) {
                int mw = Math.max(1, baseWidth >> m);
                int mh = Math.max(1, baseHeight >> m);
                int mip = m;
                regions.get(m)
                        .srcSubresource(s ->
                                s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                        .mipLevel(mip)
                                        .baseArrayLayer(0)
                                        .layerCount(layerCount))
                        .dstSubresource(s ->
                                s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                        .mipLevel(mip)
                                        .baseArrayLayer(0)
                                        .layerCount(layerCount))
                        .extent(e -> e.set(mw, mh, 1));
            }
            VK10.vkCmdCopyImage(
                    cmd,
                    srcImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    regions);

            VkImageMemoryBarrier2.Buffer postBarrier = VkImageMemoryBarrier2.calloc(1, stack);
            fillBarrier(
                    postBarrier.get(0),
                    dstImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    0,
                    mipLevels,
                    0,
                    layerCount);
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pImageMemoryBarriers(postBarrier));
        }
    }

    @Override
    public void recordSingleSubresourceUpload(
            Object cmdToken,
            long poolImageHandle,
            int layerIndex,
            int mipLevel,
            int mipWidth,
            int mipHeight,
            long stagingBufferHandle,
            long stagingByteOffset) {
        recordBatchedUploads(
                cmdToken,
                stagingBufferHandle,
                List.of(
                        new VulkanTierAArrayBackend.StagedUploadRegion(
                                poolImageHandle,
                                layerIndex,
                                mipLevel,
                                mipWidth,
                                mipHeight,
                                stagingByteOffset,
                                ByteBuffer.allocate(0))));
    }

    @Override
    public void recordBatchedUploads(
            Object cmdToken,
            long stagingBufferHandle,
            List<VulkanTierAArrayBackend.StagedUploadRegion> regions) {
        VkCommandBuffer cmd = (VkCommandBuffer) cmdToken;
        int count = regions.size();
        VkImageMemoryBarrier2.Buffer preBarriers = VkImageMemoryBarrier2.calloc(count);
        VkImageMemoryBarrier2.Buffer postBarriers = VkImageMemoryBarrier2.calloc(count);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            Map<Long, List<VulkanTierAArrayBackend.StagedUploadRegion>> byImage =
                    new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                VulkanTierAArrayBackend.StagedUploadRegion r = regions.get(i);
                fillBarrier(
                        preBarriers.get(i),
                        r.poolImageHandle(),
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_NONE,
                        0L,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        r.mipLevel(),
                        1,
                        r.layerIndex(),
                        1);
                fillBarrier(
                        postBarriers.get(i),
                        r.poolImageHandle(),
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        r.mipLevel(),
                        1,
                        r.layerIndex(),
                        1);
                byImage.computeIfAbsent(r.poolImageHandle(), _ -> new ArrayList<>()).add(r);
            }

            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pImageMemoryBarriers(preBarriers));

            for (Map.Entry<Long, List<VulkanTierAArrayBackend.StagedUploadRegion>> entry :
                    byImage.entrySet()) {
                List<VulkanTierAArrayBackend.StagedUploadRegion> imgRegions = entry.getValue();
                VkBufferImageCopy.Buffer copyRegions = VkBufferImageCopy.calloc(imgRegions.size());
                try {
                    for (int i = 0; i < imgRegions.size(); i++) {
                        VulkanTierAArrayBackend.StagedUploadRegion r = imgRegions.get(i);
                        copyRegions
                                .get(i)
                                .bufferOffset(r.stagingByteOffset())
                                .bufferRowLength(0)
                                .bufferImageHeight(0)
                                .imageSubresource(s ->
                                        s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                                .mipLevel(r.mipLevel())
                                                .baseArrayLayer(r.layerIndex())
                                                .layerCount(1))
                                .imageOffset(o -> o.set(0, 0, 0))
                                .imageExtent(e -> e.set(r.mipWidth(), r.mipHeight(), 1));
                    }
                    VK10.vkCmdCopyBufferToImage(
                            cmd,
                            stagingBufferHandle,
                            entry.getKey(),
                            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                            copyRegions);
                } finally {
                    copyRegions.free();
                }
            }

            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                            .pImageMemoryBarriers(postBarriers));
        } finally {
            preBarriers.free();
            postBarriers.free();
        }
    }

    private static void fillBarrier(
            VkImageMemoryBarrier2 barrier,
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
        barrier.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r ->
                        r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                                .baseMipLevel(baseMip)
                                .levelCount(mipCount)
                                .baseArrayLayer(baseLayer)
                                .layerCount(layerCount));
    }
}
