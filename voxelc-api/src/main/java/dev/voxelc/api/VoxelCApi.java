package dev.voxelc.api;

import java.util.Objects;

/**
 * Public API metadata and mod-facing SPI entry points for VoxelC contracts.
 */
public final class VoxelCApi {

    public static final String MOD_ID = "voxelc";

    private static volatile TextureRegistryApi activeTextureRegistry = TextureRegistryApi.NO_OP;

    private VoxelCApi() {
    }

    /**
     * Returns the active {@link TextureRegistryApi} for explicit mod sprite registration into
     * VoxelC's Tier A bindless texture pools, or {@link TextureRegistryApi#NO_OP} when inactive.
     */
    public static TextureRegistryApi textureRegistry() {
        return activeTextureRegistry;
    }

    /**
     * Registers the active {@link TextureRegistryApi} implementation (called by {@code voxelc-adapter}
     * client initialization).
     */
    public static void registerTextureRegistry(TextureRegistryApi registry) {
        activeTextureRegistry = Objects.requireNonNull(registry, "registry");
    }

    /**
     * Resets the active {@link TextureRegistryApi} back to {@link TextureRegistryApi#NO_OP}.
     */
    public static void resetTextureRegistry() {
        activeTextureRegistry = TextureRegistryApi.NO_OP;
    }
}
