package dev.voxelc.core.material;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.vulkan.runtime.Set2Binding;
import dev.voxelc.core.vulkan.runtime.VulkanBindlessDescriptorSet;
import dev.voxelc.testutil.RecordingBindlessBackend;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;

/**
 * Verifies Dual-Tier bindless descriptor set ({@code set=2}, bindings 0/1/2) layout contracts via
 * {@link Set2Binding} and {@link BindlessTextureRegistry} Tier A color/alpha pool tracking.
 */
final class DualTierBindlessDescriptorTest {

    @Test
    void set2BindingEnumDeclaresThreeUpdateAfterBindPartiallyBoundBindings() {
        Set2Binding[] values = Set2Binding.values();
        assertEquals(3, values.length);
        assertEquals(3, Set2Binding.COUNT);

        int expectedFlags =
                VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT
                        | VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;
        assertEquals(expectedFlags, Set2Binding.BINDING_FLAGS);

        assertEquals(0, Set2Binding.TEX_2D.binding());
        assertEquals("g_Textures", Set2Binding.TEX_2D.slangName());
        assertEquals(BindlessTextureRegistry.MAX_SLOTS, Set2Binding.TEX_2D.defaultCapacity());
        assertEquals(4_096, Set2Binding.TEX_2D.capacityFor(4_096, 64));
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                Set2Binding.TEX_2D.descriptorType());
        assertEquals(VK10.VK_SHADER_STAGE_COMPUTE_BIT, Set2Binding.TEX_2D.stageFlags());
        assertEquals(VK10.VK_IMAGE_LAYOUT_GENERAL, Set2Binding.TEX_2D.imageLayout());

        assertEquals(1, Set2Binding.COLOR_ARRAYS.binding());
        assertEquals("g_ColorArrays", Set2Binding.COLOR_ARRAYS.slangName());
        assertEquals(
                BindlessTextureRegistry.MAX_TIER_A_POOLS,
                Set2Binding.COLOR_ARRAYS.defaultCapacity());
        assertEquals(64, Set2Binding.COLOR_ARRAYS.capacityFor(4_096, 64));
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                Set2Binding.COLOR_ARRAYS.descriptorType());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                Set2Binding.COLOR_ARRAYS.imageLayout());

        assertEquals(2, Set2Binding.ALPHA_ARRAYS.binding());
        assertEquals("g_AlphaArrays", Set2Binding.ALPHA_ARRAYS.slangName());
        assertEquals(
                BindlessTextureRegistry.MAX_TIER_A_POOLS,
                Set2Binding.ALPHA_ARRAYS.defaultCapacity());
        assertEquals(64, Set2Binding.ALPHA_ARRAYS.capacityFor(4_096, 64));
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                Set2Binding.ALPHA_ARRAYS.descriptorType());
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                Set2Binding.ALPHA_ARRAYS.imageLayout());

        for (Set2Binding b : values) {
            assertSame(b, Set2Binding.byBinding(b.binding()));
        }
        assertThrows(IllegalArgumentException.class, () -> Set2Binding.byBinding(-1));
        assertThrows(IllegalArgumentException.class, () -> Set2Binding.byBinding(3));

        assertEquals(
                4_096 + 64 + 64, VulkanBindlessDescriptorSet.totalPoolDescriptorCount(4_096, 64));

        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(
                        BindlessTextureRegistry.BINDING_TEX_2D));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(
                        BindlessTextureRegistry.BINDING_COLOR_ARRAYS));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                VulkanBindlessDescriptorSet.imageLayoutForBinding(
                        BindlessTextureRegistry.BINDING_ALPHA_ARRAYS));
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
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.registerOrUpdateColorArrayPool(-1, 0x1L, 0x2L));
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.registerOrUpdateColorArrayPool(64, 0x1L, 0x2L));
        assertThrows(
                IllegalArgumentException.class,
                () -> registry.registerOrUpdateAlphaArrayPool(64, 0x1L, 0x2L));

        // Reload clears cached pool handles cleanly.
        registry.beginResourceReload(10L);
        assertEquals(0, registry.activeColorPoolCount());
        assertEquals(0, registry.activeAlphaPoolCount());
    }

    @Test
    void worldUnloadRetiresDynamicSlotsWithoutClearingTierAPools() {
        RecordingBindlessBackend backend = new RecordingBindlessBackend();
        BindlessTextureRegistry registry = new BindlessTextureRegistry(backend);

        assertTrue(registry.registerOrUpdateColorArrayPool(0, 0x1001L, 0x2001L));
        assertTrue(registry.registerOrUpdateAlphaArrayPool(0, 0x3001L, 0x4001L));
        int dynSlot = registry.registerOrUpdate("minecraft:dynamic/sky", 0x5001L, 0x6001L);
        assertTrue(dynSlot >= 1);
        assertEquals(1, registry.activeDynamicCount());

        registry.beginWorldUnload(10L, 0x100L, 0x200L);
        assertEquals(
                0,
                registry.activeDynamicCount(),
                "beginWorldUnload must retire world-scoped Tier-B dynamic slots");
        assertEquals(
                1,
                registry.activeColorPoolCount(),
                "beginWorldUnload must preserve resource-pack-scoped Tier-A color pools");
        assertEquals(
                1,
                registry.activeAlphaPoolCount(),
                "beginWorldUnload must preserve resource-pack-scoped Tier-A alpha pools");
    }
}
