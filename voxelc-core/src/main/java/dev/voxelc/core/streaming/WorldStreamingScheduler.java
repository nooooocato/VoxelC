package dev.voxelc.core.streaming;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import java.util.Objects;

/**
 * Authoritative event-driven world streaming scheduler backed by {@link WorldSectionResidencyTable}
 * and {@link VelocityPredictor} ({@code FR-4}).
 *
 * <p>Holds strictly 55-bit {@link NodeKey} coordinates (zero retained {@code RenderSectionRegion}
 * objects) and acts as the sole job producer into downstream compilation queues.
 */
public final class WorldStreamingScheduler {

    /** Speed threshold (blocks/sec) above which Coarse-Before-Fine flight scheduling engages. */
    public static final double FAST_FLIGHT_SPEED_THRESHOLD = 12.0;

    /** Angular velocity threshold (deg/sec) above which frustum-sweep rotational priority engages. */
    public static final double FAST_ROTATION_DEG_PER_SEC_THRESHOLD = 30.0;

    /** Near-camera Chebyshev radius (in sections) unconditionally promoted to immediate tier. */
    public static final int IMMEDIATE_EDIT_RADIUS_SECTIONS = 2;

    /** Minimum full-detail {@code LOD 0} radius (in blocks) around an underground / spectator camera. */
    public static final double UNDERGROUND_MIN_LOD0_RADIUS_BLOCKS = 192.0;

    /** Maximum batch size supported by internal zero-allocation selection scratch arrays. */
    public static final int MAX_POLL_BATCH = 64;

    /** Hysteresis-aware Clipmap LOD selector callback (decouples {@code core.streaming} from {@code core.lod}). */
    @FunctionalInterface
    public interface LodRingSelector {
        int selectLodWithHysteresis(double horizDistBlocks, double dist3dBlocks, int currentLod);
    }

    /** Producer sink receiving horizon / unload jobs strictly through this scheduler. */
    @FunctionalInterface
    public interface JobProducerSink {
        boolean enqueueHorizonJob(long nodeKey, byte lodLevel, SectionSourceKind sourceKind, long compileStartNanos);
    }

    /** Adapter-bound payload sink used when submitting packed horizon tasks through this scheduler. */
    @FunctionalInterface
    public interface HorizonTaskSink {
        boolean dispatch(
                long nodeKey,
                byte lodLevel,
                SectionSourceKind sourceKind,
                long compileStartNanos,
                Object payloadTask);
    }

    private final WorldSectionResidencyTable residency;
    private final VelocityPredictor velocityPredictor;
    private final FocalZoomConeScheduler focalZoomConeScheduler = new FocalZoomConeScheduler();
    private LodRingSelector lodRingSelector;
    private JobProducerSink jobProducerSink;
    private HorizonTaskSink horizonTaskSink;
    private Object boundHorizonCoordinator;

    private volatile double camX;
    private volatile double camY;
    private volatile double camZ;
    private volatile int camSecX;
    private volatile int camSecY;
    private volatile int camSecZ;
    private volatile boolean cameraSubterranean;
    private volatile float[] lodRingRadiiBlocks = {192f, 384f, 768f, 1536f};
    private final float[] frustumPlanes = new float[SectionFrustumCuller.FRUSTUM_PLANE_FLOATS];
    private boolean hasFrustumPlanes;
    private double angularVelocityDegPerSec;
    private float camFwdX;
    private float camFwdY;
    private float camFwdZ;
    private boolean hasCamForward;
    private int maxStreamingDistanceSections = Integer.MAX_VALUE;
    private int countedInRangeDirty;
    private final WorldSectionResidencyTable.DirtyEntryVisitor inRangeDirtyCounter = this::countDirtyIfInRange;

    // Zero-allocation top-K selection scratch buffers and per-poll state (main thread only).
    private final long[] bestKeys = new long[MAX_POLL_BATCH];
    private final byte[] bestLods = new byte[MAX_POLL_BATCH];
    private final int[] bestFlags = new int[MAX_POLL_BATCH];
    private final long[] bestScores = new long[MAX_POLL_BATCH];

    private int pollLimit;
    private int pollSelected;
    private long pollWorstScore;
    private int pollWorstIdx;
    private boolean pollFastFlight;
    private double pollPredX;
    private double pollPredY;
    private double pollPredZ;
    private double pollDirX;
    private double pollDirY;
    private double pollDirZ;
    private double pollHorizDirNormX;
    private double pollHorizDirNormZ;
    private boolean pollHasHorizDir;
    private double pollHorizFwdNormX;
    private double pollHorizFwdNormZ;
    private boolean pollHasHorizFwd;
    private boolean pollFastRotating;
    private long pollOutOfFrustumPenalty;
    private boolean pollCameraOnOrAboveSurface;
    private final WorldSectionResidencyTable.DirtyEntryVisitor pollVisitor = this::visitDirtyForPoll;
    private final WorldSectionResidencyTable.ResidentLodPredicate lodReconcilePredicate = this::needsLodTransition;
    private double lastReconcileCamX = Double.NaN;
    private double lastReconcileCamY = Double.NaN;
    private double lastReconcileCamZ = Double.NaN;
    private float lastReconcileR0 = Float.NaN;

    public WorldStreamingScheduler() {
        this(new WorldSectionResidencyTable(), new VelocityPredictor());
    }

    public WorldStreamingScheduler(WorldSectionResidencyTable residency, JobProducerSink jobProducerSink) {
        this(residency, new VelocityPredictor());
        this.jobProducerSink = jobProducerSink;
    }

    public WorldStreamingScheduler(WorldSectionResidencyTable residency, VelocityPredictor velocityPredictor) {
        this.residency = Objects.requireNonNull(residency, "residency");
        this.velocityPredictor = Objects.requireNonNull(velocityPredictor, "velocityPredictor");
    }

    public WorldSectionResidencyTable residency() {
        return residency;
    }

    public VelocityPredictor velocityPredictor() {
        return velocityPredictor;
    }

    /** Returns the Band-2 Spyglass focal zoom cone scheduler owned by this streaming scheduler. */
    public FocalZoomConeScheduler focalZoomConeScheduler() {
        return focalZoomConeScheduler;
    }

    /** Updates optical Spyglass zoom cone parameters for Band-2 front-to-back refinement. */
    public void updateZoomViewState(
            int viewportHeightPx, float absProjM11, float lodFocalGain, double liveLod0RadiusBlocks) {
        updateZoomViewState(viewportHeightPx, absProjM11, lodFocalGain, liveLod0RadiusBlocks,
                true, FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD);
    }

    /** Updates optical Spyglass zoom cone parameters with explicit zoom-release gate and target-cone angle. */
    public void updateZoomViewState(
            int viewportHeightPx,
            float absProjM11,
            float lodFocalGain,
            double liveLod0RadiusBlocks,
            boolean zoomAllowed,
            double stage1ConeCosThreshold) {
        focalZoomConeScheduler.updateZoomView(
                camX, camY, camZ,
                camFwdX, camFwdY, camFwdZ,
                hasFrustumPlanes ? frustumPlanes : null,
                viewportHeightPx, absProjM11, lodFocalGain, liveLod0RadiusBlocks,
                zoomAllowed, stage1ConeCosThreshold);
    }

    /** Binds an optional scalar {@link JobProducerSink} for horizon dispatch. */
    public void setJobProducerSink(JobProducerSink sink) {
        this.jobProducerSink = sink;
    }

    /** Binds the adapter-level {@link HorizonTaskSink} backed by {@code TerrainCoordinator}. */
    public void setHorizonTaskSink(HorizonTaskSink sink) {
        setHorizonTaskSink(sink, sink);
    }

    /** Binds the adapter-level {@link HorizonTaskSink} along with an identity key for 0-alloc checks. */
    public void setHorizonTaskSink(HorizonTaskSink sink, Object coordinatorIdentity) {
        this.horizonTaskSink = sink;
        this.boundHorizonCoordinator = coordinatorIdentity;
    }

    /** Returns {@code true} if {@code horizonTaskSink} is already bound to {@code coordinatorIdentity}. */
    public boolean isHorizonCoordinatorBound(Object coordinatorIdentity) {
        return horizonTaskSink != null && boundHorizonCoordinator == coordinatorIdentity;
    }

    /** Single-producer submission path for horizon/unload section tasks without packed payload attachment. */
    public boolean submitHorizonJob(
            long nodeKey, byte lodLevel, SectionSourceKind sourceKind, long compileStartNanos) {
        return submitHorizonJob(nodeKey, lodLevel, sourceKind, compileStartNanos, null);
    }

    /** Single-producer submission path for horizon/unload section tasks into {@code TerrainCoordinator}. */
    public boolean submitHorizonJob(
            long nodeKey,
            byte lodLevel,
            SectionSourceKind sourceKind,
            long compileStartNanos,
            Object payloadTask) {
        Objects.requireNonNull(sourceKind, "sourceKind");
        if (horizonTaskSink != null && payloadTask != null) {
            return horizonTaskSink.dispatch(nodeKey, lodLevel, sourceKind, compileStartNanos, payloadTask);
        }
        if (jobProducerSink != null) {
            return jobProducerSink.enqueueHorizonJob(nodeKey, lodLevel, sourceKind, compileStartNanos);
        }
        return false;
    }

    /** Binds an authoritative hysteresis-guarded Clipmap LOD selector (e.g. {@code ClipmapLodManager::selectLodWithHysteresis}). */
    public void setLodRingSelector(LodRingSelector selector) {
        this.lodRingSelector = selector;
    }

    public long worldEpoch() {
        return residency.worldEpoch();
    }

    /** Updates camera frustum planes, forward direction, and angular velocity ({@code deg/s}) for streaming priority. */
    public void updateCameraViewState(
            float[] frustumPlanes,
            float fwdX,
            float fwdY,
            float fwdZ,
            double angularVelocityDegPerSec) {
        if (frustumPlanes != null && frustumPlanes.length >= SectionFrustumCuller.FRUSTUM_PLANE_FLOATS) {
            System.arraycopy(frustumPlanes, 0, this.frustumPlanes, 0, SectionFrustumCuller.FRUSTUM_PLANE_FLOATS);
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
        this.angularVelocityDegPerSec = Double.isFinite(angularVelocityDegPerSec)
                ? Math.max(0.0, angularVelocityDegPerSec) : 0.0;
    }

    /** Sets the maximum XZ Chebyshev distance (in chunks) eligible for streaming dispatch. */
    public void setMaxStreamingDistanceSections(int maxDistanceSections) {
        this.maxStreamingDistanceSections = maxDistanceSections > 0 ? maxDistanceSections : Integer.MAX_VALUE;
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

    /** Short-circuiting check for whether any {@code STATE_DIRTY} section lies within streaming range. */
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
        boolean found = residency.hasDirtyWithinChebyshevXz(camSecX, camSecZ, maxStreamingDistanceSections);
        cachedHasInRangeVersion = ver;
        cachedHasInRangeCamX = camSecX;
        cachedHasInRangeCamZ = camSecZ;
        cachedHasInRangeMaxDist = maxStreamingDistanceSections;
        cachedHasInRangeDirty = found;
        return found;
    }

    /** Returns the number of {@code STATE_DIRTY} sections currently within {@code maxStreamingDistanceSections}. */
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
        countedInRangeDirty = 0;
        residency.forEachDirty(inRangeDirtyCounter);
        cachedDirtyCountVersion = ver;
        cachedDirtyCamX = camSecX;
        cachedDirtyCamZ = camSecZ;
        cachedDirtyMaxDist = maxStreamingDistanceSections;
        cachedInRangeDirty = countedInRangeDirty;
        return countedInRangeDirty;
    }

    private void countDirtyIfInRange(long key, int flags, long gen, byte residentLod) {
        int sx = NodeKey.originSectionX(key);
        int sz = NodeKey.originSectionZ(key);
        if (Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ)) <= maxStreamingDistanceSections) {
            countedInRangeDirty++;
        }
    }

    /** Returns the latest recorded camera angular velocity in degrees per second. */
    public double angularVelocityDegPerSec() {
        return angularVelocityDegPerSec;
    }

    /** Readmits up to {@code maxCount} pressure-evicted sections once arena pressure falls below 75%. */
    public int readmitPressureEvicted(int maxCount) {
        return residency.readmitPressureEvicted(null, maxCount);
    }

    /** Readmits up to {@code maxCount} pressure-evicted sections matching {@code predicate} (e.g., in-frustum first). */
    public int readmitPressureEvicted(java.util.function.LongPredicate predicate, int maxCount) {
        return residency.readmitPressureEvicted(predicate, maxCount);
    }

    /** Updates camera position, frame delta time, and optional Clipmap ring radii (in blocks). */
    public void updateCamera(
            double camX, double camY, double camZ, double dtSeconds, float[] clipmapRingRadiiBlocks) {
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        this.camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        this.camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);
        int camColTopSy = residency.columnTopSectionY(this.camSecX, this.camSecZ);
        this.cameraSubterranean = camColTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                && this.camSecY < camColTopSy - 1;
        velocityPredictor.update(camX, camY, camZ, dtSeconds);
        if (clipmapRingRadiiBlocks != null && clipmapRingRadiiBlocks.length >= 4) {
            this.lodRingRadiiBlocks = clipmapRingRadiiBlocks;
        }
        reconcileResidentLodsIfMoved();
    }

    /** Re-queues settled sections whose hysteresis-guarded Clipmap target LOD changed after camera motion or ring resize. */
    public int reconcileResidentLodsIfMoved() {
        float currentR0 = lodRingRadiiBlocks != null && lodRingRadiiBlocks.length > 0 ? lodRingRadiiBlocks[0] : 0.0f;
        boolean ringsChanged = Float.isNaN(lastReconcileR0) || Math.abs(currentR0 - lastReconcileR0) > 1.0f;
        boolean movedEnough = Double.isNaN(lastReconcileCamX);
        if (!movedEnough) {
            double dx = camX - lastReconcileCamX;
            double dy = camY - lastReconcileCamY;
            double dz = camZ - lastReconcileCamZ;
            movedEnough = (dx * dx + dy * dy + dz * dz) >= 256.0;
        }
        if (!ringsChanged && !movedEnough) {
            return 0;
        }
        lastReconcileCamX = camX;
        lastReconcileCamY = camY;
        lastReconcileCamZ = camZ;
        lastReconcileR0 = currentR0;
        return residency.reDirtyMismatchedLods(lodReconcilePredicate);
    }

    private boolean needsLodTransition(long key, byte residentLod, boolean isEmpty) {
        int sx = NodeKey.originSectionX(key);
        int sy = NodeKey.originSectionY(key);
        int sz = NodeKey.originSectionZ(key);
        int current = residentLod & 0x7;
        int target = currentTargetLodForSection(sx, sy, sz, current) & 0x7;
        return isEmpty ? (target < current) : (target != current);
    }

    private byte currentTargetLodWithColumnTop(int sx, int sy, int sz, int currentLod, int colTopSy) {
        double dx = (sx << 4) + 8.0 - camX;
        double dz = (sz << 4) + 8.0 - camZ;
        double horizDist = Math.hypot(dx, dz);
        if (cameraSubterranean) {
            double dySub = (sy << 4) + 8.0 - camY;
            double subDist = Math.sqrt(dx * dx + dySub * dySub + dz * dz);
            if (subDist <= UNDERGROUND_MIN_LOD0_RADIUS_BLOCKS) {
                return 0;
            }
            return selectTargetLod(horizDist, subDist, currentLod);
        }
        int refSy = (colTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y && sy <= colTopSy) ? colTopSy : sy;
        double dy = (refSy << 4) + 8.0 - camY;
        return selectTargetLod(horizDist, Math.sqrt(dx * dx + dy * dy + dz * dz), currentLod);
    }

    /** Thread-safe live target LOD evaluation for section {@code (sx, sy, sz)} relative to current camera. */
    public byte currentTargetLodForSection(int sx, int sy, int sz, int currentLod) {
        int colTopSy = cameraSubterranean ? WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                : residency.columnTopSectionY(sx, sz);
        return currentTargetLodWithColumnTop(sx, sy, sz, currentLod, colTopSy);
    }

    public void onChunkColumnLoaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        residency.markChunkColumnLoaded(chunkX, chunkZ, minSecY, maxSecY);
    }
    public void setColumnTopSectionY(int chunkX, int chunkZ, int topSecY) { residency.setColumnTopSectionY(chunkX, chunkZ, topSecY); }
    public void clearColumnTopSectionY(int chunkX, int chunkZ) { residency.clearColumnTopSectionY(chunkX, chunkZ); }
    public int onChunkColumnUnloaded(int chunkX, int chunkZ, int minSecY, int maxSecY) {
        return residency.markChunkColumnUnloaded(chunkX, chunkZ, minSecY, maxSecY);
    }
    public long onSectionDirty(int sx, int sy, int sz, int dirtyFlags) { return residency.markSectionDirty(sx, sy, sz, dirtyFlags); }
    public boolean onTrackedSectionDirty(int sx, int sy, int sz, int dirtyFlags) {
        return residency.markDirtyIfTracked(sx, sy, sz, dirtyFlags);
    }
    public void onSectionRangeDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int dirtyFlags) {
        for (int sy = minY; sy <= maxY; sy++)
            for (int sz = minZ; sz <= maxZ; sz++)
                for (int sx = minX; sx <= maxX; sx++) residency.markSectionDirty(sx, sy, sz, dirtyFlags);
    }
    public boolean onSectionCompleted(long sectionKey, long epoch, long generation, byte lod, boolean empty) {
        return residency.markCompleted(sectionKey, epoch, generation, lod, empty);
    }
    public boolean onSectionUploadOutcome(int sx, int sy, int sz, byte lod, boolean uploaded, boolean empty) {
        return residency.markUploadOutcome(NodeKey.packLod0(sx, sy, sz), lod, uploaded, empty);
    }
    public boolean onSectionUploadOutcome(
            int sx, int sy, int sz, byte lod, SectionSourceKind sourceKind, boolean uploaded, boolean empty) {
        return residency.markUploadOutcome(NodeKey.packLod0(sx, sy, sz), lod, sourceKind, uploaded, empty);
    }
    public boolean onSectionDropped(int sx, int sy, int sz) {
        return residency.markInFlightBackToDirty(NodeKey.packLod0(sx, sy, sz), WorldSectionResidencyTable.DIRTY_GEO);
    }
    public boolean onSectionCancelled(long nodeKey, long epoch, long generation, int restoredFlags) {
        return residency.markCancelled(nodeKey, epoch, generation, restoredFlags);
    }
    public boolean onArenaSectionEvicted(int sx, int sy, int sz) {
        return residency.markEvictedFromArena(NodeKey.packLod0(sx, sy, sz));
    }

    /** Resets residency and flight velocity predictor on world/dimension switch. */
    public long onWorldReset() {
        velocityPredictor.reset();
        focalZoomConeScheduler.reset();
        hasFrustumPlanes = false;
        hasCamForward = false;
        cameraSubterranean = false;
        angularVelocityDegPerSec = 0.0;
        lastReconcileCamX = Double.NaN;
        lastReconcileCamY = Double.NaN;
        lastReconcileCamZ = Double.NaN;
        lastReconcileR0 = Float.NaN;
        return residency.resetWorld();
    }

    /**
     * Selects up to {@code maxCount} highest-priority dirty sections, transitions them to
     * {@code IN_FLIGHT}, and writes their packed keys, target LODs, dirty flags, and generations
     * into caller-provided primitive arrays with zero per-frame heap allocations.
     *
     * @return number of sections selected and transitioned to {@code IN_FLIGHT}
     */
    public int pollNextBatch(
            int maxCount,
            long[] outKeys,
            byte[] outTargetLods,
            int[] outDirtyFlags,
            long[] outGenerations
    ) {
        Objects.requireNonNull(outKeys, "outKeys");
        Objects.requireNonNull(outTargetLods, "outTargetLods");
        Objects.requireNonNull(outDirtyFlags, "outDirtyFlags");
        Objects.requireNonNull(outGenerations, "outGenerations");

        int limit = Math.min(Math.min(maxCount, MAX_POLL_BATCH),
                Math.min(Math.min(outKeys.length, outTargetLods.length),
                        Math.min(outDirtyFlags.length, outGenerations.length)));
        if (limit <= 0 || residency.dirtyCount() == 0) {
            return 0;
        }

        pollLimit = limit;
        pollSelected = 0;
        pollWorstScore = Long.MIN_VALUE;
        pollWorstIdx = 0;
        pollFastFlight = velocityPredictor.speedBlocksPerSec() >= FAST_FLIGHT_SPEED_THRESHOLD;
        double leadSec = pollFastFlight ? 0.20 : 0.0;
        pollPredX = velocityPredictor.predictedX(camX, leadSec);
        pollPredY = velocityPredictor.predictedY(camY, leadSec);
        pollPredZ = velocityPredictor.predictedZ(camZ, leadSec);
        pollDirX = velocityPredictor.dirX();
        pollDirY = velocityPredictor.dirY();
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
        int camColTopSy = residency.columnTopSectionY(camSecX, camSecZ);
        pollCameraOnOrAboveSurface = camColTopSy == WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                || camSecY >= camColTopSy - 2;

        int dirtyScanBudget = Math.clamp(residency.dirtyCount(), 640, 4096);
        residency.forEachDirtyBounded(dirtyScanBudget, pollVisitor);

        int count = pollSelected;
        for (int i = 1; i < count; i++) {
            long sk = bestScores[i];
            long kk = bestKeys[i];
            byte lk = bestLods[i];
            int fk = bestFlags[i];
            int j = i - 1;
            while (j >= 0 && bestScores[j] > sk) {
                bestScores[j + 1] = bestScores[j];
                bestKeys[j + 1] = bestKeys[j];
                bestLods[j + 1] = bestLods[j];
                bestFlags[j + 1] = bestFlags[j];
                j--;
            }
            bestScores[j + 1] = sk;
            bestKeys[j + 1] = kk;
            bestLods[j + 1] = lk;
            bestFlags[j + 1] = fk;
        }

        int emitted = 0;
        for (int i = 0; i < count; i++) {
            long gen = residency.markInFlight(bestKeys[i], bestLods[i]);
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
     * Selects target Clipmap LOD {@code [0..3]} using the bound {@link LodRingSelector}
     * when present (enforcing cylindrical {@code R0_xz} and {@code >= 2}-chunk hysteresis).
     */
    public byte selectTargetLod(double dist3dBlocks, int currentLod) {
        return selectTargetLod(dist3dBlocks, dist3dBlocks, currentLod);
    }

    /** Selects target Clipmap LOD {@code [0..4]} from horizontal XZ distance and 3D distance in blocks. */
    public byte selectTargetLod(double horizDistBlocks, double dist3dBlocks, int currentLod) {
        LodRingSelector selector = lodRingSelector;
        if (selector != null) {
            return (byte) Math.clamp(
                    selector.selectLodWithHysteresis(horizDistBlocks, dist3dBlocks, currentLod), 0, 4);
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

    private void visitDirtyForPoll(long key, int flags, long gen, byte residentLod) {
        int sx = NodeKey.originSectionX(key);
        int sy = NodeKey.originSectionY(key);
        int sz = NodeKey.originSectionZ(key);
        int chebXz = Math.max(Math.abs(sx - camSecX), Math.abs(sz - camSecZ));
        if (chebXz > maxStreamingDistanceSections) {
            return;
        }
        double centerX = (sx << 4) + 8.0;
        double centerY = (sy << 4) + 8.0;
        double centerZ = (sz << 4) + 8.0;

        boolean highPrio = (flags & WorldSectionResidencyTable.DIRTY_HIGH_PRIORITY) != 0;
        int chebCam = Math.max(chebXz, Math.abs(sy - camSecY));
        boolean immediate = highPrio || chebCam <= IMMEDIATE_EDIT_RADIUS_SECTIONS;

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
                // Entire top-K is already in-frustum: reject out-of-frustum or radially-far sections early.
                double maxDist = (worstAboveBase / (64.0 * 0.55)) + 1.0;
                if (horizDistSq >= maxDist * maxDist) {
                    return;
                }
                if (hasFrustumPlanes) {
                    inFrustumKnown = true;
                    inFrustumVal = SectionFrustumCuller.intersectsSection(
                            frustumPlanes, sx, sy, sz, camX, camY, camZ);
                    if (!inFrustumVal) {
                        return;
                    }
                }
            } else {
                long oofRadialBudget = worstAboveBase - pollOutOfFrustumPenalty;
                double maxOofDist = (oofRadialBudget / (64.0 * 0.55)) + 1.0;
                if (horizDistSq >= maxOofDist * maxOofDist && hasFrustumPlanes) {
                    inFrustumKnown = true;
                    inFrustumVal = SectionFrustumCuller.intersectsSection(
                            frustumPlanes, sx, sy, sz, camX, camY, camZ);
                    if (!inFrustumVal) {
                        return;
                    }
                }
            }
        }

        long score = computePriorityScore(
                sx, sy, sz, centerX, centerY, centerZ, immediate, inFrustumKnown, inFrustumVal);
        if (pollSelected == pollLimit && score >= pollWorstScore) {
            return;
        }

        // Only evaluate Surface-Before-Cave Gate, hasGpuSlot, and targetLod for top-K candidates (~50/frame vs 6,000)!
        int colTopSy = cameraSubterranean ? WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                : residency.columnTopSectionY(sx, sz);
        if (pollCameraOnOrAboveSurface
                && chebXz > IMMEDIATE_EDIT_RADIUS_SECTIONS
                && !highPrio
                && colTopSy != WorldSectionResidencyTable.UNKNOWN_TOP_SECTION_Y
                && sy < colTopSy - 1
                && residency.isColumnSurfaceCapPending(sx, sz, colTopSy)) {
            return;
        }

        int currentLodForHysteresis = residency.hasGpuSlot(key) ? (residentLod & 0x7) : -1;
        byte targetLod = currentTargetLodWithColumnTop(sx, sy, sz, currentLodForHysteresis, colTopSy);

        if (pollSelected < pollLimit) {
            int idx = pollSelected++;
            bestKeys[idx] = key;
            bestLods[idx] = targetLod;
            bestFlags[idx] = flags;
            bestScores[idx] = score;
            if (score > pollWorstScore) {
                pollWorstScore = score;
                pollWorstIdx = idx;
            }
        } else {
            bestKeys[pollWorstIdx] = key;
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
            int sx, int sy, int sz,
            double centerX, double centerY, double centerZ,
            boolean immediate,
            boolean inFrustumKnown,
            boolean inFrustumVal
    ) {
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

        boolean inFrustum = inFrustumKnown ? inFrustumVal
                : (!hasFrustumPlanes
                        || SectionFrustumCuller.intersectsSection(frustumPlanes, sx, sy, sz, camX, camY, camZ));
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
            double cosHoriz = (dxFocus * pollHorizDirNormX + dzFocus * pollHorizDirNormZ) / horizDist;
            directionalWeight = Math.min(directionalWeight, 1.0 - 0.30 * cosHoriz);
        } else if (!pollFastFlight && pollHasHorizFwd && horizDist > 1.0) {
            double cosLook = (dxCam * pollHorizFwdNormX + dzCam * pollHorizFwdNormZ) / horizDist;
            directionalWeight = 1.0 - 0.20 * cosLook;
        }

        long radialScore = Math.min(4_000_000L, (long) (horizDist * 64.0 * Math.clamp(directionalWeight, 0.55, 1.45)))
                + topDownBias;
        return 10_000_000L + (inFrustum ? 0L : pollOutOfFrustumPenalty) + radialScore;
    }
}
