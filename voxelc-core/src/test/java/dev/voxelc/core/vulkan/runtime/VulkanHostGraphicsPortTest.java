package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.host.HostGraphicsPort;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

/**
 * Verifies {@link VulkanHostGraphicsPort} extends {@link HostGraphicsPort} and safely bridges null
 * LWJGL dispatchable handles to {@code 0L} primitive handles.
 */
final class VulkanHostGraphicsPortTest {

    @Test
    void extendsHostGraphicsPortAndBridgesNullHandlesToZero() {
        VulkanHostGraphicsPort port =
                new VulkanHostGraphicsPort() {
                    @Override
                    public VkPhysicalDevice vkPhysicalDevice() {
                        return null;
                    }

                    @Override
                    public VkDevice vkDevice() {
                        return null;
                    }

                    @Override
                    public VkCommandBuffer currentVkCommandBuffer() {
                        return null;
                    }

                    @Override
                    public boolean isVulkanBackendActive() {
                        return false;
                    }

                    @Override
                    public Set<String> enabledFeatures() {
                        return Set.of();
                    }

                    @Override
                    public boolean isBufferInt64AtomicsEnabled() {
                        return false;
                    }

                    @Override
                    public boolean isSharedInt64AtomicsEnabled() {
                        return false;
                    }

                    @Override
                    public boolean isBindlessTexturesEnabled() {
                        return false;
                    }

                    @Override
                    public boolean isSubgroupSizeControlEnabled() {
                        return false;
                    }
                };

        assertTrue(port instanceof HostGraphicsPort);
        assertEquals(0L, port.physicalDeviceHandle());
        assertEquals(0L, port.deviceHandle());
        assertEquals(0L, port.currentCommandBufferHandle());
        assertNull(port.acquireComputeOutputTarget(false, null, false));
        port.close();
    }
}
