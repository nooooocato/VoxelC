package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless column-atomicity planner and vertical {@code ny}-slice lockstep verifier extracted
 * from {@link CutSetMaskSolver} and {@link CutSetTreeQueries}.
 *
 * <p>Guarantees that Phase-6 root admissions, top-down structural refinements ({@code L4 -> L3 ->
 * L2 -> L1}), and Phase-3 {@code 0 B} coarsening transitions never slice an active horizontal
 * {@code (sx, sz)} column across frames into mixed macro LOD levels ({@code minLod != maxLod})
 * under bounded warm-frame upload caps or Render-Thread deadlines.
 */
final class CutSetColumnAtomicityPlanner {

    private CutSetColumnAtomicityPlanner() {}

    /**
     * Admits in-horizon root candidates column-atomically per horizontal {@code (rootShift, nx,
     * nz)} group so bounded Phase-6 upload caps and warm-frame deadlines never commit partial
     * vertical {@code ny} slices of a root column.
     */
    static int admitNewInHorizonRootsAtomic(
            List<RootHorizonGridScanner.RootCandidate> candidates,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            long solveDeadlineNanos,
            int budget,
            int physicalBudget,
            boolean[] rootPending,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats) {
        return admitNewInHorizonRootsAtomic(
                candidates,
                rootShift,
                rootTier,
                rootLod,
                frameIndex,
                camera,
                radii,
                mask,
                dataSource,
                cache,
                null,
                solveDeadlineNanos,
                budget,
                physicalBudget,
                rootPending,
                uploads,
                plannedUploads,
                new ArrayList<>(0),
                plannedReparents,
                plannedHandoffRetires,
                uploadedKeySet,
                hideSet,
                unhideSet,
                plannedHides,
                retireSet,
                stats);
    }

    static int admitNewInHorizonRootsAtomic(
            List<RootHorizonGridScanner.RootCandidate> candidates,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int budget,
            int physicalBudget,
            boolean[] rootPending,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedUpload> stagedCommitUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats) {
        if (candidates.isEmpty()) {
            return budget;
        }
        List<RootHorizonGridScanner.RootCandidate> ordered =
                CutSetFallbackHandoffPlanner.orderSkeletonColumnsFirst(candidates, rootShift);
        List<List<RootHorizonGridScanner.RootCandidate>> colGroups =
                ordered.size() == 1
                        ? List.of(ordered)
                        : CutSetTreeQueries.groupByColumnKeySplitMix(
                                ordered,
                                c ->
                                        PackedNodeKey.columnKey(
                                                rootShift,
                                                PackedNodeKey.nx(c.canonicalKey()),
                                                PackedNodeKey.nz(c.canonicalKey())));
        StagedAtomicColumnUploader stagedUploader = pacing != null ? pacing.stagedUploader : null;
        int warmStageCap =
                StagedAtomicColumnUploader.warmStageUploadCap(solveDeadlineNanos, pacing);
        if (stagedUploader != null && stagedUploader.isRootStageActive()) {
            int activeIdx = -1;
            for (int i = 0, n = colGroups.size(); i < n; i++) {
                RootHorizonGridScanner.RootCandidate sample = colGroups.get(i).get(0);
                long ck =
                        PackedNodeKey.columnKey(
                                rootShift,
                                PackedNodeKey.nx(sample.canonicalKey()),
                                PackedNodeKey.nz(sample.canonicalKey()));
                if (stagedUploader.isActiveRootStage(ck)) {
                    activeIdx = i;
                    break;
                }
            }
            if (activeIdx < 0) {
                stagedUploader.abortAndRetireAll(retireSet, cache);
            } else if (activeIdx > 0) {
                List<List<RootHorizonGridScanner.RootCandidate>> reordered =
                        new ArrayList<>(colGroups.size());
                reordered.add(colGroups.get(activeIdx));
                for (int j = 0, n = colGroups.size(); j < n; j++) {
                    if (j != activeIdx) {
                        reordered.add(colGroups.get(j));
                    }
                }
                colGroups = reordered;
            }
        }

        int remaining = budget;
        int remPhysical = physicalBudget;
        int colsProbed = 0;
        int admittedCols = 0;
        for (int g = 0, gn = colGroups.size(); g < gn; g++) {
            int warmFrameRoom =
                    warmStageCap < Integer.MAX_VALUE
                            ? Math.max(0, warmStageCap - uploads.size())
                            : Integer.MAX_VALUE;
            if (remPhysical <= 0
                    || warmFrameRoom <= 0
                    || (solveDeadlineNanos > 0L
                            && colsProbed >= 1
                            && System.nanoTime() >= solveDeadlineNanos)) {
                rootPending[0] = true;
                break;
            }
            colsProbed++;
            List<RootHorizonGridScanner.RootCandidate> colCands = colGroups.get(g);
            if (rootShift > 0
                    && hasQuarantinedRootSibling(
                            colCands.get(0).canonicalKey(),
                            rootShift,
                            rootTier,
                            camera,
                            cache,
                            dataSource)) {
                rootPending[0] = true;
                continue;
            }
            int colSize = colCands.size();
            boolean pureSkeleton = true;
            boolean canAllDirectCoarse = true;
            boolean colHasAnyFallback =
                    rootShift >= 2
                            && CutSetUrgentSplitPlanner.hasFallbackRootInColumn(
                                    colCands.get(0).canonicalKey(),
                                    rootShift,
                                    camera,
                                    cache,
                                    retireSet);
            int noneCount = 0;
            for (int i = 0; i < colSize; i++) {
                RootHorizonGridScanner.RootCandidate c = colCands.get(i);
                if (!c.handoffFallbackL1() && c.cov() == CutSetMaskSolver.L0Coverage.NONE) {
                    noneCount++;
                } else {
                    pureSkeleton = false;
                    if (c.cov() != CutSetMaskSolver.L0Coverage.NONE
                            || !CutSetFallbackHandoffPlanner.canDirectCoarseHandoff(
                                    c.canonicalKey(),
                                    rootLod,
                                    c.cov(),
                                    camera,
                                    radii,
                                    cache,
                                    dataSource,
                                    retireSet)) {
                        canAllDirectCoarse = false;
                    }
                }
            }

            if (pureSkeleton || canAllDirectCoarse) {
                boolean allowFirstWholeColumn = admittedCols == 0 && remaining > 0;
                if (colSize > remPhysical
                        || colSize > warmFrameRoom
                        || (colSize > remaining && !allowFirstWholeColumn)) {
                    rootPending[0] = true;
                    continue;
                }
                commitWholeColumnActiveRoot(
                        colCands,
                        rootShift,
                        rootTier,
                        rootLod,
                        frameIndex,
                        camera,
                        colHasAnyFallback,
                        dataSource,
                        cache,
                        uploads,
                        plannedUploads,
                        plannedHandoffRetires,
                        uploadedKeySet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet);
                remaining = Math.max(0, remaining - colSize);
                remPhysical = Math.max(0, remPhysical - colSize);
                admittedCols++;
                continue;
            }

            boolean allowFirstNone = admittedCols == 0 && remaining > 0 && noneCount <= remPhysical;
            if (colSize > remPhysical || (noneCount > remaining && !allowFirstNone)) {
                rootPending[0] = true;
                continue;
            }
            boolean[] anyMissingIntermediateSuper = {false};
            boolean[] stagedBatchEmitted = {false};
            int used =
                    CutSetFallbackHandoffPlanner.admitColumnAtomicBootstrapSplit(
                            colCands,
                            rootShift,
                            rootTier,
                            rootLod,
                            frameIndex,
                            camera,
                            radii,
                            mask,
                            dataSource,
                            cache,
                            remPhysical,
                            warmFrameRoom,
                            stagedUploader,
                            anyMissingIntermediateSuper,
                            stagedBatchEmitted,
                            uploads,
                            plannedUploads,
                            stagedCommitUploads,
                            plannedReparents,
                            plannedHandoffRetires,
                            uploadedKeySet,
                            hideSet,
                            unhideSet,
                            plannedHides,
                            retireSet,
                            stats);
            if (stagedBatchEmitted[0]) {
                remaining = Math.max(0, remaining - used);
                remPhysical = Math.max(0, remPhysical - used);
                rootPending[0] = true;
                break;
            }
            if (used > 0) {
                remaining = Math.max(0, remaining - used);
                remPhysical = Math.max(0, remPhysical - used);
                admittedCols++;
            } else if (anyMissingIntermediateSuper[0]
                    && canWholeColumnFallbackDirectCoarse(colCands, cache, dataSource, retireSet)
                    && colSize <= remPhysical
                    && colSize <= warmFrameRoom
                    && (colSize <= remaining || (admittedCols == 0 && remaining > 0))) {
                commitWholeColumnActiveRoot(
                        colCands,
                        rootShift,
                        rootTier,
                        rootLod,
                        frameIndex,
                        camera,
                        colHasAnyFallback,
                        dataSource,
                        cache,
                        uploads,
                        plannedUploads,
                        plannedHandoffRetires,
                        uploadedKeySet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet);
                remaining = Math.max(0, remaining - colSize);
                remPhysical = Math.max(0, remPhysical - colSize);
                admittedCols++;
            } else {
                rootPending[0] = true;
            }
        }
        return remaining;
    }

    private static boolean canWholeColumnFallbackDirectCoarse(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        for (int i = 0, n = colCands.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate c = colCands.get(i);
            if (c.cov() != CutSetMaskSolver.L0Coverage.NONE) {
                return false;
            }
            if (c.handoffFallbackL1()
                    && !CutSetFallbackHandoffPlanner.superNodeCoversFallbackRootsInSubBounds(
                            c.canonicalKey(), c.canonicalKey(), cache, dataSource, retireSet)) {
                return false;
            }
        }
        return true;
    }

    private static void commitWholeColumnActiveRoot(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            boolean retireOtherNyFallbacks,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        for (int i = 0, n = colCands.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate cand = colCands.get(i);
            UploadTicket ticket =
                    CutSetMaskSolver.buildNativeTicket(
                            cand.canonicalKey(),
                            rootTier,
                            rootLod,
                            rootShift,
                            false,
                            frameIndex,
                            dataSource);
            if (cand.handoffFallbackL1()) {
                CutSetFallbackHandoffPlanner.commitDirectCoarseRootHandoff(
                        cand,
                        ticket,
                        cache,
                        uploads,
                        plannedUploads,
                        plannedHandoffRetires,
                        uploadedKeySet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet);
            } else {
                uploads.add(ticket);
                uploadedKeySet.add(cand.tieredKey());
                plannedUploads.add(
                        new CutSetMaskSolver.PlannedUpload(
                                ticket,
                                PyramidResidencyCache.NO_PARENT,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false));
            }
        }
        if (retireOtherNyFallbacks && !colCands.isEmpty() && rootShift >= 2) {
            PrimitiveLongList colFallbacks = new PrimitiveLongList();
            CutSetUrgentSplitPlanner.collectFallbackRootsInColumn(
                    colCands.get(0).canonicalKey(),
                    rootShift,
                    camera,
                    cache,
                    retireSet,
                    colFallbacks);
            CutSetFallbackHandoffPlanner.stageConditionalHandoffRetires(
                    colFallbacks,
                    colCands.get(0).tieredKey(),
                    plannedHandoffRetires,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides);
        }
    }

    private static boolean hasQuarantinedRootSibling(
            long sampleCanonicalKey,
            int rootShift,
            ResidencyTier rootTier,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource) {
        if (cache.retiringQuarantineCount() == 0) {
            return false;
        }
        int ext = 1 << rootShift;
        int nx = PackedNodeKey.nx(sampleCanonicalKey);
        int nz = PackedNodeKey.nz(sampleCanonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            long sibCanon = PackedNodeKey.pack(rootShift, nx, nz, ny);
            long sibTiered = PackedNodeKey.withTier(sibCanon, rootTier);
            if (cache.isInQuarantine(sibTiered)
                    && dataSource.hasNonEmptyTerrainInBounds(sibCanon)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pulls every remaining {@code ACTIVE} vertical {@code ny} sibling in {@code seed}'s horizontal
     * {@code (nodeShift, nx, nz)} column into {@code candidates} so rolling cursors, warm-frame
     * scan deadlines, or per-slice {@code delta}/zoom differences never refine a partial column.
     */
    static void completeSiblingNyRefine(
            PyramidResidencyCache.NodeEntry seed,
            boolean seedZoomBoosted,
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
            long sibTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            if (seenKeys.contains(sibTiered)
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!hideEmpty && hideSet.contains(sibTiered))) {
                continue;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null || sib.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            CutSetTreeQueries.evaluateEntryWithDataInto(
                    camera, radii, sib, dataSource, dataRev, desiredScratch);
            LodDesiredField.DesiredNodeResult sibDesired =
                    (seedZoomBoosted && !desiredScratch.zoomBoosted)
                            ? new LodDesiredField.DesiredNodeResult(
                                    desiredScratch.desiredLod,
                                    desiredScratch.fine1mDesired,
                                    true,
                                    desiredScratch.effectiveDeltaMeters,
                                    desiredScratch.ssePx,
                                    desiredScratch.nearestDistMeters,
                                    desiredScratch.viewRayCosAngle)
                            : desiredScratch.toImmutable();
            seenKeys.add(sibTiered);
            candidates.add(new CutSetMaskSolver.RefineCandidate(sib, sibDesired, false));
        }
    }

    /**
     * Completes all {@code DORMANT_HIDDEN} vertical {@code ny} siblings in {@code seed}'s
     * horizontal {@code (nodeShift, nx, nz)} column for lockstep coarsening. Returns {@code true}
     * to block the entire column if ANY refined sibling cannot coarsen cleanly on this frame (L0
     * overlap, unrolled dirty super coverage, or still desired fine).
     */
    static boolean completeSiblingNyCoarsen(
            PyramidResidencyCache.NodeEntry seed,
            boolean allowZoomExit,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            boolean[] pendingWork,
            boolean[] deferredByCoverage,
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
            long sibTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null
                    || sib.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || (sib.childCount == 0 && !sib.hiddenEmptyRefined)
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!unhideEmpty && unhideSet.contains(sibTiered))
                    || (!sib.hiddenEmptyRefined
                            && !CutSetMaskSolver.hasNonRetiredChild(sib, retireSet))) {
                continue;
            }
            if (CutSetTreeQueries.hasAnyL0Overlap(sib.canonicalKey, mask, dataSource)) {
                return true;
            }
            if (seenKeys.contains(sibTiered)) {
                continue;
            }
            deferredByCoverage[0] = false;
            CutSetMaskSolver.CoarsenCandidate sibCand =
                    CutSetTreeQueries.evaluateCoarsenEntry(
                            sib,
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
            if (sibCand == null && allowZoomExit && !deferredByCoverage[0]) {
                sibCand =
                        tryBuildZoomExitCoarsenSibling(
                                sib,
                                cache,
                                camera,
                                radii,
                                dataSource,
                                dataRev,
                                directive,
                                descScratch,
                                desiredScratch,
                                retireSet,
                                deferredByCoverage);
            }
            if (sibCand != null) {
                seenKeys.add(sibTiered);
                candidates.add(sibCand);
            } else {
                return true;
            }
        }
        return false;
    }

    private static CutSetMaskSolver.CoarsenCandidate tryBuildZoomExitCoarsenSibling(
            PyramidResidencyCache.NodeEntry sib,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            boolean[] deferredByCoverage) {
        CutSetTreeQueries.evaluateEntryWithDataInto(
                camera, radii, sib, dataSource, dataRev, desiredScratch);
        if (desiredScratch.desiredLod < sib.lodLevel) {
            return null;
        }
        if (directive.targetRetireSlots() == 0
                && !CutSetFallbackHandoffPlanner.superNodeCoversAllResidentChildrenForCoarsen(
                        sib, cache, dataSource, retireSet, descScratch)) {
            deferredByCoverage[0] = true;
            return null;
        }
        descScratch.clear();
        CutSetTreeQueries.collectNonRetiredDescendants(
                sib.tieredKey, cache, retireSet, descScratch);
        if (descScratch.isEmpty()) {
            return sib.hiddenEmptyRefined && sib.childCount == 0
                    ? new CutSetMaskSolver.CoarsenCandidate(
                            sib, desiredScratch.nearestDistMeters, 0, true, true)
                    : null;
        }
        return new CutSetMaskSolver.CoarsenCandidate(
                sib, desiredScratch.nearestDistMeters, descScratch.size(), true, true);
    }

    /**
     * Returns {@code true} iff {@code parent}'s column has another {@code DORMANT_HIDDEN} vertical
     * {@code ny} sibling holding active/refined macro descendants, preventing isolated single-slice
     * coarsening during vacated-L0 handling.
     */
    static boolean hasRefinedSiblingInColumn(
            PyramidResidencyCache.NodeEntry parent,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        return hasUnmatchedRefinedSibling(
                parent.nodeShift,
                parent.canonicalKey,
                PackedNodeKey.ny(parent.canonicalKey),
                null,
                camera,
                cache,
                retireSet,
                unhideSet);
    }

    /**
     * Verifies that every non-retired, non-unhidden {@code DORMANT_HIDDEN} refined {@code ny} slice
     * in {@code group}'s super-node column is present in {@code group.members()} before committing
     * {@code 0 B} coarsening.
     */
    static boolean isCoarsenColumnGroupComplete(
            CutSetMaskSolver.CoarsenColumnGroup group,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        return group.members().isEmpty()
                || !hasUnmatchedRefinedSibling(
                        group.nodeShift(),
                        group.members().get(0).parent().canonicalKey,
                        Integer.MIN_VALUE,
                        group.members(),
                        camera,
                        cache,
                        retireSet,
                        unhideSet);
    }

    private static boolean hasUnmatchedRefinedSibling(
            int shift,
            long sampleCanonicalKey,
            int skipNy,
            List<CutSetMaskSolver.CoarsenCandidate> allowedMembers,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        if (shift <= 0) {
            return false;
        }
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(sampleCanonicalKey);
        int nz = PackedNodeKey.nz(sampleCanonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (ny == skipNy) {
                continue;
            }
            long sibTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            if (CutSetMaskSolver.containsKey(retireSet, sibTiered)
                    || CutSetMaskSolver.containsKey(unhideSet, sibTiered)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null
                    || sib.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || (!sib.hiddenEmptyRefined
                            && !CutSetMaskSolver.hasNonRetiredChild(sib, retireSet))) {
                continue;
            }
            if (allowedMembers == null || !containsCoarsenMember(allowedMembers, sibTiered)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Verifies that no vertical {@code ny} sibling in {@code group}'s super-node column will remain
     * {@code ACTIVE} (resident, unhiding, just-uploaded, quarantined, or unadmitted at {@code
     * rootShift}) at {@code shift} if {@code group} refines on this frame.
     */
    static boolean isRefineColumnGroupComplete(
            CutSetMaskSolver.RefineColumnGroup group,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet) {
        if (group.fine1mUpgrade() || group.members().isEmpty()) {
            return true;
        }
        PyramidResidencyCache.NodeEntry sample = group.members().get(0).node();
        int shift = sample.nodeShift;
        if (shift <= 0) {
            return true;
        }
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(sample.canonicalKey);
        int nz = PackedNodeKey.nz(sample.canonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        List<CutSetMaskSolver.RefineCandidate> members = group.members();
        for (int ny = minNy; ny <= maxNy; ny++) {
            long sibCanon = PackedNodeKey.pack(shift, nx, nz, ny);
            long sibTiered = PackedNodeKey.withTier(sibCanon, ResidencyTier.SUPER);
            if (containsRefineMember(members, sibTiered)
                    || CutSetMaskSolver.containsKey(retireSet, sibTiered)
                    || CutSetMaskSolver.containsKey(hideSet, sibTiered)) {
                continue;
            }
            if (CutSetMaskSolver.containsKey(unhideSet, sibTiered)
                    || CutSetMaskSolver.containsKey(uploadedKeySet, sibTiered)) {
                return false;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib != null && sib.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                return false;
            }
            if (sib == null
                    && (cache.isInQuarantine(sibTiered) || shift == rootShift)
                    && dataSource.hasNonEmptyTerrainInBounds(sibCanon)
                    && (shift != rootShift
                            || CutSetMaskSolver.classifyL0Coverage(sibCanon, mask, dataSource)
                                    != CutSetMaskSolver.L0Coverage.ALL_L0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsCoarsenMember(
            List<CutSetMaskSolver.CoarsenCandidate> members, long tieredKey) {
        for (int i = 0, n = members.size(); i < n; i++) {
            if (members.get(i).parent().tieredKey == tieredKey) return true;
        }
        return false;
    }

    private static boolean containsRefineMember(
            List<CutSetMaskSolver.RefineCandidate> members, long tieredKey) {
        for (int i = 0, n = members.size(); i < n; i++) {
            if (members.get(i).node().tieredKey == tieredKey) return true;
        }
        return false;
    }
}
