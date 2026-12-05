package dev.voxelc.core.material;

import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.testutil.RecordingBindlessBackend;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Dual-Tier bindless descriptor set ({@code set=1}, bindings 0/1/2) layout contracts
 * and {@link BindlessTextureRegistry} Tier A color/alpha pool tracking.
 */
final class DualTierBindlessDescriptorTest {

    @Test
    void vulkanBindlessSet1DeclaresThreeUpdateAfterBindPartiallyBoundBindings() {
        List<VulkanBindlessDescriptorSet.BindingSpec> specs =
                VulkanBindlessDescriptorSet.describeBindings(
                        BindlessTextureRegistry.MAX_SLOTS,
                        BindlessTextureRegistry.MAX_TIER_A_POOLS);

        assertEquals(3, specs.size());

        int expectedFlags = VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT
                | VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;

        assertEquals(0, specs.get(0).binding());
        assertEquals(BindlessTextureRegistry.MAX_SLOTS, specs.get(0).descriptorCount());
        assertEquals(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, specs.get(0).descriptorType());
        assertEquals(expectedFlags, specs.get(0).bindingFlags());

        assertEquals(1, specs.get(1).binding());
        assertEquals(BindlessTextureRegistry.MAX_TIER_A_POOLS, specs.get(1).descriptorCount());
        assertEquals(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, specs.get(1).descriptorType());
        assertEquals(expectedFlags, specs.get(1).bindingFlags());

        assertEquals(2, specs.get(2).binding());
        assertEquals(BindlessTextureRegistry.MAX_TIER_A_POOLS, specs.get(2).descriptorCount());
        assertEquals(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, specs.get(2).descriptorType());
        assertEquals(expectedFlags, specs.get(2).bindingFlags());

        assertEquals(4_096 + 64 + 64,
                VulkanBindlessDescriptorSet.totalPoolDescriptorCount(4_096, 64));

        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(BindlessTextureRegistry.BINDING_TEX_2D));
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(BindlessTextureRegistry.BINDING_COLOR_ARRAYS));
        assertEquals(VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(BindlessTextureRegistry.BINDING_ALPHA_ARRAYS));
    }

    @Test
    void registryUpdatesDeduplicatesAndValidatesTierAColorAndAlphaPools() {
        RecordingBindlessBackend backend = new RecordingBindlessBackend();
        BindlessTextureRegistry registry = new BindlessTextureRegistry(backend);

        assertTrue(registry.registerOrUpdateColorArrayPool(0, 0x1001L, 0x2001L));
        assertTrue(registry.registerOrUpdateColorArrayPool(0, 0x1001L, 0x2001L)); // deduplicated
        assertEquals(1, backend.colorPoolUpdates().size());
        assertEquals(1, registry.activeColorPoolCount());

        // Resized array image updates existing pool descriptor.
        assertTrue(registry.registerOrUpdateColorArrayPool(0, 0x1002L, 0x2001L));
        assertEquals(2, backend.colorPoolUpdates().size());
        assertEquals(0x1002L, backend.colorPoolUpdates().get(1).imageViewHandle());

        // Zero handle is rejected without poisoning.
        assertFalse(registry.registerOrUpdateColorArrayPool(1, 0L, 0x2001L));
        assertFalse(registry.registerOrUpdateAlphaArrayPool(1, 0x3001L, 0L));
        assertEquals(1, registry.activeColorPoolCount());
        assertEquals(0, registry.activeAlphaPoolCount());

        // Alpha pool binding 2 tracks independently of color pool binding 1.
        assertTrue(registry.registerOrUpdateAlphaArrayPool(0, 0x3001L, 0x4001L));
        assertTrue(registry.registerOrUpdateAlphaArrayPool(63, 0x3002L, 0x4002L));
        assertEquals(2, backend.alphaPoolUpdates().size());
        assertEquals(2, registry.activeAlphaPoolCount());

        // Bounds enforcement.
        assertThrows(IllegalArgumentException.class,
                () -> registry.registerOrUpdateColorArrayPool(-1, 0x1L, 0x2L));
        assertThrows(IllegalArgumentException.class,
                () -> registry.registerOrUpdateColorArrayPool(64, 0x1L, 0x2L));
        assertThrows(IllegalArgumentException.class,
                () -> registry.registerOrUpdateAlphaArrayPool(64, 0x1L, 0x2L));

        // Reload clears cached pool handles cleanly.
        registry.beginResourceReload(10L);
        assertEquals(0, registry.activeColorPoolCount());
        assertEquals(0, registry.activeAlphaPoolCount());
    }
}
