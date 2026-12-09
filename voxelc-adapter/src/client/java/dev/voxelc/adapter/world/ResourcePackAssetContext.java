package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.MicroLodGsonLoader;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.VoxelCRenderModule;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.world.BlockStateDescriptorTable;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Runtime-owned container unifying all 6 resource-pack-scoped lookup tables and caches so
 * {@code voxelc-adapter} has zero mutable resource-pack singletons and multiple client runtimes
 * stay 100% isolated:
 * <ol>
 *   <li>{@link BlockProfileRegistry}</li>
 *   <li>{@link BlockMaterialRegistry}</li>
 *   <li>{@link MicroLodGsonLoader}</li>
 *   <li>{@link VanillaModelPrototypeScanner}</li>
 *   <li>{@link CutoutSpriteMaskCache}</li>
 *   <li>{@link BlockStateLookupCache}</li>
 * </ol>
 *
 * <p>Reloaded strictly on {@code onResourceReload} (never on {@code onWorldUnload}).
 */
public final class ResourcePackAssetContext {

    private final BlockProfileRegistry blockProfiles;
    private final BlockMaterialRegistry blockMaterials;
    private final MicroLodGsonLoader microLodLoader;
    private final VanillaModelPrototypeScanner modelPrototypeScanner;
    private final CutoutSpriteMaskCache cutoutSpriteMasks;
    private final BlockStateLookupCache blockStateLookups;
    private final Custom3DModelCache custom3DModels = new Custom3DModelCache();
    private final AtomicLong reloadGeneration = new AtomicLong(0L);
    private volatile BlockStateDescriptorTable blockStateDescriptors = BlockStateDescriptorTable.EMPTY;
    private volatile boolean blockStateDescriptorsHasMaterials = true;

    private ResourcePackAssetContext(
            BlockProfileRegistry blockProfiles,
            BlockMaterialRegistry blockMaterials,
            MicroLodGsonLoader microLodLoader,
            VanillaModelPrototypeScanner modelPrototypeScanner,
            CutoutSpriteMaskCache cutoutSpriteMasks,
            BlockStateLookupCache blockStateLookups
    ) {
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        this.blockMaterials = Objects.requireNonNull(blockMaterials, "blockMaterials");
        this.microLodLoader = Objects.requireNonNull(microLodLoader, "microLodLoader");
        this.modelPrototypeScanner = Objects.requireNonNull(modelPrototypeScanner, "modelPrototypeScanner");
        this.cutoutSpriteMasks = Objects.requireNonNull(cutoutSpriteMasks, "cutoutSpriteMasks");
        this.blockStateLookups = Objects.requireNonNull(blockStateLookups, "blockStateLookups");
    }

    /** Creates a fresh isolated context discovering {@link VoxelCRenderModule} extensions via ServiceLoader. */
    public static ResourcePackAssetContext createWithServiceLoader() {
        return create(BlockProfileRegistry.createWithServiceLoader());
    }

    /** Creates a fresh isolated context applying explicit {@code modules}. */
    public static ResourcePackAssetContext create(List<VoxelCRenderModule> modules) {
        return create(BlockProfileRegistry.create(modules));
    }

    /** Creates a fresh isolated context with default empty block-profile rules (ideal for headless tests). */
    public static ResourcePackAssetContext createDefault() {
        return create(new BlockProfileRegistry());
    }

    private static ResourcePackAssetContext create(BlockProfileRegistry blockProfiles) {
        return new ResourcePackAssetContext(
                blockProfiles,
                new BlockMaterialRegistry(blockProfiles),
                new MicroLodGsonLoader(),
                new VanillaModelPrototypeScanner(),
                new CutoutSpriteMaskCache(),
                new BlockStateLookupCache()
        );
    }

    /** Returns the flat block render-profile registry. */
    public BlockProfileRegistry blockProfiles() {
        return blockProfiles;
    }

    /** Returns the block face material registry. */
    public BlockMaterialRegistry blockMaterials() {
        return blockMaterials;
    }

    /** Returns the two-tier Micro-LOD JSON loader. */
    public MicroLodGsonLoader microLodLoader() {
        return microLodLoader;
    }

    /** Returns the currently active compiled V3 Micro-LOD table. */
    public CompiledLodTable activeLodTable() {
        return microLodLoader.activeTable();
    }

    /** Returns the resource-pack block model prototype scanner. */
    public VanillaModelPrototypeScanner modelPrototypeScanner() {
        return modelPrototypeScanner;
    }

    /** Returns the instance-scoped cutout sprite alpha mask cache. */
    public CutoutSpriteMaskCache cutoutSpriteMasks() {
        return cutoutSpriteMasks;
    }

    /** Returns the instance-scoped block registry ID and tag lookup cache. */
    public BlockStateLookupCache blockStateLookups() {
        return blockStateLookups;
    }

    /** Returns the instance-scoped resource-pack custom 3D model cache. */
    public Custom3DModelCache custom3DModels() {
        return custom3DModels;
    }

    /** Returns the reload-baked flat primitive {@link BlockStateDescriptorTable} (FR-2). */
    public BlockStateDescriptorTable blockStateDescriptors() {
        if (!blockStateDescriptorsHasMaterials && BlockStateDescriptorBaker.isClientModelSetReady()) {
            synchronized (this) {
                if (!blockStateDescriptorsHasMaterials && BlockStateDescriptorBaker.isClientModelSetReady()) {
                    setBlockStateDescriptors(BlockStateDescriptorBaker.bakeFromRegistry(
                            blockMaterials, null, activeLodTable(), blockStateLookups,
                            blockProfiles, custom3DModels, cutoutSpriteMasks));
                    blockStateDescriptorsHasMaterials = true;
                }
            }
        }
        return blockStateDescriptors;
    }

    /** Installs a freshly baked {@link BlockStateDescriptorTable} after resource reload. */
    public void setBlockStateDescriptors(BlockStateDescriptorTable descriptors) {
        this.blockStateDescriptors = descriptors != null ? descriptors : BlockStateDescriptorTable.EMPTY;
        this.blockStateDescriptorsHasMaterials = true;
    }

    /** Returns the number of resource-pack reloads executed on this context. */
    public long reloadGeneration() {
        return reloadGeneration.get();
    }

    /** Performs initial resource-pack population from the live Minecraft client at startup. */
    public void loadInitialFromClient() {
        microLodLoader.reloadFromClient();
        modelPrototypeScanner.reloadFromClient();
        boolean ready = BlockStateDescriptorBaker.isClientModelSetReady();
        setBlockStateDescriptors(BlockStateDescriptorBaker.bakeFromRegistry(
                blockMaterials, null, activeLodTable(), blockStateLookups,
                blockProfiles, custom3DModels, cutoutSpriteMasks));
        blockStateDescriptorsHasMaterials = ready;
    }

    /**
     * Clears all cached resource-pack lookups and reloads Micro-LOD rules and model prototypes.
     * Invoked exclusively on {@code onResourceReload} (never on {@code onWorldUnload}).
     */
    public MicroLodGsonLoader.ReloadResult reload(
            ResourceManager resourceManager,
            Function<ResourceManager, List<String>> overlayCollector,
            Path userConfigPath
    ) {
        blockProfiles.clearCache();
        cutoutSpriteMasks.clearCache();
        blockStateLookups.clearCache();
        custom3DModels.clearCache();
        blockMaterials.reset();

        if (resourceManager != null) {
            modelPrototypeScanner.reloadFromResourceManager(resourceManager);
        } else {
            modelPrototypeScanner.reloadFromClient();
        }

        MicroLodGsonLoader.ReloadResult lodResult;
        if (overlayCollector != null) {
            List<String> overlays = overlayCollector.apply(resourceManager);
            lodResult = microLodLoader.reload(overlays, userConfigPath);
        } else if (resourceManager != null) {
            lodResult = microLodLoader.reloadFromResourceManager(resourceManager, userConfigPath);
        } else {
            lodResult = microLodLoader.reloadFromClient();
        }
        boolean ready = BlockStateDescriptorBaker.isClientModelSetReady();
        setBlockStateDescriptors(BlockStateDescriptorBaker.bakeFromRegistry(
                blockMaterials, null, activeLodTable(), blockStateLookups,
                blockProfiles, custom3DModels, cutoutSpriteMasks));
        blockStateDescriptorsHasMaterials = ready;
        reloadGeneration.incrementAndGet();
        return lodResult;
    }
}
