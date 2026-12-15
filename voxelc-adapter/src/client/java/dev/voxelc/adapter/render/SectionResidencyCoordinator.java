package dev.voxelc.adapter.render;

import dev.voxelc.adapter.lod.RadialHorizonQuadtreeStreamer;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.arena.GpuVisibilityFeedbackController;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PrimId;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.core.lod.LodParameterSolver;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.core.visibility.RenderDebugFilter;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.core.vulkan.compute.SectionSortOrder;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import java.util.Objects;
import java.util.function.IntConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Owns GPU section residency lifecycle, frustum-prioritized section upload draining, retention
 * eviction, visibility dispatch ordering, and {@code uSectionOrder} PCIe transfer scheduling
 * extracted from {@link GpuRenderSession}.
 */
public final class SectionResidencyCoordinator implements AutoCloseable {

    /**
     * Staging-slab watermark reserved for radial horizon ({@code LOD 1..4}) swaps. Strictly exceeds
     * {@link SectionUploadController#DEFAULT_STAGING_WATERMARK_RATIO} ({@code 0.75}) so peak
     * {@code LOD 0} fast-flight uploads never zero out horizon staging budget on the same frame.
     */
    static final double HORIZON_STAGING_WATERMARK_RATIO = 0.90;

    static final long MAX_HORIZON_STAGING_BUDGET_BYTES = 4L * 1024L * 1024L;

    /** Callback notifying {@code CowSectionStreamDriver} when a resident section is evicted from GPU arena. */
    @FunctionalInterface
    interface ArenaEvictionListener {
        void onArenaSectionEvicted(int sx, int sy, int sz, VmaRegionArena.EvictionReason reason);
    }

    private final SectionUploadController sectionUploadController;
    private final SectionSortOrder sectionSortOrder = new SectionSortOrder();
    private final VanillaVisibilityBridge vanillaVisibilityBridge;
    private final GpuVisibilityFeedbackController gpuVisibilityFeedback = new GpuVisibilityFeedbackController();
    private final RadialHorizonQuadtreeStreamer radialHorizonStreamer = new RadialHorizonQuadtreeStreamer();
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
    private long lastRetentionCheckFrame = Long.MIN_VALUE;
    private long lastVisibilityPollFrame = Long.MIN_VALUE;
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
        targetArena.setDetailedEvictionListener((sx, sy, sz, evictedLod, reason) -> {
            if (reason != VmaRegionArena.EvictionReason.SWAP_RETIRE) {
                radialHorizonStreamer.onExternalSectionEvicted(sx, sz);
            }
            ArenaEvictionListener listener = arenaEvictionListener;
            if (listener != null) {
                listener.onArenaSectionEvicted(sx, sy, sz, reason);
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

    SectionMetaLayout.SectionMeta sectionMetaAtSlot(int ownerSlot) {
        return arena != null ? arena.sectionMetaAtSlot(ownerSlot) : null;
    }

    void forEachActivePrimarySlot(IntConsumer consumer) {
        if (arena == null || closed) {
            return;
        }
        int[] primarySlots = arena.activePrimarySlotsArray();
        int count = arena.activePrimaryCount();
        for (int i = 0; i < count; i++) {
            consumer.accept(primarySlots[i]);
        }
    }

    RadialHorizonQuadtreeStreamer radialHorizonStreamer() {
        return radialHorizonStreamer;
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
        if (arena == null || closed || !arena.needsProactivePressureRelief()) {
            return 0;
        }
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        return arena.evictPressureVictimsByNode(
                frameIndex,
                512,
                nk -> frustumPlanes != null && SectionFrustumCuller.intersectsNode(
                        frustumPlanes, nk, camX, camY, camZ),
                (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)));
    }

    void drainDeferredFrees(long frameIndex) {
        if (arena != null && !closed) {
            arena.drainDeferredFrees(frameIndex);
        }
    }

    /** Polls the completed triple-buffered GPU Hi-Z visibility bitset without blocking the Render Thread. */
    int pollGpuVisibilityFeedback(long frameIndex, VmaVulkanRuntime runtime) {
        if (arena == null || runtime == null || closed || lastVisibilityPollFrame == frameIndex) {
            return 0;
        }
        lastVisibilityPollFrame = frameIndex;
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

    /** Executes one bounded 360-degree radial super-node quadtree streaming step with velocity prefetch. */
    void setRadialHorizonFrustum(float[] frustumPlanes, double camY) {
        radialHorizonStreamer.setCameraFrustum(frustumPlanes, camY);
    }

    int pumpRadialHorizon(
            VmaVulkanRuntime runtime,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            FocalZoomConeScheduler zoomScheduler,
            double velDirX,
            double velDirZ,
            double speedBlocksPerSec,
            int prefetchLookAheadChunks) {
        long defaultWatermark = runtime != null
                ? (long) (Math.max(0L, runtime.stagingSlabCapacityBytes()) * HORIZON_STAGING_WATERMARK_RATIO)
                : 0L;
        return pumpRadialHorizon(
                runtime, diskCache, clipmapRingRadiiBlocks, liveChunkPredicate,
                camX, camZ, liveRdChunks, maxHorizonRadiusChunks, maxActiveLod,
                frameIndex, maxSwapsPerFrame, zoomScheduler,
                velDirX, velDirZ, speedBlocksPerSec, prefetchLookAheadChunks,
                0L, defaultWatermark, 0, speedBlocksPerSec >= 16.0);
    }

    int pumpRadialHorizon(
            VmaVulkanRuntime runtime,
            VclodRegionDiskCache diskCache,
            float[] clipmapRingRadiiBlocks,
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveChunkPredicate,
            double camX,
            double camZ,
            int liveRdChunks,
            int maxHorizonRadiusChunks,
            int maxActiveLod,
            long frameIndex,
            int maxSwapsPerFrame,
            FocalZoomConeScheduler zoomScheduler,
            double velDirX,
            double velDirZ,
            double speedBlocksPerSec,
            int prefetchLookAheadChunks,
            long horizonTimeBudgetNanos,
            long horizonStagingWatermarkBytes,
            int maxAsyncLoadsPerFrame,
            boolean concentricBacklogActive) {
        if (arena == null || runtime == null || closed || diskCache == null) {
            return 0;
        }
        arena.drainDeferredFrees(frameIndex);
        long stagingBudget = horizonStagingWatermarkBytes > 0L
                ? computeHorizonStagingBudgetFromWatermark(
                        horizonStagingWatermarkBytes, runtime.stagingSlabUsedBytes())
                : computeHorizonStagingBudgetBytes(
                        runtime.stagingSlabCapacityBytes(), runtime.stagingSlabUsedBytes());
        int transitions = radialHorizonStreamer.pump(
                arena, diskCache, clipmapRingRadiiBlocks, liveChunkPredicate,
                camX, camZ, liveRdChunks, maxHorizonRadiusChunks, maxActiveLod,
                frameIndex, maxSwapsPerFrame, stagingBudget, zoomScheduler,
                velDirX, velDirZ, speedBlocksPerSec, prefetchLookAheadChunks,
                horizonTimeBudgetNanos, maxAsyncLoadsPerFrame, concentricBacklogActive);
        if (transitions > 0) {
            allocatedQuadSlots = arena.allocatedVoxelQuadSlots();
            sectionSortDirty = true;
        }
        return transitions;
    }

    static long computeHorizonStagingBudgetBytes(long stagingCapacityBytes, long stagingUsedBytes) {
        long stagingWatermark = (long) (Math.max(0L, stagingCapacityBytes) * HORIZON_STAGING_WATERMARK_RATIO);
        return computeHorizonStagingBudgetFromWatermark(stagingWatermark, stagingUsedBytes);
    }

    static long computeHorizonStagingBudgetFromWatermark(long horizonStagingWatermarkBytes, long stagingUsedBytes) {
        return Math.min(
                MAX_HORIZON_STAGING_BUDGET_BYTES,
                Math.max(0L, Math.max(0L, horizonStagingWatermarkBytes) - Math.max(0L, stagingUsedBytes)));
    }

    void onRadialLiveChunkUnloaded(int chunkX, int chunkZ) {
        radialHorizonStreamer.onLiveChunkUnloaded(chunkX, chunkZ);
    }

    void onTierAMaterialsPromoted() {
        radialHorizonStreamer.onTierAMaterialsPromoted();
    }

    boolean isRadialHorizonNearPending() {
        return radialHorizonStreamer.hasNearPendingWork();
    }

    int radialHorizonResidentTileCount() {
        return radialHorizonStreamer.activeResidentTileCount();
    }

    int radialHorizonPendingNearTileCount() {
        return radialHorizonStreamer.pendingNearTileCount();
    }

    int radialHorizonPendingNearOnlyCount() {
        return radialHorizonStreamer.pendingNearOnlyCount();
    }

    int radialHorizonOverdueLod1OnlyCount() {
        return radialHorizonStreamer.overdueLod1OnlyCount();
    }

    void onUnfreezeReconcile() {
        lastRetentionCheckFrame = Long.MIN_VALUE;
        lastRetentionCamSecX = Integer.MIN_VALUE;
        lastRetentionCamSecZ = Integer.MIN_VALUE;
        sectionSortDirty = true;
        vanillaVisibilityBridge.reset();
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx) {
        return drainAndUploadSections(runtime, coordinator, maxUploads, ctx, 0L, 0L);
    }

    boolean drainAndUploadSections(
            VmaVulkanRuntime runtime,
            TerrainCoordinator coordinator,
            int maxUploads,
            FrameContext ctx,
            long uploadTimeBudgetNanos,
            long lod0StagingWatermarkBytes) {
        if (arena == null || runtime == null || closed || (ctx != null && ctx.streamingFrozen())) {
            return false;
        }
        arena.drainDeferredFrees(ctx != null ? ctx.frameIndex() : 0L);
        boolean uploaded = sectionUploadController.drainAndUploadSections(
                arena, runtime, coordinator, maxUploads, ctx,
                uploadTimeBudgetNanos, lod0StagingWatermarkBytes);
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
        evictRetentionSectionsIfDue(frameIndex, config, liveRdChunks, frustumPlanes, camX, camY, camZ, false);
    }

    void evictRetentionSectionsIfDue(
            long frameIndex,
            ConfigTable config,
            int liveRdChunks,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            boolean streamingFrozen) {
        if (arena == null || closed || streamingFrozen || lastRetentionCheckFrame == frameIndex) {
            return;
        }
        lastRetentionCheckFrame = frameIndex;
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        boolean teleported = lastRetentionCamSecX == Integer.MIN_VALUE
                || Math.max(Math.abs(camSecX - lastRetentionCamSecX), Math.abs(camSecZ - lastRetentionCamSecZ)) >= 4;
        if (!teleported && (frameIndex % 30L) != 0L) {
            return;
        }
        lastRetentionCamSecX = camSecX;
        lastRetentionCamSecZ = camSecZ;
        // Keep macro LODs across 360-deg horizon [0 .. max(liveRd, effectiveHorizonDist) + 2].
        // Keep live LOD 0 capped at R_live + 2 so LodIntegrityAuditor never sees stale LOD 0 past RD+2;
        // DetailedEvictionListener backfills any evicted retention-sweep cell into LOD 1 immediately.
        int horizonDist = LodParameterSolver.effectiveHorizonDistanceChunks(config);
        int retentionDist = Math.max(liveRdChunks, horizonDist)
                + RadialHorizonQuadtreeStreamer.UNLOAD_MARGIN_CHUNKS + 1;
        int maxLod0Dist = liveRdChunks > 0
                ? LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(config, liveRdChunks) + 2
                : retentionDist;
        int evicted = arena.evictOutOfRetentionWithGraceByNode(
                retentionDist,
                retentionDist,
                retentionDist,
                maxLod0Dist,
                frameIndex,
                VmaRegionArena.HOT_SECTION_PROTECTION_FRAMES,
                nk -> frustumPlanes != null && SectionFrustumCuller.intersectsNode(
                        frustumPlanes, nk, camX, camY, camZ),
                (sx, sy, sz) -> Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)));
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
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec) {
        return prepareSectionDispatch(
                mc, config, frustumPlanes, camX, camY, camZ, frameIndex,
                renderFilter, angularVelocityDegPerSec, false);
    }

    int prepareSectionDispatch(
            Minecraft mc,
            ConfigTable config,
            float[] frustumPlanes,
            double camX,
            double camY,
            double camZ,
            long frameIndex,
            RenderDebugFilter renderFilter,
            float angularVelocityDegPerSec,
            boolean streamingFrozen) {
        if (arena == null || closed) {
            lastDispatchedSectionSlots = 0;
            pendingUploadHybridSlots = false;
            pendingUploadFallbackSort = false;
            return 0;
        }
        boolean bypassCaveCulling = streamingFrozen || shouldBypassCaveCulling(mc, camX, camY, camZ);
        int liveRd = (mc != null && mc.options != null) ? mc.options.getEffectiveRenderDistance() : 12;
        int bfsCap = Math.clamp(liveRd, 6, 8);
        int effectiveMaxFrustumDist = Math.max(
                liveRd, LodParameterSolver.effectiveHorizonDistanceChunks(config));
        if (streamingFrozen) {
            effectiveMaxFrustumDist = Math.max(effectiveMaxFrustumDist * 2 + 32, 256);
        }
        int dispatchedSections = vanillaVisibilityBridge.preparePrimaryCameraDispatch(
                arena, bfsCap, effectiveMaxFrustumDist, frustumPlanes, camX, camY, camZ,
                compactDispatchSlots, bypassCaveCulling, renderFilter, angularVelocityDegPerSec);
        boolean useHybridSlots = dispatchedSections >= 0;
        pendingUploadHybridSlots = useHybridSlots && (sectionSortDirty || !vanillaVisibilityBridge.wasLastDispatchClean());
        pendingUploadFallbackSort = !useHybridSlots;
        pendingPrevSortDirty = sectionSortDirty;
        if (useHybridSlots) {
            if (dispatchedSections > 256) {
                // HOT_SECTION_PROTECTION_FRAMES is 180 frames; 4-phase rolling stripe keeps every
                // visible slot refreshed within 4 frames at 1/4 the Stage-2 L3 cache-miss cost.
                arena.touchSectionSlotsStrided(compactDispatchSlots, dispatchedSections, frameIndex, 4, (int) (frameIndex & 3L));
            } else {
                arena.touchSectionSlots(compactDispatchSlots, dispatchedSections, frameIndex);
            }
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
        lastRetentionCamSecX = Integer.MIN_VALUE;
        lastRetentionCamSecZ = Integer.MIN_VALUE;
        lastRetentionCheckFrame = Long.MIN_VALUE;
        lastVisibilityPollFrame = Long.MIN_VALUE;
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
