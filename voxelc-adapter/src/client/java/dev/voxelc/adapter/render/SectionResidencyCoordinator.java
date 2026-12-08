package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Owns GPU section residency lifecycle, frustum-prioritized section upload draining, retention
 * eviction, visibility dispatch ordering, and {@code uSectionOrder} PCIe transfer scheduling
 * extracted from {@link GpuRenderSession}.
 */
public final class SectionResidencyCoordinator implements AutoCloseable {

    /** Callback notifying {@code CowSectionStreamDriver} when a resident section is evicted from GPU arena. */
    @FunctionalInterface
    interface ArenaEvictionListener {
        void onArenaSectionEvicted(int sx, int sy, int sz);
    }

    private final SectionUploadController sectionUploadController;
    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge;
    private int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private volatile ArenaEvictionListener arenaEvictionListener;

    private VmaRegionArena arena;
    private int allocatedQuadSlots;
    private boolean sectionSortDirty;
    private int lastDispatchedSectionSlots;
    private boolean pendingUploadHybridSlots;
    private boolean pendingUploadFallbackSort;
    private boolean pendingPrevSortDirty;
    private boolean closed;

    public SectionResidencyCoordinator(SectionCompileHooks sectionCompileHooks) {
        Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.sectionUploadController = new SectionUploadController(sectionCompileHooks);
        this.vanillaVisibilityBridge = new VanillaVisibilityBridge(sectionCompileHooks);
    }

    void setStreamingOutcomeListeners(
            SectionUploadController.SectionUploadOutcomeListener uploadListener,
            ArenaEvictionListener evictionListener) {
        sectionUploadController.setUploadOutcomeListener(uploadListener);
        this.arenaEvictionListener = evictionListener;
        if (arena != null) {
            attachArenaEvictionListener(arena);
        }
    }

    /** Allocates the backing {@link VmaRegionArena} with decoupled Arena V3 capacities. */
    void initializeArena(VmaVulkanRuntime runtime, VmaBufferFactory.ArenaCapacityConfig capacityConfig) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(capacityConfig, "capacityConfig");
        if (closed || arena != null) {
            return;
        }
        this.arena = new VmaRegionArena(runtime, capacityConfig);
        attachArenaEvictionListener(this.arena);
        int dispatchCap = Math.max(PrimId.MAX_RESIDENT_SECTIONS, capacityConfig.maxSectionSlots());
        if (compactDispatchSlots.length < dispatchCap) {
            compactDispatchSlots = new int[dispatchCap];
        }
    }

    /** Allocates the backing {@link VmaRegionArena} once the {@link VmaVulkanRuntime} is created. */
    void initializeArena(VmaVulkanRuntime runtime, int quadCapacitySlots, int maxResidentSections) {
        Objects.requireNonNull(runtime, "runtime");
        if (closed || arena != null) {
            return;
        }
        this.arena = new VmaRegionArena(runtime, quadCapacitySlots, maxResidentSections);
        attachArenaEvictionListener(this.arena);
        int dispatchCap = Math.max(PrimId.MAX_RESIDENT_SECTIONS, maxResidentSections);
        if (compactDispatchSlots.length < dispatchCap) {
            compactDispatchSlots = new int[dispatchCap];
        }
    }

    private void attachArenaEvictionListener(VmaRegionArena targetArena) {
        targetArena.setEvictionListener(key -> {
            ArenaEvictionListener listener = arenaEvictionListener;
            if (listener != null && key != null) {
                listener.onArenaSectionEvicted(key.sx(), key.sy(), key.sz());
            }
        });
    }

    boolean isReady() {
        return arena != null && !closed;
    }

    int findResidentSectionSlot(int sx, int sy, int sz) {
        return arena != null ? arena.findSectionSlot(sx, sy, sz) : -1;
    }

    VmaRegionArena.ResidentSection residentSectionAtSlot(int ownerSlot) {
        return arena != null ? arena.residentAtSlot(ownerSlot) : null;
    }

    boolean hasActiveStaticGeneralQuads() {
        return arena != null && arena.hasActiveStaticGeneralQuads();
    }

    int residentSections() {
        return arena != null ? arena.residentCount() : 0;
    }

    int allocatedQuadSlots() {
        return arena != null ? arena.allocatedVoxelQuadSlots() : allocatedQuadSlots;
    }

    int lastDispatchedSectionSlots() {
        return lastDispatchedSectionSlots;
    }

    void markSortDirty() {
        this.sectionSortDirty = true;
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        if (arena == null || runtime == null || closed) {
            return false;
        }
        boolean uploaded = sectionUploadController.drainAndUploadSections(
                arena, runtime, coordinator, maxUploads, ctx);
        if (uploaded) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return uploaded;
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ) {
        if (arena == null || closed || (frameIndex % 30L) != 0L) {
            return;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int evicted = arena.evictOutOfRetentionWithGrace(
                config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE),
                config.getInt(ConfigKey.OUT_OF_FRUSTUM_RETENTION_DISTANCE),
                0,
                frameIndex,
                60L,
                key -> SectionFrustumCuller.intersectsSection(
                        frustumPlanes, key.sx(), key.sy(), key.sz(), camX, camY, camZ),
                key -> SectionUploadController.chebyshevDistXz(key, camSecX, camSecZ));
        if (evicted > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    int prepareSectionDispatch(
            Minecraft mc,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            boolean maskFarLodRings) {
        if (arena == null || closed) {
            lastDispatchedSectionSlots = 0;
            pendingUploadHybridSlots = false;
            pendingUploadFallbackSort = false;
            return 0;
        }
        boolean cameraInsideSolid = isCameraInsideSolidBlock(mc, camX, camY, camZ);
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                arena, config.getInt(ConfigKey.MAX_FRUSTUM_DISTANCE), frustumPlanes, camX, camY, camZ,
                compactDispatchSlots, cameraInsideSolid, maskFarLodRings);
        boolean useHybridSlots = dispatchedSections >= 0;
        pendingUploadHybridSlots = useHybridSlots && (sectionSortDirty || !vanillaVisibilityBridge.wasLastDispatchClean());
        pendingUploadFallbackSort = !useHybridSlots;
        pendingPrevSortDirty = sectionSortDirty;
        if (useHybridSlots) {
            arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
        } else {
            dispatchedSections = arena.activeSectionSlotBound();
        }
        sectionSortDirty = false;
        lastDispatchedSectionSlots = dispatchedSections;
        return dispatchedSections;
    }

    void flushSectionOrderTransfers(
            VkCommandBuffer cmd,
            VmaVulkanRuntime runtime,
            double camX,
            double camY,
            double camZ,
            int dispatchedSections) {
        if (arena == null || runtime == null || closed) {
            return;
        }
        if (pendingUploadHybridSlots) {
            sectionSortOrder.uploadFilteredSlots(
                    runtime.activeSectionOrder().buffer(), compactDispatchSlots,
                    dispatchedSections, pciRecordingSink(cmd, runtime));
        } else if (pendingUploadFallbackSort) {
            sectionSortOrder.updateAndUpload(
                    runtime.activeSectionOrder().buffer(), camX, camY, camZ,
                    dispatchedSections, arena, pendingPrevSortDirty, pciRecordingSink(cmd, runtime));
        }
    }

    void evictChunkColumn(int chunkX, int chunkZ) {
        if (arena == null || closed) {
            return;
        }
        if (arena.evictChunkColumn(chunkX, chunkZ) > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
    }

    void resetWorld() {
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        allocatedQuadSlots = 0;
        lastDispatchedSectionSlots = 0;
        sectionUploadController.resetFirstUploadLog();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    private static SectionSortOrder.ChunkUploadSink pciRecordingSink(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime) {
        return (dstBuf, dstOff, data) -> {
            VmaVulkanRuntime.GpuBuffer target = dstOff == 0L
                    ? runtime.advanceSectionOrderSlot()
                    : runtime.activeSectionOrder();
            runtime.writeBufferOrUpdate(cmd, target, dstOff, data);
        };
    }

    private static boolean isCameraInsideSolidBlock(Minecraft mc, double camX, double camY, double camZ) {
        if (mc == null || mc.level == null) {
            return false;
        }
        return mc.level.getBlockState(BlockPos.containing(camX, camY, camZ)).isSolidRender();
    }
}
