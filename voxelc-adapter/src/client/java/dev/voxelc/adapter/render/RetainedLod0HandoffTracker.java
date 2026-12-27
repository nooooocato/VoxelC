package dev.voxelc.adapter.render;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.control.ColumnEmptyMaskTable;
import dev.voxelc.lod.control.HorizonArenaPort;
import dev.voxelc.lod.control.LodDesiredField;
import dev.voxelc.lod.control.NestedMonotoneResidencyController;
import dev.voxelc.lod.control.UploadTicket;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Zero-allocation primitive state machine tracking unloaded {@code L0_LIVE} chunk columns retained
 * in VRAM until their {@code L1} replacement uploads cleanly on the exact same frame (0-frame gap,
 * 0-frame overlap, 0 retained {@code LevelChunk} Java heap references) with strict spatial ({@code
 * cheb <= liveRd + 6}), temporal ({@code <= 180} frames), swap-backoff ({@code 6} frames), and
 * {@code VRAM >= 75%} pressure safety valves.
 */
public final class RetainedLod0HandoffTracker {

    /**
     * Maximum Chebyshev distance margin beyond {@code liveRd} for retaining unloaded {@code
     * L0_LIVE} columns.
     */
    public static final int MAX_RETAIN_MARGIN_CHUNKS = 12;

    /**
     * Active-flight ({@code >= 4 m/s}) Chebyshev margin beyond {@code liveRd} keeping baked {@code
     * L0_LIVE} alive until {@code L1} uploads in VRAM.
     */
    public static final int MOVING_WARM_RETAIN_MARGIN_CHUNKS = 8;

    /**
     * Maximum frames an unloaded {@code L0_LIVE} column may wait for async {@code L1} bake/handoff
     * before clean eviction.
     */
    public static final long MAX_AWAIT_BAKE_FRAMES = 180L;

    /**
     * Extended async-bake wait ceiling during active smooth flight ({@code < 75%} VRAM, {@code ~6
     * s} at 120 FPS).
     */
    public static final long MOVING_MAX_AWAIT_BAKE_FRAMES = 720L;

    /**
     * Cooldown frames after an incomplete atomic swap attempt before retrying (prevents per-frame
     * {@code l0Mask} thrash).
     */
    public static final long SWAP_RETRY_BACKOFF_FRAMES = 6L;

    /**
     * Shorter retry cooldown when a partial-column atomic swap already retired covered surface
     * sections.
     */
    private static final long PARTIAL_SWAP_RETRY_BACKOFF_FRAMES = 2L;

    /**
     * Maximum consecutive incomplete atomic swap attempts once {@code L1} data is already in RAM
     * before clean eviction.
     */
    public static final int MAX_SWAP_RETRY_ATTEMPTS = 4;

    /**
     * Raised swap-retry cap during active smooth flight ({@code cheb <= liveRd + 4}, VRAM {@code <
     * 75%}) so L1 finishes VRAM upload first.
     */
    public static final int MOVING_MAX_SWAP_RETRY_ATTEMPTS = 32;

    static final int MAX_SWAP_CANDIDATES_PER_FRAME = 128;

    /**
     * Paced calm-cruise swap cap (4 cols/solver-tick, draining a 25-col chunk edge across ~6 ticks
     * well inside {@link #MOVING_WARM_RETAIN_MARGIN_CHUNKS} while bounding {@code applyDelta} RT
     * bursts).
     */
    static final int CALM_CRUISE_SWAP_CANDIDATES_PER_FRAME = 4;

    private static final int MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME = 16;
    private static final double TELEPORT_THRESHOLD_SQ = 64.0 * 64.0;
    private static final double ACTIVE_FLIGHT_SPEED_THRESHOLD = 4.0;
    private static final double ACTIVE_FLIGHT_MIN_STEP_SQ = 0.06 * 0.06;
    private static final int ACTIVE_FLIGHT_HOLD_FRAMES = 60;

    /**
     * Rate-independent wall-clock active-flight hold floor ({@code 3.0 s}) bridging slow-downs and
     * high-FPS gaps before warm margin narrows.
     */
    static final long ACTIVE_FLIGHT_HOLD_NANOS = 3_000_000_000L;

    private static final long ABSENT_FRAME = Long.MIN_VALUE;
    private static final long UNSTAMPED_FRAME = Long.MIN_VALUE + 1L;

    /**
     * Pure-JDK arena operations required by the retention-gated {@code L0_LIVE -> L1} handoff state
     * machine.
     */
    public interface ArenaBridge {
        double maxArenaPoolUtilization();

        int evictRetainedLod0UnderPressure(
                long frameIndex,
                int liveRdDist,
                int maxVictimSections,
                float[] frustumPlanes,
                double camX,
                double camY,
                double camZ);

        void evictChunkColumn(int cx, int cz);

        boolean evictLod0Section(int sx, int sy, int sz);

        NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                long frameIndex,
                LodDesiredField.CameraFieldInput fieldInput,
                ColumnEmptyMaskTable l0Mask,
                boolean streamingFrozen);

        default NestedMonotoneResidencyController.StepResult stepHorizonResidency(
                long frameIndex,
                LodDesiredField.CameraFieldInput fieldInput,
                ColumnEmptyMaskTable l0Mask,
                boolean streamingFrozen,
                long nonUrgentBudgetNanos) {
            return stepHorizonResidency(frameIndex, fieldInput, l0Mask, streamingFrozen);
        }

        boolean isNodeActiveInArena(long tieredNodeKey);
    }

    /**
     * Optional predicate checking whether a live column is loaded in-world or awaiting async L1
     * baking.
     */
    @FunctionalInterface
    public interface ColumnCoordPredicate {
        boolean test(int cx, int cz);
    }

    private final Long2LongOpenHashMap retainedFirstFrame = new Long2LongOpenHashMap(256);
    private final Long2LongOpenHashMap swapRetryNotBeforeFrame = new Long2LongOpenHashMap(64);
    private final Long2IntOpenHashMap swapRetryAttempts = new Long2IntOpenHashMap(64);
    private final long[] swapCandidateKeys = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final int[] swapSavedMinSecY = new int[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedKnownLo = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedKnownHi = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedEmptyLo = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private final long[] swapSavedEmptyHi = new long[MAX_SWAP_CANDIDATES_PER_FRAME];
    private int maxSwapCandidatesOverride = MAX_SWAP_CANDIDATES_PER_FRAME;
    private final long[] pressureEvictKeys = new long[MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME];
    private final long[] pressureEvictScores = new long[MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME];
    private final LongSupplier nanoTimeSupplier;
    private double lastCamX = Double.NaN;
    private double lastCamZ = Double.NaN;
    private int movingFlightHoldFrames;
    private long movingFlightHoldDeadlineNanos = Long.MIN_VALUE;

    public RetainedLod0HandoffTracker() {
        this(System::nanoTime);
    }

    RetainedLod0HandoffTracker(LongSupplier nanoTimeSupplier) {
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        retainedFirstFrame.defaultReturnValue(ABSENT_FRAME);
        swapRetryNotBeforeFrame.defaultReturnValue(Long.MIN_VALUE);
        swapRetryAttempts.defaultReturnValue(0);
    }

    public void retainUnloadedColumn(int cx, int cz) {
        retainedFirstFrame.putIfAbsent(packColumnKey(cx, cz), UNSTAMPED_FRAME);
    }

    public boolean removeRetainedColumn(int cx, int cz) {
        long colKey = packColumnKey(cx, cz);
        swapRetryNotBeforeFrame.remove(colKey);
        swapRetryAttempts.remove(colKey);
        return retainedFirstFrame.remove(colKey) != ABSENT_FRAME;
    }

    public boolean isRetained(int cx, int cz) {
        return retainedFirstFrame.containsKey(packColumnKey(cx, cz));
    }

    public int retainedCount() {
        return retainedFirstFrame.size();
    }

    /**
     * Returns {@code true} while smooth-flight retention hold is active (cleared immediately on
     * teleport).
     */
    public boolean isActivelyMoving() {
        return movingFlightHoldFrames > 0
                || (movingFlightHoldDeadlineNanos != Long.MIN_VALUE
                        && nanoTimeSupplier.getAsLong() < movingFlightHoldDeadlineNanos);
    }

    /**
     * Returns {@code true} iff at least one retained column already has RAM-loaded {@code L1} data
     * ready to swap.
     */
    public boolean hasSwapReadyColumns(VclodRegionDiskCache diskCache) {
        if (retainedFirstFrame.isEmpty() || diskCache == null) {
            return false;
        }
        LongIterator it = retainedFirstFrame.keySet().iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            if (diskCache.hasLoadedColumnLod1Data(unpackColX(colKey), unpackColZ(colKey))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Configures the per-frame swap candidate cap (active only during calm moving cruise with
     * {@code <= 64} retained columns).
     */
    void setMaxSwapCandidatesPerFrame(int cap) {
        this.maxSwapCandidatesOverride = Math.clamp(cap, 1, MAX_SWAP_CANDIDATES_PER_FRAME);
    }

    public void clear() {
        maxSwapCandidatesOverride = MAX_SWAP_CANDIDATES_PER_FRAME;
        retainedFirstFrame.clear();
        swapRetryNotBeforeFrame.clear();
        swapRetryAttempts.clear();
        lastCamX = Double.NaN;
        lastCamZ = Double.NaN;
        movingFlightHoldFrames = 0;
        movingFlightHoldDeadlineNanos = Long.MIN_VALUE;
    }

    /**
     * Reconciles retained unloaded {@code L0_LIVE} columns and executes {@code
     * stepHorizonResidency}:
     *
     * <ol>
     *   <li>Clears reloaded columns and immediately evicts OOH/stranded ({@code cheb > liveRd + 6}
     *       or beyond {@code r1Blocks} without a rolled {@code SUPER} parent), timed-out ({@code >=
     *       180} frames), dropped-bake, and all-air/tombstone columns.
     *   <li>Enforces the {@code VRAM >= 75%} pressure safety valve via {@code
     *       evictRetainedLod0UnderPressure} plus farthest/OOF retained column eviction.
     *   <li>Leaves {@code l0CpuEmptyMask} completely untouched ({@code 0} {@code mutationVersion}
     *       bumps) while columns await async {@code L1} baking or sit in 6-frame swap backoff.
     *   <li>For swap-eligible columns with ready {@code L1} data, clears {@code l0CpuEmptyMask},
     *       runs {@code stepHorizonResidency}, and either evicts {@code L0_LIVE} on full coverage
     *       or restores uncovered mask bits with a 6-frame retry backoff.
     * </ol>
     */
    public NestedMonotoneResidencyController.StepResult reconcileAndStepHorizon(
            long frameIndex,
            LodDesiredField.CameraFieldInput fieldInput,
            int liveRdDist,
            int horizonMaxDist,
            float[] frustumPlanes,
            boolean diffCompare,
            boolean streamingFrozen,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        return reconcileAndStepHorizon(
                frameIndex,
                fieldInput,
                liveRdDist,
                horizonMaxDist,
                frustumPlanes,
                diffCompare,
                streamingFrozen,
                -1.0,
                diskCache,
                l0Mask,
                arenaBridge,
                isLiveLoadedInWorld,
                isArchiveInFlight);
    }

    /**
     * Overload accepting explicit camera speed (blocks/sec) for active-flight warm-handoff
     * retention.
     */
    public NestedMonotoneResidencyController.StepResult reconcileAndStepHorizon(
            long frameIndex,
            LodDesiredField.CameraFieldInput fieldInput,
            int liveRdDist,
            int horizonMaxDist,
            float[] frustumPlanes,
            boolean diffCompare,
            boolean streamingFrozen,
            double cameraSpeedBlocksPerSec,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        return reconcileAndStepHorizon(
                frameIndex,
                fieldInput,
                liveRdDist,
                horizonMaxDist,
                frustumPlanes,
                diffCompare,
                streamingFrozen,
                cameraSpeedBlocksPerSec,
                0L,
                diskCache,
                l0Mask,
                arenaBridge,
                isLiveLoadedInWorld,
                isArchiveInFlight);
    }

    /**
     * Overload accepting explicit camera speed (blocks/sec) and Stage-1 non-urgent solver budget
     * (nanos).
     */
    public NestedMonotoneResidencyController.StepResult reconcileAndStepHorizon(
            long frameIndex,
            LodDesiredField.CameraFieldInput fieldInput,
            int liveRdDist,
            int horizonMaxDist,
            float[] frustumPlanes,
            boolean diffCompare,
            boolean streamingFrozen,
            double cameraSpeedBlocksPerSec,
            long nonUrgentBudgetNanos,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        int camCx = Math.floorDiv((int) Math.floor(fieldInput.camX()), 16);
        int camCz = Math.floorDiv((int) Math.floor(fieldInput.camZ()), 16);
        double moveDistSq =
                Double.isNaN(lastCamX)
                        ? 0.0
                        : ((fieldInput.camX() - lastCamX) * (fieldInput.camX() - lastCamX)
                                + (fieldInput.camZ() - lastCamZ) * (fieldInput.camZ() - lastCamZ));
        long nowNanos = nanoTimeSupplier.getAsLong();
        boolean teleported = !Double.isNaN(lastCamX) && moveDistSq >= TELEPORT_THRESHOLD_SQ;
        if (teleported) {
            movingFlightHoldFrames = 0;
            movingFlightHoldDeadlineNanos = Long.MIN_VALUE;
        } else if (cameraSpeedBlocksPerSec >= ACTIVE_FLIGHT_SPEED_THRESHOLD
                || (cameraSpeedBlocksPerSec < 0.0 && moveDistSq >= ACTIVE_FLIGHT_MIN_STEP_SQ)) {
            movingFlightHoldFrames = ACTIVE_FLIGHT_HOLD_FRAMES;
            movingFlightHoldDeadlineNanos = nowNanos + ACTIVE_FLIGHT_HOLD_NANOS;
        } else {
            if (movingFlightHoldFrames > 0) {
                movingFlightHoldFrames--;
            }
            if (movingFlightHoldDeadlineNanos != Long.MIN_VALUE
                    && nowNanos >= movingFlightHoldDeadlineNanos) {
                movingFlightHoldDeadlineNanos = Long.MIN_VALUE;
            }
        }
        boolean holdActive =
                movingFlightHoldFrames > 0
                        || (movingFlightHoldDeadlineNanos != Long.MIN_VALUE
                                && nowNanos < movingFlightHoldDeadlineNanos);
        boolean activelyMoving =
                !teleported
                        && holdActive
                        && arenaBridge.maxArenaPoolUtilization()
                                < VmaRegionArena.PRESSURE_LOW_WATER;
        int warmMaxKeepCheb =
                Math.min(
                        Math.max(2, horizonMaxDist) + 2,
                        Math.max(2, liveRdDist)
                                + (activelyMoving ? MOVING_WARM_RETAIN_MARGIN_CHUNKS : 2));
        lastCamX = fieldInput.camX();
        lastCamZ = fieldInput.camZ();
        int minSecY = fieldInput.minSecY();
        int maxSecY = fieldInput.maxSecY();
        int swapCount = 0;

        if (!retainedFirstFrame.isEmpty() && !streamingFrozen) {
            if (diffCompare) {
                evictAllRetainedColumns(l0Mask, arenaBridge);
            } else {
                pruneReloadedStrandedAndExpired(
                        frameIndex,
                        fieldInput,
                        camCx,
                        camCz,
                        minSecY,
                        maxSecY,
                        liveRdDist,
                        horizonMaxDist,
                        teleported,
                        activelyMoving,
                        diskCache,
                        l0Mask,
                        arenaBridge,
                        isLiveLoadedInWorld,
                        isArchiveInFlight);
                evictRetainedUnderVramPressure(
                        frameIndex,
                        liveRdDist,
                        camCx,
                        camCz,
                        fieldInput,
                        frustumPlanes,
                        l0Mask,
                        arenaBridge);
                if (diskCache.hasAnyKnownHorizonData()) {
                    int swapCap =
                            (teleported
                                            || !activelyMoving
                                            || retainedFirstFrame.size()
                                                    > Stage1CruiseInterleavePolicy
                                                            .RETAINED_SOLVER_PRIORITY_THRESHOLD)
                                    ? MAX_SWAP_CANDIDATES_PER_FRAME
                                    : maxSwapCandidatesOverride;
                    swapCount =
                            prepareReadySwapCandidates(
                                    frameIndex, minSecY, maxSecY, swapCap, diskCache, l0Mask);
                }
            }
        }

        NestedMonotoneResidencyController.StepResult step = null;
        if (!diffCompare && diskCache.hasAnyKnownHorizonData()) {
            step =
                    arenaBridge.stepHorizonResidency(
                            frameIndex, fieldInput, l0Mask, streamingFrozen, nonUrgentBudgetNanos);
        }

        if (swapCount > 0) {
            finalizeAtomicSwaps(
                    frameIndex,
                    swapCount,
                    camCx,
                    camCz,
                    minSecY,
                    maxSecY,
                    activelyMoving,
                    warmMaxKeepCheb,
                    step,
                    diskCache,
                    l0Mask,
                    arenaBridge);
        }
        return step;
    }

    private void evictAllRetainedColumns(ColumnEmptyMaskTable l0Mask, ArenaBridge arenaBridge) {
        LongIterator it = retainedFirstFrame.keySet().iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            l0Mask.removeColumn(cx, cz);
            arenaBridge.evictChunkColumn(cx, cz);
        }
        retainedFirstFrame.clear();
        swapRetryNotBeforeFrame.clear();
        swapRetryAttempts.clear();
    }

    private void pruneReloadedStrandedAndExpired(
            long frameIndex,
            LodDesiredField.CameraFieldInput fieldInput,
            int camCx,
            int camCz,
            int minSecY,
            int maxSecY,
            int liveRdDist,
            int horizonMaxDist,
            boolean teleported,
            boolean activelyMoving,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge,
            ColumnCoordPredicate isLiveLoadedInWorld,
            ColumnCoordPredicate isArchiveInFlight) {
        int warmMargin = activelyMoving ? MOVING_WARM_RETAIN_MARGIN_CHUNKS : 2;
        int warmMaxKeepCheb =
                Math.min(Math.max(2, horizonMaxDist) + 2, Math.max(2, liveRdDist) + warmMargin);
        int teleportMaxKeepCheb =
                Math.min(Math.max(2, horizonMaxDist) + 2, Math.max(2, liveRdDist) + 2);
        int maxKeepCheb =
                Math.min(
                        Math.max(2, horizonMaxDist) + 2,
                        Math.max(2, liveRdDist) + MAX_RETAIN_MARGIN_CHUNKS);
        long maxAwaitFrames = activelyMoving ? MOVING_MAX_AWAIT_BAKE_FRAMES : MAX_AWAIT_BAKE_FRAMES;
        LodDesiredField.BaselineRingRadii radii =
                LodDesiredField.solveBaselineRingRadii(fieldInput);
        double maxFallbackDistSq = radii.r1Blocks() * radii.r1Blocks();
        int rootShift = fieldInput.maxActiveLod() <= 1 ? 0 : fieldInput.maxActiveLod();

        ObjectIterator<Long2LongMap.Entry> it =
                retainedFirstFrame.long2LongEntrySet().fastIterator();
        while (it.hasNext()) {
            Long2LongMap.Entry entry = it.next();
            long colKey = entry.getLongKey();
            long firstFrame = entry.getLongValue();
            if (firstFrame == UNSTAMPED_FRAME) {
                entry.setValue(frameIndex);
                firstFrame = frameIndex;
            }
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
            if (isLiveLoadedInWorld != null && isLiveLoadedInWorld.test(cx, cz)) {
                it.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                if (cheb > maxKeepCheb) {
                    l0Mask.removeColumn(cx, cz);
                    arenaBridge.evictChunkColumn(cx, cz);
                }
                continue;
            }
            if (cheb > maxKeepCheb
                    || (teleported && cheb > teleportMaxKeepCheb)
                    || (frameIndex - firstFrame) >= maxAwaitFrames) {
                it.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                l0Mask.removeColumn(cx, cz);
                arenaBridge.evictChunkColumn(cx, cz);
                continue;
            }
            if (!l0Mask.isColumnLiveLoaded(cx, cz)) {
                it.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                arenaBridge.evictChunkColumn(cx, cz);
                continue;
            }
            double colDistSq = nearestColHorizDistSq(cx, cz, fieldInput.camX(), fieldInput.camZ());
            if (colDistSq > maxFallbackDistSq
                    && !hasCoveringSuperParentAvailable(
                            cx, cz, minSecY, maxSecY, rootShift, diskCache, arenaBridge)) {
                it.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                l0Mask.removeColumn(cx, cz);
                arenaBridge.evictChunkColumn(cx, cz);
                continue;
            }
            if (!diskCache.hasLoadedColumnLod1Data(cx, cz)) {
                int rx = cx >> VclodRegionDiskCache.REGION_SHIFT;
                int rz = cz >> VclodRegionDiskCache.REGION_SHIFT;
                boolean persistedLoading = !diskCache.isLod1RegionLoadedInRam(rx, rz);
                if (persistedLoading) {
                    diskCache.requestAsyncLod1RegionLoad(rx, rz);
                } else if (isArchiveInFlight == null || !isArchiveInFlight.test(cx, cz)) {
                    it.remove();
                    swapRetryNotBeforeFrame.remove(colKey);
                    swapRetryAttempts.remove(colKey);
                    l0Mask.removeColumn(cx, cz);
                    arenaBridge.evictChunkColumn(cx, cz);
                }
            } else if (cheb > warmMaxKeepCheb
                    || !hasAnyRenderableLod1InColumn(cx, cz, minSecY, maxSecY, diskCache)) {
                it.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                l0Mask.removeColumn(cx, cz);
                arenaBridge.evictChunkColumn(cx, cz);
            }
        }
    }

    private static double nearestColHorizDistSq(int cx, int cz, double camX, double camZ) {
        double minX = cx * 16.0;
        double minZ = cz * 16.0;
        double dx =
                camX < minX ? (minX - camX) : (camX > (minX + 16.0) ? (camX - (minX + 16.0)) : 0.0);
        double dz =
                camZ < minZ ? (minZ - camZ) : (camZ > (minZ + 16.0) ? (camZ - (minZ + 16.0)) : 0.0);
        return dx * dx + dz * dz;
    }

    private static boolean hasCoveringSuperParentAvailable(
            int cx,
            int cz,
            int minSecY,
            int maxSecY,
            int rootShift,
            VclodRegionDiskCache diskCache,
            ArenaBridge arenaBridge) {
        if (rootShift <= 0) {
            return true;
        }
        if (diskCache.hasPyramidPage(rootShift, cx >> 4, cz >> 4)) {
            return true;
        }
        for (int sy = minSecY; sy <= maxSecY; sy += 4) {
            for (int shift = 2; shift <= rootShift; shift++) {
                long superKey =
                        PackedNodeKey.withTier(
                                PackedNodeKey.fromSection(shift, cx, sy, cz), ResidencyTier.SUPER);
                if (arenaBridge.isNodeActiveInArena(superKey)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAnyRenderableLod1InColumn(
            int cx, int cz, int minSecY, int maxSecY, VclodRegionDiskCache diskCache) {
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            if (!diskCache.mayHaveRenderableLod1SectionInRam(cx, sy, cz)) {
                continue;
            }
            if (sy >= -4 && sy < 60) {
                return true;
            }
            VclodCodec.RegionEntry entry =
                    diskCache.findSectionInRam(PackedNodeKey.packLod0(cx, sy, cz), (byte) 1);
            if (entry != null
                    && (entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0)) {
                return true;
            }
        }
        return false;
    }

    private void evictRetainedUnderVramPressure(
            long frameIndex,
            int liveRdDist,
            int camCx,
            int camCz,
            LodDesiredField.CameraFieldInput fieldInput,
            float[] frustumPlanes,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge) {
        if (arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
            return;
        }
        arenaBridge.evictRetainedLod0UnderPressure(
                frameIndex,
                liveRdDist,
                256,
                frustumPlanes,
                fieldInput.camX(),
                fieldInput.camY(),
                fieldInput.camZ());

        LongIterator cleanup = retainedFirstFrame.keySet().iterator();
        while (cleanup.hasNext()) {
            long colKey = cleanup.nextLong();
            if (!l0Mask.isColumnLiveLoaded(unpackColX(colKey), unpackColZ(colKey))) {
                cleanup.remove();
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
            }
        }
        if (retainedFirstFrame.isEmpty()
                || arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
            return;
        }

        int picked = 0;
        int midSy = (fieldInput.minSecY() + fieldInput.maxSecY()) >> 1;
        LongIterator it = retainedFirstFrame.keySet().iterator();
        while (it.hasNext()) {
            long colKey = it.nextLong();
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            int cheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
            boolean inFrustum =
                    frustumPlanes != null
                            && SectionFrustumCuller.intersectsSection(
                                    frustumPlanes,
                                    cx,
                                    midSy,
                                    cz,
                                    fieldInput.camX(),
                                    fieldInput.camY(),
                                    fieldInput.camZ());
            long score = (inFrustum ? 0L : (1L << 32)) | (cheb & 0xFFFF_FFFFL);
            picked = insertTopVictim(colKey, score, picked);
        }
        for (int i = 0; i < picked; i++) {
            if (arenaBridge.maxArenaPoolUtilization() < VmaRegionArena.PRESSURE_LOW_WATER) {
                break;
            }
            long colKey = pressureEvictKeys[i];
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            retainedFirstFrame.remove(colKey);
            swapRetryNotBeforeFrame.remove(colKey);
            swapRetryAttempts.remove(colKey);
            l0Mask.removeColumn(cx, cz);
            arenaBridge.evictChunkColumn(cx, cz);
        }
    }

    private int insertTopVictim(long colKey, long score, int count) {
        int pos = count;
        if (count == MAX_PRESSURE_COLUMN_EVICTS_PER_FRAME) {
            if (score <= pressureEvictScores[count - 1]) {
                return count;
            }
            pos = count - 1;
        } else {
            count++;
        }
        while (pos > 0 && score > pressureEvictScores[pos - 1]) {
            pressureEvictKeys[pos] = pressureEvictKeys[pos - 1];
            pressureEvictScores[pos] = pressureEvictScores[pos - 1];
            pos--;
        }
        pressureEvictKeys[pos] = colKey;
        pressureEvictScores[pos] = score;
        return count;
    }

    private int prepareReadySwapCandidates(
            long frameIndex,
            int minSecY,
            int maxSecY,
            int maxSwapCandidates,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask) {
        int count = 0;
        int span = Math.min(128, Math.max(1, maxSecY - minSecY + 1));
        LongIterator it = retainedFirstFrame.keySet().iterator();
        while (it.hasNext() && count < maxSwapCandidates) {
            long colKey = it.nextLong();
            if (frameIndex < swapRetryNotBeforeFrame.get(colKey)) {
                continue;
            }
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            if (!diskCache.hasLoadedColumnLod1Data(cx, cz)) {
                continue;
            }
            long knownLo = 0L;
            long knownHi = 0L;
            long emptyLo = 0L;
            long emptyHi = 0L;
            for (int off = 0; off < span; off++) {
                int sy = minSecY + off;
                if (l0Mask.isL0Known(cx, sy, cz)) {
                    boolean empty = l0Mask.isL0Empty(cx, sy, cz);
                    if (off < 64) {
                        long bit = 1L << off;
                        knownLo |= bit;
                        if (empty) {
                            emptyLo |= bit;
                        }
                    } else {
                        long bit = 1L << (off - 64);
                        knownHi |= bit;
                        if (empty) {
                            emptyHi |= bit;
                        }
                    }
                }
            }
            swapCandidateKeys[count] = colKey;
            swapSavedMinSecY[count] = minSecY;
            swapSavedKnownLo[count] = knownLo;
            swapSavedKnownHi[count] = knownHi;
            swapSavedEmptyLo[count] = emptyLo;
            swapSavedEmptyHi[count] = emptyHi;
            count++;
            l0Mask.removeColumn(cx, cz);
        }
        return count;
    }

    private void finalizeAtomicSwaps(
            long frameIndex,
            int swapCount,
            int camCx,
            int camCz,
            int minSecY,
            int maxSecY,
            boolean activelyMoving,
            int warmMaxKeepCheb,
            NestedMonotoneResidencyController.StepResult step,
            VclodRegionDiskCache diskCache,
            ColumnEmptyMaskTable l0Mask,
            ArenaBridge arenaBridge) {
        int span = Math.min(128, Math.max(1, maxSecY - minSecY + 1));
        for (int i = 0; i < swapCount; i++) {
            long colKey = swapCandidateKeys[i];
            int cx = unpackColX(colKey);
            int cz = unpackColZ(colKey);
            int savedMinY = swapSavedMinSecY[i];
            long savedKnownLo = swapSavedKnownLo[i];
            long savedKnownHi = swapSavedKnownHi[i];
            long savedEmptyLo = swapSavedEmptyLo[i];
            long savedEmptyHi = swapSavedEmptyHi[i];

            boolean colHadFailedUpload = hasColumnFailedOrMissedUpload(step, cx, cz);
            boolean allCovered = true;
            long restoreKnownLo = 0L;
            long restoreKnownHi = 0L;
            long restoreEmptyLo = 0L;
            long restoreEmptyHi = 0L;
            int partialCoveredCount = 0;

            for (int off = 0; off < span; off++) {
                int sy = savedMinY + off;
                boolean wasKnown = isBitSet(savedKnownLo, savedKnownHi, off);
                boolean wasEmpty = isBitSet(savedEmptyLo, savedEmptyHi, off);
                boolean needsCoverage =
                        (wasKnown && !wasEmpty)
                                || diskCache.mayHaveRenderableLod1SectionInRam(cx, sy, cz);
                if (!needsCoverage) {
                    continue;
                }
                boolean covered =
                        !colHadFailedUpload
                                && isSectionCoveredByActiveHorizonOrEmpty(
                                        cx, sy, cz, step, diskCache, arenaBridge);
                if (covered) {
                    if (wasKnown && !wasEmpty) {
                        partialCoveredCount++;
                    }
                } else {
                    allCovered = false;
                    if (wasKnown) {
                        if (off < 64) {
                            long bit = 1L << off;
                            restoreKnownLo |= bit;
                            if (wasEmpty) {
                                restoreEmptyLo |= bit;
                            }
                        } else {
                            long bit = 1L << (off - 64);
                            restoreKnownHi |= bit;
                            if (wasEmpty) {
                                restoreEmptyHi |= bit;
                            }
                        }
                    }
                }
            }

            if (allCovered || (restoreKnownLo == 0L && restoreKnownHi == 0L)) {
                retainedFirstFrame.remove(colKey);
                swapRetryNotBeforeFrame.remove(colKey);
                swapRetryAttempts.remove(colKey);
                arenaBridge.evictChunkColumn(cx, cz);
            } else {
                boolean capacityRollback = step != null && step.capacityRollbackExecuted();
                int attempts =
                        capacityRollback
                                ? swapRetryAttempts.get(colKey)
                                : (swapRetryAttempts.get(colKey) + 1);
                int colCheb = Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz));
                int maxRetryAttempts =
                        (activelyMoving && colCheb <= warmMaxKeepCheb)
                                ? MOVING_MAX_SWAP_RETRY_ATTEMPTS
                                : MAX_SWAP_RETRY_ATTEMPTS;
                if (attempts >= maxRetryAttempts) {
                    retainedFirstFrame.remove(colKey);
                    swapRetryNotBeforeFrame.remove(colKey);
                    swapRetryAttempts.remove(colKey);
                    arenaBridge.evictChunkColumn(cx, cz);
                    continue;
                }
                if (partialCoveredCount > 0) {
                    for (int off = 0; off < span; off++) {
                        boolean wasKnown = isBitSet(savedKnownLo, savedKnownHi, off);
                        boolean wasEmpty = isBitSet(savedEmptyLo, savedEmptyHi, off);
                        boolean restoredKnown = isBitSet(restoreKnownLo, restoreKnownHi, off);
                        if (wasKnown && !wasEmpty && !restoredKnown) {
                            arenaBridge.evictLod0Section(cx, savedMinY + off, cz);
                        }
                    }
                }
                l0Mask.setColumnMasks128(
                        cx,
                        cz,
                        savedMinY,
                        restoreKnownLo,
                        restoreKnownHi,
                        restoreEmptyLo,
                        restoreEmptyHi);
                swapRetryAttempts.put(colKey, attempts);
                long retryBackoff =
                        partialCoveredCount > 0
                                ? PARTIAL_SWAP_RETRY_BACKOFF_FRAMES
                                : SWAP_RETRY_BACKOFF_FRAMES;
                swapRetryNotBeforeFrame.put(colKey, frameIndex + retryBackoff);
            }
        }
    }

    private static boolean isBitSet(long lo, long hi, int off) {
        return off < 64 ? ((lo & (1L << off)) != 0L) : ((hi & (1L << (off - 64))) != 0L);
    }

    private static boolean hasColumnFailedOrMissedUpload(
            NestedMonotoneResidencyController.StepResult step, int cx, int cz) {
        if (step == null) {
            return false;
        }
        List<UploadTicket> uploads = step.emittedDelta().uploads();
        HorizonArenaPort.ApplyResult apply = step.applyResult();
        int count = uploads.size();
        if (count == 0 || !apply.hasUploadOutcomes(count)) {
            return step.capacityRollbackExecuted();
        }
        for (int i = 0; i < count; i++) {
            byte outcome = apply.outcomeAt(i);
            if (outcome != HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY
                    && outcome != HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU) {
                continue;
            }
            long canon = PackedNodeKey.stripTier(uploads.get(i).tieredNodeKey());
            int ox = PackedNodeKey.originSectionX(canon);
            int oz = PackedNodeKey.originSectionZ(canon);
            int ext = PackedNodeKey.extentSections(canon);
            if (cx >= ox && cx < ox + ext && cz >= oz && cz < oz + ext) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSectionCoveredByActiveHorizonOrEmpty(
            int cx,
            int sy,
            int cz,
            NestedMonotoneResidencyController.StepResult step,
            VclodRegionDiskCache diskCache,
            ArenaBridge arenaBridge) {
        if (hasActiveHorizonCovering(arenaBridge, cx, sy, cz)) {
            return true;
        }
        if (wasSectionConfirmedEmptyInStep(step, cx, sy, cz)) {
            return true;
        }
        if (!diskCache.mayHaveRenderableLod1SectionInRam(cx, sy, cz)) {
            return true;
        }
        VclodCodec.RegionEntry entry =
                diskCache.findSectionInRam(PackedNodeKey.packLod0(cx, sy, cz), (byte) 1);
        return entry == null
                || (entry.packedVoxelQuads().length == 0 && entry.macroCards16().length == 0);
    }

    private static boolean hasActiveHorizonCovering(
            ArenaBridge arenaBridge, int cx, int sy, int cz) {
        long l0Canon = PackedNodeKey.packLod0(cx, sy, cz);
        if (arenaBridge.isNodeActiveInArena(PackedNodeKey.withTier(l0Canon, ResidencyTier.L1_2M))
                || arenaBridge.isNodeActiveInArena(
                        PackedNodeKey.withTier(l0Canon, ResidencyTier.L1_1M))) {
            return true;
        }
        for (int shift = 2; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
            long superKey =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(shift, cx, sy, cz), ResidencyTier.SUPER);
            if (arenaBridge.isNodeActiveInArena(superKey)) {
                return true;
            }
        }
        return false;
    }

    private static boolean wasSectionConfirmedEmptyInStep(
            NestedMonotoneResidencyController.StepResult step, int cx, int sy, int cz) {
        if (step == null) {
            return false;
        }
        List<UploadTicket> uploads = step.emittedDelta().uploads();
        HorizonArenaPort.ApplyResult apply = step.applyResult();
        int count = uploads.size();
        if (count == 0 || !apply.hasUploadOutcomes(count)) {
            return false;
        }
        long targetCanon = PackedNodeKey.packLod0(cx, sy, cz);
        for (int i = 0; i < count; i++) {
            byte outcome = apply.outcomeAt(i);
            if ((outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY
                            || outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_SHED)
                    && PackedNodeKey.stripTier(uploads.get(i).tieredNodeKey()) == targetCanon) {
                return true;
            }
        }
        return false;
    }

    static long packColumnKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFF_FFFFL);
    }

    static int unpackColX(long packed) {
        return (int) (packed >>> 32);
    }

    static int unpackColZ(long packed) {
        return (int) packed;
    }
}
