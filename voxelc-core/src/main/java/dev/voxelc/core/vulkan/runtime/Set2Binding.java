package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.material.BindlessTextureRegistry;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;

/**
 * Exhaustive catalog of persistent {@code set=2} bindless bindings matching {@code
 * common/bindless_bindings.slang}. Ordinals equal Vulkan binding indices ({@code 0..2}).
 */
public enum Set2Binding {
    TEX_2D("g_Textures", BindlessTextureRegistry.MAX_SLOTS, VK10.VK_IMAGE_LAYOUT_GENERAL),
    COLOR_ARRAYS(
            "g_ColorArrays",
            BindlessTextureRegistry.MAX_TIER_A_POOLS,
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),
    ALPHA_ARRAYS(
            "g_AlphaArrays",
            BindlessTextureRegistry.MAX_TIER_A_POOLS,
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);

    public static final int COUNT = values().length;
    public static final int BINDING_FLAGS =
            VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT
                    | VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT;

    private static final Set2Binding[] VALUES = values();

    private final String slangName;
    private final int defaultCapacity;
    private final int imageLayout;

    Set2Binding(String slangName, int defaultCapacity, int imageLayout) {
        this.slangName = slangName;
        this.defaultCapacity = defaultCapacity;
        this.imageLayout = imageLayout;
    }

    public int binding() {
        return ordinal();
    }

    public String slangName() {
        return slangName;
    }

    public int descriptorType() {
        return VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    }

    public int stageFlags() {
        return VK10.VK_SHADER_STAGE_COMPUTE_BIT;
    }

    public int defaultCapacity() {
        return defaultCapacity;
    }

    public int imageLayout() {
        return imageLayout;
    }

    public int capacityFor(int maxTex2DSlots, int maxTierAPools) {
        return switch (this) {
            case TEX_2D -> maxTex2DSlots;
            case COLOR_ARRAYS, ALPHA_ARRAYS -> maxTierAPools;
        };
    }

    public static Set2Binding byBinding(int binding) {
        if (binding < 0 || binding >= COUNT) {
            throw new IllegalArgumentException(
                    "Set 2 binding out of range [0, " + (COUNT - 1) + "]: " + binding);
        }
        return VALUES[binding];
    }
}
