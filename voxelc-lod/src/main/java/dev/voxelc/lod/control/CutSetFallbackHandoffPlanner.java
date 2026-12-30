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
     * Returns {@code true} iff an out-of-{@code R1 + 24 m} standalone fallback {@code L1_2M}
     * section sits inside a clean, confirmed-empty rolled-up {@code L2} slice whose horizontal
     * column already has a super-pyramid (preventing premature eviction in pure-{@code L1} worlds).
     */
    static boolean isConfirmedEmptyRolledUpSuperSlice(
            long canonicalSecKey,
            LodDesiredField.CameraFieldInput camera,
            int rootShift,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        if (rootShift < 2 || camera == null || dataSource == null) {
            return false;
        }
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        long l2Canon = PackedNodeKey.fromSection(2, sx, sy, sz);
        if (dataSource.isSuperNodePageDirty(l2Canon)
                || dataSource.hasNonEmptyTerrainInBounds(l2Canon)
                || dataSource.isDataLoadPending(l2Canon, ResidencyTier.SUPER)) {
            return false;
        }
        int l2Nx = sx >> 2;
        int l2Nz = sz >> 2;
        int ownL2Ny = sy >> 2;
        int minL2Ny = camera.minSecY() >> 2;
        int maxL2Ny = camera.maxSecY() >> 2;
        for (int ny = minL2Ny; ny <= maxL2Ny; ny++) {
            if (ny == ownL2Ny) {
                continue;
            }
            long sibL2Canon = PackedNodeKey.pack(2, l2Nx, l2Nz, ny);
            long sibL2Tiered = PackedNodeKey.withTier(sibL2Canon, ResidencyTier.SUPER);
            if (((retireSet == null || !CutSetMaskSolver.containsKey(retireSet, sibL2Tiered))
                            && cache.entry(sibL2Tiered) != null)
                    || dataSource.hasNonEmptyTerrainInBounds(sibL2Canon)) {
                return true;
            }
        }
        return false;
    }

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
        if (!CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                subBoundsCanonicalKey, cache, retireSet)) {
            return true;
        }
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
     * Collects horizontal {@code (subShift, nx, nz)} column keys ({@code subShift in [2..rootShift
     * - 1]}) that must split uniformly across every vertical {@code ny} slice in {@code colCands}
     * so no horizontal chunk column ever mixes {@code ACTIVE} macro LOD levels on the same frame.
     */
    static PrimitiveLongHashSet collectForcedSplitColumns(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            int rootShift,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet) {
        if (rootShift <= 2) {
            return null;
        }
        PrimitiveLongHashSet forced = null;
        for (int pass = 0; pass < rootShift - 2; pass++) {
            for (int i = 0, n = colCands.size(); i < n; i++) {
                RootHorizonGridScanner.RootCandidate c = colCands.get(i);
                if (c.cov() == CutSetMaskSolver.L0Coverage.PARTIAL || c.handoffFallbackL1()) {
                    forced =
                            markForcedSubColumns(
                                    c.canonicalKey(),
                                    rootShift,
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

    static PrimitiveLongHashSet collectForcedSplitColumnsForEntries(
            List<PyramidResidencyCache.NodeEntry> entries,
            int parentShift,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet) {
        if (parentShift <= 2 || entries.isEmpty()) {
            return null;
        }
        PrimitiveLongHashSet forced = null;
        for (int pass = 0; pass < parentShift - 2; pass++) {
            for (int i = 0, n = entries.size(); i < n; i++) {
                forced =
                        markForcedSubColumns(
                                entries.get(i).canonicalKey,
                                parentShift,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                cache,
                                retireSet,
                                forced);
            }
        }
        return forced;
    }

    static PrimitiveLongHashSet collectForcedSplitColumnsForRefine(
            List<CutSetMaskSolver.RefineCandidate> members,
            int parentShift,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet) {
        if (parentShift <= 2 || members.isEmpty()) {
            return null;
        }
        PrimitiveLongHashSet forced = null;
        for (int pass = 0; pass < parentShift - 2; pass++) {
            for (int i = 0, n = members.size(); i < n; i++) {
                forced =
                        markForcedSubColumns(
                                members.get(i).node().canonicalKey,
                                parentShift,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                cache,
                                retireSet,
                                forced);
            }
        }
        return forced;
    }

    static PrimitiveLongHashSet markForcedSubColumns(
            long parentCanonicalKey,
            int parentShift,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet forced) {
        int childShift = parentShift == 2 ? 0 : (parentShift - 1);
        if (childShift <= 0) {
            return forced;
        }
        int childLod = childShift;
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
                    long childColKey =
                            PackedNodeKey.columnKey(
                                    childShift,
                                    PackedNodeKey.nx(childCanonical),
                                    PackedNodeKey.nz(childCanonical));
                    boolean alreadyForced = forced != null && forced.contains(childColKey);
                    boolean mustSplit =
                            alreadyForced
                                    || cov == CutSetMaskSolver.L0Coverage.PARTIAL
                                    || (hasFallback
                                            && !canDirectCoarseHandoff(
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
                            forced = new PrimitiveLongHashSet(8);
                        }
                        forced.add(childColKey);
                        if (childShift > 2) {
                            forced =
                                    markForcedSubColumns(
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
            }
        }
        return forced;
    }

    /**
     * Stages and atomically commits an entire non-pure-skeleton root column (all vertical {@code
     * ny} slices split uniformly below {@code rootLod}) in column-local scratch. Never mutates
     * shared lists/sets on partial failure and strictly enforces {@code totalUploads <=
     * remPhysical}.
     *
     * @return total uploaded slots committed, or {@code 0} when rolled back
     */
    static int admitColumnAtomicBootstrapSplit(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remPhysical,
            int warmFrameRoom,
            StagedAtomicColumnUploader stagedUploader,
            boolean[] outAnyMissingIntermediateSuper,
            boolean[] outStagedBatch,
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
        int colSize = colCands.size();
        if (rootShift <= 0 || remPhysical < colSize) {
            return 0;
        }
        PrimitiveLongHashSet forcedSplitCols =
                collectForcedSplitColumns(
                        colCands, rootShift, camera, radii, mask, dataSource, cache, retireSet);
        List<UploadTicket> colUploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> colPlanned = new ArrayList<>();
        List<CutSetMaskSolver.PlannedHide> colPlannedHides = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> colReparents = new ArrayList<>();
        PrimitiveLongList colHiddenRetires = new PrimitiveLongList();
        List<CutSetMaskSolver.PlannedHandoffRetire> colHandoffRetires = new ArrayList<>();
        int[] colDerived = {0};
        int slicePhysRem = remPhysical;

        for (int i = 0; i < colSize; i++) {
            if (slicePhysRem <= 0) {
                return 0;
            }
            RootHorizonGridScanner.RootCandidate cand = colCands.get(i);
            boolean hadL0 = cand.cov() == CutSetMaskSolver.L0Coverage.PARTIAL;
            boolean[] missingIntermediateSuper = {false};
            boolean[] skippedUnrolledChild = {false};
            List<UploadTicket> sliceUploads = new ArrayList<>();
            List<CutSetMaskSolver.PlannedUpload> slicePlanned = new ArrayList<>();
            List<Long> sliceHides = new ArrayList<>();
            List<CutSetMaskSolver.PlannedReparent> sliceReparents = new ArrayList<>();
            PrimitiveLongList sliceHiddenRetires = new PrimitiveLongList();
            List<CutSetMaskSolver.PlannedHandoffRetire> sliceHandoffRetires = new ArrayList<>();
            int[] sliceDerived = {0};

            UploadTicket rootTicket =
                    CutSetMaskSolver.buildNativeTicket(
                            cand.canonicalKey(),
                            rootTier,
                            rootLod,
                            rootShift,
                            false,
                            frameIndex,
                            dataSource);
            sliceUploads.add(rootTicket);
            slicePlanned.add(
                    new CutSetMaskSolver.PlannedUpload(
                            rootTicket,
                            PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                            false,
                            false,
                            hadL0));
            sliceHides.add(cand.tieredKey());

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
                            slicePhysRem,
                            false,
                            true,
                            sliceUploads,
                            slicePlanned,
                            sliceHides,
                            sliceReparents,
                            sliceHiddenRetires,
                            sliceHandoffRetires,
                            uploadedKeySet,
                            retireSet,
                            sliceDerived,
                            cand.handoffFallbackL1() ? missingIntermediateSuper : null,
                            null,
                            cand.handoffFallbackL1() ? skippedUnrolledChild : null,
                            forcedSplitCols);
            boolean hasCommittedChildWork = sliceUploads.size() > 1 || !sliceReparents.isEmpty();
            if (!ok
                    || sliceUploads.size() > slicePhysRem
                    || (!hasCommittedChildWork && (skippedUnrolledChild[0] || !hadL0))) {
                if (missingIntermediateSuper[0] && outAnyMissingIntermediateSuper != null) {
                    outAnyMissingIntermediateSuper[0] = true;
                }
                return 0;
            }
            colUploads.addAll(sliceUploads);
            colPlanned.addAll(slicePlanned);
            colReparents.addAll(sliceReparents);
            for (int ri = 0, rn = sliceHiddenRetires.size(); ri < rn; ri++) {
                colHiddenRetires.add(sliceHiddenRetires.get(ri));
            }
            colHandoffRetires.addAll(sliceHandoffRetires);
            boolean trackPartialBackfill = hadL0 || skippedUnrolledChild[0];
            for (long hk : sliceHides) {
                colPlannedHides.add(
                        new CutSetMaskSolver.PlannedHide(
                                hk, false, true, false, hadL0, trackPartialBackfill));
            }
            colDerived[0] += sliceDerived[0];
            slicePhysRem -= sliceUploads.size();
        }

        ColumnLodAtomicityGuard.LocalExclusions localExcl =
                new ColumnLodAtomicityGuard.LocalExclusions(
                        null, colPlannedHides, null, colHiddenRetires, colHandoffRetires);
        if (ColumnLodAtomicityGuard.hasExternalColumnLodConflict(
                colPlanned,
                colReparents,
                plannedUploads,
                stagedCommitUploads,
                localExcl,
                cache,
                hideSet,
                unhideSet,
                retireSet)) {
            return 0;
        }
        long rootColKey =
                PackedNodeKey.columnKey(
                        rootShift,
                        PackedNodeKey.nx(colCands.get(0).canonicalKey()),
                        PackedNodeKey.nz(colCands.get(0).canonicalKey()));
        int beforeUploads = uploads.size();
        if (stagedUploader != null
                && (colPlanned.size() > warmFrameRoom
                        || stagedUploader.isActiveRootStage(rootColKey))) {
            StagedAtomicColumnUploader.StageDecision dec =
                    stagedUploader.planOrStageColumn(
                            true,
                            rootColKey,
                            frameIndex,
                            warmFrameRoom,
                            colPlanned,
                            colReparents,
                            localExcl,
                            uploads,
                            plannedUploads,
                            stagedCommitUploads,
                            uploadedKeySet,
                            hideSet,
                            unhideSet,
                            retireSet,
                            cache);
            if (dec == StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED) {
                if (outStagedBatch != null) {
                    outStagedBatch[0] = true;
                }
                return uploads.size() - beforeUploads;
            }
            if (dec == StagedAtomicColumnUploader.StageDecision.SKIP_BUSY) {
                return 0;
            }
        } else {
            uploads.addAll(colUploads);
            for (UploadTicket ut : colUploads) {
                uploadedKeySet.add(ut.tieredNodeKey());
            }
            plannedUploads.addAll(colPlanned);
        }

        applySplitRetires(
                colHiddenRetires,
                colHandoffRetires,
                plannedHandoffRetires,
                retireSet,
                hideSet,
                unhideSet,
                plannedHides);
        plannedReparents.addAll(colReparents);
        for (CutSetMaskSolver.PlannedHide ph : colPlannedHides) {
            hideSet.add(ph.tieredKey());
            plannedHides.add(ph);
        }
        stats[1] += colDerived[0];
        return Math.max(1, uploads.size() - beforeUploads);
    }

    static void commitDirectCoarseRootHandoff(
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

    static void applySplitRetires(
            PrimitiveLongList hiddenRetires,
            List<CutSetMaskSolver.PlannedHandoffRetire> handoffRetires,
            List<CutSetMaskSolver.PlannedHandoffRetire> outHandoffRetires,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides) {
        for (int ri = 0, rn = hiddenRetires.size(); ri < rn; ri++) {
            long fk = hiddenRetires.get(ri);
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        for (CutSetMaskSolver.PlannedHandoffRetire phr : handoffRetires) {
            outHandoffRetires.add(phr);
            long fk = phr.fallbackTieredKey();
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        if (plannedHides != null && (!hiddenRetires.isEmpty() || !handoffRetires.isEmpty())) {
            plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
        }
    }

    static void stageDirectCoarseChild(
            long childCanonical,
            long childTiered,
            ResidencyTier childTier,
            int childLod,
            int childShift,
            long parentTieredKey,
            long frameIndex,
            boolean urgentRdEdge,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet,
            List<UploadTicket> outUploads,
            List<CutSetMaskSolver.PlannedUpload> outPlanned,
            List<CutSetMaskSolver.PlannedHandoffRetire> outHandoffRetires) {
        UploadTicket directTicket =
                CutSetMaskSolver.buildNativeTicket(
                        childCanonical,
                        childTier,
                        childLod,
                        childShift,
                        false,
                        frameIndex,
                        dataSource);
        outUploads.add(directTicket);
        outPlanned.add(
                new CutSetMaskSolver.PlannedUpload(
                        directTicket,
                        parentTieredKey,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        urgentRdEdge));
        PrimitiveLongList fbs = new PrimitiveLongList();
        CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                childCanonical, cache, retireSet, fbs);
        for (int i = 0, n = fbs.size(); i < n; i++) {
            outHandoffRetires.add(
                    new CutSetMaskSolver.PlannedHandoffRetire(fbs.get(i), childTiered));
        }
    }

    /**
     * Coordinates vertical sibling-{@code ny} direct coarse fallback handoffs across {@code
     * camera.minSecY()..camera.maxSecY()} so all fallback {@code L1_2M} slices in a sub-column
     * retire atomically in one frame (or defer cleanly if any sibling {@code ny} is not ready).
     */
    static boolean stageSiblingNyDirectCoarseHandoffs(
            int parentShift,
            int sx,
            int sz,
            int parentY0,
            int parentExt,
            int childShift,
            ResidencyTier childTier,
            int childLod,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int colBudget,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            List<UploadTicket> colUploads,
            List<CutSetMaskSolver.PlannedUpload> colPlanned,
            List<CutSetMaskSolver.PlannedHandoffRetire> colHandoffRetires) {
        int step = 1 << childShift;
        int childNx = Math.floorDiv(sx, step);
        int childNz = Math.floorDiv(sz, step);
        int minNy = Math.floorDiv(camera.minSecY(), step);
        int maxNy = Math.floorDiv(camera.maxSecY(), step);
        for (int ny = maxNy; ny >= minNy; ny--) {
            int sibSy = ny * step;
            if (sibSy >= parentY0 && sibSy < parentY0 + parentExt) {
                continue;
            }
            long sibChildCanon = PackedNodeKey.pack(childShift, childNx, childNz, ny);
            long sibChildTiered = PackedNodeKey.withTier(sibChildCanon, childTier);
            if ((cache.isResident(sibChildTiered) && !retireSet.contains(sibChildTiered))
                    || uploadedKeySet.contains(sibChildTiered)) {
                continue;
            }
            if (!CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                    sibChildCanon, cache, retireSet)) {
                continue;
            }
            if (colUploads.size() >= colBudget || cache.isInQuarantine(sibChildTiered)) {
                return false;
            }
            long sibParentTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.fromSection(parentShift, sx, sibSy, sz),
                            ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry sibParent = cache.entry(sibParentTiered);
            if (sibParent == null
                    || sibParent.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || retireSet.contains(sibParentTiered)
                    || hideSet.contains(sibParentTiered)
                    || CutSetMaskSolver.containsKey(unhideSet, sibParentTiered)) {
                return false;
            }
            CutSetMaskSolver.L0Coverage sibCov =
                    CutSetMaskSolver.classifyL0Coverage(sibChildCanon, mask, dataSource);
            if (sibCov != CutSetMaskSolver.L0Coverage.NONE
                    || !canDirectCoarseHandoff(
                            sibChildCanon,
                            childLod,
                            sibCov,
                            camera,
                            radii,
                            cache,
                            dataSource,
                            retireSet)) {
                return false;
            }
            stageDirectCoarseChild(
                    sibChildCanon,
                    sibChildTiered,
                    childTier,
                    childLod,
                    childShift,
                    sibParentTiered,
                    frameIndex,
                    true,
                    cache,
                    dataSource,
                    retireSet,
                    colUploads,
                    colPlanned,
                    colHandoffRetires);
        }
        return true;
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
            boolean[] outSkippedUnrolledChild,
            PrimitiveLongHashSet forcedSplitCols) {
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
                    boolean forceSplit =
                            childShift > 0
                                    && forcedSplitCols != null
                                    && forcedSplitCols.contains(
                                            PackedNodeKey.columnKey(
                                                    childShift,
                                                    PackedNodeKey.nx(childCanonical),
                                                    PackedNodeKey.nz(childCanonical)));
                    if (childShift > 0
                            && !forceSplit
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
                        stageDirectCoarseChild(
                                childCanonical,
                                childTiered,
                                childTier,
                                childLod,
                                childShift,
                                parentTieredKey,
                                frameIndex,
                                false,
                                cache,
                                dataSource,
                                retireSet,
                                subUploads,
                                subPlanned,
                                subHandoffRetires);
                        continue;
                    }
                    if ((cov == CutSetMaskSolver.L0Coverage.PARTIAL || hasFallback || forceSplit)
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
                        } else if (cov == CutSetMaskSolver.L0Coverage.PARTIAL
                                || (forceSplit && !hasFallback)) {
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
                                outSkippedUnrolledChild,
                                forcedSplitCols)) {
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
