package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.BackgroundSectionPacker;
import dev.voxelc.adapter.world.RadialHorizonQuadtreeStreamer;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.adapter.world.VclodHorizonStreamer;
import dev.voxelc.adapter.world.VclodRegionDiskCache;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.GpuVisibilityFeedbackController;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.layout.SectionMetaLayout;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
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
    private final GpuVisibilityFeedbackController gpuVisibilityFeedback = new GpuVisibilityFeedbackController();
    private final RadialHorizonQuadtreeStreamer radialHorizonStreamer = new RadialHorizonQuadtreeStreamer();
    private final List<FocalZoomConeScheduler.CoarseTileEnvelope> zoomEnvelopeScratch = new ArrayList<>(64);
    private int[] compactDispatchSlots = new int[PrimId.MAX_RESIDENT_SECTIONS];
    private volatile ArenaEvictionListener arenaEvictionListener;

    private VmaRegionArena arena;
    private int allocatedQuadSlots;
    private boolean sectionSortDirty;
    private int lastDispatchedSectionSlots;
    private boolean pendingUploadHybridSlots;
    private boolean pendingUploadFallbackSort;
    private boolean pendingPrevSortDirty;
    private int lastRetentionCamSecX = Integer.MIN_VALUE;
    private int lastRetentionCamSecZ = Integer.MIN_VALUE;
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

    void setLiveChunkLoadedChecker(SectionUploadController.LiveChunkLoadedChecker checker) {
        sectionUploadController.setLiveChunkLoadedChecker(checker);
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

    dev.voxelc.core.layout.SectionMetaLayout.SectionMeta sectionMetaAtSlot(int ownerSlot) {
        return arena != null ? arena.sectionMetaAtSlot(ownerSlot) : null;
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

    int maxResidentSections() {
        return arena != null ? arena.maxResidentSections() : PrimId.MAX_RESIDENT_SECTIONS;
    }

    boolean isArenaAdmissionPaused() {
        return arena != null && !closed && arena.isAdmissionPaused();
    }

    boolean isHorizonArenaAdmissionPaused() {
        return arena != null && !closed && arena.isHorizonAdmissionPaused();
    }

    double maxArenaPoolUtilization() {
        return arena != null && !closed ? arena.maxPoolUtilization() : 0.0;
    }

    double maxHorizonArenaPoolUtilization() {
        return arena != null && !closed ? arena.maxHorizonPoolUtilization() : 0.0;
    }

    long nonPausedAllocationFailureCount() {
        return arena != null && !closed ? arena.nonPausedAllocationFailureCount() : 0L;
    }

    long pausedAdmissionRejectCount() {
        return arena != null && !closed ? arena.pausedAdmissionRejectCount() : 0L;
    }

    long lod0PressureEvictionCount() {
        return arena != null && !closed ? arena.lod0PressureEvictionCount() : 0L;
    }

    String arenaPoolSummary() {
        return arena != null && !closed ? arena.poolUtilizationSummary() : "uninitialized";
    }

    int voxelPoolUtilizationPct() {
        return arena != null && !closed ? arena.voxelPoolUtilizationPct() : 0;
    }

    int generalPoolUtilizationPct() {
        return arena != null && !closed ? arena.generalPoolUtilizationPct() : 0;
    }

    int lightGridPoolUtilizationPct() {
        return arena != null && !closed ? arena.lightGridPoolUtilizationPct() : 0;
    }

    void collectStream1Audit(double camX, double camY, double camZ, int[] outNear16, int[] outFar16) {
        if (arena != null && !closed) {
            arena.collectStream1Audit(camX, camY, camZ, outNear16, outFar16);
        }
    }

    long failedUploadCount() {
        return sectionUploadController.failedUploadCount();
    }

    int evictPressureIfPaused(
            long frameIndex, float[] frustumPlanes, double camX, double camY, double camZ) {
        if (arena == null || closed || !arena.isAdmissionPaused()) {
            return 0;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        return arena.evictPressureVictims(
                frameIndex,
                512,
                (sx, sy, sz) -> frustumPlanes != null && SectionFrustumCuller.intersectsSection(
                        frustumPlanes, sx, sy, sz, camX, camY, camZ),
                (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)));
    }

    void drainDeferredFrees(long frameIndex) {
        if (arena != null && !closed) {
            arena.drainDeferredFrees(frameIndex);
        }
    }

    /** Polls the completed triple-buffered GPU Hi-Z visibility bitset without blocking the Render Thread. */
    int pollGpuVisibilityFeedback(long frameIndex, VmaVulkanRuntime runtime) {
        if (arena == null || runtime == null || closed) {
            return 0;
        }
        return gpuVisibilityFeedback.pollCompletedReadback(frameIndex, runtime::mapSectionVisibleReadback, arena);
    }

    /** Records frame submission metadata for async GPU visibility-feedback warmup/fast-turn guards. */
    void recordGpuVisibilitySubmission(
            long frameIndex, int hiZMode, double angularVelocityDegPerSec, boolean activeRenderFrame) {
        if (!closed) {
            gpuVisibilityFeedback.recordFrameSubmission(
                    frameIndex, hiZMode, angularVelocityDegPerSec, activeRenderFrame);
        }
    }

    /**
     * Executes front-to-back Band-2 Spyglass focal zoom cone planning ({@link FocalZoomConeScheduler#planRefinements})
     * and atomic parent-to-children swaps ({@link FocalZoomConeScheduler#commitRefinementSwap}) strictly
     * when Spyglass zoom is active and replacement children are ready in RAM/v5 cache.
     */
    int pumpFocalZoomRefinements(
            FocalZoomConeScheduler zoomScheduler,
            VclodRegionDiskCache diskCache,
            long frameIndex,
            int maxStage1,
            int maxStage2) {
        if (arena == null || closed || zoomScheduler == null || diskCache == null || !zoomScheduler.isZoomActive()) {
            return 0;
        }
        zoomEnvelopeScratch.clear();
        int primaryCount = arena.activePrimaryCount();
        int[] activeSlots = arena.activePrimarySlotsArray();
        for (int i = 0; i < primaryCount; i++) {
            int slot = activeSlots[i];
            SectionMetaLayout.SectionMeta meta = arena.sectionMetaAtSlot(slot);
            if (meta == null) {
                continue;
            }
            int lod = SectionMetaLayout.unpackLod(meta.lodAndFlags());
            int shift = SectionMetaLayout.unpackNodeShift(meta.lodAndFlags());
            if (lod < 2 || shift < 1) {
                continue;
            }
            long nodeKey = PackedNodeKey.fromSection(shift, meta.sectionX(), meta.sectionY(), meta.sectionZ());
            int minY = meta.sectionY() << 4;
            int maxY = minY + (16 << shift) - 1;
            zoomEnvelopeScratch.add(new FocalZoomConeScheduler.CoarseTileEnvelope(nodeKey, lod, minY, maxY));
        }
        if (zoomEnvelopeScratch.isEmpty()) {
            return 0;
        }
        List<FocalZoomConeScheduler.ZoomRefinementPlan> plans = zoomScheduler.planRefinements(
                zoomEnvelopeScratch,
                (pk, desiredLod) -> diskCache.finestAvailablePyramidLod(
                        pk, desiredLod, Math.max(desiredLod, PackedNodeKey.nodeShift(pk))),
                maxStage1, maxStage2);
        int committedSwaps = 0;
        for (FocalZoomConeScheduler.ZoomRefinementPlan plan : plans) {
            long[] childKeys = plan.childNodeKeys();
            List<SectionUploadPayload> readyChildren = new ArrayList<>(childKeys.length);
            boolean allChildrenAvailable = true;
            for (long ck : childKeys) {
                int cx = PackedNodeKey.originSectionX(ck);
                int cy = PackedNodeKey.originSectionY(ck);
                int cz = PackedNodeKey.originSectionZ(ck);
                BackgroundSectionPacker.PackedSectionPayload packed = null;
                if (plan.targetLod() >= 2) {
                    int px = VclodV5Codec.pageCoordFromChunk(cx);
                    int pz = VclodV5Codec.pageCoordFromChunk(cz);
                    if (!diskCache.isSuperNodePageLoaded(plan.targetLod(), px, pz)) {
                        diskCache.requestAsyncSuperNodePageLoad(plan.targetLod(), px, pz);
                        allChildrenAvailable = false;
                        break;
                    }
                    List<VclodV5Codec.PageNodeEntry> pageEntries =
                            diskCache.getSuperNodePageEntries(plan.targetLod(), px, pz);
                    if (pageEntries != null) {
                        for (VclodV5Codec.PageNodeEntry pe : pageEntries) {
                            if (pe.nodeKey() == ck) {
                                packed = BackgroundSectionPacker.packSuperNodeEntry(pe, diskCache.materialUvLookup());
                                break;
                            }
                        }
                    }
                } else {
                    VclodCodec.RegionEntry ramEntry = diskCache.findSectionInRam(
                            VclodCodec.packV4SectionKey(cx, cy, cz), (byte) plan.targetLod());
                    if (ramEntry == null) {
                        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
                        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
                        if (diskCache.hasRegionData(rx, rz) && !diskCache.isRegionLoadedInRam(rx, rz)) {
                            diskCache.requestAsyncLod1RegionLoad(rx, rz);
                        }
                        allChildrenAvailable = false;
                        break;
                    }
                    packed = BackgroundSectionPacker.packVclodEntry(ramEntry, diskCache.materialUvLookup());
                }
                if (packed == null || (packed.voxelQuadCount() <= 0 && packed.generalQuadCount() <= 0)) {
                    continue;
                }
                ByteBuffer vqBuf = ByteBuffer.wrap(packed.voxelQuads()).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer gqBuf = ByteBuffer.wrap(packed.generalQuads()).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer bpBuf = packed.biomePaletteBytes() > 0
                        ? ByteBuffer.wrap(packed.biomePalette(), 0, packed.biomePaletteBytes()).order(ByteOrder.LITTLE_ENDIAN)
                        : null;
                readyChildren.add(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(cx, cy, cz),
                                frameIndex, _ -> true, _ -> 0)
                        .nodeShift(PackedNodeKey.nodeShift(ck))
                        .lodLevel(plan.targetLod())
                        .voxelQuads(vqBuf, packed.voxelQuadCount())
                        .generalQuads(gqBuf, packed.generalQuadCount())
                        .biomePalette(bpBuf)
                        .hasTranslucent(packed.hasTranslucent())
                        .visibilityMask(packed.visibilityMask())
                        .stream1Bounds(packed.stream1Bounds())
                        .stream0Hints(packed.stream0Hints())
                        .build());
            }
            if (allChildrenAvailable && !readyChildren.isEmpty()) {
                VmaRegionArena.SwapResult res = zoomScheduler.commitRefinementSwap(
                        arena, plan, readyChildren.toArray(SectionUploadPayload[]::new), frameIndex);
                if (res.status() == VmaRegionArena.SwapStatus.COMMITTED) {
                    committedSwaps++;
                    allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
                    sectionSortDirty = true;
                }
            }
        }
        return committedSwaps;
    }

    /** Executes one bounded 360-degree radial super-node quadtree streaming step. */
    int pumpRadialHorizon(
            VmaVulkanRuntime runtime,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            VclodHorizonStreamer.LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            FocalZoomConeScheduler zoomScheduler) {
        if (arena == null || runtime == null || closed || diskCache == null) {
            return 0;
        }
        arena.drainDeferredFrees(frameIndex);
        long stagingWatermark = (long) (runtime.stagingSlabCapacityBytes() * 0.65);
        long stagingBudget = Math.min(4L * 1024L * 1024L,
                Math.max(0L, stagingWatermark - runtime.stagingSlabUsedBytes()));
        int transitions = radialHorizonStreamer.pump(
                arena, diskCache, clipmapRingRadiiBlocks, liveChunkPredicate,
                camX, camZ, liveRdChunks, maxHorizonRadiusChunks, maxActiveLod,
                frameIndex, maxSwapsPerFrame, stagingBudget, zoomScheduler);
        if (transitions > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return transitions;
    }

    void onRadialLiveChunkUnloaded(int chunkX, int chunkZ) {
        radialHorizonStreamer.onLiveChunkUnloaded(chunkX, chunkZ);
    }

    void onTierAMaterialsPromoted() {
        radialHorizonStreamer.onTierAMaterialsPromoted();
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        if (arena == null || runtime == null || closed) {
            return false;
        }
        arena.drainDeferredFrees(ctx != null ? ctx.frameIndex() : 0L);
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
        evictRetentionSectionsIfDue(frameIndex, config, 0, frustumPlanes, camX, camY, camZ);
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            int liveRdChunks,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ) {
        if (arena == null || closed) {
            return;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        boolean teleported = lastRetentionCamSecX == Integer.MIN_VALUE
                || Math.max(Math.abs(camSecX - lastRetentionCamSecX), Math.abs(camSecZ - lastRetentionCamSecZ)) >= 4;
        if (!teleported && (frameIndex % 30L) != 0L) {
            return;
        }
        lastRetentionCamSecX = camSecX;
        lastRetentionCamSecZ = camSecZ;
        // Keep macro LODs across 360-deg horizon [0 .. max(liveRd, effectiveHorizonDist) + 2], while
        // reclaiming stale out-of-frustum / idle LOD 0 islands once past liveRdChunks + 2.
        int horizonDist = dev.voxelc.core.lod.LodParameterSolver.effectiveHorizonDistanceChunks(config);
        int retentionDist = Math.max(liveRdChunks, horizonDist)
                + RadialHorizonQuadtreeStreamer.UNLOAD_MARGIN_CHUNKS + 1;
        int maxLod0Dist = liveRdChunks > 0
                ? dev.voxelc.core.lod.LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(config, liveRdChunks) + 2
                : retentionDist;
        int evicted = arena.evictOutOfRetentionWithGrace(
                retentionDist,
                retentionDist,
                retentionDist,
                maxLod0Dist,
                frameIndex,
                VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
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
            boolean maskFarLodRings,
            float angularVelocityDegPerSec) {
        if (arena == null || closed) {
            lastDispatchedSectionSlots = 0;
            pendingUploadHybridSlots = false;
            pendingUploadFallbackSort = false;
            return 0;
        }
        boolean bypassCaveCulling = shouldBypassCaveCulling(mc, camX, camY, camZ);
        int liveRd = (mc != null && mc.options != null) ? mc.options.getEffectiveRenderDistance() : 12;
        int bfsCap = Math.clamp(liveRd, 6, 8);
        int effectiveMaxFrustumDist = Math.max(
                liveRd, dev.voxelc.core.lod.LodParameterSolver.effectiveHorizonDistanceChunks(config));
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                arena, bfsCap, effectiveMaxFrustumDist, frustumPlanes, camX, camY, camZ,
                compactDispatchSlots, bypassCaveCulling, maskFarLodRings, angularVelocityDegPerSec);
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

    /** Returns {@code true} if {@link #flushSectionOrderTransfers} will write a fresh {@code SECTION_ORDER} buffer this frame. */
    boolean willUploadSectionOrder(double camX, double camY, double camZ, int dispatchedSections) {
        if (arena == null || closed || dispatchedSections <= 0) {
            return false;
        }
        if (pendingUploadHybridSlots) {
            return true;
        }
        return pendingUploadFallbackSort
                && sectionSortOrder.needsResort(camX, camY, camZ, dispatchedSections, pendingPrevSortDirty);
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
        radialHorizonStreamer.onWorldReset();
        if (arena != null && !closed) {
            arena.reset();
            sectionSortDirty = true;
        }
        vanillaVisibilityBridge.reset();
        sectionSortOrder.reset();
        gpuVisibilityFeedback.reset();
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
        gpuVisibilityFeedback.reset();
        if (arena != null) {
            arena.close();
            arena = null;
        }
    }

    private static SectionSortOrder.ChunkUploadSink pciRecordingSink(
            VkCommandBuffer cmd, VmaVulkanRuntime runtime) {
        return (dstBuf, dstOff, data) -> runtime.writeBufferOrUpdate(cmd, runtime.activeSectionOrder(), dstOff, data);
    }

    private static boolean shouldBypassCaveCulling(Minecraft mc, double camX, double camY, double camZ) {
        if (mc == null || mc.level == null) {
            return false;
        }
        if (!mc.smartCull || (mc.player != null && mc.player.isSpectator())) {
            return true;
        }
        return mc.level.getBlockState(BlockPos.containing(camX, camY, camZ)).isSolidRender();
    }
}
