package dev.voxelc.core.vulkan.runtime;

import java.nio.LongBuffer;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkSamplerReductionModeCreateInfo;

/**
 * VMA image, per-mip view, and Hi-Z/nearest clamp sampler allocation helpers extracted from
 * {@link VmaVulkanRuntime}.
 */
final class VmaImageAndSamplerOps {

    private VmaImageAndSamplerOps() {
    }

    static VmaVulkanRuntime.GpuImage createImageWithViews(
            VkDevice device,
            long allocator,
            int format,
            int width,
            int height,
            int mipLevels,
            boolean minReduction
    ) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageCreateInfo imgInfo = VkImageCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D).format(format)
                    .extent(e -> e.width(width).height(height).depth(1))
                    .mipLevels(mipLevels).arrayLayers(1).samples(VK10.VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK10.VK_IMAGE_USAGE_STORAGE_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
                            | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
            LongBuffer pImg = stack.mallocLong(1);
            PointerBuffer pAlloc = stack.mallocPointer(1);
            int err = Vma.vmaCreateImage(allocator, imgInfo, allocInfo, pImg, pAlloc, null);
            if (err != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vmaCreateImage failed with VkResult " + err);
            }
            long image = pImg.get(0);
            long fullView = createImageView(device, stack, image, format, 0, mipLevels);
            long[] mipViews = new long[mipLevels];
            for (int m = 0; m < mipLevels; m++) {
                mipViews[m] = mipLevels == 1 ? fullView : createImageView(device, stack, image, format, m, 1);
            }
            long sampler = createHiZOrNearestClampSampler(device, stack, minReduction);
            return new VmaVulkanRuntime.GpuImage(image, pAlloc.get(0), fullView, mipViews, sampler, format, width, height, mipLevels);
        }
    }

    static void destroyImage(VkDevice device, long allocator, VmaVulkanRuntime.GpuImage img) {
        if (img == null) {
            return;
        }
        VK10.vkDestroySampler(device, img.sampler(), null);
        if (img.mipLevels() > 1) {
            for (long mv : img.mipViews()) {
                VK10.vkDestroyImageView(device, mv, null);
            }
        }
        VK10.vkDestroyImageView(device, img.fullView(), null);
        Vma.vmaDestroyImage(allocator, img.image(), img.allocation());
    }

    private static long createImageView(
            VkDevice device, MemoryStack stack, long image, int format, int baseMip, int levelCount) {
        VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image).viewType(VK10.VK_IMAGE_VIEW_TYPE_2D).format(format)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(baseMip).levelCount(levelCount).baseArrayLayer(0).layerCount(1));
        LongBuffer pView = stack.mallocLong(1);
        int err = VK10.vkCreateImageView(device, viewInfo, null, pView);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkCreateImageView failed with VkResult " + err);
        }
        return pView.get(0);
    }

    private static long createHiZOrNearestClampSampler(VkDevice device, MemoryStack stack, boolean minReduction) {
        int filter = minReduction ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST;
        VkSamplerCreateInfo samplerInfo = VkSamplerCreateInfo.calloc(stack)
                .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(filter).minFilter(filter).mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .minLod(0.0f).maxLod(16.0f);
        if (minReduction) {
            VkSamplerReductionModeCreateInfo reduction = VkSamplerReductionModeCreateInfo.calloc(stack)
                    .sType(VK12.VK_STRUCTURE_TYPE_SAMPLER_REDUCTION_MODE_CREATE_INFO)
                    .reductionMode(VK12.VK_SAMPLER_REDUCTION_MODE_MIN);
            samplerInfo.pNext(reduction.address());
        }
        LongBuffer pSampler = stack.mallocLong(1);
        int err = VK10.vkCreateSampler(device, samplerInfo, null, pSampler);
        if (err != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkCreateSampler failed with VkResult " + err);
        }
        return pSampler.get(0);
    }
}
