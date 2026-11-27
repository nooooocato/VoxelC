package dev.voxelc.adapter.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Renderpearl {@link VulkanDevice} accessor exposing the underlying LWJGL {@link VkDevice}.
 */
@Mixin(value = VulkanDevice.class, remap = false)
public interface VulkanDeviceAccessor {

    /**
     * Returns the underlying native Vulkan logical device.
     *
     * @return LWJGL {@link VkDevice}
     */
    @Accessor("vkDevice")
    VkDevice voxelc$getVkDevice();
}
