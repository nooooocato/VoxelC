package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless fallback {@code L1_2M -> SUPER} handoff planner and recursive bootstrap splitter
 * extracted from {@link CutSetMaskSolver}.
 *
 * <p>Guarantees that live fallback {@code L1_2M} roots are never retired ahead of a verified
 * covering super-node upload, never wiped by stale partial flushes covering only a subset of
 * quadrants, and transition directly to {@code ACTIVE} {@code L2/L3/L4} (1-slot atomic handoff)
 * when past their coarsen hysteresis distance.
 */
final class CutSetFallbackHandoffPlanner {

    private CutSetFallbackHandoffPlanner() {}

    /**
     * Returns {@code true} iff {@code canonicalSuperKey} is past its coarsen hysteresis threshold
     * ({@code desiredLod >= superLod && dist > ringRadius(superLod - 1) + 24 m}), has zero live
     * {@code L0} overlap, has native super-node data ready, and covers every non-retired fallback
     * {@code L1_2M} root inside its spatial bounds.
     */
    static boolean canDirectCoarseHandoff(
            long canonicalSuperKey,
            int superLod,
            CutSetMaskSolver.L0Coverage cov,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        if (cov != CutSetMaskSolver.L0Coverage.NONE
                || superLod < 2
                || camera == null
                || radii == null) {
            return false;
        }
        if (!dataSource.hasNodeData(canonicalSuperKey, ResidencyTier.SUPER)) {
            return false;
        }
        LodDesiredField.MutableDesiredNodeResult desired =
                new LodDesiredField.MutableDesiredNodeResult();
        CutSetMaskSolver.evaluateWithDataInto(
                camera, radii, canonicalSuperKey, dataSource, desired);
        double ringR = CutSetMaskSolver.ringRadiusForLod(superLod - 1, radii);
        if (desired.desiredLod < superLod
                || desired.nearestDistMeters
                        <= ringR + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS) {
            return false;
        }
        return superNodeCoversFallbackRootsInSubBounds(
                canonicalSuperKey, canonicalSuperKey, cache, dataSource, retireSet);
    }

    /**
     * Returns {@code true} iff {@code superCanonicalKey} covers every non-retired standalone
     * fallback {@code L1_2M} root inside {@code subBoundsCanonicalKey}.
     */
    static boolean superNodeCoversFallbackRootsInSubBounds(
            long superCanonicalKey,
            long subBoundsCanonicalKey,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        PrimitiveLongList fallbacks = new PrimitiveLongList();
        CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                subBoundsCanonicalKey, cache, retireSet, fallbacks);
        for (int i = 0, n = fallbacks.size(); i < n; i++) {
            if (!dataSource.superNodeCoversFallbackColumn(superCanonicalKey, fallbacks.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Guards zero-byte coarsening of a {@code DORMANT_HIDDEN} super-node so stale partial geometry
     * never unhides over freshly-unloaded unrolled {@code L1} sections (either standalone fallback
     * roots or already-reparented {@code L1} descendants on a dirty frontier page).
     */
    static boolean superNodeCoversAllResidentChildrenForCoarsen(
            PyramidResidencyCache.NodeEntry parent,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList descScratch) {
        if (parent.nodeShift <= 0) {
            return true;
        }
        if (CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                        parent.canonicalKey, cache, retireSet)
                && !superNodeCoversFallbackRootsInSubBounds(
                        parent.canonicalKey, parent.canonicalKey, cache, dataSource, retireSet)) {
            return false;
        }
        if (!dataSource.isSuperNodePageDirty(parent.canonicalKey)) {
            return true;
        }
        if (dataSource.hasNodeData(parent.canonicalKey, parent.tier)) {
            int liveVq =
                    Math.max(0, dataSource.estimatedVoxelQuads(parent.canonicalKey, parent.tier));
            if (liveVq != parent.estimatedVoxelQuads) {
                return false;
            }
        }
        descScratch.clear();
        CutSetTreeQueries.collectNonRetiredDescendants(
                parent.tieredKey, cache, retireSet, descScratch);
        for (int i = 0, n = descScratch.size(); i < n; i++) {
            long dk = descScratch.get(i);
            if (PackedNodeKey.nodeShift(dk) == 0
                    && !dataSource.superNodeCoversFallbackColumn(parent.canonicalKey, dk)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Admits one newly-available horizon root whose bounds contain live fallback {@code L1_2M}
     * roots. Uses 1-slot direct coarse handoff when past {@code r3 + 24 m}, distance-aware
     * recursive bootstrap split otherwise, and preserves unrolled partial-flush fallback roots
     * without destructive wipes.
     *
     * @return number of upload slots consumed ({@code 0} if deferred with {@code rootPending[0] =
     *     true})
     */
    static int admitFallbackHandoffRoot(
            RootHorizonGridScanner.RootCandidate cand,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remaining,
            int remPhysical,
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
        if (remaining > 0
                && canDirectCoarseHandoff(
                        cand.canonicalKey(),
                        rootLod,
                        cand.cov(),
                        camera,
                        radii,
                        cache,
                        dataSource,
                        retireSet)) {
            UploadTicket rootTicket =
                    CutSetMaskSolver.buildNativeTicket(
                            cand.canonicalKey(),
                            rootTier,
                            rootLod,
                            rootShift,
                            false,
                            frameIndex,
                            dataSource);
            commitDirectCoarseRootHandoff(
                    cand,
                    rootTicket,
                    cache,
                    uploads,
                    plannedUploads,
                    plannedHandoffRetires,
                    uploadedKeySet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    retireSet);
            return 1;
        }
        if (remPhysical <= 0) {
            rootPending[0] = true;
            return 0;
        }
        List<UploadTicket> subUploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> subPlanned = new ArrayList<>();
        List<Long> subHides = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> subReparents = new ArrayList<>();
        PrimitiveLongList subHiddenL0FallbackRetires = new PrimitiveLongList();
        List<CutSetMaskSolver.PlannedHandoffRetire> subHandoffRetires = new ArrayList<>();
        int[] localDerived = {0};
        boolean[] missingIntermediateSuper = {false};
        boolean[] skippedUnrolledChild = {false};

        UploadTicket rootTicket =
                CutSetMaskSolver.buildNativeTicket(
                        cand.canonicalKey(),
                        rootTier,
                        rootLod,
                        rootShift,
                        false,
                        frameIndex,
                        dataSource);
        subUploads.add(rootTicket);
        subPlanned.add(
                new CutSetMaskSolver.PlannedUpload(
                        rootTicket,
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false,
                        cand.cov() == CutSetMaskSolver.L0Coverage.PARTIAL));
        subHides.add(cand.tieredKey());

        boolean reparentOk =
                collectRecursiveSplitForBootstrap(
                        cand.tieredKey(),
                        cand.canonicalKey(),
                        rootShift,
                        rootLod,
                        frameIndex,
                        camera,
                        radii,
                        cache,
                        mask,
                        dataSource,
                        remPhysical,
                        false,
                        true,
                        subUploads,
                        subPlanned,
                        subHides,
                        subReparents,
                        subHiddenL0FallbackRetires,
                        subHandoffRetires,
                        uploadedKeySet,
                        retireSet,
                        localDerived,
                        missingIntermediateSuper,
                        null,
                        skippedUnrolledChild);
        boolean hasCommittedChildWork = subUploads.size() > 1 || !subReparents.isEmpty();
        if (reparentOk
                && subUploads.size() <= remPhysical
                && (!skippedUnrolledChild[0] || hasCommittedChildWork)) {
            commitRecursiveBootstrapSubtree(
                    cand.cov() == CutSetMaskSolver.L0Coverage.PARTIAL,
                    skippedUnrolledChild[0],
                    subUploads,
                    subPlanned,
                    subHides,
                    subReparents,
                    subHiddenL0FallbackRetires,
                    subHandoffRetires,
                    uploads,
                    plannedUploads,
                    plannedReparents,
                    plannedHandoffRetires,
                    uploadedKeySet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    retireSet);
            stats[1] += localDerived[0];
            return subUploads.size();
        }
        if (missingIntermediateSuper[0]
                && cand.cov() == CutSetMaskSolver.L0Coverage.NONE
                && remaining > 0
                && superNodeCoversFallbackRootsInSubBounds(
                        cand.canonicalKey(), cand.canonicalKey(), cache, dataSource, retireSet)) {
            commitDirectCoarseRootHandoff(
                    cand,
                    rootTicket,
                    cache,
                    uploads,
                    plannedUploads,
                    plannedHandoffRetires,
                    uploadedKeySet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    retireSet);
            return 1;
        }
        rootPending[0] = true;
        return 0;
    }

    private static void commitDirectCoarseRootHandoff(
            RootHorizonGridScanner.RootCandidate cand,
            UploadTicket rootTicket,
            PyramidResidencyCache cache,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        PrimitiveLongList handoffRetires = new PrimitiveLongList();
        CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                cand.canonicalKey(), cache, retireSet, handoffRetires);
        stageConditionalHandoffRetires(
                handoffRetires,
                cand.tieredKey(),
                plannedHandoffRetires,
                retireSet,
                hideSet,
                unhideSet,
                plannedHides);
        uploads.add(rootTicket);
        uploadedKeySet.add(cand.tieredKey());
        plannedUploads.add(
                new CutSetMaskSolver.PlannedUpload(
                        rootTicket,
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false));
    }

    private static void commitRecursiveBootstrapSubtree(
            boolean hadL0,
            boolean skippedUnrolledChild,
            List<UploadTicket> subUploads,
            List<CutSetMaskSolver.PlannedUpload> subPlanned,
            List<Long> subHides,
            List<CutSetMaskSolver.PlannedReparent> subReparents,
            PrimitiveLongList subHiddenL0FallbackRetires,
            List<CutSetMaskSolver.PlannedHandoffRetire> subHandoffRetires,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        for (int ri = 0, rn = subHiddenL0FallbackRetires.size(); ri < rn; ri++) {
            long fk = subHiddenL0FallbackRetires.get(ri);
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        for (CutSetMaskSolver.PlannedHandoffRetire phr : subHandoffRetires) {
            plannedHandoffRetires.add(phr);
            long fk = phr.fallbackTieredKey();
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        if (!subHiddenL0FallbackRetires.isEmpty() || !subHandoffRetires.isEmpty()) {
            plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
        }
        uploads.addAll(subUploads);
        for (UploadTicket ut : subUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(subPlanned);
        plannedReparents.addAll(subReparents);
        boolean trackPartialBackfill = hadL0 || skippedUnrolledChild;
        for (long hk : subHides) {
            hideSet.add(hk);
            plannedHides.add(
                    new CutSetMaskSolver.PlannedHide(
                            hk, false, true, false, hadL0, trackPartialBackfill));
        }
    }

    static void stageConditionalHandoffRetires(
            PrimitiveLongList fallbackKeys,
            long replacementUploadKey,
            List<CutSetMaskSolver.PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides) {
        if (fallbackKeys.isEmpty()) {
            return;
        }
        for (int i = 0, n = fallbackKeys.size(); i < n; i++) {
            long fk = fallbackKeys.get(i);
            plannedHandoffRetires.add(
                    new CutSetMaskSolver.PlannedHandoffRetire(fk, replacementUploadKey));
            retireSet.add(fk);
            if (hideSet != null) {
                hideSet.remove(fk);
            }
            if (unhideSet != null) {
                unhideSet.remove(fk);
            }
        }
        if (plannedHides != null) {
            plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
        }
    }

    /**
     * Atomically admits a {@code PARTIAL}-L0 straddling root and its recursive bootstrap subtree.
     * Returns the number of uploaded nodes committed, or {@code 0} when deferred.
     */
    static int admitStraddlingPartialRoot(
            RootHorizonGridScanner.RootCandidate cand,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int straddleCap,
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
        if (straddleCap <= 1) {
            rootPending[0] = true;
            return 0;
        }
        List<UploadTicket> subUploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> subPlanned = new ArrayList<>();
        List<Long> subHides = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> subReparents = new ArrayList<>();
        PrimitiveLongList subHiddenRetires = new PrimitiveLongList();
        List<CutSetMaskSolver.PlannedHandoffRetire> subHandoffRetires = new ArrayList<>();
        int[] localDerived = {0};
        UploadTicket rootTicket =
                CutSetMaskSolver.buildNativeTicket(
                        cand.canonicalKey(),
                        rootTier,
                        rootLod,
                        rootShift,
                        false,
                        frameIndex,
                        dataSource);
        subUploads.add(rootTicket);
        subPlanned.add(
                new CutSetMaskSolver.PlannedUpload(
                        rootTicket,
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false,
                        true));
        subHides.add(cand.tieredKey());

        boolean ok =
                collectRecursiveSplitForBootstrap(
                        cand.tieredKey(),
                        cand.canonicalKey(),
                        rootShift,
                        rootLod,
                        frameIndex,
                        camera,
                        radii,
                        cache,
                        mask,
                        dataSource,
                        straddleCap,
                        false,
                        true,
                        subUploads,
                        subPlanned,
                        subHides,
                        subReparents,
                        subHiddenRetires,
                        subHandoffRetires,
                        uploadedKeySet,
                        retireSet,
                        localDerived,
                        null,
                        null,
                        null);
        if (!ok || subUploads.size() > straddleCap) {
            rootPending[0] = true;
            return 0;
        }
        for (int ri = 0, rn = subHiddenRetires.size(); ri < rn; ri++) {
            long fk = subHiddenRetires.get(ri);
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        for (CutSetMaskSolver.PlannedHandoffRetire phr : subHandoffRetires) {
            plannedHandoffRetires.add(phr);
            long fk = phr.fallbackTieredKey();
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        uploads.addAll(subUploads);
        for (UploadTicket ut : subUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(subPlanned);
        plannedReparents.addAll(subReparents);
        for (long hk : subHides) {
            hideSet.add(hk);
            plannedHides.add(new CutSetMaskSolver.PlannedHide(hk, false, true, false, true, true));
        }
        stats[1] += localDerived[0];
        return subUploads.size();
    }

    /**
     * Reorders root candidates so pure-skeleton horizontal columns (every {@code ny} slice has
     * {@code cov == NONE && !handoffFallbackL1}, costing 1 slot each) admit ahead of heavy {@code
     * PARTIAL} straddler/fallback columns while strictly preserving per-column top-down
     * multi-{@code ny} lockstep order.
     */
    static List<RootHorizonGridScanner.RootCandidate> orderSkeletonColumnsFirst(
            List<RootHorizonGridScanner.RootCandidate> candidates, int rootShift) {
        if (candidates.size() <= 1) {
            return candidates;
        }
        PrimitiveLongHashSet nonSkeletonCols = null;
        for (int i = 0, n = candidates.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate c = candidates.get(i);
            if (c.handoffFallbackL1() || c.cov() != CutSetMaskSolver.L0Coverage.NONE) {
                if (nonSkeletonCols == null) {
                    nonSkeletonCols = new PrimitiveLongHashSet(8);
                }
                nonSkeletonCols.add(
                        PackedNodeKey.columnKey(
                                rootShift,
                                PackedNodeKey.nx(c.canonicalKey()),
                                PackedNodeKey.nz(c.canonicalKey())));
            }
        }
        if (nonSkeletonCols == null) {
            return candidates;
        }
        List<RootHorizonGridScanner.RootCandidate> ordered = new ArrayList<>(candidates.size());
        List<RootHorizonGridScanner.RootCandidate> complex = new ArrayList<>(candidates.size());
        for (int i = 0, n = candidates.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate c = candidates.get(i);
            long colKey =
                    PackedNodeKey.columnKey(
                            rootShift,
                            PackedNodeKey.nx(c.canonicalKey()),
                            PackedNodeKey.nz(c.canonicalKey()));
            if (nonSkeletonCols.contains(colKey)) {
                complex.add(c);
            } else {
                ordered.add(c);
            }
        }
        ordered.addAll(complex);
        return ordered;
    }

    static boolean collectRecursiveSplitForBootstrap(
            long parentTieredKey,
            long parentCanonicalKey,
            int parentShift,
            int parentLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budgetLimit,
            boolean allowQuarantinedChildren,
            boolean allowFallbackReparent,
            List<UploadTicket> subUploads,
            List<CutSetMaskSolver.PlannedUpload> subPlanned,
            List<Long> subHides,
            List<CutSetMaskSolver.PlannedReparent> subReparents,
            PrimitiveLongList subHiddenL0FallbackRetires,
            List<CutSetMaskSolver.PlannedHandoffRetire> subHandoffRetires,
            PrimitiveLongHashSet globalUploadedKeys,
            PrimitiveLongHashSet retireSet,
            int[] localDerived,
            boolean[] outMissingIntermediateSuper,
            boolean[] outSkippedAnyL0,
            boolean[] outSkippedUnrolledChild) {
        int childShift = parentShift == 2 ? 0 : (parentShift - 1);
        int childLod = childShift == 0 ? 1 : childShift;
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int x0 = PackedNodeKey.originSectionX(parentCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(parentCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(parentCanonicalKey);
        int ext = PackedNodeKey.extentSections(parentCanonicalKey);
        int step = 1 << childShift;

        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sy = y0 + ext - step; sy >= y0; sy -= step) {
                for (int sz = z0; sz < z0 + ext; sz += step) {
                    long childCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    boolean hasFallback =
                            allowFallbackReparent
                                    && CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                                            childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    CutSetMaskSolver.L0Coverage cov =
                            CutSetMaskSolver.classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
                        if (outSkippedAnyL0 != null) {
                            outSkippedAnyL0[0] = true;
                        }
                        if (hasFallback && subHiddenL0FallbackRetires != null) {
                            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                                    childCanonical, cache, retireSet, subHiddenL0FallbackRetires);
                        }
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (childShift == 0
                            && allowFallbackReparent
                            && cache.isResident(childTiered)
                            && !retireSet.contains(childTiered)) {
                        PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                        if (existingL1 != null
                                && existingL1.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                            subReparents.add(
                                    new CutSetMaskSolver.PlannedReparent(
                                            childTiered, parentTieredKey));
                            continue;
                        }
                        return false;
                    }
                    if ((!allowQuarantinedChildren && cache.isInQuarantine(childTiered))
                            || retireSet.contains(childTiered)
                            || globalUploadedKeys.contains(childTiered)) {
                        return false;
                    }
                    if (subUploads.size() >= budgetLimit) {
                        return false;
                    }
                    if (childShift > 0
                            && hasFallback
                            && cov == CutSetMaskSolver.L0Coverage.NONE
                            && subHandoffRetires != null
                            && canDirectCoarseHandoff(
                                    childCanonical,
                                    childLod,
                                    cov,
                                    camera,
                                    radii,
                                    cache,
                                    dataSource,
                                    retireSet)) {
                        UploadTicket directTicket =
                                CutSetMaskSolver.buildNativeTicket(
                                        childCanonical,
                                        childTier,
                                        childLod,
                                        childShift,
                                        false,
                                        frameIndex,
                                        dataSource);
                        subUploads.add(directTicket);
                        subPlanned.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        directTicket,
                                        parentTieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        false,
                                        false,
                                        false));
                        PrimitiveLongList fbs = new PrimitiveLongList();
                        CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                                childCanonical, cache, retireSet, fbs);
                        for (int i = 0, n = fbs.size(); i < n; i++) {
                            subHandoffRetires.add(
                                    new CutSetMaskSolver.PlannedHandoffRetire(
                                            fbs.get(i), childTiered));
                        }
                        continue;
                    }
                    if ((cov == CutSetMaskSolver.L0Coverage.PARTIAL || hasFallback)
                            && childShift > 0) {
                        UploadTicket midTicket;
                        if (dataSource.hasNodeData(childCanonical, childTier)) {
                            midTicket =
                                    CutSetMaskSolver.buildNativeTicket(
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            false,
                                            frameIndex,
                                            dataSource);
                        } else if (cov == CutSetMaskSolver.L0Coverage.PARTIAL) {
                            CutSetMaskSolver.ChildTicketOutcome derivedMid =
                                    CutSetTreeQueries.buildChildTicketOrDerived(
                                            parentCanonicalKey,
                                            parentLod,
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            frameIndex,
                                            mask,
                                            dataSource,
                                            localDerived);
                            if (derivedMid.unavailable()) {
                                return false;
                            }
                            if (derivedMid.emptyAirSkip()) {
                                continue;
                            }
                            midTicket = derivedMid.ticket();
                        } else if (dataSource.isDataLoadPending(childCanonical, childTier)) {
                            return false;
                        } else if (!superNodeCoversFallbackRootsInSubBounds(
                                parentCanonicalKey, childCanonical, cache, dataSource, retireSet)) {
                            // Partial flush: this child quadrant was not rolled up into parent yet;
                            // leave its live fallback L1_2M roots untouched while rolled siblings
                            // commit.
                            if (outSkippedUnrolledChild != null) {
                                outSkippedUnrolledChild[0] = true;
                            }
                            continue;
                        } else {
                            if (outMissingIntermediateSuper != null) {
                                outMissingIntermediateSuper[0] = true;
                            }
                            return false;
                        }
                        subUploads.add(midTicket);
                        subPlanned.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        midTicket,
                                        parentTieredKey,
                                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                        false,
                                        false,
                                        cov == CutSetMaskSolver.L0Coverage.PARTIAL));
                        subHides.add(childTiered);
                        if (!collectRecursiveSplitForBootstrap(
                                childTiered,
                                childCanonical,
                                childShift,
                                midTicket.lodLevel(),
                                frameIndex,
                                camera,
                                radii,
                                cache,
                                mask,
                                dataSource,
                                budgetLimit,
                                allowQuarantinedChildren,
                                allowFallbackReparent,
                                subUploads,
                                subPlanned,
                                subHides,
                                subReparents,
                                subHiddenL0FallbackRetires,
                                subHandoffRetires,
                                globalUploadedKeys,
                                retireSet,
                                localDerived,
                                outMissingIntermediateSuper,
                                outSkippedAnyL0,
                                outSkippedUnrolledChild)) {
                            return false;
                        }
                    } else {
                        CutSetMaskSolver.ChildTicketOutcome outcome =
                                CutSetTreeQueries.buildChildTicketOrDerived(
                                        parentCanonicalKey,
                                        parentLod,
                                        childCanonical,
                                        childTier,
                                        childLod,
                                        childShift,
                                        frameIndex,
                                        mask,
                                        dataSource,
                                        localDerived);
                        if (outcome.unavailable()) {
                            return false;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        subUploads.add(ticket);
                        subPlanned.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        ticket,
                                        parentTieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        false,
                                        false,
                                        cov == CutSetMaskSolver.L0Coverage.PARTIAL));
                    }
                }
            }
        }
        return true;
    }
}
