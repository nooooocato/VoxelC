package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToLongFunction;

/**
 * Pure stateless residency-tree queries, union-AABB L0 reconciliation, and rolling-slice
 * coarsen/refine candidate collectors extracted from {@link CutSetMaskSolver}.
 */
final class CutSetTreeQueries {

    private static final double DIAG_SECTION_METERS = 22.627416997969522;

    private CutSetTreeQueries() {
    }

    static boolean evictOutOfHorizonRoots(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            double evictHorizonMeters,
            List<Long> descScratch,
            PrimitiveLongHashSet retireSet) {
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        double fallbackMaxDist = radii.r1Blocks() + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
        double evictHorizonSq = evictHorizonMeters * evictHorizonMeters;
        double fallbackMaxDistSq = fallbackMaxDist * fallbackMaxDist;
        boolean vramPressure = directive.pEvict() >= 0.75;
        boolean canAdmitReplacement = !directive.admissionPaused() && directive.maxNewAdmissionSlots() > 0;
        List<Long> evictRoots = new ArrayList<>();
        boolean anySurvivingFallbackL1 = false;
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            PyramidResidencyCache.NodeEntry root = cache.rootEntryAt(i);
            if (root == null) {
                continue;
            }
            long rootKey = root.tieredKey;
            double distSq = CutSetMaskSolver.nearestHorizDistSq(root.canonicalKey, camera);
            if (distSq > evictHorizonSq) {
                evictRoots.add(rootKey);
                continue;
            }
            if (rootShift > 0 && root.nodeShift == 0 && root.tier == ResidencyTier.L1_2M) {
                if (isOverlappedByActiveSuperNode(root.canonicalKey, rootShift, cache)) {
                    evictRoots.add(rootKey);
                    continue;
                }
                if (distSq > fallbackMaxDistSq
                        && (vramPressure
                                || (canAdmitReplacement
                                        && isSuperHandoffReadyForFallback(
                                                root.canonicalKey, rootShift, cache, dataSource)))) {
                    evictRoots.add(rootKey);
                    continue;
                }
                anySurvivingFallbackL1 = true;
            }
        }
        for (long rootKey : evictRoots) {
            descScratch.clear();
            cache.collectDescendants(rootKey, descScratch);
            retireSet.addAll(descScratch);
            retireSet.add(rootKey);
        }
        return anySurvivingFallbackL1;
    }

    private static boolean isOverlappedByActiveSuperNode(
            long canonicalSecKey, int rootShift, PyramidResidencyCache cache) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancTiered = PackedNodeKey.withTier(
                    PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null && anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Verifies that retiring a fallback {@code L1_2M} root past {@code r1 + 24 m} will be
     * immediately covered by a ready (non-quarantined) super-node chain rather than leaving a
     * permanent hole under a partially rolled-up {@code DORMANT_HIDDEN} {@code L4}/{@code L3} parent.
     */
    private static boolean isSuperHandoffReadyForFallback(
            long canonicalSecKey,
            int rootShift,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        boolean anyDormantAncestor = false;
        int deepestDormantShift = rootShift + 1;
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancCanonical = PackedNodeKey.fromSection(pShift, sx, sy, sz);
            long ancTiered = PackedNodeKey.withTier(ancCanonical, ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null) {
                if (pShift == 2) {
                    // Resident DORMANT_HIDDEN L2 owns this cell; let coarsenParent(L2) or reparent adopt it atomically.
                    return false;
                }
                anyDormantAncestor = true;
                deepestDormantShift = Math.min(deepestDormantShift, pShift);
            }
        }
        int checkTopShift = anyDormantAncestor ? (deepestDormantShift - 1) : rootShift;
        for (int pShift = checkTopShift; pShift >= 2; pShift--) {
            long ancCanonical = PackedNodeKey.fromSection(pShift, sx, sy, sz);
            long ancTiered = PackedNodeKey.withTier(ancCanonical, ResidencyTier.SUPER);
            if (cache.isInQuarantine(ancTiered)) {
                return false;
            }
            if (!dataSource.hasNodeData(ancCanonical, ResidencyTier.SUPER)) {
                dataSource.isDataLoadPending(ancCanonical, ResidencyTier.SUPER);
                return false;
            }
        }
        return true;
    }

    static List<CutSetMaskSolver.CoarsenCandidate> collectCoarsenCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        return collectCoarsenCandidates(
                cache, camera, radii, mask, dataSource, directive, pacing, 0L,
                descScratch, desiredScratch, retireSet, unhideSet);
    }

    static List<CutSetMaskSolver.CoarsenCandidate> collectCoarsenCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        int n = entries.size();
        if (n == 0) {
            return List.of();
        }
        boolean pressureOrZoom = directive.targetRetireSlots() > 0
                || camera.zoomActive()
                || cache.activeZoomExtraSlots() > 0;
        int scanCap = pacing != null ? pacing.beginCoarsenSlice(n, pressureOrZoom) : n;
        boolean rollingSlice = pacing != null && scanCap < n;
        int start = rollingSlice ? Math.floorMod(pacing.coarsenCursor(), n) : 0;
        long scanBudgetNs = rollingSlice
                ? (solveDeadlineNanos > 0L
                        ? pacing.remainingPhaseBudgetNanos(solveDeadlineNanos, pacing.coarsenScanBudgetNanos())
                        : pacing.coarsenScanBudgetNanos())
                : 0L;
        if (scanBudgetNs < 0L) {
            pacing.recordSoftBudgetDeferral();
            return List.of();
        }
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.CoarsenCandidate> candidates = new ArrayList<>();
        PrimitiveLongHashSet blockedColumns = null;
        PrimitiveLongHashSet seenKeys = rollingSlice ? pacing.acquireSeenKeys() : null;
        PrimitiveLongHashSet completedCols = rollingSlice ? pacing.acquireCompletedCols() : null;
        long dataRev = dataSource.dataRevision();
        boolean retireEmpty = retireSet.isEmpty();
        boolean unhideEmpty = unhideSet.isEmpty();
        double r1FineSq = radii.r1Fine1mBlocks() * radii.r1Fine1mBlocks();

        int checkFloor = solveDeadlineNanos > 0L ? 64 : 256;
        int checkMask = solveDeadlineNanos > 0L ? 63 : 255;
        int scanned = 0;
        for (; scanned < scanCap; scanned++) {
            if (scanBudgetNs > 0L && scanned >= checkFloor && (scanned & checkMask) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry e = entries.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || (e.childCount == 0 && !e.hiddenEmptyRefined)) {
                continue;
            }
            if (!pressureOrZoom && canFastRejectCoarsenByDistance(e, camera, radii, mask, r1FineSq)) {
                continue;
            }
            if (e.nodeShift > 0 && seenKeys != null && !seenKeys.isEmpty() && seenKeys.contains(e.tieredKey)) {
                continue;
            }
            if ((!retireEmpty && retireSet.contains(e.tieredKey))
                    || (!unhideEmpty && unhideSet.contains(e.tieredKey))
                    || (!e.hiddenEmptyRefined && !CutSetMaskSolver.hasNonRetiredChild(e, retireSet))) {
                continue;
            }
            if (e.nodeShift > 0 && hasAnyL0Overlap(e.canonicalKey, mask, dataSource)) {
                if (blockedColumns == null) {
                    blockedColumns = pacing != null ? pacing.acquireBlockedCols() : new PrimitiveLongHashSet(8);
                }
                blockedColumns.add(CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false));
                continue;
            }
            if (e.nodeShift == 0 && mask.isL0Known(
                    PackedNodeKey.originSectionX(e.canonicalKey),
                    PackedNodeKey.originSectionY(e.canonicalKey),
                    PackedNodeKey.originSectionZ(e.canonicalKey))) {
                continue;
            }
            CutSetMaskSolver.CoarsenCandidate cand = evaluateCoarsenEntry(
                    e, cache, camera, radii, dataSource, dataRev, directive, descScratch, desiredScratch, retireSet);
            if (cand == null) {
                continue;
            }
            candidates.add(cand);
            if (rollingSlice && e.nodeShift > 0) {
                if (seenKeys != null) {
                    seenKeys.add(e.tieredKey);
                }
                long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                if (completedCols.add(colKey)) {
                    boolean blocked = completeSiblingNyCoarsen(
                            e, cache, camera, radii, mask, dataSource, dataRev, directive, descScratch, desiredScratch,
                            retireSet, unhideSet, retireEmpty, unhideEmpty, seenKeys, candidates);
                    if (blocked) {
                        if (blockedColumns == null) {
                            blockedColumns = pacing != null ? pacing.acquireBlockedCols() : new PrimitiveLongHashSet(8);
                        }
                        blockedColumns.add(colKey);
                    }
                }
            }
        }
        if (pacing != null) {
            pacing.advanceCoarsenCursor(start, scanned, n);
        }
        if (blockedColumns != null && !candidates.isEmpty()) {
            PrimitiveLongHashSet blocked = blockedColumns;
            candidates.removeIf(c -> blocked.contains(
                    CutSetMaskSolver.horizontalColumnGroupKey(c.parent().canonicalKey, false)));
        }
        return candidates;
    }

    private static boolean canFastRejectCoarsenByDistance(
            PyramidResidencyCache.NodeEntry e,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            double r1FineSq) {
        if (e.nodeShift == 0) {
            return CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) <= r1FineSq;
        }
        int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
        int ext = 1 << e.nodeShift;
        if (mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return false;
        }
        double minDist = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
        int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
        double maxFarChildOffset = ((1 << e.nodeShift) - (1 << childShift)) * DIAG_SECTION_METERS;
        double rejectDist = Math.min(
                minDist, minDist * 1.25 + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS - maxFarChildOffset);
        return rejectDist > 0.0
                && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) <= rejectDist * rejectDist;
    }

    private static void evaluateEntryWithDataInto(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache.NodeEntry e,
            PyramidDataSource dataSource,
            long dataRev,
            LodDesiredField.MutableDesiredNodeResult out) {
        int packedDelta;
        if (e.nodeShift <= 0) {
            packedDelta = 0;
        } else if (dataRev > 0L && e.cachedDeltaRev == dataRev) {
            packedDelta = e.cachedPackedDelta;
        } else {
            packedDelta = dataSource.packedDeltaXzYU16(e.canonicalKey);
            if (dataRev > 0L) {
                e.cachedPackedDelta = packedDelta;
                e.cachedDeltaRev = dataRev;
            }
        }
        LodDesiredField.evaluateNodeMetersInto(
                camera, radii, e.canonicalKey,
                VclodV5Codec.decodeDeltaMeters(packedDelta & 0xFF),
                VclodV5Codec.decodeDeltaMeters((packedDelta >>> 8) & 0xFF),
                out);
    }

    private static CutSetMaskSolver.CoarsenCandidate evaluateCoarsenEntry(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet) {
        evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
        double dist = desiredScratch.nearestDistMeters;
        boolean distanceEligible;
        if (e.nodeShift == 0) {
            double thresh = radii.r1Fine1mBlocks()
                    + (directive.admissionPaused() ? 0.0 : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS);
            distanceEligible = !desiredScratch.fine1mDesired && dist > thresh;
        } else {
            double ringR = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
            double hyst = directive.admissionPaused() ? 0.0 : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
            int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
            boolean farChildOutOfRing = !desiredScratch.zoomBoosted
                    && dist >= ringR - 16.0
                    && CutSetMaskSolver.farthestChildHorizDist(e.canonicalKey, childShift, camera)
                            > ringR * 1.25 + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
            distanceEligible = farChildOutOfRing
                    || (desiredScratch.desiredLod >= e.lodLevel && dist > ringR + hyst);
        }
        if (!distanceEligible && directive.targetRetireSlots() == 0 && cache.activeZoomExtraSlots() == 0) {
            return null;
        }
        descScratch.clear();
        collectNonRetiredDescendants(e.tieredKey, cache, retireSet, descScratch);
        if (descScratch.isEmpty()) {
            if (e.hiddenEmptyRefined && e.childCount == 0 && distanceEligible) {
                return new CutSetMaskSolver.CoarsenCandidate(e, dist, 0, false, true);
            }
            return null;
        }
        boolean anyZoomChild = CutSetMaskSolver.hasAnyZoomBoostedDescendant(descScratch, cache);
        return new CutSetMaskSolver.CoarsenCandidate(e, dist, descScratch.size(), anyZoomChild, distanceEligible);
    }

    private static boolean completeSiblingNyCoarsen(
            PyramidResidencyCache.NodeEntry seed,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            boolean retireEmpty,
            boolean unhideEmpty,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.CoarsenCandidate> candidates) {
        int shift = seed.nodeShift;
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(seed.canonicalKey);
        int nz = PackedNodeKey.nz(seed.canonicalKey);
        int seedNy = PackedNodeKey.ny(seed.canonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (ny == seedNy) {
                continue;
            }
            long sibTiered = PackedNodeKey.withTier(PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null || sib.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || sib.childCount == 0
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!unhideEmpty && unhideSet.contains(sibTiered))
                    || !CutSetMaskSolver.hasNonRetiredChild(sib, retireSet)) {
                continue;
            }
            if (hasAnyL0Overlap(sib.canonicalKey, mask, dataSource)) {
                return true;
            }
            if (seenKeys.contains(sibTiered)) {
                continue;
            }
            CutSetMaskSolver.CoarsenCandidate sibCand = evaluateCoarsenEntry(
                    sib, cache, camera, radii, dataSource, dataRev, directive, descScratch, desiredScratch, retireSet);
            if (sibCand != null) {
                seenKeys.add(sibTiered);
                candidates.add(sibCand);
            }
        }
        return false;
    }

    static List<CutSetMaskSolver.RefineCandidate> collectRefineCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet) {
        return collectRefineCandidates(
                cache, camera, radii, dataSource, dataRev, pacing, 0L, retireSet, hideSet);
    }

    static List<CutSetMaskSolver.RefineCandidate> collectRefineCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet) {
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        int n = entries.size();
        if (n == 0) {
            return List.of();
        }
        boolean zoomActive = camera.zoomActive();
        int scanCap = pacing != null ? pacing.beginRefineSlice(n, zoomActive) : n;
        boolean rollingSlice = pacing != null && scanCap < n;
        int start = rollingSlice ? Math.floorMod(pacing.refineCursor(), n) : 0;
        boolean fastFlight = pacing != null && pacing.isFastFlightBudgetOverrideActive();
        long scanBudgetNs = rollingSlice
                ? (solveDeadlineNanos > 0L
                        ? pacing.remainingPhaseBudgetNanos(solveDeadlineNanos, pacing.refineScanBudgetNanos())
                        : pacing.refineScanBudgetNanos())
                : 0L;
        boolean skipOptionalFine1m = false;
        if (scanBudgetNs < 0L) {
            if (!fastFlight && !zoomActive) {
                pacing.recordSoftBudgetDeferral();
                return List.of();
            }
            // During fast flight or zoom, guarantee a bounded mandatory LOD-ring scan (L4->L3->L2->L1)
            // while skipping optional fine1m upgrades so forward-cone rings never lag.
            scanBudgetNs = CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS;
            skipOptionalFine1m = true;
        } else if (fastFlight && scanBudgetNs > 0L
                && scanBudgetNs < CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS) {
            scanBudgetNs = CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS;
            skipOptionalFine1m = true;
        }
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.RefineCandidate> candidates = new ArrayList<>();
        LodDesiredField.MutableDesiredNodeResult desiredScratch = pacing != null
                ? pacing.acquireRefineDesiredScratch()
                : new LodDesiredField.MutableDesiredNodeResult();
        PrimitiveLongHashSet seenKeys = rollingSlice ? pacing.acquireSeenKeys() : null;
        PrimitiveLongHashSet completedCols = rollingSlice ? pacing.acquireCompletedCols() : null;
        boolean retireEmpty = retireSet.isEmpty();
        boolean hideEmpty = hideSet.isEmpty();
        boolean allowFine1m = camera.allowFine1m() && !skipOptionalFine1m;
        double r1FineMax = Math.min(radii.r1Fine1mBlocks(), radii.r0Blocks() + 96.0);
        double r1FineMaxSq = r1FineMax * r1FineMax;

        int checkFloor = solveDeadlineNanos > 0L ? 64 : 256;
        int checkMask = solveDeadlineNanos > 0L ? 63 : 255;
        int scanned = 0;
        for (; scanned < scanCap; scanned++) {
            if (scanBudgetNs > 0L && scanned >= checkFloor && (scanned & checkMask) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry e = entries.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            if (e.nodeShift == 0) {
                if (!allowFine1m || e.tier != ResidencyTier.L1_2M || e.derivedChild) {
                    continue;
                }
                if (!zoomActive && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) > r1FineMaxSq) {
                    continue;
                }
                if (dataRev > 0L && e.missingFine1mRev == dataRev) {
                    if (pacing != null) {
                        pacing.recordSkippedMissingFine1mLookup();
                    }
                    continue;
                }
                if ((!retireEmpty && retireSet.contains(e.tieredKey))
                        || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                    continue;
                }
                if (!zoomActive) {
                    // When !zoomActive and distSq <= r1FineMaxSq <= r1Fine1mBlocks^2, fine1mDesired is guaranteed true:
                    // probe L1_1M presence first so 99% missing-fine1m entries skip evaluateEntryWithDataInto entirely!
                    if (dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                        evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
                        if (desiredScratch.fine1mDesired) {
                            candidates.add(new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), true));
                        }
                    } else if (dataRev > 0L && !dataSource.isDataLoadPending(e.canonicalKey, ResidencyTier.L1_1M)) {
                        e.missingFine1mRev = dataRev;
                    }
                } else {
                    evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
                    if (!desiredScratch.fine1mDesired) {
                        continue;
                    }
                    if (dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                        candidates.add(new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), true));
                    } else if (dataRev > 0L && !dataSource.isDataLoadPending(e.canonicalKey, ResidencyTier.L1_1M)) {
                        e.missingFine1mRev = dataRev;
                    }
                }
            } else {
                if (!zoomActive) {
                    double maxRefineDist = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii) * 1.26;
                    if (CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) > maxRefineDist * maxRefineDist) {
                        continue;
                    }
                }
                if ((!retireEmpty && retireSet.contains(e.tieredKey))
                        || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                    continue;
                }
                if (seenKeys != null && !seenKeys.isEmpty() && seenKeys.contains(e.tieredKey)) {
                    continue;
                }
                if (tryAddSuperRefineCandidate(e, camera, radii, dataSource, dataRev, desiredScratch, seenKeys, candidates)
                        && rollingSlice) {
                    long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                    if (completedCols.add(colKey)) {
                        completeSiblingNyRefine(
                                e, cache, camera, radii, dataSource, dataRev, desiredScratch,
                                retireSet, hideSet, retireEmpty, hideEmpty, seenKeys, candidates);
                    }
                }
            }
        }
        if (pacing != null) {
            pacing.advanceRefineCursor(start, scanned, n);
        }
        return candidates;
    }

    private static boolean tryAddSuperRefineCandidate(
            PyramidResidencyCache.NodeEntry e,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
        if (desiredScratch.desiredLod >= e.lodLevel) {
            return false;
        }
        double ringR = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
        int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
        boolean farChildWithinRingCap = desiredScratch.zoomBoosted
                || desiredScratch.nearestDistMeters < ringR - 16.0
                || CutSetMaskSolver.farthestChildHorizDist(e.canonicalKey, childShift, camera) <= ringR * 1.25 + 16.0;
        if (!farChildWithinRingCap) {
            return false;
        }
        if (seenKeys != null) {
            seenKeys.add(e.tieredKey);
        }
        candidates.add(new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), false));
        return true;
    }

    private static void completeSiblingNyRefine(
            PyramidResidencyCache.NodeEntry seed,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            boolean retireEmpty,
            boolean hideEmpty,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        int shift = seed.nodeShift;
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(seed.canonicalKey);
        int nz = PackedNodeKey.nz(seed.canonicalKey);
        int seedNy = PackedNodeKey.ny(seed.canonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (ny == seedNy) {
                continue;
            }
            long sibTiered = PackedNodeKey.withTier(PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            if (seenKeys.contains(sibTiered)
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!hideEmpty && hideSet.contains(sibTiered))) {
                continue;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib != null && sib.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                tryAddSuperRefineCandidate(sib, camera, radii, dataSource, dataRev, desiredScratch, seenKeys, candidates);
            }
        }
    }

    static void reconcileL0Precedence(
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats,
            boolean[] pendingWork) {
        if (pacing != null && pacing.hasIncrementalL0Baseline(mask)
                && mask instanceof ColumnEmptyMaskTable maskTable
                && tryIncrementalL0Reconcile(
                        cache, maskTable, dataSource, dataRev, dataRevisionChanged, pacing, solveDeadlineNanos,
                        retireSet, hideSet, unhideSet, plannedHides,
                        urgentSplitNodes, parentsWithVacatedL0, stats, pendingWork)) {
            boolean hadUrgentOrDelta = !urgentSplitNodes.isEmpty() || !parentsWithVacatedL0.isEmpty()
                    || stats[2] > 0 || stats[3] > 0 || pacing.hasDormantDataRevRemaining();
            pacing.recordL0Reconcile(mask, cache, dataRev, urgentSplitNodes, parentsWithVacatedL0, hadUrgentOrDelta);
            return;
        }
        reconcileL0PrecedenceFullScan(
                cache, mask, dataSource, dataRevisionChanged, pacing, retireSet, hideSet, unhideSet, plannedHides,
                urgentSplitNodes, parentsWithVacatedL0, stats);
        if (pacing != null) {
            pacing.recordFullL0ReconcileCount();
            boolean hadUrgentOrDelta = !urgentSplitNodes.isEmpty() || !parentsWithVacatedL0.isEmpty()
                    || stats[2] > 0 || stats[3] > 0;
            pacing.recordL0Reconcile(mask, cache, dataRev, urgentSplitNodes, parentsWithVacatedL0, hadUrgentOrDelta);
        }
    }

    private static boolean tryIncrementalL0Reconcile(
            PyramidResidencyCache cache,
            ColumnEmptyMaskTable maskTable,
            PyramidDataSource dataSource,
            long dataRev,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats,
            boolean[] pendingWork) {
        PrimitiveLongHashSet dirtyCols = pacing.dirtyColsScratch;
        PrimitiveLongList dirtyNodes = pacing.dirtyNodesScratch;
        dirtyCols.clearAndTrim(256);
        dirtyNodes.clear();
        if (!maskTable.copyDirtyColumnsSince(pacing.lastL0MaskDirtySeq(), dirtyCols)
                || !cache.copyDirtyNodesSince(pacing.lastL0CacheDirtySeq(), dirtyNodes)) {
            return false;
        }
        PrimitiveLongHashSet visitedHoriz = pacing.visitedHorizScratch;
        PrimitiveLongHashSet visitedNodes = pacing.visitedNodesScratch;
        visitedHoriz.clearAndTrim(256);
        visitedNodes.clearAndTrim(256);
        boolean checkVacatedOnDirtyCols = dataRevisionChanged
                || !retireSet.isEmpty()
                || maskTable.removalVersion() != pacing.lastL0MaskRemovalVersion();

        if (!dirtyCols.isEmpty()) {
            dirtyCols.forEach(colKey -> {
                int cx = ColumnEmptyMaskTable.unpackColX(colKey);
                int cz = ColumnEmptyMaskTable.unpackColZ(colKey);
                reconcileHorizBucket(
                        PackedNodeKey.columnKey(0, cx, cz), cache, maskTable, dataSource, dataRevisionChanged,
                        checkVacatedOnDirtyCols, retireSet, hideSet, unhideSet, plannedHides,
                        urgentSplitNodes, parentsWithVacatedL0, visitedNodes, stats);
                for (int shift = 2; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
                    long hk = PackedNodeKey.columnKey(shift, cx >> shift, cz >> shift);
                    if (visitedHoriz.add(hk)) {
                        reconcileHorizBucket(
                                hk, cache, maskTable, dataSource, dataRevisionChanged,
                                checkVacatedOnDirtyCols, retireSet, hideSet, unhideSet, plannedHides,
                                urgentSplitNodes, parentsWithVacatedL0, visitedNodes, stats);
                    }
                }
            });
        }
        for (int i = 0, n = dirtyNodes.size(); i < n; i++) {
            reconcileEntryIfUnvisited(
                    cache.entry(dirtyNodes.get(i)), cache, maskTable, dataSource, dataRevisionChanged,
                    true, retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                    visitedNodes, stats);
        }
        PrimitiveLongList deferred = pacing.deferredL0UrgentKeys();
        for (int i = 0, n = deferred.size(); i < n; i++) {
            reconcileEntryIfUnvisited(
                    cache.entry(deferred.get(i)), cache, maskTable, dataSource, true,
                    true, retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                    visitedNodes, stats);
        }
        if (!retireSet.isEmpty()) {
            retireSet.forEach(rk -> {
                PyramidResidencyCache.NodeEntry retired = cache.entry(rk);
                if (retired == null) {
                    return;
                }
                if (retired.parentTieredKey != PyramidResidencyCache.NO_PARENT) {
                    reconcileEntryIfUnvisited(
                            cache.entry(retired.parentTieredKey), cache, maskTable, dataSource, true,
                            true, retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                            visitedNodes, stats);
                } else if (retired.nodeShift == 0 && retired.tier == ResidencyTier.L1_2M) {
                    reconcileResidentSuperAncestors(
                            retired.canonicalKey, cache, maskTable, dataSource,
                            retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                            visitedNodes, stats);
                }
            });
        }
        if (dataRevisionChanged || pacing.hasDormantDataRevRemaining()) {
            List<PyramidResidencyCache.NodeEntry> dormantSupers = cache.dormantSuperEntries();
            int totalDormant = dormantSupers.size();
            int sliceCap = pacing.beginDormantDataRevSlice(dataRev, dataRevisionChanged, totalDormant);
            if (sliceCap > 0) {
                long dormantBudgetNs = solveDeadlineNanos > 0L
                        ? pacing.remainingPhaseBudgetNanos(
                                solveDeadlineNanos, CutSetSolverPacingState.DORMANT_RECONCILE_BUDGET_NANOS)
                        : 0L;
                if (dormantBudgetNs < 0L) {
                    pacing.recordSoftBudgetDeferral();
                    pendingWork[0] = true;
                } else {
                    int start = Math.floorMod(pacing.dormantDataRevCursor(), totalDormant);
                    long startNs = dormantBudgetNs > 0L ? System.nanoTime() : 0L;
                    int scanned = 0;
                    for (; scanned < sliceCap; scanned++) {
                        if (dormantBudgetNs > 0L && scanned >= 8 && (scanned & 7) == 0
                                && (System.nanoTime() - startNs) >= dormantBudgetNs) {
                            pacing.recordSoftBudgetDeferral();
                            break;
                        }
                        int idx = start + scanned;
                        if (idx >= totalDormant) {
                            idx -= totalDormant;
                        }
                        reconcileEntryIfUnvisited(
                                dormantSupers.get(idx), cache, maskTable, dataSource, true,
                                true, retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                                visitedNodes, stats);
                    }
                    pacing.advanceDormantDataRevCursor(start, scanned, totalDormant);
                    if (pacing.hasDormantDataRevRemaining()) {
                        pendingWork[0] = true;
                    }
                }
            }
        }
        int skipped = Math.max(0, cache.residentNodeCount() - visitedNodes.size());
        if (skipped > 0) {
            pacing.recordL0AabbSkippedNodes(skipped);
        }
        pacing.recordIncrementalL0ReconcileCount();
        return true;
    }

    private static void reconcileHorizBucket(
            long horizKey,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            boolean checkVacatedParents,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        for (PyramidResidencyCache.NodeEntry e = cache.firstInHorizColumn(horizKey); e != null; e = e.horizNext) {
            reconcileEntryIfUnvisited(
                    e, cache, mask, dataSource, dataRevisionChanged, checkVacatedParents,
                    retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                    visitedNodes, stats);
        }
    }

    private static void reconcileEntryIfUnvisited(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            boolean checkVacatedParents,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        if (e == null || !visitedNodes.add(e.tieredKey)) {
            return;
        }
        if (!retireSet.isEmpty() && retireSet.contains(e.tieredKey)) {
            return;
        }
        reconcileSingleEntry(
                e, cache, mask, dataSource, dataRevisionChanged, checkVacatedParents,
                retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0, stats);
    }

    private static void reconcileResidentSuperAncestors(
            long canonicalSecKey,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        for (int pShift = 2; pShift <= PackedNodeKey.MAX_NODE_SHIFT; pShift++) {
            long ancTiered = PackedNodeKey.withTier(
                    PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                reconcileEntryIfUnvisited(
                        anc, cache, mask, dataSource, true, true,
                        retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0,
                        visitedNodes, stats);
            }
        }
    }

    private static void reconcileL0PrecedenceFullScan(
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats) {
        boolean useUnionAabb = false;
        boolean unionEmpty = false;
        int uMinX = 0;
        int uMaxX = 0;
        int uMinZ = 0;
        int uMaxZ = 0;
        if (pacing != null) {
            int[] box = pacing.unionAabbScratch;
            useUnionAabb = pacing.populateUnionL0Aabb(mask, box);
            if (useUnionAabb) {
                uMinX = box[0];
                uMaxX = box[1];
                uMinZ = box[2];
                uMaxZ = box[3];
                unionEmpty = uMinX > uMaxX || uMinZ > uMaxZ;
            }
        }
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        boolean retireEmpty = retireSet.isEmpty();
        int aabbSkipped = 0;
        for (int i = 0, n = entries.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = entries.get(i);
            if (useUnionAabb) {
                int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
                int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
                int ext = 1 << e.nodeShift;
                boolean disjoint = unionEmpty
                        || (x0 + ext) <= uMinX || x0 > uMaxX
                        || (z0 + ext) <= uMinZ || z0 > uMaxZ;
                if (disjoint) {
                    if (e.nodeShift == 0) {
                        if (!e.hiddenByL0) {
                            aabbSkipped++;
                            continue;
                        }
                    } else if (e.childCount == 0) {
                        if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                            aabbSkipped++;
                            continue;
                        }
                    } else if (!e.hadL0SkippedChild && !dataRevisionChanged) {
                        aabbSkipped++;
                        continue;
                    }
                }
            }
            if (!retireEmpty && retireSet.contains(e.tieredKey)) {
                continue;
            }
            reconcileSingleEntry(
                    e, cache, mask, dataSource, dataRevisionChanged, true,
                    retireSet, hideSet, unhideSet, plannedHides, urgentSplitNodes, parentsWithVacatedL0, stats);
        }
        if (pacing != null && aabbSkipped > 0) {
            pacing.recordL0AabbSkippedNodes(aabbSkipped);
        }
    }

    private static void reconcileSingleEntry(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            boolean checkVacatedParents,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats) {
        if (e.nodeShift == 0) {
            reconcileShift0L0Precedence(e, cache, mask, retireSet, hideSet, unhideSet, plannedHides, stats);
        } else if (e.childCount == 0) {
            CutSetMaskSolver.L0Coverage cov = classifyL0Coverage(e.canonicalKey, mask, dataSource);
            if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
                if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
                    stats[2]++;
                }
            } else if (cov == CutSetMaskSolver.L0Coverage.NONE) {
                if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                    if (e.hiddenEmptyRefined) {
                        if (dataRevisionChanged
                                && hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                            parentsWithVacatedL0.add(e);
                        }
                    } else {
                        unhideSet.add(e.tieredKey);
                        stats[3]++;
                    }
                }
            } else {
                urgentSplitNodes.add(e);
            }
        } else if (checkVacatedParents
                && (e.hadL0SkippedChild || dataRevisionChanged)
                && hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
            parentsWithVacatedL0.add(e);
        }
    }

    private static void reconcileShift0L0Precedence(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            int[] stats) {
        int sx = PackedNodeKey.originSectionX(e.canonicalKey);
        int sy = PackedNodeKey.originSectionY(e.canonicalKey);
        int sz = PackedNodeKey.originSectionZ(e.canonicalKey);
        if (mask.isL0Known(sx, sy, sz)) {
            if (e.tier == ResidencyTier.L1_1M) {
                retireSet.add(e.tieredKey);
                PyramidResidencyCache.NodeEntry l12mParent = cache.entry(e.parentTieredKey);
                if (l12mParent != null && !retireSet.contains(l12mParent.tieredKey)) {
                    CutSetMaskSolver.recordHide(l12mParent, true, false, hideSet, plannedHides);
                }
                stats[2]++;
            } else if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
                stats[2]++;
            } else if (e.childCount == 0 && !e.hiddenByL0) {
                CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
            }
        } else if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                && e.hiddenByL0
                && !CutSetMaskSolver.hasNonRetiredChild(e, retireSet)) {
            unhideSet.add(e.tieredKey);
            stats[3]++;
        }
    }

    static boolean hasNonRetiredFallbackRootInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        return cache.fallbackL1Index().hasNonRetiredInBounds(boundsCanonicalKey, cache, retireSet);
    }

    static void collectNonRetiredFallbackRootsInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
        cache.fallbackL1Index().collectNonRetiredInBounds(boundsCanonicalKey, cache, retireSet, out);
    }

    static void collectNonRetiredDescendants(
            long parentKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
        PyramidResidencyCache.NodeEntry parent = cache.entry(parentKey);
        if (parent == null || parent.childCount == 0) {
            return;
        }
        boolean retireEmpty = retireSet.isEmpty();
        for (int i = 0; i < parent.childCount; i++) {
            long ck = parent.childTieredKeys[i];
            if (retireEmpty || !retireSet.contains(ck)) {
                collectNonRetiredDescendants(ck, cache, retireSet, out);
                out.add(ck);
            }
        }
    }

    static boolean hasUncoveredNonL0SubCell(
            PyramidResidencyCache.NodeEntry parent,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        if (parent.nodeShift <= 0) {
            return false;
        }
        int childShift = parent.nodeShift == 2 ? 0 : (parent.nodeShift - 1);
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int x0 = PackedNodeKey.originSectionX(parent.canonicalKey);
        int y0 = PackedNodeKey.originSectionY(parent.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(parent.canonicalKey);
        int ext = PackedNodeKey.extentSections(parent.canonicalKey);
        int step = 1 << childShift;
        boolean retireEmpty = retireSet.isEmpty();
        if (childShift == 0) {
            for (int sx = x0; sx < x0 + ext; sx++) {
                for (int sz = z0; sz < z0 + ext; sz++) {
                    int knownBits = mask.columnRangeKnownEmptyBits16(sx, sz, y0, ext) & 0xFFFF;
                    for (int off = 0; off < ext; off++) {
                        if ((knownBits & (1 << off)) != 0) {
                            continue;
                        }
                        int sy = y0 + off;
                        long subCanonical = PackedNodeKey.packLod0(sx, sy, sz);
                        long subTiered = PackedNodeKey.withTier(subCanonical, ResidencyTier.L1_2M);
                        if (cache.isResident(subTiered) && (retireEmpty || !retireSet.contains(subTiered))) {
                            continue;
                        }
                        if (dataSource.hasNonEmptyTerrainInBounds(subCanonical)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sy = y0; sy < y0 + ext; sy += step) {
                for (int sz = z0; sz < z0 + ext; sz += step) {
                    long subCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    long subTiered = PackedNodeKey.withTier(subCanonical, childTier);
                    if (cache.isResident(subTiered) && (retireEmpty || !retireSet.contains(subTiered))) {
                        continue;
                    }
                    if (!dataSource.hasNonEmptyTerrainInBounds(subCanonical)) {
                        continue;
                    }
                    if (classifyL0Coverage(subCanonical, mask, dataSource) == CutSetMaskSolver.L0Coverage.ALL_L0) {
                        continue;
                    }
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Exact equivalence to {@code classifyL0Coverage(canonicalKey, mask, dataSource) != NONE}
     * clamped strictly to the live L0 XZ AABB so straddling super-nodes skip out-of-AABB columns
     * without invoking {@link ColumnEmptyMaskView#columnRangeKnownEmptyBits16}.
     */
    static boolean hasAnyL0Overlap(
            long canonicalKey, ColumnEmptyMaskView mask, PyramidDataSource dataSource) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        int ext = PackedNodeKey.extentSections(stripped);
        if (!mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return false;
        }
        int sxStart = x0;
        int sxEnd = x0 + ext;
        int szStart = z0;
        int szEnd = z0 + ext;
        if (mask.hasLiveL0Bounds()) {
            sxStart = Math.max(sxStart, mask.minL0Cx());
            sxEnd = Math.min(sxEnd, mask.maxL0Cx() + 1);
            szStart = Math.max(szStart, mask.minL0Cz());
            szEnd = Math.min(szEnd, mask.maxL0Cz() + 1);
            if (sxStart >= sxEnd || szStart >= szEnd) {
                return false;
            }
        }
        for (int sx = sxStart; sx < sxEnd; sx++) {
            for (int sz = szStart; sz < szEnd; sz++) {
                int bits = mask.columnRangeKnownEmptyBits16(sx, sz, y0, ext);
                int knownBits = bits & 0xFFFF;
                if (knownBits == 0) {
                    continue;
                }
                int emptyBits = (bits >>> 16) & 0xFFFF;
                if ((knownBits & ~emptyBits) != 0) {
                    return true;
                }
                int ke = knownBits & emptyBits;
                while (ke != 0) {
                    int off = Integer.numberOfTrailingZeros(ke);
                    ke &= ke - 1;
                    if (dataSource.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(sx, y0 + off, sz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    static CutSetMaskSolver.L0Coverage classifyL0Coverage(
            long canonicalKey, ColumnEmptyMaskView mask, PyramidDataSource dataSource) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        int ext = PackedNodeKey.extentSections(stripped);
        if (!mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return CutSetMaskSolver.L0Coverage.NONE;
        }
        int fullRangeMask = (1 << ext) - 1;
        boolean sawL0 = false;
        boolean sawNonL0 = false;
        for (int sx = x0; sx < x0 + ext; sx++) {
            for (int sz = z0; sz < z0 + ext; sz++) {
                int bits = mask.columnRangeKnownEmptyBits16(sx, sz, y0, ext);
                int knownBits = bits & 0xFFFF;
                if (knownBits == 0) {
                    if (sawNonL0) {
                        continue;
                    }
                    for (int sy = y0; sy < y0 + ext; sy++) {
                        if (dataSource.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(sx, sy, sz))) {
                            sawNonL0 = true;
                            if (sawL0) {
                                return CutSetMaskSolver.L0Coverage.PARTIAL;
                            }
                            break;
                        }
                    }
                    continue;
                }
                int emptyBits = (bits >>> 16) & 0xFFFF;
                if ((knownBits & ~emptyBits) != 0) {
                    sawL0 = true;
                    if (sawNonL0) {
                        return CutSetMaskSolver.L0Coverage.PARTIAL;
                    }
                }
                int unknownBits = fullRangeMask & ~knownBits;
                if (unknownBits != 0 && !sawNonL0) {
                    int u = unknownBits;
                    while (u != 0) {
                        int off = Integer.numberOfTrailingZeros(u);
                        u &= u - 1;
                        if (dataSource.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(sx, y0 + off, sz))) {
                            sawNonL0 = true;
                            if (sawL0) {
                                return CutSetMaskSolver.L0Coverage.PARTIAL;
                            }
                            break;
                        }
                    }
                }
                int knownEmptyBits = knownBits & emptyBits;
                if (!sawL0 && knownEmptyBits != 0) {
                    int ke = knownEmptyBits;
                    while (ke != 0) {
                        int off = Integer.numberOfTrailingZeros(ke);
                        ke &= ke - 1;
                        if (dataSource.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(sx, y0 + off, sz))) {
                            sawL0 = true;
                            if (sawNonL0) {
                                return CutSetMaskSolver.L0Coverage.PARTIAL;
                            }
                            break;
                        }
                    }
                }
            }
        }
        return sawL0 ? CutSetMaskSolver.L0Coverage.ALL_L0 : CutSetMaskSolver.L0Coverage.NONE;
    }

    static List<CutSetMaskSolver.CoarsenColumnGroup> groupCoarsenCandidatesByColumn(
            List<CutSetMaskSolver.CoarsenCandidate> candidates) {
        int n = candidates.size();
        if (n == 0) {
            return List.of();
        }
        if (n == 1) {
            CutSetMaskSolver.CoarsenCandidate c = candidates.get(0);
            return List.of(new CutSetMaskSolver.CoarsenColumnGroup(
                    List.of(c), c.distanceEligible(), c.parent().nodeShift, c.distMeters(), c.zoomBoosted()));
        }
        List<List<CutSetMaskSolver.CoarsenCandidate>> buckets = groupByColumnKeySplitMix(
                candidates, c -> CutSetMaskSolver.horizontalColumnGroupKey(c.parent().canonicalKey, false));
        List<CutSetMaskSolver.CoarsenColumnGroup> groups = new ArrayList<>(buckets.size());
        for (int b = 0, bn = buckets.size(); b < bn; b++) {
            List<CutSetMaskSolver.CoarsenCandidate> members = buckets.get(b);
            boolean anyDist = false;
            boolean anyZoom = false;
            double maxDist = Double.NEGATIVE_INFINITY;
            int shift = members.get(0).parent().nodeShift;
            for (int i = 0, m = members.size(); i < m; i++) {
                CutSetMaskSolver.CoarsenCandidate c = members.get(i);
                anyDist |= c.distanceEligible();
                anyZoom |= c.zoomBoosted();
                if (c.distMeters() > maxDist) {
                    maxDist = c.distMeters();
                }
            }
            groups.add(new CutSetMaskSolver.CoarsenColumnGroup(members, anyDist, shift, maxDist, anyZoom));
        }
        groups.sort((a, b) -> {
            if (a.distanceEligible() != b.distanceEligible()) {
                return a.distanceEligible() ? -1 : 1;
            }
            int cmpShift = Integer.compare(a.nodeShift(), b.nodeShift());
            if (cmpShift != 0) {
                return cmpShift;
            }
            return Double.compare(b.maxDistMeters(), a.maxDistMeters());
        });
        return groups;
    }

    static List<CutSetMaskSolver.RefineColumnGroup> groupRefineCandidatesByColumn(
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        int n = candidates.size();
        if (n == 0) {
            return List.of();
        }
        if (n == 1) {
            CutSetMaskSolver.RefineCandidate c = candidates.get(0);
            return List.of(new CutSetMaskSolver.RefineColumnGroup(
                    List.of(c), c.fine1mUpgrade(), c.desired().zoomBoosted(), c.desired().nearestDistMeters()));
        }
        List<List<CutSetMaskSolver.RefineCandidate>> buckets = groupByColumnKeySplitMix(
                candidates, c -> CutSetMaskSolver.horizontalColumnGroupKey(c.node().canonicalKey, c.fine1mUpgrade()));
        List<CutSetMaskSolver.RefineColumnGroup> groups = new ArrayList<>(buckets.size());
        for (int b = 0, bn = buckets.size(); b < bn; b++) {
            groups.add(toRefineColumnGroup(buckets.get(b)));
        }
        groups.sort((a, b) -> {
            // Mandatory LOD-ring refinements (L4->L3->L2->L1) strictly precede optional L1_2M->L1_1M polish
            // so close fine1m upgrades never starve approaching L2->L1 ring boundaries during 90 m/s flight.
            if (a.fine1mUpgrade() != b.fine1mUpgrade()) {
                return a.fine1mUpgrade() ? 1 : -1;
            }
            if (a.anyZoomBoosted() != b.anyZoomBoosted()) {
                return a.anyZoomBoosted() ? -1 : 1;
            }
            return Double.compare(a.minDistMeters(), b.minDistMeters());
        });
        return groups;
    }

    /**
     * Zero-boxing open-addressing SplitMix64 column grouper preserving first-seen bucket order without
     * {@code HashMap.treeifyBin} bucket collisions along straight-Z packed column keys.
     */
    private static <T> List<List<T>> groupByColumnKeySplitMix(List<T> items, ToLongFunction<T> keyFn) {
        int n = items.size();
        int cap = Math.max(8, Integer.highestOneBit(Math.max(4, n * 2) - 1) << 1);
        int mask = cap - 1;
        long[] tableKeys = new long[cap];
        int[] tableGroupPlusOne = new int[cap];
        List<List<T>> buckets = new ArrayList<>(Math.min(n, 32));
        for (int i = 0; i < n; i++) {
            T item = items.get(i);
            long gk = keyFn.applyAsLong(item);
            int slot = PrimitiveLongHashSet.mix(gk) & mask;
            int gIdx;
            while (true) {
                int encoded = tableGroupPlusOne[slot];
                if (encoded == 0) {
                    gIdx = buckets.size();
                    tableKeys[slot] = gk;
                    tableGroupPlusOne[slot] = gIdx + 1;
                    buckets.add(new ArrayList<>(4));
                    break;
                }
                if (tableKeys[slot] == gk) {
                    gIdx = encoded - 1;
                    break;
                }
                slot = (slot + 1) & mask;
            }
            buckets.get(gIdx).add(item);
        }
        return buckets;
    }

    private static CutSetMaskSolver.RefineColumnGroup toRefineColumnGroup(
            List<CutSetMaskSolver.RefineCandidate> members) {
        boolean fine1m = members.get(0).fine1mUpgrade();
        boolean anyZoom = false;
        double minDist = Double.POSITIVE_INFINITY;
        for (int i = 0, m = members.size(); i < m; i++) {
            CutSetMaskSolver.RefineCandidate c = members.get(i);
            anyZoom |= c.desired().zoomBoosted();
            if (c.desired().nearestDistMeters() < minDist) {
                minDist = c.desired().nearestDistMeters();
            }
        }
        return new CutSetMaskSolver.RefineColumnGroup(members, fine1m, anyZoom, minDist);
    }
}
