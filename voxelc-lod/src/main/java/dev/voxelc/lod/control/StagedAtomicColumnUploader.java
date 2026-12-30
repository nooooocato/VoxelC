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
    private final PrimitiveLongLongMap stagedDerivedLodByKey = new PrimitiveLongLongMap(16);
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
        stagedDerivedLodByKey.clear();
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

    void setActiveSampleCanonicalKey(long sampleCanonicalKey) {
        this.activeSampleCanonicalKey = sampleCanonicalKey;
    }

    void recordStagedUploaded(long tieredKey, boolean derivedChild, int lodLevel) {
        stagedResidentKeys.add(tieredKey);
        if (derivedChild) {
            stagedDerivedLodByKey.put(tieredKey, lodLevel);
        }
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
        stagedDerivedLodByKey.clear();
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
            PrimitiveLongHashSet retireSet,
            PyramidResidencyCache cache) {
        if (active
                && (rootBootstrap != forRootBootstrap || activeColumnGroupKey != columnGroupKey)) {
            return StageDecision.SKIP_BUSY;
        }
        boolean resumingThisColumn =
                active
                        && rootBootstrap == forRootBootstrap
                        && activeColumnGroupKey == columnGroupKey;

        int total = groupPlanned.size();
        if (resumingThisColumn && !stagedEmptyKeys.isEmpty()) {
            for (int i = 0; i < total; i++) {
                CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
                if (pu.initialState() == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                    stagedEmptyKeys.remove(pu.ticket().tieredNodeKey());
                }
            }
        }
        PrimitiveLongLongMap stagedColLod = null;
        if (resumingThisColumn && !stagedResidentKeys.isEmpty()) {
            for (int i = 0; i < total; i++) {
                CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
                long key = pu.ticket().tieredNodeKey();
                if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE
                        || !stagedResidentKeys.contains(key)) {
                    continue;
                }
                long sdl = stagedDerivedLodByKey.getOrDefault(key, -1L);
                long lod =
                        sdl >= 0L
                                ? sdl
                                : (pu.ticket().nodeShift() == 0 ? 1L : pu.ticket().nodeShift());
                if (stagedColLod == null) {
                    stagedColLod = new PrimitiveLongLongMap(16);
                }
                long ck = horizontalGroupColumnKey(key);
                long existingLod = stagedColLod.getOrDefault(ck, -1L);
                if (existingLod >= 0L && existingLod != lod) {
                    abortAndRetireAll(retireSet, cache);
                    return StageDecision.SKIP_BUSY;
                }
                stagedColLod.put(ck, lod);
            }
            if (stagedColLod != null) {
                for (int i = 0; i < total; i++) {
                    CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
                    long key = pu.ticket().tieredNodeKey();
                    if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE
                            || stagedResidentKeys.contains(key)
                            || stagedEmptyKeys.contains(key)) {
                        continue;
                    }
                    long prevLod = stagedColLod.getOrDefault(horizontalGroupColumnKey(key), -1L);
                    if (prevLod >= 0L
                            && prevLod != pu.ticket().lodLevel()
                            && pu.ticket().derivedChild()) {
                        abortAndRetireAll(retireSet, cache);
                        return StageDecision.SKIP_BUSY;
                    }
                }
            }
        }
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
                CutSetMaskSolver.PlannedUpload batchPu =
                        alignFreshUploadToStagedColumnLod(pu, stagedColLod);
                outUploads.add(batchPu.ticket());
                uploadedKeySet.add(key);
                outPlanned.add(batchPu.asPreUploadOnly());
                hideSet.add(key);
                emitted++;
            }
            return StageDecision.STAGED_BATCH_EMITTED;
        }

        // Ready for atomic flip: verify reconciled effective ACTIVE LODs across all chunk columns
        // before mutating outUploads/outStagedCommitUploads/unhideSet/retireSet.
        if (resumingThisColumn
                && hasReconciledActiveColumnLodConflict(groupPlanned, stagedColLod)) {
            abortAndRetireAll(retireSet, cache);
            return StageDecision.SKIP_BUSY;
        }
        // Emit remaining unstaged tickets, unhide previously staged ACTIVE slots, and retire any
        // previously staged keys dropped by mid-staging L0 arrival.
        if (resumingThisColumn && !stagedResidentKeys.isEmpty()) {
            currentPlanKeysScratch.clearAndTrim(256);
            for (int i = 0; i < total; i++) {
                currentPlanKeysScratch.add(groupPlanned.get(i).ticket().tieredNodeKey());
            }
            stagedResidentKeys.forEach(k -> {
                if (!currentPlanKeysScratch.contains(k)
                        && (cache == null || !cache.isResident(k))) {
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
                CutSetMaskSolver.PlannedUpload commitPu = pu;
                long stagedDerivedLod = stagedDerivedLodByKey.getOrDefault(key, -1L);
                if (stagedDerivedLod >= 0L
                        && (!pu.ticket().derivedChild()
                                || pu.ticket().lodLevel() != (int) stagedDerivedLod)) {
                    commitPu = withResolvedLod(pu, (int) stagedDerivedLod, true);
                } else if (stagedDerivedLod < 0L && pu.ticket().derivedChild()) {
                    int nativeLod = pu.ticket().nodeShift() == 0 ? 1 : pu.ticket().nodeShift();
                    commitPu = withResolvedLod(pu, nativeLod, false);
                }
                outStagedCommitUploads.add(commitPu);
                stagedCommitted++;
                if (commitPu.initialState() == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    unhideSet.add(key);
                }
                continue;
            }
            CutSetMaskSolver.PlannedUpload freshPu =
                    alignFreshUploadToStagedColumnLod(pu, stagedColLod);
            outUploads.add(freshPu.ticket());
            uploadedKeySet.add(key);
            outPlanned.add(freshPu);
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

    /**
     * Propagates any partial failure in a multi-{@code ny} super-node column ({@code nodeShift >=
     * 2}) across all staged commits, fresh uploads, 0-upload {@link
     * CutSetMaskSolver.PlannedReparent}s, and {@code forRefinement} {@link
     * CutSetMaskSolver.PlannedHide}s sharing any super-node horizontal column key along their
     * {@code newUploadParentMap} ancestor chain so mixed-shift ({@code L3}/{@code L2}) lockstep
     * splits and CPU/GPU stay atomic without mixing LODs.
     */
    static void propagateColumnFailures(
            List<CutSetMaskSolver.PlannedUpload> stagedCommits,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedReparent> plannedReparents,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            PrimitiveLongLongMap newUploadParentMap,
            PrimitiveLongHashSet failedGroups,
            PrimitiveLongHashSet capacityFailedGroups) {
        if (failedGroups.isEmpty()) {
            return;
        }
        PrimitiveLongHashSet failedCols = null;
        PrimitiveLongHashSet capFailedCols = null;
        for (int i = 0, n = plannedUploads.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            if (pu.preUploadOnly() || pu.ticket().replacesExistingSlot()) {
                continue;
            }
            long key = pu.ticket().tieredNodeKey();
            long gRoot = resolveGroupRoot(key, newUploadParentMap);
            if (!failedGroups.contains(gRoot)) {
                continue;
            }
            if (failedCols == null) {
                failedCols = new PrimitiveLongHashSet(8);
            }
            addSuperColumnsOnPath(key, newUploadParentMap, failedCols);
            if (capacityFailedGroups.contains(gRoot)) {
                if (capFailedCols == null) {
                    capFailedCols = new PrimitiveLongHashSet(8);
                }
                addSuperColumnsOnPath(key, newUploadParentMap, capFailedCols);
            }
        }
        if (failedCols == null || failedCols.isEmpty()) {
            return;
        }
        for (int pass = 0; pass < 8; pass++) {
            boolean expanded = false;
            for (int i = 0, n = stagedCommits.size(); i < n; i++) {
                expanded |=
                        propagatePathIfColumnFailed(
                                stagedCommits.get(i).ticket().tieredNodeKey(),
                                newUploadParentMap,
                                failedCols,
                                capFailedCols,
                                failedGroups,
                                capacityFailedGroups);
            }
            for (int i = 0, n = plannedUploads.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
                if (pu.preUploadOnly() || pu.ticket().replacesExistingSlot()) {
                    continue;
                }
                expanded |=
                        propagatePathIfColumnFailed(
                                pu.ticket().tieredNodeKey(),
                                newUploadParentMap,
                                failedCols,
                                capFailedCols,
                                failedGroups,
                                capacityFailedGroups);
            }
            for (int i = 0, n = plannedReparents.size(); i < n; i++) {
                expanded |=
                        propagatePathIfColumnFailed(
                                plannedReparents.get(i).newParentTieredKey(),
                                newUploadParentMap,
                                failedCols,
                                capFailedCols,
                                failedGroups,
                                capacityFailedGroups);
            }
            for (int i = 0, n = plannedHides.size(); i < n; i++) {
                CutSetMaskSolver.PlannedHide ph = plannedHides.get(i);
                if (!ph.forRefinement()) {
                    continue;
                }
                expanded |=
                        propagatePathIfColumnFailed(
                                ph.tieredKey(),
                                newUploadParentMap,
                                failedCols,
                                capFailedCols,
                                failedGroups,
                                capacityFailedGroups);
            }
            if (!expanded) {
                break;
            }
        }
    }

    private static boolean propagatePathIfColumnFailed(
            long startKey,
            PrimitiveLongLongMap newUploadParentMap,
            PrimitiveLongHashSet failedCols,
            PrimitiveLongHashSet capFailedCols,
            PrimitiveLongHashSet failedGroups,
            PrimitiveLongHashSet capacityFailedGroups) {
        if (!anySuperColumnOnPathIn(startKey, newUploadParentMap, failedCols)) {
            return false;
        }
        long gRoot = resolveGroupRoot(startKey, newUploadParentMap);
        boolean changed = failedGroups.add(gRoot);
        changed |= addSuperColumnsOnPath(startKey, newUploadParentMap, failedCols);
        if (capFailedCols != null
                && anySuperColumnOnPathIn(startKey, newUploadParentMap, capFailedCols)) {
            changed |= capacityFailedGroups.add(gRoot);
            changed |= addSuperColumnsOnPath(startKey, newUploadParentMap, capFailedCols);
        }
        return changed;
    }

    private static boolean addSuperColumnsOnPath(
            long startKey, PrimitiveLongLongMap newUploadParentMap, PrimitiveLongHashSet outCols) {
        boolean added = false;
        long cur = startKey;
        for (int hops = 0; hops < 8; hops++) {
            if (PackedNodeKey.nodeShift(PackedNodeKey.stripTier(cur)) >= 2) {
                added |= outCols.add(horizontalGroupColumnKey(cur));
            }
            long parent = newUploadParentMap.getOrDefault(cur, Long.MIN_VALUE);
            if (parent == Long.MIN_VALUE || parent == PyramidResidencyCache.NO_PARENT) {
                break;
            }
            cur = parent;
        }
        return added;
    }

    private static boolean anySuperColumnOnPathIn(
            long startKey, PrimitiveLongLongMap newUploadParentMap, PrimitiveLongHashSet cols) {
        long cur = startKey;
        for (int hops = 0; hops < 8; hops++) {
            if (PackedNodeKey.nodeShift(PackedNodeKey.stripTier(cur)) >= 2
                    && cols.contains(horizontalGroupColumnKey(cur))) {
                return true;
            }
            long parent = newUploadParentMap.getOrDefault(cur, Long.MIN_VALUE);
            if (parent == Long.MIN_VALUE || parent == PyramidResidencyCache.NO_PARENT) {
                break;
            }
            cur = parent;
        }
        return false;
    }

    private boolean hasReconciledActiveColumnLodConflict(
            List<CutSetMaskSolver.PlannedUpload> groupPlanned, PrimitiveLongLongMap stagedColLod) {
        PrimitiveLongLongMap lodByCol = new PrimitiveLongLongMap(32);
        for (int i = 0, n = groupPlanned.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = groupPlanned.get(i);
            if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            long key = pu.ticket().tieredNodeKey();
            if (stagedEmptyKeys.contains(key)) {
                continue;
            }
            int effLod;
            if (stagedResidentKeys.contains(key)) {
                long sdl = stagedDerivedLodByKey.getOrDefault(key, -1L);
                effLod =
                        sdl >= 0L
                                ? (int) sdl
                                : (pu.ticket().nodeShift() == 0 ? 1 : pu.ticket().nodeShift());
            } else {
                effLod = alignFreshUploadToStagedColumnLod(pu, stagedColLod).ticket().lodLevel();
            }
            if (recordColumnLodConflict(
                    lodByCol, PackedNodeKey.stripTier(key), pu.ticket().nodeShift(), effLod)) {
                return true;
            }
        }
        return false;
    }

    private static CutSetMaskSolver.PlannedUpload alignFreshUploadToStagedColumnLod(
            CutSetMaskSolver.PlannedUpload pu, PrimitiveLongLongMap stagedColLod) {
        if (stagedColLod != null
                && pu.initialState() == PyramidResidencyCache.NodeResidencyState.ACTIVE
                && !pu.ticket().derivedChild()) {
            long prevLod =
                    stagedColLod.getOrDefault(
                            horizontalGroupColumnKey(pu.ticket().tieredNodeKey()), -1L);
            if (prevLod > pu.ticket().lodLevel()) {
                return withResolvedLod(pu, (int) prevLod, true);
            }
        }
        return pu;
    }

    /**
     * Returns {@code true} iff committing {@code planned} + {@code reparents} would leave any
     * horizontal chunk column with mixed {@code ACTIVE} macro LOD levels (e.g., async IO load
     * completing mid-loop between vertical {@code sy} slices or reparented native fallback {@code
     * L1} colliding with a {@code DERIVED} sibling).
     */
    static boolean hasMixedActiveColumnLod(
            List<CutSetMaskSolver.PlannedUpload> planned,
            List<CutSetMaskSolver.PlannedReparent> reparents,
            PyramidResidencyCache cache) {
        if ((planned == null || planned.isEmpty()) && (reparents == null || reparents.isEmpty())) {
            return false;
        }
        PrimitiveLongLongMap lodByCol = new PrimitiveLongLongMap(32);
        if (planned != null) {
            for (int i = 0, n = planned.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = planned.get(i);
                if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    continue;
                }
                UploadTicket t = pu.ticket();
                if (recordColumnLodConflict(
                        lodByCol,
                        PackedNodeKey.stripTier(t.tieredNodeKey()),
                        t.nodeShift(),
                        t.lodLevel())) {
                    return true;
                }
            }
        }
        if (reparents != null && cache != null) {
            for (int i = 0, n = reparents.size(); i < n; i++) {
                PyramidResidencyCache.NodeEntry e = cache.entry(reparents.get(i).childTieredKey());
                if (e != null
                        && e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                        && recordColumnLodConflict(
                                lodByCol, e.canonicalKey, e.nodeShift, e.lodLevel)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean recordColumnLodConflict(
            PrimitiveLongLongMap lodByCol, long canonicalKey, int nodeShift, int lodLevel) {
        if (lodLevel <= 0) {
            return false;
        }
        int span = 1 << Math.clamp(nodeShift, 0, 4);
        int x0 = PackedNodeKey.originSectionX(canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(canonicalKey);
        for (int dz = 0; dz < span; dz++) {
            for (int dx = 0; dx < span; dx++) {
                long ck = PackedNodeKey.columnKey(0, x0 + dx, z0 + dz);
                long prev = lodByCol.getOrDefault(ck, -1L);
                if (prev >= 0L && prev != lodLevel) {
                    return true;
                }
                if (prev < 0L) {
                    lodByCol.put(ck, lodLevel);
                }
            }
        }
        return false;
    }

    private static CutSetMaskSolver.PlannedUpload withResolvedLod(
            CutSetMaskSolver.PlannedUpload pu, int resolvedLod, boolean derivedChild) {
        UploadTicket t = pu.ticket();
        UploadTicket resolvedTicket =
                new UploadTicket(
                        t.tieredNodeKey(),
                        resolvedLod,
                        t.nodeShift(),
                        t.fine1m(),
                        derivedChild,
                        t.replacesExistingSlot(),
                        t.estimatedVoxelQuads(),
                        t.estimatedGeneralQuads(),
                        t.submissionFrame());
        return new CutSetMaskSolver.PlannedUpload(
                resolvedTicket,
                pu.parentTieredKey(),
                pu.initialState(),
                pu.zoomBoosted(),
                pu.hiddenByL0(),
                pu.urgentRdEdge());
    }

    static long horizontalGroupColumnKey(long tieredRootKey) {
        long canon = PackedNodeKey.stripTier(tieredRootKey);
        return PackedNodeKey.columnKey(
                PackedNodeKey.nodeShift(canon), PackedNodeKey.nx(canon), PackedNodeKey.nz(canon));
    }

    static long resolveGroupRoot(long key, PrimitiveLongLongMap newUploadParentMap) {
        long cur = key;
        for (int hops = 0; hops < 8; hops++) {
            long parent = newUploadParentMap.getOrDefault(cur, Long.MIN_VALUE);
            if (parent == Long.MIN_VALUE || parent == PyramidResidencyCache.NO_PARENT) {
                return cur;
            }
            cur = parent;
        }
        return cur;
    }
}
