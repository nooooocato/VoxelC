package dev.voxelc.core.vulkan.runtime;

import java.util.Objects;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;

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
}
