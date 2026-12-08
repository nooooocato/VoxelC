package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.host.HostGraphicsPort;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;

/**
 * LWJGL-typed Vulkan extension of {@link HostGraphicsPort} residing strictly in {@code voxelc-core}.
 *
 * <p>Preserves full LWJGL dispatchable handle wrappers ({@link VkDevice}, {@link VkPhysicalDevice},
 * {@link VkCommandBuffer}) along with their loaded extension {@code VKCapabilities}
 * ({@code vkCmdPipelineBarrier2KHR}, {@code vkGetPipelineExecutablePropertiesKHR}, etc.) so core
 * never reconstructs crippled wrappers from raw {@code long} handles.
 */
public interface VulkanHostGraphicsPort extends HostGraphicsPort {

    /**
     * @return active LWJGL {@link VkPhysicalDevice} wrapper, or {@code null} if unavailable
     */
    VkPhysicalDevice vkPhysicalDevice();

    /**
     * @return active LWJGL {@link VkDevice} wrapper preserving extension {@code VKCapabilities},
     *         or {@code null} if unavailable
     */
    VkDevice vkDevice();

    /**
     * @return active frame LWJGL {@link VkCommandBuffer} wrapper, or {@code null} outside recording
     */
    VkCommandBuffer currentVkCommandBuffer();

    @Override
    default long physicalDeviceHandle() {
        VkPhysicalDevice pd = vkPhysicalDevice();
        return pd != null ? pd.address() : 0L;
    }

    @Override
    default long deviceHandle() {
        VkDevice dev = vkDevice();
        return dev != null ? dev.address() : 0L;
    }

    @Override
    default long currentCommandBufferHandle() {
        VkCommandBuffer cmd = currentVkCommandBuffer();
        return cmd != null ? cmd.address() : 0L;
    }

    /**
     * Acquires the {@link ComputeOutputTarget} for the current frame, falling back to
     * {@code fallbackResources} when direct-write is unavailable or HDR is requested on an LDR target.
     */
    default ComputeOutputTarget acquireComputeOutputTarget(
            boolean requiresHdrSceneColor,
            ViewportResourceSet fallbackResources,
            boolean internalImagesInitialized) {
        return null;
    }

    /** Host Vulkan transfer &amp; graphics queue handles/families for {@link AsyncTransferUploadDispatcher}. */
    record TransferQueueInfo(
            VkQueue transferQueue,
            int transferQueueFamily,
            VkQueue graphicsQueue,
            int graphicsQueueFamily) {
        public static final TransferQueueInfo UNAVAILABLE = new TransferQueueInfo(null, -1, null, -1);

        public boolean hasDedicatedTransferQueue() {
            return transferQueue != null && graphicsQueue != null
                    && transferQueue.address() != graphicsQueue.address();
        }
    }

    /** Returns host {@code transferQueue} and {@code graphicsQueue} handles/families when available. */
    default TransferQueueInfo transferQueueInfo() {
        return TransferQueueInfo.UNAVAILABLE;
    }

    /**
     * Copies internal VMA overlay targets into host resolve targets when direct-write is inactive.
     */
    default void copyFromInternalOverlayIfNeeded(
            VkCommandBuffer cmd,
            long internalColorImage,
            long internalDepthImage,
            int width,
            int height,
            boolean copyDepth) {
    }
}
