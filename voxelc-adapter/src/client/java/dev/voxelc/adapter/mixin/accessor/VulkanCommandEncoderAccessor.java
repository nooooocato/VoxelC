package dev.voxelc.adapter.mixin.accessor;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Renderpearl {@link VulkanCommandEncoder} accessor exposing the active {@link VkCommandBuffer}.
 */
@Mixin(value = VulkanCommandEncoder.class, remap = false)
public interface VulkanCommandEncoderAccessor {

    /**
     * Returns the currently recording native Vulkan command buffer.
     *
     * @return LWJGL {@link VkCommandBuffer}, or {@code null} if not recording
     */
    @Accessor("currentCommandBuffer")
    VkCommandBuffer voxelc$getCurrentCommandBuffer();
}
