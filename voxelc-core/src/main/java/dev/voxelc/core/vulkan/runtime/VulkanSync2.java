package dev.voxelc.core.vulkan.runtime;

import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier2;

/**
 * Dispatches Synchronization2 pipeline barriers using Vulkan 1.3 core
 * ({@code vkCmdPipelineBarrier2}) when available or {@code VK_KHR_synchronization2}
 * ({@code vkCmdPipelineBarrier2KHR}) on Vulkan 1.2 devices such as Renderpearl.
 */
public final class VulkanSync2 {

    private VulkanSync2() {
    }

    /**
     * Emits a Synchronization2 pipeline barrier on {@code cmd}, selecting core Vulkan 1.3 or
     * {@code VK_KHR_synchronization2} based on the command buffer's loaded device capabilities.
     *
     * @param cmd active Vulkan command buffer
     * @param dep dependency info struct
     */
    public static void cmdPipelineBarrier2(VkCommandBuffer cmd, VkDependencyInfo dep) {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(dep, "dep");
        var caps = cmd.getCapabilities();
        if (caps.vkCmdPipelineBarrier2 != 0L) {
            VK13.vkCmdPipelineBarrier2(cmd, dep);
        } else if (caps.vkCmdPipelineBarrier2KHR != 0L) {
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
        } else {
            throw new IllegalStateException(
                    "Neither VK13 vkCmdPipelineBarrier2 nor KHR_synchronization2 vkCmdPipelineBarrier2KHR is available");
        }
    }

    static void emitTransferToComputeBarrier(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime,
            ViewportResourceSet vr, ComputeOutputTarget target) {
        emitTransferToComputeBarrier(cmd, runtime, vr, target, false);
    }

    record OutputBarrierTransition(int layout, long stageMask, long accessMask) {
    }

    static OutputBarrierTransition resolveOutputInitTransition(boolean fastClearOutputs) {
        return fastClearOutputs
                ? new OutputBarrierTransition(
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT,
                        VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                : new OutputBarrierTransition(
                        VK10.VK_IMAGE_LAYOUT_GENERAL,
                        VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                        VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT);
    }

    static void emitTransferToComputeBarrier(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime,
            ViewportResourceSet vr, ComputeOutputTarget target, boolean fastClearOutputs) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT)
                    .srcAccessMask(VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT)
                    .dstStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                    .dstAccessMask(VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT);

            OutputBarrierTransition outputInit = resolveOutputInitTransition(fastClearOutputs);

            VkImageMemoryBarrier2.Buffer imgBarriers = VkImageMemoryBarrier2.calloc(3, stack);
            int hizOldLayout = runtime.viewportImagesInitialized()
                    ? VK10.VK_IMAGE_LAYOUT_GENERAL : VK10.VK_IMAGE_LAYOUT_UNDEFINED;
            initImageBarrier(imgBarriers.get(0), vr.images().hizPyramid().image(), vr.sizing().hiZMipCount(),
                    VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                    VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    hizOldLayout, VK10.VK_IMAGE_LAYOUT_GENERAL);
            initImageBarrier(imgBarriers.get(1), target.colorImage(), 1,
                    VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                    outputInit.stageMask(), outputInit.accessMask(),
                    target.initialColorLayout(), outputInit.layout());
            initImageBarrier(imgBarriers.get(2), target.depthImage(), 1,
                    VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK13.VK_ACCESS_2_MEMORY_WRITE_BIT,
                    outputInit.stageMask(), outputInit.accessMask(),
                    target.initialDepthLayout(), outputInit.layout());

            cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem)
                    .pImageMemoryBarriers(imgBarriers));
            runtime.markViewportImagesInitialized();

            if (fastClearOutputs) {
                emitFastClearOutputTargets(cmd, stack, target);
            }
        }
    }

    private static void emitFastClearOutputTargets(
            VkCommandBuffer cmd, MemoryStack stack, ComputeOutputTarget target) {
        VkClearColorValue zeroClear = VkClearColorValue.calloc(stack)
                .float32(0, 0.0f).float32(1, 0.0f).float32(2, 0.0f).float32(3, 0.0f);
        VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                .baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);

        VK10.vkCmdClearColorImage(cmd, target.colorImage(), VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, zeroClear, range);
        VK10.vkCmdClearColorImage(cmd, target.depthImage(), VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, zeroClear, range);

        VkImageMemoryBarrier2.Buffer postClear = VkImageMemoryBarrier2.calloc(2, stack);
        initImageBarrier(postClear.get(0), target.colorImage(), 1,
                VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL);
        initImageBarrier(postClear.get(1), target.depthImage(), 1,
                VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT, VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL);
        cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                .pImageMemoryBarriers(postClear));
    }

    static void emitComputeToTransferBarrier(VkCommandBuffer cmd) {
        emitMemoryBarrier(cmd,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
                VK13.VK_ACCESS_2_TRANSFER_READ_BIT | VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT);
    }

    static void emitPhase2TransferToComputeBarrier(VkCommandBuffer cmd) {
        emitMemoryBarrier(cmd,
                VK13.VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT,
                VK13.VK_ACCESS_2_TRANSFER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT
                        | VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT);
    }

    static void emitComputeBarrier(VkCommandBuffer cmd) {
        emitMemoryBarrier(cmd,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT,
                VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT | VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT,
                VK13.VK_ACCESS_2_SHADER_READ_BIT | VK13.VK_ACCESS_2_SHADER_WRITE_BIT
                        | VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT);
    }

    static void emitOverlayToShaderReadBarrier(VkCommandBuffer cmd, ComputeOutputTarget target) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkImageMemoryBarrier2.Buffer imgs = VkImageMemoryBarrier2.calloc(2, stack);
            initImageBarrier(imgs.get(0), target.colorImage(), 1,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, target.finalColorLayout());
            initImageBarrier(imgs.get(1), target.depthImage(), 1,
                    VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_WRITE_BIT,
                    VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT, VK13.VK_ACCESS_2_SHADER_SAMPLED_READ_BIT,
                    VK10.VK_IMAGE_LAYOUT_GENERAL, target.finalDepthLayout());
            cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pImageMemoryBarriers(imgs));
        }
    }

    private static void emitMemoryBarrier(
            VkCommandBuffer cmd, long srcStage, long srcAccess, long dstStage, long dstAccess) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
                    .srcStageMask(srcStage)
                    .srcAccessMask(srcAccess)
                    .dstStageMask(dstStage)
                    .dstAccessMask(dstAccess);
            cmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack)
                    .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                    .pMemoryBarriers(mem));
        }
    }

    private static void initImageBarrier(
            VkImageMemoryBarrier2 b, long image, int mips,
            long srcStage, long srcAccess, long dstStage, long dstAccess,
            int oldLayout, int newLayout) {
        b.sType(VK13.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage)
                .srcAccessMask(srcAccess)
                .dstStageMask(dstStage)
                .dstAccessMask(dstAccess)
                .oldLayout(oldLayout)
                .newLayout(newLayout)
                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange(r -> r.aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                        .baseMipLevel(0).levelCount(mips).baseArrayLayer(0).layerCount(1));
    }
}
