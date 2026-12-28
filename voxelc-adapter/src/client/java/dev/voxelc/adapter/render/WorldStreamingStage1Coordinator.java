package dev.voxelc.adapter.render;

import dev.voxelc.adapter.backend.RenderpearlCameraExtractor;
import dev.voxelc.adapter.control.VoxelCControlController;
import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.adapter.world.CowSectionStreamDriver;
import dev.voxelc.adapter.world.LiveColumnArchivePolicy;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.adapter.world.SectionCompileHooks;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.streaming.StreamingFreezeState;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.HorizonBeaconStream2Emitter;
import dev.voxelc.lod.LodParameterSolver;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.CutSetSolverPacingState;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns Stage 1 world streaming, retention-gated {@code L0_LIVE -> L1} atomic handoff, {@code
 * l0CpuEmptyMask} reconciliation, arena pressure recovery, Carbon config sync ({@code
 * LOD_FINE_1M_DISK_CAP_MIB} &amp; {@code CLIPMAP_LOD_SCALE}), and horizon beacon emission extracted
 * from {@link ClientFramePipeline}.
 */
public final class WorldStreamingStage1Coordinator {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    static final double HORIZON_NEAR_SEAM_LIMIT = 0.82;

    /**
     * Shared Stage-1 Render-Thread wall-clock envelope ({@code 0.48 ms}) on warm steady/moving
     * frames.
     */
    static final long STAGE1_RT_BUDGET_NANOS = 480_000L;

    /**
     * Expanded Stage-1 envelope ({@code 1.75 ms}) during fast flight ({@code >= 38 m/s}) or extreme
     * cold dirty storms.
     */
    static final long STAGE1_COLD_BURST_RT_BUDGET_NANOS = 1_750_000L;

    static final long STAGE1_SNAP_BUDGET_CAP_NANOS = 220_000L;
    static final long STAGE1_COLD_BURST_SNAP_BUDGET_CAP_NANOS = 900_000L;
    static final long STAGE1_TELEPORT_SNAP_BUDGET_CAP_NANOS = 160_000L;
    static final long STAGE1_BOOTSTRAP_SNAP_BUDGET_CAP_NANOS = 450_000L;
    static final long STAGE1_UPLOAD_BUDGET_CAP_NANOS = 180_000L;
    static final long STAGE1_COLD_BURST_UPLOAD_BUDGET_CAP_NANOS = 450_000L;

    /**
     * Extreme cold-start dirty storm floor ensuring calm 30 m/s warm cruise stays strictly inside
     * 0.48 ms Stage-1 budget.
     */
    static final int COLD_BURST_IN_RANGE_DIRTY_THRESHOLD = 2_500;

    static final long STAGE1_INTERLEAVE_UPLOAD_BUDGET_CAP_NANOS = 120_000L;
    static final long STAGE1_TELEPORT_UPLOAD_BUDGET_CAP_NANOS = 220_000L;
    static final long STAGE1_BOOTSTRAP_UPLOAD_BUDGET_CAP_NANOS = 450_000L;
    static final int POST_TELEPORT_GRACE_FRAMES = 8;
    static final long STAGE1_SOLVER_BUDGET_MIN_NANOS = 50_000L;
    static final long STAGE1_SOLVER_BUDGET_MAX_NANOS = 180_000L;
    static final long STAGE1_COLD_BURST_SOLVER_BUDGET_MAX_NANOS = 450_000L;
    static final long STAGE1_TELEPORT_SOLVER_BUDGET_NANOS = 900_000L;
    private static final long STAGE1_RETENTION_DEFER_THRESHOLD_NANOS = 250_000L;
    private static final int MAX_CONSECUTIVE_RETENTION_DEFERS = 4;

    /** Hard per-frame cap on synchronous retention-eviction L1 archive captures inside Stage 1. */
    private static final int MAX_SYNC_RETENTION_EVICT_ARCHIVES_PER_FRAME = 1;

    private final VoxelCControlController controller;
    private final TerrainCoordinator terrainCoordinator;
    private final SectionCompileHooks sectionCompileHooks;
    private final DynamicFrameCaptureSession dynamicCaptureSession;
    private final ResourcePackAssetContext assetContext;
    private final GpuRenderSession gpuSession;
    private final VclodRegionDiskCache vclodDiskCache;
    private final LongSupplier nanoTimeSupplier;

    private final CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
    private final RetainedLod0HandoffTracker retainedLod0Tracker = new RetainedLod0HandoffTracker();
    private final RetainedLod0HandoffTracker.ArenaBridge liveArenaBridge;
    private final float[] clipmapRingRadiiScratch =
            new float[LodParameterSolver.CLIPMAP_CASCADE_COUNT];
    private final SpyglassZoomTracker spyglassZoomTracker = new SpyglassZoomTracker();
    private final ClipmapViewportDebouncer viewportDebouncer = new ClipmapViewportDebouncer();
    private final Stage1CruiseInterleavePolicy cruiseInterleavePolicy =
            new Stage1CruiseInterleavePolicy();
    private final BlockPos.MutableBlockPos roofProbePos = new BlockPos.MutableBlockPos();
    private final List<VclodV5Codec.PageBeacon> horizonBeaconsScratch = new ArrayList<>(64);
    private final float[] whiteBeamUvScratch = new float[] {0.5f, 0.5f, 0.5f, 0.5f};

    private int lastRoofProbeBx = Integer.MIN_VALUE;
    private int lastRoofProbeBy = Integer.MIN_VALUE;
    private int lastRoofProbeBz = Integer.MIN_VALUE;
    private boolean cachedUnderSolidRoof;
    private long lastUnfreezeReconcileFrame = Long.MIN_VALUE;
    private long lastObservedUploadFailCount;
    private int readmitCooldownFrames;
    private int uploadFailBackoffShift;
    private long lastObservedVclodDataGen = Long.MIN_VALUE;
    private boolean vclodReconcilePending;
    private long lastVclodReconcileFrame = Long.MIN_VALUE;
    private int lastSyncedFine1mCapMiB = -1;
    private int lastCameraChunkX = Integer.MIN_VALUE;
    private int lastCameraChunkZ = Integer.MIN_VALUE;
    private int lastEffectiveLiveRd = 12;
    private int consecutiveRetentionDefers;
    private int retentionEvictArchivesThisFrame;
    private long activeStage1StartNanos;
    private int postTeleportGraceFrames;
    private double deferredSnapshotDtSec;
    private long lastReconciledL0MaskVersion = Long.MIN_VALUE;
    private CutSetSolverPacingState.CruiseSolverPhase activeCruiseSolverPhase =
            CutSetSolverPacingState.CruiseSolverPhase.FULL;
    private boolean activeSolverExpandedCeiling;
    private double activeSolverHostSpeedMps = -1.0;

    WorldStreamingStage1Coordinator(
            VoxelCControlController controller,
            TerrainCoordinator terrainCoordinator,
            SectionCompileHooks sectionCompileHooks,
            DynamicFrameCaptureSession dynamicCaptureSession,
            ResourcePackAssetContext assetContext,
            GpuRenderSession gpuSession,
            VclodRegionDiskCache vclodDiskCache,
            LongSupplier nanoTimeSupplier) {
        this.controller = Objects.requireNonNull(controller, "controller");
        this.terrainCoordinator = Objects.requireNonNull(terrainCoordinator, "terrainCoordinator");
        this.sectionCompileHooks =
                Objects.requireNonNull(sectionCompileHooks, "sectionCompileHooks");
        this.dynamicCaptureSession =
                Objects.requireNonNull(dynamicCaptureSession, "dynamicCaptureSession");
        this.assetContext = Objects.requireNonNull(assetContext, "assetContext");
        this.gpuSession = Objects.requireNonNull(gpuSession, "gpuSession");
        this.vclodDiskCache = Objects.requireNonNull(vclodDiskCache, "vclodDiskCache");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.liveArenaBridge =
                new RetainedLod0HandoffTracker.ArenaBridge() {
                    @Override
                    public double maxArenaPoolUtilization() {
                        return gpuSession.maxArenaPoolUtilization();
                    }

                    @Override
                    public int evictRetainedLod0UnderPressure(
                            long frameIndex,
                            int liveRdDist,
                            int maxVictimSections,
                            float[] frustumPlanes,
                            double camX,
                            double camY,
                            double camZ) {
                        return gpuSession.evictRetainedLod0UnderPressure(
                                frameIndex,
                                liveRdDist,
                                maxVictimSections,
                                frustumPlanes,
                                camX,
                                camY,
                                camZ);
                    }

                    @Override
                    public void evictChunkColumn(int cx, int cz) {
                        gpuSession.evictChunkColumn(cx, cz);
                    }

                    @Override
                    public boolean evictLod0Section(int sx, int sy, int sz) {
                        return gpuSession.evictLod0Section(sx, sy, sz);
                    }

                    @Override
                    public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                            long frameIndex,
                            LodDesiredField.CameraFieldInput fieldInput,
                            ColumnEmptyMaskTable l0Mask,
                            boolean streamingFrozen) {
                        return stepHorizonResidency(
                                frameIndex, fieldInput, l0Mask, streamingFrozen, 0L);
                    }

                    @Override
                    public NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                            long frameIndex,
                            LodDesiredField.CameraFieldInput fieldInput,
                            ColumnEmptyMaskTable l0Mask,
                            boolean streamingFrozen,
                            long nonUrgentBudgetNanos) {
                        return gpuSession.stepHorizonResidency(
                                vclodDiskCache,
                                frameIndex,
                                fieldInput,
                                l0Mask,
                                streamingFrozen,
                                nonUrgentBudgetNanos,
                                activeSolverExpandedCeiling,
                                activeSolverHostSpeedMps,
                                activeCruiseSolverPhase);
                    }

                    @Override
                    public boolean isNodeActiveInArena(long tieredNodeKey) {
                        return gpuSession.isNodeActiveInArena(tieredNodeKey);
                    }
                };

        syncVclodConfig(controller.config());
        syncVclodMaterialPalette();
        wireStreamDriverCallbacks();
    }

    private void wireStreamDriverCallbacks() {
        this.streamDriver
                .scheduler()
                .setLodRingSelector((horizDist, dist3d, curLod) -> {
                    double d = this.cachedUnderSolidRoof ? Math.max(0.0, dist3d) : horizDist;
                    int maxLod = this.gpuSession.activeMaxLod();
                    int base =
                            LodParameterSolver.selectBaseLod(
                                    d, this.clipmapRingRadiiScratch, maxLod);
                    if (curLod >= 0 && curLod <= maxLod && base != curLod) {
                        double hyst = LodParameterSolver.HYSTERESIS_BLOCKS;
                        if (base > curLod && d <= this.clipmapRingRadiiScratch[curLod] + hyst) {
                            return curLod;
                        }
                        if (base < curLod
                                && curLod > 0
                                && d
                                        >= Math.max(
                                                0.0,
                                                this.clipmapRingRadiiScratch[curLod - 1] - hyst)) {
                            return curLod;
                        }
                    }
                    return this.gpuSession.lodPolicyTable().clampActiveLod(base);
                });
        this.streamDriver
                .scheduler()
                .setColumnLod1BackedPredicate((cx, cz) -> {
                    // Never abandon remaining/subsurface sections of a live column that already
                    // owns L0_LIVE
                    // geometry in VRAM (prevents mid-column proactive L1 archiving from carving L0
                    // holes at RD corners).
                    if (this.streamDriver.l0EmptyMaskTable().hasAnyOccupiedInColumn(cx, cz)) {
                        return false;
                    }
                    int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
                    int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
                    if (this.vclodDiskCache.hasLoadedColumnLod1Data(cx, cz)) {
                        return true;
                    }
                    if (!this.vclodDiskCache.isLod1RegionLoadedInRam(rx, rz)) {
                        this.vclodDiskCache.requestAsyncLod1RegionLoad(rx, rz);
                        return true;
                    }
                    return false;
                });
        this.streamDriver.setVclodDiskCache(this.vclodDiskCache);
        this.streamDriver.setResidentSectionPredicate(
                (sx, sy, sz) -> gpuSession.findResidentSectionSlot(sx, sy, sz) >= 0);
        this.terrainCoordinator.setSectionDropListener(this.streamDriver::onSectionDropped);
        this.gpuSession.setLiveChunkLoadedChecker((cx, cz) -> {
            Minecraft mc = safeMinecraft();
            return mc != null
                    && mc.level != null
                    && mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null;
        });
        this.gpuSession.setStreamingOutcomeListeners(
                this.streamDriver::onSectionUploadOutcome,
                new SectionResidencyCoordinator.ArenaEvictionListener() {
                    @Override
                    public void onArenaSectionEvicted(
                            int sx, int sy, int sz, VmaRegionArena.EvictionReason reason) {
                        WorldStreamingStage1Coordinator.this.onArenaSectionEvicted(
                                sx, sy, sz, reason);
                    }

                    @Override
                    public boolean isRetainedLod0Column(int cx, int cz) {
                        return retainedLod0Tracker.isRetained(cx, cz);
                    }

                    @Override
                    public boolean hasRetainedLod0Columns() {
                        return retainedLod0Tracker.retainedCount() > 0;
                    }
                });
    }

    CowSectionStreamDriver streamDriver() {
        return streamDriver;
    }

    RetainedLod0HandoffTracker retainedLod0Tracker() {
        return retainedLod0Tracker;
    }

    boolean isRetainedLod0Column(int cx, int cz) {
        return retainedLod0Tracker.isRetained(cx, cz);
    }

    boolean isRetainedLod0ActivelyMoving() {
        return retainedLod0Tracker.isActivelyMoving();
    }

    float liveRadiusBlocks() {
        return clipmapRingRadiiScratch[0];
    }

    int stabilizeClipmapViewportHeight(int rawViewportHeight, long nowNanos) {
        return viewportDebouncer.stabilize(rawViewportHeight, nowNanos);
    }

    void onConfigChanged(ConfigTable updated) {
        syncVclodConfig(updated);
    }

    private void syncVclodConfig(ConfigTable config) {
        if (config == null) {
            return;
        }
        int capMiB = config.getInt(ConfigKey.LOD_FINE_1M_DISK_CAP_MIB);
        if (capMiB != lastSyncedFine1mCapMiB) {
            lastSyncedFine1mCapMiB = capMiB;
            vclodDiskCache.setFine1mBudgetMiB(capMiB);
        }
    }

    void syncVclodMaterialPalette() {
        var mats = assetContext.blockMaterials();
        vclodDiskCache.setMaterialPaletteAdapter(
                mats.computeResourcePackHash() ^ VclodCodec.MACRO_GEOMETRY_ABI_SALT,
                mats::stableKeyForMaterialId,
                mats::resolveMaterialIdByStableKey);
        vclodDiskCache.setMaterialUvLookup((matId, outUv4) ->
                CowSectionStreamDriver.resolveMaterialAtlasUv(mats, matId, outUv4));
    }

    void onChunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        retainedLod0Tracker.removeRetainedColumn(chunkX, chunkZ);
        streamDriver.onChunkLoaded(level, chunkX, chunkZ);
    }

    void onChunkColumnEvicted(int chunkX, int chunkZ, PipelineTelemetryState telemetryState) {
        if (controller.streamingFreezeState().isFrozen()) {
            controller.streamingFreezeState().recordDeferredUnload(chunkX, chunkZ);
            return;
        }
        retainedLod0Tracker.removeRetainedColumn(chunkX, chunkZ);
        streamDriver.onChunkUnload(chunkX, chunkZ);
        gpuSession.evictChunkColumn(chunkX, chunkZ);
        sectionCompileHooks.onChunkColumnUnload(chunkX, chunkZ);
        telemetryState.setResidentSections(gpuSession.residentSections());
        LOGGER.debug("VoxelC chunk unloaded: ({}, {}).", chunkX, chunkZ);
    }

    private boolean isHorizonEnabled() {
        return controller.viewMode().isEnabled()
                && !FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
    }

    private int activeHorizonMaxLod() {
        return gpuSession
                .lodPolicyTable()
                .clampActiveLod(controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD));
    }

    private void onArenaSectionEvicted(
            int sx, int sy, int sz, VmaRegionArena.EvictionReason reason) {
        streamDriver.onArenaSectionEvicted(sx, sy, sz, reason);
        if (retentionEvictArchivesThisFrame >= MAX_SYNC_RETENTION_EVICT_ARCHIVES_PER_FRAME
                || (activeStage1StartNanos != 0L
                        && (nanoTimeSupplier.getAsLong() - activeStage1StartNanos)
                                >= STAGE1_RT_BUDGET_NANOS)
                || !LiveColumnArchivePolicy.shouldArchiveRetentionEvictedColumn(
                        isHorizonEnabled(),
                        activeHorizonMaxLod(),
                        reason,
                        vclodDiskCache.isColumnKnownBackedByLod1(sx, sz))) {
            return;
        }
        Minecraft mc = safeMinecraft();
        if (mc == null || mc.level == null) {
            return;
        }
        LevelChunk chunk = mc.level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (chunk != null
                && streamDriver.archiveColumnAtomicIfMissing(
                        mc.level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false)) {
            retentionEvictArchivesThisFrame++;
        }
    }

    void onLiveChunkPreTeleportArchive(ClientLevel level, LevelChunk chunk) {
        if (chunk == null
                || !LiveColumnArchivePolicy.shouldArchiveUnloadingColumn(
                        isHorizonEnabled(), activeHorizonMaxLod())
                || vclodDiskCache.isColumnKnownBackedByLod1(
                        chunk.getPos().x(), chunk.getPos().z())) {
            return;
        }
        streamDriver.archiveColumnAtomicIfMissing(
                level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);
    }

    /**
     * Retention-gated {@code L0_LIVE -> L1} unload handoff: captures ONLY pooled {@link
     * dev.voxelc.adapter.world.CowSectionSnapshot}s (0 retained {@link LevelChunk} refs), submits
     * column-atomic {@code L1} baking, unloads MC compile/streaming hooks, and retains the uploaded
     * {@code L0_LIVE} VRAM slot + {@code l0CpuEmptyMask} until Stage 1 swaps atomically to {@code
     * L1} (or VRAM pressure/OOH safety valve evicts it).
     */
    void onLiveChunkUnloading(
            ClientLevel level,
            LevelChunk chunk,
            ClientFramePipeline.HardColumnEvictor hardEvictor,
            PipelineTelemetryState telemetryState) {
        if (chunk == null) {
            return;
        }
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        LiveColumnArchivePolicy.UnloadDisposition disp =
                LiveColumnArchivePolicy.classifyUnloadingColumn(
                        controller.streamingFreezeState().isFrozen(),
                        isHorizonEnabled(),
                        activeHorizonMaxLod());
        if (disp.deferGpuUnload()) {
            if (disp.archiveColumn()) {
                streamDriver.archiveColumnAtomicIfMissing(
                        level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);
            }
            controller.streamingFreezeState().recordDeferredUnload(cx, cz);
            return;
        }
        if (disp.hardEvictNow()) {
            retainedLod0Tracker.removeRetainedColumn(cx, cz);
            hardEvictor.evict(cx, cz);
            telemetryState.setResidentSections(gpuSession.residentSections());
            return;
        }
        terrainCoordinator.onChunkUnload(cx, cz);
        sectionCompileHooks.onChunkColumnUnload(cx, cz);
        streamDriver.archiveColumnAtomicIfMissing(
                level, chunk, terrainCoordinator, assetContext, vclodDiskCache, false);

        boolean hasL0Mask = streamDriver.l0EmptyMaskTable().isColumnLiveLoaded(cx, cz);
        int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
        int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
        boolean hasLoadedLod1 = vclodDiskCache.hasLoadedColumnLod1Data(cx, cz);
        boolean l1ReadyOrPending =
                hasLoadedLod1
                        || streamDriver.isColumnArchiveInFlight(cx, cz)
                        || !vclodDiskCache.isLod1RegionLoadedInRam(rx, rz);
        boolean activelyMoving =
                streamDriver.scheduler().velocityPredictor().speedBlocksPerSec() >= 4.0
                        || retainedLod0Tracker.isActivelyMoving();
        int warmUnloadMargin =
                activelyMoving ? RetainedLod0HandoffTracker.MOVING_WARM_RETAIN_MARGIN_CHUNKS : 2;
        int maxUnloadRetainCheb =
                Math.max(2, lastEffectiveLiveRd)
                        + (hasLoadedLod1
                                ? warmUnloadMargin
                                : RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS);
        boolean withinRetainBound =
                lastCameraChunkX == Integer.MIN_VALUE
                        || Math.max(
                                        Math.abs(cx - lastCameraChunkX),
                                        Math.abs(cz - lastCameraChunkZ))
                                <= maxUnloadRetainCheb;
        boolean vramAllowsRetain =
                gpuSession.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER;
        if (gpuSession.isArenaReady()
                && hasL0Mask
                && l1ReadyOrPending
                && withinRetainBound
                && vramAllowsRetain) {
            // Keep L0_LIVE VRAM slot + l0CpuEmptyMask intact until Stage 1 atomic L0 -> L1 handoff!
            streamDriver.onChunkUnloadRetainingL0Mask(cx, cz);
            retainedLod0Tracker.retainUnloadedColumn(cx, cz);
        } else {
            retainedLod0Tracker.removeRetainedColumn(cx, cz);
            streamDriver.onChunkUnload(cx, cz);
            gpuSession.evictChunkColumn(cx, cz);
        }
        telemetryState.setResidentSections(gpuSession.residentSections());
    }

    void prefetchHorizonSkeletonAt(int chunkX, int chunkZ) {
        cruiseInterleavePolicy.recordInitialViewCenter(chunkX, chunkZ);
        int horizonChunks = LodParameterSolver.effectiveHorizonDistanceChunks(controller.config());
        vclodDiskCache.prefetchNearbyL4SkeletonPages(chunkX, chunkZ, horizonChunks);
    }

    void onWorldReset(boolean worldUnloaded) {
        retainedLod0Tracker.clear();
        spyglassZoomTracker.reset();
        streamDriver.onWorldReset();
        if (worldUnloaded) {
            lastObservedVclodDataGen = Long.MIN_VALUE;
            vclodReconcilePending = false;
            lastCameraChunkX = Integer.MIN_VALUE;
            lastCameraChunkZ = Integer.MIN_VALUE;
            consecutiveRetentionDefers = 0;
            postTeleportGraceFrames = 0;
            deferredSnapshotDtSec = 0.0;
            lastReconciledL0MaskVersion = Long.MIN_VALUE;
            activeCruiseSolverPhase = CutSetSolverPacingState.CruiseSolverPhase.FULL;
            cruiseInterleavePolicy.reset();
        } else {
            syncVclodMaterialPalette();
        }
    }

    boolean isHorizonNearPending() {
        if (vclodDiskCache.hasPendingAsyncLoads()) {
            return true;
        }
        boolean diffCompare =
                FrameContext.isDiffCompareActive(controller.viewMode(), controller.config());
        boolean admissionPaused = gpuSession.isArenaAdmissionPaused();
        boolean horizonAdmissionPaused = gpuSession.isHorizonAdmissionPaused();
        if (!diffCompare
                && !controller.streamingFreezeState().isFrozen()
                && !admissionPaused
                && streamDriver.hasUnlitColumnDrainBacklog()) {
            return true;
        }
        if (!diffCompare
                && !controller.streamingFreezeState().isFrozen()
                && !admissionPaused
                && !horizonAdmissionPaused
                && retainedLod0Tracker.retainedCount() > 0) {
            return true;
        }
        double horizonPoolUtil = gpuSession.maxHorizonArenaPoolUtilization();
        int dirtyCount = streamDriver.scheduler().inRangeDirtyCount();
        int pressureEvictedCount = streamDriver.scheduler().residency().pressureEvictedCount();
        return isHorizonNearPending(
                diffCompare,
                admissionPaused,
                horizonAdmissionPaused,
                horizonPoolUtil,
                dirtyCount,
                pressureEvictedCount,
                gpuSession.isHorizonSettling()
                        || terrainCoordinator.queuedCodecTaskCount() > 0
                        || streamDriver.inFlightArchiveCount() > 0);
    }

    static boolean isHorizonNearPending(
            boolean diffCompare,
            boolean admissionPaused,
            boolean horizonAdmissionPaused,
            double horizonPoolUtil,
            int dirtyCount,
            int pressureEvictedCount,
            boolean nearRingPending) {
        if (diffCompare
                || admissionPaused
                || horizonAdmissionPaused
                || dirtyCount > 512
                || pressureEvictedCount > 0
                || horizonPoolUtil >= HORIZON_NEAR_SEAM_LIMIT) {
            return false;
        }
        return nearRingPending;
    }

    static boolean isNearLiveColumnKey(long nodeKey, int camSecX, int camSecZ, int radiusChunks) {
        int sx = PackedNodeKey.originSectionX(nodeKey);
        int sz = PackedNodeKey.originSectionZ(nodeKey);
        return Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= radiusChunks;
    }

    static boolean allowGeneralPressureReadmission(double maxArenaUtil) {
        return maxArenaUtil < VmaRegionArena.PRESSURE_LOW_WATER;
    }

    static boolean allowNearPressureReadmission(double maxArenaUtil, int inRangeDirtyCount) {
        return allowGeneralPressureReadmission(maxArenaUtil)
                || (maxArenaUtil < VmaRegionArena.PRESSURE_HIGH_WATER && inRangeDirtyCount <= 128);
    }

    static int computeReadmitCooldownFrames(int backoffShift) {
        return Math.min(15, 4 << Math.clamp(backoffShift, 0, 3));
    }

    static int decayReadmitCooldown(int cooldownFrames, float omegaDegPerSec) {
        return omegaDegPerSec >= 30.0f ? 0 : Math.max(0, cooldownFrames - 1);
    }

    static boolean allowInFrustumLod0Readmit(
            int cooldownFrames, double maxArenaUtil, int inRangeDirtyCount) {
        if (cooldownFrames <= 0) {
            return allowNearPressureReadmission(maxArenaUtil, inRangeDirtyCount);
        }
        return maxArenaUtil < VmaRegionArena.PRESSURE_HIGH_WATER && inRangeDirtyCount <= 128;
    }

    static int outOfFrustumGuardRadius(int liveRdChunks) {
        return Math.min(Math.max(2, liveRdChunks), 12);
    }

    static boolean allowFarOutOfFrustumReadmit(double maxArenaUtil) {
        return maxArenaUtil < 0.65;
    }

    static long resolveStage1SnapshotBudgetNanos(
            boolean initialBootstrap, boolean inTeleportGrace, long remainingStage1Nanos) {
        return resolveStage1SnapshotBudgetNanos(
                initialBootstrap, inTeleportGrace, false, remainingStage1Nanos);
    }

    static long resolveStage1SnapshotBudgetNanos(
            boolean initialBootstrap,
            boolean inTeleportGrace,
            boolean coldFastBacklog,
            long remainingStage1Nanos) {
        if (initialBootstrap) {
            return STAGE1_BOOTSTRAP_SNAP_BUDGET_CAP_NANOS;
        }
        long cap =
                inTeleportGrace
                        ? STAGE1_TELEPORT_SNAP_BUDGET_CAP_NANOS
                        : (coldFastBacklog
                                ? STAGE1_COLD_BURST_SNAP_BUDGET_CAP_NANOS
                                : STAGE1_SNAP_BUDGET_CAP_NANOS);
        return Math.clamp(remainingStage1Nanos, STAGE1_SOLVER_BUDGET_MIN_NANOS, cap);
    }

    static long resolveStage1UploadBudgetNanos(
            boolean initialBootstrap, boolean inTeleportGrace, long remainingStage1Nanos) {
        return resolveStage1UploadBudgetNanos(
                initialBootstrap, inTeleportGrace, false, false, remainingStage1Nanos);
    }

    static long resolveStage1UploadBudgetNanos(
            boolean initialBootstrap,
            boolean inTeleportGrace,
            boolean steadyCruiseInterleave,
            long remainingStage1Nanos) {
        return resolveStage1UploadBudgetNanos(
                initialBootstrap,
                inTeleportGrace,
                steadyCruiseInterleave,
                false,
                remainingStage1Nanos);
    }

    static long resolveStage1UploadBudgetNanos(
            boolean initialBootstrap,
            boolean inTeleportGrace,
            boolean steadyCruiseInterleave,
            boolean coldFastBacklog,
            long remainingStage1Nanos) {
        if (initialBootstrap) {
            return STAGE1_BOOTSTRAP_UPLOAD_BUDGET_CAP_NANOS;
        }
        if (inTeleportGrace) {
            return STAGE1_TELEPORT_UPLOAD_BUDGET_CAP_NANOS;
        }
        long cap =
                steadyCruiseInterleave
                        ? STAGE1_INTERLEAVE_UPLOAD_BUDGET_CAP_NANOS
                        : (coldFastBacklog
                                ? STAGE1_COLD_BURST_UPLOAD_BUDGET_CAP_NANOS
                                : STAGE1_UPLOAD_BUDGET_CAP_NANOS);
        return Math.clamp(remainingStage1Nanos, STAGE1_SOLVER_BUDGET_MIN_NANOS, cap);
    }

    static long resolveStage1SolverBudgetNanos(
            boolean initialBootstrap, boolean inTeleportGrace, long remainingStage1Nanos) {
        return resolveStage1SolverBudgetNanos(
                initialBootstrap, inTeleportGrace, false, remainingStage1Nanos);
    }

    static long resolveStage1SolverBudgetNanos(
            boolean initialBootstrap,
            boolean inTeleportGrace,
            boolean coldFastBacklog,
            long remainingStage1Nanos) {
        if (initialBootstrap) {
            return 0L;
        }
        if (inTeleportGrace) {
            return STAGE1_TELEPORT_SOLVER_BUDGET_NANOS;
        }
        long cap =
                coldFastBacklog
                        ? STAGE1_COLD_BURST_SOLVER_BUDGET_MAX_NANOS
                        : STAGE1_SOLVER_BUDGET_MAX_NANOS;
        return Math.clamp(remainingStage1Nanos, STAGE1_SOLVER_BUDGET_MIN_NANOS, cap);
    }

    void updateCoordinatorCameraState(RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        if (camFrame != null) {
            int maxFrustum =
                    Math.max(
                            controller.config().getInt(ConfigKey.MAX_FRUSTUM_DISTANCE),
                            LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
            terrainCoordinator.updateCameraState(
                    Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosY()), 16),
                    Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16),
                    camFrame.forwardX(),
                    camFrame.forwardY(),
                    camFrame.forwardZ(),
                    maxFrustum + 2);
        }
    }

    void executeActiveStage1(
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            FrameContext frameContext,
            PipelineTelemetryState telemetryState,
            int viewportWidth,
            int viewportHeight,
            boolean diffCompare,
            boolean streamingFrozen,
            StreamingFreezeState freezeState,
            int uploadBudget) {
        long stage1StartNanos = nanoTimeSupplier.getAsLong();
        syncVclodConfig(controller.config());
        updateCoordinatorCameraState(camFrame);
        if (!streamingFrozen && freezeState.consumeReconcilePending()) {
            reconcileStreamingAfterUnfreeze(frameIndex, freezeState, telemetryState);
        }
        double lastMs = telemetryState.lastFrameIntervalMs();
        double dtSec = Double.isFinite(lastMs) && lastMs > 0.0 ? (lastMs * 0.001) : (1.0 / 60.0);
        float omegaDegPerSec = updateAngularVelocityDegPerSec(camFrame, dtSec);
        frameContext.setAngularVelocityDegPerSec(omegaDegPerSec);
        if (gpuSession.isArenaReady()) {
            gpuSession.drainDeferredArenaFrees(frameIndex);
        }
        if (gpuSession.isArenaReady() && !streamingFrozen) {
            handleArenaPressureRecovery(frameIndex, frameContext, camFrame, omegaDegPerSec);
        }
        Minecraft mc = safeMinecraft();
        if (mc != null && mc.level != null && camFrame != null) {
            pumpWorldStreamingStage1(
                    mc,
                    stage1StartNanos,
                    frameIndex,
                    frameContext,
                    telemetryState,
                    camFrame,
                    dtSec,
                    omegaDegPerSec,
                    viewportWidth,
                    viewportHeight,
                    diffCompare,
                    streamingFrozen,
                    freezeState,
                    uploadBudget);
        } else if (gpuSession.isArenaReady() && !streamingFrozen) {
            boolean uploaded =
                    gpuSession.drainAndUploadSections(
                            terrainCoordinator, uploadBudget, frameContext);
            frameContext.markSectionsUploaded(uploaded);
            frameContext.markSectionsDrained();
            telemetryState.updateResidencyCounts(
                    gpuSession.residentSections(), gpuSession.allocatedQuadSlots());
        }
    }

    private void pumpWorldStreamingStage1(
            Minecraft mc,
            long stage1StartNanos,
            long frameIndex,
            FrameContext frameContext,
            PipelineTelemetryState telemetryState,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            double dtSec,
            float omegaDegPerSec,
            int viewportWidth,
            int viewportHeight,
            boolean diffCompare,
            boolean streamingFrozen,
            StreamingFreezeState freezeState,
            int uploadBudget) {
        streamDriver
                .scheduler()
                .updateCameraViewState(
                        frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                        camFrame.forwardX(),
                        camFrame.forwardY(),
                        camFrame.forwardZ(),
                        omegaDegPerSec);
        int configuredFovDeg =
                (mc.options != null && mc.options.fov() != null) ? mc.options.fov().get() : 70;
        float ringAbsProjM11 = SpyglassZoomTracker.baselineRingAbsProjM11(configuredFovDeg);
        int liveRdChunks = mc.options != null ? mc.options.getEffectiveRenderDistance() : 12;
        long frameNowNanos = nanoTimeSupplier.getAsLong();
        int stableClipmapH =
                stabilizeClipmapViewportHeight(Math.max(1, viewportHeight), frameNowNanos);
        frameContext.setClipmapViewportHeight(stableClipmapH);
        frameContext.setClipmapRingAbsProjM11(ringAbsProjM11);
        updateRoofProbe(mc, frameIndex, camFrame);
        frameContext.setCameraUnderSolidRoof(cachedUnderSolidRoof);

        double ringCamX = streamingFrozen ? freezeState.originX() : camFrame.camPosX();
        double ringCamY = streamingFrozen ? freezeState.originY() : camFrame.camPosY();
        double ringCamZ = streamingFrozen ? freezeState.originZ() : camFrame.camPosZ();
        if (cruiseInterleavePolicy.shouldAnchorBootstrapAtInitialViewCenter(
                ringCamX, ringCamZ, streamingFrozen)) {
            ringCamX = cruiseInterleavePolicy.pendingInitialViewCenterBlockX();
            ringCamZ = cruiseInterleavePolicy.pendingInitialViewCenterBlockZ();
        }
        boolean scoping = mc.player != null && mc.player.isScoping();
        spyglassZoomTracker.update(
                scoping,
                ringAbsProjM11,
                camFrame.lodFocalGain(),
                Math.max(1, viewportWidth),
                Math.max(1, viewportHeight),
                omegaDegPerSec,
                frameNowNanos);
        vclodDiskCache.updateSpyglassReadGate(
                spyglassZoomTracker.zoomAllowed(), spyglassZoomTracker.panSuppressionActive());
        vclodDiskCache.onRenderFrameEpoch(frameIndex);
        vclodDiskCache.updateCameraBounds(
                Math.floorDiv((int) Math.floor(ringCamX), 16),
                Math.floorDiv((int) Math.floor(ringCamZ), 16),
                liveRdChunks);

        int horizonMaxDist =
                Math.max(
                        liveRdChunks,
                        LodParameterSolver.effectiveHorizonDistanceChunks(controller.config()));
        int maxActiveLod =
                Math.max(
                        1,
                        gpuSession
                                .lodPolicyTable()
                                .clampActiveLod(
                                        controller.config().getInt(ConfigKey.CLIPMAP_MAX_LOD)));
        float baselineFovDeg = Math.clamp((float) configuredFovDeg, 30.0f, 110.0f);
        float liveProjP11 = LodParameterSolver.absProjM11FromFocalGain(camFrame.lodFocalGain());
        float liveFovDeg =
                (float)
                        Math.clamp(
                                Math.toDegrees(2.0 * Math.atan(1.0 / Math.max(0.1, liveProjP11))),
                                5.0,
                                140.0);
        int minSecY = mc.level.getMinSectionY();
        int maxSecY = Math.max(minSecY, mc.level.getMaxSectionY() - 1);
        float errPx = Math.max(0.25f, controller.config().getFloat(ConfigKey.QUALITY_ERROR_PX));
        float clipmapLodScale = controller.config().getFloat(ConfigKey.CLIPMAP_LOD_SCALE);
        LodDesiredField.CameraFieldInput fieldInput =
                new LodDesiredField.CameraFieldInput(
                        ringCamX,
                        ringCamY,
                        ringCamZ,
                        camFrame.forwardX(),
                        camFrame.forwardY(),
                        camFrame.forwardZ(),
                        baselineFovDeg,
                        liveFovDeg,
                        stableClipmapH,
                        errPx,
                        Math.max(1, liveRdChunks),
                        Math.max(1, horizonMaxDist),
                        spyglassZoomTracker.zoomAllowed(),
                        spyglassZoomTracker.effectiveZoomGain(),
                        spyglassZoomTracker.zoomHalfAngleDeg(),
                        maxActiveLod,
                        minSecY,
                        maxSecY,
                        true,
                        clipmapLodScale);
        LodDesiredField.BaselineRingRadii solvedRadii =
                LodDesiredField.solveBaselineRingRadii(fieldInput);
        gpuSession.updateBaselineRingRadii(solvedRadii, maxActiveLod);
        gpuSession.copyBaselineRingRadiiBlocks(clipmapRingRadiiScratch);

        long currentVclodGen = vclodDiskCache.pyramidDataGeneration();
        if (currentVclodGen != lastObservedVclodDataGen) {
            lastObservedVclodDataGen = currentVclodGen;
            vclodReconcilePending = true;
        }
        int camCx = Math.floorDiv((int) Math.floor(ringCamX), 16);
        int camCz = Math.floorDiv((int) Math.floor(ringCamZ), 16);
        double maxArenaUtil =
                gpuSession.isArenaReady() ? gpuSession.maxArenaPoolUtilization() : 0.0;
        boolean isTeleport =
                lastCameraChunkX != Integer.MIN_VALUE
                        && Math.max(
                                        Math.abs(camCx - lastCameraChunkX),
                                        Math.abs(camCz - lastCameraChunkZ))
                                >= 4;
        if (isTeleport) {
            postTeleportGraceFrames = POST_TELEPORT_GRACE_FRAMES;
            deferredSnapshotDtSec = 0.0;
            cruiseInterleavePolicy.armWorldJoinL0Catchup(frameNowNanos);
        } else if (lastCameraChunkX == Integer.MIN_VALUE) {
            cruiseInterleavePolicy.armWorldJoinL0Catchup(frameNowNanos);
            vclodDiskCache.prefetchNearbyL4SkeletonPages(camCx, camCz, horizonMaxDist);
        }
        boolean inTeleportGrace = isTeleport || postTeleportGraceFrames > 0;
        if (!isTeleport && postTeleportGraceFrames > 0) {
            postTeleportGraceFrames--;
        }
        int l0ResidentCount = streamDriver.scheduler().residency().residentCount();
        int l0DirtyCount = streamDriver.scheduler().residency().dirtyCount();
        int unrenderedSurfaceCount = streamDriver.scheduler().unrenderedSurfaceDirtyCount();
        boolean initialBootstrap =
                lastCameraChunkX == Integer.MIN_VALUE
                        || !gpuSession.isArenaReady()
                        || (l0ResidentCount < 256
                                && (l0DirtyCount > 0 || streamDriver.hasUnlitColumnDrainBacklog()));
        boolean bypassEnvelope =
                inTeleportGrace
                        || initialBootstrap
                        || maxArenaUtil >= VmaRegionArena.PRESSURE_HIGH_WATER;

        boolean movedChunk =
                lastCameraChunkX == Integer.MIN_VALUE
                        || camCx != lastCameraChunkX
                        || camCz != lastCameraChunkZ;
        double horizSpeedMps =
                cruiseInterleavePolicy.updateHorizontalSpeed(ringCamX, ringCamZ, frameNowNanos);
        cruiseInterleavePolicy.updateFrameDtSec(dtSec);
        cruiseInterleavePolicy.updateVerticalMotion(ringCamY, frameNowNanos);
        cruiseInterleavePolicy.updateAngularMotion(omegaDegPerSec, frameNowNanos);
        int retainedCountBefore = retainedLod0Tracker.retainedCount();
        boolean admissionPaused = gpuSession.isArenaAdmissionPaused();
        boolean hasHighPrioDirty = streamDriver.scheduler().residency().hasHighPriorityDirty();
        int surfaceBurstFloor =
                Stage1CruiseInterleavePolicy.resolveColdSurfaceBurstThreshold(liveRdChunks);
        boolean hasInRangeSurfaceBurst =
                unrenderedSurfaceCount >= surfaceBurstFloor
                        && streamDriver
                                .scheduler()
                                .hasInRangeUnrenderedSurfaceAtLeast(surfaceBurstFloor);
        boolean stationaryL0Catchup =
                cruiseInterleavePolicy.updateWorldJoinL0Catchup(
                        frameNowNanos,
                        streamingFrozen,
                        horizSpeedMps,
                        maxArenaUtil,
                        l0ResidentCount,
                        unrenderedSurfaceCount > 0
                                ? Math.max(unrenderedSurfaceCount, l0DirtyCount)
                                : 0,
                        streamDriver.hasUnlitColumnDrainBacklog(),
                        hasInRangeSurfaceBurst);
        boolean heavyColdSurfaceStorm =
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        streamingFrozen,
                        cruiseInterleavePolicy.isVerticalMoveActive(),
                        maxArenaUtil,
                        unrenderedSurfaceCount,
                        surfaceBurstFloor,
                        hasInRangeSurfaceBurst);
        Stage1CruiseInterleavePolicy.Stage1Regime regime =
                cruiseInterleavePolicy.resolveRegime(
                        streamingFrozen,
                        initialBootstrap,
                        inTeleportGrace,
                        maxArenaUtil,
                        horizSpeedMps,
                        hasHighPrioDirty,
                        stationaryL0Catchup || heavyColdSurfaceStorm,
                        0);
        boolean stationaryDirtyDrain =
                cruiseInterleavePolicy.isSlowFrameStationaryDrain(
                        streamingFrozen, maxArenaUtil, horizSpeedMps, l0DirtyCount);
        int effectiveTerrainPending =
                (stationaryL0Catchup || heavyColdSurfaceStorm)
                        ? (Stage1CruiseInterleavePolicy.COLD_TERRAIN_PENDING_BYPASS_THRESHOLD
                                + unrenderedSurfaceCount)
                        : (stationaryDirtyDrain ? 1 : 0);
        Stage1CruiseInterleavePolicy.PhasePlan phasePlan =
                cruiseInterleavePolicy.selectPhase(
                        frameIndex,
                        streamingFrozen,
                        initialBootstrap,
                        inTeleportGrace,
                        maxArenaUtil,
                        horizSpeedMps,
                        hasHighPrioDirty,
                        movedChunk,
                        retainedCountBefore,
                        effectiveTerrainPending,
                        0);
        boolean coldFastBacklog = regime == Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST;
        boolean heavyStationary =
                stationaryDirtyDrain
                        && (cruiseInterleavePolicy.isSlowFramePacing()
                                || l0DirtyCount >= 256
                                || cruiseInterleavePolicy.isStationaryHeavyDrainLatched());
        boolean snapUploadBurst = coldFastBacklog || stationaryDirtyDrain;
        activeStage1StartNanos = stage1StartNanos;
        long stage1Deadline =
                stage1StartNanos
                        + Stage1CruiseInterleavePolicy.resolveStage1DeadlineOffsetNanos(
                                heavyStationary,
                                snapUploadBurst,
                                STAGE1_RT_BUDGET_NANOS,
                                STAGE1_COLD_BURST_RT_BUDGET_NANOS);

        if (phasePlan.runSnapshots()) {
            if (vclodReconcilePending
                    && !streamingFrozen
                    && (frameIndex - lastVclodReconcileFrame) >= 16L) {
                vclodReconcilePending = false;
                lastVclodReconcileFrame = frameIndex;
                streamDriver.scheduler().scheduleIncrementalLodReconcile();
            }
            double snapDtSec = dtSec + deferredSnapshotDtSec;
            deferredSnapshotDtSec = 0.0;
            if (!streamingFrozen && (!admissionPaused || hasHighPrioDirty || maxArenaUtil < 0.92)) {
                long snapBudgetOverride =
                        heavyStationary
                                ? STAGE1_COLD_BURST_SNAP_BUDGET_CAP_NANOS * 2L
                                : resolveStage1SnapshotBudgetNanos(
                                        initialBootstrap,
                                        inTeleportGrace,
                                        snapUploadBurst,
                                        stage1Deadline - nanoTimeSupplier.getAsLong());
                int maxSnaps =
                        CowSectionStreamDriver.DEFAULT_MAX_SNAPSHOTS_PER_FRAME
                                * (heavyStationary ? 2 : 1);
                streamDriver.pumpMainThreadSnapshots(
                        mc.level,
                        ringCamX,
                        ringCamY,
                        ringCamZ,
                        snapDtSec,
                        Math.max(4, liveRdChunks),
                        clipmapRingRadiiScratch,
                        terrainCoordinator,
                        gpuSession.registrySync().macroMaskRegistry(),
                        assetContext,
                        maxSnaps,
                        snapBudgetOverride,
                        initialBootstrap || inTeleportGrace || snapUploadBurst);
            }
        } else if (!streamingFrozen) {
            deferredSnapshotDtSec = Math.min(0.25, deferredSnapshotDtSec + dtSec);
        }
        boolean uploaded = false;
        if (gpuSession.isArenaReady() && !streamingFrozen) {
            gpuSession.pollGpuVisibilityFeedback(frameIndex);
            if (terrainCoordinator.pendingUploadCount() > 0) {
                long uploadBudgetNanos =
                        heavyStationary
                                ? STAGE1_COLD_BURST_UPLOAD_BUDGET_CAP_NANOS * 2L
                                : resolveStage1UploadBudgetNanos(
                                        initialBootstrap,
                                        inTeleportGrace,
                                        phasePlan.interleaved(),
                                        snapUploadBurst,
                                        stage1Deadline - nanoTimeSupplier.getAsLong());
                int effectiveUploadBudget =
                        Stage1CruiseInterleavePolicy.resolveEffectiveUploadBudget(
                                uploadBudget,
                                CowSectionStreamDriver.DEFAULT_MAX_SNAPSHOTS_PER_FRAME,
                                heavyStationary,
                                initialBootstrap
                                        || stationaryL0Catchup
                                        || heavyColdSurfaceStorm
                                        || stationaryDirtyDrain);
                uploaded =
                        gpuSession.drainAndUploadSections(
                                terrainCoordinator,
                                effectiveUploadBudget,
                                frameContext,
                                uploadBudgetNanos,
                                0L);
            }
        }
        float[] frustumPlanes =
                frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null;
        boolean horizonChanged = false;
        if (gpuSession.isArenaReady()) {
            int effectiveLiveRd =
                    liveRdChunks > 0
                            ? LodParameterSolver.solveEffectiveLiveLod0RadiusChunks(
                                    controller.config(), liveRdChunks)
                            : 12;
            lastCameraChunkX = camCx;
            lastCameraChunkZ = camCz;
            lastEffectiveLiveRd = effectiveLiveRd;
            // Execute L0 mask pruning & L0-only retention eviction BEFORE CutSetMaskSolver so any
            // evicted
            // L0_LIVE slot unhides its covering L1/SUPER parent atomically on the SAME Vulkan
            // frame.
            CutSetSolverPacingState.CruiseSolverPhase solverPhase =
                    phasePlan.runSolver()
                            ? cruiseInterleavePolicy.selectSolverPhase(
                                    phasePlan, movedChunk, retainedCountBefore)
                            : CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY;
            if (!streamingFrozen) {
                if (!phasePlan.runSolver()
                        || Stage1CruiseInterleavePolicy.shouldPruneL0MaskOnSolverFrame(
                                solverPhase, retainedCountBefore)) {
                    pruneL0MaskOutsideBounds(camCx, camCz, effectiveLiveRd, liveRdChunks);
                }
                if (frameIndex != lastUnfreezeReconcileFrame) {
                    long stage1Elapsed = nanoTimeSupplier.getAsLong() - stage1StartNanos;
                    if (phasePlan.runSolver()
                            && Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                                    solverPhase,
                                    bypassEnvelope,
                                    movedChunk,
                                    retainedCountBefore,
                                    retainedCountBefore,
                                    stage1Elapsed,
                                    STAGE1_RETENTION_DEFER_THRESHOLD_NANOS,
                                    consecutiveRetentionDefers,
                                    MAX_CONSECUTIVE_RETENTION_DEFERS)) {
                        consecutiveRetentionDefers++;
                    } else {
                        consecutiveRetentionDefers = 0;
                        retentionEvictArchivesThisFrame = 0;
                        gpuSession.evictRetentionSectionsIfDue(
                                frameIndex,
                                controller.config(),
                                liveRdChunks,
                                frustumPlanes,
                                ringCamX,
                                ringCamY,
                                ringCamZ);
                    }
                }
            }
            long currentL0MaskVersion = streamDriver.l0EmptyMaskTable().mutationVersion();
            boolean l0MaskMutatedSinceLastSolve =
                    currentL0MaskVersion != lastReconciledL0MaskVersion;
            if (phasePlan.runSolver()) {
                boolean bypassSolverBudget =
                        initialBootstrap || maxArenaUtil >= VmaRegionArena.PRESSURE_HIGH_WATER;
                long solverBudgetNanos =
                        bypassSolverBudget
                                ? 0L
                                : resolveStage1SolverBudgetNanos(
                                        initialBootstrap,
                                        inTeleportGrace,
                                        coldFastBacklog,
                                        stage1Deadline - nanoTimeSupplier.getAsLong());
                ClientLevel activeLevel = mc.level;
                double handoffSpeedMps =
                        Math.max(
                                horizSpeedMps,
                                streamDriver.scheduler().velocityPredictor().speedBlocksPerSec());
                int swapCap =
                        solverPhase == CutSetSolverPacingState.CruiseSolverPhase.FULL
                                ? RetainedLod0HandoffTracker.MAX_SWAP_CANDIDATES_PER_FRAME
                                : RetainedLod0HandoffTracker.CALM_CRUISE_SWAP_CANDIDATES_PER_FRAME;
                retainedLod0Tracker.setMaxSwapCandidatesPerFrame(swapCap);
                activeCruiseSolverPhase = solverPhase;
                activeSolverExpandedCeiling =
                        cruiseInterleavePolicy.shouldExpandSolverCeiling(
                                initialBootstrap, inTeleportGrace, horizSpeedMps);
                activeSolverHostSpeedMps = horizSpeedMps;
                NestedMonotoneResidencyController.StepResult step;
                try {
                    step =
                            retainedLod0Tracker.reconcileAndStepHorizon(
                                    frameIndex,
                                    fieldInput,
                                    effectiveLiveRd,
                                    horizonMaxDist,
                                    frustumPlanes,
                                    diffCompare,
                                    streamingFrozen,
                                    handoffSpeedMps,
                                    solverBudgetNanos,
                                    vclodDiskCache,
                                    streamDriver.l0EmptyMaskTable(),
                                    liveArenaBridge,
                                    (cx, cz) ->
                                            activeLevel
                                                            .getChunkSource()
                                                            .getChunk(
                                                                    cx, cz, ChunkStatus.FULL, false)
                                                    != null,
                                    streamDriver::isColumnArchiveInFlight);
                } finally {
                    retainedLod0Tracker.setMaxSwapCandidatesPerFrame(
                            RetainedLod0HandoffTracker.MAX_SWAP_CANDIDATES_PER_FRAME);
                    activeCruiseSolverPhase = CutSetSolverPacingState.CruiseSolverPhase.FULL;
                    activeSolverExpandedCeiling = false;
                    activeSolverHostSpeedMps = -1.0;
                }
                lastReconciledL0MaskVersion = streamDriver.l0EmptyMaskTable().mutationVersion();
                horizonChanged = step != null && !step.emittedDelta().isEmpty();
                cruiseInterleavePolicy.recordHorizonPendingWork(
                        step != null && step.hasPendingWork());
            } else if (uploaded || l0MaskMutatedSinceLastSolve) {
                // Calm SNAPSHOT_ONLY frame: reconcile atomic L0-mask hide/unhide + urgent RD-edge
                // backfill ONLY,
                // without running retained handoff swaps or Phase-3/4/6 sweeps on top of snapshot
                // capture.
                NestedMonotoneResidencyController.StepResult step =
                        gpuSession.stepHorizonResidency(
                                vclodDiskCache,
                                frameIndex,
                                fieldInput,
                                streamDriver.l0EmptyMaskTable(),
                                streamingFrozen,
                                120_000L,
                                false,
                                horizSpeedMps,
                                CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY);
                lastReconciledL0MaskVersion = streamDriver.l0EmptyMaskTable().mutationVersion();
                horizonChanged = step != null && !step.emittedDelta().isEmpty();
            }
            frameContext.markSectionsUploaded(uploaded || horizonChanged);
            frameContext.markSectionsDrained();
            telemetryState.updateResidencyCounts(
                    gpuSession.residentSections(), gpuSession.allocatedQuadSlots());
        }
    }

    private void pruneL0MaskOutsideBounds(
            int camCx, int camCz, int effectiveLiveRd, int liveRdChunks) {
        if (liveRdChunks > 0) {
            int maxMaskCheb =
                    Math.max(effectiveLiveRd, liveRdChunks)
                            + RetainedLod0HandoffTracker.MAX_RETAIN_MARGIN_CHUNKS;
            streamDriver.pruneL0EmptyMaskOutsideRadius(camCx, camCz, maxMaskCheb);
        }
    }

    private void updateRoofProbe(
            Minecraft mc,
            long frameIndex,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        int camBx = (int) Math.floor(camFrame.camPosX());
        int camBy = (int) Math.floor(camFrame.camPosY());
        int camBz = (int) Math.floor(camFrame.camPosZ());
        if ((frameIndex & 3L) == 0L
                || Math.abs(camBx - lastRoofProbeBx) >= 2
                || Math.abs(camBy - lastRoofProbeBy) >= 2
                || Math.abs(camBz - lastRoofProbeBz) >= 2) {
            lastRoofProbeBx = camBx;
            lastRoofProbeBy = camBy;
            lastRoofProbeBz = camBz;
            roofProbePos.set(camBx, camBy, camBz);
            boolean skyVisible = mc.level.canSeeSky(roofProbePos);
            int solidRoofTopY =
                    mc.level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, camBx, camBz);
            cachedUnderSolidRoof =
                    LodParameterSolver.isCameraUnderSolidRoof(skyVisible, camBy, solidRoofTopY)
                            || (!skyVisible && streamDriver.scheduler().isCameraSubterranean());
        }
    }

    private float updateAngularVelocityDegPerSec(
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame, double dtSec) {
        if (camFrame == null) {
            return 0.0f;
        }
        return cruiseInterleavePolicy.computeAngularVelocityDegPerSec(
                camFrame.forwardX(), camFrame.forwardY(), camFrame.forwardZ(), dtSec);
    }

    private void handleArenaPressureRecovery(
            long frameIndex,
            FrameContext frameContext,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            float omegaDegPerSec) {
        long curFailCount = gpuSession.nonPausedAllocationFailureCount();
        double curMaxUtil = gpuSession.maxArenaPoolUtilization();
        if (curFailCount > lastObservedUploadFailCount) {
            lastObservedUploadFailCount = curFailCount;
            int shift = Math.min(3, uploadFailBackoffShift++);
            readmitCooldownFrames = computeReadmitCooldownFrames(shift);
        } else {
            if (curMaxUtil < VmaRegionArena.PRESSURE_LOW_WATER
                    || streamDriver.scheduler().residency().pressureEvictedCount() == 0
                    || (frameIndex % 120L == 0L && readmitCooldownFrames == 0)) {
                uploadFailBackoffShift = 0;
            }
            readmitCooldownFrames = decayReadmitCooldown(readmitCooldownFrames, omegaDegPerSec);
        }
        if (gpuSession.isArenaAdmissionPaused() && camFrame != null) {
            gpuSession.evictPressureIfPaused(
                    frameIndex,
                    frameContext.hasFrustumPlanes() ? frameContext.frustumPlanes() : null,
                    camFrame.camPosX(),
                    camFrame.camPosY(),
                    camFrame.camPosZ());
            return;
        }
        if (gpuSession.isArenaAdmissionPaused()
                || streamDriver.scheduler().residency().pressureEvictedCount() <= 0
                || streamDriver.scheduler().inRangeDirtyCount() > 512) {
            return;
        }
        double maxUtil = gpuSession.maxArenaPoolUtilization();
        int inRangeDirty = streamDriver.scheduler().inRangeDirtyCount();
        int readmitted = 0;
        if (readmitCooldownFrames == 0
                && allowGeneralPressureReadmission(maxUtil)
                && frameContext.hasFrustumPlanes()
                && camFrame != null) {
            float[] planes = frameContext.frustumPlanes();
            double cx = camFrame.camPosX();
            double cy = camFrame.camPosY();
            double cz = camFrame.camPosZ();
            readmitted =
                    streamDriver
                            .scheduler()
                            .readmitPressureEvicted(
                                    key ->
                                            SectionFrustumCuller.intersectsSection(
                                                    planes,
                                                    PackedNodeKey.originSectionX(key),
                                                    PackedNodeKey.originSectionY(key),
                                                    PackedNodeKey.originSectionZ(key),
                                                    cx,
                                                    cy,
                                                    cz),
                                    64);
        }
        if (readmitted == 0
                && terrainCoordinator.queuedCount() <= 32
                && camFrame != null
                && allowInFrustumLod0Readmit(readmitCooldownFrames, maxUtil, inRangeDirty)
                && (readmitCooldownFrames > 0 || uploadFailBackoffShift < 2 || maxUtil < 0.78)) {
            readmitNearPressureEvicted(frameContext, camFrame, maxUtil);
        }
    }

    private void readmitNearPressureEvicted(
            FrameContext frameContext,
            RenderpearlCameraExtractor.CapturedCameraFrame camFrame,
            double maxUtil) {
        Minecraft mcRef = safeMinecraft();
        int liveRd =
                (mcRef != null && mcRef.options != null)
                        ? mcRef.options.getEffectiveRenderDistance()
                        : 12;
        boolean generalOk = readmitCooldownFrames == 0 && allowGeneralPressureReadmission(maxUtil);
        int nearBudget = generalOk ? 32 : (maxUtil < 0.82 ? 16 : 8);
        int camCx = Math.floorDiv((int) Math.floor(camFrame.camPosX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(camFrame.camPosZ()), 16);
        int nearReadmitted = 0;
        if (frameContext.hasFrustumPlanes()) {
            float[] planes = frameContext.frustumPlanes();
            double cx = camFrame.camPosX();
            double cy = camFrame.camPosY();
            double cz = camFrame.camPosZ();
            nearReadmitted =
                    streamDriver
                            .scheduler()
                            .readmitPressureEvicted(
                                    key ->
                                            PackedNodeKey.nodeShift(key) == 0
                                                    && isNearLiveColumnKey(
                                                            key, camCx, camCz, liveRd)
                                                    && SectionFrustumCuller.intersectsSection(
                                                            planes,
                                                            PackedNodeKey.originSectionX(key),
                                                            PackedNodeKey.originSectionY(key),
                                                            PackedNodeKey.originSectionZ(key),
                                                            cx,
                                                            cy,
                                                            cz),
                                    nearBudget);
        }
        if (nearReadmitted == 0 && generalOk) {
            int guardRd = outOfFrustumGuardRadius(liveRd);
            nearReadmitted =
                    streamDriver
                            .scheduler()
                            .readmitPressureEvicted(
                                    key -> isNearLiveColumnKey(key, camCx, camCz, guardRd),
                                    nearBudget);
        }
        if (nearReadmitted == 0 && allowFarOutOfFrustumReadmit(maxUtil)) {
            streamDriver.scheduler().readmitPressureEvicted(16);
        }
    }

    private void reconcileStreamingAfterUnfreeze(
            long frameIndex,
            StreamingFreezeState freezeState,
            PipelineTelemetryState telemetryState) {
        lastUnfreezeReconcileFrame = frameIndex;
        Minecraft mc = safeMinecraft();
        freezeState.drainDeferredUnloads((cx, cz) -> {
            boolean stillLoaded =
                    mc != null
                            && mc.level != null
                            && mc.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false)
                                    != null;
            if (!stillLoaded) {
                retainedLod0Tracker.removeRetainedColumn(cx, cz);
                terrainCoordinator.onChunkUnload(cx, cz);
                streamDriver.onChunkUnload(cx, cz);
                sectionCompileHooks.onChunkColumnUnload(cx, cz);
                gpuSession.evictChunkColumn(cx, cz);
            }
        });
        streamDriver.scheduler().forceReconcileResidentLods();
        gpuSession.onUnfreezeReconcile();
        telemetryState.updateResidencyCounts(
                gpuSession.residentSections(), gpuSession.allocatedQuadSlots());
    }

    void emitHorizonBeaconBeams(RenderpearlCameraExtractor.CapturedCameraFrame camFrame) {
        if (camFrame == null
                || dynamicCaptureSession.state() != DynamicFrameCaptureSession.State.WORLD_3D
                || FrameContext.isDiffCompareActive(controller.viewMode(), controller.config())) {
            return;
        }
        vclodDiskCache.collectActivePageBeacons(
                horizonBeaconsScratch, HorizonBeaconStream2Emitter.MAX_FRAME_BEAM_QUADS);
        if (horizonBeaconsScratch.isEmpty()) {
            return;
        }
        float whiteU = 0.5f;
        float whiteV = 0.5f;
        var mats = assetContext.blockMaterials();
        int whiteMatId =
                mats.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "minecraft:block/white_concrete", VclodCodec.MaterialKey.ROLE_TOP));
        if (whiteMatId <= 0) {
            whiteMatId =
                    mats.resolveMaterialIdByStableKey(
                            new VclodCodec.MaterialKey(
                                    "minecraft:block/white_wool", VclodCodec.MaterialKey.ROLE_TOP));
        }
        if (whiteMatId > 0 && mats.resolveFirstVariantAtlasUv(whiteMatId, whiteBeamUvScratch)) {
            whiteU = (whiteBeamUvScratch[0] + whiteBeamUvScratch[2]) * 0.5f;
            whiteV = (whiteBeamUvScratch[1] + whiteBeamUvScratch[3]) * 0.5f;
        }
        double liveRadiusBlocks = clipmapRingRadiiScratch[0];
        double horizonMeters =
                Math.max(
                        liveRadiusBlocks,
                        LodParameterSolver.effectiveHorizonDistanceChunks(controller.config())
                                * 16.0);
        var dynamicQuadRing = gpuSession.registrySync().dynamicQuadRing();
        HorizonBeaconStream2Emitter.emitCameraFacingBeams(
                horizonBeaconsScratch,
                camFrame.camPosX(),
                camFrame.camPosY(),
                camFrame.camPosZ(),
                liveRadiusBlocks,
                horizonMeters,
                whiteU,
                whiteV,
                dynamicQuadRing != null ? dynamicQuadRing::appendQuadRaw : null);
    }

    private static Minecraft safeMinecraft() {
        try {
            return Minecraft.getInstance();
        } catch (Throwable _) {
            return null;
        }
    }
}
