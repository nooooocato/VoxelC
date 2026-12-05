package dev.voxelc.adapter.mixin.accessor;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Renderpearl {@link VulkanDevice} accessor exposing the underlying LWJGL {@link VkDevice},
 * enabled {@link FeatureSet}, and {@link VulkanCommandEncoder}.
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

    /**
     * Returns the enabled Renderpearl {@link FeatureSet} negotiated during device creation.
     *
     * @return enabled feature set
     */
    @Accessor("enabledFeatures")
    FeatureSet voxelc$getEnabledFeatures();

    /**
     * Returns the primary {@link VulkanCommandEncoder} owned by this device.
     *
     * @return Vulkan command encoder
     */
    @Accessor("commandEncoder")
    VulkanCommandEncoder voxelc$getCommandEncoder();
}
