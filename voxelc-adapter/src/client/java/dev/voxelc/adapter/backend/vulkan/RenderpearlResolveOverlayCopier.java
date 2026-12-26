package dev.voxelc.adapter.backend.vulkan;

import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;

/**
 * Performs Vulkan image layout transitions and copy fallback from internal VMA overlay images into
 * host Renderpearl resolve targets when zero-copy direct write is inactive.
 */
final class RenderpearlResolveOverlayCopier {

    private RenderpearlResolveOverlayCopier() {}

    static void copyToHostTargets(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            long dstColor,
            long dstDepth,
            int width,
            int height,
            boolean copyDepth) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int count = copyDepth ? 2 : 1;
            VkImageMemoryBarrier2.Buffer preBarriers =
                    VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(
                    preBarriers.get(0),
                    internalColorImage,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            fillBarrier(
                    preBarriers.get(1),
                    dstColor,
                    VK13.VK_PIPELINE_STAGE_2_NONE,
                    0L,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            if (copyDepth) {
                fillBarrier(
                        preBarriers.get(2),
                        internalDepthImage,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                fillBarrier(
                        preBarriers.get(3),
                        dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_NONE,
                        0L,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType$Default()
                            .pImageMemoryBarriers(preBarriers));

            VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
            region.srcSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.dstSubresource(s -> s.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1));
            region.extent(e -> e.width(width).height(height).depth(1));
            VK10.vkCmdCopyImage(
                    cmd,
                    internalColorImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dstColor,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region);
            if (copyDepth) {
                VK10.vkCmdCopyImage(
                        cmd,
                        internalDepthImage,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        dstDepth,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        region);
            }

            VkImageMemoryBarrier2.Buffer postBarriers =
                    VkImageMemoryBarrier2.calloc(count * 2, stack);
            fillBarrier(
                    postBarriers.get(0),
                    dstColor,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_GENERAL);
            fillBarrier(
                    postBarriers.get(1),
                    internalColorImage,
                    VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                    VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            if (copyDepth) {
                fillBarrier(
                        postBarriers.get(2),
                        dstDepth,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_GENERAL);
                fillBarrier(
                        postBarriers.get(3),
                        internalDepthImage,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_READ_BIT,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            }
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack)
                            .sType$Default()
                            .pImageMemoryBarriers(postBarriers));
        }
    }

    /**
     * Synchronizes Vanilla {@code executeSolid} attachment writes on {@code mainTarget} before
     * VoxelC's {@code SEED_VANILLA_SOLID} compute pass samples them in {@code
     * VK_IMAGE_LAYOUT_GENERAL}.
     */
    static void emitVanillaSolidToComputeBarriers(
            VkCommandBuffer cmd, long mainColorImage, long mainDepthImage, int depthAspectMask) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer barriers = VkImageMemoryBarrier2.calloc(2, stack);
            fillVanillaSolidToComputeBarriers(
                    barriers, mainColorImage, mainDepthImage, depthAspectMask);
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barriers));
        }
    }

    static void fillVanillaSolidToComputeBarriers(
            VkImageMemoryBarrier2.Buffer barriers,
            long mainColorImage,
            long mainDepthImage,
            int depthAspectMask) {
        fillBarrier(
                barriers.get(0),
                mainColorImage,
                VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        fillBarrier(
                barriers.get(1),
                mainDepthImage,
                VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                        | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                depthAspectMask);
    }

    /**
     * Synchronizes {@code SEED_VANILLA_SOLID} compute reads on {@code mainTarget} before VoxelC's
     * fullscreen resolve graphics pass writes back to {@code mainTarget} color and depth
     * attachments.
     */
    static void emitComputeToMainTargetBarriers(
            VkCommandBuffer cmd, long mainColorImage, long mainDepthImage, int depthAspectMask) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer barriers = VkImageMemoryBarrier2.calloc(2, stack);
            fillComputeToMainTargetBarriers(
                    barriers, mainColorImage, mainDepthImage, depthAspectMask);
            VulkanSync2.cmdPipelineBarrier2(
                    cmd,
                    VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(barriers));
        }
    }

    static void fillComputeToMainTargetBarriers(
            VkImageMemoryBarrier2.Buffer barriers,
            long mainColorImage,
            long mainDepthImage,
            int depthAspectMask) {
        fillBarrier(
                barriers.get(0),
                mainColorImage,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                0L,
                VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
                        | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        fillBarrier(
                barriers.get(1),
                mainDepthImage,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                0L,
                VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                        | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT,
                VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                        | VK13.VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                depthAspectMask);
    }

    private static void fillBarrier(
            VkImageMemoryBarrier2 b,
            long image,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess,
            int oldLayout,
            int newLayout) {
        fillBarrier(
                b,
                image,
                srcStage,
                srcAccess,
                dstStage,
                dstAccess,
                oldLayout,
                newLayout,
                VK10.VK_IMAGE_ASPECT_COLOR_BIT);
    }

    private static void fillBarrier(
            VkImageMemoryBarrier2 b,
            long image,
            long srcStage,
            long srcAccess,
            long dstStage,
            long dstAccess,
            int oldLayout,
            int newLayout,
            int aspectMask) {
        b.sType$Default()
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(aspectMask).levelCount(1).layerCount(1));
    }
}
