package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless Phase-4 in-place COW replacement &amp; derived-to-native upgrade planner extracted
 * from {@link CutSetMaskSolver}.
 *
 * <p>Guarantees that every {@code replacesExistingSlot == true} upload preserves {@link
 * PyramidResidencyCache.NodeResidencyState#DORMANT_HIDDEN} visibility on the GPU arena by staging
 * the replaced key in {@code hideSet} whenever it is not explicitly scheduled for unhide.
 */
final class CutSetCowReplacementPlanner {

    static final int MAX_UPGRADES_PER_FRAME = 64;
    private static final int MAX_SUPER_REFRESHES_PER_FRAME = 64;

    private CutSetCowReplacementPlanner() {}

    static void passThroughCowReplacements(
            List<UploadTicket> cowReplacementTickets,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads) {
        if (cowReplacementTickets == null || cowReplacementTickets.isEmpty()) {
            return;
        }
        for (UploadTicket cow : cowReplacementTickets) {
            if (cow == null || !cow.replacesExistingSlot()) {
                continue;
            }
            long tk = cow.tieredNodeKey();
            if (cache.isResident(tk) && !retireSet.contains(tk)) {
                uploads.add(cow);
                PyramidResidencyCache.NodeEntry existing = cache.entry(tk);
                plannedUploads.add(
                        new CutSetMaskSolver.PlannedUpload(
                                cow,
                                existing.parentTieredKey,
                                existing.state,
                                existing.zoomBoosted,
                                existing.hiddenByL0,
                                false));
                preserveDormantHiddenOnCowReplace(existing, unhideSet, hideSet);
            }
        }
    }

    static void upgradeDerivedNodesToNative(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            int maxUpgradesPerFrame,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            boolean[] pendingWork) {
        upgradeDerivedNodesToNative(
                frameIndex,
                cache,
                dataSource,
                dataSource.readableDataVersion(),
                true,
                null,
                0L,
                maxUpgradesPerFrame,
                retireSet,
                unhideSet,
                hideSet,
                plannedHides,
                uploads,
                plannedUploads,
                pendingWork);
    }

    static void upgradeDerivedNodesToNative(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            long readableVer,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int maxUpgradesPerFrame,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            boolean[] pendingWork) {
        List<PyramidResidencyCache.NodeEntry> derived = cache.derivedEntries();
        int totalDerived = derived.size();
        if (totalDerived == 0 || maxUpgradesPerFrame <= 0) {
            if (totalDerived == 0 && pacing != null) {
                pacing.beginDerivedUpgradeSlice(readableVer, dataRevisionChanged, 0);
            }
            return;
        }
        int sliceCap =
                pacing != null
                        ? pacing.beginDerivedUpgradeSlice(
                                readableVer, dataRevisionChanged, totalDerived)
                        : totalDerived;
        if (sliceCap <= 0) {
            return;
        }
        int start = pacing != null ? Math.floorMod(pacing.derivedUpgradeCursor(), totalDerived) : 0;
        long budgetNs =
                (pacing != null && solveDeadlineNanos > 0L)
                        ? pacing.remainingPhaseBudgetNanos(
                                solveDeadlineNanos,
                                CutSetSolverPacingState.DERIVED_UPGRADE_BUDGET_NANOS)
                        : 0L;
        if (budgetNs < 0L) {
            budgetNs = CutSetSolverPacingState.DERIVED_UPGRADE_BUDGET_NANOS >>> 1;
        }
        long startNs = budgetNs > 0L ? System.nanoTime() : 0L;
        int cap = maxUpgradesPerFrame;
        int upgraded = 0;
        boolean hitUpgradeCap = false;
        boolean retiredObsolete = false;
        int scanned = 0;
        PrimitiveLongHashSet processedCols = null;
        List<PyramidResidencyCache.NodeEntry> colUpgrades = new ArrayList<>(8);
        List<PyramidResidencyCache.NodeEntry> colRetires = new ArrayList<>(4);
        for (; scanned < sliceCap; scanned++) {
            if (budgetNs > 0L
                    && scanned >= 32
                    && (scanned & 15) == 0
                    && (System.nanoTime() - startNs) >= budgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= totalDerived) {
                idx -= totalDerived;
            }
            PyramidResidencyCache.NodeEntry e = derived.get(idx);
            if (!e.derivedChild || CutSetMaskSolver.containsKey(retireSet, e.tieredKey)) {
                continue;
            }
            int shift = e.nodeShift;
            int nx = PackedNodeKey.nx(e.canonicalKey);
            int nz = PackedNodeKey.nz(e.canonicalKey);
            long colKey = PackedNodeKey.columnKey(shift, nx, nz);
            if (processedCols != null && processedCols.contains(colKey)) {
                continue;
            }
            if (processedCols == null) {
                processedCols = new PrimitiveLongHashSet(16);
            }
            processedCols.add(colKey);

            colUpgrades.clear();
            colRetires.clear();
            boolean columnBlocked = false;
            int ext = 1 << shift;
            int eNy = PackedNodeKey.ny(e.canonicalKey);
            int minNy = Math.min(eNy, Math.floorDiv(-4, ext));
            int maxNy = Math.max(eNy, Math.floorDiv(23, ext));
            for (int ny = minNy; ny <= maxNy; ny++) {
                long sibKey = PackedNodeKey.withTier(PackedNodeKey.pack(shift, nx, nz, ny), e.tier);
                PyramidResidencyCache.NodeEntry sib = ny == eNy ? e : cache.entry(sibKey);
                if (sib == null
                        || !sib.derivedChild
                        || CutSetMaskSolver.containsKey(retireSet, sib.tieredKey)) {
                    continue;
                }
                if (dataSource.hasNodeData(sib.canonicalKey, sib.tier)) {
                    colUpgrades.add(sib);
                } else if (dataSource.isDataLoadPending(sib.canonicalKey, sib.tier)) {
                    pendingWork[0] = true;
                    columnBlocked = true;
                } else if (!dataSource.hasNonEmptyTerrainInBounds(sib.canonicalKey)
                        && sib.childCount == 0) {
                    colRetires.add(sib);
                } else {
                    columnBlocked = true;
                }
            }
            if (columnBlocked) {
                continue;
            }
            if (!colUpgrades.isEmpty()) {
                if (upgraded > 0 && upgraded + colUpgrades.size() > cap) {
                    pendingWork[0] = true;
                    hitUpgradeCap = true;
                    break;
                }
                int nativeLod = shift == 0 ? 1 : shift;
                for (int u = 0, un = colUpgrades.size(); u < un; u++) {
                    PyramidResidencyCache.NodeEntry sib = colUpgrades.get(u);
                    UploadTicket nativeReplace =
                            new UploadTicket(
                                    sib.tieredKey,
                                    nativeLod,
                                    sib.nodeShift,
                                    sib.fine1m,
                                    false,
                                    true,
                                    Math.max(
                                            0,
                                            dataSource.estimatedVoxelQuads(
                                                    sib.canonicalKey, sib.tier)),
                                    Math.max(
                                            0,
                                            dataSource.estimatedGeneralQuads(
                                                    sib.canonicalKey, sib.tier)),
                                    frameIndex);
                    uploads.add(nativeReplace);
                    plannedUploads.add(
                            new CutSetMaskSolver.PlannedUpload(
                                    nativeReplace,
                                    sib.parentTieredKey,
                                    sib.state,
                                    sib.zoomBoosted,
                                    sib.hiddenByL0,
                                    false));
                    preserveDormantHiddenOnCowReplace(sib, unhideSet, hideSet);
                    upgraded++;
                }
            }
            for (int r = 0, rn = colRetires.size(); r < rn; r++) {
                PyramidResidencyCache.NodeEntry sib = colRetires.get(r);
                retireSet.add(sib.tieredKey);
                unhideSet.remove(sib.tieredKey);
                hideSet.remove(sib.tieredKey);
                retiredObsolete = true;
            }
        }
        if (pacing != null) {
            pacing.advanceDerivedUpgradeCursor(
                    start,
                    scanned,
                    totalDerived,
                    readableVer,
                    hitUpgradeCap || retiredObsolete || upgraded > 0);
            if (pacing.hasDerivedUpgradeRemaining()) {
                pendingWork[0] = true;
            }
        }
        if (retiredObsolete) {
            plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
        }
    }

    /**
     * Emits zero-net-new-slot COW replacement tickets ({@code replacesExistingSlot = true})
     * whenever a background page rollup enriches an already-resident {@code L2..L4} super-node
     * (e.g., folding newly archived child {@code L1} columns into a partial {@code L2} ocean/cliff
     * block).
     */
    static void refreshUpdatedSuperNodesInPlace(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            long dataRev,
            long readableVer,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            boolean[] pendingWork) {
        if (pacing == null
                ? !dataRevisionChanged
                : !pacing.shouldRefreshUpdatedSuperNodes(
                        dataRev, readableVer, dataRevisionChanged)) {
            if (pacing != null
                    && pacing.isSuperRefreshDeferredByPhase(
                            dataRev, readableVer, dataRevisionChanged)) {
                pendingWork[0] = true;
            }
            return;
        }
        int refreshed = 0;
        boolean capped = false;
        boolean anyLoadPending = false;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.nodeShift <= 0
                    || e.derivedChild
                    || CutSetMaskSolver.containsKey(retireSet, e.tieredKey)
                    || CutSetMaskSolver.containsKey(uploadedKeySet, e.tieredKey)) {
                continue;
            }
            if (!dataSource.hasNodeData(e.canonicalKey, e.tier)) {
                if (dataSource.isDataLoadPending(e.canonicalKey, e.tier)) {
                    anyLoadPending = true;
                    pendingWork[0] = true;
                }
                continue;
            }
            int liveVq = Math.max(0, dataSource.estimatedVoxelQuads(e.canonicalKey, e.tier));
            int liveGq = Math.max(0, dataSource.estimatedGeneralQuads(e.canonicalKey, e.tier));
            if (liveVq == e.estimatedVoxelQuads && liveGq == e.estimatedGeneralQuads) {
                continue;
            }
            if (refreshed >= MAX_SUPER_REFRESHES_PER_FRAME) {
                pendingWork[0] = true;
                capped = true;
                break;
            }
            UploadTicket cow =
                    new UploadTicket(
                            e.tieredKey,
                            e.lodLevel,
                            e.nodeShift,
                            false,
                            false,
                            true,
                            liveVq,
                            liveGq,
                            frameIndex);
            uploads.add(cow);
            uploadedKeySet.add(e.tieredKey);
            plannedUploads.add(
                    new CutSetMaskSolver.PlannedUpload(
                            cow, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
            preserveDormantHiddenOnCowReplace(e, unhideSet, hideSet);
            refreshed++;
        }
        if (pacing != null) {
            pacing.recordSuperRefresh(
                    dataRev,
                    readableVer,
                    !capped && !anyLoadPending,
                    anyLoadPending && !capped,
                    refreshed > 0);
        }
    }

    static void pruneUploadsUnderRetiredAncestors(
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedUpload> stagedCommitUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        if (retireSet.isEmpty()
                || (plannedUploads.isEmpty()
                        && stagedCommitUploads.isEmpty()
                        && plannedReparents.isEmpty())) {
            return;
        }
        PrimitiveLongHashSet dropped = new PrimitiveLongHashSet(16);
        boolean changed = true;
        while (changed) {
            changed = false;
            changed |= collectDroppedPlannedUploads(plannedUploads, retireSet, dropped);
            changed |= collectDroppedPlannedUploads(stagedCommitUploads, retireSet, dropped);
        }
        if (!plannedReparents.isEmpty()) {
            plannedReparents.removeIf(pr ->
                    retireSet.contains(pr.childTieredKey())
                            || retireSet.contains(pr.newParentTieredKey())
                            || dropped.contains(pr.newParentTieredKey()));
        }
        if (dropped.isEmpty()) {
            return;
        }
        plannedUploads.removeIf(pu -> dropped.contains(pu.ticket().tieredNodeKey()));
        stagedCommitUploads.removeIf(pu -> dropped.contains(pu.ticket().tieredNodeKey()));
        uploads.removeIf(ut -> dropped.contains(ut.tieredNodeKey()));
        hideSet.removeAll(dropped);
        unhideSet.removeAll(dropped);
        plannedHides.removeIf(ph -> dropped.contains(ph.tieredKey()));
    }

    private static boolean collectDroppedPlannedUploads(
            List<CutSetMaskSolver.PlannedUpload> list,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet dropped) {
        boolean changed = false;
        for (int i = 0, n = list.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = list.get(i);
            long tk = pu.ticket().tieredNodeKey();
            if (dropped.contains(tk)) {
                continue;
            }
            if (retireSet.contains(tk)
                    || (pu.parentTieredKey() != PyramidResidencyCache.NO_PARENT
                            && (retireSet.contains(pu.parentTieredKey())
                                    || dropped.contains(pu.parentTieredKey())))) {
                dropped.add(tk);
                changed = true;
            }
        }
        return changed;
    }

    static void pruneOrphanedHandoffRetires(
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> stagedCommitUploads,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet retireSet) {
        if (plannedHandoffRetires.isEmpty()) {
            return;
        }
        PrimitiveLongHashSet liveUploadKeys =
                new PrimitiveLongHashSet(
                        Math.max(4, (uploads.size() + stagedCommitUploads.size()) * 2));
        for (int i = 0, n = uploads.size(); i < n; i++) {
            liveUploadKeys.add(uploads.get(i).tieredNodeKey());
        }
        for (int i = 0, n = stagedCommitUploads.size(); i < n; i++) {
            liveUploadKeys.add(stagedCommitUploads.get(i).ticket().tieredNodeKey());
        }
        plannedHandoffRetires.removeIf(phr -> {
            if (!liveUploadKeys.contains(phr.replacementUploadKey())) {
                retireSet.remove(phr.fallbackTieredKey());
                return true;
            }
            return false;
        });
    }

    private static void preserveDormantHiddenOnCowReplace(
            PyramidResidencyCache.NodeEntry entry,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet) {
        if (entry.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                && !CutSetMaskSolver.containsKey(unhideSet, entry.tieredKey)) {
            hideSet.add(entry.tieredKey);
        }
    }
}
