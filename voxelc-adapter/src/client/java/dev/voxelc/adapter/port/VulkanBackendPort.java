package dev.voxelc.adapter.port;

import java.util.Set;

/**
 * Adapter port consolidating Renderpearl / Vulkan device & command encoder Mixin hooks
 * (Spec Section 3.7).
 *
 * <p>Unwraps the active {@code VkDevice}, {@code VkPhysicalDevice}, {@code VkCommandBuffer},
 * and enabled feature sets, and registers the mandatory {@code INT64_ATOMICS}
 * ({@code shaderInt64} + {@code shaderBufferInt64Atomics}) and optional
 * {@code SHARED_INT64_ATOMICS}, {@code BINDLESS_TEXTURES}, and {@code SUBGROUP_SIZE_CONTROL}
 * feature flags.
 */
public interface VulkanBackendPort {

    /** Custom Renderpearl image usage bit requesting {@code VK_IMAGE_USAGE_STORAGE_BIT}. */
    int CUSTOM_STORAGE_IMAGE_USAGE_BIT = 1 << 8;

    /**
     * Returns whether the active Renderpearl backend is Vulkan.
     *
     * @return {@code true} when Vulkan backend is active
     */
    boolean isVulkanBackendActive();

    /**
     * Returns the unwrapped {@code VkPhysicalDevice} native handle, or {@code 0L} if unavailable.
     *
     * @return native handle
     */
    long physicalDeviceHandle();

    /**
     * Returns the unwrapped {@code VkDevice} native handle, or {@code 0L} if unavailable.
     *
     * @return native handle
     */
    long deviceHandle();

    /**
     * Returns the current frame's {@code VkCommandBuffer} native handle, or {@code 0L} outside recording.
     *
     * @return native command buffer handle
     */
    long currentCommandBufferHandle();

    /**
     * Returns the set of enabled Renderpearl/Vulkan feature identifiers.
     *
     * @return immutable set of enabled feature names
     */
    Set<String> enabledFeatures();

    /**
     * Returns whether mandatory 64-bit buffer atomics ({@code shaderInt64} and
     * {@code shaderBufferInt64Atomics}) are enabled.
     *
     * @return {@code true} if enabled
     */
    boolean isBufferInt64AtomicsEnabled();

    /**
     * Returns whether optional {@code shaderSharedInt64Atomics} is enabled.
     *
     * @return {@code true} if enabled
     */
    boolean isSharedInt64AtomicsEnabled();

    /**
     * Returns whether optional Vulkan 1.2 descriptor indexing bindless textures are enabled.
     *
     * @return {@code true} if enabled
     */
    boolean isBindlessTexturesEnabled();

    /**
     * Returns whether optional {@code VK_EXT_subgroup_size_control} (or Vulkan 1.3 equivalent) is enabled.
     *
     * @return {@code true} if enabled
     */
    boolean isSubgroupSizeControlEnabled();
}
