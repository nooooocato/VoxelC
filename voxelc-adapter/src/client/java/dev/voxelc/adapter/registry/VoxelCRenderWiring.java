package dev.voxelc.adapter.registry;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Explicit Pure-DI Composition Root wiring VoxelC's flat block profile table with optional
 * startup-only {@link ServiceLoader} discovery for {@link VoxelCRenderModule} extensions.
 */
public final class VoxelCRenderWiring {

    private static final VoxelCRenderWiring SHARED = createWithServiceLoader();

    private final BlockProfileRegistry blockProfiles;

    private VoxelCRenderWiring(BlockProfileRegistry blockProfiles) {
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
    }

    /** @return process-wide default wiring initialized via startup {@link ServiceLoader}. */
    public static VoxelCRenderWiring shared() {
        return SHARED;
    }

    /** Creates a wiring instance discovering {@link VoxelCRenderModule} services once at startup. */
    public static VoxelCRenderWiring createWithServiceLoader() {
        List<VoxelCRenderModule> discovered = new ArrayList<>();
        ServiceLoader.load(VoxelCRenderModule.class, VoxelCRenderWiring.class.getClassLoader())
                .forEach(discovered::add);
        return create(discovered);
    }

    /**
     * Creates a wiring instance from explicit {@code modules} (useful for Pure DI and headless tests).
     *
     * @param modules startup extension modules
     * @return wired registries
     */
    public static VoxelCRenderWiring create(List<VoxelCRenderModule> modules) {
        Objects.requireNonNull(modules, "modules");
        BlockProfileRegistry blockProfiles = new BlockProfileRegistry();
        for (VoxelCRenderModule module : modules) {
            if (module != null) {
                module.registerBlockRules(blockProfiles);
            }
        }
        return new VoxelCRenderWiring(blockProfiles);
    }

    /** @return flat thread-safe block render profile table. */
    public BlockProfileRegistry blockProfiles() {
        return blockProfiles;
    }
}
