package dev.voxelc.adapter.registry;

/**
 * Startup-only SPI extension point discovered via {@link java.util.ServiceLoader} so internal
 * subsystems or third-party add-ons can register custom block classification rules once at
 * initialization with zero runtime reflection overhead.
 */
public interface VoxelCRenderModule {

    /**
     * Registers custom {@link BlockProfileRegistry.BlockProfileRule} entries.
     *
     * @param blockProfiles flat block render profile registry
     */
    default void registerBlockRules(BlockProfileRegistry blockProfiles) {
    }
}
