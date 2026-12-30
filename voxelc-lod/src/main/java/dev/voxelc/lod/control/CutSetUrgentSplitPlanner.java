package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless urgent RD-edge straddler splitter and vacated-L0 sub-cell backfill planner
 * extracted from {@link CutSetMaskSolver} and {@link CutSetColumnAtomicityPlanner}.
 *
 * <p>Guarantees vertical {@code ny}/{@code sy} lockstep across horizontal columns whenever urgent
 * L0-edge splits or sub-cell backfills descend below {@code L2}/{@code L3}/{@code L4}.
 */
final class CutSetUrgentSplitPlanner {

    private CutSetUrgentSplitPlanner() {}

    /**
     * Splits L0-straddling super-nodes column-atomically across all {@code ACTIVE} vertical {@code
     * ny} siblings in the same horizontal {@code (nodeShift, nx, nz)} column so urgent RD-edge
     * splits never leave deep underground siblings {@code ACTIVE} at coarser LODs alongside fine
     * surface splits.
     */
    static int splitStraddlingColumnsAtomic(
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budget,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        if (urgentSplitNodes.isEmpty()) {
            return 0;
        }
        int remaining = budget;
        int totalUsed = 0;
        PrimitiveLongHashSet processedCols = new PrimitiveLongHashSet(8);
        for (int idx = 0, n = urgentSplitNodes.size(); idx < n; idx++) {
            PyramidResidencyCache.NodeEntry seed = urgentSplitNodes.get(idx);
            if (retireSet.contains(seed.tieredKey)
                    || unhideSet.contains(seed.tieredKey)
                    || hideSet.contains(seed.tieredKey)) {
                continue;
            }
            int shift = seed.nodeShift;
            int nx = PackedNodeKey.nx(seed.canonicalKey);
            int nz = PackedNodeKey.nz(seed.canonicalKey);
            long colKey = PackedNodeKey.columnKey(shift, nx, nz);
            if (!processedCols.add(colKey)) {
                continue;
            }
            List<PyramidResidencyCache.NodeEntry> colSlices = new ArrayList<>(4);
            List<PyramidResidencyCache.NodeEntry> overlappingSlices = new ArrayList<>(2);
            int ext = 1 << shift;
            int minNy = Math.floorDiv(camera.minSecY(), ext);
            int maxNy = Math.floorDiv(camera.maxSecY(), ext);
            boolean seedIncluded = false;
            boolean deferDueToCoarseningSibling = false;
            for (int ny = maxNy; ny >= minNy; ny--) {
                long sibTiered =
                        PackedNodeKey.withTier(
                                PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
                if (retireSet.contains(sibTiered) || hideSet.contains(sibTiered)) {
                    continue;
                }
                PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
                if (sib == null) {
                    continue;
                }
                boolean unhiding = unhideSet.contains(sibTiered);
                if (unhiding && sib.childCount != 0) {
                    deferDueToCoarseningSibling = true;
                    continue;
                }
                if (sib.childCount != 0) {
                    continue;
                }
                boolean isSeed = sib.tieredKey == seed.tieredKey;
                boolean overlap =
                        isSeed
                                || CutSetTreeQueries.hasAnyL0Overlap(
                                        sib.canonicalKey, mask, dataSource);
                if (sib.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                        || unhiding
                        || overlap) {
                    colSlices.add(sib);
                    if (overlap) {
                        overlappingSlices.add(sib);
                    }
                    if (isSeed) {
                        seedIncluded = true;
                    }
                }
            }
            if (!seedIncluded) {
                colSlices.add(seed);
                overlappingSlices.add(seed);
            }

            PrimitiveLongHashSet forcedSplitCols =
                    CutSetFallbackHandoffPlanner.collectForcedSplitColumnsForEntries(
                            colSlices, shift, camera, radii, mask, dataSource, cache, retireSet);
            List<UploadTicket> colUploads = new ArrayList<>();
            List<CutSetMaskSolver.PlannedUpload> colPlanned = new ArrayList<>();
            List<Long> colHides = new ArrayList<>();
            List<CutSetMaskSolver.PlannedReparent> colReparents = new ArrayList<>();
            PrimitiveLongList colHiddenRetires = new PrimitiveLongList();
            List<CutSetMaskSolver.PlannedHandoffRetire> colHandoffRetires = new ArrayList<>();
            int[] colDerived = {0};
            boolean allOk = !deferDueToCoarseningSibling && remaining > 0;
            for (int s = 0, sn = colSlices.size(); allOk && s < sn; s++) {
                PyramidResidencyCache.NodeEntry slice = colSlices.get(s);
                int sliceBudget = remaining - colUploads.size();
                if (sliceBudget <= 0) {
                    allOk = false;
                    break;
                }
                List<UploadTicket> subU = new ArrayList<>();
                List<CutSetMaskSolver.PlannedUpload> subP = new ArrayList<>();
                List<Long> subH = new ArrayList<>();
                List<CutSetMaskSolver.PlannedReparent> subR = new ArrayList<>();
                PrimitiveLongList subRet = new PrimitiveLongList();
                List<CutSetMaskSolver.PlannedHandoffRetire> subHr = new ArrayList<>();
                int[] subDer = {0};
                boolean ok =
                        CutSetFallbackHandoffPlanner.collectRecursiveSplitForBootstrap(
                                slice.tieredKey,
                                slice.canonicalKey,
                                slice.nodeShift,
                                slice.lodLevel,
                                frameIndex,
                                camera,
                                radii,
                                cache,
                                mask,
                                dataSource,
                                sliceBudget,
                                true,
                                true,
                                subU,
                                subP,
                                subH,
                                subR,
                                subRet,
                                subHr,
                                uploadedKeySet,
                                retireSet,
                                subDer,
                                null,
                                null,
                                null,
                                forcedSplitCols);
                if (!ok || subU.size() > sliceBudget) {
                    allOk = false;
                    break;
                }
                colUploads.addAll(subU);
                colPlanned.addAll(subP);
                colHides.addAll(subH);
                colReparents.addAll(subR);
                for (int ri = 0, rn = subRet.size(); ri < rn; ri++) {
                    colHiddenRetires.add(subRet.get(ri));
                }
                colHandoffRetires.addAll(subHr);
                colDerived[0] += subDer[0];
            }

            if (!allOk
                    || colUploads.size() > remaining
                    || StagedAtomicColumnUploader.hasMixedActiveColumnLod(
                            colPlanned, colReparents, cache)) {
                for (int s = 0, sn = overlappingSlices.size(); s < sn; s++) {
                    PyramidResidencyCache.NodeEntry ov = overlappingSlices.get(s);
                    if (ov.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                            && !CutSetMaskSolver.containsKey(hideSet, ov.tieredKey)) {
                        CutSetMaskSolver.recordHide(ov, true, false, hideSet, plannedHides);
                        stats[2]++;
                    }
                }
                pendingWork[0] = true;
                continue;
            }

            CutSetFallbackHandoffPlanner.applySplitRetires(
                    colHiddenRetires,
                    colHandoffRetires,
                    plannedHandoffRetires,
                    retireSet,
                    hideSet,
                    unhideSet,
                    null);
            uploads.addAll(colUploads);
            for (UploadTicket ut : colUploads) {
                uploadedKeySet.add(ut.tieredNodeKey());
            }
            plannedUploads.addAll(colPlanned);
            plannedReparents.addAll(colReparents);
            for (int s = 0, sn = colSlices.size(); s < sn; s++) {
                PyramidResidencyCache.NodeEntry slice = colSlices.get(s);
                boolean wasUnhiding = unhideSet.remove(slice.tieredKey);
                boolean wasActive =
                        wasUnhiding
                                || slice.state == PyramidResidencyCache.NodeResidencyState.ACTIVE;
                hideSet.add(slice.tieredKey);
                plannedHides.add(
                        new CutSetMaskSolver.PlannedHide(
                                slice.tieredKey, false, true, wasActive, true, true));
            }
            for (long hk : colHides) {
                hideSet.add(hk);
                plannedHides.add(
                        new CutSetMaskSolver.PlannedHide(hk, false, true, false, true, true));
            }
            stats[1] += colDerived[0];
            remaining = Math.max(0, remaining - colUploads.size());
            totalUsed += colUploads.size();
        }
        return totalUsed;
    }

    /**
     * Pre-scans all vertical {@code sy} slices of a horizontal sub-column {@code (childShift, sx,
     * sz)} inside {@code parent} (and any resident vertical {@code ny} sibling of {@code parent})
     * so {@link #fillMissingSubCells} never mixes an {@code ACTIVE} coarse slice with a split fine
     * slice.
     */
    static PrimitiveLongHashSet collectSubColumnForcedSplits(
            int subSx,
            int subSz,
            int childShift,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet) {
        if (childShift <= 0) {
            return null;
        }
        int childLod = childShift;
        int step = 1 << childShift;
        int childNx = Math.floorDiv(subSx, step);
        int childNz = Math.floorDiv(subSz, step);
        int minNy = Math.floorDiv(camera.minSecY(), step);
        int maxNy = Math.floorDiv(camera.maxSecY(), step);
        long subColKey = PackedNodeKey.columnKey(childShift, childNx, childNz);
        PrimitiveLongHashSet forced = null;
        for (int ny = maxNy; ny >= minNy; ny--) {
            long childCanonical = PackedNodeKey.pack(childShift, childNx, childNz, ny);
            long childTiered = PackedNodeKey.withTier(childCanonical, ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry existing = cache.entry(childTiered);
            boolean existingSplit =
                    existing != null
                            && !retireSet.contains(childTiered)
                            && existing.state
                                    == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                            && (existing.hiddenEmptyRefined
                                    || CutSetMaskSolver.hasNonRetiredChild(existing, retireSet));
            boolean hasFallback =
                    CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                            childCanonical, cache, retireSet);
            if (!existingSplit
                    && !hasFallback
                    && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                continue;
            }
            CutSetMaskSolver.L0Coverage cov =
                    CutSetMaskSolver.classifyL0Coverage(childCanonical, mask, dataSource);
            boolean mustSplit =
                    existingSplit
                            || cov == CutSetMaskSolver.L0Coverage.PARTIAL
                            || (hasFallback
                                    && cov == CutSetMaskSolver.L0Coverage.NONE
                                    && !CutSetFallbackHandoffPlanner.canDirectCoarseHandoff(
                                            childCanonical,
                                            childLod,
                                            cov,
                                            camera,
                                            radii,
                                            cache,
                                            dataSource,
                                            retireSet));
            if (mustSplit) {
                if (forced == null) {
                    forced = new PrimitiveLongHashSet(4);
                }
                forced.add(subColKey);
                if (childShift > 2) {
                    forced =
                            CutSetFallbackHandoffPlanner.markForcedSubColumns(
                                    childCanonical,
                                    childShift,
                                    camera,
                                    radii,
                                    mask,
                                    dataSource,
                                    cache,
                                    retireSet,
                                    forced);
                }
            }
        }
        return forced;
    }

    /**
     * Backfills vacated-L0 sub-cells under a split {@code DORMANT_HIDDEN} parent atomically per
     * sub-column.
     */
    static int fillMissingSubCells(
            PyramidResidencyCache.NodeEntry parent,
            boolean preferFineBackfill,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budget,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        if (budget <= 0 || parent.nodeShift <= 0) {
            return -1;
        }
        int childShift = parent.nodeShift == 2 ? 0 : (parent.nodeShift - 1);
        int childLod = childShift == 0 ? 1 : childShift;
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int x0 = PackedNodeKey.originSectionX(parent.canonicalKey);
        int y0 = PackedNodeKey.originSectionY(parent.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(parent.canonicalKey);
        int ext = PackedNodeKey.extentSections(parent.canonicalKey);
        int step = 1 << childShift;
        boolean allowPartialColumns =
                preferFineBackfill
                        || CutSetMaskSolver.classifyL0Coverage(
                                        parent.canonicalKey, mask, dataSource)
                                != CutSetMaskSolver.L0Coverage.NONE;

        List<UploadTicket> localUploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> localPlanned = new ArrayList<>();
        List<Long> localHides = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> localReparents = new ArrayList<>();
        PrimitiveLongList localFallbackRetires = new PrimitiveLongList();
        List<CutSetMaskSolver.PlannedHandoffRetire> localHandoffRetires = new ArrayList<>();
        int totalLocalDerived = 0;
        boolean anyIncomplete = false;

        List<UploadTicket> colUploads = new ArrayList<>(4);
        List<CutSetMaskSolver.PlannedUpload> colPlanned = new ArrayList<>(4);
        List<Long> colHides = new ArrayList<>(4);
        List<CutSetMaskSolver.PlannedReparent> colReparents = new ArrayList<>(4);
        PrimitiveLongList colFallbackRetires = new PrimitiveLongList();
        List<CutSetMaskSolver.PlannedHandoffRetire> colHandoffRetires = new ArrayList<>(4);
        int[] colDerived = {0};

        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sz = z0; sz < z0 + ext; sz += step) {
                PrimitiveLongHashSet subForcedSplitCols =
                        childShift > 0
                                ? collectSubColumnForcedSplits(
                                        sx,
                                        sz,
                                        childShift,
                                        camera,
                                        radii,
                                        mask,
                                        dataSource,
                                        cache,
                                        retireSet)
                                : null;
                colUploads.clear();
                colPlanned.clear();
                colHides.clear();
                colReparents.clear();
                colFallbackRetires.clear();
                colHandoffRetires.clear();
                colDerived[0] = 0;
                boolean colComplete = true;
                int colBudget = budget - localUploads.size();

                for (int sy = y0 + ext - step; sy >= y0; sy -= step) {
                    long childCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    boolean hasFallback =
                            CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                                    childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    CutSetMaskSolver.L0Coverage cov =
                            CutSetMaskSolver.classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    boolean forceSplit =
                            childShift > 0
                                    && subForcedSplitCols != null
                                    && subForcedSplitCols.contains(
                                            PackedNodeKey.columnKey(
                                                    childShift,
                                                    PackedNodeKey.nx(childCanonical),
                                                    PackedNodeKey.nz(childCanonical)));
                    if (cache.isResident(childTiered) && !retireSet.contains(childTiered)) {
                        if (childShift == 0) {
                            PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                            if (existingL1 != null
                                    && existingL1.parentTieredKey
                                            == PyramidResidencyCache.NO_PARENT) {
                                colReparents.add(
                                        new CutSetMaskSolver.PlannedReparent(
                                                childTiered, parent.tieredKey));
                            }
                        } else if (forceSplit
                                && !splitExistingSuperSiblingIfNeeded(
                                        childTiered,
                                        childCanonical,
                                        childShift,
                                        frameIndex,
                                        camera,
                                        radii,
                                        cache,
                                        mask,
                                        dataSource,
                                        colBudget,
                                        colUploads,
                                        colPlanned,
                                        colHides,
                                        colReparents,
                                        colFallbackRetires,
                                        colHandoffRetires,
                                        uploadedKeySet,
                                        hideSet,
                                        unhideSet,
                                        retireSet,
                                        colDerived,
                                        subForcedSplitCols)) {
                            colComplete = false;
                            break;
                        }
                        continue;
                    }
                    if (cache.isInQuarantine(childTiered) || uploadedKeySet.contains(childTiered)) {
                        colComplete = false;
                        break;
                    }
                    if (colUploads.size() >= colBudget) {
                        colComplete = false;
                        break;
                    }
                    if (childShift > 0
                            && !forceSplit
                            && hasFallback
                            && cov == CutSetMaskSolver.L0Coverage.NONE
                            && CutSetFallbackHandoffPlanner.canDirectCoarseHandoff(
                                    childCanonical,
                                    childLod,
                                    cov,
                                    camera,
                                    radii,
                                    cache,
                                    dataSource,
                                    retireSet)) {
                        CutSetFallbackHandoffPlanner.stageDirectCoarseChild(
                                childCanonical,
                                childTiered,
                                childTier,
                                childLod,
                                childShift,
                                parent.tieredKey,
                                frameIndex,
                                true,
                                cache,
                                dataSource,
                                retireSet,
                                colUploads,
                                colPlanned,
                                colHandoffRetires);
                        continue;
                    }
                    if ((cov == CutSetMaskSolver.L0Coverage.PARTIAL || hasFallback || forceSplit)
                            && childShift > 0) {
                        UploadTicket mid;
                        if (dataSource.hasNodeData(childCanonical, childTier)) {
                            mid =
                                    CutSetMaskSolver.buildNativeTicket(
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            false,
                                            frameIndex,
                                            dataSource);
                        } else if (cov == CutSetMaskSolver.L0Coverage.PARTIAL
                                || (forceSplit && !hasFallback)) {
                            CutSetMaskSolver.ChildTicketOutcome derivedMid =
                                    CutSetTreeQueries.buildChildTicketOrDerived(
                                            parent.canonicalKey,
                                            parent.lodLevel,
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            frameIndex,
                                            mask,
                                            dataSource,
                                            colDerived);
                            if (derivedMid.unavailable()) {
                                colComplete = false;
                                break;
                            }
                            if (derivedMid.emptyAirSkip()) {
                                continue;
                            }
                            mid = derivedMid.ticket();
                        } else if (!dataSource.isDataLoadPending(childCanonical, childTier)
                                && !CutSetFallbackHandoffPlanner
                                        .superNodeCoversFallbackRootsInSubBounds(
                                                parent.canonicalKey,
                                                childCanonical,
                                                cache,
                                                dataSource,
                                                retireSet)) {
                            continue;
                        } else {
                            colComplete = false;
                            break;
                        }
                        colUploads.add(mid);
                        colPlanned.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        mid,
                                        parent.tieredKey,
                                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                        false,
                                        false,
                                        true));
                        colHides.add(childTiered);
                        boolean ok =
                                CutSetFallbackHandoffPlanner.collectRecursiveSplitForBootstrap(
                                        childTiered,
                                        childCanonical,
                                        childShift,
                                        mid.lodLevel(),
                                        frameIndex,
                                        camera,
                                        radii,
                                        cache,
                                        mask,
                                        dataSource,
                                        colBudget,
                                        false,
                                        true,
                                        colUploads,
                                        colPlanned,
                                        colHides,
                                        colReparents,
                                        colFallbackRetires,
                                        colHandoffRetires,
                                        uploadedKeySet,
                                        retireSet,
                                        colDerived,
                                        null,
                                        null,
                                        null,
                                        subForcedSplitCols);
                        if (!ok || colUploads.size() > colBudget) {
                            colComplete = false;
                            break;
                        }
                    } else {
                        CutSetMaskSolver.ChildTicketOutcome outcome =
                                CutSetTreeQueries.buildChildTicketOrDerived(
                                        parent.canonicalKey,
                                        parent.lodLevel,
                                        childCanonical,
                                        childTier,
                                        childLod,
                                        childShift,
                                        frameIndex,
                                        mask,
                                        dataSource,
                                        colDerived);
                        if (outcome.unavailable()) {
                            colComplete = false;
                            break;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        colUploads.add(ticket);
                        colPlanned.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        ticket,
                                        parent.tieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        false,
                                        false,
                                        true));
                    }
                }

                if (colComplete
                        && childShift > 0
                        && subForcedSplitCols != null
                        && subForcedSplitCols.contains(
                                PackedNodeKey.columnKey(
                                        childShift,
                                        Math.floorDiv(sx, step),
                                        Math.floorDiv(sz, step)))) {
                    int childNx = Math.floorDiv(sx, step);
                    int childNz = Math.floorDiv(sz, step);
                    int minNy = Math.floorDiv(camera.minSecY(), step);
                    int maxNy = Math.floorDiv(camera.maxSecY(), step);
                    for (int ny = maxNy; ny >= minNy; ny--) {
                        int sibSy = ny * step;
                        if (sibSy >= y0 && sibSy < y0 + ext) {
                            continue;
                        }
                        long sibCanon = PackedNodeKey.pack(childShift, childNx, childNz, ny);
                        long sibTiered = PackedNodeKey.withTier(sibCanon, ResidencyTier.SUPER);
                        if (!splitExistingSuperSiblingIfNeeded(
                                sibTiered,
                                sibCanon,
                                childShift,
                                frameIndex,
                                camera,
                                radii,
                                cache,
                                mask,
                                dataSource,
                                colBudget,
                                colUploads,
                                colPlanned,
                                colHides,
                                colReparents,
                                colFallbackRetires,
                                colHandoffRetires,
                                uploadedKeySet,
                                hideSet,
                                unhideSet,
                                retireSet,
                                colDerived,
                                subForcedSplitCols)) {
                            colComplete = false;
                            break;
                        }
                    }
                }

                if (colComplete
                        && childShift == 0
                        && hasConflictingActiveL1InColumn(
                                sx,
                                sz,
                                camera.minSecY(),
                                camera.maxSecY(),
                                colPlanned,
                                plannedUploads,
                                cache,
                                hideSet,
                                unhideSet,
                                retireSet)) {
                    colComplete = false;
                }
                if (colComplete
                        && StagedAtomicColumnUploader.hasMixedActiveColumnLod(
                                colPlanned, colReparents, cache)) {
                    colComplete = false;
                }
                if (!colComplete) {
                    anyIncomplete = true;
                    if (!allowPartialColumns) {
                        return -1;
                    }
                    continue;
                }
                if (!colUploads.isEmpty() || !colReparents.isEmpty()) {
                    localUploads.addAll(colUploads);
                    localPlanned.addAll(colPlanned);
                    localHides.addAll(colHides);
                    localReparents.addAll(colReparents);
                    localFallbackRetires.addAll(colFallbackRetires);
                    localHandoffRetires.addAll(colHandoffRetires);
                    totalLocalDerived += colDerived[0];
                }
            }
        }
        if (anyIncomplete) {
            pendingWork[0] = true;
        }
        if (localUploads.isEmpty() && localReparents.isEmpty()) {
            return anyIncomplete ? -1 : 0;
        }
        CutSetFallbackHandoffPlanner.applySplitRetires(
                localFallbackRetires,
                localHandoffRetires,
                plannedHandoffRetires,
                retireSet,
                hideSet,
                unhideSet,
                null);
        uploads.addAll(localUploads);
        for (UploadTicket ut : localUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(localPlanned);
        plannedReparents.addAll(localReparents);
        for (long hk : localHides) {
            if (hideSet.contains(hk)) {
                continue;
            }
            boolean wasUnhiding = unhideSet.remove(hk);
            PyramidResidencyCache.NodeEntry existing = cache.entry(hk);
            boolean wasActive =
                    wasUnhiding
                            || (existing != null
                                    && existing.state
                                            == PyramidResidencyCache.NodeResidencyState.ACTIVE);
            hideSet.add(hk);
            plannedHides.add(
                    new CutSetMaskSolver.PlannedHide(hk, false, true, wasActive, true, true));
        }
        stats[1] += totalLocalDerived;
        return localUploads.size();
    }

    private static boolean splitExistingSuperSiblingIfNeeded(
            long sibTiered,
            long sibCanonical,
            int childShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int colBudget,
            List<UploadTicket> colUploads,
            List<CutSetMaskSolver.PlannedUpload> colPlanned,
            List<Long> colHides,
            List<CutSetMaskSolver.PlannedReparent> colReparents,
            PrimitiveLongList colFallbackRetires,
            List<CutSetMaskSolver.PlannedHandoffRetire> colHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            int[] colDerived,
            PrimitiveLongHashSet subForcedSplitCols) {
        if (retireSet.contains(sibTiered) || hideSet.contains(sibTiered)) {
            return true;
        }
        PyramidResidencyCache.NodeEntry existingSuper = cache.entry(sibTiered);
        if (existingSuper == null) {
            return true;
        }
        boolean unhiding = unhideSet.contains(sibTiered);
        if (unhiding && existingSuper.childCount != 0) {
            return false;
        }
        if (CutSetMaskSolver.hasNonRetiredChild(existingSuper, retireSet)
                || (existingSuper.state != PyramidResidencyCache.NodeResidencyState.ACTIVE
                        && !unhiding)) {
            return true;
        }
        colHides.add(sibTiered);
        boolean ok =
                CutSetFallbackHandoffPlanner.collectRecursiveSplitForBootstrap(
                        sibTiered,
                        sibCanonical,
                        childShift,
                        existingSuper.lodLevel,
                        frameIndex,
                        camera,
                        radii,
                        cache,
                        mask,
                        dataSource,
                        colBudget,
                        false,
                        true,
                        colUploads,
                        colPlanned,
                        colHides,
                        colReparents,
                        colFallbackRetires,
                        colHandoffRetires,
                        uploadedKeySet,
                        retireSet,
                        colDerived,
                        null,
                        null,
                        null,
                        subForcedSplitCols);
        return ok && colUploads.size() <= colBudget;
    }

    static boolean isCoveredByActiveSuperAncestorOrSplitL2(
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
            if (retireSet != null && CutSetMaskSolver.containsKey(retireSet, ancTiered)) {
                continue;
            }
            if (uploadedKeySet != null
                    && CutSetMaskSolver.containsKey(uploadedKeySet, ancTiered)
                    && (hideSet == null || !CutSetMaskSolver.containsKey(hideSet, ancTiered))) {
                return true;
            }
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc == null) {
                continue;
            }
            if (anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                    && (hideSet == null || !CutSetMaskSolver.containsKey(hideSet, ancTiered))) {
                return true;
            }
            if (pShift == 2
                    && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                return true;
            }
        }
        return false;
    }

    static boolean hasActiveSuperInHorizontalColumn(
            int sx,
            int sz,
            int minSecY,
            int maxSecY,
            int rootShift,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet) {
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            int ext = 1 << pShift;
            int nx = Math.floorDiv(sx, ext);
            int nz = Math.floorDiv(sz, ext);
            int minNy = Math.floorDiv(minSecY, ext);
            int maxNy = Math.floorDiv(maxSecY, ext);
            for (int ny = minNy; ny <= maxNy; ny++) {
                long ancTiered =
                        PackedNodeKey.withTier(
                                PackedNodeKey.pack(pShift, nx, nz, ny), ResidencyTier.SUPER);
                if ((retireSet != null && CutSetMaskSolver.containsKey(retireSet, ancTiered))
                        || (hideSet != null && CutSetMaskSolver.containsKey(hideSet, ancTiered))) {
                    continue;
                }
                if (uploadedKeySet != null
                        && CutSetMaskSolver.containsKey(uploadedKeySet, ancTiered)) {
                    return true;
                }
                PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
                if (anc != null && anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    return true;
                }
            }
        }
        return hasActiveDerivedL1InColumn(sx, sz, minSecY, maxSecY, cache, hideSet, retireSet);
    }

    private static boolean hasConflictingActiveL1InColumn(
            int sx,
            int sz,
            int minSecY,
            int maxSecY,
            List<CutSetMaskSolver.PlannedUpload> colPlanned,
            List<CutSetMaskSolver.PlannedUpload> sameFramePlannedUploads,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        int plannedLod = -1;
        for (int i = 0, n = colPlanned.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = colPlanned.get(i);
            if (pu.initialState() == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                int lod = pu.ticket().lodLevel();
                if (plannedLod >= 0 && plannedLod != lod) {
                    return true;
                }
                plannedLod = lod;
            }
        }
        if (plannedLod < 0) {
            return false;
        }
        if (sameFramePlannedUploads != null) {
            for (int i = 0, n = sameFramePlannedUploads.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = sameFramePlannedUploads.get(i);
                if (pu.preUploadOnly()
                        || pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    continue;
                }
                UploadTicket t = pu.ticket();
                if (t.lodLevel() <= 0
                        || t.lodLevel() == plannedLod
                        || (retireSet != null
                                && CutSetMaskSolver.containsKey(retireSet, t.tieredNodeKey()))
                        || (hideSet != null
                                && CutSetMaskSolver.containsKey(hideSet, t.tieredNodeKey()))) {
                    continue;
                }
                long canon = PackedNodeKey.stripTier(t.tieredNodeKey());
                int span = 1 << Math.clamp(t.nodeShift(), 0, 4);
                int x0 = PackedNodeKey.originSectionX(canon);
                int z0 = PackedNodeKey.originSectionZ(canon);
                if (sx >= x0 && sx < x0 + span && sz >= z0 && sz < z0 + span) {
                    return true;
                }
            }
        }
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            long canonical = PackedNodeKey.packLod0(sx, sy, sz);
            if (isConflictingActiveOrUnhidingTier(
                            PackedNodeKey.withTier(canonical, ResidencyTier.L1_2M),
                            plannedLod,
                            cache,
                            hideSet,
                            unhideSet,
                            retireSet)
                    || isConflictingActiveOrUnhidingTier(
                            PackedNodeKey.withTier(canonical, ResidencyTier.L1_1M),
                            plannedLod,
                            cache,
                            hideSet,
                            unhideSet,
                            retireSet)) {
                return true;
            }
        }
        int minL2Ny = Math.floorDiv(minSecY, 4);
        int maxL2Ny = Math.floorDiv(maxSecY, 4);
        int l2Nx = Math.floorDiv(sx, 4);
        int l2Nz = Math.floorDiv(sz, 4);
        for (int ny = minL2Ny; ny <= maxL2Ny; ny++) {
            long l2Tk =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(2, l2Nx, l2Nz, ny), ResidencyTier.SUPER);
            if (isConflictingActiveOrUnhidingTier(
                    l2Tk, plannedLod, cache, hideSet, unhideSet, retireSet)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isConflictingActiveOrUnhidingTier(
            long tieredKey,
            int plannedLod,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        if ((retireSet != null && CutSetMaskSolver.containsKey(retireSet, tieredKey))
                || (hideSet != null && CutSetMaskSolver.containsKey(hideSet, tieredKey))) {
            return false;
        }
        PyramidResidencyCache.NodeEntry e = cache.entry(tieredKey);
        if (e == null || e.lodLevel == plannedLod) {
            return false;
        }
        return e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                || (unhideSet != null && CutSetMaskSolver.containsKey(unhideSet, tieredKey));
    }

    private static boolean hasActiveDerivedL1InColumn(
            int sx,
            int sz,
            int minSecY,
            int maxSecY,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet) {
        if (cache.derivedEntries().isEmpty()) {
            return false;
        }
        for (int sy = minSecY; sy <= maxSecY; sy++) {
            long l1Tiered =
                    PackedNodeKey.withTier(PackedNodeKey.packLod0(sx, sy, sz), ResidencyTier.L1_2M);
            if ((retireSet != null && CutSetMaskSolver.containsKey(retireSet, l1Tiered))
                    || (hideSet != null && CutSetMaskSolver.containsKey(hideSet, l1Tiered))) {
                continue;
            }
            PyramidResidencyCache.NodeEntry e = cache.entry(l1Tiered);
            if (e != null
                    && e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                    && e.lodLevel > 1) {
                return true;
            }
        }
        return false;
    }

    static boolean hasFallbackRootInColumn(
            long sampleCanonicalKey,
            int shift,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet) {
        if (shift <= 0 || !cache.hasFallbackL1Roots()) {
            return false;
        }
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(sampleCanonicalKey);
        int nz = PackedNodeKey.nz(sampleCanonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                    PackedNodeKey.pack(shift, nx, nz, ny), cache, retireSet)) {
                return true;
            }
        }
        return false;
    }

    static void collectFallbackRootsInColumn(
            long sampleCanonicalKey,
            int shift,
            LodDesiredField.CameraFieldInput camera,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList out) {
        if (shift <= 0 || !cache.hasFallbackL1Roots()) {
            return;
        }
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(sampleCanonicalKey);
        int nz = PackedNodeKey.nz(sampleCanonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                    PackedNodeKey.pack(shift, nx, nz, ny), cache, retireSet, out);
        }
    }
}
