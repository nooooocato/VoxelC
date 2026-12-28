package dev.voxelc.core.streaming;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.Objects;
import java.util.function.LongPredicate;

/**
 * Authoritative event-driven world streaming scheduler backed by {@link WorldSectionResidencyTable}
 * and {@link VelocityPredictor} ({@code FR-4}).
 *
 * <p>Holds strictly 55-bit {@link PackedNodeKey} coordinates (zero retained {@code
 * RenderSectionRegion} objects) and acts as the sole job producer into downstream compilation
 * queues.
 */
public final class WorldStreamingScheduler {

    /** Speed threshold (blocks/sec) above which Coarse-Before-Fine flight scheduling engages. */
    public static final double FAST_FLIGHT_SPEED_THRESHOLD = 12.0;

    /**
     * Angular velocity threshold (deg/sec) above which frustum-sweep rotational priority engages.
     */
    public static final double FAST_ROTATION_DEG_PER_SEC_THRESHOLD = 30.0;

    /** Near-camera Chebyshev radius (in sections) unconditionally promoted to immediate tier. */
    public static final int IMMEDIATE_EDIT_RADIUS_SECTIONS = 2;

    /**
     * Max XZ Chebyshev distance before stale {@code DIRTY_HIGH_PRIORITY} slots auto-demote to
     * radial {@code DIRTY_GEO}.
     */
    private static final int HIGH_PRIO_DEMOTE_RADIUS_SECTIONS = IMMEDIATE_EDIT_RADIUS_SECTIONS + 2;

    /**
     * Minimum full-detail {@code LOD 0} radius (in blocks) around an underground / spectator
     * camera.
     */
    public static final double UNDERGROUND_MIN_LOD0_RADIUS_BLOCKS = 192.0;

    /** Maximum batch size supported by internal zero-allocation selection scratch arrays. */
    public static final int MAX_POLL_BATCH = 64;

    /** Max extra dirty entries scanned after an all-in-frustum top-K fills before stopping. */
    private static final int MAX_POLL_EXTRA_ENTRIES_AFTER_FULL = 256;

    /**
     * Tighter outer-ring extra-entry cap for small warm-frame poll batches ({@code limit <= 16}).
     */
    private static final int WARM_POLL_EXTRA_ENTRIES_AFTER_FULL = 48;

    /** Strided per-outer-ring sample cap on warm polls (360-deg coverage across outer rings). */
    private static final int WARM_MAX_ENTRIES_PER_OUTER_RING = 32;

    /** Strided per-outer-ring sample cap on burst polls (360-deg coverage across outer rings). */
    private static final int BURST_MAX_ENTRIES_PER_OUTER_RING = 64;

    /** Hard total outer-ring visit cap for warm single-tier radial polls. */
    private static final int WARM_MAX_TOTAL_OUTER_VISITS = 384;

    /** Hard total outer-ring visit cap for burst single-tier radial polls. */
    private static final int BURST_MAX_TOTAL_OUTER_VISITS = 768;

    /**
     * Upper cap on extra entries scanned when searching for in-frustum replacements behind a full
     * out-of-frustum batch.
     */
    private static final int MAX_OOF_SEARCH_EXTRA_ENTRIES = 256;

    /**
     * Hard total outer-ring visit cap for the zero-starvation cave-gated fallback sweep on warm
     * frames.
     */
    private static final int WARM_FALLBACK_MAX_OUTER_VISITS = 512;

    /** Hard total outer-ring visit cap for the zero-starvation fallback sweep on burst frames. */
    private static final int BURST_FALLBACK_MAX_OUTER_VISITS = 1024;

    /**
     * Resident-count threshold below which LOD reconciliation runs immediately in full (unit tests
     * / small worlds).
     */
    private static final int FULL_RECONCILE_IMMEDIATE_RESIDENTS = 512;

    /**
     * Priority penalty keeping deep subsurface/cave sections ({@code sy < colTopSy - 2}) behind
     * visible surface terrain when flying above ground.
     */
    private static final long SUBSURFACE_CAVE_PENALTY = 4_200_000L;

    /**
     * Priority penalty keeping light-only updates on already-rendered sections behind missing
     * in-frustum geometry.
     */
    private static final long LIGHT_ONLY_RESIDENT_PENALTY = 4_500_000L;

    /**
     * Max residency hash-table slots scanned per frame during incremental Clipmap LOD
     * reconciliation.
     */
    private static final int INCREMENTAL_RECONCILE_TABLE_SLOTS_PER_FRAME = 2048;

    /** Max resident entries checked per frame during incremental Clipmap LOD reconciliation. */
    private static final int INCREMENTAL_RECONCILE_RESIDENTS_PER_FRAME = 256;

    /**
     * Hysteresis-aware Clipmap LOD selector callback (decouples {@code core.streaming} from {@code
     * core.lod}).
     */
    @FunctionalInterface
    public interface LodRingSelector {
        int selectLodWithHysteresis(double horizDistBlocks, double dist3dBlocks, int currentLod);
    }

    /**
     * Predicate checking whether chunk column {@code (chunkX, chunkZ)} already has archived {@code
     * LOD 1} backing.
     */
    @FunctionalInterface
    public interface ColumnLod1BackedPredicate {
        boolean isColumnBackedByLod1(int chunkX, int chunkZ);
    }

    private final WorldSectionResidencyTable residency;
    private final VelocityPredictor velocityPredictor;
    private LodRingSelector lodRingSelector;
    private volatile ColumnLod1BackedPredicate columnLod1BackedPredicate;

    private volatile double camX;
    private volatile double camY;
    private volatile double camZ;
    private volatile int camSecX;
    private volatile int camSecY;
    private volatile int camSecZ;
    private volatile boolean hasCameraPosition;
    private volatile boolean cameraSubterranean;
    private volatile float[] lodRingRadiiBlocks = {192f, 384f, 768f, 1536f};
    private final float[] frustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private final float[] pollFoldedPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private boolean hasFrustumPlanes;
    private double angularVelocityDegPerSec;
    private float camFwdX;
    private float camFwdY;
    private float camFwdZ;
    private boolean hasCamForward;
    private int maxStreamingDistanceSections = Integer.MAX_VALUE;

    // Zero-allocation top-K selection scratch buffers and per-poll state (main thread only).
    private final long[] bestKeys = new long[MAX_POLL_BATCH];
    private final int[] bestSlots = new int[MAX_POLL_BATCH];
    private final byte[] bestLods = new byte[MAX_POLL_BATCH];
    private final int[] bestFlags = new int[MAX_POLL_BATCH];
    private final long[] bestScores = new long[MAX_POLL_BATCH];

    private int pollLimit;
    private int pollSelected;
    private int pollVisitedAfterFull;
    private int pollMaxExtraAfterFull;
    private int pollFallbackMinSelected;
    private boolean pollFallbackPass;
    private long pollWorstScore;
    private int pollWorstIdx;
    private boolean pollFastFlight;
    private double pollPredX;
    private double pollPredZ;
    private double pollDirX;
    private double pollDirZ;
    private double pollHorizDirNormX;
    private double pollHorizDirNormZ;
    private boolean pollHasHorizDir;
    private double pollHorizFwdNormX;
    private double pollHorizFwdNormZ;
    private boolean pollHasHorizFwd;
    private boolean pollFastRotating;
    private long pollOutOfFrustumPenalty;
    private double pollLeadDistBlocks;
    private boolean pollCameraOnOrAboveSurface;
    private final WorldSectionResidencyTable.RingStopPredicate ringStopPredicate =
            this::canStopBeforeRing;
    private final WorldSectionResidencyTable.OuterRingEntryStopPredicate outerEntryStopPredicate =
            this::shouldStopWithinOuterRing;
    private final WorldSectionResidencyTable.OuterRingEntryStopPredicate
            fallbackEntryStopPredicate = this::shouldStopFallbackScan;
    private final WorldSectionResidencyTable.ResidentLodPredicate lodReconcilePredicate =
            this::needsLodTransition;
    private double lastReconcileCamX = Double.NaN;
    private double lastReconcileCamY = Double.NaN;
    private double lastReconcileCamZ = Double.NaN;
    private float lastReconcileR0 = Float.NaN;
    private int pendingReconcileTableSlots;
    private double lastRetentionReconcileCamX = Double.NaN;
    private double lastRetentionReconcileCamZ = Double.NaN;
    private double prevRetentionSeenCamX = Double.NaN;
    private double prevRetentionSeenCamZ = Double.NaN;
    private boolean retentionReconcileMovedSinceRun;
    private final int[] reconcileScannedScratch = new int[1];

    public WorldStreamingScheduler() {
        this(new WorldSectionResidencyTable(), new VelocityPredictor());
    }

    public WorldStreamingScheduler(
            WorldSectionResidencyTable residency, VelocityPredictor velocityPredictor) {
        this.residency = Objects.requireNonNull(residency, "residency");
        this.velocityPredictor = Objects.requireNonNull(velocityPredictor, "velocityPredictor");
    }

    public WorldSectionResidencyTable residency() {
        return residency;
    }

    public VelocityPredictor velocityPredictor() {
        return velocityPredictor;
    }

    /** Binds an authoritative hysteresis-guarded LOD ring selector. */
    public void setLodRingSelector(LodRingSelector selector) {
        this.lodRingSelector = selector;
    }

    /**
     * Binds a wait-free predicate reporting whether {@code (chunkX, chunkZ)} already has archived
     * {@code LOD 1} backing so live-loaded outer-RD square corners ({@code cheb <= RD + 1, dist >
     * R_0}) cleanly schedule at {@code LOD 0} instead of leaving unbacked {@code NO_ROOT_TILE}
     * holes.
     */
    public void setColumnLod1BackedPredicate(ColumnLod1BackedPredicate predicate) {
        this.columnLod1BackedPredicate = predicate;
    }

    public long worldEpoch() {
        return residency.worldEpoch();
    }

    /**
     * Updates camera frustum planes, forward direction, and angular velocity ({@code deg/s}) for
     * streaming priority.
     */
    public void updateCameraViewState(
            float[] frustumPlanes,
            float fwdX,
            float fwdY,
            float fwdZ,
            double angularVelocityDegPerSec) {
        if (frustumPlanes != null
                && frustumPlanes.length >= SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            System.arraycopy(
                    frustumPlanes,
                    0,
                    this.frustumPlanes,
                    0,
                    SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
            this.hasFrustumPlanes = true;
        } else {
            this.hasFrustumPlanes = false;
        }
        float lenSq = fwdX * fwdX + fwdY * fwdY + fwdZ * fwdZ;
        if (lenSq > 1e-8f) {
            float inv = (float) (1.0 / Math.sqrt(lenSq));
            this.camFwdX = fwdX * inv;
            this.camFwdY = fwdY * inv;
            this.camFwdZ = fwdZ * inv;
            this.hasCamForward = true;
        } else {
            this.hasCamForward = false;
        }
        this.angularVelocityDegPerSec =
                Double.isFinite(angularVelocityDegPerSec)
                        ? Math.max(0.0, angularVelocityDegPerSec)
                        : 0.0;
    }

    /** Sets the maximum XZ Chebyshev distance (in chunks) eligible for streaming dispatch. */
    public void setMaxStreamingDistanceSections(int maxDistanceSections) {
        this.maxStreamingDistanceSections =
                maxDistanceSections > 0 ? maxDistanceSections : Integer.MAX_VALUE;
    }

    /**
     * Returns {@code true} once {@link #updateCamera} has established a live camera position in the
     * current world.
     */
    public boolean hasCameraPosition() {
        return hasCameraPosition;
    }

    /**
     * Returns {@code true} iff section {@code (sx, sy, sz)} lies within {@link
     * #IMMEDIATE_EDIT_RADIUS_SECTIONS} of the live camera (or when no camera position has been
     * initialized yet, preserving unit-test semantics).
     */
    public boolean isWithinImmediateEditRadius(int sx, int sy, int sz) {
        if (!hasCameraPosition) {
            return true;
        }
        return Math.max(
                        Math.abs(sx - camSecX),
                        Math.max(Math.abs(sy - camSecY), Math.abs(sz - camSecZ)))
                <= IMMEDIATE_EDIT_RADIUS_SECTIONS;
    }

    /**
     * Returns {@code true} iff chunk column {@code (sx, sz)} lies within active streaming range.
     */
    public boolean isWithinStreamingRangeXz(int sx, int sz) {
        if (!hasCameraPosition || maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return true;
        }
        return Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ))
                <= maxStreamingDistanceSections;
    }

    private long cachedDirtyCountVersion = Long.MIN_VALUE;
    private int cachedDirtyCamX = Integer.MIN_VALUE;
    private int cachedDirtyCamZ = Integer.MIN_VALUE;
    private int cachedDirtyMaxDist = Integer.MIN_VALUE;
    private int cachedInRangeDirty;
    private long cachedHasInRangeVersion = Long.MIN_VALUE;
    private int cachedHasInRangeCamX = Integer.MIN_VALUE;
    private int cachedHasInRangeCamZ = Integer.MIN_VALUE;
    private int cachedHasInRangeMaxDist = Integer.MIN_VALUE;
    private boolean cachedHasInRangeDirty;
    private long cachedSurfaceCountVersion = Long.MIN_VALUE;
    private int cachedSurfaceCamX = Integer.MIN_VALUE;
    private int cachedSurfaceCamZ = Integer.MIN_VALUE;
    private int cachedSurfaceMaxDist = Integer.MIN_VALUE;
    private int cachedInRangeUnrenderedSurface;

    /**
     * O(1) total unrendered visible surface {@code STATE_DIRTY} count across the residency table.
     */
    public int unrenderedSurfaceDirtyCount() {
        return residency.unrenderedSurfaceDirtyCount();
    }

    /**
     * Returns {@code true} iff at least {@code threshold} unrendered visible surface sections are
     * dirty within streaming range.
     */
    public boolean hasInRangeUnrenderedSurfaceAtLeast(int threshold) {
        if (threshold <= 0) {
            return true;
        }
        int totalSurface = residency.unrenderedSurfaceDirtyCount();
        if (totalSurface < threshold) {
            return false;
        }
        if (maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return true;
        }
        return residency.hasUnrenderedSurfaceDirtyWithinAtLeast(
                camSecX, camSecZ, maxStreamingDistanceSections, threshold);
    }

    /**
     * Returns the number of unrendered visible surface {@code STATE_DIRTY} sections within
     * streaming range.
     */
    public int inRangeUnrenderedSurfaceDirtyCount() {
        int totalSurface = residency.unrenderedSurfaceDirtyCount();
        if (totalSurface == 0 || maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return totalSurface;
        }
        long ver = residency.dirtyVersion();
        if (ver == cachedSurfaceCountVersion
                && camSecX == cachedSurfaceCamX
                && camSecZ == cachedSurfaceCamZ
                && maxStreamingDistanceSections == cachedSurfaceMaxDist) {
            return cachedInRangeUnrenderedSurface;
        }
        int inRange =
                residency.countUnrenderedSurfaceDirtyWithinChebyshevXz(
                        camSecX, camSecZ, maxStreamingDistanceSections);
        cachedSurfaceCountVersion = ver;
        cachedSurfaceCamX = camSecX;
        cachedSurfaceCamZ = camSecZ;
        cachedSurfaceMaxDist = maxStreamingDistanceSections;
        cachedInRangeUnrenderedSurface = inRange;
        return inRange;
    }

    /**
     * Short-circuiting check for whether any {@code STATE_DIRTY} section lies within streaming
     * range.
     */
    public boolean hasInRangeDirty() {
        int totalDirty = residency.dirtyCount();
        if (totalDirty == 0) {
            return false;
        }
        if (maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return true;
        }
        long ver = residency.dirtyVersion();
        if (ver == cachedHasInRangeVersion
                && camSecX == cachedHasInRangeCamX
                && camSecZ == cachedHasInRangeCamZ
                && maxStreamingDistanceSections == cachedHasInRangeMaxDist) {
            return cachedHasInRangeDirty;
        }
        boolean found =
                residency.hasDirtyWithinChebyshevXz(camSecX, camSecZ, maxStreamingDistanceSections);
        cachedHasInRangeVersion = ver;
        cachedHasInRangeCamX = camSecX;
        cachedHasInRangeCamZ = camSecZ;
        cachedHasInRangeMaxDist = maxStreamingDistanceSections;
        cachedHasInRangeDirty = found;
        return found;
    }

    /**
     * Returns {@code true} iff at least {@code threshold} {@code STATE_DIRTY} sections lie within
     * {@code maxStreamingDistanceSections} (early-exit).
     */
    public boolean hasInRangeDirtyAtLeast(int threshold) {
        if (threshold <= 0) {
            return true;
        }
        int totalDirty = residency.dirtyCount();
        if (totalDirty < threshold) {
            return false;
        }
        if (maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return true;
        }
        return residency.hasDirtyWithinChebyshevXzAtLeast(
                camSecX, camSecZ, maxStreamingDistanceSections, threshold);
    }

    /**
     * Returns the number of {@code STATE_DIRTY} sections currently within {@code
     * maxStreamingDistanceSections}.
     */
    public int inRangeDirtyCount() {
        int totalDirty = residency.dirtyCount();
        if (totalDirty == 0 || maxStreamingDistanceSections == Integer.MAX_VALUE) {
            return totalDirty;
        }
        long ver = residency.dirtyVersion();
        if (ver == cachedDirtyCountVersion
                && camSecX == cachedDirtyCamX
                && camSecZ == cachedDirtyCamZ
                && maxStreamingDistanceSections == cachedDirtyMaxDist) {
            return cachedInRangeDirty;
        }
        int inRange =
                residency.countDirtyWithinChebyshevXz(
                        camSecX, camSecZ, maxStreamingDistanceSections);
        cachedDirtyCountVersion = ver;
        cachedDirtyCamX = camSecX;
        cachedDirtyCamZ = camSecZ;
        cachedDirtyMaxDist = maxStreamingDistanceSections;
        cachedInRangeDirty = inRange;
        return inRange;
    }

    /** Returns the latest recorded camera angular velocity in degrees per second. */
    public double angularVelocityDegPerSec() {
        return angularVelocityDegPerSec;
    }

    /** Returns {@code true} when the camera sits beneath the solid surface column top. */
    public boolean isCameraSubterranean() {
        return cameraSubterranean;
    }

    /**
     * Readmits up to {@code maxCount} pressure-evicted sections once arena pressure falls below
     * 75%.
     */
    public int readmitPressureEvicted(int maxCount) {
        return residency.readmitPressureEvicted(null, maxCount);
    }

    /**
     * Readmits up to {@code maxCount} pressure-evicted sections matching {@code predicate} (e.g.,
     * in-frustum first).
     */
    public int readmitPressureEvicted(LongPredicate predicate, int maxCount) {
        return residency.readmitPressureEvicted(predicate, maxCount);
    }

    /** Updates camera position, frame delta time, and optional Clipmap ring radii (in blocks). */
    public void updateCamera(
            double camX,
            double camY,
            double camZ,
            double dtSeconds,
            float[] clipmapRingRadiiBlocks) {
        boolean hadCam = this.hasCameraPosition;
        int prevSecX = this.camSecX;
        int prevSecZ = this.camSecZ;
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        this.camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        this.camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        this.hasCameraPosition = true;
        if (residency.hasHighPriorityDirty()
                && (!hadCam || prevSecX != this.camSecX || prevSecZ != this.camSecZ)) {
            residency.demoteFarHighPriorityDirty(
                    this.camSecX, this.camSecZ, HIGH_PRIO_DEMOTE_RADIUS_SECTIONS);
        }
        int camColTopSy = residency.columnTopSectionY(this.camSecX, this.camSecZ);
        this.cameraSubterranean =
                camColTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        && this.camSecY < camColTopSy - 1;
        velocityPredictor.update(camX, camY, camZ, dtSeconds);
        if (clipmapRingRadiiBlocks != null && clipmapRingRadiiBlocks.length >= 4) {
            this.lodRingRadiiBlocks = clipmapRingRadiiBlocks;
        }
        reconcileResidentLodsIfMoved();
    }

    /**
     * Re-queues settled sections whose hysteresis-guarded Clipmap target LOD changed after camera
     * motion or ring resize.
     */
    public int reconcileResidentLodsIfMoved() {
        float currentR0 =
                lodRingRadiiBlocks != null && lodRingRadiiBlocks.length > 0
                        ? lodRingRadiiBlocks[0]
                        : 0.0f;
        boolean ringsChanged =
                Float.isNaN(lastReconcileR0) || Math.abs(currentR0 - lastReconcileR0) > 1.0f;
        boolean movedEnough = Double.isNaN(lastReconcileCamX);
        if (!movedEnough) {
            double dx = camX - lastReconcileCamX;
            double dy = camY - lastReconcileCamY;
            double dz = camZ - lastReconcileCamZ;
            movedEnough = (dx * dx + dy * dy + dz * dz) >= 64.0;
        }
        int retentionPromoted = 0;
        if (residency.hasRetentionEvicted()) {
            boolean movedFromPrev =
                    Double.isNaN(prevRetentionSeenCamX)
                            || camX != prevRetentionSeenCamX
                            || camZ != prevRetentionSeenCamZ;
            prevRetentionSeenCamX = camX;
            prevRetentionSeenCamZ = camZ;
            if (movedFromPrev) {
                retentionReconcileMovedSinceRun = true;
            }
            boolean strideMoved = Double.isNaN(lastRetentionReconcileCamX);
            if (!strideMoved) {
                double rdx = camX - lastRetentionReconcileCamX;
                double rdz = camZ - lastRetentionReconcileCamZ;
                strideMoved = (rdx * rdx + rdz * rdz) >= 1.0;
            }
            boolean stopFlush = !movedFromPrev && retentionReconcileMovedSinceRun;
            if (ringsChanged || strideMoved || stopFlush) {
                lastRetentionReconcileCamX = camX;
                lastRetentionReconcileCamZ = camZ;
                retentionReconcileMovedSinceRun = false;
                retentionPromoted = residency.reDirtyRetentionEvicted(lodReconcilePredicate);
            }
        }
        if (!ringsChanged && !movedEnough) {
            return retentionPromoted
                    + (pendingReconcileTableSlots > 0 ? stepPendingLodReconcile() : 0);
        }
        lastReconcileCamX = camX;
        lastReconcileCamY = camY;
        lastReconcileCamZ = camZ;
        lastReconcileR0 = currentR0;
        if (residency.residentCount() <= FULL_RECONCILE_IMMEDIATE_RESIDENTS) {
            pendingReconcileTableSlots = 0;
            return retentionPromoted + residency.reDirtyMismatchedLods(lodReconcilePredicate);
        }
        pendingReconcileTableSlots =
                Math.max(pendingReconcileTableSlots, residency.tableCapacity());
        return retentionPromoted + stepPendingLodReconcile();
    }

    /**
     * Schedules an incremental time-sliced LOD reconciliation sweep across large residency tables.
     */
    public int scheduleIncrementalLodReconcile() {
        if (residency.residentCount() <= FULL_RECONCILE_IMMEDIATE_RESIDENTS) {
            pendingReconcileTableSlots = 0;
            return residency.reDirtyMismatchedLods(lodReconcilePredicate);
        }
        pendingReconcileTableSlots =
                Math.max(pendingReconcileTableSlots, residency.tableCapacity());
        return stepPendingLodReconcile();
    }

    private int stepPendingLodReconcile() {
        int requeued =
                residency.reDirtyMismatchedLodsBounded(
                        lodReconcilePredicate,
                        INCREMENTAL_RECONCILE_TABLE_SLOTS_PER_FRAME,
                        INCREMENTAL_RECONCILE_RESIDENTS_PER_FRAME,
                        reconcileScannedScratch);
        int scanned = reconcileScannedScratch[0];
        pendingReconcileTableSlots =
                scanned > 0 ? Math.max(0, pendingReconcileTableSlots - scanned) : 0;
        return requeued;
    }

    /**
     * Forces immediate full LOD reconciliation (e.g., on unfreeze or synchronous policy
     * verification).
     */
    public int forceReconcileResidentLods() {
        pendingReconcileTableSlots = 0;
        return residency.reDirtyMismatchedLods(lodReconcilePredicate);
    }

    private boolean needsLodTransition(long key, byte residentLod, boolean isEmpty) {
        int sx = PackedNodeKey.originSectionX(key);
        int sy = PackedNodeKey.originSectionY(key);
        int sz = PackedNodeKey.originSectionZ(key);
        int current = residentLod & 0x7;
        int target = currentTargetLodForSection(sx, sy, sz, current) & 0x7;
        return isEmpty ? (target < current) : (target != current);
    }

    private byte currentTargetLodWithColumnTop(
            int sx, int sy, int sz, int currentLod, int colTopSy) {
        double dx = (sx << 4) + 8.0 - camX;
        double dz = (sz << 4) + 8.0 - camZ;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        if (cameraSubterranean) {
            double dySub = (sy << 4) + 8.0 - camY;
            double subDist = Math.sqrt(dx * dx + dySub * dySub + dz * dz);
            if (subDist <= UNDERGROUND_MIN_LOD0_RADIUS_BLOCKS) {
                return 0;
            }
            return selectTargetLod(horizDist, subDist, currentLod);
        }
        int refSy =
                (colTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y && sy <= colTopSy)
                        ? colTopSy
                        : sy;
        double dy = (refSy << 4) + 8.0 - camY;
        byte lod = selectTargetLod(horizDist, Math.sqrt(dx * dx + dy * dy + dz * dz), currentLod);
        if (lod > 0) {
            ColumnLod1BackedPredicate backedPred = this.columnLod1BackedPredicate;
            if (backedPred != null) {
                float[] radii = this.lodRingRadiiBlocks;
                int maxCornerCheb =
                        (radii != null && radii.length > 0 && radii[0] > 0.0f)
                                ? (int) Math.ceil(radii[0] / 16.0)
                                : 12;
                int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
                if (chebXz <= maxCornerCheb && !backedPred.isColumnBackedByLod1(sx, sz)) {
                    return 0;
                }
            }
        }
        return lod;
    }

    /**
     * Thread-safe live target LOD evaluation for section {@code (sx, sy, sz)} relative to current
     * camera.
     */
    public byte currentTargetLodForSection(int sx, int sy, int sz, int currentLod) {
        int colTopSy =
                cameraSubterranean
                        ? WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        : residency.columnTopSectionY(sx, sz);
        return currentTargetLodWithColumnTop(sx, sy, sz, currentLod, colTopSy);
    }

    public void onChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        residency.markChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    public void setColumnTopSectionY(int chunkX, int chunkZ, int topSecY) {
        residency.setColumnTopSectionY(chunkX, chunkZ, topSecY);
    }

    public void clearColumnTopSectionY(int chunkX, int chunkZ) {
        residency.clearColumnTopSectionY(chunkX, chunkZ);
    }

    public int onChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        return residency.markChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }

    public long onSectionDirty(int sx, int sy, int sz, int dirtyFlags) {
        return residency.markSectionDirty(sx, sy, sz, dirtyFlags);
    }

    public boolean onTrackedSectionDirty(int sx, int sy, int sz, int dirtyFlags) {
        return residency.markDirtyIfTracked(sx, sy, sz, dirtyFlags);
    }

    public void onSectionRangeDirty(
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int dirtyFlags) {
        for (int sy = minY; sy <= maxY; sy++)
            for (int sz = minZ; sz <= maxZ; sz++)
                for (int sx = minX; sx <= maxX; sx++)
                    residency.markSectionDirty(sx, sy, sz, dirtyFlags);
    }

    public boolean onSectionCompleted(
            long sectionKey, long epoch, long generation, byte lod, boolean empty) {
        return residency.markCompleted(sectionKey, epoch, generation, lod, empty);
    }

    public boolean onSectionUploadOutcome(
            int sx, int sy, int sz, byte lod, boolean uploaded, boolean empty) {
        return residency.markUploadOutcome(
                PackedNodeKey.packLod0(sx, sy, sz), lod, uploaded, empty);
    }

    public boolean onSectionUploadOutcome(
            int sx,
            int sy,
            int sz,
            byte lod,
            SectionSourceKind sourceKind,
            boolean uploaded,
            boolean empty) {
        return residency.markUploadOutcome(
                PackedNodeKey.packLod0(sx, sy, sz), lod, sourceKind, uploaded, empty);
    }

    public boolean onSectionDropped(int sx, int sy, int sz) {
        return residency.markInFlightBackToDirty(
                PackedNodeKey.packLod0(sx, sy, sz), WorldSectionResidencyTable.DIRTY_GEO);
    }

    public boolean onSectionCancelled(
            long nodeKey, long epoch, long generation, int restoredFlags) {
        return residency.markCancelled(nodeKey, epoch, generation, restoredFlags);
    }

    public boolean onArenaSectionEvicted(int sx, int sy, int sz) {
        return onArenaSectionEvicted(sx, sy, sz, true);
    }

    public boolean onArenaSectionEvicted(int sx, int sy, int sz, boolean pressureEviction) {
        long key = PackedNodeKey.packLod0(sx, sy, sz);
        return pressureEviction
                ? residency.markEvictedFromArena(key)
                : residency.markRetentionEvictedFromArena(key);
    }

    /** Resets residency and flight velocity predictor on world/dimension switch. */
    public long onWorldReset() {
        velocityPredictor.reset();
        hasCameraPosition = false;
        hasFrustumPlanes = false;
        hasCamForward = false;
        cameraSubterranean = false;
        angularVelocityDegPerSec = 0.0;
        lastReconcileCamX = Double.NaN;
        lastReconcileCamY = Double.NaN;
        lastReconcileCamZ = Double.NaN;
        lastReconcileR0 = Float.NaN;
        pendingReconcileTableSlots = 0;
        lastRetentionReconcileCamX = Double.NaN;
        lastRetentionReconcileCamZ = Double.NaN;
        prevRetentionSeenCamX = Double.NaN;
        prevRetentionSeenCamZ = Double.NaN;
        retentionReconcileMovedSinceRun = false;
        return residency.resetWorld();
    }

    /**
     * Selects up to {@code maxCount} highest-priority dirty sections, transitions them to {@code
     * IN_FLIGHT}, and writes their packed keys, target LODs, dirty flags, and generations into
     * caller-provided primitive arrays with zero per-frame heap allocations.
     *
     * @return number of sections selected and transitioned to {@code IN_FLIGHT}
     */
    public int pollNextBatch(
            int maxCount,
            long[] outKeys,
            byte[] outTargetLods,
            int[] outDirtyFlags,
            long[] outGenerations) {
        return pollNextBatch(maxCount, outKeys, outTargetLods, outDirtyFlags, outGenerations, 0L);
    }

    /**
     * Entry-bounded radial batch selector with per-outer-ring rolling slices ({@code
     * scanBudgetNanos > 0} engages tighter warm per-ring slices without ever blindly aborting with
     * {@code 0} ready candidates; inner rings {@code 0..4} always scan in full).
     */
    public int pollNextBatch(
            int maxCount,
            long[] outKeys,
            byte[] outTargetLods,
            int[] outDirtyFlags,
            long[] outGenerations,
            long scanBudgetNanos) {
        Objects.requireNonNull(outKeys, "outKeys");
        Objects.requireNonNull(outTargetLods, "outTargetLods");
        Objects.requireNonNull(outDirtyFlags, "outDirtyFlags");
        Objects.requireNonNull(outGenerations, "outGenerations");

        int limit =
                Math.min(
                        Math.min(maxCount, MAX_POLL_BATCH),
                        Math.min(
                                Math.min(outKeys.length, outTargetLods.length),
                                Math.min(outDirtyFlags.length, outGenerations.length)));
        if (limit <= 0 || residency.dirtyCount() == 0) {
            return 0;
        }

        pollLimit = limit;
        pollSelected = 0;
        pollVisitedAfterFull = 0;
        boolean warmPaced = scanBudgetNanos > 0L || limit <= 16;
        pollMaxExtraAfterFull =
                warmPaced ? WARM_POLL_EXTRA_ENTRIES_AFTER_FULL : MAX_POLL_EXTRA_ENTRIES_AFTER_FULL;
        int perOuterRingCap =
                warmPaced ? WARM_MAX_ENTRIES_PER_OUTER_RING : BURST_MAX_ENTRIES_PER_OUTER_RING;
        int maxTotalOuterVisits =
                warmPaced ? WARM_MAX_TOTAL_OUTER_VISITS : BURST_MAX_TOTAL_OUTER_VISITS;
        pollWorstScore = Long.MIN_VALUE;
        pollWorstIdx = 0;
        pollFastFlight = velocityPredictor.speedBlocksPerSec() >= FAST_FLIGHT_SPEED_THRESHOLD;
        double leadSec = pollFastFlight ? 0.20 : 0.0;
        pollPredX = velocityPredictor.predictedX(camX, leadSec);
        pollPredZ = velocityPredictor.predictedZ(camZ, leadSec);
        pollDirX = velocityPredictor.dirX();
        pollDirZ = velocityPredictor.dirZ();
        double hDirLen = Math.sqrt(pollDirX * pollDirX + pollDirZ * pollDirZ);
        pollHasHorizDir = pollFastFlight && hDirLen > 1e-4;
        if (pollHasHorizDir) {
            pollHorizDirNormX = pollDirX / hDirLen;
            pollHorizDirNormZ = pollDirZ / hDirLen;
        }
        double hFwdLen = hasCamForward ? Math.sqrt(camFwdX * camFwdX + camFwdZ * camFwdZ) : 0.0;
        pollHasHorizFwd = hasCamForward && hFwdLen > 1e-4;
        if (pollHasHorizFwd) {
            pollHorizFwdNormX = camFwdX / hFwdLen;
            pollHorizFwdNormZ = camFwdZ / hFwdLen;
        }
        pollFastRotating = angularVelocityDegPerSec > FAST_ROTATION_DEG_PER_SEC_THRESHOLD;
        pollOutOfFrustumPenalty = pollFastRotating ? 25_000_000L : 8_000_000L;
        double leadDx = pollPredX - camX;
        double leadDz = pollPredZ - camZ;
        pollLeadDistBlocks = Math.sqrt(leadDx * leadDx + leadDz * leadDz);
        int camColTopSy = residency.columnTopSectionY(camSecX, camSecZ);
        pollCameraOnOrAboveSurface =
                camColTopSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        || camSecY >= camColTopSy - 1;
        if (hasFrustumPlanes) {
            prepareFoldedPollPlanes();
        }

        pollFallbackPass = false;
        if (cameraSubterranean) {
            residency.forEachDirtyRadialDirect(
                    camSecX,
                    camSecZ,
                    maxStreamingDistanceSections,
                    RadialDirtyBucketIndex.TIER_ALL,
                    true,
                    ringStopPredicate,
                    outerEntryStopPredicate,
                    perOuterRingCap,
                    maxTotalOuterVisits,
                    this);
        } else {
            // Above ground: drain Tier-0 (visible surface & unclassified geometry) across all rings
            // first
            // so outer-ring surface sections never starve behind inner-ring caves or resident
            // DIRTY_LIGHT updates.
            residency.forEachDirtyRadialDirect(
                    camSecX,
                    camSecZ,
                    maxStreamingDistanceSections,
                    RadialDirtyBucketIndex.TIER_SURFACE,
                    true,
                    ringStopPredicate,
                    outerEntryStopPredicate,
                    perOuterRingCap,
                    maxTotalOuterVisits,
                    this);
            if (pollSelected < pollLimit || !isBatchAllInFrustumSurface()) {
                pollVisitedAfterFull = 0;
                residency.forEachDirtyRadialDirect(
                        camSecX,
                        camSecZ,
                        maxStreamingDistanceSections,
                        RadialDirtyBucketIndex.TIER_SUBSURFACE,
                        false,
                        ringStopPredicate,
                        outerEntryStopPredicate,
                        perOuterRingCap,
                        maxTotalOuterVisits,
                        this);
            }
        }

        // Zero-starvation fallback: if dense surface-gated outer slices yielded fewer than
        // min(limit, 4)
        // ready sections, continue a bounded sequential scan from the per-ring cursors without
        // stalling RT.
        int fallbackTarget = Math.min(limit, 4);
        if (pollSelected < fallbackTarget) {
            int fallbackMaxOuter =
                    warmPaced ? WARM_FALLBACK_MAX_OUTER_VISITS : BURST_FALLBACK_MAX_OUTER_VISITS;
            pollFallbackMinSelected = fallbackTarget;
            pollFallbackPass = true;
            try {
                if (cameraSubterranean) {
                    residency.forEachDirtyRadialDirect(
                            camSecX,
                            camSecZ,
                            maxStreamingDistanceSections,
                            RadialDirtyBucketIndex.TIER_ALL,
                            false,
                            null,
                            fallbackEntryStopPredicate,
                            0,
                            fallbackMaxOuter,
                            this);
                } else {
                    residency.forEachDirtyRadialDirect(
                            camSecX,
                            camSecZ,
                            maxStreamingDistanceSections,
                            RadialDirtyBucketIndex.TIER_SURFACE,
                            false,
                            null,
                            fallbackEntryStopPredicate,
                            0,
                            fallbackMaxOuter,
                            this);
                    if (pollSelected < fallbackTarget) {
                        residency.forEachDirtyRadialDirect(
                                camSecX,
                                camSecZ,
                                maxStreamingDistanceSections,
                                RadialDirtyBucketIndex.TIER_SUBSURFACE,
                                false,
                                null,
                                fallbackEntryStopPredicate,
                                0,
                                fallbackMaxOuter,
                                this);
                    }
                }
            } finally {
                pollFallbackPass = false;
            }
        }

        int count = pollSelected;
        for (int i = 1; i < count; i++) {
            long sk = bestScores[i];
            long kk = bestKeys[i];
            int slk = bestSlots[i];
            byte lk = bestLods[i];
            int fk = bestFlags[i];
            int j = i - 1;
            while (j >= 0 && bestScores[j] > sk) {
                bestScores[j + 1] = bestScores[j];
                bestKeys[j + 1] = bestKeys[j];
                bestSlots[j + 1] = bestSlots[j];
                bestLods[j + 1] = bestLods[j];
                bestFlags[j + 1] = bestFlags[j];
                j--;
            }
            bestScores[j + 1] = sk;
            bestKeys[j + 1] = kk;
            bestSlots[j + 1] = slk;
            bestLods[j + 1] = lk;
            bestFlags[j + 1] = fk;
        }

        int emitted = 0;
        for (int i = 0; i < count; i++) {
            long gen = residency.markInFlightAtSlotNoDrain(bestSlots[i], bestKeys[i], bestLods[i]);
            if (gen >= 0L) {
                outKeys[emitted] = bestKeys[i];
                outTargetLods[emitted] = bestLods[i];
                outDirtyFlags[emitted] = bestFlags[i];
                outGenerations[emitted] = gen;
                emitted++;
            }
        }
        return emitted;
    }

    /** Selects target Clipmap LOD {@code [0..3]} from 3D Euclidean camera distance in blocks. */
    public byte selectTargetLod(double dist3dBlocks) {
        return selectTargetLod(dist3dBlocks, -1);
    }

    /**
     * Selects target Clipmap LOD {@code [0..3]} using the bound {@link LodRingSelector} when
     * present (enforcing cylindrical {@code R0_xz} and {@code >= 2}-chunk hysteresis).
     */
    public byte selectTargetLod(double dist3dBlocks, int currentLod) {
        return selectTargetLod(dist3dBlocks, dist3dBlocks, currentLod);
    }

    /**
     * Selects target Clipmap LOD {@code [0..4]} from horizontal XZ distance and 3D distance in
     * blocks.
     */
    public byte selectTargetLod(double horizDistBlocks, double dist3dBlocks, int currentLod) {
        LodRingSelector selector = lodRingSelector;
        if (selector != null) {
            return (byte)
                    Math.clamp(
                            selector.selectLodWithHysteresis(
                                    horizDistBlocks, dist3dBlocks, currentLod),
                            0,
                            4);
        }
        if (horizDistBlocks <= lodRingRadiiBlocks[0]) {
            return 0;
        }
        int maxFallback = Math.min(4, lodRingRadiiBlocks.length - 1);
        for (int lod = 1; lod < maxFallback; lod++) {
            if (horizDistBlocks <= lodRingRadiiBlocks[lod]) {
                return (byte) lod;
            }
        }
        return (byte) maxFallback;
    }

    private boolean isBatchAllInFrustumSurface() {
        return pollWorstScore < (10_000_000L + SUBSURFACE_CAVE_PENALTY);
    }

    private boolean shouldStopWithinOuterRing() {
        if (pollSelected < pollLimit) {
            return false;
        }
        if (isBatchAllInFrustumSurface()) {
            return pollVisitedAfterFull >= pollMaxExtraAfterFull;
        }
        return pollVisitedAfterFull >= MAX_OOF_SEARCH_EXTRA_ENTRIES;
    }

    private boolean shouldStopFallbackScan() {
        return pollSelected >= pollFallbackMinSelected;
    }

    private boolean canStopBeforeRing(int nextChebRing) {
        if (pollSelected < pollLimit || nextChebRing <= IMMEDIATE_EDIT_RADIUS_SECTIONS) {
            return false;
        }
        if (!isBatchAllInFrustumSurface()) {
            return pollVisitedAfterFull >= MAX_OOF_SEARCH_EXTRA_ENTRIES;
        }
        if (pollVisitedAfterFull >= pollMaxExtraAfterFull) {
            return true;
        }
        double minHorizDist = Math.max(0.0, nextChebRing * 16.0 - 8.0 - pollLeadDistBlocks);
        long minRingScore = 10_000_000L + Math.min(4_000_000L, (long) (minHorizDist * 64.0 * 0.55));
        return pollWorstScore <= minRingScore;
    }

    void visitDirtyFromTable(
            int slotIdx, long key, int flags, byte residentLod, boolean hasGpuSlot) {
        if (pollSelected >= pollLimit) {
            pollVisitedAfterFull++;
        }
        int sx = PackedNodeKey.originSectionX(key);
        int sy = PackedNodeKey.originSectionY(key);
        int sz = PackedNodeKey.originSectionZ(key);
        int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
        if (chebXz > maxStreamingDistanceSections) {
            return;
        }
        if (pollFallbackPass) {
            if ((flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0
                    || chebXz <= WorldSectionResidencyTable.STRICT_INNER_RADIAL_RINGS) {
                return;
            }
            for (int k = 0; k < pollSelected; k++) {
                if (bestKeys[k] == key) {
                    return;
                }
            }
        }
        double centerX = (sx << 4) + 8.0;
        double centerY = (sy << 4) + 8.0;
        double centerZ = (sz << 4) + 8.0;

        boolean highPrio = (flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
        boolean lightOnlyResident =
                hasGpuSlot && (flags & ~WorldSectionResidencyTable.DIRTY_LIGHT) == 0;
        int chebCam = Math.max(chebXz, Math.abs(sy - camSecY));
        boolean immediate =
                highPrio || (!lightOnlyResident && chebCam <= IMMEDIATE_EDIT_RADIUS_SECTIONS);

        // Exact branch-and-bound lower-bound prune BEFORE frustum/colTopSy/hasGpuSlot/targetLod!
        boolean inFrustumKnown = false;
        boolean inFrustumVal = true;
        if (pollSelected == pollLimit && !immediate) {
            long worstAboveBase = pollWorstScore - 10_000_000L;
            if (worstAboveBase <= 0L) {
                return;
            }
            double dxF = centerX - pollPredX;
            double dzF = centerZ - pollPredZ;
            double horizDistSq = dxF * dxF + dzF * dzF;
            if (worstAboveBase < pollOutOfFrustumPenalty) {
                // Entire top-K is already in-frustum: reject out-of-frustum or radially-far
                // sections early.
                double maxDist = (worstAboveBase / (64.0 * 0.55)) + 1.0;
                if (horizDistSq >= maxDist * maxDist) {
                    return;
                }
                if (hasFrustumPlanes) {
                    inFrustumKnown = true;
                    inFrustumVal = intersectsPollSection(sx, sy, sz);
                    if (!inFrustumVal) {
                        return;
                    }
                }
            } else {
                long oofRadialBudget = worstAboveBase - pollOutOfFrustumPenalty;
                double maxOofDist = (oofRadialBudget / (64.0 * 0.55)) + 1.0;
                if (horizDistSq >= maxOofDist * maxOofDist && hasFrustumPlanes) {
                    inFrustumKnown = true;
                    inFrustumVal = intersectsPollSection(sx, sy, sz);
                    if (!inFrustumVal) {
                        return;
                    }
                }
            }
        }

        // Evaluate column top early so deep subsurface caves (sy < colTopSy - 2) never preempt
        // visible surface/cliff terrain in outer rings when flying above ground!
        int colTopSy =
                cameraSubterranean
                        ? WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        : residency.columnTopSectionY(sx, sz);
        boolean subsurfaceDeprioritized =
                pollCameraOnOrAboveSurface
                        && !immediate
                        && chebXz > IMMEDIATE_EDIT_RADIUS_SECTIONS
                        && colTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                        && sy < colTopSy - 2;
        long score =
                computePriorityScore(
                        sx,
                        sy,
                        sz,
                        centerX,
                        centerY,
                        centerZ,
                        immediate,
                        lightOnlyResident,
                        subsurfaceDeprioritized,
                        inFrustumKnown,
                        inFrustumVal);
        if (pollSelected == pollLimit && score >= pollWorstScore) {
            return;
        }

        // Only evaluate Surface-Before-Cave Gate and targetLod for top-K candidates!
        if (pollCameraOnOrAboveSurface
                && chebXz > IMMEDIATE_EDIT_RADIUS_SECTIONS
                && !highPrio
                && colTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                && sy < colTopSy - 1
                && residency.isColumnSurfaceCapPending(sx, sz, colTopSy)) {
            return;
        }

        int currentLodForHysteresis = hasGpuSlot ? (residentLod & 0x7) : -1;
        byte targetLod =
                currentTargetLodWithColumnTop(sx, sy, sz, currentLodForHysteresis, colTopSy);

        if (pollSelected < pollLimit) {
            int idx = pollSelected++;
            bestKeys[idx] = key;
            bestSlots[idx] = slotIdx;
            bestLods[idx] = targetLod;
            bestFlags[idx] = flags;
            bestScores[idx] = score;
            if (score > pollWorstScore) {
                pollWorstScore = score;
                pollWorstIdx = idx;
            }
        } else {
            bestKeys[pollWorstIdx] = key;
            bestSlots[pollWorstIdx] = slotIdx;
            bestLods[pollWorstIdx] = targetLod;
            bestFlags[pollWorstIdx] = flags;
            bestScores[pollWorstIdx] = score;
            long newWorst = Long.MIN_VALUE;
            int newWorstIdx = 0;
            for (int i = 0; i < pollLimit; i++) {
                if (bestScores[i] > newWorst) {
                    newWorst = bestScores[i];
                    newWorstIdx = i;
                }
            }
            pollWorstScore = newWorst;
            pollWorstIdx = newWorstIdx;
        }
    }

    private long computePriorityScore(
            int sx,
            int sy,
            int sz,
            double centerX,
            double centerY,
            double centerZ,
            boolean immediate,
            boolean lightOnlyResident,
            boolean subsurfaceDeprioritized,
            boolean inFrustumKnown,
            boolean inFrustumVal) {
        double dxCam = centerX - camX;
        double dzCam = centerZ - camZ;
        if (immediate) {
            double dyCam = centerY - camY;
            double dist3dCam = Math.sqrt(dxCam * dxCam + dyCam * dyCam + dzCam * dzCam);
            return Math.min(1_000_000L, (long) (dist3dCam * 16.0));
        }

        double dxFocus = centerX - pollPredX;
        double dzFocus = centerZ - pollPredZ;
        double horizDist = Math.sqrt(dxFocus * dxFocus + dzFocus * dzFocus);
        long topDownBias = (long) Math.clamp(32 - sy, 0, 64) * 8L;
        double directionalWeight = 1.0;

        boolean inFrustum =
                inFrustumKnown
                        ? inFrustumVal
                        : (!hasFrustumPlanes || intersectsPollSection(sx, sy, sz));
        if (pollFastRotating && hasCamForward) {
            double dyCam = centerY - camY;
            double dist3dCam = Math.sqrt(dxCam * dxCam + dyCam * dyCam + dzCam * dzCam);
            if (dist3dCam > 1.0) {
                double lookCos = (dxCam * camFwdX + dyCam * camFwdY + dzCam * camFwdZ) / dist3dCam;
                if (lookCos > 0.15) {
                    directionalWeight = Math.min(directionalWeight, 1.0 - 0.35 * lookCos);
                }
            }
        }
        if (pollHasHorizDir && horizDist > 1.0) {
            double cosHoriz =
                    (dxFocus * pollHorizDirNormX + dzFocus * pollHorizDirNormZ) / horizDist;
            directionalWeight = Math.min(directionalWeight, 1.0 - 0.30 * cosHoriz);
        } else if (!pollFastFlight && pollHasHorizFwd && horizDist > 1.0) {
            double cosLook = (dxCam * pollHorizFwdNormX + dzCam * pollHorizFwdNormZ) / horizDist;
            directionalWeight = 1.0 - 0.20 * cosLook;
        }

        long radialScore =
                Math.min(
                                4_000_000L,
                                (long)
                                        (horizDist
                                                * 64.0
                                                * Math.clamp(directionalWeight, 0.55, 1.45)))
                        + topDownBias
                        + (subsurfaceDeprioritized ? SUBSURFACE_CAVE_PENALTY : 0L)
                        + (lightOnlyResident ? LIGHT_ONLY_RESIDENT_PENALTY : 0L);
        return 10_000_000L + (inFrustum ? 0L : pollOutOfFrustumPenalty) + radialScore;
    }

    private void prepareFoldedPollPlanes() {
        float camFracX = (float) (camX - ((long) camSecX << 4));
        float camFracY = (float) (camY - ((long) camSecY << 4));
        float camFracZ = (float) (camZ - ((long) camSecZ << 4));
        float[] src = this.frustumPlanes;
        float[] dst = this.pollFoldedPlanes;
        for (int p = 0; p < 6; p++) {
            int b = p << 2;
            float nx = src[b];
            float ny = src[b + 1];
            float nz = src[b + 2];
            float d =
                    src[b + 3]
                            + (nx > 0.0f ? nx * 16.0f : 0.0f)
                            + (ny > 0.0f ? ny * 16.0f : 0.0f)
                            + (nz > 0.0f ? nz * 16.0f : 0.0f)
                            - nx * camFracX
                            - ny * camFracY
                            - nz * camFracZ;
            dst[b] = nx * 16.0f;
            dst[b + 1] = ny * 16.0f;
            dst[b + 2] = nz * 16.0f;
            dst[b + 3] = d;
        }
    }

    private boolean intersectsPollSection(int sx, int sy, int sz) {
        float fx = (float) (sx - camSecX);
        float fy = (float) (sy - camSecY);
        float fz = (float) (sz - camSecZ);
        float[] p = this.pollFoldedPlanes;
        if (Math.fma(p[0], fx, Math.fma(p[1], fy, Math.fma(p[2], fz, p[3]))) < 0.0f) return false;
        if (Math.fma(p[4], fx, Math.fma(p[5], fy, Math.fma(p[6], fz, p[7]))) < 0.0f) return false;
        if (Math.fma(p[8], fx, Math.fma(p[9], fy, Math.fma(p[10], fz, p[11]))) < 0.0f) return false;
        if (Math.fma(p[12], fx, Math.fma(p[13], fy, Math.fma(p[14], fz, p[15]))) < 0.0f)
            return false;
        if (Math.fma(p[16], fx, Math.fma(p[17], fy, Math.fma(p[18], fz, p[19]))) < 0.0f)
            return false;
        return Math.fma(p[20], fx, Math.fma(p[21], fy, Math.fma(p[22], fz, p[23]))) >= 0.0f;
    }
}
