package dev.voxelc.lod.control;

import java.util.List;

/**
 * Pure stateless Phase-4 in-place COW replacement &amp; derived-to-native upgrade planner extracted
 * from {@link CutSetMaskSolver}.
 *
 * <p>Guarantees that every {@code replacesExistingSlot == true} upload preserves
 * {@link PyramidResidencyCache.NodeResidencyState#DORMANT_HIDDEN} visibility on the GPU arena by
 * staging the replaced key in {@code hideSet} whenever it is not explicitly scheduled for unhide.
 */
final class CutSetCowReplacementPlanner {

    static final int MAX_UPGRADES_PER_FRAME = 64;
    private static final int MAX_SUPER_REFRESHES_PER_FRAME = 64;

    private CutSetCowReplacementPlanner() {
    }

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
                plannedUploads.add(new CutSetMaskSolver.PlannedUpload(
                        cow, existing.parentTieredKey, existing.state,
                        existing.zoomBoosted, existing.hiddenByL0, false));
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
        List<PyramidResidencyCache.NodeEntry> derived = cache.derivedEntries();
        if (derived.isEmpty()) {
            return;
        }
        int cap = Math.max(1, maxUpgradesPerFrame);
        int upgraded = 0;
        boolean retiredObsolete = false;
        for (int i = 0, n = derived.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = derived.get(i);
            if (!e.derivedChild || CutSetMaskSolver.containsKey(retireSet, e.tieredKey)) {
                continue;
            }
            if (!dataSource.hasNodeData(e.canonicalKey, e.tier)) {
                if (dataSource.isDataLoadPending(e.canonicalKey, e.tier)) {
                    pendingWork[0] = true;
                } else if (!dataSource.hasNonEmptyTerrainInBounds(e.canonicalKey)) {
                    // Async native L1 region load finished and confirmed this vertical slice is empty/culled
                    // in a baked L1 column (e.g., enclosed underground section): retire the temporary DERIVED
                    // proxy (0 B) so it never lingers as a mixed-LOD/ringMismatch ghost beneath native L1.
                    retireSet.add(e.tieredKey);
                    unhideSet.remove(e.tieredKey);
                    hideSet.remove(e.tieredKey);
                    retiredObsolete = true;
                }
                continue;
            }
            if (upgraded >= cap) {
                pendingWork[0] = true;
                break;
            }
            int nativeLod = e.nodeShift == 0 ? 1 : e.nodeShift;
            UploadTicket nativeReplace = new UploadTicket(
                    e.tieredKey,
                    nativeLod,
                    e.nodeShift,
                    e.fine1m,
                    false,
                    true,
                    Math.max(0, dataSource.estimatedVoxelQuads(e.canonicalKey, e.tier)),
                    Math.max(0, dataSource.estimatedGeneralQuads(e.canonicalKey, e.tier)),
                    frameIndex);
            uploads.add(nativeReplace);
            plannedUploads.add(new CutSetMaskSolver.PlannedUpload(
                    nativeReplace, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
            preserveDormantHiddenOnCowReplace(e, unhideSet, hideSet);
            upgraded++;
        }
        if (retiredObsolete) {
            plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
        }
    }

    /**
     * Emits zero-net-new-slot COW replacement tickets ({@code replacesExistingSlot = true}) whenever a
     * background page rollup enriches an already-resident {@code L2..L4} super-node (e.g., folding newly
     * archived child {@code L1} columns into a partial {@code L2} ocean/cliff block).
     */
    static boolean refreshUpdatedSuperNodesInPlace(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            boolean[] pendingWork) {
        int refreshed = 0;
        boolean capped = false;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.nodeShift <= 0
                    || e.derivedChild
                    || CutSetMaskSolver.containsKey(retireSet, e.tieredKey)
                    || CutSetMaskSolver.containsKey(uploadedKeySet, e.tieredKey)) {
                continue;
            }
            if (!dataSource.hasNodeData(e.canonicalKey, e.tier)) {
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
            UploadTicket cow = new UploadTicket(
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
            plannedUploads.add(new CutSetMaskSolver.PlannedUpload(
                    cow, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
            preserveDormantHiddenOnCowReplace(e, unhideSet, hideSet);
            refreshed++;
        }
        return !capped;
    }

    static void pruneUploadsUnderRetiredAncestors(
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            PrimitiveLongHashSet hideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        if (retireSet.isEmpty() || (plannedUploads.isEmpty() && plannedReparents.isEmpty())) {
            return;
        }
        PrimitiveLongHashSet dropped = new PrimitiveLongHashSet(16);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (CutSetMaskSolver.PlannedUpload pu : plannedUploads) {
                long tk = pu.ticket().tieredNodeKey();
                if (dropped.contains(tk)) {
                    continue;
                }
                if (retireSet.contains(tk)
                        || (pu.parentTieredKey() != PyramidResidencyCache.NO_PARENT
                        && (retireSet.contains(pu.parentTieredKey()) || dropped.contains(pu.parentTieredKey())))) {
                    dropped.add(tk);
                    changed = true;
                }
            }
        }
        if (!plannedReparents.isEmpty()) {
            plannedReparents.removeIf(pr -> retireSet.contains(pr.childTieredKey())
                    || retireSet.contains(pr.newParentTieredKey())
                    || dropped.contains(pr.newParentTieredKey()));
        }
        if (dropped.isEmpty()) {
            return;
        }
        plannedUploads.removeIf(pu -> dropped.contains(pu.ticket().tieredNodeKey()));
        uploads.removeIf(ut -> dropped.contains(ut.tieredNodeKey()));
        hideSet.removeAll(dropped);
        plannedHides.removeIf(ph -> dropped.contains(ph.tieredKey()));
    }

    static void pruneOrphanedHandoffRetires(
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet retireSet) {
        if (plannedHandoffRetires.isEmpty()) {
            return;
        }
        PrimitiveLongHashSet liveUploadKeys = new PrimitiveLongHashSet(Math.max(4, uploads.size() * 2));
        for (UploadTicket ut : uploads) {
            liveUploadKeys.add(ut.tieredNodeKey());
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
