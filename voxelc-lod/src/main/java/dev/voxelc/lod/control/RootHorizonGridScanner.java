package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Stateful incremental root-horizon grid scanner extracted from {@link CutSetMaskSolver} ({@code
 * Track L-4 / Carbon §3.1}).
 *
 * <p>At {@code 512c} across full overworld height ({@code minSecY = -4..19}), enumerating every
 * {@code LOD 4} root slot covers {@code ~12,675} slots per frame. When camera coordinates {@code
 * (camNx, camNz, camSx, camSz, camX, camZ)}, {@code horizonRadiusChunks}, {@code r1Blocks},
 * vertical bounds, {@code l0Mask} version, and {@code dataRevision} are unchanged AND the previous
 * pass finished without pending root admissions, {@code RootHorizonGridScanner} skips full-grid
 * enumeration in O(1) ({@code 0} slots scanned). When the camera moves smoothly without a data or
 * horizon reset, it skips already-scanned interior columns and scans only newly-entered grid bands
 * and Euclidean rim crossings.
 */
public final class RootHorizonGridScanner {

    /** Discovered in-horizon root admission candidate. */
    record RootCandidate(
            long canonicalKey,
            long tieredKey,
            double distMeters,
            CutSetMaskSolver.L0Coverage cov,
            boolean handoffFallbackL1) {}

    /**
     * Zero-allocation primitive scratch buffers for sorting fallback {@code L1_2M} column
     * candidates.
     */
    private static final class FallbackCandBuffer {
        private static final int FLAG_ROOT_RESIDENT = 1;
        private static final int FLAG_PRIORITY_HANDOFF = 2;

        int[] sx = new int[64];
        int[] sz = new int[64];
        int[] y0 = new int[64];
        int[] y1 = new int[64];
        byte[] flags = new byte[64];
        long[] sortKeys = new long[64];
        int size;

        void clear() {
            size = 0;
        }

        void add(
                int colSx,
                int colSz,
                int colY0,
                int colY1,
                double distSq,
                boolean rootIsResident,
                boolean priorityHandoff) {
            int idx = size;
            if (idx == sx.length) {
                int nextCap = sx.length << 1;
                sx = Arrays.copyOf(sx, nextCap);
                sz = Arrays.copyOf(sz, nextCap);
                y0 = Arrays.copyOf(y0, nextCap);
                y1 = Arrays.copyOf(y1, nextCap);
                flags = Arrays.copyOf(flags, nextCap);
                sortKeys = Arrays.copyOf(sortKeys, nextCap);
            }
            sx[idx] = colSx;
            sz[idx] = colSz;
            y0[idx] = colY0;
            y1[idx] = colY1;
            flags[idx] =
                    (byte)
                            ((rootIsResident ? FLAG_ROOT_RESIDENT : 0)
                                    | (priorityHandoff ? FLAG_PRIORITY_HANDOFF : 0));
            // Non-negative IEEE-754 float bits preserve strict ascending order; bit 62 puts
            // priorityHandoff first.
            long distBits = Float.floatToRawIntBits((float) Math.max(0.0, distSq)) & 0x7FFF_FFFFL;
            sortKeys[idx] =
                    (priorityHandoff ? 0L : (1L << 62)) | (distBits << 31) | (idx & 0x7FFF_FFFFL);
            size = idx + 1;
        }
    }

    static final long DEFAULT_FALLBACK_TIME_BUDGET_NANOS = 250_000L;
    static final long WARM_FALLBACK_TIME_BUDGET_NANOS = 80_000L;
    private static final double FALLBACK_MIN_MOVE_SQ = 16.0;
    private static final int FALLBACK_MAX_SKIP_FRAMES = 4;

    private boolean hasCleanScan;
    private int lastRootShift = -1;
    private int lastHorizonRadiusChunks = -1;
    private int lastMinNy;
    private int lastMaxNy;
    private int lastMinNx;
    private int lastMaxNx;
    private int lastMinNz;
    private int lastMaxNz;
    private int lastCamNx;
    private int lastCamNz;
    private int lastCamSx;
    private int lastCamSz;
    private double lastCamX;
    private double lastCamZ;
    private long lastR1BlocksBits;
    private long lastReadableDataVersion;
    private long lastMaskRemovalVersion;
    private PyramidDataSource lastDataSource;
    private ColumnEmptyMaskView lastMaskInstance;
    private long[] skippedAllL0Roots = new long[0];
    private int skippedAllL0Count;
    private long[] cachedMissingR1Roots = new long[0];
    private int cachedMissingR1Count;

    private boolean pendingValid;
    private int pendingRootShift;
    private int pendingHorizonRadiusChunks;
    private int pendingMinNy;
    private int pendingMaxNy;
    private int pendingMinNx;
    private int pendingMaxNx;
    private int pendingMinNz;
    private int pendingMaxNz;
    private int pendingCamNx;
    private int pendingCamNz;
    private int pendingCamSx;
    private int pendingCamSz;
    private double pendingCamX;
    private double pendingCamZ;
    private long pendingR1BlocksBits;
    private long pendingReadableDataVersion;
    private long pendingMaskRemovalVersion;
    private PyramidDataSource pendingDataSource;
    private ColumnEmptyMaskView pendingMaskInstance;
    private long[] pendingSkippedAllL0 = new long[16];
    private int pendingSkippedAllL0Count;
    private long[] pendingMissingR1Roots = new long[16];
    private int pendingMissingR1Count;

    private boolean hasFallbackScan;
    private int lastFallbackCamSx;
    private int lastFallbackCamSz;
    private double lastFallbackCamX;
    private double lastFallbackCamZ;
    private long lastFallbackReadableDataVersion;
    private long lastFallbackMaskRemovalVersion;
    private long lastFallbackMaskRemovedSeq;
    private long lastCheckedCoarseSplitSeq;
    private boolean pendingCoarseSplitInR1;
    private final PrimitiveLongList recentCoarseSplitsScratch = new PrimitiveLongList();
    private long lastFallbackFrame;
    private PyramidDataSource lastFallbackDataSource;
    private ColumnEmptyMaskView lastFallbackMaskInstance;
    private boolean lastFallbackTruncated;
    private int fallbackResumeColIndex;
    private long fallbackTimeBudgetNanos = DEFAULT_FALLBACK_TIME_BUDGET_NANOS;
    private final PrimitiveLongHashSet priorityHandoffColsScratch = new PrimitiveLongHashSet(64);
    private final FallbackCandBuffer fallbackCandScratch = new FallbackCandBuffer();

    private long totalSlotsScanned;
    private long skippedFullScans;
    private long incrementalScans;
    private long fullScans;
    private long skippedFallbackScans;

    /** Clears all cached scan bounds and telemetry (e.g. on world/dimension epoch reset). */
    public void reset() {
        invalidate();
        lastDataSource = null;
        lastMaskInstance = null;
        pendingDataSource = null;
        pendingMaskInstance = null;
        lastFallbackDataSource = null;
        lastFallbackMaskInstance = null;
        lastFallbackMaskRemovedSeq = 0L;
        lastCheckedCoarseSplitSeq = 0L;
        pendingCoarseSplitInR1 = false;
        recentCoarseSplitsScratch.clear();
        priorityHandoffColsScratch.clear();
        skippedAllL0Count = 0;
        pendingSkippedAllL0Count = 0;
        cachedMissingR1Count = 0;
        pendingMissingR1Count = 0;
        totalSlotsScanned = 0L;
        skippedFullScans = 0L;
        incrementalScans = 0L;
        fullScans = 0L;
        skippedFallbackScans = 0L;
    }

    /** Marks the cached root scan dirty so the next root-admission pass re-evaluates all bounds. */
    public void invalidate() {
        hasCleanScan = false;
        pendingValid = false;
        hasFallbackScan = false;
        lastFallbackTruncated = false;
        fallbackResumeColIndex = 0;
    }

    /**
     * Number of frames where the O(1) fallback gate bypassed {@code admitBoundedFallbackLod1Roots}.
     */
    public long skippedFallbackScans() {
        return skippedFallbackScans;
    }

    void setFallbackTimeBudgetNanos(long budgetNanos) {
        this.fallbackTimeBudgetNanos = budgetNanos;
    }

    /** Cumulative root-grid slots inspected across all scans since creation/reset. */
    public long totalSlotsScanned() {
        return totalSlotsScanned;
    }

    /** Number of frames where the O(1) stationary fast-skip bypassed full root-grid enumeration. */
    public long skippedFullScans() {
        return skippedFullScans;
    }

    /** Number of frames that used the incremental newly-entered rim/band scan path. */
    public long incrementalScans() {
        return incrementalScans;
    }

    /** Number of frames that executed a full root-grid scan. */
    public long fullScans() {
        return fullScans;
    }

    void markFallbackDeferred() {
        lastFallbackTruncated = true;
    }

    /**
     * Finalizes the current frame's root-admission pass: commits the clean scan window iff no root
     * admissions remain pending; otherwise leaves the scanner dirty for immediate retry next frame.
     */
    void finishRootAdmissionPass(boolean rootPassComplete) {
        if (!pendingValid || !rootPassComplete) {
            hasCleanScan = false;
            pendingValid = false;
            return;
        }
        hasCleanScan = true;
        lastRootShift = pendingRootShift;
        lastHorizonRadiusChunks = pendingHorizonRadiusChunks;
        lastMinNy = pendingMinNy;
        lastMaxNy = pendingMaxNy;
        lastMinNx = pendingMinNx;
        lastMaxNx = pendingMaxNx;
        lastMinNz = pendingMinNz;
        lastMaxNz = pendingMaxNz;
        lastCamNx = pendingCamNx;
        lastCamNz = pendingCamNz;
        lastCamSx = pendingCamSx;
        lastCamSz = pendingCamSz;
        lastCamX = pendingCamX;
        lastCamZ = pendingCamZ;
        lastR1BlocksBits = pendingR1BlocksBits;
        lastReadableDataVersion = pendingReadableDataVersion;
        lastMaskRemovalVersion = pendingMaskRemovalVersion;
        lastDataSource = pendingDataSource;
        lastMaskInstance = pendingMaskInstance;
        if (pendingSkippedAllL0Count > 0) {
            if (skippedAllL0Roots.length < pendingSkippedAllL0Count) {
                skippedAllL0Roots = new long[pendingSkippedAllL0Count];
            }
            System.arraycopy(
                    pendingSkippedAllL0, 0, skippedAllL0Roots, 0, pendingSkippedAllL0Count);
        }
        skippedAllL0Count = pendingSkippedAllL0Count;
        if (pendingMissingR1Count > 0) {
            if (cachedMissingR1Roots.length < pendingMissingR1Count) {
                cachedMissingR1Roots = new long[pendingMissingR1Count];
            }
            System.arraycopy(
                    pendingMissingR1Roots, 0, cachedMissingR1Roots, 0, pendingMissingR1Count);
        }
        cachedMissingR1Count = pendingMissingR1Count;
        pendingValid = false;
    }

    /**
     * Scans in-horizon root candidates into {@code candidates} and fallback {@code L1} blocks into
     * {@code missingRootBlocksForL1Fallback}, using O(1) stationary skip or incremental rim
     * scanning when prior scan state is valid.
     */
    void scanCandidates(
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        int camSx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camSz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        int camNx = Math.floorDiv(camSx, rootExtSec);
        int camNz = Math.floorDiv(camSz, rootExtSec);
        int hRad = camera.horizonRadiusChunks();
        double horizonMeters = hRad * 16.0;
        double horizonMetersSq = horizonMeters * horizonMeters;
        double r1BlocksSq = radii.r1Blocks() * radii.r1Blocks();
        long r1Bits = Double.doubleToLongBits(radii.r1Blocks());
        long readableVer = dataSource.readableDataVersion();
        long maskRemovalVer = mask.removalVersion();

        int minNx = Math.floorDiv(camSx - hRad, rootExtSec);
        int maxNx = Math.floorDiv(camSx + hRad, rootExtSec);
        int minNz = Math.floorDiv(camSz - hRad, rootExtSec);
        int maxNz = Math.floorDiv(camSz + hRad, rootExtSec);
        int minNy = Math.floorDiv(camera.minSecY(), rootExtSec);
        int maxNy = Math.floorDiv(camera.maxSecY(), rootExtSec);

        recordPendingBounds(
                rootShift,
                hRad,
                minNy,
                maxNy,
                minNx,
                maxNx,
                minNz,
                maxNz,
                camNx,
                camNz,
                camSx,
                camSz,
                camera.camX(),
                camera.camZ(),
                r1Bits,
                readableVer,
                maskRemovalVer,
                dataSource,
                mask);

        boolean baseParamsStable =
                hasCleanScan
                        && !(dataRevisionChanged && readableVer == 0L)
                        && readableVer == lastReadableDataVersion
                        && dataSource == lastDataSource
                        && mask == lastMaskInstance
                        && rootShift == lastRootShift
                        && hRad == lastHorizonRadiusChunks
                        && minNy == lastMinNy
                        && maxNy == lastMaxNy
                        && r1Bits == lastR1BlocksBits;
        boolean maskRemovalUnchanged =
                maskRemovalVer == lastMaskRemovalVersion
                        && (mask == ColumnEmptyMaskView.EMPTY
                                || mask instanceof ColumnEmptyMaskTable
                                || mask.mutationVersion() > 0L);

        if (baseParamsStable
                && camNx == lastCamNx
                && camNz == lastCamNz
                && camSx == lastCamSx
                && camSz == lastCamSz
                && Double.compare(camera.camX(), lastCamX) == 0
                && Double.compare(camera.camZ(), lastCamZ) == 0) {
            // Exact stationary fast-skip: 0 full-grid slots enumerated.
            skippedFullScans++;
            if (skippedAllL0Count > 0 && !maskRemovalUnchanged) {
                recheckSkippedAllL0Roots(
                        rootShift,
                        rootTier,
                        rootExtSec,
                        camera,
                        horizonMetersSq,
                        r1BlocksSq,
                        mask,
                        dataSource,
                        cache,
                        uploadedKeySet,
                        retireSet,
                        candidates,
                        missingRootBlocksForL1Fallback,
                        pendingWork);
            } else if (skippedAllL0Count > 0) {
                copyPreviousSkippedAllL0ToPending();
            }
            if (cachedMissingR1Count > 0) {
                if (!maskRemovalUnchanged || lastFallbackTruncated) {
                    appendCachedMissingR1Roots(missingRootBlocksForL1Fallback);
                } else {
                    copyPreviousMissingR1ToPending();
                }
            }
            if (rootShift > 0
                    && (pendingCoarseSplitInR1
                            || cache.coarseSuperSplitWriteSeq() != lastCheckedCoarseSplitSeq)) {
                appendRecentlySplitCoarseRootsWithinR1(
                        rootShift,
                        rootExtSec,
                        camera,
                        r1BlocksSq,
                        cache,
                        missingRootBlocksForL1Fallback);
            }
            if (rootShift > 0 && cache.hasFallbackL1Roots()) {
                checkOwningSuperRootsForFallbackL1(
                        rootShift,
                        rootTier,
                        rootExtSec,
                        camera,
                        horizonMetersSq,
                        r1BlocksSq,
                        mask,
                        dataSource,
                        cache,
                        uploadedKeySet,
                        retireSet,
                        candidates,
                        missingRootBlocksForL1Fallback,
                        pendingWork);
            }
            candidates.sort(Comparator.comparingDouble(RootCandidate::distMeters));
            return;
        }

        boolean useIncrementalRim = false;
        if (baseParamsStable) {
            double dx = camera.camX() - lastCamX;
            double dz = camera.camZ() - lastCamZ;
            double moveDistSq = dx * dx + dz * dz;
            double maxIncMove = horizonMeters * 0.25;
            if (moveDistSq < maxIncMove * maxIncMove) {
                useIncrementalRim = true;
            }
        }

        if (useIncrementalRim) {
            incrementalScans++;
            if (skippedAllL0Count > 0) {
                if (!maskRemovalUnchanged) {
                    recheckSkippedAllL0Roots(
                            rootShift,
                            rootTier,
                            rootExtSec,
                            camera,
                            horizonMetersSq,
                            r1BlocksSq,
                            mask,
                            dataSource,
                            cache,
                            uploadedKeySet,
                            retireSet,
                            candidates,
                            missingRootBlocksForL1Fallback,
                            pendingWork);
                } else {
                    copyPreviousSkippedAllL0ToPending();
                }
            }
            if (cachedMissingR1Count > 0) {
                retainInR1CachedMissingRoots(
                        rootShift, rootExtSec, camera, r1BlocksSq, missingRootBlocksForL1Fallback);
            }
            if (rootShift > 0
                    && (pendingCoarseSplitInR1
                            || cache.coarseSuperSplitWriteSeq() != lastCheckedCoarseSplitSeq)) {
                appendRecentlySplitCoarseRootsWithinR1(
                        rootShift,
                        rootExtSec,
                        camera,
                        r1BlocksSq,
                        cache,
                        missingRootBlocksForL1Fallback);
            }
            if (rootShift > 0 && cache.hasFallbackL1Roots()) {
                checkOwningSuperRootsForFallbackL1(
                        rootShift,
                        rootTier,
                        rootExtSec,
                        camera,
                        horizonMetersSq,
                        r1BlocksSq,
                        mask,
                        dataSource,
                        cache,
                        uploadedKeySet,
                        retireSet,
                        candidates,
                        missingRootBlocksForL1Fallback,
                        pendingWork);
            }
            scanGrid(
                    this,
                    rootShift,
                    rootTier,
                    rootExtSec,
                    minNx,
                    maxNx,
                    minNz,
                    maxNz,
                    minNy,
                    maxNy,
                    camera,
                    horizonMetersSq,
                    r1BlocksSq,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    pendingWork,
                    true);
        } else {
            fullScans++;
            scanGrid(
                    this,
                    rootShift,
                    rootTier,
                    rootExtSec,
                    minNx,
                    maxNx,
                    minNz,
                    maxNz,
                    minNy,
                    maxNy,
                    camera,
                    horizonMetersSq,
                    r1BlocksSq,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    pendingWork,
                    false);
        }
        candidates.sort(Comparator.comparingDouble(RootCandidate::distMeters));
    }

    /**
     * Stateless fallback entry point for direct {@link CutSetMaskSolver#solve} callers without a
     * scanner.
     */
    static void scanCandidatesStateless(
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        int camSx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camSz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        int hRad = camera.horizonRadiusChunks();
        double horizonMeters = hRad * 16.0;
        double horizonMetersSq = horizonMeters * horizonMeters;
        double r1BlocksSq = radii.r1Blocks() * radii.r1Blocks();
        int minNx = Math.floorDiv(camSx - hRad, rootExtSec);
        int maxNx = Math.floorDiv(camSx + hRad, rootExtSec);
        int minNz = Math.floorDiv(camSz - hRad, rootExtSec);
        int maxNz = Math.floorDiv(camSz + hRad, rootExtSec);
        int minNy = Math.floorDiv(camera.minSecY(), rootExtSec);
        int maxNy = Math.floorDiv(camera.maxSecY(), rootExtSec);
        scanGrid(
                null,
                rootShift,
                rootTier,
                rootExtSec,
                minNx,
                maxNx,
                minNz,
                maxNz,
                minNy,
                maxNy,
                camera,
                horizonMetersSq,
                r1BlocksSq,
                mask,
                dataSource,
                dataRevisionChanged,
                cache,
                uploadedKeySet,
                retireSet,
                candidates,
                missingRootBlocksForL1Fallback,
                pendingWork,
                false);
        candidates.sort(Comparator.comparingDouble(RootCandidate::distMeters));
    }

    private void recordPendingBounds(
            int rootShift,
            int hRad,
            int minNy,
            int maxNy,
            int minNx,
            int maxNx,
            int minNz,
            int maxNz,
            int camNx,
            int camNz,
            int camSx,
            int camSz,
            double camX,
            double camZ,
            long r1Bits,
            long readableVer,
            long maskVer,
            PyramidDataSource dataSource,
            ColumnEmptyMaskView mask) {
        this.pendingValid = true;
        this.pendingRootShift = rootShift;
        this.pendingHorizonRadiusChunks = hRad;
        this.pendingMinNy = minNy;
        this.pendingMaxNy = maxNy;
        this.pendingMinNx = minNx;
        this.pendingMaxNx = maxNx;
        this.pendingMinNz = minNz;
        this.pendingMaxNz = maxNz;
        this.pendingCamNx = camNx;
        this.pendingCamNz = camNz;
        this.pendingCamSx = camSx;
        this.pendingCamSz = camSz;
        this.pendingCamX = camX;
        this.pendingCamZ = camZ;
        this.pendingR1BlocksBits = r1Bits;
        this.pendingReadableDataVersion = readableVer;
        this.pendingMaskRemovalVersion = maskVer;
        this.pendingDataSource = dataSource;
        this.pendingMaskInstance = mask;
        this.pendingSkippedAllL0Count = 0;
        this.pendingMissingR1Count = 0;
    }

    private void recordMissingR1Root(long canonicalKey) {
        for (int i = 0; i < pendingMissingR1Count; i++) {
            if (pendingMissingR1Roots[i] == canonicalKey) {
                return;
            }
        }
        if (pendingMissingR1Count == pendingMissingR1Roots.length) {
            pendingMissingR1Roots =
                    Arrays.copyOf(pendingMissingR1Roots, pendingMissingR1Roots.length << 1);
        }
        pendingMissingR1Roots[pendingMissingR1Count++] = canonicalKey;
    }

    private void copyPreviousMissingR1ToPending() {
        if (pendingMissingR1Roots.length < cachedMissingR1Count) {
            pendingMissingR1Roots = new long[cachedMissingR1Count];
        }
        System.arraycopy(cachedMissingR1Roots, 0, pendingMissingR1Roots, 0, cachedMissingR1Count);
        pendingMissingR1Count = cachedMissingR1Count;
    }

    private void appendCachedMissingR1Roots(List<Long> missingRootBlocksForL1Fallback) {
        for (int i = 0; i < cachedMissingR1Count; i++) {
            long k = cachedMissingR1Roots[i];
            recordMissingR1Root(k);
            missingRootBlocksForL1Fallback.add(k);
        }
    }

    private void retainInR1CachedMissingRoots(
            int rootShift,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            double r1BlocksSq,
            List<Long> missingRootBlocksForL1Fallback) {
        double boxExt = rootExtSec * 16.0;
        for (int i = 0; i < cachedMissingR1Count; i++) {
            long k = cachedMissingR1Roots[i];
            double colMinX = (PackedNodeKey.nx(k) << rootShift) * 16.0;
            double colMinZ = (PackedNodeKey.nz(k) << rootShift) * 16.0;
            double distSq =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            colMinX, colMinZ, boxExt, camera.camX(), camera.camZ());
            if (distSq <= r1BlocksSq) {
                recordMissingR1Root(k);
                missingRootBlocksForL1Fallback.add(k);
            }
        }
    }

    /**
     * Checks strictly coarse super-nodes ({@code shift >= 3}) that transitioned to {@code
     * DORMANT_HIDDEN} since the last check; on warm cruise (where {@code L4/L3} split at {@code
     * r3/r2 >> r1}), rejects all entries in O(1) without touching {@code
     * missingRootBlocksForL1Fallback} or scanning {@code cache.rootCount()}.
     */
    private void appendRecentlySplitCoarseRootsWithinR1(
            int rootShift,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            double r1BlocksSq,
            PyramidResidencyCache cache,
            List<Long> missingRootBlocksForL1Fallback) {
        double boxExt = rootExtSec * 16.0;
        recentCoarseSplitsScratch.clear();
        long currentSeq = cache.coarseSuperSplitWriteSeq();
        boolean copied =
                cache.copyCoarseSuperSplitsSince(
                        lastCheckedCoarseSplitSeq, recentCoarseSplitsScratch);
        boolean addedAny = false;
        if (!copied) {
            for (int i = 0, n = cache.rootCount(); i < n; i++) {
                PyramidResidencyCache.NodeEntry r = cache.rootEntryAt(i);
                if (r == null
                        || r.nodeShift != rootShift
                        || r.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                    continue;
                }
                long ck = r.canonicalKey;
                double colMinX = (PackedNodeKey.nx(ck) << rootShift) * 16.0;
                double colMinZ = (PackedNodeKey.nz(ck) << rootShift) * 16.0;
                if (CutSetMaskSolver.nearestHorizBoxDistSq(
                                colMinX, colMinZ, boxExt, camera.camX(), camera.camZ())
                        <= r1BlocksSq) {
                    missingRootBlocksForL1Fallback.add(ck);
                    addedAny = true;
                }
            }
        } else {
            for (int i = 0, n = recentCoarseSplitsScratch.size(); i < n; i++) {
                long splitCanon = recentCoarseSplitsScratch.get(i);
                long rootCanon =
                        PackedNodeKey.nodeShift(splitCanon) == rootShift
                                ? splitCanon
                                : PackedNodeKey.fromSection(
                                        rootShift,
                                        PackedNodeKey.originSectionX(splitCanon),
                                        PackedNodeKey.originSectionY(splitCanon),
                                        PackedNodeKey.originSectionZ(splitCanon));
                long rootTiered = PackedNodeKey.withTier(rootCanon, ResidencyTier.SUPER);
                PyramidResidencyCache.NodeEntry rootEntry = cache.entry(rootTiered);
                if (rootEntry == null
                        || rootEntry.state
                                != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                    continue;
                }
                double colMinX = (PackedNodeKey.nx(rootCanon) << rootShift) * 16.0;
                double colMinZ = (PackedNodeKey.nz(rootCanon) << rootShift) * 16.0;
                if (CutSetMaskSolver.nearestHorizBoxDistSq(
                                colMinX, colMinZ, boxExt, camera.camX(), camera.camZ())
                        <= r1BlocksSq) {
                    if (!missingRootBlocksForL1Fallback.contains(rootCanon)) {
                        missingRootBlocksForL1Fallback.add(rootCanon);
                    }
                    addedAny = true;
                }
            }
        }
        if (addedAny) {
            pendingCoarseSplitInR1 = true;
        } else {
            lastCheckedCoarseSplitSeq = currentSeq;
            pendingCoarseSplitInR1 = false;
        }
    }

    private void recordSkippedAllL0(long canonicalKey) {
        if (pendingSkippedAllL0Count == pendingSkippedAllL0.length) {
            pendingSkippedAllL0 =
                    Arrays.copyOf(pendingSkippedAllL0, pendingSkippedAllL0.length << 1);
        }
        pendingSkippedAllL0[pendingSkippedAllL0Count++] = canonicalKey;
    }

    private void copyPreviousSkippedAllL0ToPending() {
        if (pendingSkippedAllL0.length < skippedAllL0Count) {
            pendingSkippedAllL0 = new long[skippedAllL0Count];
        }
        System.arraycopy(skippedAllL0Roots, 0, pendingSkippedAllL0, 0, skippedAllL0Count);
        pendingSkippedAllL0Count = skippedAllL0Count;
    }

    private void recheckSkippedAllL0Roots(
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            double horizonMetersSq,
            double r1BlocksSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        double boxExt = rootExtSec * 16.0;
        for (int i = 0; i < skippedAllL0Count; i++) {
            long canonical = skippedAllL0Roots[i];
            int nx = PackedNodeKey.nx(canonical);
            int nz = PackedNodeKey.nz(canonical);
            int ny = PackedNodeKey.ny(canonical);
            double colMinX = (nx << rootShift) * 16.0;
            double colMinZ = (nz << rootShift) * 16.0;
            double colDistSq =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            colMinX, colMinZ, boxExt, camera.camX(), camera.camZ());
            if (colDistSq > horizonMetersSq) {
                continue;
            }
            boolean withinR1 = rootShift > 0 && colDistSq <= r1BlocksSq;
            evaluateRootSlot(
                    this,
                    rootShift,
                    rootTier,
                    nx,
                    nz,
                    ny,
                    colDistSq,
                    withinR1,
                    mask,
                    dataSource,
                    false,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    pendingWork);
        }
    }

    private void checkOwningSuperRootsForFallbackL1(
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            LodDesiredField.CameraFieldInput camera,
            double horizonMetersSq,
            double r1BlocksSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        PrimitiveLongHashSet seenSuperRoots = new PrimitiveLongHashSet(8);
        double boxExt = rootExtSec * 16.0;
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rk = cache.rootAt(i);
            PyramidResidencyCache.NodeEntry e = cache.entry(rk);
            if (e == null || e.nodeShift != 0 || e.tier != ResidencyTier.L1_2M) {
                continue;
            }
            long ownerCanonical =
                    PackedNodeKey.fromSection(
                            rootShift,
                            PackedNodeKey.originSectionX(e.canonicalKey),
                            PackedNodeKey.originSectionY(e.canonicalKey),
                            PackedNodeKey.originSectionZ(e.canonicalKey));
            if (!seenSuperRoots.add(ownerCanonical)) {
                continue;
            }
            int nx = PackedNodeKey.nx(ownerCanonical);
            int nz = PackedNodeKey.nz(ownerCanonical);
            int ny = PackedNodeKey.ny(ownerCanonical);
            double colMinX = (nx << rootShift) * 16.0;
            double colMinZ = (nz << rootShift) * 16.0;
            double colDistSq =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            colMinX, colMinZ, boxExt, camera.camX(), camera.camZ());
            if (colDistSq > horizonMetersSq) {
                continue;
            }
            boolean withinR1 = colDistSq <= r1BlocksSq;
            evaluateRootSlot(
                    this,
                    rootShift,
                    rootTier,
                    nx,
                    nz,
                    ny,
                    colDistSq,
                    withinR1,
                    mask,
                    dataSource,
                    false,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    pendingWork);
        }
    }

    private boolean isInteriorAlreadyScanned(
            int nx,
            int nz,
            int rootShift,
            int rootExtSec,
            double newDistSq,
            double horizonMetersSq,
            double r1BlocksSq) {
        if (nx < lastMinNx || nx > lastMaxNx || nz < lastMinNz || nz > lastMaxNz) {
            return false;
        }
        double colMinX = (nx << rootShift) * 16.0;
        double colMinZ = (nz << rootShift) * 16.0;
        double oldDistSq =
                CutSetMaskSolver.nearestHorizBoxDistSq(
                        colMinX, colMinZ, rootExtSec * 16.0, lastCamX, lastCamZ);
        if (oldDistSq > horizonMetersSq) {
            return false;
        }
        return rootShift == 0 || newDistSq > r1BlocksSq || oldDistSq <= r1BlocksSq;
    }

    private static void scanGrid(
            RootHorizonGridScanner scanner,
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            int minNx,
            int maxNx,
            int minNz,
            int maxNz,
            int minNy,
            int maxNy,
            LodDesiredField.CameraFieldInput camera,
            double horizonMetersSq,
            double r1BlocksSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork,
            boolean incrementalRimOnly) {
        long[] knownPages = dataSource.knownDataPageCoordsSnapshot();
        long gridSpan = (long) (maxNx - minNx + 1) * (long) (maxNz - minNz + 1);
        if (knownPages != null && gridSpan > (long) knownPages.length * 2L) {
            int rootsPerPage = Math.max(1, 16 >> rootShift);
            for (int p = 0; p < knownPages.length; p++) {
                long pk = knownPages[p];
                int px = (int) (pk >> 32);
                int pz = (int) pk;
                double pageDistSq =
                        CutSetMaskSolver.nearestHorizBoxDistSq(
                                px * 256.0, pz * 256.0, 256.0, camera.camX(), camera.camZ());
                if (pageDistSq > horizonMetersSq) {
                    continue;
                }
                int rMinX = Math.max(minNx, px * rootsPerPage);
                int rMaxX = Math.min(maxNx, (px + 1) * rootsPerPage - 1);
                int rMinZ = Math.max(minNz, pz * rootsPerPage);
                int rMaxZ = Math.min(maxNz, (pz + 1) * rootsPerPage - 1);
                for (int nx = rMinX; nx <= rMaxX; nx++) {
                    for (int nz = rMinZ; nz <= rMaxZ; nz++) {
                        collectHorizonRootColumnCandidates(
                                scanner,
                                rootShift,
                                rootTier,
                                rootExtSec,
                                nx,
                                nz,
                                minNy,
                                maxNy,
                                camera,
                                horizonMetersSq,
                                r1BlocksSq,
                                mask,
                                dataSource,
                                dataRevisionChanged,
                                cache,
                                uploadedKeySet,
                                retireSet,
                                candidates,
                                missingRootBlocksForL1Fallback,
                                pendingWork,
                                incrementalRimOnly);
                    }
                }
            }
        } else {
            for (int nx = minNx; nx <= maxNx; nx++) {
                int px = (nx << rootShift) >> 4;
                for (int nz = minNz; nz <= maxNz; nz++) {
                    int pz = (nz << rootShift) >> 4;
                    if (!dataSource.hasAnyDataInPage(px, pz)) {
                        continue;
                    }
                    collectHorizonRootColumnCandidates(
                            scanner,
                            rootShift,
                            rootTier,
                            rootExtSec,
                            nx,
                            nz,
                            minNy,
                            maxNy,
                            camera,
                            horizonMetersSq,
                            r1BlocksSq,
                            mask,
                            dataSource,
                            dataRevisionChanged,
                            cache,
                            uploadedKeySet,
                            retireSet,
                            candidates,
                            missingRootBlocksForL1Fallback,
                            pendingWork,
                            incrementalRimOnly);
                }
            }
        }
    }

    private static void collectHorizonRootColumnCandidates(
            RootHorizonGridScanner scanner,
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            int nx,
            int nz,
            int minNy,
            int maxNy,
            LodDesiredField.CameraFieldInput camera,
            double horizonMetersSq,
            double r1BlocksSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork,
            boolean incrementalRimOnly) {
        double colMinX = (nx << rootShift) * 16.0;
        double colMinZ = (nz << rootShift) * 16.0;
        double colDistSq =
                CutSetMaskSolver.nearestHorizBoxDistSq(
                        colMinX, colMinZ, rootExtSec * 16.0, camera.camX(), camera.camZ());
        if (colDistSq > horizonMetersSq) {
            return;
        }
        if (incrementalRimOnly
                && scanner != null
                && scanner.isInteriorAlreadyScanned(
                        nx, nz, rootShift, rootExtSec, colDistSq, horizonMetersSq, r1BlocksSq)) {
            return;
        }
        boolean withinR1 = rootShift > 0 && colDistSq <= r1BlocksSq;
        // Top-down vertical slice order so bright surface terrain (ny=0/+1) is always admitted
        // before subterranean deepslate (ny=-1) under tight slot or Render-Thread time budgets.
        for (int ny = maxNy; ny >= minNy; ny--) {
            evaluateRootSlot(
                    scanner,
                    rootShift,
                    rootTier,
                    nx,
                    nz,
                    ny,
                    colDistSq,
                    withinR1,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    pendingWork);
        }
    }

    private static void evaluateRootSlot(
            RootHorizonGridScanner scanner,
            int rootShift,
            ResidencyTier rootTier,
            int nx,
            int nz,
            int ny,
            double colDistSq,
            boolean withinR1,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCandidate> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        if (scanner != null) {
            scanner.totalSlotsScanned++;
        }
        long canonical = PackedNodeKey.pack(rootShift, nx, nz, ny);
        long tiered = PackedNodeKey.withTier(canonical, rootTier);
        if (cache.isResident(tiered) || CutSetMaskSolver.containsKey(uploadedKeySet, tiered)) {
            if (dataRevisionChanged && withinR1) {
                PyramidResidencyCache.NodeEntry existingRoot = cache.entry(tiered);
                if (existingRoot != null
                        && existingRoot.state
                                == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                    missingRootBlocksForL1Fallback.add(canonical);
                }
            }
            return;
        }
        if (cache.isInQuarantine(tiered)) {
            if (dataSource.hasNonEmptyTerrainInBounds(canonical)) {
                pendingWork[0] = true;
            }
            return;
        }
        if (!dataSource.hasNonEmptyTerrainInBounds(canonical)) {
            if (withinR1 && !dataSource.isSuperRootConfirmedEmptyAtSlice(canonical)) {
                if (scanner != null) {
                    scanner.recordMissingR1Root(canonical);
                }
                missingRootBlocksForL1Fallback.add(canonical);
            }
            return;
        }
        if (rootShift > 0 && cache.hasAnyResidentInBounds(canonical, retireSet)) {
            if (dataSource.hasNodeData(canonical, rootTier)) {
                CutSetMaskSolver.L0Coverage cov =
                        CutSetMaskSolver.classifyL0Coverage(canonical, mask, dataSource);
                if (cov != CutSetMaskSolver.L0Coverage.ALL_L0) {
                    candidates.add(
                            new RootCandidate(canonical, tiered, Math.sqrt(colDistSq), cov, true));
                } else if (scanner != null) {
                    scanner.recordSkippedAllL0(canonical);
                }
            } else {
                if (dataSource.isDataLoadPending(canonical, rootTier)) {
                    pendingWork[0] = true;
                }
                if (withinR1) {
                    if (scanner != null) {
                        scanner.recordMissingR1Root(canonical);
                    }
                    missingRootBlocksForL1Fallback.add(canonical);
                }
            }
            return;
        }
        if (!dataSource.hasNodeData(canonical, rootTier)) {
            if (dataSource.isDataLoadPending(canonical, rootTier)) {
                pendingWork[0] = true;
            } else if (withinR1) {
                if (scanner != null) {
                    scanner.recordMissingR1Root(canonical);
                }
                missingRootBlocksForL1Fallback.add(canonical);
            }
            return;
        }
        CutSetMaskSolver.L0Coverage cov =
                CutSetMaskSolver.classifyL0Coverage(canonical, mask, dataSource);
        if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
            if (scanner != null) {
                scanner.recordSkippedAllL0(canonical);
            }
            return;
        }
        candidates.add(new RootCandidate(canonical, tiered, Math.sqrt(colDistSq), cov, false));
    }

    /**
     * Returns {@code true} when {@code mask} recorded column removals since the last fallback pass.
     */
    boolean hasPendingRemovedColumns(ColumnEmptyMaskView mask) {
        return mask instanceof ColumnEmptyMaskTable maskTable
                && (mask != lastFallbackMaskInstance
                        || maskTable.removedWriteSeq() != lastFallbackMaskRemovedSeq);
    }

    /**
     * Fast O(k) admission strictly for newly {@code l0Mask}-removed columns lacking a super-node (0
     * general grid scan).
     */
    int admitPriorityHandoffLod1Roots(
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork) {
        if (remaining <= 0 || !hasPendingRemovedColumns(mask)) {
            return remaining;
        }
        ColumnEmptyMaskTable maskTable = (ColumnEmptyMaskTable) mask;
        priorityHandoffColsScratch.clear();
        long sinceSeq = (mask == lastFallbackMaskInstance) ? lastFallbackMaskRemovedSeq : 0L;
        maskTable.copyRemovedColumnsSince(sinceSeq, priorityHandoffColsScratch);
        long capturedSeq = maskTable.removedWriteSeq();
        if (priorityHandoffColsScratch.isEmpty()) {
            lastFallbackMaskRemovedSeq = capturedSeq;
            lastFallbackMaskInstance = mask;
            return remaining;
        }
        boolean[] prioTruncated = {false};
        int outRem =
                admitBoundedFallbackLod1RootsInternal(
                        List.of(),
                        rootShift,
                        frameIndex,
                        camera,
                        radii,
                        mask,
                        dataSource,
                        cache,
                        remaining,
                        uploads,
                        plannedUploads,
                        uploadedKeySet,
                        hideSet,
                        retireSet,
                        pendingWork,
                        0,
                        0L,
                        false,
                        null,
                        prioTruncated,
                        priorityHandoffColsScratch,
                        fallbackCandScratch);
        if (!prioTruncated[0]) {
            lastFallbackMaskRemovedSeq = capturedSeq;
            lastFallbackMaskInstance = mask;
        }
        return outRem;
    }

    /**
     * Runs general un-rolled RAM-only fallback {@code L1} admission AFTER mandatory ring
     * refinements when spare budget remains.
     */
    static int admitDeferredFallbackLod1Roots(
            RootHorizonGridScanner rootScanner,
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] rootPending,
            boolean[] pendingWork) {
        if (!missingRootBlocksForL1Fallback.isEmpty() && remaining > 0) {
            long fbBudgetNs = 0L;
            if (pacing != null && solveDeadlineNanos > 0L) {
                long remNs =
                        pacing.remainingPhaseBudgetNanos(
                                solveDeadlineNanos, WARM_FALLBACK_TIME_BUDGET_NANOS);
                if (remNs <= 0L) {
                    // Preserve the completed root-grid scan window so the next frame skips scanGrid
                    // in O(1)
                    // and hands the full warm budget to admitPacedRefinements + deferred fallback
                    // instead of livelocking.
                    pendingWork[0] = true;
                    if (rootScanner != null) {
                        rootScanner.markFallbackDeferred();
                        rootScanner.finishRootAdmissionPass(!rootPending[0]);
                    }
                    return remaining;
                }
                fbBudgetNs = remNs;
            }
            remaining =
                    rootScanner != null
                            ? rootScanner.admitBoundedFallbackLod1RootsPaced(
                                    missingRootBlocksForL1Fallback,
                                    rootShift,
                                    frameIndex,
                                    camera,
                                    radii,
                                    mask,
                                    dataSource,
                                    dataRevisionChanged,
                                    cache,
                                    remaining,
                                    uploads,
                                    plannedUploads,
                                    uploadedKeySet,
                                    hideSet,
                                    retireSet,
                                    rootPending,
                                    fbBudgetNs)
                            : admitBoundedFallbackLod1Roots(
                                    missingRootBlocksForL1Fallback,
                                    rootShift,
                                    frameIndex,
                                    camera,
                                    radii,
                                    mask,
                                    dataSource,
                                    cache,
                                    remaining,
                                    uploads,
                                    plannedUploads,
                                    uploadedKeySet,
                                    hideSet,
                                    retireSet,
                                    rootPending);
        }
        if (rootPending[0]) {
            pendingWork[0] = true;
        }
        if (rootScanner != null) {
            rootScanner.finishRootAdmissionPass(!rootPending[0]);
        }
        return remaining;
    }

    /**
     * Paced entry point gating {@link #admitBoundedFallbackLod1Roots} by chunk/4m/4-frame cadence
     * and 250 us cap.
     */
    int admitBoundedFallbackLod1RootsPaced(
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork) {
        return admitBoundedFallbackLod1RootsPaced(
                missingRootBlocksForL1Fallback,
                rootShift,
                frameIndex,
                camera,
                radii,
                mask,
                dataSource,
                dataRevisionChanged,
                cache,
                remaining,
                uploads,
                plannedUploads,
                uploadedKeySet,
                hideSet,
                retireSet,
                pendingWork,
                fallbackTimeBudgetNanos);
    }

    /**
     * Paced entry point accepting a per-frame remaining budget override (e.g. from shared solve
     * deadline).
     */
    int admitBoundedFallbackLod1RootsPaced(
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork,
            long budgetOverrideNanos) {
        int camSx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camSz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        long readableVer = dataSource.readableDataVersion();
        long maskRemovalVer = mask.removalVersion();
        priorityHandoffColsScratch.clear();
        if (mask instanceof ColumnEmptyMaskTable maskTable) {
            long sinceSeq = (mask == lastFallbackMaskInstance) ? lastFallbackMaskRemovedSeq : 0L;
            maskTable.copyRemovedColumnsSince(sinceSeq, priorityHandoffColsScratch);
        }
        boolean hasPriorityHandoff = !priorityHandoffColsScratch.isEmpty();
        if (missingRootBlocksForL1Fallback.isEmpty() && !hasPriorityHandoff) {
            if (mask instanceof ColumnEmptyMaskTable maskTable) {
                lastFallbackMaskRemovedSeq = maskTable.removedWriteSeq();
            }
            lastFallbackMaskInstance = mask;
            hasFallbackScan = false;
            lastFallbackTruncated = false;
            pendingCoarseSplitInR1 = false;
            lastCheckedCoarseSplitSeq = cache.coarseSuperSplitWriteSeq();
            fallbackResumeColIndex = 0;
            skippedFallbackScans++;
            return remaining;
        }
        boolean sameInputs =
                hasFallbackScan
                        && !hasPriorityHandoff
                        && !pendingCoarseSplitInR1
                        && !(dataRevisionChanged && readableVer == 0L)
                        && readableVer == lastFallbackReadableDataVersion
                        && maskRemovalVer == lastFallbackMaskRemovalVersion
                        && dataSource == lastFallbackDataSource
                        && mask == lastFallbackMaskInstance
                        && (mask == ColumnEmptyMaskView.EMPTY
                                || mask instanceof ColumnEmptyMaskTable
                                || mask.mutationVersion() > 0L);
        boolean sameChunk = sameInputs && camSx == lastFallbackCamSx && camSz == lastFallbackCamSz;
        boolean strictWarmBudget = budgetOverrideNanos > 0L;
        boolean sameRegion =
                sameInputs
                        && (camSx >> 3) == (lastFallbackCamSx >> 3)
                        && (camSz >> 3) == (lastFallbackCamSz >> 3);
        if ((sameChunk || (strictWarmBudget && sameRegion)) && !lastFallbackTruncated) {
            skippedFallbackScans++;
            return remaining;
        }
        if (sameInputs && !lastFallbackTruncated) {
            double dx = camera.camX() - lastFallbackCamX;
            double dz = camera.camZ() - lastFallbackCamZ;
            if ((dx * dx + dz * dz) < FALLBACK_MIN_MOVE_SQ
                    && (frameIndex - lastFallbackFrame) < FALLBACK_MAX_SKIP_FRAMES) {
                skippedFallbackScans++;
                return remaining;
            }
        }
        int startColIdx = (sameChunk && lastFallbackTruncated) ? fallbackResumeColIndex : 0;
        long effectiveBudgetNs =
                budgetOverrideNanos > 0L
                        ? (fallbackTimeBudgetNanos > 0L
                                ? Math.min(fallbackTimeBudgetNanos, budgetOverrideNanos)
                                : budgetOverrideNanos)
                        : fallbackTimeBudgetNanos;
        int[] nextResumeIdx = {0};
        boolean[] truncated = {false};
        int outRemaining =
                admitBoundedFallbackLod1RootsInternal(
                        missingRootBlocksForL1Fallback,
                        rootShift,
                        frameIndex,
                        camera,
                        radii,
                        mask,
                        dataSource,
                        cache,
                        remaining,
                        uploads,
                        plannedUploads,
                        uploadedKeySet,
                        hideSet,
                        retireSet,
                        pendingWork,
                        startColIdx,
                        effectiveBudgetNs,
                        strictWarmBudget,
                        nextResumeIdx,
                        truncated,
                        hasPriorityHandoff ? priorityHandoffColsScratch : null,
                        fallbackCandScratch);
        hasFallbackScan = true;
        lastFallbackCamSx = camSx;
        lastFallbackCamSz = camSz;
        lastFallbackCamX = camera.camX();
        lastFallbackCamZ = camera.camZ();
        lastFallbackReadableDataVersion = readableVer;
        lastFallbackMaskRemovalVersion = maskRemovalVer;
        if (mask instanceof ColumnEmptyMaskTable maskTable) {
            lastFallbackMaskRemovedSeq = maskTable.removedWriteSeq();
        }
        lastFallbackFrame = frameIndex;
        lastFallbackDataSource = dataSource;
        lastFallbackMaskInstance = mask;
        lastFallbackTruncated = truncated[0];
        if (!truncated[0]) {
            pendingCoarseSplitInR1 = false;
            lastCheckedCoarseSplitSeq = cache.coarseSuperSplitWriteSeq();
        }
        fallbackResumeColIndex = truncated[0] ? nextResumeIdx[0] : 0;
        return outRemaining;
    }

    /**
     * Admits radial distance-sorted fallback {@code L1_2M} roots for un-rolled RAM-only inner
     * chunks.
     */
    static int admitBoundedFallbackLod1Roots(
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork) {
        return admitBoundedFallbackLod1RootsInternal(
                missingRootBlocksForL1Fallback,
                rootShift,
                frameIndex,
                camera,
                radii,
                mask,
                dataSource,
                cache,
                remaining,
                uploads,
                plannedUploads,
                uploadedKeySet,
                hideSet,
                retireSet,
                pendingWork,
                0,
                0L,
                false,
                null,
                null,
                null,
                null);
    }

    private static int admitBoundedFallbackLod1RootsInternal(
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork,
            int startColIdx,
            long timeBudgetNanos,
            boolean strictWarmBudget,
            int[] outResumeColIdx,
            boolean[] outTruncated,
            PrimitiveLongHashSet priorityHandoffCols,
            FallbackCandBuffer scratchBuf) {
        boolean hasPrioSet = priorityHandoffCols != null && !priorityHandoffCols.isEmpty();
        if (missingRootBlocksForL1Fallback.isEmpty() && !hasPrioSet) {
            return remaining;
        }
        double maxFallbackDist = radii.r1Blocks();
        double maxFallbackDistSq = maxFallbackDist * maxFallbackDist;
        long loopStartNanos = (strictWarmBudget && timeBudgetNanos > 0L) ? System.nanoTime() : 0L;
        PrimitiveLongHashSet seenPrioCols =
                hasPrioSet ? new PrimitiveLongHashSet(priorityHandoffCols.size()) : null;
        FallbackCandBuffer colCandidates =
                scratchBuf != null ? scratchBuf : new FallbackCandBuffer();
        colCandidates.clear();
        if (hasPrioSet) {
            appendMissingPriorityHandoffColumns(
                    priorityHandoffCols,
                    seenPrioCols,
                    rootShift,
                    camera,
                    maxFallbackDistSq,
                    dataSource,
                    cache,
                    uploadedKeySet,
                    hideSet,
                    retireSet,
                    colCandidates);
            priorityHandoffCols.forEach(seenPrioCols::add);
        }
        for (int mIdx = 0, mLen = missingRootBlocksForL1Fallback.size(); mIdx < mLen; mIdx++) {
            long missingRoot = missingRootBlocksForL1Fallback.get(mIdx);
            boolean rootIsResident = false;
            if (rootShift > 0) {
                long rootTiered = PackedNodeKey.withTier(missingRoot, ResidencyTier.SUPER);
                PyramidResidencyCache.NodeEntry rootEntry = cache.entry(rootTiered);
                if (rootEntry != null) {
                    if (rootEntry.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                            && !CutSetMaskSolver.containsKey(hideSet, rootTiered)
                            && !CutSetMaskSolver.containsKey(retireSet, rootTiered)) {
                        continue;
                    }
                    rootIsResident = true;
                } else if (dataSource.hasNodeData(missingRoot, ResidencyTier.SUPER)
                        || dataSource.isDataLoadPending(missingRoot, ResidencyTier.SUPER)) {
                    continue;
                }
            }
            int x0 = PackedNodeKey.originSectionX(missingRoot);
            int y0 = Math.max(camera.minSecY(), PackedNodeKey.originSectionY(missingRoot));
            int z0 = PackedNodeKey.originSectionZ(missingRoot);
            int ext = PackedNodeKey.extentSections(missingRoot);
            int y1 =
                    Math.min(camera.maxSecY() + 1, PackedNodeKey.originSectionY(missingRoot) + ext);
            if (y0 >= y1) {
                continue;
            }
            int ySpan = y1 - y0;
            int fullYMask = ySpan <= 16 ? ((1 << ySpan) - 1) : 0;
            int minRx = x0 >> 3;
            int maxRx = (x0 + ext - 1) >> 3;
            int minRz = z0 >> 3;
            int maxRz = (z0 + ext - 1) >> 3;
            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    if (CutSetMaskSolver.nearestHorizBoxDistSq(
                                    rx * 128.0, rz * 128.0, 128.0, camera.camX(), camera.camZ())
                            > maxFallbackDistSq) {
                        continue;
                    }
                    if (!dataSource.hasAnyLod1InRegion(rx, rz)) {
                        continue;
                    }
                    int sxStart = Math.max(x0, rx << 3);
                    int sxEnd = Math.min(x0 + ext, (rx + 1) << 3);
                    int szStart = Math.max(z0, rz << 3);
                    int szEnd = Math.min(z0 + ext, (rz + 1) << 3);
                    if (rootIsResident && rootShift >= 2) {
                        collectUncoveredResidentRootColumns(
                                sxStart,
                                sxEnd,
                                szStart,
                                szEnd,
                                y0,
                                y1,
                                rootShift,
                                camera,
                                maxFallbackDistSq,
                                mask,
                                dataSource,
                                cache,
                                uploadedKeySet,
                                hideSet,
                                retireSet,
                                hasPrioSet,
                                seenPrioCols,
                                colCandidates);
                        continue;
                    }
                    for (int sx = sxStart; sx < sxEnd; sx++) {
                        for (int sz = szStart; sz < szEnd; sz++) {
                            double distSq =
                                    CutSetMaskSolver.nearestHorizBoxDistSq(
                                            sx * 16.0,
                                            sz * 16.0,
                                            16.0,
                                            camera.camX(),
                                            camera.camZ());
                            if (distSq > maxFallbackDistSq) {
                                continue;
                            }
                            if (fullYMask != 0
                                    && (mask.columnRangeKnownEmptyBits16(sx, sz, y0, ySpan)
                                                    & fullYMask)
                                            == fullYMask) {
                                continue;
                            }
                            if (!dataSource.hasAnyLod1InColumnYRange(sx, sz, y0, y1)) {
                                continue;
                            }
                            long colKey = ((long) sx << 32) | (sz & 0xFFFF_FFFFL);
                            if (hasPrioSet && seenPrioCols.contains(colKey)) {
                                continue;
                            }
                            colCandidates.add(sx, sz, y0, y1, distSq, rootIsResident, false);
                        }
                    }
                }
            }
        }
        int colTotal = colCandidates.size;
        if (colTotal == 0) {
            return remaining;
        }
        long[] sortKeys = colCandidates.sortKeys;
        if (colTotal > 1) {
            Arrays.sort(sortKeys, 0, colTotal);
        }

        List<UploadTicket> colTickets = new ArrayList<>(8);
        int admittedColumns = 0;
        int scannedColumns = 0;
        if (!strictWarmBudget && timeBudgetNanos > 0L) {
            loopStartNanos = System.nanoTime();
        }
        int minColsBeforeTimeCap = strictWarmBudget ? 24 : 320;
        int colCheckMask = strictWarmBudget ? 7 : 31;
        int beginIdx = (startColIdx > 0 && startColIdx < colTotal) ? startColIdx : 0;
        int[] cSx = colCandidates.sx;
        int[] cSz = colCandidates.sz;
        int[] cY0 = colCandidates.y0;
        int[] cY1 = colCandidates.y1;
        byte[] cFlags = colCandidates.flags;
        for (int idx = beginIdx; idx < colTotal; idx++) {
            int rawIdx = (int) (sortKeys[idx] & 0x7FFF_FFFFL);
            byte fl = cFlags[rawIdx];
            boolean prio = (fl & FallbackCandBuffer.FLAG_PRIORITY_HANDOFF) != 0;
            if (!prio
                    && timeBudgetNanos > 0L
                    && ((admittedColumns > 0 && (scannedColumns & 15) == 0)
                            || (scannedColumns >= minColsBeforeTimeCap
                                    && (scannedColumns & colCheckMask) == 0))
                    && (System.nanoTime() - loopStartNanos) >= timeBudgetNanos) {
                pendingWork[0] = true;
                if (outTruncated != null) {
                    outTruncated[0] = true;
                }
                if (outResumeColIdx != null) {
                    outResumeColIdx[0] = admittedColumns > 0 ? 0 : idx;
                }
                return remaining;
            }
            scannedColumns++;
            int sx = cSx[rawIdx];
            int sz = cSz[rawIdx];
            int y0 = cY0[rawIdx];
            int y1 = cY1[rawIdx];
            boolean rootIsResident = (fl & FallbackCandBuffer.FLAG_ROOT_RESIDENT) != 0;
            boolean colHasL0 = mask.isColumnLiveLoaded(sx, sz);
            int lastL2Ny = Integer.MIN_VALUE;
            boolean lastL2Skip = false;
            colTickets.clear();
            for (int sy = y1 - 1; sy >= y0; sy--) {
                if (colHasL0 && mask.isL0Known(sx, sy, sz)) {
                    continue;
                }
                int l2Ny = sy >> 2;
                if (l2Ny != lastL2Ny) {
                    lastL2Ny = l2Ny;
                    lastL2Skip =
                            isCoveredByActiveSuperAncestorOrSplitL2(
                                    sx,
                                    sy,
                                    sz,
                                    rootShift,
                                    cache,
                                    uploadedKeySet,
                                    hideSet,
                                    retireSet);
                    if (!lastL2Skip && rootIsResident && rootShift >= 2) {
                        long l2Canonical = PackedNodeKey.fromSection(2, sx, sy, sz);
                        if (dataSource.hasNodeData(l2Canonical, ResidencyTier.SUPER)
                                || dataSource.isDataLoadPending(l2Canonical, ResidencyTier.SUPER)) {
                            lastL2Skip = true;
                        }
                    }
                }
                if (lastL2Skip) {
                    continue;
                }
                long secCanonical = PackedNodeKey.packLod0(sx, sy, sz);
                long secTiered = PackedNodeKey.withTier(secCanonical, ResidencyTier.L1_2M);
                if (cache.isResident(secTiered)
                        || CutSetMaskSolver.containsKey(uploadedKeySet, secTiered)) {
                    continue;
                }
                if (cache.isInQuarantine(secTiered)) {
                    pendingWork[0] = true;
                    if (outTruncated != null) {
                        outTruncated[0] = true;
                    }
                    break;
                }
                if (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)) {
                    if (dataSource.isDataLoadPending(secCanonical, ResidencyTier.L1_2M)) {
                        pendingWork[0] = true;
                        if (outTruncated != null) {
                            outTruncated[0] = true;
                        }
                        break;
                    }
                    continue;
                }
                colTickets.add(
                        CutSetMaskSolver.buildNativeTicket(
                                secCanonical,
                                ResidencyTier.L1_2M,
                                1,
                                0,
                                false,
                                frameIndex,
                                dataSource));
            }
            if (colTickets.isEmpty()) {
                continue;
            }
            if (colTickets.size() <= remaining) {
                for (UploadTicket ticket : colTickets) {
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(
                            new CutSetMaskSolver.PlannedUpload(
                                    ticket,
                                    PyramidResidencyCache.NO_PARENT,
                                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                    false,
                                    false,
                                    false));
                }
                remaining -= colTickets.size();
                admittedColumns++;
                if (remaining <= 0) {
                    pendingWork[0] = true;
                    if (outTruncated != null) {
                        outTruncated[0] = true;
                    }
                    return 0;
                }
            } else if (admittedColumns > 0) {
                pendingWork[0] = true;
                if (outTruncated != null) {
                    outTruncated[0] = true;
                }
                // Stop scanning once a top-down column cannot fit atomically: never fall through to
                // admit a smaller subterranean ny=-1 slice below an un-admitted ny=0 surface!
                return remaining;
            } else if (remaining > 0) {
                for (int i = 0; i < remaining; i++) {
                    UploadTicket ticket = colTickets.get(i);
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(
                            new CutSetMaskSolver.PlannedUpload(
                                    ticket,
                                    PyramidResidencyCache.NO_PARENT,
                                    PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                    false,
                                    false,
                                    false));
                }
                pendingWork[0] = true;
                if (outTruncated != null) {
                    outTruncated[0] = true;
                }
                return 0;
            } else {
                pendingWork[0] = true;
                if (outTruncated != null) {
                    outTruncated[0] = true;
                }
                return 0;
            }
        }
        return remaining;
    }

    private static void appendMissingPriorityHandoffColumns(
            PrimitiveLongHashSet priorityHandoffCols,
            PrimitiveLongHashSet seenPrioCols,
            int rootShift,
            LodDesiredField.CameraFieldInput camera,
            double maxFallbackDistSq,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            FallbackCandBuffer out) {
        int minSecY = camera.minSecY();
        int maxSecY = camera.maxSecY();
        int rootExt = 1 << rootShift;
        int minNy = Math.floorDiv(minSecY, rootExt);
        int maxNy = Math.floorDiv(maxSecY, rootExt);
        priorityHandoffCols.forEach(colKey -> {
            if (seenPrioCols.contains(colKey)) {
                return;
            }
            int sx = ColumnEmptyMaskTable.unpackColX(colKey);
            int sz = ColumnEmptyMaskTable.unpackColZ(colKey);
            double distSq =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
            if (distSq > maxFallbackDistSq || !dataSource.hasAnyLod1InColumn(sx, sz)) {
                return;
            }
            if (rootShift <= 0) {
                out.add(sx, sz, minSecY, maxSecY + 1, distSq, false, true);
                return;
            }
            int nx = sx >> rootShift;
            int nz = sz >> rootShift;
            // Top-down ny order so bright surface (ny=0/+1) always sorts and admits ahead of
            // deepslate (ny=-1).
            for (int ny = maxNy; ny >= minNy; ny--) {
                long rootCanon = PackedNodeKey.pack(rootShift, nx, nz, ny);
                long rootTiered = PackedNodeKey.withTier(rootCanon, ResidencyTier.SUPER);
                PyramidResidencyCache.NodeEntry rootEntry = cache.entry(rootTiered);
                boolean rootIsResident = false;
                if (rootEntry != null) {
                    if (rootEntry.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                            && !CutSetMaskSolver.containsKey(hideSet, rootTiered)
                            && !CutSetMaskSolver.containsKey(retireSet, rootTiered)) {
                        continue;
                    }
                    rootIsResident = true;
                } else if (CutSetMaskSolver.containsKey(uploadedKeySet, rootTiered)) {
                    // Owning super-node root was already uploaded in Phase 6 on this frame.
                    continue;
                }
                int y0 = Math.max(minSecY, ny << rootShift);
                int y1 = Math.min(maxSecY + 1, (ny + 1) << rootShift);
                if (y0 < y1) {
                    out.add(sx, sz, y0, y1, distSq, rootIsResident, true);
                }
            }
        });
    }

    private static void collectUncoveredResidentRootColumns(
            int sxStart,
            int sxEnd,
            int szStart,
            int szEnd,
            int y0,
            int y1,
            int rootShift,
            LodDesiredField.CameraFieldInput camera,
            double maxFallbackDistSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean hasPrioSet,
            PrimitiveLongHashSet seenPrioCols,
            FallbackCandBuffer out) {
        for (int bx = sxStart; bx < sxEnd; bx += 4) {
            int bxEnd = Math.min(sxEnd, bx + 4);
            for (int bz = szStart; bz < szEnd; bz += 4) {
                int bzEnd = Math.min(szEnd, bz + 4);
                int uncovY0 = Integer.MAX_VALUE;
                int uncovY1 = Integer.MIN_VALUE;
                for (int sy4 = y0 & ~3; sy4 < y1; sy4 += 4) {
                    int sliceY0 = Math.max(y0, sy4);
                    int sliceY1 = Math.min(y1, sy4 + 4);
                    if (!isCoveredByActiveSuperAncestorOrSplitL2(
                            bx,
                            sliceY0,
                            bz,
                            rootShift,
                            cache,
                            uploadedKeySet,
                            hideSet,
                            retireSet)) {
                        if (sliceY0 < uncovY0) {
                            uncovY0 = sliceY0;
                        }
                        if (sliceY1 > uncovY1) {
                            uncovY1 = sliceY1;
                        }
                    }
                }
                if (uncovY0 >= uncovY1) {
                    continue;
                }
                int uncovSpan = uncovY1 - uncovY0;
                int uncovFullMask = uncovSpan <= 16 ? ((1 << uncovSpan) - 1) : 0;
                for (int sx = bx; sx < bxEnd; sx++) {
                    for (int sz = bz; sz < bzEnd; sz++) {
                        double distSq =
                                CutSetMaskSolver.nearestHorizBoxDistSq(
                                        sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
                        if (distSq > maxFallbackDistSq) {
                            continue;
                        }
                        if (uncovFullMask != 0
                                && (mask.columnRangeKnownEmptyBits16(sx, sz, uncovY0, uncovSpan)
                                                & uncovFullMask)
                                        == uncovFullMask) {
                            continue;
                        }
                        if (!dataSource.hasAnyLod1InColumnYRange(sx, sz, uncovY0, uncovY1)) {
                            continue;
                        }
                        long colKey = ((long) sx << 32) | (sz & 0xFFFF_FFFFL);
                        if (hasPrioSet && seenPrioCols.contains(colKey)) {
                            continue;
                        }
                        out.add(sx, sz, uncovY0, uncovY1, distSq, true, false);
                    }
                }
            }
        }
    }

    private static boolean isCoveredByActiveSuperAncestorOrSplitL2(
            int sx,
            int sy,
            int sz,
            int rootShift,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet) {
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            if (CutSetMaskSolver.containsKey(retireSet, ancTiered)) {
                continue;
            }
            if (CutSetMaskSolver.containsKey(uploadedKeySet, ancTiered)
                    && !CutSetMaskSolver.containsKey(hideSet, ancTiered)) {
                return true;
            }
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc == null) {
                continue;
            }
            if (anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                    && !CutSetMaskSolver.containsKey(hideSet, ancTiered)) {
                return true;
            }
            if (pShift == 2
                    && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                return true;
            }
        }
        return false;
    }
}
