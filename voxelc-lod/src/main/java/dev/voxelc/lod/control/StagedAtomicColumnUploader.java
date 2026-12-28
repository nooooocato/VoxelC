package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Stateful multi-frame hidden-staging coordinator for warm-cruise column-atomic uploads.
 *
 * <p>When a single horizontal column's atomic transition (e.g. a 3-{@code ny} {@code L2 -> L1}
 * refinement or straddling root bootstrap split emitting {@code 128..194} tickets) exceeds the warm
 * per-frame upload cap ({@code <= 32} calm cruise, {@code <= 48} sprint), this uploader pre-uploads
 * chunks of tickets into {@code VmaRegionArena} as {@code HIDDEN} ({@code 0} rendered pixels,
 * {@code 0} spatial overlap, {@code 0} mixed LODs, untouched {@link PyramidResidencyCache}) across
 * frames and flips the whole column atomically in one {@link CutSetDelta} once the final batch fits
 * within the cap.
 */
final class StagedAtomicColumnUploader {

    /** Per-frame upload cap for calm interleaved cruise staging (strictly {@code <= 48}). */
    static final int WARM_INTERLEAVE_STAGE_UPLOAD_CAP = 16;

    /** Per-frame upload cap for calm FULL warm cruise staging (strictly {@code <= 48}). */
    static final int WARM_CRUISE_STAGE_UPLOAD_CAP = 20;

    /**
     * Per-frame upload cap for sprint flight staging (matches {@code
     * WARM_SPRINT_PHASE6_UPLOAD_CAP}).
     */
    static final int WARM_SPRINT_STAGE_UPLOAD_CAP = 48;

    /** Max untouched matching-phase frames before an abandoned stage retires pre-uploaded slots. */
    private static final long MAX_STALE_STAGE_FRAMES = 24L;

    enum StageDecision {
        /**
         * Final batch fits this frame: commit parent hides, reparents, and staged unhide flip now.
         */
        COMMIT_NOW,
        /**
         * Emitted a bounded hidden pre-upload batch; keep parent untouched and retry next frame.
         */
        STAGED_BATCH_EMITTED,
        /**
         * Another column owns the active stage or no frame room remains; skip this column for now.
         */
        SKIP_BUSY
    }

    private boolean active;
    private boolean rootBootstrap;
    private long activeColumnGroupKey;
    private long activeSampleCanonicalKey;
    private long lastTouchedFrame;
    private boolean touchedThisFrame;
    private boolean abortRequested;
    private final PrimitiveLongHashSet stagedResidentKeys = new PrimitiveLongHashSet(64);
    private final PrimitiveLongHashSet stagedEmptyKeys = new PrimitiveLongHashSet(16);
    private final PrimitiveLongHashSet currentPlanKeysScratch = new PrimitiveLongHashSet(64);

    void reset() {
        active = false;
        rootBootstrap = false;
        activeColumnGroupKey = 0L;
        activeSampleCanonicalKey = 0L;
        lastTouchedFrame = 0L;
        touchedThisFrame = false;
        abortRequested = false;
        stagedResidentKeys.clearAndTrim(256);
        stagedEmptyKeys.clearAndTrim(64);
    }

    void requestAbort() {
        if (active || !stagedResidentKeys.isEmpty()) {
            abortRequested = true;
        }
    }

    boolean hasActiveStage() {
        return active;
    }

    boolean isActiveRootStage(long columnGroupKey) {
        return active && rootBootstrap && activeColumnGroupKey == columnGroupKey;
    }

    boolean isActiveRefineStage(long columnGroupKey) {
        return active && !rootBootstrap && activeColumnGroupKey == columnGroupKey;
    }

    boolean isRootStageActive() {
        return active && rootBootstrap;
    }

    boolean isRefineStageActive() {
        return active && !rootBootstrap;
    }

    boolean isKeyStaged(long tieredKey) {
        return active
                && (stagedResidentKeys.contains(tieredKey) || stagedEmptyKeys.contains(tieredKey));
    }

    boolean hasStagedResidents() {
        return active && !stagedResidentKeys.isEmpty();
    }

    boolean canFastStageRefineColumn(long columnGroupKey, int warmStageCap) {
        return warmStageCap < Integer.MAX_VALUE
                && (!active || (!rootBootstrap && activeColumnGroupKey == columnGroupKey));
    }

    boolean tryFastStageL2RefineBatch(
            CutSetMaskSolver.RefineColumnGroup group,
            long frameIndex,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            DualWatermarkPressureController.ControlDirective directive,
            int warmStageCap,
            int warmFrameRoom,
            int[] counters,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork,
            boolean[] asyncLoadPending) {
        long sampleCanon = group.members().get(0).node().canonicalKey;
        long colGroupKey = CutSetMaskSolver.horizontalColumnGroupKey(sampleCanon, false);
        if (!canFastStageRefineColumn(colGroupKey, warmStageCap)) {
            return false;
        }
        boolean resuming = isActiveRefineStage(colGroupKey);
        List<CutSetMaskSolver.PlannedUpload> unstaged =
                new ArrayList<>(Math.min(warmFrameRoom + 1, 32));
        int[] localDerived = {0};
        for (CutSetMaskSolver.RefineCandidate cand : group.members()) {
            PyramidResidencyCache.NodeEntry parent = cand.node();
            boolean zoomDriven =
                    cand.desired().zoomBoosted()
                            && cand.desired().nearestDistMeters()
                                    > CutSetMaskSolver.ringRadiusForLod(parent.lodLevel - 1, radii);
            if (zoomDriven && !directive.allowZoomBoost()) {
                return true;
            }
            int x0 = PackedNodeKey.originSectionX(parent.canonicalKey);
            int y0 = PackedNodeKey.originSectionY(parent.canonicalKey);
            int z0 = PackedNodeKey.originSectionZ(parent.canonicalKey);
            int ext = PackedNodeKey.extentSections(parent.canonicalKey);
            for (int sx = x0; sx < x0 + ext; sx++) {
                for (int sy = y0; sy < y0 + ext; sy++) {
                    for (int sz = z0; sz < z0 + ext; sz++) {
                        long childCanon = PackedNodeKey.fromSection(0, sx, sy, sz);
                        long childTiered = PackedNodeKey.withTier(childCanon, ResidencyTier.L1_2M);
                        if (resuming && isKeyStaged(childTiered)) {
                            continue;
                        }
                        if (!CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                                        childCanon, cache, retireSet)
                                && !dataSource.hasNonEmptyTerrainInBounds(childCanon)) {
                            continue;
                        }
                        if (CutSetMaskSolver.classifyL0Coverage(childCanon, mask, dataSource)
                                == CutSetMaskSolver.L0Coverage.ALL_L0) {
                            continue;
                        }
                        if (cache.isResident(childTiered)
                                && !CutSetMaskSolver.containsKey(retireSet, childTiered)) {
                            PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                            if (existingL1 != null
                                    && existingL1.parentTieredKey
                                            == PyramidResidencyCache.NO_PARENT) {
                                continue;
                            }
                            return true;
                        }
                        if (cache.isInQuarantine(childTiered)) {
                            pendingWork[0] = true;
                            return true;
                        }
                        if (uploadedKeySet.contains(childTiered)
                                && !CutSetMaskSolver.containsKey(retireSet, childTiered)) {
                            return true;
                        }
                        CutSetMaskSolver.ChildTicketOutcome outcome =
                                CutSetTreeQueries.buildChildTicketOrDerived(
                                        parent.canonicalKey,
                                        parent.lodLevel,
                                        childCanon,
                                        ResidencyTier.L1_2M,
                                        1,
                                        0,
                                        frameIndex,
                                        mask,
                                        dataSource,
                                        localDerived);
                        if (outcome.unavailable()) {
                            pendingWork[0] = true;
                            asyncLoadPending[0] = true;
                            return true;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        unstaged.add(
                                new CutSetMaskSolver.PlannedUpload(
                                        outcome.ticket(),
                                        parent.tieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        zoomDriven,
                                        false,
                                        false));
                        if (unstaged.size() > warmFrameRoom) {
                            commitFastBatchCounters(
                                    colGroupKey,
                                    sampleCanon,
                                    frameIndex,
                                    warmFrameRoom,
                                    unstaged,
                                    uploads,
                                    plannedUploads,
                                    uploadedKeySet,
                                    hideSet,
                                    localDerived[0],
                                    stats,
                                    counters,
                                    pendingWork);
                            return true;
                        }
                    }
                }
            }
        }
        if (resuming && !unstaged.isEmpty() && hasStagedResidents()) {
            commitFastBatchCounters(
                    colGroupKey,
                    sampleCanon,
                    frameIndex,
                    warmFrameRoom,
                    unstaged,
                    uploads,
                    plannedUploads,
                    uploadedKeySet,
                    hideSet,
                    localDerived[0],
                    stats,
                    counters,
                    pendingWork);
            return true;
        }
        return false;
    }

    private void commitFastBatchCounters(
            long colGroupKey,
            long sampleCanon,
            long frameIndex,
            int warmFrameRoom,
            List<CutSetMaskSolver.PlannedUpload> unstaged,
            List<UploadTicket> uploads,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            int derivedCount,
            int[] stats,
            int[] counters,
            boolean[] pendingWork) {
        int emitted =
                emitFastRefinePreUploadBatch(
                        colGroupKey,
                        sampleCanon,
                        frameIndex,
                        warmFrameRoom,
                        unstaged,
                        uploads,
                        plannedUploads,
                        uploadedKeySet,
                        hideSet);
        stats[1] += derivedCount;
        counters[0] = Math.max(0, counters[0] - emitted);
        counters[1] = Math.max(0, counters[1] - emitted);
        pendingWork[0] = true;
    }

    int emitFastRefinePreUploadBatch(
            long columnGroupKey,
            long sampleCanonicalKey,
            long frameIndex,
            int maxEmit,
            List<CutSetMaskSolver.PlannedUpload> unstagedPlanned,
            List<UploadTicket> outUploads,
            List<CutSetMaskSolver.PlannedUpload> outPlanned,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet) {
        active = true;
        rootBootstrap = false;
        activeColumnGroupKey = columnGroupKey;
        activeSampleCanonicalKey = sampleCanonicalKey;
        lastTouchedFrame = frameIndex;
        touchedThisFrame = true;
        int emitted = 0;
        for (int i = 0, n = unstagedPlanned.size(); i < n && emitted < maxEmit; i++) {
            CutSetMaskSolver.PlannedUpload pu = unstagedPlanned.get(i);
            long key = pu.ticket().tieredNodeKey();
            outUploads.add(pu.ticket());
            uploadedKeySet.add(key);
            outPlanned.add(pu.asPreUploadOnly());
            hideSet.add(key);
            emitted++;
        }
        return emitted;
    }

    void setActiveSampleCanonicalKey(long sampleCanonicalKey) {
        this.activeSampleCanonicalKey = sampleCanonicalKey;
    }

    void recordStagedUploaded(long tieredKey) {
        stagedResidentKeys.add(tieredKey);
    }

    void recordStagedEmpty(long tieredKey) {
        stagedEmptyKeys.add(tieredKey);
    }

    void clearAfterCommit() {
        active = false;
        rootBootstrap = false;
        activeColumnGroupKey = 0L;
        activeSampleCanonicalKey = 0L;
        touchedThisFrame = false;
        abortRequested = false;
        stagedResidentKeys.clearAndTrim(256);
        stagedEmptyKeys.clearAndTrim(64);
    }

    void beginSolveFrame(
            long frameIndex,
            boolean forceAbort,
            CutSetSolverPacingState.CruiseSolverPhase phase,
            PrimitiveLongHashSet retireSet,
            PyramidResidencyCache cache) {
        touchedThisFrame = false;
        boolean phaseMatchesStage = isMatchingPhase(phase);
        if ((active || !stagedResidentKeys.isEmpty())
                && (forceAbort
                        || abortRequested
                        || (active
                                && phaseMatchesStage
                                && (frameIndex - lastTouchedFrame) > MAX_STALE_STAGE_FRAMES))) {
            abortAndRetireAll(retireSet, cache);
        }
    }

    void finishSolveFrame(
            long frameIndex,
            CutSetSolverPacingState.CruiseSolverPhase phase,
            PrimitiveLongHashSet retireSet,
            PyramidResidencyCache cache) {
        if (active
                && !touchedThisFrame
                && isMatchingPhase(phase)
                && (frameIndex - lastTouchedFrame) > MAX_STALE_STAGE_FRAMES) {
            abortAndRetireAll(retireSet, cache);
        }
    }

    private boolean isMatchingPhase(CutSetSolverPacingState.CruiseSolverPhase phase) {
        if (phase == null || phase == CutSetSolverPacingState.CruiseSolverPhase.FULL) {
            return true;
        }
        if (phase == CutSetSolverPacingState.CruiseSolverPhase.L0_MASK_RECONCILE_ONLY) {
            return false;
        }
        return rootBootstrap
                || phase == CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION;
    }

    List<CutSetMaskSolver.RefineColumnGroup> prioritizeOrInjectActiveRefineStage(
            List<CutSetMaskSolver.RefineColumnGroup> groups,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet) {
        if (!active || rootBootstrap || activeSampleCanonicalKey == 0L) {
            return groups;
        }
        long targetColKey =
                CutSetMaskSolver.horizontalColumnGroupKey(activeSampleCanonicalKey, false);
        for (int i = 0, gn = groups.size(); i < gn; i++) {
            CutSetMaskSolver.RefineColumnGroup g = groups.get(i);
            if (!g.fine1mUpgrade()
                    && !g.members().isEmpty()
                    && CutSetMaskSolver.horizontalColumnGroupKey(
                                    g.members().get(0).node().canonicalKey, false)
                            == targetColKey) {
                if (i == 0) {
                    return groups;
                }
                List<CutSetMaskSolver.RefineColumnGroup> reordered = new ArrayList<>(gn);
                reordered.add(g);
                for (int j = 0; j < gn; j++) {
                    if (j != i) {
                        reordered.add(groups.get(j));
                    }
                }
                return reordered;
            }
        }
        int shift = PackedNodeKey.nodeShift(activeSampleCanonicalKey);
        if (shift <= 0) {
            return groups;
        }
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(activeSampleCanonicalKey);
        int nz = PackedNodeKey.nz(activeSampleCanonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        List<CutSetMaskSolver.RefineCandidate> injected = null;
        boolean anyNeedsRefine = false;
        LodDesiredField.MutableDesiredNodeResult desiredScratch =
                new LodDesiredField.MutableDesiredNodeResult();
        for (int ny = minNy; ny <= maxNy; ny++) {
            long sibTiered =
                    PackedNodeKey.withTier(
                            PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            if (CutSetMaskSolver.containsKey(retireSet, sibTiered)
                    || CutSetMaskSolver.containsKey(hideSet, sibTiered)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null || sib.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            CutSetTreeQueries.evaluateEntryWithDataInto(
                    camera, radii, sib, dataSource, dataRev, desiredScratch);
            if (desiredScratch.desiredLod < sib.lodLevel) {
                anyNeedsRefine = true;
            }
            if (injected == null) {
                injected = new ArrayList<>(4);
            }
            injected.add(
                    new CutSetMaskSolver.RefineCandidate(sib, desiredScratch.toImmutable(), false));
        }
        if (!anyNeedsRefine || injected == null || injected.isEmpty()) {
            abortAndRetireAll(retireSet, cache);
            return groups;
        }
        double minDist = Double.POSITIVE_INFINITY;
        boolean anyZoomBoosted = false;
        for (int i = 0, n = injected.size(); i < n; i++) {
            LodDesiredField.DesiredNodeResult d = injected.get(i).desired();
            minDist = Math.min(minDist, d.nearestDistMeters());
            if (d.zoomBoosted()) {
                anyZoomBoosted = true;
            }
        }
        List<CutSetMaskSolver.RefineColumnGroup> combined = new ArrayList<>(groups.size() + 1);
        combined.add(
                new CutSetMaskSolver.RefineColumnGroup(injected, false, anyZoomBoosted, minDist));
        combined.addAll(groups);
        return combined;
    }

    void abortAndRetireAll(PrimitiveLongHashSet retireSet, PyramidResidencyCache cache) {
        if (!stagedResidentKeys.isEmpty()) {
            stagedResidentKeys.forEach(k -> {
                if (cache == null || !cache.isResident(k)) {
                    retireSet.add(k);
                }
            });
        }
        clearAfterCommit();
    }

    void abortAndCollectRetires(Set<Long> rollbackRetires, PyramidResidencyCache cache) {
        if (!stagedResidentKeys.isEmpty()) {
            stagedResidentKeys.forEach(k -> {
                if (cache == null || !cache.isResident(k)) {
                    rollbackRetires.add(k);
                }
            });
        }
        clearAfterCommit();
    }

    static int warmStageUploadCap(long solveDeadlineNanos, CutSetSolverPacingState pacing) {
        if (solveDeadlineNanos <= 0L
                || pacing == null
                || pacing.isExpandedSolveCeiling()
                || (pacing.cruiseSolverPhase() == CutSetSolverPacingState.CruiseSolverPhase.FULL
                        && pacing.isStationaryHost())) {
            return Integer.MAX_VALUE;
        }
        if (pacing.isFastFlightBudgetOverrideActive()) {
            return WARM_SPRINT_STAGE_UPLOAD_CAP;
        }
        return pacing.cruiseSolverPhase() != CutSetSolverPacingState.CruiseSolverPhase.FULL
                ? WARM_INTERLEAVE_STAGE_UPLOAD_CAP
                : WARM_CRUISE_STAGE_UPLOAD_CAP;
    }

    /**
     * Stages hidden pre-uploads when {@code remainingUnstaged > maxUploadsThisFrame}, or emits the
     * final batch + staged unhide/commit list when the column is ready to flip atomically.
     */
    StageDecision planOrStageColumn(
            boolean forRootBootstrap,
            long columnGroupKey,
            long frameIndex,
            int maxUploadsThisFrame,
            List<CutSetMaskSolver.PlannedUpload> groupPlanned,
            List<UploadTicket> outUploads,
            List<CutSetMaskSolver.PlannedUpload> outPlanned,
            List<CutSetMaskSolver.PlannedUpload> outStagedCommitUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        if (active
                && (rootBootstrap != forRootBootstrap || activeColumnGroupKey != columnGroupKey)) {
            return StageDecision.SKIP_BUSY;
        }
        boolean resumingThisColumn =
                active
                        && rootBootstrap == forRootBootstrap
                        && activeColumnGroupKey == columnGroupKey;

        int total = groupPlanned.size();
        int remainingUnstaged = 0;
        for (int i = 0; i < total; i++) {
            long key = groupPlanned.get(i).ticket().tieredNodeKey();
            if (resumingThisColumn
                    && (stagedResidentKeys.contains(key) || stagedEmptyKeys.contains(key))) {
                continue;
            }
            remainingUnstaged++;
        }

        if (remainingUnstaged > maxUploadsThisFrame
                || (maxUploadsThisFrame < Integer.MAX_VALUE
                        && resumingThisColumn
                        && remainingUnstaged > 0
                        && !stagedResidentKeys.isEmpty())) {
            if (maxUploadsThisFrame <= 0) {
                if (resumingThisColumn) {
                    lastTouchedFrame = frameIndex;
                    touchedThisFrame = true;
                }
                return StageDecision.SKIP_BUSY;
            }
            active = true;
            rootBootstrap = forRootBootstrap;
            activeColumnGroupKey = columnGroupKey;
            lastTouchedFrame = frameIndex;
            touchedThisFrame = true;
            int emitted = 0;
            for (int i = 0; i < total && emitted < maxUploadsThisFrame; i++) {
                CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
                long key = pu.ticket().tieredNodeKey();
                if (stagedResidentKeys.contains(key) || stagedEmptyKeys.contains(key)) {
                    continue;
                }
                outUploads.add(pu.ticket());
                uploadedKeySet.add(key);
                outPlanned.add(pu.asPreUploadOnly());
                hideSet.add(key);
                emitted++;
            }
            return StageDecision.STAGED_BATCH_EMITTED;
        }

        // Ready for atomic flip: emit remaining unstaged tickets, unhide previously staged ACTIVE
        // slots, and retire any previously staged keys dropped by mid-staging L0 arrival.
        if (resumingThisColumn && !stagedResidentKeys.isEmpty()) {
            currentPlanKeysScratch.clearAndTrim(256);
            for (int i = 0; i < total; i++) {
                currentPlanKeysScratch.add(groupPlanned.get(i).ticket().tieredNodeKey());
            }
            stagedResidentKeys.forEach(k -> {
                if (!currentPlanKeysScratch.contains(k)) {
                    retireSet.add(k);
                }
            });
        }
        int stagedCommitted = 0;
        for (int i = 0; i < total; i++) {
            CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
            long key = pu.ticket().tieredNodeKey();
            if (resumingThisColumn && stagedEmptyKeys.contains(key)) {
                continue;
            }
            if (resumingThisColumn && stagedResidentKeys.contains(key)) {
                outStagedCommitUploads.add(pu);
                stagedCommitted++;
                if (pu.initialState() == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    unhideSet.add(key);
                }
                continue;
            }
            outUploads.add(pu.ticket());
            uploadedKeySet.add(key);
            outPlanned.add(pu);
        }
        if (resumingThisColumn) {
            if (stagedCommitted == 0) {
                clearAfterCommit();
            } else {
                lastTouchedFrame = frameIndex;
                touchedThisFrame = true;
            }
        }
        return StageDecision.COMMIT_NOW;
    }
}
