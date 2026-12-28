package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Unified pure-JDK Nested Monotone LOD residency controller facade ({@code Track L-1a Phase 1}).
 *
 * <p>Drives {@link HorizonArenaPort} via {@link PyramidResidencyCache}, {@link LodDesiredField},
 * {@link CutSetMaskSolver}, and {@link DualWatermarkPressureController} with zero Vulkan, LWJGL,
 * Minecraft, Fabric, or LZ4 dependencies. Consumed directly by both {@code T-1}'s headless {@code
 * ResidencyFuzzOracle} and Wave 2's {@code :voxelc-adapter} runtime cutover.
 */
public final class NestedMonotoneResidencyController {

    private static final long[] EMPTY_LONGS = new long[0];
    private static final int OUTCOME_FLAG_ROLLBACK = 1;
    private static final int OUTCOME_FLAG_FAILED_CAPACITY = 1 << 1;
    private static final int OUTCOME_FLAG_RETRY_NEEDED = 1 << 2;

    /** Per-frame execution summary returned by {@link #stepFrame}. */
    public record StepResult(
            long frameIndex,
            CutSetDelta emittedDelta,
            HorizonArenaPort.ApplyResult applyResult,
            ArenaPressureSnapshot pressureSnapshot,
            DualWatermarkPressureController.ControlDirective directive,
            PyramidResidencyCache.CacheTelemetrySnapshot telemetry,
            boolean capacityRollbackExecuted,
            int coarsenCount,
            int derivedChildrenSynthesized,
            boolean hasPendingWork) {
        /** Backwards-compatible 9-arg constructor defaulting {@code hasPendingWork = false}. */
        public StepResult(
                long frameIndex,
                CutSetDelta emittedDelta,
                HorizonArenaPort.ApplyResult applyResult,
                ArenaPressureSnapshot pressureSnapshot,
                DualWatermarkPressureController.ControlDirective directive,
                PyramidResidencyCache.CacheTelemetrySnapshot telemetry,
                boolean capacityRollbackExecuted,
                int coarsenCount,
                int derivedChildrenSynthesized) {
            this(
                    frameIndex,
                    emittedDelta,
                    applyResult,
                    pressureSnapshot,
                    directive,
                    telemetry,
                    capacityRollbackExecuted,
                    coarsenCount,
                    derivedChildrenSynthesized,
                    false);
        }
    }

    private final HorizonArenaPort arenaPort;
    private final PyramidResidencyCache cache = new PyramidResidencyCache();
    private final DualWatermarkPressureController pressureController;
    private final RootHorizonGridScanner rootScanner = new RootHorizonGridScanner();
    private final CutSetSolverPacingState pacingState = new CutSetSolverPacingState();
    private long worldEpoch;
    private int lastFailedCapacityCount;
    private boolean streamingFrozen;
    private long lastObservedDataRevision;

    public NestedMonotoneResidencyController(HorizonArenaPort arenaPort) {
        this(arenaPort, DualWatermarkPressureController.ControlConfig.DEFAULT);
    }

    public NestedMonotoneResidencyController(
            HorizonArenaPort arenaPort, DualWatermarkPressureController.ControlConfig config) {
        this.arenaPort = Objects.requireNonNull(arenaPort, "arenaPort");
        this.pressureController =
                new DualWatermarkPressureController(Objects.requireNonNull(config, "config"));
    }

    /** Executes one deterministic residency control-plane frame with no COW replacement tickets. */
    public StepResult stepFrame(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource) {
        return stepFrame(frameIndex, camera, l0Mask, dataSource, List.of());
    }

    /**
     * Executes one deterministic residency control-plane frame:
     *
     * <ol>
     *   <li>Drains {@code N+3} deferred-free quarantine on both {@link HorizonArenaPort} and {@link
     *       PyramidResidencyCache}.
     *   <li>Samples {@link ArenaPressureSnapshot} and evaluates {@link
     *       DualWatermarkPressureController}.
     *   <li>Solves nested-monotone {@link CutSetDelta} via {@link CutSetMaskSolver} (unless
     *       streaming-frozen).
     *   <li>Applies the delta to {@link HorizonArenaPort}; if {@code failedCapacityCount > 0},
     *       executes a {@code 0 B} monotone rollback restoring already-resident parents so {@code
     *       0} holes and {@code 0} overlaps hold strictly at frame end.
     * </ol>
     */
    public StepResult stepFrame(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource,
            List<UploadTicket> cowReplacementTickets) {
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(dataSource, "dataSource");

        arenaPort.drainQuarantine(frameIndex);
        cache.drainQuarantine(frameIndex);
        cache.setLastFrameIndex(frameIndex);

        ArenaPressureSnapshot pressure = arenaPort.snapshotPressure(frameIndex);
        DualWatermarkPressureController.ControlDirective directive =
                pressureController.evaluate(pressure, lastFailedCapacityCount);

        if (streamingFrozen) {
            lastFailedCapacityCount = 0;
            return new StepResult(
                    frameIndex,
                    CutSetDelta.EMPTY,
                    HorizonArenaPort.ApplyResult.EMPTY,
                    pressure,
                    directive,
                    cache.telemetrySnapshot(),
                    false,
                    0,
                    0);
        }

        int physicalHeadroom = Math.max(0, pressure.sectionSlotHeadroom());
        long currentDataRev = dataSource.dataRevision();
        boolean dataRevisionChanged = currentDataRev != lastObservedDataRevision;
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        frameIndex,
                        worldEpoch,
                        cache,
                        camera,
                        l0Mask,
                        dataSource,
                        directive,
                        physicalHeadroom,
                        pressureController.config().quarantineFrames(),
                        cowReplacementTickets,
                        dataRevisionChanged,
                        rootScanner,
                        pacingState);

        CutSetDelta delta = plan.delta();
        if (delta.isEmpty()) {
            if (!plan.plannedReparents().isEmpty()) {
                for (CutSetMaskSolver.PlannedReparent pr : plan.plannedReparents()) {
                    cache.reparentNode(pr.childTieredKey(), pr.newParentTieredKey());
                }
            }
            lastFailedCapacityCount = 0;
            if (!plan.hasPendingWork()) {
                lastObservedDataRevision = currentDataRev;
            }
            return new StepResult(
                    frameIndex,
                    delta,
                    HorizonArenaPort.ApplyResult.EMPTY,
                    pressure,
                    directive,
                    cache.telemetrySnapshot(),
                    false,
                    plan.coarsenCount(),
                    plan.derivedChildrenSynthesized(),
                    plan.hasPendingWork());
        }

        List<CutSetMaskSolver.PlannedHandoffRetire> handoffRetires = plan.plannedHandoffRetires();
        PrimitiveLongHashSet handoffRetireKeySet = null;
        CutSetDelta initialDelta = delta;
        if (!handoffRetires.isEmpty()) {
            handoffRetireKeySet = new PrimitiveLongHashSet(Math.max(8, handoffRetires.size() * 2));
            for (CutSetMaskSolver.PlannedHandoffRetire phr : handoffRetires) {
                handoffRetireKeySet.add(phr.fallbackTieredKey());
            }
            long[] initialRetires = filterOutKeys(delta.retireKeys(), handoffRetireKeySet);
            initialDelta =
                    new CutSetDelta(
                            delta.frameIndex(),
                            delta.worldEpoch(),
                            delta.uploads(),
                            delta.hideKeys(),
                            delta.unhideKeys(),
                            initialRetires);
        }

        HorizonArenaPort.ApplyResult applyResult = arenaPort.applyDelta(initialDelta);
        int uploadCount = plan.plannedUploads().size();
        boolean hasOutcomes = applyResult.hasUploadOutcomes(uploadCount);
        boolean allUploaded = applyResult.failedCapacityCount() == 0;
        if (allUploaded && hasOutcomes) {
            for (int i = 0; i < uploadCount; i++) {
                if (applyResult.outcomeAt(i) != HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
                    allUploaded = false;
                    break;
                }
            }
        }

        boolean rollbackExecuted = false;
        boolean outcomeRetryNeeded = false;
        if (allUploaded) {
            if (handoffRetireKeySet != null && !handoffRetireKeySet.isEmpty()) {
                long[] retireArr = handoffRetireKeySet.toArray();
                arenaPort.applyDelta(
                        new CutSetDelta(
                                frameIndex,
                                worldEpoch,
                                List.of(),
                                EMPTY_LONGS,
                                EMPTY_LONGS,
                                retireArr));
            }
            commitPlanToCache(plan);
            lastFailedCapacityCount = 0;
            if (!plan.hasPendingWork()) {
                lastObservedDataRevision = currentDataRev;
            }
        } else if (!hasOutcomes) {
            rollbackExecuted =
                    executeZeroByteCapacityRollback(frameIndex, plan, handoffRetireKeySet);
            lastFailedCapacityCount = applyResult.failedCapacityCount();
            pressureController.notifyRollbackAfterFailedCapacity();
            outcomeRetryNeeded = true;
            rootScanner.invalidate();
            pacingState.invalidate();
            pacingState.abortStagedUploader();
        } else {
            int flags =
                    commitPlanByUploadOutcomes(frameIndex, plan, applyResult, handoffRetireKeySet);
            rollbackExecuted = (flags & OUTCOME_FLAG_ROLLBACK) != 0;
            boolean sawFailedCap = (flags & OUTCOME_FLAG_FAILED_CAPACITY) != 0;
            outcomeRetryNeeded = (flags & OUTCOME_FLAG_RETRY_NEEDED) != 0;
            if (rollbackExecuted) {
                rootScanner.invalidate();
                pacingState.invalidate();
                pacingState.abortStagedUploader();
            } else if (outcomeRetryNeeded) {
                rootScanner.invalidate();
                pacingState.invalidate();
            }
            if (sawFailedCap) {
                lastFailedCapacityCount = Math.max(1, applyResult.failedCapacityCount());
                pressureController.notifyRollbackAfterFailedCapacity();
            } else {
                lastFailedCapacityCount = 0;
                if (!outcomeRetryNeeded && !plan.hasPendingWork()) {
                    lastObservedDataRevision = currentDataRev;
                }
            }
        }

        return new StepResult(
                frameIndex,
                delta,
                applyResult,
                pressure,
                directive,
                cache.telemetrySnapshot(),
                rollbackExecuted,
                plan.coarsenCount(),
                rollbackExecuted ? 0 : plan.derivedChildrenSynthesized(),
                plan.hasPendingWork() || rollbackExecuted || outcomeRetryNeeded);
    }

    /**
     * Clears all horizon residency state and notifies {@link HorizonArenaPort} on world/dimension
     * change.
     */
    public void resetForEpoch(long newWorldEpoch) {
        this.worldEpoch = newWorldEpoch;
        this.lastFailedCapacityCount = 0;
        this.lastObservedDataRevision = 0L;
        cache.resetForEpoch(newWorldEpoch);
        rootScanner.reset();
        pacingState.reset();
        pressureController.reset();
        arenaPort.resetForEpoch(newWorldEpoch);
    }

    /**
     * Freezes or resumes streaming mutations cleanly for Wave 2 {@code StreamingFreezeState} hooks.
     */
    public void setStreamingFrozen(boolean frozen) {
        this.streamingFrozen = frozen;
    }

    public boolean isStreamingFrozen() {
        return streamingFrozen;
    }

    public PyramidResidencyCache cache() {
        return cache;
    }

    /** Returns the incremental root-horizon grid scanner owned by this controller. */
    public RootHorizonGridScanner rootScanner() {
        return rootScanner;
    }

    /** Returns the Render-Thread pacing state owned by this controller. */
    public CutSetSolverPacingState pacingState() {
        return pacingState;
    }

    /**
     * Configures the active calm-cruise 2-phase solver split mode ({@code null} defaults to {@code
     * FULL}).
     */
    public void setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase phase) {
        pacingState.setCruiseSolverPhase(phase);
    }

    /**
     * Binds the host's FPS-invariant wall-clock horizontal speed (m/s) to the solver pacing
     * detector.
     */
    public void setHostHorizSpeedMps(double speedMps) {
        pacingState.setHostHorizSpeedMps(speedMps);
    }

    /**
     * Configures the per-frame soft Render-Thread time budget ({@code <= 0} restores default caps)
     * shared across non-urgent coarsen/refine rolling slices and fallback L1 scans.
     */
    public void setFrameNonUrgentBudgetNanos(long budgetNanos) {
        setFrameSolveBudgetNanos(budgetNanos, false);
    }

    /**
     * Configures the per-frame shared solve budget: steady warm frames clamp strictly to {@link
     * CutSetSolverPacingState#MAX_SHARED_WARM_SOLVE_BUDGET_NANOS}, while post-teleport grace frames
     * ({@code teleportGrace == true}) permit up to {@link
     * CutSetSolverPacingState#MAX_TELEPORT_SOLVE_BUDGET_NANOS} so VVL ring catchup converges
     * cleanly without multi-millisecond unbounded solver spikes.
     */
    public void setFrameSolveBudgetNanos(long budgetNanos, boolean teleportGrace) {
        if (budgetNanos > 0L) {
            long ceiling =
                    teleportGrace
                            ? CutSetSolverPacingState.MAX_TELEPORT_SOLVE_BUDGET_NANOS
                            : CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS;
            long bounded = Math.min(ceiling, budgetNanos);
            pacingState.setSoftNonUrgentBudgetNanos(bounded);
            pacingState.setWarmStrictDeadlineEnabled(true);
            pacingState.setExpandedSolveCeiling(teleportGrace);
            rootScanner.setFallbackTimeBudgetNanos(
                    Math.min(RootHorizonGridScanner.DEFAULT_FALLBACK_TIME_BUDGET_NANOS, bounded));
        } else {
            pacingState.setSoftNonUrgentBudgetNanos(
                    CutSetSolverPacingState.DEFAULT_SOFT_NON_URGENT_BUDGET_NANOS);
            pacingState.setWarmStrictDeadlineEnabled(false);
            pacingState.setExpandedSolveCeiling(false);
            rootScanner.setFallbackTimeBudgetNanos(
                    RootHorizonGridScanner.DEFAULT_FALLBACK_TIME_BUDGET_NANOS);
        }
    }

    public DualWatermarkPressureController pressureController() {
        return pressureController;
    }

    public long worldEpoch() {
        return worldEpoch;
    }

    public PyramidResidencyCache.CacheTelemetrySnapshot telemetrySnapshot() {
        return cache.telemetrySnapshot();
    }

    private void commitPlanToCache(CutSetMaskSolver.SolvePlan plan) {
        // 1. Unhides (coarsened parents & L0-recovers)
        for (long uk : plan.plannedUnhides()) {
            cache.markActive(uk);
        }
        // 2. Retires (coarsened/evicted descendants -> N+3 quarantine)
        for (long rk : plan.plannedRetires()) {
            cache.retireNode(rk, plan.retireReadyFrame());
        }
        // 2.5. Previously hidden-staged column uploads committed atomically before final batch
        List<CutSetMaskSolver.PlannedUpload> stagedCommits = plan.stagedCommitUploads();
        for (int i = 0, n = stagedCommits.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = stagedCommits.get(i);
            cache.registerResident(
                    pu.ticket(),
                    pu.parentTieredKey(),
                    pu.initialState(),
                    pu.zoomBoosted(),
                    pu.hiddenByL0());
        }
        if (!stagedCommits.isEmpty()) {
            pacingState.stagedUploader.clearAfterCommit();
        }
        // 3. Uploads (parents must precede children in plan order; mark hidden parents first)
        for (CutSetMaskSolver.PlannedUpload pu : plan.plannedUploads()) {
            if (pu.preUploadOnly()) {
                pacingState.stagedUploader.recordStagedUploaded(pu.ticket().tieredNodeKey());
                continue;
            }
            cache.registerResident(
                    pu.ticket(),
                    pu.parentTieredKey(),
                    pu.initialState(),
                    pu.zoomBoosted(),
                    pu.hiddenByL0());
        }
        // 3.5. In-place reparents (zero VRAM mutation, zero N+3 quarantine)
        for (CutSetMaskSolver.PlannedReparent pr : plan.plannedReparents()) {
            cache.reparentNode(pr.childTieredKey(), pr.newParentTieredKey());
        }
        // 4. Hides (superseded parents & L0-suppressed leaves)
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            applyPlannedHideToCache(ph);
        }
    }

    private void applyPlannedHideToCache(CutSetMaskSolver.PlannedHide ph) {
        cache.markHidden(ph.tieredKey(), ph.hiddenByL0());
        if (ph.hadL0SkippedChild()) {
            cache.setHadL0SkippedChild(ph.tieredKey(), true);
        }
        if (ph.forRefinement() && !ph.hiddenByL0()) {
            PyramidResidencyCache.NodeEntry e = cache.entry(ph.tieredKey());
            if (e != null && e.childCount == 0) {
                cache.setHiddenEmptyRefined(ph.tieredKey(), true);
            }
        }
    }

    /**
     * Per-group FM-2 outcome commit/rollback driven strictly by {@link
     * HorizonArenaPort.ApplyResult#uploadOutcomes()}:
     *
     * <ul>
     *   <li>Groups where any member hit {@code OUTCOME_FAILED_CAPACITY} or {@code
     *       OUTCOME_MISSING_LRU} (or a {@code DORMANT_HIDDEN} intermediate parent did not upload)
     *       roll back atomically: already-uploaded siblings in that group are retired and the
     *       {@code forRefinement} parent is unhidden/kept {@code ACTIVE} (never hiding a parent for
     *       a failed or LRU-missed child).
     *   <li>Leaf uploads returning {@code OUTCOME_EMPTY_GEOMETRY} or {@code OUTCOME_EMPTY_SHED} are
     *       omitted from {@link PyramidResidencyCache} (zero ghost {@code ACTIVE} entries) while
     *       valid siblings and parent hides commit cleanly.
     * </ul>
     */
    private int commitPlanByUploadOutcomes(
            long frameIndex,
            CutSetMaskSolver.SolvePlan plan,
            HorizonArenaPort.ApplyResult applyResult,
            PrimitiveLongHashSet handoffRetireKeySet) {
        // 1. Always commit 0-B safe pre-upload transitions (excluding conditional handoff retires
        //    which are committed strictly AFTER verifying their replacement upload succeeded).
        for (long uk : plan.plannedUnhides()) {
            cache.markActive(uk);
        }
        for (long rk : plan.plannedRetires()) {
            if (handoffRetireKeySet != null && handoffRetireKeySet.contains(rk)) {
                continue;
            }
            cache.retireNode(rk, plan.retireReadyFrame());
        }
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement()) {
                cache.markHidden(ph.tieredKey(), ph.hiddenByL0());
            }
        }

        List<CutSetMaskSolver.PlannedUpload> plannedUploads = plan.plannedUploads();
        List<CutSetMaskSolver.PlannedUpload> stagedCommits = plan.stagedCommitUploads();
        int uploadCount = plannedUploads.size();
        PrimitiveLongLongMap newUploadParentMap =
                new PrimitiveLongLongMap(Math.max(16, (uploadCount + stagedCommits.size()) * 2));
        for (int i = 0, n = stagedCommits.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = stagedCommits.get(i);
            if (!pu.ticket().replacesExistingSlot()) {
                newUploadParentMap.put(pu.ticket().tieredNodeKey(), pu.parentTieredKey());
            }
        }
        for (int i = 0; i < uploadCount; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            if (!pu.ticket().replacesExistingSlot() && !pu.preUploadOnly()) {
                newUploadParentMap.put(pu.ticket().tieredNodeKey(), pu.parentTieredKey());
            }
        }

        PrimitiveLongHashSet failedGroups = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet capacityFailedGroups = new PrimitiveLongHashSet(8);
        boolean sawFailedCap = applyResult.failedCapacityCount() > 0;
        boolean sawRetryNeeded = false;
        boolean stagedPreBatchFailed = false;

        for (int i = 0; i < uploadCount; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            byte outcome = applyResult.outcomeAt(i);
            if (pu.preUploadOnly()) {
                if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY) {
                    sawFailedCap = true;
                    sawRetryNeeded = true;
                    stagedPreBatchFailed = true;
                } else if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU) {
                    sawRetryNeeded = true;
                    stagedPreBatchFailed = true;
                }
                continue;
            }
            if (pu.ticket().replacesExistingSlot()) {
                if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
                    cache.registerResident(
                            pu.ticket(),
                            pu.parentTieredKey(),
                            pu.initialState(),
                            pu.zoomBoosted(),
                            pu.hiddenByL0());
                } else if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY) {
                    sawFailedCap = true;
                    sawRetryNeeded = true;
                } else if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU) {
                    sawRetryNeeded = true;
                }
                continue;
            }
            long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
            if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_FAILED_CAPACITY) {
                failedGroups.add(gRoot);
                capacityFailedGroups.add(gRoot);
                sawFailedCap = true;
                sawRetryNeeded = true;
            } else if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU) {
                failedGroups.add(gRoot);
                sawRetryNeeded = true;
            } else if ((outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY
                            || outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_SHED)
                    && pu.initialState()
                            == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                failedGroups.add(gRoot);
            }
        }

        // Atomic column rollback for staged multi-ny flips: if ANY vertical sibling root in the
        // staged column failed (even a fresh upload on another ny slice), fail ALL sibling roots
        // in that horizontal column before committing staged or fresh uploads so CPU/GPU stay in
        // lockstep and never mix LODs.
        if (!stagedCommits.isEmpty() && !failedGroups.isEmpty()) {
            propagateStagedColumnFailures(
                    stagedCommits,
                    plannedUploads,
                    newUploadParentMap,
                    failedGroups,
                    capacityFailedGroups);
        }

        // 2. Commit all SUCCEEDED groups (skipping EMPTY_GEOMETRY / EMPTY_SHED leaves -> 0 ghost
        // entries).
        PrimitiveLongHashSet succeededUploadKeys =
                handoffRetireKeySet != null
                        ? new PrimitiveLongHashSet(
                                Math.max(8, (uploadCount + stagedCommits.size()) * 2))
                        : null;
        boolean anyStagedCommitFailed =
                commitStagedUploadsOnOutcome(
                        stagedCommits, newUploadParentMap, failedGroups, succeededUploadKeys);
        for (int i = 0; i < uploadCount; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            if (pu.preUploadOnly()) {
                recordPreUploadOutcome(pu, applyResult.outcomeAt(i), stagedPreBatchFailed);
                continue;
            }
            if (pu.ticket().replacesExistingSlot()) {
                continue;
            }
            long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
            if (failedGroups.contains(gRoot)) {
                continue;
            }
            if (applyResult.outcomeAt(i) == HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
                cache.registerResident(
                        pu.ticket(),
                        pu.parentTieredKey(),
                        pu.initialState(),
                        pu.zoomBoosted(),
                        pu.hiddenByL0());
                if (succeededUploadKeys != null) {
                    succeededUploadKeys.add(pu.ticket().tieredNodeKey());
                }
            }
        }
        for (CutSetMaskSolver.PlannedReparent pr : plan.plannedReparents()) {
            long gRoot = resolveGroupRoot(pr.newParentTieredKey(), newUploadParentMap);
            if (!failedGroups.contains(gRoot)) {
                cache.reparentNode(pr.childTieredKey(), pr.newParentTieredKey());
            }
        }
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement()) {
                continue;
            }
            long gRoot = resolveGroupRoot(ph.tieredKey(), newUploadParentMap);
            if (!failedGroups.contains(gRoot) && cache.isResident(ph.tieredKey())) {
                applyPlannedHideToCache(ph);
            }
        }

        // 2.5. Commit conditional fallback L1_2M handoff retires strictly for replacement uploads
        // that succeeded.
        Set<Long> committedHandoffRetires = null;
        if (handoffRetireKeySet != null) {
            for (CutSetMaskSolver.PlannedHandoffRetire phr : plan.plannedHandoffRetires()) {
                long repKey = phr.replacementUploadKey();
                long gRoot = resolveGroupRoot(repKey, newUploadParentMap);
                if (!failedGroups.contains(gRoot) && succeededUploadKeys.contains(repKey)) {
                    cache.retireNode(phr.fallbackTieredKey(), plan.retireReadyFrame());
                    if (committedHandoffRetires == null) {
                        committedHandoffRetires = new LinkedHashSet<>();
                    }
                    committedHandoffRetires.add(phr.fallbackTieredKey());
                } else {
                    sawRetryNeeded = true;
                }
            }
        }

        // 3. Compensate FAILED groups: retire partial uploaded siblings & keep/unhide resident
        // parents.
        Set<Long> rollbackUnhides = new LinkedHashSet<>();
        Set<Long> rollbackRetires = new LinkedHashSet<>();
        collectStagedRollbackRetires(
                plannedUploads,
                stagedCommits,
                applyResult,
                newUploadParentMap,
                failedGroups,
                stagedPreBatchFailed,
                anyStagedCommitFailed,
                rollbackRetires);
        if (!failedGroups.isEmpty()) {
            for (int i = 0; i < uploadCount; i++) {
                CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
                if (pu.ticket().replacesExistingSlot() || pu.preUploadOnly()) {
                    continue;
                }
                long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
                if (!failedGroups.contains(gRoot)) {
                    continue;
                }
                if (applyResult.outcomeAt(i) == HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
                    rollbackRetires.add(pu.ticket().tieredNodeKey());
                }
                if (pu.urgentRdEdge()
                        && capacityFailedGroups.contains(gRoot)
                        && pu.parentTieredKey() != PyramidResidencyCache.NO_PARENT
                        && cache.isResident(pu.parentTieredKey())) {
                    retireOwningRootInCache(
                            pu.parentTieredKey(), plan.retireReadyFrame(), rollbackRetires);
                }
            }
            for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
                if (!ph.forRefinement() || !cache.isResident(ph.tieredKey())) {
                    continue;
                }
                long gRoot = resolveGroupRoot(ph.tieredKey(), newUploadParentMap);
                if (!failedGroups.contains(gRoot)) {
                    continue;
                }
                if (ph.urgentRdEdge() || ph.hadL0SkippedChild()) {
                    if (capacityFailedGroups.contains(gRoot)) {
                        retireOwningRootInCache(
                                ph.tieredKey(), plan.retireReadyFrame(), rollbackRetires);
                    } else {
                        // Transient MISSING_LRU on an L0-straddling split: hide ONLY the straddling
                        // parent
                        // (zero L0/LOD overlap) without nuking the owning 256 m L4 root and
                        // innocent siblings.
                        cache.markHidden(ph.tieredKey(), true);
                    }
                } else if (ph.wasActive() && !rollbackRetires.contains(ph.tieredKey())) {
                    rollbackUnhides.add(ph.tieredKey());
                    cache.markActive(ph.tieredKey());
                }
            }
        }

        boolean rolledBack = !rollbackUnhides.isEmpty() || !rollbackRetires.isEmpty();
        if (committedHandoffRetires != null && !committedHandoffRetires.isEmpty()) {
            rollbackRetires.addAll(committedHandoffRetires);
        }
        if (!rollbackUnhides.isEmpty() || !rollbackRetires.isEmpty()) {
            long[] unhideArr = toLongArray(rollbackUnhides);
            long[] retireArr = toLongArray(rollbackRetires);
            CutSetDelta followUpDelta =
                    new CutSetDelta(
                            frameIndex, worldEpoch, List.of(), EMPTY_LONGS, unhideArr, retireArr);
            arenaPort.applyDelta(followUpDelta);
        }
        int flags = 0;
        if (rolledBack) {
            flags |= OUTCOME_FLAG_ROLLBACK;
        }
        if (sawFailedCap) {
            flags |= OUTCOME_FLAG_FAILED_CAPACITY;
        }
        if (sawRetryNeeded) {
            flags |= OUTCOME_FLAG_RETRY_NEEDED;
        }
        return flags;
    }

    private boolean commitStagedUploadsOnOutcome(
            List<CutSetMaskSolver.PlannedUpload> stagedCommits,
            PrimitiveLongLongMap newUploadParentMap,
            PrimitiveLongHashSet failedGroups,
            PrimitiveLongHashSet succeededUploadKeys) {
        boolean anyFailed = false;
        for (int i = 0, n = stagedCommits.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = stagedCommits.get(i);
            long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
            if (failedGroups.contains(gRoot)) {
                anyFailed = true;
                continue;
            }
            cache.registerResident(
                    pu.ticket(),
                    pu.parentTieredKey(),
                    pu.initialState(),
                    pu.zoomBoosted(),
                    pu.hiddenByL0());
            if (succeededUploadKeys != null) {
                succeededUploadKeys.add(pu.ticket().tieredNodeKey());
            }
        }
        if (!stagedCommits.isEmpty() && !anyFailed) {
            pacingState.stagedUploader.clearAfterCommit();
        }
        return anyFailed;
    }

    private void recordPreUploadOutcome(
            CutSetMaskSolver.PlannedUpload pu, byte outcome, boolean stagedPreBatchFailed) {
        if (stagedPreBatchFailed) {
            return;
        }
        if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
            pacingState.stagedUploader.recordStagedUploaded(pu.ticket().tieredNodeKey());
        } else if (outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_GEOMETRY
                || outcome == HorizonArenaPort.ApplyResult.OUTCOME_EMPTY_SHED) {
            pacingState.stagedUploader.recordStagedEmpty(pu.ticket().tieredNodeKey());
        }
    }

    private void collectStagedRollbackRetires(
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            List<CutSetMaskSolver.PlannedUpload> stagedCommits,
            HorizonArenaPort.ApplyResult applyResult,
            PrimitiveLongLongMap newUploadParentMap,
            PrimitiveLongHashSet failedGroups,
            boolean stagedPreBatchFailed,
            boolean anyStagedCommitFailed,
            Set<Long> rollbackRetires) {
        if (stagedPreBatchFailed) {
            for (int i = 0, n = plannedUploads.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
                if (pu.preUploadOnly()
                        && applyResult.outcomeAt(i)
                                == HorizonArenaPort.ApplyResult.OUTCOME_UPLOADED) {
                    rollbackRetires.add(pu.ticket().tieredNodeKey());
                }
            }
            pacingState.stagedUploader.abortAndCollectRetires(rollbackRetires, cache);
        }
        if (anyStagedCommitFailed) {
            for (int i = 0, n = stagedCommits.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = stagedCommits.get(i);
                long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
                if (failedGroups.contains(gRoot)) {
                    rollbackRetires.add(pu.ticket().tieredNodeKey());
                }
            }
            pacingState.stagedUploader.abortAndCollectRetires(rollbackRetires, cache);
        }
    }

    private static void propagateStagedColumnFailures(
            List<CutSetMaskSolver.PlannedUpload> stagedCommits,
            List<CutSetMaskSolver.PlannedUpload> plannedUploads,
            PrimitiveLongLongMap newUploadParentMap,
            PrimitiveLongHashSet failedGroups,
            PrimitiveLongHashSet capacityFailedGroups) {
        PrimitiveLongHashSet stagedCols = new PrimitiveLongHashSet(4);
        for (int i = 0, n = stagedCommits.size(); i < n; i++) {
            long gRoot =
                    resolveGroupRoot(
                            stagedCommits.get(i).ticket().tieredNodeKey(), newUploadParentMap);
            stagedCols.add(horizontalGroupColumnKey(gRoot));
        }
        boolean anyColFailed = false;
        boolean anyCapFailed = false;
        for (int i = 0, n = plannedUploads.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            if (pu.preUploadOnly() || pu.ticket().replacesExistingSlot()) {
                continue;
            }
            long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
            if (failedGroups.contains(gRoot)
                    && stagedCols.contains(horizontalGroupColumnKey(gRoot))) {
                anyColFailed = true;
                if (capacityFailedGroups.contains(gRoot)) {
                    anyCapFailed = true;
                }
            }
        }
        if (!anyColFailed) {
            return;
        }
        for (int i = 0, n = stagedCommits.size(); i < n; i++) {
            long gRoot =
                    resolveGroupRoot(
                            stagedCommits.get(i).ticket().tieredNodeKey(), newUploadParentMap);
            failedGroups.add(gRoot);
            if (anyCapFailed) {
                capacityFailedGroups.add(gRoot);
            }
        }
        for (int i = 0, n = plannedUploads.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = plannedUploads.get(i);
            if (pu.preUploadOnly() || pu.ticket().replacesExistingSlot()) {
                continue;
            }
            long gRoot = resolveGroupRoot(pu.ticket().tieredNodeKey(), newUploadParentMap);
            if (stagedCols.contains(horizontalGroupColumnKey(gRoot))) {
                failedGroups.add(gRoot);
                if (anyCapFailed) {
                    capacityFailedGroups.add(gRoot);
                }
            }
        }
    }

    private static long horizontalGroupColumnKey(long tieredRootKey) {
        long canon = PackedNodeKey.stripTier(tieredRootKey);
        return PackedNodeKey.columnKey(
                PackedNodeKey.nodeShift(canon), PackedNodeKey.nx(canon), PackedNodeKey.nz(canon));
    }

    private static long resolveGroupRoot(long key, PrimitiveLongLongMap newUploadParentMap) {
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

    /**
     * Executes a {@code 0 B} allocation rollback when {@link HorizonArenaPort#applyDelta} reports
     * {@code failedCapacityCount > 0}: preserves all 0-B coarsen/evict/L0-hide transitions, retires
     * every newly-attempted upload key idempotently, and unhides any already-resident parent whose
     * refinement batch failed — keeping {@code 0} holes and {@code 0} overlaps at frame end.
     */
    private boolean executeZeroByteCapacityRollback(
            long frameIndex,
            CutSetMaskSolver.SolvePlan plan,
            PrimitiveLongHashSet handoffRetireKeySet) {
        // Commit the 0-B safe coarsen & L0-reconcile transitions first (never retiring deferred
        // handoff L1s).
        for (long uk : plan.plannedUnhides()) {
            cache.markActive(uk);
        }
        for (long rk : plan.plannedRetires()) {
            if (handoffRetireKeySet != null && handoffRetireKeySet.contains(rk)) {
                continue;
            }
            cache.retireNode(rk, plan.retireReadyFrame());
        }
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement()) {
                cache.markHidden(ph.tieredKey(), ph.hiddenByL0());
            }
        }

        // Roll back any net-new uploads and restore parents that were hidden solely for failed
        // refinements.
        Set<Long> rollbackUnhides = new LinkedHashSet<>();
        Set<Long> rollbackRetires = new LinkedHashSet<>();
        for (CutSetMaskSolver.PlannedUpload pu : plan.stagedCommitUploads()) {
            rollbackRetires.add(pu.ticket().tieredNodeKey());
        }
        if (pacingState.stagedUploader.hasActiveStage() || !plan.stagedCommitUploads().isEmpty()) {
            pacingState.stagedUploader.abortAndCollectRetires(rollbackRetires, cache);
        }
        for (CutSetMaskSolver.PlannedUpload pu : plan.plannedUploads()) {
            if (!pu.ticket().replacesExistingSlot()) {
                rollbackRetires.add(pu.ticket().tieredNodeKey());
                // If an urgent RD-edge fill failed on an already-resident split parent, retire its
                // owning root cleanly
                // so neither a hole nor an L0 overlap remains on this frame.
                if (pu.urgentRdEdge()
                        && pu.parentTieredKey() != PyramidResidencyCache.NO_PARENT
                        && cache.isResident(pu.parentTieredKey())) {
                    retireOwningRootInCache(
                            pu.parentTieredKey(), plan.retireReadyFrame(), rollbackRetires);
                }
            }
        }

        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement() || !cache.isResident(ph.tieredKey())) {
                continue;
            }
            if (ph.urgentRdEdge() || ph.hadL0SkippedChild()) {
                retireOwningRootInCache(ph.tieredKey(), plan.retireReadyFrame(), rollbackRetires);
            } else if (ph.wasActive() && !rollbackRetires.contains(ph.tieredKey())) {
                rollbackUnhides.add(ph.tieredKey());
                cache.markActive(ph.tieredKey());
            }
        }

        if (rollbackUnhides.isEmpty() && rollbackRetires.isEmpty()) {
            return false;
        }

        long[] unhideArr = toLongArray(rollbackUnhides);
        long[] retireArr = toLongArray(rollbackRetires);
        CutSetDelta rollbackDelta =
                new CutSetDelta(
                        frameIndex, worldEpoch, List.of(), EMPTY_LONGS, unhideArr, retireArr);
        arenaPort.applyDelta(rollbackDelta);
        return true;
    }

    private void retireOwningRootInCache(
            long nodeTieredKey, long retireReadyFrame, Set<Long> rollbackRetires) {
        PyramidResidencyCache.NodeEntry cur = cache.entry(nodeTieredKey);
        if (cur == null) {
            return;
        }
        while (cur.parentTieredKey != PyramidResidencyCache.NO_PARENT) {
            PyramidResidencyCache.NodeEntry p = cache.entry(cur.parentTieredKey);
            if (p == null) {
                break;
            }
            cur = p;
        }
        List<Long> desc = new ArrayList<>();
        cache.collectDescendants(cur.tieredKey, desc);
        for (long dk : desc) {
            if (cache.retireNode(dk, retireReadyFrame)) {
                rollbackRetires.add(dk);
            }
        }
        if (cache.retireNode(cur.tieredKey, retireReadyFrame)) {
            rollbackRetires.add(cur.tieredKey);
        }
    }

    private static long[] filterOutKeys(long[] keys, PrimitiveLongHashSet exclude) {
        if (keys.length == 0 || exclude == null || exclude.isEmpty()) {
            return keys;
        }
        int kept = 0;
        for (long k : keys) {
            if (!exclude.contains(k)) {
                kept++;
            }
        }
        if (kept == keys.length) {
            return keys;
        }
        if (kept == 0) {
            return EMPTY_LONGS;
        }
        long[] out = new long[kept];
        int idx = 0;
        for (long k : keys) {
            if (!exclude.contains(k)) {
                out[idx++] = k;
            }
        }
        return out;
    }

    private static long[] toLongArray(Set<Long> set) {
        if (set.isEmpty()) {
            return EMPTY_LONGS;
        }
        long[] out = new long[set.size()];
        int idx = 0;
        for (long v : set) {
            out[idx++] = v;
        }
        return out;
    }
}
