package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadDirection;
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

    private CutSetTreeQueries() {}

    static boolean evictOutOfHorizonRoots(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            double evictHorizonMeters,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet) {
        if (pacing != null && pacing.shouldSkipOutOfHorizonEvict()) {
            return cache.hasFallbackL1Roots();
        }
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        double fallbackMaxDist =
                radii.r1Blocks() + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
        double evictHorizonSq = evictHorizonMeters * evictHorizonMeters;
        double fallbackMaxDistSq = fallbackMaxDist * fallbackMaxDist;
        boolean vramPressure = directive.pEvict() >= 0.75;
        boolean checkFallback = rootShift > 0 && cache.hasFallbackL1Roots();
        List<Long> evictRoots = null;
        boolean anySurvivingFallbackL1 = false;
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            PyramidResidencyCache.NodeEntry root = cache.rootEntryAt(i);
            if (root == null) {
                continue;
            }
            long rootKey = root.tieredKey;
            double distSq = CutSetMaskSolver.nearestHorizDistSq(root.canonicalKey, camera);
            if (distSq > evictHorizonSq) {
                if (evictRoots == null) {
                    evictRoots = new ArrayList<>(4);
                }
                evictRoots.add(rootKey);
                continue;
            }
            if (checkFallback && root.nodeShift == 0 && root.tier == ResidencyTier.L1_2M) {
                if (isOverlappedByActiveSuperNode(root.canonicalKey, rootShift, cache)) {
                    if (evictRoots == null) {
                        evictRoots = new ArrayList<>(4);
                    }
                    evictRoots.add(rootKey);
                    continue;
                }
                // Under normal operation (!vramPressure), never eagerly evict in-horizon fallback
                // L1_2M roots before Phase 5/6 atomically commits their covering replacement
                // super-node; retire out-of-range fallbacks under VRAM pressure or whenever another
                // ny slice in the same horizontal column already has an ACTIVE L2/L3/L4 super-node.
                if (distSq > fallbackMaxDistSq
                        && (vramPressure
                                || CutSetUrgentSplitPlanner.hasActiveSuperInHorizontalColumn(
                                        PackedNodeKey.originSectionX(root.canonicalKey),
                                        PackedNodeKey.originSectionZ(root.canonicalKey),
                                        camera.minSecY(),
                                        camera.maxSecY(),
                                        rootShift,
                                        cache,
                                        null,
                                        null,
                                        retireSet)
                                || CutSetFallbackHandoffPlanner.isConfirmedEmptyRolledUpSuperSlice(
                                        root.canonicalKey,
                                        camera,
                                        rootShift,
                                        cache,
                                        dataSource,
                                        retireSet))) {
                    if (evictRoots == null) {
                        evictRoots = new ArrayList<>(4);
                    }
                    evictRoots.add(rootKey);
                    continue;
                }
                anySurvivingFallbackL1 = true;
            }
        }
        if (evictRoots != null) {
            List<Long> descScratch = new ArrayList<>();
            for (long rootKey : evictRoots) {
                descScratch.clear();
                cache.collectDescendants(rootKey, descScratch);
                retireSet.addAll(descScratch);
                retireSet.add(rootKey);
            }
        }
        return anySurvivingFallbackL1;
    }

    private static boolean isOverlappedByActiveSuperNode(
            long canonicalSecKey, int rootShift, PyramidResidencyCache cache) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null && anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                return true;
            }
        }
        return false;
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
                cache,
                camera,
                radii,
                mask,
                dataSource,
                directive,
                pacing,
                0L,
                descScratch,
                desiredScratch,
                retireSet,
                unhideSet,
                null);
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
            PrimitiveLongHashSet unhideSet,
            boolean[] pendingWork) {
        List<PyramidResidencyCache.NodeEntry> dormantSupers = cache.dormantSuperEntries();
        List<PyramidResidencyCache.NodeEntry> activeFine1m = cache.activeFine1mEntries();
        int dormantCount = dormantSupers.size();
        int fineCount = activeFine1m.size();
        boolean vramPressure = directive.targetRetireSlots() > 0;
        boolean hasZoomCleanup =
                cache.activeZoomExtraSlots() > 0
                        && (!camera.zoomActive()
                                || cache.activeZoomExtraSlots()
                                        > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS);
        int dormantCap =
                pacing != null
                        ? pacing.beginDormantSuperCoarsenSlice(dormantCount, vramPressure)
                        : dormantCount;
        int scanCap =
                fineCount == 0
                        ? 0
                        : (pacing != null
                                ? pacing.beginCoarsenSlice(fineCount, vramPressure)
                                : fineCount);
        if (fineCount == 0 && pacing != null) {
            pacing.clearFine1mCoarsenCycle();
        }
        if (dormantCap == 0 && scanCap == 0 && !hasZoomCleanup) {
            return List.of();
        }
        boolean rollingDormant = pacing != null && dormantCap > 0 && dormantCap < dormantCount;
        boolean rollingSlice = pacing != null && scanCap > 0 && scanCap < fineCount;
        boolean anyRolling = rollingDormant || rollingSlice;
        long scanBudgetNs =
                pacing != null
                        ? (solveDeadlineNanos > 0L
                                ? pacing.remainingPhaseBudgetNanos(
                                        solveDeadlineNanos, pacing.coarsenScanBudgetNanos())
                                : (anyRolling ? pacing.coarsenScanBudgetNanos() : 0L))
                        : 0L;
        if (scanBudgetNs < 0L) {
            if (!vramPressure && !hasZoomCleanup) {
                pacing.recordSoftBudgetDeferral();
                if (pendingWork != null) {
                    pendingWork[0] = true;
                }
                return List.of();
            }
            // Guarantee bounded forward progress for VRAM pressure eviction or zoom-exit cleanup.
            scanBudgetNs = pacing.coarsenScanBudgetNanos();
        }
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.CoarsenCandidate> candidates = new ArrayList<>();
        PrimitiveLongHashSet blockedColumns = null;
        PrimitiveLongHashSet seenKeys =
                (anyRolling || hasZoomCleanup || dormantCap > 0)
                        ? (pacing != null ? pacing.acquireSeenKeys() : new PrimitiveLongHashSet(16))
                        : null;
        PrimitiveLongHashSet completedCols =
                (anyRolling || hasZoomCleanup || dormantCap > 0)
                        ? (pacing != null
                                ? pacing.acquireCompletedCols()
                                : new PrimitiveLongHashSet(16))
                        : null;
        long dataRev = dataSource.readableDataVersion();
        boolean retireEmpty = retireSet.isEmpty();
        boolean unhideEmpty = unhideSet.isEmpty();
        double r1FineSq = radii.r1Fine1mBlocks() * radii.r1Fine1mBlocks();

        int checkFloor = solveDeadlineNanos > 0L ? 64 : 256;
        int checkMask = solveDeadlineNanos > 0L ? 63 : 255;

        // Pass 0: O(activeZoomExtraSlots) direct zoom-exit / over-cap cleanup so stale zoomBoosted
        // nodes never force unbounded full-cache sweeps or leak activeZoomExtraSlots > 0 forever.
        boolean budgetHit = false;
        if (hasZoomCleanup) {
            PrimitiveLongHashSet[] blockedRef = {blockedColumns};
            budgetHit =
                    collectZoomCleanupCandidates(
                            cache,
                            camera,
                            radii,
                            mask,
                            dataSource,
                            dataRev,
                            directive,
                            pacing,
                            solveDeadlineNanos,
                            scanStartNs,
                            scanBudgetNs,
                            descScratch,
                            desiredScratch,
                            retireSet,
                            unhideSet,
                            retireEmpty,
                            unhideEmpty,
                            seenKeys,
                            completedCols,
                            blockedRef,
                            candidates,
                            pendingWork);
            blockedColumns = blockedRef[0];
        }

        // Pass 1: Scan compact DORMANT_HIDDEN super-nodes (L4/L3/L2) first so stale far-ring L2/L3
        // slots
        // coarsen quickly instead of stalling behind tens of thousands of ACTIVE L1 entries in
        // denseEntries.
        int dormantStart =
                rollingDormant ? Math.floorMod(pacing.dormantCoarsenCursor(), dormantCount) : 0;
        int dormantScanned = 0;
        if (!budgetHit && dormantCap > 0) {
            int[] outScan = new int[2]; // [scanned, budgetHitFlag]
            blockedColumns =
                    scanDormantSuperCoarsenPass(
                            dormantSupers,
                            dormantStart,
                            dormantCap,
                            dormantCount,
                            vramPressure,
                            cache,
                            camera,
                            radii,
                            mask,
                            dataSource,
                            dataRev,
                            directive,
                            pacing,
                            scanStartNs,
                            scanBudgetNs,
                            checkFloor,
                            checkMask,
                            r1FineSq,
                            descScratch,
                            desiredScratch,
                            retireSet,
                            unhideSet,
                            retireEmpty,
                            unhideEmpty,
                            seenKeys,
                            completedCols,
                            blockedColumns,
                            candidates,
                            pendingWork,
                            outScan);
            dormantScanned = outScan[0];
            budgetHit = outScan[1] != 0;
        }
        if (pacing != null && dormantCap > 0) {
            pacing.advanceDormantSuperCoarsenCursor(dormantStart, dormantScanned, dormantCount);
        }

        // Pass 2: Compact O(activeL1_1mCount) scan over activeFine1mEntries() -> DORMANT_HIDDEN
        // L1_2M parent.
        int start = rollingSlice ? Math.floorMod(pacing.coarsenCursor(), fineCount) : 0;
        int scanned =
                (!budgetHit && scanCap > 0)
                        ? scanFine1mCoarsenPass(
                                activeFine1m,
                                start,
                                scanCap,
                                fineCount,
                                vramPressure,
                                cache,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                dataRev,
                                directive,
                                scanStartNs,
                                scanBudgetNs,
                                checkFloor,
                                checkMask,
                                r1FineSq,
                                descScratch,
                                desiredScratch,
                                retireSet,
                                unhideSet,
                                retireEmpty,
                                unhideEmpty,
                                seenKeys,
                                candidates)
                        : 0;
        if (pacing != null && scanCap > 0) {
            pacing.advanceCoarsenCursor(start, scanned, fineCount);
        }
        if (blockedColumns != null && !candidates.isEmpty()) {
            PrimitiveLongHashSet blocked = blockedColumns;
            candidates.removeIf(c ->
                    blocked.contains(
                            CutSetMaskSolver.horizontalColumnGroupKey(
                                    c.parent().canonicalKey, false)));
        }
        return candidates;
    }

    private static PrimitiveLongHashSet scanDormantSuperCoarsenPass(
            List<PyramidResidencyCache.NodeEntry> dormantSupers,
            int dormantStart,
            int dormantCap,
            int dormantCount,
            boolean vramPressure,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long scanStartNs,
            long scanBudgetNs,
            int checkFloor,
            int checkMask,
            double r1FineSq,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            boolean retireEmpty,
            boolean unhideEmpty,
            PrimitiveLongHashSet seenKeys,
            PrimitiveLongHashSet completedCols,
            PrimitiveLongHashSet blockedColumns,
            List<CutSetMaskSolver.CoarsenCandidate> candidates,
            boolean[] pendingWork,
            int[] outScan) {
        int dormantScanned = 0;
        boolean[] deferredByCoverage =
                pacing != null ? pacing.coarsenDeferredScratch : new boolean[1];
        for (; dormantScanned < dormantCap; dormantScanned++) {
            if (scanBudgetNs > 0L
                    && dormantScanned >= checkFloor
                    && (dormantScanned & checkMask) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                outScan[1] = 1;
                break;
            }
            int idx = dormantStart + dormantScanned;
            if (idx >= dormantCount) {
                idx -= dormantCount;
            }
            PyramidResidencyCache.NodeEntry e = dormantSupers.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || (e.childCount == 0 && !e.hiddenEmptyRefined)) {
                continue;
            }
            if (!vramPressure && canFastRejectCoarsenByDistance(e, camera, radii, mask, r1FineSq)) {
                continue;
            }
            if (seenKeys != null && !seenKeys.isEmpty() && seenKeys.contains(e.tieredKey)) {
                continue;
            }
            if ((!retireEmpty && retireSet.contains(e.tieredKey))
                    || (!unhideEmpty && unhideSet.contains(e.tieredKey))
                    || (!e.hiddenEmptyRefined
                            && !CutSetMaskSolver.hasNonRetiredChild(e, retireSet))) {
                continue;
            }
            if (hasAnyL0Overlap(e.canonicalKey, mask, dataSource)) {
                blockedColumns = addBlockedColumn(blockedColumns, pacing, e.canonicalKey);
                continue;
            }
            deferredByCoverage[0] = false;
            CutSetMaskSolver.CoarsenCandidate cand =
                    evaluateCoarsenEntry(
                            e,
                            cache,
                            camera,
                            radii,
                            dataSource,
                            dataRev,
                            directive,
                            descScratch,
                            desiredScratch,
                            retireSet,
                            pacing,
                            pendingWork,
                            deferredByCoverage);
            if (cand == null) {
                if (deferredByCoverage[0]) {
                    blockedColumns = addBlockedColumn(blockedColumns, pacing, e.canonicalKey);
                }
                continue;
            }
            candidates.add(cand);
            if (seenKeys != null) {
                seenKeys.add(e.tieredKey);
            }
            if (e.nodeShift > 0) {
                long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                if (completedCols.add(colKey)) {
                    boolean blocked =
                            CutSetColumnAtomicityPlanner.completeSiblingNyCoarsen(
                                    e,
                                    false,
                                    cache,
                                    camera,
                                    radii,
                                    mask,
                                    dataSource,
                                    dataRev,
                                    directive,
                                    pacing,
                                    pendingWork,
                                    deferredByCoverage,
                                    descScratch,
                                    desiredScratch,
                                    retireSet,
                                    unhideSet,
                                    retireEmpty,
                                    unhideEmpty,
                                    seenKeys,
                                    candidates);
                    if (blocked) {
                        blockedColumns = addBlockedColumn(blockedColumns, pacing, e.canonicalKey);
                    }
                }
            }
        }
        outScan[0] = dormantScanned;
        return blockedColumns;
    }

    private static int scanFine1mCoarsenPass(
            List<PyramidResidencyCache.NodeEntry> entries,
            int start,
            int scanCap,
            int n,
            boolean vramPressure,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            long scanStartNs,
            long scanBudgetNs,
            int checkFloor,
            int checkMask,
            double r1FineSq,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            boolean retireEmpty,
            boolean unhideEmpty,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.CoarsenCandidate> candidates) {
        int scanned = 0;
        for (; scanned < scanCap; scanned++) {
            if (scanBudgetNs > 0L
                    && scanned >= checkFloor
                    && (scanned & checkMask) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry fine = entries.get(idx);
            if (!vramPressure
                    && CutSetMaskSolver.nearestHorizDistSq(fine.canonicalKey, camera) <= r1FineSq) {
                continue;
            }
            if (fine.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                continue;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(fine.parentTieredKey);
            if (e == null
                    || e.nodeShift != 0
                    || e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || (e.childCount == 0 && !e.hiddenEmptyRefined)) {
                continue;
            }
            if (seenKeys != null && !seenKeys.isEmpty() && seenKeys.contains(e.tieredKey)) {
                continue;
            }
            if ((!retireEmpty && retireSet.contains(e.tieredKey))
                    || (!unhideEmpty && unhideSet.contains(e.tieredKey))
                    || (!e.hiddenEmptyRefined
                            && !CutSetMaskSolver.hasNonRetiredChild(e, retireSet))) {
                continue;
            }
            if (mask.isL0Known(
                    PackedNodeKey.originSectionX(e.canonicalKey),
                    PackedNodeKey.originSectionY(e.canonicalKey),
                    PackedNodeKey.originSectionZ(e.canonicalKey))) {
                continue;
            }
            CutSetMaskSolver.CoarsenCandidate cand =
                    evaluateCoarsenEntry(
                            e,
                            cache,
                            camera,
                            radii,
                            dataSource,
                            dataRev,
                            directive,
                            descScratch,
                            desiredScratch,
                            retireSet);
            if (cand != null) {
                candidates.add(cand);
                if (seenKeys != null) {
                    seenKeys.add(e.tieredKey);
                }
            }
        }
        return scanned;
    }

    private static boolean collectZoomCleanupCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            long scanStartNs,
            long scanBudgetNs,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            boolean retireEmpty,
            boolean unhideEmpty,
            PrimitiveLongHashSet seenKeys,
            PrimitiveLongHashSet completedCols,
            PrimitiveLongHashSet[] blockedColsRef,
            List<CutSetMaskSolver.CoarsenCandidate> candidates,
            boolean[] pendingWork) {
        List<PyramidResidencyCache.NodeEntry> zoomNodes = cache.zoomBoostedEntries();
        int totalZoom = zoomNodes.size();
        if (totalZoom == 0) {
            return false;
        }
        boolean[] deferredByCoverage =
                pacing != null ? pacing.coarsenDeferredScratch : new boolean[1];
        int stepCap = solveDeadlineNanos > 0L ? Math.min(totalZoom, 256) : totalZoom;
        int processed = 0;
        boolean truncated = false;
        // Iterate backward so clearZoomBoosted (O(1) swap-remove) never skips an element.
        for (int i = zoomNodes.size() - 1; i >= 0; i--) {
            if (processed >= stepCap
                    || (scanBudgetNs > 0L
                            && processed >= 16
                            && (processed & 15) == 0
                            && (System.nanoTime() - scanStartNs) >= scanBudgetNs)) {
                truncated = true;
                break;
            }
            processed++;
            PyramidResidencyCache.NodeEntry zn = zoomNodes.get(i);
            if (zn.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                if (!camera.zoomActive()) {
                    cache.clearZoomBoosted(zn.tieredKey);
                }
                continue;
            }
            PyramidResidencyCache.NodeEntry parent = cache.entry(zn.parentTieredKey);
            if (parent == null
                    || parent.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                if (!camera.zoomActive()) {
                    cache.clearZoomBoosted(zn.tieredKey);
                }
                continue;
            }
            if ((!retireEmpty && retireSet.contains(parent.tieredKey))
                    || (!unhideEmpty && unhideSet.contains(parent.tieredKey))) {
                continue;
            }
            boolean blockedByL0 =
                    parent.nodeShift == 0
                            ? mask.isL0Known(
                                    PackedNodeKey.originSectionX(parent.canonicalKey),
                                    PackedNodeKey.originSectionY(parent.canonicalKey),
                                    PackedNodeKey.originSectionZ(parent.canonicalKey))
                            : hasAnyL0Overlap(parent.canonicalKey, mask, dataSource);
            if (blockedByL0) {
                if (!camera.zoomActive()) {
                    // Parent straddles live L0 and cannot coarsen; promote child out of zoom-extra
                    // tracking.
                    cache.clearZoomBoosted(zn.tieredKey);
                }
                continue;
            }
            if (!camera.zoomActive()) {
                evaluateEntryWithDataInto(
                        camera, radii, parent, dataSource, dataRev, desiredScratch);
                boolean naturallyDesired =
                        parent.nodeShift == 0
                                ? desiredScratch.fine1mDesired
                                : desiredScratch.desiredLod < parent.lodLevel;
                if (naturallyDesired) {
                    // Camera moved closer so this node is now inside normal baseline ring: keep
                    // without pop-flash!
                    cache.clearZoomBoosted(zn.tieredKey);
                    continue;
                }
            }
            if (seenKeys.contains(parent.tieredKey)) {
                continue;
            }
            if (!parent.hiddenEmptyRefined
                    && !CutSetMaskSolver.hasNonRetiredChild(parent, retireSet)) {
                continue;
            }
            evaluateEntryWithDataInto(camera, radii, parent, dataSource, dataRev, desiredScratch);
            descScratch.clear();
            collectNonRetiredDescendants(parent.tieredKey, cache, retireSet, descScratch);
            if (descScratch.isEmpty()) {
                continue;
            }
            seenKeys.add(parent.tieredKey);
            candidates.add(
                    new CutSetMaskSolver.CoarsenCandidate(
                            parent,
                            desiredScratch.nearestDistMeters,
                            descScratch.size(),
                            true,
                            !camera.zoomActive()));
            if (parent.nodeShift > 0) {
                long colKey = CutSetMaskSolver.horizontalColumnGroupKey(parent.canonicalKey, false);
                if (completedCols.add(colKey)) {
                    deferredByCoverage[0] = false;
                    boolean blocked =
                            CutSetColumnAtomicityPlanner.completeSiblingNyCoarsen(
                                    parent,
                                    !camera.zoomActive(),
                                    cache,
                                    camera,
                                    radii,
                                    mask,
                                    dataSource,
                                    dataRev,
                                    directive,
                                    pacing,
                                    pendingWork,
                                    deferredByCoverage,
                                    descScratch,
                                    desiredScratch,
                                    retireSet,
                                    unhideSet,
                                    retireEmpty,
                                    unhideEmpty,
                                    seenKeys,
                                    candidates);
                    if (blocked) {
                        blockedColsRef[0] =
                                addBlockedColumn(blockedColsRef[0], pacing, parent.canonicalKey);
                        if (!camera.zoomActive() && !deferredByCoverage[0]) {
                            cache.clearZoomBoosted(zn.tieredKey);
                        }
                    }
                }
            }
        }
        if (truncated && pendingWork != null) {
            pendingWork[0] = true;
        }
        return truncated;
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
        double rejectDist =
                Math.min(
                        minDist,
                        minDist * 1.25
                                + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                                - maxFarChildOffset);
        return rejectDist > 0.0
                && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera)
                        <= rejectDist * rejectDist;
    }

    static void evaluateEntryWithDataInto(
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
                camera,
                radii,
                e.canonicalKey,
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
        return evaluateCoarsenEntry(
                e,
                cache,
                camera,
                radii,
                dataSource,
                dataRev,
                directive,
                descScratch,
                desiredScratch,
                retireSet,
                null,
                null,
                null);
    }

    static CutSetMaskSolver.CoarsenCandidate evaluateCoarsenEntry(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            CutSetSolverPacingState pacing,
            boolean[] pendingWork,
            boolean[] outDeferredByCoverage) {
        evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
        double dist = desiredScratch.nearestDistMeters;
        boolean distanceEligible;
        if (e.nodeShift == 0) {
            double thresh =
                    radii.r1Fine1mBlocks()
                            + (directive.admissionPaused()
                                    ? 0.0
                                    : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS);
            distanceEligible = !desiredScratch.fine1mDesired && dist > thresh;
        } else {
            double ringR = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
            double hyst =
                    directive.admissionPaused()
                            ? 0.0
                            : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
            int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
            double farHyst = directive.admissionPaused() ? 0.0 : 24.0;
            boolean farChildOutOfRing =
                    !desiredScratch.zoomBoosted
                            && dist >= ringR - 16.0 + farHyst
                            && farthestChildHorizDist(e.canonicalKey, childShift, camera)
                                    > ringR * 1.25
                                            + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                                            + farHyst;
            distanceEligible =
                    farChildOutOfRing
                            || (desiredScratch.desiredLod >= e.lodLevel && dist > ringR + hyst);
        }
        if (!distanceEligible && directive.targetRetireSlots() == 0) {
            return null;
        }
        if (e.nodeShift > 0
                && directive.targetRetireSlots() == 0
                && !CutSetFallbackHandoffPlanner.superNodeCoversAllResidentChildrenForCoarsen(
                        e, cache, dataSource, retireSet, descScratch)) {
            if (outDeferredByCoverage != null) {
                outDeferredByCoverage[0] = true;
            }
            if (pacing != null) {
                pacing.markCoarsenDeferredByCoverage(dataRev);
            }
            if (pendingWork != null
                    && dataSource.hasNodeData(e.canonicalKey, e.tier)
                    && Math.max(0, dataSource.estimatedVoxelQuads(e.canonicalKey, e.tier))
                            != e.estimatedVoxelQuads) {
                pendingWork[0] = true;
            }
            return null;
        }
        descScratch.clear();
        collectNonRetiredDescendants(e.tieredKey, cache, retireSet, descScratch);
        if (descScratch.isEmpty()) {
            if (e.hiddenEmptyRefined
                    && e.childCount == 0
                    && (distanceEligible || directive.targetRetireSlots() > 0)) {
                return new CutSetMaskSolver.CoarsenCandidate(e, dist, 0, false, distanceEligible);
            }
            return null;
        }
        boolean anyZoomChild =
                cache.activeZoomExtraSlots() > 0
                        && CutSetMaskSolver.hasAnyZoomBoostedDescendant(descScratch, cache);
        return new CutSetMaskSolver.CoarsenCandidate(
                e, dist, descScratch.size(), anyZoomChild, distanceEligible);
    }

    private static PrimitiveLongHashSet addBlockedColumn(
            PrimitiveLongHashSet blockedColumns,
            CutSetSolverPacingState pacing,
            long canonicalKey) {
        PrimitiveLongHashSet cols =
                blockedColumns != null
                        ? blockedColumns
                        : (pacing != null
                                ? pacing.acquireBlockedCols()
                                : new PrimitiveLongHashSet(8));
        cols.add(CutSetMaskSolver.horizontalColumnGroupKey(canonicalKey, false));
        return cols;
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
        return collectRefineCandidates(
                cache,
                camera,
                radii,
                dataSource,
                dataRev,
                pacing,
                solveDeadlineNanos,
                Integer.MAX_VALUE,
                retireSet,
                hideSet);
    }

    static List<CutSetMaskSolver.RefineCandidate> collectRefineCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int maxFine1mUploads,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet) {
        List<PyramidResidencyCache.NodeEntry> activeSupers = cache.activeSuperEntries();
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        int superCount = activeSupers.size();
        int n = entries.size();
        if (n == 0) {
            return List.of();
        }
        boolean zoomActive = camera.zoomActive();
        boolean fastFlight = pacing != null && pacing.isFastFlightBudgetOverrideActive();
        boolean canScanFine1m =
                camera.allowFine1m() && maxFine1mUploads > 0 && dataSource.hasAnyFine1mData();
        boolean anyRolling =
                pacing != null
                        && (superCount > CutSetSolverPacingState.MAX_ACTIVE_SUPER_SCAN_PER_FRAME
                                || (canScanFine1m && n > pacing.maxRefineScanPerFrame()));
        long scanBudgetNs =
                pacing != null
                        ? (solveDeadlineNanos > 0L
                                ? pacing.remainingPhaseBudgetNanos(
                                        solveDeadlineNanos, pacing.refineScanBudgetNanos())
                                : (anyRolling ? pacing.refineScanBudgetNanos() : 0L))
                        : 0L;
        boolean skipOptionalFine1m = false;
        if (scanBudgetNs < 0L) {
            if (!fastFlight && !zoomActive) {
                if (superCount <= 0 || !pacing.isRefineBudgetStarved()) {
                    pacing.recordRefineBudgetDeferral();
                    return List.of();
                }
                pacing.recordSoftBudgetDeferral();
                scanBudgetNs = CutSetSolverPacingState.EXPIRED_REFINE_SCAN_FLOOR_NANOS;
                skipOptionalFine1m = true;
            } else {
                // During fast flight or zoom, guarantee a bounded mandatory LOD-ring scan
                // (L4->L3->L2->L1)
                // while skipping optional fine1m upgrades so forward-cone rings never lag.
                scanBudgetNs = CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS;
                skipOptionalFine1m = true;
            }
        } else if (fastFlight
                && scanBudgetNs > 0L
                && scanBudgetNs
                        < CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS) {
            scanBudgetNs = CutSetSolverPacingState.FAST_FLIGHT_MIN_REFINE_SCAN_BUDGET_NANOS;
            skipOptionalFine1m = true;
        }
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.RefineCandidate> candidates = new ArrayList<>();
        LodDesiredField.MutableDesiredNodeResult desiredScratch =
                pacing != null
                        ? pacing.acquireRefineDesiredScratch()
                        : new LodDesiredField.MutableDesiredNodeResult();
        boolean retireEmpty = retireSet.isEmpty();
        boolean hideEmpty = hideSet.isEmpty();
        int checkFloor = solveDeadlineNanos > 0L ? 64 : 256;
        int checkMask = solveDeadlineNanos > 0L ? 63 : 255;

        // Phase A: Scan compact ACTIVE SUPER list (L2/L3/L4) first so structural LOD ring
        // refinements
        // never starve behind thousands of L1_2M sections in the rolling fine1m cursor.
        if (superCount > 0) {
            int superCap =
                    pacing != null
                            ? pacing.beginSuperRefineSlice(superCount, zoomActive)
                            : superCount;
            boolean rollingSuper = pacing != null && superCap > 0 && superCap < superCount;
            long superScanBudgetNs = (solveDeadlineNanos > 0L || rollingSuper) ? scanBudgetNs : 0L;
            int superStart =
                    (pacing != null && (rollingSuper || superScanBudgetNs > 0L))
                            ? Math.floorMod(pacing.superRefineCursor(), superCount)
                            : 0;
            PrimitiveLongHashSet seenKeys = pacing != null ? pacing.acquireSeenKeys() : null;
            PrimitiveLongHashSet completedCols =
                    pacing != null ? pacing.acquireCompletedCols() : null;
            double r1RefSq = radii.r1Blocks() * 1.26;
            r1RefSq *= r1RefSq;
            double r2RefSq = radii.r2Blocks() * 1.26;
            r2RefSq *= r2RefSq;
            double r3RefSq = radii.r3Blocks() * 1.26;
            r3RefSq *= r3RefSq;
            double rMaxRefSq = radii.rMaxBlocks() * 1.26;
            rMaxRefSq *= rMaxRefSq;
            double camX = camera.camX();
            double camZ = camera.camZ();
            int superScanned = 0;
            for (; superScanned < superCap; superScanned++) {
                if (superScanBudgetNs > 0L
                        && superScanned >= checkFloor
                        && (superScanned & checkMask) == 0
                        && (System.nanoTime() - scanStartNs) >= superScanBudgetNs) {
                    break;
                }
                int idx = superStart + superScanned;
                if (idx >= superCount) {
                    idx -= superCount;
                }
                PyramidResidencyCache.NodeEntry e = activeSupers.get(idx);
                if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    continue;
                }
                if (!zoomActive) {
                    double maxRefineDistSq =
                            switch (e.lodLevel - 1) {
                                case 1 -> r1RefSq;
                                case 2 -> r2RefSq;
                                case 3 -> r3RefSq;
                                default -> rMaxRefSq;
                            };
                    long ck = e.canonicalKey;
                    if (CutSetMaskSolver.nearestHorizBoxDistSq(
                                    PackedNodeKey.originSectionX(ck) * 16.0,
                                    PackedNodeKey.originSectionZ(ck) * 16.0,
                                    PackedNodeKey.extentMeters(ck),
                                    camX,
                                    camZ)
                            > maxRefineDistSq) {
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
                if (tryAddSuperRefineCandidate(
                        e,
                        camera,
                        radii,
                        dataSource,
                        dataRev,
                        desiredScratch,
                        seenKeys,
                        candidates)) {
                    if (seenKeys == null) {
                        seenKeys = new PrimitiveLongHashSet(16);
                        completedCols = new PrimitiveLongHashSet(16);
                    }
                    seenKeys.add(e.tieredKey);
                    long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                    if (completedCols.add(colKey)) {
                        CutSetColumnAtomicityPlanner.completeSiblingNyRefine(
                                e,
                                desiredScratch.zoomBoosted,
                                cache,
                                camera,
                                radii,
                                dataSource,
                                dataRev,
                                desiredScratch,
                                retireSet,
                                hideSet,
                                retireEmpty,
                                hideEmpty,
                                seenKeys,
                                candidates);
                    }
                }
            }
            if (pacing != null && superCap > 0) {
                pacing.advanceSuperRefineCursor(superStart, superScanned, superCount);
            }
        } else if (pacing != null) {
            pacing.advanceSuperRefineCursor(0, 0, 0);
        }

        // Phase B: Rolling scan over allEntries() strictly for optional L1_2M -> L1_1M fine1m
        // polish.
        if (!canScanFine1m
                || skipOptionalFine1m
                || (solveDeadlineNanos > 0L
                        && (!candidates.isEmpty() || System.nanoTime() >= solveDeadlineNanos))) {
            if (pacing != null) {
                pacing.clearFine1mRefineCycle();
            }
            return candidates;
        }
        int maxFine1mCandidates =
                (maxFine1mUploads < Integer.MAX_VALUE && !zoomActive)
                        ? Math.max(4, maxFine1mUploads * 2)
                        : Integer.MAX_VALUE;
        collectFine1mRefineCandidates(
                entries,
                n,
                camera,
                radii,
                dataSource,
                dataRev,
                pacing,
                zoomActive,
                scanStartNs,
                scanBudgetNs,
                solveDeadlineNanos > 0L ? 16 : checkFloor,
                solveDeadlineNanos > 0L ? 15 : checkMask,
                maxFine1mCandidates,
                retireSet,
                hideSet,
                retireEmpty,
                hideEmpty,
                desiredScratch,
                candidates);
        return candidates;
    }

    private static void collectFine1mRefineCandidates(
            List<PyramidResidencyCache.NodeEntry> entries,
            int n,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            CutSetSolverPacingState pacing,
            boolean zoomActive,
            long scanStartNs,
            long scanBudgetNs,
            int checkFloor,
            int checkMask,
            int maxFine1mCandidates,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            boolean retireEmpty,
            boolean hideEmpty,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        int scanCap = pacing != null ? pacing.beginRefineSlice(n, zoomActive) : n;
        boolean rollingSlice = pacing != null && scanCap > 0 && scanCap < n;
        int start = rollingSlice ? Math.floorMod(pacing.refineCursor(), n) : 0;
        double r1FineMax = Math.min(radii.r1Fine1mBlocks(), radii.r0Blocks() + 96.0);
        double r1FineMaxSq = r1FineMax * r1FineMax;
        long fine1mWriteRev = dataSource.dataRevision();

        int scanned = 0;
        int fine1mCollected = 0;
        for (; scanned < scanCap && fine1mCollected < maxFine1mCandidates; scanned++) {
            if (scanBudgetNs > 0L
                    && scanned >= checkFloor
                    && (scanned & checkMask) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry e = entries.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE
                    || e.nodeShift != 0
                    || e.tier != ResidencyTier.L1_2M
                    || e.derivedChild) {
                continue;
            }
            if (!zoomActive
                    && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) > r1FineMaxSq) {
                continue;
            }
            if (fine1mWriteRev > 0L && e.missingFine1mRev == fine1mWriteRev) {
                if (pacing != null) {
                    pacing.recordSkippedMissingFine1mLookup();
                }
                continue;
            }
            if (!zoomActive) {
                // When !zoomActive and distSq <= r1FineMaxSq <= r1Fine1mBlocks^2, fine1mDesired is
                // guaranteed true:
                // probe L1_1M presence first so 99% missing-fine1m entries skip hash-set &
                // evaluateEntryWithDataInto!
                if (dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                    if ((!retireEmpty && retireSet.contains(e.tieredKey))
                            || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                        continue;
                    }
                    evaluateEntryWithDataInto(
                            camera, radii, e, dataSource, dataRev, desiredScratch);
                    if (desiredScratch.fine1mDesired) {
                        candidates.add(
                                new CutSetMaskSolver.RefineCandidate(
                                        e, desiredScratch.toImmutable(), true));
                        fine1mCollected++;
                    }
                } else if (fine1mWriteRev > 0L
                        && !dataSource.isDataLoadPending(e.canonicalKey, ResidencyTier.L1_1M)) {
                    e.missingFine1mRev = fine1mWriteRev;
                }
            } else {
                if ((!retireEmpty && retireSet.contains(e.tieredKey))
                        || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                    continue;
                }
                evaluateEntryWithDataInto(camera, radii, e, dataSource, dataRev, desiredScratch);
                if (!desiredScratch.fine1mDesired) {
                    continue;
                }
                if (dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                    candidates.add(
                            new CutSetMaskSolver.RefineCandidate(
                                    e, desiredScratch.toImmutable(), true));
                    fine1mCollected++;
                } else if (fine1mWriteRev > 0L
                        && !dataSource.isDataLoadPending(e.canonicalKey, ResidencyTier.L1_1M)) {
                    e.missingFine1mRev = fine1mWriteRev;
                }
            }
        }
        if (pacing != null && scanCap > 0) {
            pacing.advanceRefineCursor(start, scanned, n);
        }
    }

    /**
     * Resolves a native child upload ticket or synthesizes a memory-only {@code DERIVED}
     * Clip-Derived Child walking up RAM-cached ancestors ({@code L2 -> L3 -> L4}) so
     * spawn/straddler bootstrap succeeds even when only the outer {@code L4} skeleton page is
     * resident in RAM.
     */
    static CutSetMaskSolver.ChildTicketOutcome buildChildTicketOrDerived(
            long parentCanonicalKey,
            int parentLod,
            long childCanonicalKey,
            ResidencyTier childTier,
            int childLod,
            int childShift,
            long frameIndex,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int[] outDerivedCount) {
        long strippedChild = PackedNodeKey.stripTier(childCanonicalKey);
        if (dataSource.hasNodeData(strippedChild, childTier)) {
            return CutSetMaskSolver.ChildTicketOutcome.ready(
                    CutSetMaskSolver.buildNativeTicket(
                            strippedChild,
                            childTier,
                            childLod,
                            childShift,
                            false,
                            frameIndex,
                            dataSource));
        }
        long strippedParent = PackedNodeKey.stripTier(parentCanonicalKey);
        VclodV5Codec.PageNodeEntry parentEntry = dataSource.cachedParentEntry(strippedParent);
        if (parentEntry == null) {
            int cx = PackedNodeKey.originSectionX(strippedChild);
            int cy = PackedNodeKey.originSectionY(strippedChild);
            int cz = PackedNodeKey.originSectionZ(strippedChild);
            int startShift = Math.max(2, PackedNodeKey.nodeShift(strippedParent) + 1);
            for (int pShift = startShift; pShift <= PackedNodeKey.MAX_NODE_SHIFT; pShift++) {
                long ancKey = PackedNodeKey.fromSection(pShift, cx, cy, cz);
                parentEntry = dataSource.cachedParentEntry(ancKey);
                if (parentEntry != null) {
                    break;
                }
            }
        }
        if (parentEntry == null) {
            return CutSetMaskSolver.ChildTicketOutcome.UNAVAILABLE;
        }
        int exposedFaceMask6 = computeExposedSiblingFaceMask6(strippedChild, mask);
        ClipDerivedChildBuilder.ClipDerivedChild derived =
                ClipDerivedChildBuilder.buildFromParent(
                        parentEntry, strippedChild, exposedFaceMask6);
        if (derived.voxelQuadCount() <= 0) {
            return CutSetMaskSolver.ChildTicketOutcome.EMPTY_AIR;
        }
        outDerivedCount[0]++;
        return CutSetMaskSolver.ChildTicketOutcome.ready(derived.toUploadTicket(frameIndex, false));
    }

    private static int computeExposedSiblingFaceMask6(
            long childCanonicalKey, ColumnEmptyMaskView mask) {
        int sx = PackedNodeKey.originSectionX(childCanonicalKey);
        int sy = PackedNodeKey.originSectionY(childCanonicalKey);
        int sz = PackedNodeKey.originSectionZ(childCanonicalKey);
        int ext = PackedNodeKey.extentSections(childCanonicalKey);
        int faceMask = 0;
        if (mask.hasAnyL0InBounds(sx + ext, sx + ext + 1, sy, sy + ext, sz, sz + ext)) {
            faceMask |= (1 << QuadDirection.EAST.dir());
        }
        if (mask.hasAnyL0InBounds(sx - 1, sx, sy, sy + ext, sz, sz + ext)) {
            faceMask |= (1 << QuadDirection.WEST.dir());
        }
        if (mask.hasAnyL0InBounds(sx, sx + ext, sy, sy + ext, sz + ext, sz + ext + 1)) {
            faceMask |= (1 << QuadDirection.SOUTH.dir());
        }
        if (mask.hasAnyL0InBounds(sx, sx + ext, sy, sy + ext, sz - 1, sz)) {
            faceMask |= (1 << QuadDirection.NORTH.dir());
        }
        return faceMask;
    }

    static boolean isVacatedParentCoarsenEligible(
            PyramidResidencyCache.NodeEntry parent,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            LodDesiredField.MutableDesiredNodeResult desiredScratch) {
        if (directive.admissionPaused() || directive.targetRetireSlots() > 0) {
            return true;
        }
        CutSetMaskSolver.evaluateWithDataInto(
                camera, radii, parent.canonicalKey, dataSource, desiredScratch);
        return desiredScratch.desiredLod >= parent.lodLevel;
    }

    static double farthestChildHorizDist(
            long parentCanonicalKey, int childShift, LodDesiredField.CameraFieldInput camera) {
        double minX = PackedNodeKey.originSectionX(parentCanonicalKey) * 16.0;
        double minZ = PackedNodeKey.originSectionZ(parentCanonicalKey) * 16.0;
        double ext = PackedNodeKey.extentMeters(parentCanonicalKey);
        double childExt = 16.0 * (1 << childShift);
        double farDx = farthestAxisChildDist(camera.camX(), minX, minX + ext, childExt);
        double farDz = farthestAxisChildDist(camera.camZ(), minZ, minZ + ext, childExt);
        return Math.sqrt(farDx * farDx + farDz * farDz);
    }

    private static double farthestAxisChildDist(
            double cam, double min, double max, double childExt) {
        double innerMin = min + childExt;
        double innerMax = max - childExt;
        if (cam < min) {
            return innerMax - cam;
        }
        if (cam > max) {
            return cam - innerMin;
        }
        return Math.max(0.0, Math.max(innerMax - cam, cam - innerMin));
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
        boolean farChildWithinRingCap =
                desiredScratch.zoomBoosted
                        || desiredScratch.nearestDistMeters < ringR - 16.0
                        || farthestChildHorizDist(e.canonicalKey, childShift, camera)
                                <= ringR * 1.25 + 16.0;
        if (!farChildWithinRingCap) {
            return false;
        }
        if (seenKeys != null) {
            seenKeys.add(e.tieredKey);
        }
        candidates.add(
                new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), false));
        return true;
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
        long readableVer = dataSource.readableDataVersion();
        boolean effectiveDataChange =
                dataRevisionChanged
                        || (pacing != null && readableVer != pacing.lastL0ReadableVer());
        PrimitiveLongList deferredShift0Unhides = pacing != null ? new PrimitiveLongList() : null;
        if (pacing != null
                && pacing.hasIncrementalL0Baseline(mask)
                && mask instanceof ColumnEmptyMaskTable maskTable
                && tryIncrementalL0Reconcile(
                        cache,
                        maskTable,
                        dataSource,
                        readableVer,
                        effectiveDataChange,
                        pacing,
                        solveDeadlineNanos,
                        retireSet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        urgentSplitNodes,
                        parentsWithVacatedL0,
                        deferredShift0Unhides,
                        stats,
                        pendingWork)) {
            boolean hadUrgentOrDelta =
                    !urgentSplitNodes.isEmpty()
                            || !parentsWithVacatedL0.isEmpty()
                            || stats[2] > 0
                            || stats[3] > 0
                            || pacing.hasDormantDataRevRemaining();
            pacing.recordL0Reconcile(
                    mask,
                    cache,
                    readableVer,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    hadUrgentOrDelta);
            appendDeferredShift0Unhides(pacing, deferredShift0Unhides);
            return;
        }
        reconcileL0PrecedenceFullScan(
                cache,
                mask,
                dataSource,
                effectiveDataChange,
                pacing,
                retireSet,
                hideSet,
                unhideSet,
                plannedHides,
                urgentSplitNodes,
                parentsWithVacatedL0,
                deferredShift0Unhides,
                stats);
        if (pacing != null) {
            pacing.recordFullL0ReconcileCount();
            boolean hadUrgentOrDelta =
                    !urgentSplitNodes.isEmpty()
                            || !parentsWithVacatedL0.isEmpty()
                            || stats[2] > 0
                            || stats[3] > 0;
            pacing.recordL0Reconcile(
                    mask,
                    cache,
                    readableVer,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    hadUrgentOrDelta);
            appendDeferredShift0Unhides(pacing, deferredShift0Unhides);
        }
    }

    private static void appendDeferredShift0Unhides(
            CutSetSolverPacingState pacing, PrimitiveLongList deferredShift0Unhides) {
        if (deferredShift0Unhides == null || deferredShift0Unhides.isEmpty()) {
            return;
        }
        PrimitiveLongList target = pacing.deferredL0UrgentKeys();
        for (int i = 0, n = deferredShift0Unhides.size(); i < n; i++) {
            target.add(deferredShift0Unhides.get(i));
        }
    }

    private static boolean tryIncrementalL0Reconcile(
            PyramidResidencyCache cache,
            ColumnEmptyMaskTable maskTable,
            PyramidDataSource dataSource,
            long readableVer,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            PrimitiveLongList deferredShift0Unhides,
            int[] stats,
            boolean[] pendingWork) {
        PrimitiveLongHashSet dirtyCols = pacing.dirtyColsScratch;
        PrimitiveLongList dirtyNodes = pacing.dirtyNodesScratch;
        dirtyCols.clearAndTrim(1024);
        dirtyNodes.clear();
        if (!maskTable.copyDirtyColumnsSince(pacing.lastL0MaskDirtySeq(), dirtyCols)
                || !cache.copyDirtyNodesSince(pacing.lastL0CacheDirtySeq(), dirtyNodes)) {
            return false;
        }
        PrimitiveLongHashSet visitedHoriz = pacing.visitedHorizScratch;
        PrimitiveLongHashSet visitedNodes = pacing.visitedNodesScratch;
        visitedHoriz.clearAndTrim(1024);
        visitedNodes.clearAndTrim(4096);
        boolean checkVacatedOnDirtyCols =
                dataRevisionChanged
                        || !retireSet.isEmpty()
                        || maskTable.removalVersion() != pacing.lastL0MaskRemovalVersion();

        if (!dirtyCols.isEmpty()) {
            dirtyCols.forEach(colKey -> {
                int cx = ColumnEmptyMaskTable.unpackColX(colKey);
                int cz = ColumnEmptyMaskTable.unpackColZ(colKey);
                reconcileHorizBucket(
                        PackedNodeKey.columnKey(0, cx, cz),
                        cache,
                        maskTable,
                        dataSource,
                        dataRevisionChanged,
                        checkVacatedOnDirtyCols,
                        retireSet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        urgentSplitNodes,
                        parentsWithVacatedL0,
                        deferredShift0Unhides,
                        visitedNodes,
                        stats);
                for (int shift = 2; shift <= PackedNodeKey.MAX_NODE_SHIFT; shift++) {
                    long hk = PackedNodeKey.columnKey(shift, cx >> shift, cz >> shift);
                    if (visitedHoriz.add(hk)) {
                        reconcileHorizBucket(
                                hk,
                                cache,
                                maskTable,
                                dataSource,
                                dataRevisionChanged,
                                checkVacatedOnDirtyCols,
                                retireSet,
                                hideSet,
                                unhideSet,
                                plannedHides,
                                urgentSplitNodes,
                                parentsWithVacatedL0,
                                deferredShift0Unhides,
                                visitedNodes,
                                stats);
                    }
                }
            });
        }
        for (int i = 0, n = dirtyNodes.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry dn = cache.entry(dirtyNodes.get(i));
            reconcileEntryIfUnvisited(
                    dn,
                    cache,
                    maskTable,
                    dataSource,
                    dataRevisionChanged,
                    true,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    deferredShift0Unhides,
                    visitedNodes,
                    stats);
            if (dn != null
                    && dn.nodeShift == 0
                    && dn.tier == ResidencyTier.L1_2M
                    && dn.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                reconcileResidentSuperAncestors(
                        dn.canonicalKey,
                        cache,
                        maskTable,
                        dataSource,
                        retireSet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        urgentSplitNodes,
                        parentsWithVacatedL0,
                        deferredShift0Unhides,
                        visitedNodes,
                        stats);
            }
        }
        PrimitiveLongList deferred = pacing.deferredL0UrgentKeys();
        for (int i = 0, n = deferred.size(); i < n; i++) {
            reconcileEntryIfUnvisited(
                    cache.entry(deferred.get(i)),
                    cache,
                    maskTable,
                    dataSource,
                    true,
                    true,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    deferredShift0Unhides,
                    visitedNodes,
                    stats);
        }
        if (!retireSet.isEmpty()) {
            retireSet.forEach(rk -> {
                PyramidResidencyCache.NodeEntry retired = cache.entry(rk);
                if (retired == null) {
                    return;
                }
                if (retired.parentTieredKey != PyramidResidencyCache.NO_PARENT) {
                    reconcileEntryIfUnvisited(
                            cache.entry(retired.parentTieredKey),
                            cache,
                            maskTable,
                            dataSource,
                            true,
                            true,
                            retireSet,
                            hideSet,
                            unhideSet,
                            plannedHides,
                            urgentSplitNodes,
                            parentsWithVacatedL0,
                            deferredShift0Unhides,
                            visitedNodes,
                            stats);
                } else if (retired.nodeShift == 0 && retired.tier == ResidencyTier.L1_2M) {
                    reconcileResidentSuperAncestors(
                            retired.canonicalKey,
                            cache,
                            maskTable,
                            dataSource,
                            retireSet,
                            hideSet,
                            unhideSet,
                            plannedHides,
                            urgentSplitNodes,
                            parentsWithVacatedL0,
                            deferredShift0Unhides,
                            visitedNodes,
                            stats);
                }
            });
        }
        if (dataRevisionChanged || pacing.hasDormantDataRevRemaining()) {
            List<PyramidResidencyCache.NodeEntry> dormantSupers = cache.dormantSuperEntries();
            int totalDormant = dormantSupers.size();
            int sliceCap =
                    pacing.beginDormantDataRevSlice(readableVer, dataRevisionChanged, totalDormant);
            if (sliceCap > 0) {
                long dormantBudgetNs =
                        solveDeadlineNanos > 0L
                                ? pacing.remainingPhaseBudgetNanos(
                                        solveDeadlineNanos,
                                        CutSetSolverPacingState.DORMANT_RECONCILE_BUDGET_NANOS)
                                : 0L;
                if (dormantBudgetNs < 0L) {
                    pacing.recordSoftBudgetDeferral();
                    pendingWork[0] = true;
                } else {
                    int start = Math.floorMod(pacing.dormantDataRevCursor(), totalDormant);
                    long startNs = dormantBudgetNs > 0L ? System.nanoTime() : 0L;
                    int scanned = 0;
                    for (; scanned < sliceCap; scanned++) {
                        if (dormantBudgetNs > 0L
                                && scanned >= 8
                                && (scanned & 7) == 0
                                && (System.nanoTime() - startNs) >= dormantBudgetNs) {
                            pacing.recordSoftBudgetDeferral();
                            break;
                        }
                        int idx = start + scanned;
                        if (idx >= totalDormant) {
                            idx -= totalDormant;
                        }
                        reconcileEntryIfUnvisited(
                                dormantSupers.get(idx),
                                cache,
                                maskTable,
                                dataSource,
                                true,
                                true,
                                retireSet,
                                hideSet,
                                unhideSet,
                                plannedHides,
                                urgentSplitNodes,
                                parentsWithVacatedL0,
                                deferredShift0Unhides,
                                visitedNodes,
                                stats);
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
            PrimitiveLongList deferredShift0Unhides,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        for (PyramidResidencyCache.NodeEntry e = cache.firstInHorizColumn(horizKey);
                e != null;
                e = e.horizNext) {
            reconcileEntryIfUnvisited(
                    e,
                    cache,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    checkVacatedParents,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    deferredShift0Unhides,
                    visitedNodes,
                    stats);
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
            PrimitiveLongList deferredShift0Unhides,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        if (e == null || !visitedNodes.add(e.tieredKey)) {
            return;
        }
        if (!retireSet.isEmpty() && retireSet.contains(e.tieredKey)) {
            return;
        }
        reconcileSingleEntry(
                e,
                cache,
                mask,
                dataSource,
                dataRevisionChanged,
                checkVacatedParents,
                retireSet,
                hideSet,
                unhideSet,
                plannedHides,
                urgentSplitNodes,
                parentsWithVacatedL0,
                deferredShift0Unhides,
                stats);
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
            PrimitiveLongList deferredShift0Unhides,
            PrimitiveLongHashSet visitedNodes,
            int[] stats) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        for (int pShift = 2; pShift <= PackedNodeKey.MAX_NODE_SHIFT; pShift++) {
            long ancTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null
                    && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                reconcileEntryIfUnvisited(
                        anc,
                        cache,
                        mask,
                        dataSource,
                        true,
                        true,
                        retireSet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        urgentSplitNodes,
                        parentsWithVacatedL0,
                        deferredShift0Unhides,
                        visitedNodes,
                        stats);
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
            PrimitiveLongList deferredShift0Unhides,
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
                boolean disjoint =
                        unionEmpty
                                || (x0 + ext) <= uMinX
                                || x0 > uMaxX
                                || (z0 + ext) <= uMinZ
                                || z0 > uMaxZ;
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
                    } else if (!e.hadL0SkippedChild
                            && !dataRevisionChanged
                            && !hasNonRetiredFallbackRootInBounds(
                                    e.canonicalKey, cache, retireSet)) {
                        aabbSkipped++;
                        continue;
                    }
                }
            }
            if (!retireEmpty && retireSet.contains(e.tieredKey)) {
                continue;
            }
            reconcileSingleEntry(
                    e,
                    cache,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    true,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    deferredShift0Unhides,
                    stats);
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
            PrimitiveLongList deferredShift0Unhides,
            int[] stats) {
        if (e.nodeShift == 0) {
            reconcileShift0L0Precedence(
                    e,
                    cache,
                    mask,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    deferredShift0Unhides,
                    stats);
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
                        if ((e.hadL0SkippedChild
                                        || dataRevisionChanged
                                        || hasNonRetiredFallbackRootInBounds(
                                                e.canonicalKey, cache, retireSet))
                                && hasUncoveredNonL0SubCell(
                                        e, cache, mask, dataSource, retireSet)) {
                            parentsWithVacatedL0.add(e);
                        }
                    } else if (ColumnLodAtomicityGuard.canUnhideEntryWithoutColumnConflict(
                            e, cache, hideSet, unhideSet, retireSet)) {
                        unhideSet.add(e.tieredKey);
                        stats[3]++;
                    } else if (hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                        parentsWithVacatedL0.add(e);
                    }
                }
            } else {
                urgentSplitNodes.add(e);
            }
        } else if (checkVacatedParents
                && (e.hadL0SkippedChild
                        || dataRevisionChanged
                        || hasNonRetiredFallbackRootInBounds(e.canonicalKey, cache, retireSet))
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
            PrimitiveLongList deferredShift0Unhides,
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
            if (ColumnLodAtomicityGuard.canUnhideEntryWithoutColumnConflict(
                    e, cache, hideSet, unhideSet, retireSet)) {
                unhideSet.add(e.tieredKey);
                stats[3]++;
            } else if (deferredShift0Unhides != null) {
                deferredShift0Unhides.add(e.tieredKey);
            }
        }
    }

    static boolean hasNonRetiredFallbackRootInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        return cache.fallbackL1Index().hasNonRetiredInBounds(boundsCanonicalKey, cache, retireSet);
    }

    static void collectNonRetiredFallbackRootsInBounds(
            long boundsCanonicalKey,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList out) {
        cache.fallbackL1Index()
                .collectNonRetiredInBounds(boundsCanonicalKey, cache, retireSet, out);
    }

    static void collectNonRetiredDescendants(
            long parentKey,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList out) {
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
                        if (cache.isResident(subTiered)
                                && (retireEmpty || !retireSet.contains(subTiered))) {
                            PyramidResidencyCache.NodeEntry existingL1 = cache.entry(subTiered);
                            if (existingL1 == null
                                    || existingL1.parentTieredKey
                                            != PyramidResidencyCache.NO_PARENT) {
                                continue;
                            }
                            return true;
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
                    if (cache.isResident(subTiered)
                            && (retireEmpty || !retireSet.contains(subTiered))) {
                        continue;
                    }
                    if (!dataSource.hasNonEmptyTerrainInBounds(subCanonical)) {
                        continue;
                    }
                    if (classifyL0Coverage(subCanonical, mask, dataSource)
                            == CutSetMaskSolver.L0Coverage.ALL_L0) {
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
                    if (dataSource.hasNonEmptyTerrainInBounds(
                            PackedNodeKey.packLod0(sx, y0 + off, sz))) {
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
                        if (dataSource.hasNonEmptyTerrainInBounds(
                                PackedNodeKey.packLod0(sx, sy, sz))) {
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
                        if (dataSource.hasNonEmptyTerrainInBounds(
                                PackedNodeKey.packLod0(sx, y0 + off, sz))) {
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
                        if (dataSource.hasNonEmptyTerrainInBounds(
                                PackedNodeKey.packLod0(sx, y0 + off, sz))) {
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
            return List.of(
                    new CutSetMaskSolver.CoarsenColumnGroup(
                            List.of(c),
                            c.distanceEligible(),
                            c.parent().nodeShift,
                            c.distMeters(),
                            c.zoomBoosted()));
        }
        List<List<CutSetMaskSolver.CoarsenCandidate>> buckets =
                groupByColumnKeySplitMix(
                        candidates,
                        c ->
                                CutSetMaskSolver.horizontalColumnGroupKey(
                                        c.parent().canonicalKey, false));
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
            groups.add(
                    new CutSetMaskSolver.CoarsenColumnGroup(
                            members, anyDist, shift, maxDist, anyZoom));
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
            return List.of(
                    new CutSetMaskSolver.RefineColumnGroup(
                            List.of(c),
                            c.fine1mUpgrade(),
                            c.desired().zoomBoosted(),
                            c.desired().nearestDistMeters()));
        }
        List<List<CutSetMaskSolver.RefineCandidate>> buckets =
                groupByColumnKeySplitMix(
                        candidates,
                        c ->
                                CutSetMaskSolver.horizontalColumnGroupKey(
                                        c.node().canonicalKey, c.fine1mUpgrade()));
        List<CutSetMaskSolver.RefineColumnGroup> groups = new ArrayList<>(buckets.size());
        for (int b = 0, bn = buckets.size(); b < bn; b++) {
            groups.add(toRefineColumnGroup(buckets.get(b)));
        }
        groups.sort((a, b) -> {
            // Mandatory LOD-ring refinements (L4->L3->L2->L1) strictly precede optional
            // L1_2M->L1_1M polish
            // so close fine1m upgrades never starve approaching L2->L1 ring boundaries during 90
            // m/s flight.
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
     * Zero-boxing open-addressing SplitMix64 column grouper preserving first-seen bucket order
     * without {@code HashMap.treeifyBin} bucket collisions along straight-Z packed column keys.
     */
    static <T> List<List<T>> groupByColumnKeySplitMix(List<T> items, ToLongFunction<T> keyFn) {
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
