package dev.voxelc.adapter.world;

import dev.voxelc.adapter.config.LodConfigLoader;
import dev.voxelc.adapter.registry.BlockProfileRegistry;
import dev.voxelc.adapter.registry.VoxelCRenderModule;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.lod.CompiledLodPolicyTable;
import dev.voxelc.lod.DynamicModelTopologyCache;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.server.packs.resources.ResourceManager;

/**
 * Runtime-owned container unifying resource-pack-scoped lookup tables and caches so {@code
 * voxelc-adapter} has zero mutable resource-pack singletons and multiple client runtimes stay 100%
 * isolated.
 *
 * <p>Reloaded strictly on {@code onResourceReload} (never on {@code onWorldUnload}).
 */
public final class ResourcePackAssetContext {

    private final BlockProfileRegistry blockProfiles;
    private final BlockMaterialRegistry blockMaterials;
    private final BlockStateLookupCache blockStateLookups;
    private final Custom3DModelCache custom3DModels = new Custom3DModelCache();
    private final DynamicModelTopologyCache dynamicTopologyCache = new DynamicModelTopologyCache();
    private final AtomicLong reloadGeneration = new AtomicLong(0L);
    private volatile Stream1LodConfig activeStream1LodConfig = Stream1LodConfig.DEFAULTS;
    private volatile CompiledLodPolicyTable activePolicyTable = CompiledLodPolicyTable.u1Default();
    private volatile BlockStateDescriptorTable blockStateDescriptors =
            BlockStateDescriptorTable.EMPTY;
    private volatile boolean blockStateDescriptorsHasMaterials = true;
    private volatile MacroMaskRegistry lastMacroMasks;

    private ResourcePackAssetContext(
            BlockProfileRegistry blockProfiles,
            BlockMaterialRegistry blockMaterials,
            BlockStateLookupCache blockStateLookups) {
        this.blockProfiles = Objects.requireNonNull(blockProfiles, "blockProfiles");
        this.blockMaterials = Objects.requireNonNull(blockMaterials, "blockMaterials");
        this.blockStateLookups = Objects.requireNonNull(blockStateLookups, "blockStateLookups");
    }

    /**
     * Creates a fresh isolated context discovering {@link VoxelCRenderModule} extensions via
     * ServiceLoader.
     */
    public static ResourcePackAssetContext createWithServiceLoader() {
        return create(BlockProfileRegistry.createWithServiceLoader());
    }

    /** Creates a fresh isolated context applying explicit {@code modules}. */
    public static ResourcePackAssetContext create(List<VoxelCRenderModule> modules) {
        return create(BlockProfileRegistry.create(modules));
    }

    /**
     * Creates a fresh isolated context with default empty block-profile rules (ideal for headless
     * tests).
     */
    public static ResourcePackAssetContext createDefault() {
        return create(new BlockProfileRegistry());
    }

    private static ResourcePackAssetContext create(BlockProfileRegistry blockProfiles) {
        return new ResourcePackAssetContext(
                blockProfiles,
                new BlockMaterialRegistry(blockProfiles),
                new BlockStateLookupCache());
    }

    public BlockProfileRegistry blockProfiles() {
        return blockProfiles;
    }

    public BlockMaterialRegistry blockMaterials() {
        return blockMaterials;
    }

    public Stream1LodConfig activeStream1LodConfig() {
        return activeStream1LodConfig;
    }

    public DynamicModelTopologyCache dynamicTopologyCache() {
        return dynamicTopologyCache;
    }

    public BlockStateLookupCache blockStateLookups() {
        return blockStateLookups;
    }

    public Custom3DModelCache custom3DModels() {
        return custom3DModels;
    }

    public void setActivePolicyTable(CompiledLodPolicyTable policyTable) {
        this.activePolicyTable =
                policyTable != null ? policyTable : CompiledLodPolicyTable.u1Default();
    }

    /** Returns the reload-baked flat primitive {@link BlockStateDescriptorTable} (FR-2). */
    public BlockStateDescriptorTable blockStateDescriptors() {
        if (!blockStateDescriptorsHasMaterials
                && BlockStateDescriptorBaker.isClientModelSetReady()) {
            synchronized (this) {
                if (!blockStateDescriptorsHasMaterials
                        && BlockStateDescriptorBaker.isClientModelSetReady()) {
                    setBlockStateDescriptors(
                            BlockStateDescriptorBaker.bakeFromRegistry(
                                    blockMaterials,
                                    lastMacroMasks,
                                    activeStream1LodConfig,
                                    blockStateLookups,
                                    blockProfiles,
                                    custom3DModels));
                    blockStateDescriptorsHasMaterials = true;
                }
            }
        }
        return blockStateDescriptors;
    }

    public void setBlockStateDescriptors(BlockStateDescriptorTable descriptors) {
        this.blockStateDescriptors =
                descriptors != null ? descriptors : BlockStateDescriptorTable.EMPTY;
        this.blockStateDescriptorsHasMaterials = true;
    }

    public long reloadGeneration() {
        return reloadGeneration.get();
    }

    public void loadInitialFromClient() {
        boolean ready = BlockStateDescriptorBaker.isClientModelSetReady();
        setBlockStateDescriptors(
                BlockStateDescriptorBaker.bakeFromRegistry(
                        blockMaterials,
                        lastMacroMasks,
                        activeStream1LodConfig,
                        blockStateLookups,
                        blockProfiles,
                        custom3DModels));
        blockStateDescriptorsHasMaterials = ready;
    }

    /** Overload kept for headless reload callers. */
    public void reload(ResourceManager resourceManager) {
        reload(resourceManager, lastMacroMasks);
    }

    /**
     * Clears all cached resource-pack lookups and rebuilds descriptors using {@link
     * MacroMaskRegistry}.
     */
    public void reload(ResourceManager resourceManager, MacroMaskRegistry macroMasks) {
        this.lastMacroMasks = macroMasks;
        blockProfiles.clearCache();
        blockStateLookups.clearCache();
        custom3DModels.clearCache();
        dynamicTopologyCache.clear();
        blockMaterials.reset();
        this.activeStream1LodConfig =
                LodConfigLoader.loadStream1Config(resourceManager, activePolicyTable);

        boolean ready = BlockStateDescriptorBaker.isClientModelSetReady();
        setBlockStateDescriptors(
                BlockStateDescriptorBaker.bakeFromRegistry(
                        blockMaterials,
                        macroMasks,
                        activeStream1LodConfig,
                        blockStateLookups,
                        blockProfiles,
                        custom3DModels));
        blockStateDescriptorsHasMaterials = ready;
        reloadGeneration.incrementAndGet();
    }
}
