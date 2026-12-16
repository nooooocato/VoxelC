package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Stateful incremental root-horizon grid scanner extracted from {@link CutSetMaskSolver}
 * ({@code Track L-4 / Carbon §3.1}).
 *
 * <p>At {@code 512c} across full overworld height ({@code minSecY = -4..19}), enumerating every
 * {@code LOD 4} root slot covers {@code ~12,675} slots per frame. When camera coordinates
 * {@code (camNx, camNz, camSx, camSz, camX, camZ)}, {@code horizonRadiusChunks}, {@code r1Blocks},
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
            boolean handoffFallbackL1) {
    }

    private record FallbackColCand(
            int sx,
            int sz,
            int y0,
            int y1,
            double distSq,
            boolean rootIsResident) {
    }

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
    private long lastDataRevision;
    private long lastMaskVersion;
    private PyramidDataSource lastDataSource;
    private ColumnEmptyMaskView lastMaskInstance;
    private long[] skippedAllL0Roots = new long[0];
    private int skippedAllL0Count;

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
    private long pendingDataRevision;
    private long pendingMaskVersion;
    private PyramidDataSource pendingDataSource;
    private ColumnEmptyMaskView pendingMaskInstance;
    private long[] pendingSkippedAllL0 = new long[16];
    private int pendingSkippedAllL0Count;

    private long totalSlotsScanned;
    private long skippedFullScans;
    private long incrementalScans;
    private long fullScans;

    /** Clears all cached scan bounds and telemetry (e.g. on world/dimension epoch reset). */
    public void reset() {
        invalidate();
        lastDataSource = null;
        lastMaskInstance = null;
        pendingDataSource = null;
        pendingMaskInstance = null;
        skippedAllL0Count = 0;
        pendingSkippedAllL0Count = 0;
        totalSlotsScanned = 0L;
        skippedFullScans = 0L;
        incrementalScans = 0L;
        fullScans = 0L;
    }

    /** Marks the cached root scan dirty so the next root-admission pass re-evaluates all bounds. */
    public void invalidate() {
        hasCleanScan = false;
        pendingValid = false;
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
        lastDataRevision = pendingDataRevision;
        lastMaskVersion = pendingMaskVersion;
        lastDataSource = pendingDataSource;
        lastMaskInstance = pendingMaskInstance;
        if (pendingSkippedAllL0Count > 0) {
            if (skippedAllL0Roots.length < pendingSkippedAllL0Count) {
                skippedAllL0Roots = new long[pendingSkippedAllL0Count];
            }
            System.arraycopy(pendingSkippedAllL0, 0, skippedAllL0Roots, 0, pendingSkippedAllL0Count);
        }
        skippedAllL0Count = pendingSkippedAllL0Count;
        pendingValid = false;
    }

    /**
     * Scans in-horizon root candidates into {@code candidates} and fallback {@code L1} blocks into
     * {@code missingRootBlocksForL1Fallback}, using O(1) stationary skip or incremental rim scanning
     * when prior scan state is valid.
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
        long dataRev = dataSource.dataRevision();
        long maskVer = mask.mutationVersion();

        int minNx = Math.floorDiv(camSx - hRad, rootExtSec);
        int maxNx = Math.floorDiv(camSx + hRad, rootExtSec);
        int minNz = Math.floorDiv(camSz - hRad, rootExtSec);
        int maxNz = Math.floorDiv(camSz + hRad, rootExtSec);
        int minNy = Math.floorDiv(camera.minSecY(), rootExtSec);
        int maxNy = Math.floorDiv(camera.maxSecY(), rootExtSec);

        recordPendingBounds(
                rootShift, hRad, minNy, maxNy, minNx, maxNx, minNz, maxNz,
                camNx, camNz, camSx, camSz, camera.camX(), camera.camZ(),
                r1Bits, dataRev, maskVer, dataSource, mask);

        boolean paramsStable = hasCleanScan
                && !dataRevisionChanged
                && dataRev == lastDataRevision
                && dataSource == lastDataSource
                && mask == lastMaskInstance
                && maskVer == lastMaskVersion
                && rootShift == lastRootShift
                && hRad == lastHorizonRadiusChunks
                && minNy == lastMinNy
                && maxNy == lastMaxNy
                && r1Bits == lastR1BlocksBits;

        if (paramsStable
                && camNx == lastCamNx && camNz == lastCamNz
                && camSx == lastCamSx && camSz == lastCamSz
                && Double.compare(camera.camX(), lastCamX) == 0
                && Double.compare(camera.camZ(), lastCamZ) == 0) {
            // Exact stationary fast-skip: 0 full-grid slots enumerated.
            skippedFullScans++;
            if (skippedAllL0Count > 0 && maskVer == 0L) {
                recheckSkippedAllL0Roots(
                        rootShift, rootTier, rootExtSec, camera, horizonMetersSq, r1BlocksSq,
                        mask, dataSource, cache, uploadedKeySet, retireSet,
                        candidates, missingRootBlocksForL1Fallback, pendingWork);
            } else if (skippedAllL0Count > 0) {
                copyPreviousSkippedAllL0ToPending();
            }
            if (rootShift > 0 && cache.hasFallbackL1Roots()) {
                checkOwningSuperRootsForFallbackL1(
                        rootShift, rootTier, rootExtSec, camera, horizonMetersSq, r1BlocksSq,
                        mask, dataSource, cache, uploadedKeySet, retireSet,
                        candidates, missingRootBlocksForL1Fallback, pendingWork);
            }
            candidates.sort(Comparator.comparingDouble(RootCandidate::distMeters));
            return;
        }

        boolean useIncrementalRim = false;
        if (paramsStable) {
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
                recheckSkippedAllL0Roots(
                        rootShift, rootTier, rootExtSec, camera, horizonMetersSq, r1BlocksSq,
                        mask, dataSource, cache, uploadedKeySet, retireSet,
                        candidates, missingRootBlocksForL1Fallback, pendingWork);
            }
            if (rootShift > 0 && cache.hasFallbackL1Roots()) {
                checkOwningSuperRootsForFallbackL1(
                        rootShift, rootTier, rootExtSec, camera, horizonMetersSq, r1BlocksSq,
                        mask, dataSource, cache, uploadedKeySet, retireSet,
                        candidates, missingRootBlocksForL1Fallback, pendingWork);
            }
            scanGrid(
                    this, rootShift, rootTier, rootExtSec, minNx, maxNx, minNz, maxNz, minNy, maxNy,
                    camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                    cache, uploadedKeySet, retireSet, candidates, missingRootBlocksForL1Fallback,
                    pendingWork, true);
        } else {
            fullScans++;
            scanGrid(
                    this, rootShift, rootTier, rootExtSec, minNx, maxNx, minNz, maxNz, minNy, maxNy,
                    camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                    cache, uploadedKeySet, retireSet, candidates, missingRootBlocksForL1Fallback,
                    pendingWork, false);
        }
        candidates.sort(Comparator.comparingDouble(RootCandidate::distMeters));
    }

    /** Stateless fallback entry point for direct {@link CutSetMaskSolver#solve} callers without a scanner. */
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
                null, rootShift, rootTier, rootExtSec, minNx, maxNx, minNz, maxNz, minNy, maxNy,
                camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                cache, uploadedKeySet, retireSet, candidates, missingRootBlocksForL1Fallback,
                pendingWork, false);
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
            long dataRev,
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
        this.pendingDataRevision = dataRev;
        this.pendingMaskVersion = maskVer;
        this.pendingDataSource = dataSource;
        this.pendingMaskInstance = mask;
        this.pendingSkippedAllL0Count = 0;
    }

    private void recordSkippedAllL0(long canonicalKey) {
        if (pendingSkippedAllL0Count == pendingSkippedAllL0.length) {
            pendingSkippedAllL0 = Arrays.copyOf(pendingSkippedAllL0, pendingSkippedAllL0.length << 1);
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
            double colDistSq = CutSetMaskSolver.nearestHorizBoxDistSq(
                    colMinX, colMinZ, boxExt, camera.camX(), camera.camZ());
            if (colDistSq > horizonMetersSq) {
                continue;
            }
            boolean withinR1 = rootShift > 0 && colDistSq <= r1BlocksSq;
            evaluateRootSlot(
                    this, rootShift, rootTier, nx, nz, ny, colDistSq, withinR1,
                    mask, dataSource, false, cache, uploadedKeySet, retireSet,
                    candidates, missingRootBlocksForL1Fallback, pendingWork);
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
            long ownerCanonical = PackedNodeKey.fromSection(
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
            double colDistSq = CutSetMaskSolver.nearestHorizBoxDistSq(
                    colMinX, colMinZ, boxExt, camera.camX(), camera.camZ());
            if (colDistSq > horizonMetersSq) {
                continue;
            }
            boolean withinR1 = colDistSq <= r1BlocksSq;
            evaluateRootSlot(
                    this, rootShift, rootTier, nx, nz, ny, colDistSq, withinR1,
                    mask, dataSource, false, cache, uploadedKeySet, retireSet,
                    candidates, missingRootBlocksForL1Fallback, pendingWork);
        }
    }

    private boolean isInteriorAlreadyScanned(
            int nx, int nz, int rootShift, int rootExtSec,
            double newDistSq, double horizonMetersSq, double r1BlocksSq) {
        if (nx < lastMinNx || nx > lastMaxNx || nz < lastMinNz || nz > lastMaxNz) {
            return false;
        }
        double colMinX = (nx << rootShift) * 16.0;
        double colMinZ = (nz << rootShift) * 16.0;
        double oldDistSq = CutSetMaskSolver.nearestHorizBoxDistSq(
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
                double pageDistSq = CutSetMaskSolver.nearestHorizBoxDistSq(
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
                                scanner, rootShift, rootTier, rootExtSec, nx, nz, minNy, maxNy,
                                camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                                cache, uploadedKeySet, retireSet,
                                candidates, missingRootBlocksForL1Fallback, pendingWork, incrementalRimOnly);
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
                            scanner, rootShift, rootTier, rootExtSec, nx, nz, minNy, maxNy,
                            camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                            cache, uploadedKeySet, retireSet,
                            candidates, missingRootBlocksForL1Fallback, pendingWork, incrementalRimOnly);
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
        double colDistSq = CutSetMaskSolver.nearestHorizBoxDistSq(
                colMinX, colMinZ, rootExtSec * 16.0, camera.camX(), camera.camZ());
        if (colDistSq > horizonMetersSq) {
            return;
        }
        if (incrementalRimOnly && scanner != null
                && scanner.isInteriorAlreadyScanned(
                        nx, nz, rootShift, rootExtSec, colDistSq, horizonMetersSq, r1BlocksSq)) {
            return;
        }
        boolean withinR1 = rootShift > 0 && colDistSq <= r1BlocksSq;
        for (int ny = minNy; ny <= maxNy; ny++) {
            evaluateRootSlot(
                    scanner, rootShift, rootTier, nx, nz, ny, colDistSq, withinR1,
                    mask, dataSource, dataRevisionChanged, cache, uploadedKeySet, retireSet,
                    candidates, missingRootBlocksForL1Fallback, pendingWork);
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
                        && existingRoot.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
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
            if (withinR1) {
                missingRootBlocksForL1Fallback.add(canonical);
            }
            return;
        }
        if (rootShift > 0 && cache.hasAnyResidentInBounds(canonical, retireSet)) {
            if (dataSource.hasNodeData(canonical, rootTier)) {
                CutSetMaskSolver.L0Coverage cov = CutSetMaskSolver.classifyL0Coverage(canonical, mask, dataSource);
                if (cov != CutSetMaskSolver.L0Coverage.ALL_L0) {
                    candidates.add(new RootCandidate(canonical, tiered, Math.sqrt(colDistSq), cov, true));
                } else if (scanner != null) {
                    scanner.recordSkippedAllL0(canonical);
                }
            } else {
                if (dataSource.isDataLoadPending(canonical, rootTier)) {
                    pendingWork[0] = true;
                }
                if (withinR1) {
                    missingRootBlocksForL1Fallback.add(canonical);
                }
            }
            return;
        }
        if (!dataSource.hasNodeData(canonical, rootTier)) {
            if (dataSource.isDataLoadPending(canonical, rootTier)) {
                pendingWork[0] = true;
            } else if (withinR1) {
                missingRootBlocksForL1Fallback.add(canonical);
            }
            return;
        }
        CutSetMaskSolver.L0Coverage cov = CutSetMaskSolver.classifyL0Coverage(canonical, mask, dataSource);
        if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
            if (scanner != null) {
                scanner.recordSkippedAllL0(canonical);
            }
            return;
        }
        candidates.add(new RootCandidate(canonical, tiered, Math.sqrt(colDistSq), cov, false));
    }

    /** Admits radial distance-sorted fallback {@code L1_2M} roots for un-rolled RAM-only inner chunks. */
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
        double maxFallbackDist = radii.r1Blocks();
        double maxFallbackDistSq = maxFallbackDist * maxFallbackDist;
        List<FallbackColCand> colCandidates = new ArrayList<>(32);
        for (long missingRoot : missingRootBlocksForL1Fallback) {
            boolean rootIsResident = rootShift > 0
                    && cache.isResident(PackedNodeKey.withTier(missingRoot, ResidencyTier.SUPER));
            int x0 = PackedNodeKey.originSectionX(missingRoot);
            int y0 = Math.max(camera.minSecY(), PackedNodeKey.originSectionY(missingRoot));
            int z0 = PackedNodeKey.originSectionZ(missingRoot);
            int ext = PackedNodeKey.extentSections(missingRoot);
            int y1 = Math.min(camera.maxSecY() + 1, PackedNodeKey.originSectionY(missingRoot) + ext);
            int minRx = x0 >> 3;
            int maxRx = (x0 + ext - 1) >> 3;
            int minRz = z0 >> 3;
            int maxRz = (z0 + ext - 1) >> 3;
            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    if (CutSetMaskSolver.nearestHorizBoxDistSq(
                            rx * 128.0, rz * 128.0, 128.0, camera.camX(), camera.camZ()) > maxFallbackDistSq) {
                        continue;
                    }
                    if (!dataSource.hasAnyLod1InRegion(rx, rz)) {
                        continue;
                    }
                    int sxStart = Math.max(x0, rx << 3);
                    int sxEnd = Math.min(x0 + ext, (rx + 1) << 3);
                    int szStart = Math.max(z0, rz << 3);
                    int szEnd = Math.min(z0 + ext, (rz + 1) << 3);
                    for (int sx = sxStart; sx < sxEnd; sx++) {
                        for (int sz = szStart; sz < szEnd; sz++) {
                            double distSq = CutSetMaskSolver.nearestHorizBoxDistSq(
                                    sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
                            if (distSq > maxFallbackDistSq || !dataSource.hasAnyLod1InColumn(sx, sz)) {
                                continue;
                            }
                            colCandidates.add(new FallbackColCand(sx, sz, y0, y1, distSq, rootIsResident));
                        }
                    }
                }
            }
        }
        if (colCandidates.isEmpty()) {
            return remaining;
        }
        colCandidates.sort((a, b) -> {
            int cmp = Double.compare(a.distSq(), b.distSq());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a.sx(), b.sx());
            return cmp != 0 ? cmp : Integer.compare(a.sz(), b.sz());
        });

        List<UploadTicket> colTickets = new ArrayList<>(8);
        int admittedColumns = 0;
        for (FallbackColCand col : colCandidates) {
            int sx = col.sx();
            int sz = col.sz();
            int y0 = col.y0();
            int y1 = col.y1();
            boolean rootIsResident = col.rootIsResident();
            colTickets.clear();
            for (int sy = y1 - 1; sy >= y0; sy--) {
                if (mask.isL0Known(sx, sy, sz)) {
                    continue;
                }
                long secCanonical = PackedNodeKey.packLod0(sx, sy, sz);
                long secTiered = PackedNodeKey.withTier(secCanonical, ResidencyTier.L1_2M);
                if (cache.isResident(secTiered) || CutSetMaskSolver.containsKey(uploadedKeySet, secTiered)) {
                    continue;
                }
                if (isCoveredByActiveSuperAncestorOrSplitL2(
                        sx, sy, sz, rootShift, cache, uploadedKeySet, hideSet, retireSet)) {
                    continue;
                }
                if (rootIsResident && rootShift >= 2) {
                    long l2Canonical = PackedNodeKey.fromSection(2, sx, sy, sz);
                    if (dataSource.hasNodeData(l2Canonical, ResidencyTier.SUPER)
                            || dataSource.isDataLoadPending(l2Canonical, ResidencyTier.SUPER)) {
                        continue;
                    }
                }
                if (cache.isInQuarantine(secTiered)) {
                    pendingWork[0] = true;
                    break;
                }
                if (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)) {
                    if (dataSource.isDataLoadPending(secCanonical, ResidencyTier.L1_2M)) {
                        pendingWork[0] = true;
                        break;
                    }
                    continue;
                }
                colTickets.add(CutSetMaskSolver.buildNativeTicket(
                        secCanonical, ResidencyTier.L1_2M, 1, 0, false, frameIndex, dataSource));
            }
            if (colTickets.isEmpty()) {
                continue;
            }
            if (colTickets.size() <= remaining) {
                for (UploadTicket ticket : colTickets) {
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(new CutSetMaskSolver.PlannedUpload(
                            ticket, PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                }
                remaining -= colTickets.size();
                admittedColumns++;
                if (remaining <= 0) {
                    pendingWork[0] = true;
                    return 0;
                }
            } else if (admittedColumns > 0) {
                pendingWork[0] = true;
            } else if (remaining > 0) {
                for (int i = 0; i < remaining; i++) {
                    UploadTicket ticket = colTickets.get(i);
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(new CutSetMaskSolver.PlannedUpload(
                            ticket, PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                }
                pendingWork[0] = true;
                return 0;
            } else {
                pendingWork[0] = true;
                return 0;
            }
        }
        return remaining;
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
            long ancTiered = PackedNodeKey.withTier(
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
            if (pShift == 2 && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                return true;
            }
        }
        return false;
    }
}
