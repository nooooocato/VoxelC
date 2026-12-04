package dev.voxelc.texture;

import dev.voxelc.api.VoxelCApi;

/**
 * Pure texture preprocessing, KTX2/Basis Universal encoding, and disk cache marker for VoxelC.
 * This module must never depend on Vulkan, Minecraft, Fabric, {@code voxelc-core},
 * {@code voxelc-adapter}, or {@code voxelc-agent}.
 */
public final class VoxelCTexture {

    private VoxelCTexture() {
    }

    /**
     * Returns the canonical VoxelC mod identifier.
     *
     * @return the mod identifier string ({@code "voxelc"})
     */
    public static String modId() {
        return VoxelCApi.MOD_ID;
    }
}
