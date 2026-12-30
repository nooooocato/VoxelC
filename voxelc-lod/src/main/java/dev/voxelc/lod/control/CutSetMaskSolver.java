package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Pure stateless 1-Slice Nested Monotone cut-set solver ({@code Track L-1a FR-1..FR-3}).
 *
 * <p>Computes deterministic {@link CutSetDelta} batches targeting {@link HorizonArenaPort} while
 * guaranteeing:
 *
 * <ul>
 *   <li>Parent stays resident ({@code DORMANT_HIDDEN}) whenever any child is resident; coarsening
 *       is strictly a {@code 0 B} allocation visibility transition ({@code unhideKeys +
 *       retireKeys}).
 *   <li>Unified section-key precedence {@code L0 > L1f(1m) > L1(2m)} with {@code 64b+} {@code
 *       l0CpuEmptyMask} suppression ({@code 0} holes, {@code 0} overlaps, {@code 0} ghosts).
 *   <li>Memory-only {@code DERIVED} Clip-Derived Child synthesis via {@link
 *       ClipDerivedChildBuilder} for partial live-RD edges lacking native {@code L1} data.
 *   <li>Strict canonical key tier-stripping ({@link PackedNodeKey#stripTier(long)}) before every
 *       {@link PyramidDataSource} lookup.
 * </ul>
 */
public final class CutSetMaskSolver {

    private static final double ROOT_EVICT_HYSTERESIS_METERS = 32.0;
    static final double COARSEN_DISTANCE_HYSTERESIS_METERS = 24.0;

    private CutSetMaskSolver() {}

    /**
     * Planned cache mutation record so {@link NestedMonotoneResidencyController} can commit or roll
     * back cleanly.
     */
    record PlannedUpload(
            UploadTicket ticket,
            long parentTieredKey,
            PyramidResidencyCache.NodeResidencyState initialState,
            boolean zoomBoosted,
            boolean hiddenByL0,
            boolean urgentRdEdge,
            boolean preUploadOnly) {
        PlannedUpload(
                UploadTicket ticket,
                long parentTieredKey,
                PyramidResidencyCache.NodeResidencyState initialState,
                boolean zoomBoosted,
                boolean hiddenByL0,
                boolean urgentRdEdge) {
            this(
                    ticket,
                    parentTieredKey,
                    initialState,
                    zoomBoosted,
                    hiddenByL0,
                    urgentRdEdge,
                    false);
        }

        PlannedUpload asPreUploadOnly() {
            return new PlannedUpload(
                    ticket,
                    parentTieredKey,
                    initialState,
                    zoomBoosted,
                    hiddenByL0,
                    urgentRdEdge,
                    true);
        }
    }

    /** Planned hide/unhide transition record. */
    record PlannedHide(
            long tieredKey,
            boolean hiddenByL0,
            boolean forRefinement,
            boolean wasActive,
            boolean urgentRdEdge,
            boolean hadL0SkippedChild) {}

    /** Planned zero-VRAM, zero-quarantine in-place reparenting of an already-resident node. */
    record PlannedReparent(long childTieredKey, long newParentTieredKey) {}

    /** Conditional fallback {@code L1_2M} retirement gated on its replacement upload succeeding. */
    record PlannedHandoffRetire(long fallbackTieredKey, long replacementUploadKey) {}

    /**
     * Immutable solver output pairing the emitted {@link CutSetDelta} with cache commit/rollback
     * metadata.
     */
    public record SolvePlan(
            CutSetDelta delta,
            List<PlannedUpload> plannedUploads,
            List<PlannedUpload> stagedCommitUploads,
            List<PlannedHide> plannedHides,
            List<PlannedReparent> plannedReparents,
            List<PlannedHandoffRetire> plannedHandoffRetires,
            long[] plannedUnhides,
            long[] plannedRetires,
            long retireReadyFrame,
            int coarsenCount,
            int derivedChildrenSynthesized,
            int l0SuppressedCount,
            int l0UnhiddenCount,
            boolean hasPendingWork) {
        /**
         * Backwards-compatible 13-arg constructor defaulting {@code stagedCommitUploads =
         * List.of()}.
         */
        public SolvePlan(
                CutSetDelta delta,
                List<PlannedUpload> plannedUploads,
                List<PlannedHide> plannedHides,
                List<PlannedReparent> plannedReparents,
                List<PlannedHandoffRetire> plannedHandoffRetires,
                long[] plannedUnhides,
                long[] plannedRetires,
                long retireReadyFrame,
                int coarsenCount,
                int derivedChildrenSynthesized,
                int l0SuppressedCount,
                int l0UnhiddenCount,
                boolean hasPendingWork) {
            this(
                    delta,
                    plannedUploads,
                    List.of(),
                    plannedHides,
                    plannedReparents,
                    plannedHandoffRetires,
                    plannedUnhides,
                    plannedRetires,
                    retireReadyFrame,
                    coarsenCount,
                    derivedChildrenSynthesized,
                    l0SuppressedCount,
                    l0UnhiddenCount,
                    hasPendingWork);
        }

        /**
         * Backwards-compatible 12-arg constructor defaulting {@code plannedHandoffRetires =
         * List.of()}.
         */
        public SolvePlan(
                CutSetDelta delta,
                List<PlannedUpload> plannedUploads,
                List<PlannedHide> plannedHides,
                List<PlannedReparent> plannedReparents,
                long[] plannedUnhides,
                long[] plannedRetires,
                long retireReadyFrame,
                int coarsenCount,
                int derivedChildrenSynthesized,
                int l0SuppressedCount,
                int l0UnhiddenCount,
                boolean hasPendingWork) {
            this(
                    delta,
                    plannedUploads,
                    List.of(),
                    plannedHides,
                    plannedReparents,
                    List.of(),
                    plannedUnhides,
                    plannedRetires,
                    retireReadyFrame,
                    coarsenCount,
                    derivedChildrenSynthesized,
                    l0SuppressedCount,
                    l0UnhiddenCount,
                    hasPendingWork);
        }

        /**
         * Backwards-compatible 11-arg constructor defaulting reparents and handoff retires to
         * empty.
         */
        public SolvePlan(
                CutSetDelta delta,
                List<PlannedUpload> plannedUploads,
                List<PlannedHide> plannedHides,
                long[] plannedUnhides,
                long[] plannedRetires,
                long retireReadyFrame,
                int coarsenCount,
                int derivedChildrenSynthesized,
                int l0SuppressedCount,
                int l0UnhiddenCount,
                boolean hasPendingWork) {
            this(
                    delta,
                    plannedUploads,
                    List.of(),
                    plannedHides,
                    List.of(),
                    List.of(),
                    plannedUnhides,
                    plannedRetires,
                    retireReadyFrame,
                    coarsenCount,
                    derivedChildrenSynthesized,
                    l0SuppressedCount,
                    l0UnhiddenCount,
                    hasPendingWork);
        }
    }

    record CoarsenCandidate(
            PyramidResidencyCache.NodeEntry parent,
            double distMeters,
            int descendantCount,
            boolean zoomBoosted,
            boolean distanceEligible) {}

    record CoarsenColumnGroup(
            List<CoarsenCandidate> members,
            boolean distanceEligible,
            int nodeShift,
            double maxDistMeters,
            boolean anyZoomBoosted) {}

    record RefineCandidate(
            PyramidResidencyCache.NodeEntry node,
            LodDesiredField.DesiredNodeResult desired,
            boolean fine1mUpgrade) {}

    record RefineColumnGroup(
            List<RefineCandidate> members,
            boolean fine1mUpgrade,
            boolean anyZoomBoosted,
            double minDistMeters) {}

    record ChildTicketOutcome(UploadTicket ticket, boolean emptyAirSkip, boolean unavailable) {
        static final ChildTicketOutcome EMPTY_AIR = new ChildTicketOutcome(null, true, false);
        static final ChildTicketOutcome UNAVAILABLE = new ChildTicketOutcome(null, false, true);

        static ChildTicketOutcome ready(UploadTicket ticket) {
            return new ChildTicketOutcome(ticket, false, false);
        }
    }

    /** Solves one frame's batched nested-monotone residency transitions. */
    public static SolvePlan solve(
            long frameIndex,
            long worldEpoch,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            int physicalSlotHeadroom,
            int quarantineFrames,
            List<UploadTicket> cowReplacementTickets) {
        return solve(
                frameIndex,
                worldEpoch,
                cache,
                camera,
                l0Mask,
                dataSource,
                directive,
                physicalSlotHeadroom,
                quarantineFrames,
                cowReplacementTickets,
                false);
    }

    /**
     * Solves one frame's batched nested-monotone residency transitions, optionally scanning for
     * newly baked data.
     */
    public static SolvePlan solve(
            long frameIndex,
            long worldEpoch,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            int physicalSlotHeadroom,
            int quarantineFrames,
            List<UploadTicket> cowReplacementTickets,
            boolean dataRevisionChanged) {
        return solve(
                frameIndex,
                worldEpoch,
                cache,
                camera,
                l0Mask,
                dataSource,
                directive,
                physicalSlotHeadroom,
                quarantineFrames,
                cowReplacementTickets,
                dataRevisionChanged,
                null,
                null);
    }

    /**
     * Solves one frame's batched nested-monotone residency transitions using an incremental {@link
     * RootHorizonGridScanner}.
     */
    static SolvePlan solve(
            long frameIndex,
            long worldEpoch,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            ColumnEmptyMaskView l0Mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            int physicalSlotHeadroom,
            int quarantineFrames,
            List<UploadTicket> cowReplacementTickets,
            boolean dataRevisionChanged,
            RootHorizonGridScanner rootScanner,
            CutSetSolverPacingState pacing) {
        Objects.requireNonNull(cache, "cache");
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(directive, "directive");
        long solveStartNanos = pacing != null ? System.nanoTime() : 0L;
        long solveDeadlineNanos =
                pacing != null ? pacing.computeSolveDeadlineNanos(solveStartNanos) : 0L;
        if (pacing != null) {
            pacing.updateFrameMotion(frameIndex, camera);
        }
        long dataRev = dataSource.dataRevision();
        long readableVer = dataSource.readableDataVersion();
        ColumnEmptyMaskView mask = l0Mask != null ? l0Mask : ColumnEmptyMaskView.EMPTY;
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);

        List<UploadTicket> uploads = new ArrayList<>();
        List<PlannedUpload> plannedUploads = new ArrayList<>();
        List<PlannedUpload> stagedCommitUploads = new ArrayList<>(0);
        List<PlannedHide> plannedHides = new ArrayList<>();
        List<PlannedReparent> plannedReparents = new ArrayList<>();
        List<PlannedHandoffRetire> plannedHandoffRetires = new ArrayList<>();
        PrimitiveLongHashSet hideSet =
                pacing != null ? pacing.acquireHideSet() : new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet unhideSet =
                pacing != null ? pacing.acquireUnhideSet() : new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet retireSet =
                pacing != null ? pacing.acquireRetireSet() : new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet uploadedKeySet =
                pacing != null ? pacing.acquireUploadedKeySet() : new PrimitiveLongHashSet(4);

        long retireReadyFrame = frameIndex + Math.max(1, quarantineFrames);
        double horizonMeters = camera.horizonRadiusChunks() * 16.0;
        double evictHorizonMeters = horizonMeters + ROOT_EVICT_HYSTERESIS_METERS;
        int[] stats = new int[4]; // [coarsenCount, derivedCount, l0Suppressed, l0Unhidden]
        boolean[] pendingWork = {false};

        // Phase 1: Out-of-horizon root eviction & expired/overlapped fallback L1 retirement.
        PrimitiveLongList primDescScratch =
                pacing != null ? pacing.acquirePrimDescScratch() : new PrimitiveLongList();
        LodDesiredField.MutableDesiredNodeResult desiredScratch =
                new LodDesiredField.MutableDesiredNodeResult();
        boolean hasFallbackL1Roots =
                CutSetTreeQueries.evictOutOfHorizonRoots(
                        cache,
                        camera,
                        radii,
                        dataSource,
                        directive,
                        evictHorizonMeters,
                        pacing,
                        retireSet);
        if (!retireSet.isEmpty() && rootScanner != null) {
            rootScanner.invalidate();
        }
        if (pacing != null) {
            pacing.stagedUploader.beginSolveFrame(
                    frameIndex,
                    directive.admissionPaused() || directive.targetRetireSlots() > 0,
                    pacing.cruiseSolverPhase(),
                    retireSet,
                    cache);
        }

        // Phase 2: Immediate L0 & l0CpuEmptyMask precedence reconciliation (0 B hides/unhides)
        // plus discovery of partial-L0 straddling nodes and newly-vacated/newly-baked sub-cells.
        List<PyramidResidencyCache.NodeEntry> urgentSplitNodes = new ArrayList<>();
        List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0 = new ArrayList<>();
        if (pacing == null
                || !pacing.canSkipL0Reconcile(
                        mask,
                        cache.mutationVersion(),
                        readableVer,
                        dataRevisionChanged,
                        !retireSet.isEmpty())) {
            CutSetTreeQueries.reconcileL0Precedence(
                    cache,
                    mask,
                    dataSource,
                    readableVer,
                    dataRevisionChanged,
                    pacing,
                    solveDeadlineNanos,
                    retireSet,
                    hideSet,
                    unhideSet,
                    plannedHides,
                    urgentSplitNodes,
                    parentsWithVacatedL0,
                    stats,
                    pendingWork);
        }
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        if (rootShift > 0 && hasFallbackL1Roots) {
            collectDormantAncestorsForOrphanFallbacks(
                    cache, dataSource, rootShift, retireSet, parentsWithVacatedL0, pendingWork);
        }

        // Phase 3: 0 B Coarsening (distance-based, zoom-exit, vacated-L0 full-coarsen, and
        // pressure-driven).
        List<PyramidResidencyCache.NodeEntry> remainingVacatedParents = new ArrayList<>();
        int zoomExtraCount =
                runZeroByteCoarsening(
                        cache,
                        camera,
                        radii,
                        mask,
                        dataSource,
                        directive,
                        pacing,
                        solveDeadlineNanos,
                        parentsWithVacatedL0,
                        remainingVacatedParents,
                        primDescScratch,
                        desiredScratch,
                        retireSet,
                        unhideSet,
                        hideSet,
                        plannedHides,
                        stats,
                        pendingWork);

        // Phase 4: Pass-through COW halo re-bake, DERIVED->NATIVE upgrades, and re-rolled
        // super-node COW refreshes.
        CutSetCowReplacementPlanner.passThroughCowReplacements(
                cowReplacementTickets,
                cache,
                retireSet,
                unhideSet,
                hideSet,
                uploads,
                plannedUploads);
        int maxDerivedUpgrades =
                pacing != null
                        ? pacing.maxDerivedUpgradesPerFrame(
                                CutSetCowReplacementPlanner.MAX_UPGRADES_PER_FRAME)
                        : CutSetCowReplacementPlanner.MAX_UPGRADES_PER_FRAME;
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                frameIndex,
                cache,
                dataSource,
                readableVer,
                dataRevisionChanged,
                pacing,
                solveDeadlineNanos,
                maxDerivedUpgrades,
                retireSet,
                unhideSet,
                hideSet,
                plannedHides,
                uploads,
                plannedUploads,
                pendingWork);
        CutSetCowReplacementPlanner.refreshUpdatedSuperNodesInPlace(
                frameIndex,
                cache,
                dataSource,
                dataRev,
                readableVer,
                dataRevisionChanged,
                pacing,
                retireSet,
                unhideSet,
                hideSet,
                uploads,
                plannedUploads,
                uploadedKeySet,
                pendingWork);
        // Phase 5: Urgent RD-edge splits & missing-sibling fills.
        int physicalBudget = Math.max(0, physicalSlotHeadroom);
        int pacedBudget =
                directive.admissionPaused()
                        ? 0
                        : Math.min(directive.maxNewAdmissionSlots(), physicalBudget);
        int usedUrgent =
                processUrgentRdEdgeUpdates(
                        frameIndex,
                        cache,
                        camera,
                        radii,
                        mask,
                        dataSource,
                        directive,
                        desiredScratch,
                        physicalBudget,
                        remainingVacatedParents,
                        urgentSplitNodes,
                        uploads,
                        plannedUploads,
                        plannedReparents,
                        plannedHandoffRetires,
                        uploadedKeySet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet,
                        stats,
                        pendingWork);
        if (usedUrgent > 0 && pacing != null) {
            pacing.markCoarsenDirtyAfterUrgentBackfill();
        }
        pacedBudget = Math.max(0, pacedBudget - usedUrgent);
        if (pacing != null) {
            pacedBudget =
                    pacing.capWarmPhase6Budget(
                            pacedBudget, solveDeadlineNanos, camera.zoomActive(), uploads.size());
        }
        int remainingPhysical = Math.max(0, physicalBudget - usedUrgent);

        // Phase 6: Paced new root admissions & top-down refinements (strictly gated by
        // !admissionPaused & pacedBudget).
        // Cap Phase 6 atomic bursts strictly below the 0.85 pause watermark (0.83 safety ceiling)
        // so a single
        // straddling-root bootstrap or multi-slice refinement cannot bypass
        // DualWatermarkPressureController's
        // post-unlatch ramp and trigger an immediate P_admit >= 0.85 bang-bang re-latch.
        double safeHeadroomFrac = Math.max(0.0, 0.83 - directive.pAdmit());
        double totalHeadroomFrac = Math.max(1e-6, 1.0 - directive.pAdmit());
        int safePauseBoundedCap =
                (int) Math.floor(physicalBudget * (safeHeadroomFrac / totalHeadroomFrac));
        int phase6Physical =
                Math.min(remainingPhysical, Math.max(pacedBudget, safePauseBoundedCap));
        boolean hadPhase6RootUploads = false;
        List<Long> missingFallbackRoots = new ArrayList<>(8);
        boolean[] rootPending = {false};
        boolean skeletonEstablished = cache.activeSuperEntries().size() >= 16;
        if (!directive.admissionPaused() && pacedBudget > 0) {
            int beforeRoots = uploads.size();
            int rootBudget =
                    (skeletonEstablished && (pacing == null || !pacing.isFastFlightActive()))
                            ? Math.max(1, pacedBudget >>> 1)
                            : pacedBudget;
            int rootRem =
                    admitNewInHorizonRoots(
                            frameIndex,
                            camera,
                            radii,
                            mask,
                            dataSource,
                            dataRevisionChanged,
                            cache,
                            rootScanner,
                            pacing,
                            solveDeadlineNanos,
                            rootBudget,
                            phase6Physical,
                            missingFallbackRoots,
                            rootPending,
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
            int addedRoots = uploads.size() - beforeRoots;
            pacedBudget = Math.max(0, pacedBudget - (rootBudget - rootRem));
            hadPhase6RootUploads = addedRoots > 0;
            phase6Physical = Math.max(0, phase6Physical - addedRoots);
            if (rootPending[0]) {
                pendingWork[0] = true;
            }
        }
        boolean skeletonBootstrapPending =
                rootPending[0] && hadPhase6RootUploads && !skeletonEstablished;
        boolean rootStageBusyThisFrame =
                pacing != null && pacing.stagedUploader.isRootStageActive() && hadPhase6RootUploads;
        if (directive.allowRefinement()
                && pacedBudget > 0
                && !skeletonBootstrapPending
                && !rootStageBusyThisFrame) {
            int beforeRefine = uploads.size();
            admitPacedRefinements(
                    frameIndex,
                    camera,
                    radii,
                    mask,
                    dataSource,
                    readableVer,
                    dataRevisionChanged,
                    cache,
                    directive,
                    pacing,
                    solveStartNanos,
                    solveDeadlineNanos,
                    hadPhase6RootUploads,
                    pacedBudget,
                    phase6Physical,
                    zoomExtraCount,
                    hasFallbackL1Roots,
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
                    stats,
                    pendingWork);
            pacedBudget = Math.max(0, pacedBudget - (uploads.size() - beforeRefine));
        }

        if (!directive.admissionPaused()
                && (pacing == null || !pacing.stagedUploader.hasActiveStage())) {
            RootHorizonGridScanner.admitDeferredFallbackLod1Roots(
                    rootScanner,
                    missingFallbackRoots,
                    rootShift,
                    frameIndex,
                    camera,
                    radii,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    pacing,
                    solveDeadlineNanos,
                    pacedBudget,
                    uploads,
                    plannedUploads,
                    stagedCommitUploads,
                    uploadedKeySet,
                    hideSet,
                    unhideSet,
                    retireSet,
                    rootPending,
                    pendingWork);
        } else if (!directive.admissionPaused() && rootScanner != null) {
            boolean complete = !rootPending[0] && missingFallbackRoots.isEmpty();
            if (!complete) {
                pendingWork[0] = true;
            }
            rootScanner.finishRootAdmissionPass(complete);
        }

        if (pacing != null) {
            pacing.stagedUploader.finishSolveFrame(
                    frameIndex, pacing.cruiseSolverPhase(), retireSet, cache);
        }
        CutSetCowReplacementPlanner.pruneUploadsUnderRetiredAncestors(
                uploads,
                plannedUploads,
                stagedCommitUploads,
                plannedReparents,
                hideSet,
                unhideSet,
                plannedHides,
                retireSet);
        CutSetCowReplacementPlanner.pruneOrphanedHandoffRetires(
                uploads, stagedCommitUploads, plannedHandoffRetires, retireSet);

        long[] hideKeys = hideSet.toArray();
        long[] unhideKeys = unhideSet.toArray();
        long[] retireKeys = retireSet.toArray();
        CutSetDelta delta =
                (uploads.isEmpty()
                                && hideKeys.length == 0
                                && unhideKeys.length == 0
                                && retireKeys.length == 0)
                        ? CutSetDelta.EMPTY
                        : new CutSetDelta(
                                frameIndex, worldEpoch, uploads, hideKeys, unhideKeys, retireKeys);

        return new SolvePlan(
                delta,
                plannedUploads.isEmpty() ? List.of() : Collections.unmodifiableList(plannedUploads),
                stagedCommitUploads.isEmpty()
                        ? List.of()
                        : Collections.unmodifiableList(stagedCommitUploads),
                plannedHides.isEmpty() ? List.of() : Collections.unmodifiableList(plannedHides),
                plannedReparents.isEmpty()
                        ? List.of()
                        : Collections.unmodifiableList(plannedReparents),
                plannedHandoffRetires.isEmpty()
                        ? List.of()
                        : Collections.unmodifiableList(plannedHandoffRetires),
                unhideKeys,
                retireKeys,
                retireReadyFrame,
                stats[0],
                stats[1],
                stats[2],
                stats[3],
                pendingWork[0]);
    }

    private static int runZeroByteCoarsening(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            List<PyramidResidencyCache.NodeEntry> remainingVacatedParents,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides,
            int[] stats,
            boolean[] pendingWork) {
        int pressureRetireNeeded = directive.targetRetireSlots();
        int retiredByCoarsen = 0;

        for (PyramidResidencyCache.NodeEntry parent : parentsWithVacatedL0) {
            if (retireSet.contains(parent.tieredKey)) {
                continue;
            }
            L0Coverage cov = classifyL0Coverage(parent.canonicalKey, mask, dataSource);
            if (cov == L0Coverage.NONE) {
                evaluateWithDataInto(
                        camera, radii, parent.canonicalKey, dataSource, desiredScratch);
                boolean coversChildren =
                        pressureRetireNeeded > 0
                                || CutSetFallbackHandoffPlanner
                                        .superNodeCoversAllResidentChildrenForCoarsen(
                                                parent, cache, dataSource, retireSet, descScratch);
                if (coversChildren
                        && !CutSetColumnAtomicityPlanner.hasRefinedSiblingInColumn(
                                parent, camera, cache, retireSet, unhideSet)
                        && (directive.admissionPaused()
                                || desiredScratch.desiredLod >= parent.lodLevel
                                || pressureRetireNeeded > 0)) {
                    int freed =
                            coarsenParent(
                                    parent,
                                    cache,
                                    descScratch,
                                    retireSet,
                                    unhideSet,
                                    hideSet,
                                    plannedHides);
                    if (freed > 0) {
                        retiredByCoarsen += freed;
                        stats[0]++;
                        continue;
                    }
                }
            }
            remainingVacatedParents.add(parent);
        }

        int zoomExtraCount = cache.activeZoomExtraSlots();
        boolean hasZoomCleanup =
                zoomExtraCount > 0
                        && (!camera.zoomActive()
                                || zoomExtraCount > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS);
        if (pacing != null
                && !pacing.shouldRunFullCoarsenSweep(
                        camera,
                        radii,
                        directive,
                        hasZoomCleanup,
                        dataSource.readableDataVersion())) {
            if (pacing.hasPendingCoarsenWork(camera, radii)) {
                pendingWork[0] = true;
            }
            return zoomExtraCount;
        }
        List<CoarsenColumnGroup> coarsenGroups =
                CutSetTreeQueries.groupCoarsenCandidatesByColumn(
                        CutSetTreeQueries.collectCoarsenCandidates(
                                cache,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                directive,
                                pacing,
                                solveDeadlineNanos,
                                descScratch,
                                desiredScratch,
                                retireSet,
                                unhideSet,
                                pendingWork));

        int maxCoarsenOps =
                pacing != null
                        ? pacing.maxCoarsenOps(pressureRetireNeeded)
                        : Math.max(64, pressureRetireNeeded + 64);
        long commitBudgetNs =
                pacing != null
                        ? (solveDeadlineNanos > 0L
                                ? pacing.remainingPhaseBudgetNanos(
                                        solveDeadlineNanos, pacing.coarsenCommitBudgetNanos())
                                : pacing.coarsenCommitBudgetNanos())
                        : 0L;
        long commitStartNs = commitBudgetNs > 0L ? System.nanoTime() : 0L;
        int coarsenOps = 0;
        boolean coarsenTruncated = false;
        for (CoarsenColumnGroup group : coarsenGroups) {
            boolean overZoomCap =
                    group.anyZoomBoosted()
                            && (!camera.zoomActive()
                                    || zoomExtraCount > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS);
            boolean needPressure = retiredByCoarsen < pressureRetireNeeded;
            if (!group.distanceEligible() && !overZoomCap && !needPressure) {
                continue;
            }
            if (!CutSetColumnAtomicityPlanner.isCoarsenColumnGroupComplete(
                    group, camera, cache, retireSet, unhideSet)) {
                if (group.distanceEligible()
                        && pacing != null
                        && pacing.dormantCoarsenRemainingInCycle() > 0) {
                    pendingWork[0] = true;
                }
                continue;
            }
            if (retiredByCoarsen >= pressureRetireNeeded
                    && (coarsenOps >= maxCoarsenOps
                            || (coarsenOps > 0
                                    && (commitBudgetNs < 0L
                                            || (commitBudgetNs > 0L
                                                    && (System.nanoTime() - commitStartNs)
                                                            >= commitBudgetNs))))) {
                if (coarsenOps < maxCoarsenOps && pacing != null) {
                    pacing.recordSoftBudgetDeferral();
                }
                pendingWork[0] = true;
                coarsenTruncated = true;
                break;
            }
            int groupFreed = 0;
            for (CoarsenCandidate cand : group.members()) {
                if (retireSet.contains(cand.parent().tieredKey)
                        || (!hasNonRetiredChild(cand.parent(), retireSet)
                                && !cand.parent().hiddenEmptyRefined)) {
                    continue;
                }
                int freed =
                        coarsenParent(
                                cand.parent(),
                                cache,
                                descScratch,
                                retireSet,
                                unhideSet,
                                hideSet,
                                plannedHides);
                if (freed > 0) {
                    groupFreed += freed;
                    retiredByCoarsen += freed;
                    if (cand.zoomBoosted()) {
                        zoomExtraCount = Math.max(0, zoomExtraCount - freed);
                    }
                    stats[0]++;
                    coarsenOps++;
                }
            }
            if (groupFreed > 0
                    && !group.distanceEligible()
                    && !overZoomCap
                    && retiredByCoarsen >= pressureRetireNeeded) {
                break;
            }
        }
        if (pacing != null) {
            boolean needsFollowup = coarsenTruncated || coarsenOps > 0;
            if (needsFollowup
                    || pacing.dormantCoarsenRemainingInCycle() > 0
                    || (pacing.coarsenRemainingInCycle() > 0 && !pacing.isFastFlightActive())) {
                pendingWork[0] = true;
            }
            pacing.recordCoarsenSweep(camera, radii, needsFollowup);
        }
        return zoomExtraCount;
    }

    private static int processUrgentRdEdgeUpdates(
            long frameIndex,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            int physicalBudget,
            List<PyramidResidencyCache.NodeEntry> remainingVacatedParents,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedReparent> plannedReparents,
            List<PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        int remaining = physicalBudget;
        int totalUsed = 0;
        for (PyramidResidencyCache.NodeEntry parent : remainingVacatedParents) {
            if (retireSet.contains(parent.tieredKey) || unhideSet.contains(parent.tieredKey)) {
                continue;
            }
            boolean coarsenEligible =
                    CutSetTreeQueries.isVacatedParentCoarsenEligible(
                            parent, camera, radii, dataSource, directive, desiredScratch);
            int used =
                    CutSetUrgentSplitPlanner.fillMissingSubCells(
                            parent,
                            !coarsenEligible,
                            frameIndex,
                            camera,
                            radii,
                            cache,
                            mask,
                            dataSource,
                            remaining,
                            uploads,
                            plannedUploads,
                            plannedReparents,
                            plannedHandoffRetires,
                            uploadedKeySet,
                            hideSet,
                            unhideSet,
                            plannedHides,
                            retireSet,
                            stats,
                            pendingWork);
            if (used < 0) {
                L0Coverage cov = classifyL0Coverage(parent.canonicalKey, mask, dataSource);
                if (cov == L0Coverage.NONE
                        && coarsenEligible
                        && !CutSetColumnAtomicityPlanner.hasRefinedSiblingInColumn(
                                parent, camera, cache, retireSet, unhideSet)
                        && CutSetFallbackHandoffPlanner
                                .superNodeCoversAllResidentChildrenForCoarsen(
                                        parent,
                                        cache,
                                        dataSource,
                                        retireSet,
                                        new PrimitiveLongList())
                        && coarsenParent(
                                        parent,
                                        cache,
                                        new PrimitiveLongList(),
                                        retireSet,
                                        unhideSet,
                                        hideSet,
                                        plannedHides)
                                > 0) {
                    stats[0]++;
                } else {
                    // Never panic-coarsen a close-range L4/L3/L2 parent back to coarse ACTIVE when
                    // desiredLod < lodLevel:
                    // keep surviving fine children visible and retry the quarantined/missing
                    // sub-column next frame.
                    pendingWork[0] = true;
                }
            } else {
                remaining = Math.max(0, remaining - used);
                totalUsed += used;
            }
        }
        int splitUsed =
                CutSetUrgentSplitPlanner.splitStraddlingColumnsAtomic(
                        urgentSplitNodes,
                        frameIndex,
                        camera,
                        radii,
                        cache,
                        mask,
                        dataSource,
                        remaining,
                        uploads,
                        plannedUploads,
                        plannedReparents,
                        plannedHandoffRetires,
                        uploadedKeySet,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet,
                        stats,
                        pendingWork);
        totalUsed += splitUsed;
        return totalUsed;
    }

    private static int admitNewInHorizonRoots(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            RootHorizonGridScanner rootScanner,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int budget,
            int physicalBudget,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] rootPending,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedUpload> stagedCommitUploads,
            List<PlannedReparent> plannedReparents,
            List<PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats) {
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        ResidencyTier rootTier = rootShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int rootExtSec = 1 << rootShift;

        List<RootHorizonGridScanner.RootCandidate> candidates = new ArrayList<>();
        if (rootScanner != null) {
            rootScanner.scanCandidates(
                    rootShift,
                    rootTier,
                    rootExtSec,
                    camera,
                    radii,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    rootPending);
        } else {
            RootHorizonGridScanner.scanCandidatesStateless(
                    rootShift,
                    rootTier,
                    rootExtSec,
                    camera,
                    radii,
                    mask,
                    dataSource,
                    dataRevisionChanged,
                    cache,
                    uploadedKeySet,
                    retireSet,
                    candidates,
                    missingRootBlocksForL1Fallback,
                    rootPending);
        }

        int remaining =
                CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                        candidates,
                        rootShift,
                        rootTier,
                        camera.maxActiveLod(),
                        frameIndex,
                        camera,
                        radii,
                        mask,
                        dataSource,
                        cache,
                        pacing,
                        solveDeadlineNanos,
                        budget,
                        physicalBudget,
                        rootPending,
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

        if (rootScanner != null && remaining > 0 && rootScanner.hasPendingRemovedColumns(mask)) {
            if (pacing != null && pacing.stagedUploader.hasActiveStage()) {
                rootPending[0] = true;
            } else {
                remaining =
                        rootScanner.admitPriorityHandoffLod1Roots(
                                rootShift,
                                frameIndex,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                cache,
                                remaining,
                                uploads,
                                plannedUploads,
                                stagedCommitUploads,
                                uploadedKeySet,
                                hideSet,
                                unhideSet,
                                retireSet,
                                rootPending);
            }
        }
        return remaining;
    }

    private static void admitPacedRefinements(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            long readableVer,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long solveStartNanos,
            long solveDeadlineNanos,
            boolean hadPhase6RootUploads,
            int budget,
            int physicalBudget,
            int currentZoomExtra,
            boolean hasFallbackL1Roots,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedUpload> stagedCommitUploads,
            List<PlannedReparent> plannedReparents,
            List<PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        boolean fastFlight = pacing != null && pacing.isFastFlightBudgetOverrideActive();
        if (pacing != null) {
            if (!pacing.shouldRunPacedRefineSweep(
                    camera,
                    radii,
                    cache.mutationVersion(),
                    readableVer,
                    dataRevisionChanged,
                    hadPhase6RootUploads)) {
                return;
            }
            if (pacing.shouldDeferRefineForCruisePhaseOrBudget(
                    camera.zoomActive(),
                    hadPhase6RootUploads,
                    uploads.size(),
                    solveStartNanos,
                    solveDeadlineNanos)) {
                pendingWork[0] = true;
                return;
            }
        }
        int remFine1m =
                pacing != null
                        ? pacing.warmFine1mUploadCap(solveDeadlineNanos, camera.zoomActive())
                        : Integer.MAX_VALUE;
        int warmStageCap =
                StagedAtomicColumnUploader.warmStageUploadCap(solveDeadlineNanos, pacing);
        List<RefineColumnGroup> groups = null;
        boolean skippedFullRefineScan = false;
        if (pacing != null
                && pacing.stagedUploader.isRefineStageActive()
                && warmStageCap < Integer.MAX_VALUE) {
            groups =
                    pacing.stagedUploader.prioritizeOrInjectActiveRefineStage(
                            List.of(),
                            camera,
                            radii,
                            dataSource,
                            readableVer,
                            cache,
                            retireSet,
                            hideSet);
            skippedFullRefineScan = groups != null && !groups.isEmpty();
        }
        if (groups == null || groups.isEmpty()) {
            List<RefineCandidate> candidates =
                    CutSetTreeQueries.collectRefineCandidates(
                            cache,
                            camera,
                            radii,
                            dataSource,
                            readableVer,
                            pacing,
                            solveDeadlineNanos,
                            remFine1m,
                            retireSet,
                            hideSet);
            groups = CutSetTreeQueries.groupRefineCandidatesByColumn(candidates);
            if (pacing != null) {
                groups =
                        pacing.stagedUploader.prioritizeOrInjectActiveRefineStage(
                                groups,
                                camera,
                                radii,
                                dataSource,
                                readableVer,
                                cache,
                                retireSet,
                                hideSet);
            }
        }
        int[] counters = {budget, physicalBudget, currentZoomExtra, 0, 0};
        boolean[] refinePending = {false};
        boolean[] refineAsyncLoadPending = {false};
        boolean immediateBacklog = false;
        int beforeRefineUploads = uploads.size();
        long commitBudgetNs =
                (pacing != null && !(solveDeadlineNanos == 0L && camera.zoomActive()))
                        ? pacing.effectiveRefineCommitBudgetNanos(solveDeadlineNanos, fastFlight)
                        : 0L;
        long commitStartNs = commitBudgetNs != 0L ? System.nanoTime() : 0L;
        for (RefineColumnGroup group : groups) {
            if (counters[0] <= 0
                    || (warmStageCap < Integer.MAX_VALUE && uploads.size() >= warmStageCap)) {
                refinePending[0] = true;
                immediateBacklog = true;
                break;
            }
            if (group.fine1mUpgrade()
                    && (remFine1m <= 0
                            || (solveDeadlineNanos > 0L
                                    && System.nanoTime() >= solveDeadlineNanos))) {
                if (pacing != null) {
                    pacing.recordSoftBudgetDeferral();
                }
                refinePending[0] = true;
                immediateBacklog = true;
                break;
            }
            if (pacing != null
                    && pacing.shouldStopRefineCommit(
                            commitBudgetNs, commitStartNs, counters[3], camera.zoomActive())) {
                pacing.recordSoftBudgetDeferral();
                refinePending[0] = true;
                immediateBacklog = true;
                break;
            }
            int preGroupUploads = uploads.size();
            tryCommitRefineColumnGroup(
                    group,
                    frameIndex,
                    camera,
                    radii,
                    mask,
                    dataSource,
                    cache,
                    directive,
                    pacing,
                    solveDeadlineNanos,
                    counters,
                    hasFallbackL1Roots,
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
                    stats,
                    refinePending,
                    refineAsyncLoadPending);
            if (group.fine1mUpgrade() && remFine1m < Integer.MAX_VALUE) {
                remFine1m -= (uploads.size() - preGroupUploads);
            }
        }
        if (skippedFullRefineScan
                && (!pacing.stagedUploader.isRefineStageActive()
                        || !stagedCommitUploads.isEmpty())) {
            refinePending[0] = true;
            counters[4] = 1;
        }
        boolean budgetDeferred = pacing != null && pacing.wasRefineBudgetDeferredThisSweep();
        boolean sliceRemaining = pacing != null && pacing.hasRefineRemainingInCycle();
        if (refinePending[0]
                || budgetDeferred
                || (sliceRemaining && !pacing.isFastFlightActive())) {
            pendingWork[0] = true;
        }
        if (pacing != null) {
            boolean retryNextFrame =
                    immediateBacklog
                            || budgetDeferred
                            || counters[4] != 0
                            || sliceRemaining
                            || uploads.size() > beforeRefineUploads
                            || (refinePending[0]
                                    && (refineAsyncLoadPending[0]
                                            || readableVer == 0L
                                            || cache.retiringQuarantineCount() > 0));
            pacing.recordRefineSweep(
                    camera,
                    radii,
                    cache.mutationVersion(),
                    readableVer,
                    retryNextFrame,
                    uploads.size() > beforeRefineUploads);
        }
    }

    private static void tryCommitRefineColumnGroup(
            RefineColumnGroup group,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            long solveDeadlineNanos,
            int[] counters,
            boolean hasFallbackL1Roots,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedUpload> stagedCommitUploads,
            List<PlannedReparent> plannedReparents,
            List<PlannedHandoffRetire> plannedHandoffRetires,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork,
            boolean[] asyncLoadPending) {
        if (!CutSetColumnAtomicityPlanner.isRefineColumnGroupComplete(
                group,
                camera,
                cache,
                mask,
                dataSource,
                uploadedKeySet,
                retireSet,
                hideSet,
                unhideSet)) {
            pendingWork[0] = true;
            return;
        }
        PrimitiveLongHashSet forcedSplitCols =
                (!group.fine1mUpgrade()
                                && !group.members().isEmpty()
                                && group.members().get(0).node().nodeShift > 2)
                        ? CutSetFallbackHandoffPlanner.collectForcedSplitColumnsForRefine(
                                group.members(),
                                group.members().get(0).node().nodeShift,
                                camera,
                                radii,
                                mask,
                                dataSource,
                                cache,
                                retireSet)
                        : null;
        List<UploadTicket> groupUploads = new ArrayList<>();
        List<PlannedUpload> groupPlanned = new ArrayList<>();
        List<PlannedHide> groupHides = new ArrayList<>();
        List<PlannedReparent> groupReparents = new ArrayList<>();
        List<PlannedHandoffRetire> groupHandoffRetires = null;
        List<PlannedHide> emptySliceHides = null;
        PrimitiveLongList groupFallbackRetires = null;
        int[] localDerived = {0};
        int groupZoomSlots = 0;

        for (RefineCandidate cand : group.members()) {
            PyramidResidencyCache.NodeEntry parent = cand.node();
            boolean zoomDriven =
                    cand.desired().zoomBoosted()
                            && (!cand.fine1mUpgrade()
                                    && cand.desired().nearestDistMeters()
                                            > ringRadiusForLod(parent.lodLevel - 1, radii));
            if (zoomDriven && !directive.allowZoomBoost()) {
                if (pacing != null
                        && !group.fine1mUpgrade()
                        && pacing.stagedUploader.isActiveRefineStage(
                                horizontalColumnGroupKey(parent.canonicalKey, false))) {
                    pacing.stagedUploader.abortAndRetireAll(retireSet, cache);
                    pendingWork[0] = true;
                }
                return;
            }
            int beforeSlice = groupUploads.size();
            int beforeReparents = groupReparents.size();
            if (cand.fine1mUpgrade()) {
                long childTiered = PackedNodeKey.withTier(parent.canonicalKey, ResidencyTier.L1_1M);
                if (cache.isInQuarantine(childTiered)) {
                    pendingWork[0] = true;
                    return;
                }
                if (cache.isResident(childTiered) || uploadedKeySet.contains(childTiered)) {
                    return;
                }
                UploadTicket ticket =
                        buildNativeTicket(
                                parent.canonicalKey,
                                ResidencyTier.L1_1M,
                                1,
                                0,
                                true,
                                frameIndex,
                                dataSource);
                groupUploads.add(ticket);
                groupPlanned.add(
                        new PlannedUpload(
                                ticket,
                                parent.tieredKey,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                zoomDriven,
                                false,
                                false));
                groupHides.add(
                        new PlannedHide(
                                parent.tieredKey,
                                false,
                                true,
                                parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false));
            } else {
                boolean[] skippedAnyL0 = {false};
                if (hasFallbackL1Roots && groupFallbackRetires == null && parent.nodeShift > 2) {
                    groupFallbackRetires = new PrimitiveLongList();
                    groupHandoffRetires = new ArrayList<>();
                }
                boolean ready =
                        buildDirectChildrenForRefine(
                                parent.tieredKey,
                                parent.canonicalKey,
                                parent.nodeShift,
                                parent.lodLevel,
                                zoomDriven,
                                frameIndex,
                                camera,
                                radii,
                                cache,
                                mask,
                                dataSource,
                                forcedSplitCols,
                                groupUploads,
                                groupPlanned,
                                groupHides,
                                groupReparents,
                                uploadedKeySet,
                                retireSet,
                                groupFallbackRetires,
                                groupHandoffRetires,
                                localDerived,
                                skippedAnyL0,
                                pendingWork,
                                asyncLoadPending);
                if (!ready) {
                    return;
                }
                if (groupUploads.size() == beforeSlice
                        && groupReparents.size() == beforeReparents) {
                    if (skippedAnyL0[0]) {
                        groupHides.add(
                                new PlannedHide(
                                        parent.tieredKey,
                                        true,
                                        true,
                                        parent.state
                                                == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        false,
                                        true));
                    } else if (parent.nodeShift == 2) {
                        if (emptySliceHides == null) {
                            emptySliceHides = new ArrayList<>(2);
                        }
                        emptySliceHides.add(
                                new PlannedHide(
                                        parent.tieredKey,
                                        false,
                                        true,
                                        parent.state
                                                == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        false,
                                        false));
                    } else {
                        return;
                    }
                    continue;
                }
                groupHides.add(
                        new PlannedHide(
                                parent.tieredKey,
                                false,
                                true,
                                parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                skippedAnyL0[0]));
            }
            if (zoomDriven) {
                groupZoomSlots += (groupUploads.size() - beforeSlice);
            }
        }

        if (groupUploads.isEmpty() && groupHides.isEmpty() && groupReparents.isEmpty()) {
            return;
        }
        if (emptySliceHides != null) {
            groupHides.addAll(emptySliceHides);
        }
        ColumnLodAtomicityGuard.LocalExclusions localExcl =
                group.fine1mUpgrade()
                        ? null
                        : new ColumnLodAtomicityGuard.LocalExclusions(
                                null, groupHides, null, groupFallbackRetires, groupHandoffRetires);
        if (!group.fine1mUpgrade()
                && ColumnLodAtomicityGuard.hasExternalColumnLodConflict(
                        groupPlanned,
                        groupReparents,
                        plannedUploads,
                        stagedCommitUploads,
                        localExcl,
                        cache,
                        hideSet,
                        unhideSet,
                        retireSet)) {
            pendingWork[0] = true;
            return;
        }
        boolean allowFirstStructuralAtomic =
                !group.fine1mUpgrade()
                        && counters[3] == 0
                        && (counters[0] >= 64 || uploads.size() < 16);
        int maxAtomicRefine =
                (uploads.isEmpty() || allowFirstStructuralAtomic) ? counters[1] : counters[0];
        if (groupUploads.size() > maxAtomicRefine) {
            pendingWork[0] = true;
            counters[4] = 1;
            return;
        }
        if (groupZoomSlots > 0
                && counters[2] + groupZoomSlots > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS) {
            if (pacing != null
                    && !group.fine1mUpgrade()
                    && !group.members().isEmpty()
                    && pacing.stagedUploader.isActiveRefineStage(
                            horizontalColumnGroupKey(
                                    group.members().get(0).node().canonicalKey, false))) {
                pacing.stagedUploader.abortAndRetireAll(retireSet, cache);
                pendingWork[0] = true;
            }
            return;
        }
        int warmStageCap =
                StagedAtomicColumnUploader.warmStageUploadCap(solveDeadlineNanos, pacing);
        int beforeCommitUploads = uploads.size();
        long refineColKey =
                (!group.fine1mUpgrade() && !group.members().isEmpty())
                        ? horizontalColumnGroupKey(
                                group.members().get(0).node().canonicalKey, false)
                        : 0L;
        boolean activeStage =
                !group.fine1mUpgrade()
                        && !group.members().isEmpty()
                        && pacing != null
                        && pacing.stagedUploader.isActiveRefineStage(refineColKey);
        if (!group.fine1mUpgrade()
                && !group.members().isEmpty()
                && pacing != null
                && (warmStageCap < Integer.MAX_VALUE || activeStage)) {
            int frameRoom =
                    warmStageCap < Integer.MAX_VALUE
                            ? Math.max(0, warmStageCap - beforeCommitUploads)
                            : Integer.MAX_VALUE;
            if (!activeStage
                    && groupPlanned.size() <= warmStageCap
                    && groupPlanned.size() > frameRoom
                    && beforeCommitUploads > 0) {
                pendingWork[0] = true;
                counters[4] = 1;
                return;
            }
            if (groupPlanned.size() > frameRoom || activeStage) {
                StagedAtomicColumnUploader.StageDecision dec =
                        pacing.stagedUploader.planOrStageColumn(
                                false,
                                refineColKey,
                                frameIndex,
                                frameRoom,
                                groupPlanned,
                                groupReparents,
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
                    pacing.stagedUploader.setActiveSampleCanonicalKey(
                            group.members().get(0).node().canonicalKey);
                    int emitted = uploads.size() - beforeCommitUploads;
                    counters[0] = Math.max(0, counters[0] - emitted);
                    counters[1] = Math.max(0, counters[1] - emitted);
                    pendingWork[0] = true;
                    counters[4] = 1;
                    return;
                }
                if (dec == StagedAtomicColumnUploader.StageDecision.SKIP_BUSY) {
                    pendingWork[0] = true;
                    counters[4] = 1;
                    return;
                }
            } else {
                uploads.addAll(groupUploads);
                for (UploadTicket ut : groupUploads) {
                    uploadedKeySet.add(ut.tieredNodeKey());
                }
                plannedUploads.addAll(groupPlanned);
            }
        } else {
            uploads.addAll(groupUploads);
            for (UploadTicket ut : groupUploads) {
                uploadedKeySet.add(ut.tieredNodeKey());
            }
            plannedUploads.addAll(groupPlanned);
        }
        if (groupFallbackRetires != null && !groupFallbackRetires.isEmpty()) {
            for (int ri = 0, rn = groupFallbackRetires.size(); ri < rn; ri++) {
                long fk = groupFallbackRetires.get(ri);
                retireSet.add(fk);
                hideSet.remove(fk);
            }
        }
        if (groupHandoffRetires != null && !groupHandoffRetires.isEmpty()) {
            for (PlannedHandoffRetire phr : groupHandoffRetires) {
                plannedHandoffRetires.add(phr);
                long fk = phr.fallbackTieredKey();
                retireSet.add(fk);
                hideSet.remove(fk);
            }
        }
        plannedReparents.addAll(groupReparents);
        for (PlannedHide ph : groupHides) {
            if (hideSet.add(ph.tieredKey())) {
                plannedHides.add(ph);
            }
        }
        int deltaUploads = uploads.size() - beforeCommitUploads;
        stats[1] += localDerived[0];
        counters[0] = Math.max(0, counters[0] - deltaUploads);
        counters[1] = Math.max(0, counters[1] - deltaUploads);
        counters[2] += groupZoomSlots;
        if (!group.fine1mUpgrade()) {
            counters[3]++;
        }
    }

    private static boolean buildDirectChildrenForRefine(
            long parentTieredKey,
            long parentCanonicalKey,
            int parentShift,
            int parentLod,
            boolean zoomBoosted,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet forcedSplitCols,
            List<UploadTicket> outUploads,
            List<PlannedUpload> outPlanned,
            List<PlannedHide> outHides,
            List<PlannedReparent> outReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList outFallbackRetires,
            List<PlannedHandoffRetire> outHandoffRetires,
            int[] outDerivedCount,
            boolean[] outSkippedAnyL0,
            boolean[] pendingWork,
            boolean[] asyncLoadPending) {
        int childShift = parentShift == 2 ? 0 : (parentShift - 1);
        int childLod = childShift == 0 ? 1 : childShift;
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int x0 = PackedNodeKey.originSectionX(parentCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(parentCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(parentCanonicalKey);
        int ext = PackedNodeKey.extentSections(parentCanonicalKey);
        int step = 1 << childShift;

        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sy = y0; sy < y0 + ext; sy += step) {
                for (int sz = z0; sz < z0 + ext; sz += step) {
                    long childCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    boolean hasFallback =
                            CutSetTreeQueries.hasNonRetiredFallbackRootInBounds(
                                    childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        outSkippedAnyL0[0] = true;
                        if (hasFallback && outFallbackRetires != null) {
                            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                                    childCanonical, cache, retireSet, outFallbackRetires);
                        }
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (childShift == 0
                            && cache.isResident(childTiered)
                            && !containsKey(retireSet, childTiered)) {
                        PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                        if (existingL1 != null
                                && existingL1.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                            // Zero-flash in-place reparent of resident fallback L1_2M under
                            // refining L2!
                            outReparents.add(new PlannedReparent(childTiered, parentTieredKey));
                            continue;
                        }
                        return false;
                    }
                    if (cache.isInQuarantine(childTiered)) {
                        pendingWork[0] = true;
                        return false;
                    }
                    if ((cache.isResident(childTiered) || uploadedKeySet.contains(childTiered))
                            && !containsKey(retireSet, childTiered)) {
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
                            && (hasFallback || cov == L0Coverage.PARTIAL || forceSplit)) {
                        if (!forceSplit
                                && hasFallback
                                && cov == L0Coverage.NONE
                                && outHandoffRetires != null
                                && CutSetFallbackHandoffPlanner.canDirectCoarseHandoff(
                                        childCanonical,
                                        childLod,
                                        cov,
                                        camera,
                                        radii,
                                        cache,
                                        dataSource,
                                        retireSet)) {
                            UploadTicket ticket =
                                    buildNativeTicket(
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            false,
                                            frameIndex,
                                            dataSource);
                            outUploads.add(ticket);
                            outPlanned.add(
                                    new PlannedUpload(
                                            ticket,
                                            parentTieredKey,
                                            PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                            zoomBoosted,
                                            false,
                                            false));
                            PrimitiveLongList fbs = new PrimitiveLongList();
                            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                                    childCanonical, cache, retireSet, fbs);
                            for (int i = 0, n = fbs.size(); i < n; i++) {
                                outHandoffRetires.add(
                                        new PlannedHandoffRetire(fbs.get(i), childTiered));
                            }
                            continue;
                        }
                        UploadTicket midTicket = null;
                        if (dataSource.hasNodeData(childCanonical, childTier)) {
                            midTicket =
                                    buildNativeTicket(
                                            childCanonical,
                                            childTier,
                                            childLod,
                                            childShift,
                                            false,
                                            frameIndex,
                                            dataSource);
                        } else if (cov == L0Coverage.PARTIAL || (forceSplit && !hasFallback)) {
                            ChildTicketOutcome derivedMid =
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
                                            outDerivedCount);
                            if (derivedMid.unavailable()) {
                                pendingWork[0] = true;
                                return false;
                            }
                            if (derivedMid.emptyAirSkip()) {
                                continue;
                            }
                            midTicket = derivedMid.ticket();
                        }
                        if (midTicket != null) {
                            List<UploadTicket> subU = new ArrayList<>();
                            List<PlannedUpload> subP = new ArrayList<>();
                            List<Long> subH = new ArrayList<>();
                            List<PlannedReparent> subR = new ArrayList<>();
                            PrimitiveLongList subRet = new PrimitiveLongList();
                            List<PlannedHandoffRetire> subHr = new ArrayList<>();
                            int[] subDer = {0};
                            boolean[] missInterm = {false};
                            boolean[] subSkippedL0 = {false};
                            boolean[] subSkippedUnrolled = {false};
                            subU.add(midTicket);
                            subP.add(
                                    new PlannedUpload(
                                            midTicket,
                                            parentTieredKey,
                                            PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                            zoomBoosted,
                                            false,
                                            cov == L0Coverage.PARTIAL));
                            subH.add(childTiered);
                            if (CutSetFallbackHandoffPlanner.collectRecursiveSplitForBootstrap(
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
                                    512,
                                    false,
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
                                    missInterm,
                                    subSkippedL0,
                                    subSkippedUnrolled,
                                    forcedSplitCols)) {
                                outUploads.addAll(subU);
                                outPlanned.addAll(subP);
                                outReparents.addAll(subR);
                                for (long hk : subH) {
                                    outHides.add(
                                            new PlannedHide(
                                                    hk,
                                                    false,
                                                    true,
                                                    false,
                                                    cov == L0Coverage.PARTIAL,
                                                    cov == L0Coverage.PARTIAL
                                                            || subSkippedL0[0]
                                                            || subSkippedUnrolled[0]));
                                }
                                if (outFallbackRetires != null) {
                                    outFallbackRetires.addAll(subRet);
                                }
                                if (outHandoffRetires != null) {
                                    outHandoffRetires.addAll(subHr);
                                }
                                outDerivedCount[0] += subDer[0];
                                continue;
                            } else if (!missInterm[0]) {
                                pendingWork[0] = true;
                                return false;
                            }
                        } else if (!CutSetFallbackHandoffPlanner
                                .superNodeCoversFallbackRootsInSubBounds(
                                        parentCanonicalKey,
                                        childCanonical,
                                        cache,
                                        dataSource,
                                        retireSet)) {
                            // Partial flush unrolled quadrant: skip without destroying live
                            // fallback L1s.
                            outSkippedAnyL0[0] = true;
                            continue;
                        }
                        if (outHandoffRetires != null
                                && CutSetFallbackHandoffPlanner
                                        .superNodeCoversFallbackRootsInSubBounds(
                                                childCanonical,
                                                childCanonical,
                                                cache,
                                                dataSource,
                                                retireSet)) {
                            PrimitiveLongList fbs = new PrimitiveLongList();
                            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                                    childCanonical, cache, retireSet, fbs);
                            for (int i = 0, n = fbs.size(); i < n; i++) {
                                outHandoffRetires.add(
                                        new PlannedHandoffRetire(fbs.get(i), childTiered));
                            }
                        } else if (!dataSource.isDataLoadPending(childCanonical, childTier)) {
                            outSkippedAnyL0[0] = true;
                            continue;
                        }
                    }
                    if (dataSource.hasNodeData(childCanonical, childTier)) {
                        UploadTicket ticket =
                                buildNativeTicket(
                                        childCanonical,
                                        childTier,
                                        childLod,
                                        childShift,
                                        false,
                                        frameIndex,
                                        dataSource);
                        outUploads.add(ticket);
                        outPlanned.add(
                                new PlannedUpload(
                                        ticket,
                                        parentTieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        zoomBoosted,
                                        false,
                                        false));
                    } else if (dataSource.isDataLoadPending(childCanonical, childTier)) {
                        pendingWork[0] = true;
                        asyncLoadPending[0] = true;
                        return false;
                    } else {
                        ChildTicketOutcome outcome =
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
                                        outDerivedCount);
                        if (outcome.unavailable()) {
                            if (dataSource.isDataLoadPending(
                                    parentCanonicalKey, ResidencyTier.SUPER)) {
                                pendingWork[0] = true;
                                asyncLoadPending[0] = true;
                            }
                            return false;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        outUploads.add(ticket);
                        outPlanned.add(
                                new PlannedUpload(
                                        ticket,
                                        parentTieredKey,
                                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                        zoomBoosted,
                                        false,
                                        false));
                    }
                }
            }
        }
        return true;
    }

    static UploadTicket buildNativeTicket(
            long canonicalKey,
            ResidencyTier tier,
            int lodLevel,
            int nodeShift,
            boolean fine1m,
            long frameIndex,
            PyramidDataSource dataSource) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        return new UploadTicket(
                PackedNodeKey.withTier(stripped, tier),
                lodLevel,
                nodeShift,
                fine1m,
                false,
                false,
                Math.max(0, dataSource.estimatedVoxelQuads(stripped, tier)),
                Math.max(0, dataSource.estimatedGeneralQuads(stripped, tier)),
                frameIndex);
    }

    private static void collectDormantAncestorsForOrphanFallbacks(
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            int rootShift,
            PrimitiveLongHashSet retireSet,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            boolean[] pendingWork) {
        PrimitiveLongHashSet seenParents = null;
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            PyramidResidencyCache.NodeEntry fb = cache.rootEntryAt(i);
            if (fb == null
                    || fb.nodeShift != 0
                    || fb.tier != ResidencyTier.L1_2M
                    || containsKey(retireSet, fb.tieredKey)) {
                continue;
            }
            int fbSx = PackedNodeKey.originSectionX(fb.canonicalKey);
            int fbSy = PackedNodeKey.originSectionY(fb.canonicalKey);
            int fbSz = PackedNodeKey.originSectionZ(fb.canonicalKey);
            for (int pShift = 2; pShift <= rootShift; pShift++) {
                long ancKey =
                        PackedNodeKey.withTier(
                                PackedNodeKey.fromSection(pShift, fbSx, fbSy, fbSz),
                                ResidencyTier.SUPER);
                PyramidResidencyCache.NodeEntry anc = cache.entry(ancKey);
                if (anc == null
                        || anc.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                        || containsKey(retireSet, ancKey)) {
                    continue;
                }
                if (pShift >= 3) {
                    int childShift = pShift - 1;
                    long childCanon = PackedNodeKey.fromSection(childShift, fbSx, fbSy, fbSz);
                    long childTiered = PackedNodeKey.withTier(childCanon, ResidencyTier.SUPER);
                    if (!cache.isResident(childTiered) && !containsKey(retireSet, childTiered)) {
                        if (dataSource.hasNodeData(childCanon, ResidencyTier.SUPER)) {
                            if (seenParents == null) {
                                seenParents =
                                        new PrimitiveLongHashSet(
                                                Math.max(4, parentsWithVacatedL0.size() * 2 + 4));
                                for (int j = 0, m = parentsWithVacatedL0.size(); j < m; j++) {
                                    seenParents.add(parentsWithVacatedL0.get(j).tieredKey);
                                }
                            }
                            if (seenParents.add(ancKey)) {
                                parentsWithVacatedL0.add(anc);
                            }
                        } else if (dataSource.isDataLoadPending(childCanon, ResidencyTier.SUPER)) {
                            pendingWork[0] = true;
                        }
                    }
                }
                break;
            }
        }
    }

    private static int coarsenParent(
            PyramidResidencyCache.NodeEntry parent,
            PyramidResidencyCache cache,
            PrimitiveLongList desc,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides) {
        desc.clear();
        CutSetTreeQueries.collectNonRetiredDescendants(parent.tieredKey, cache, retireSet, desc);
        if (parent.nodeShift > 0) {
            CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                    parent.canonicalKey, cache, retireSet, desc);
        }
        if (desc.isEmpty()) {
            if (!parent.hiddenEmptyRefined || parent.childCount != 0) {
                return 0;
            }
            hideSet.remove(parent.tieredKey);
            plannedHides.removeIf(h -> h.tieredKey() == parent.tieredKey);
            unhideSet.add(parent.tieredKey);
            return 1;
        }
        for (int i = 0, n = desc.size(); i < n; i++) {
            long dk = desc.get(i);
            retireSet.add(dk);
            unhideSet.remove(dk);
            hideSet.remove(dk);
        }
        hideSet.remove(parent.tieredKey);
        plannedHides.removeIf(
                h -> h.tieredKey() == parent.tieredKey || retireSet.contains(h.tieredKey()));
        unhideSet.add(parent.tieredKey);
        return desc.size();
    }

    static boolean hasNonRetiredChild(
            PyramidResidencyCache.NodeEntry e, PrimitiveLongHashSet retireSet) {
        if (e.childCount == 0) {
            return false;
        }
        if (retireSet.isEmpty()) {
            return true;
        }
        for (int i = 0; i < e.childCount; i++) {
            if (!retireSet.contains(e.childTieredKeys[i])) {
                return true;
            }
        }
        return false;
    }

    static boolean containsKey(PrimitiveLongHashSet set, long key) {
        return !set.isEmpty() && set.contains(key);
    }

    static boolean hasAnyZoomBoostedDescendant(
            PrimitiveLongList descKeys, PyramidResidencyCache cache) {
        for (int i = 0, n = descKeys.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = cache.entry(descKeys.get(i));
            if (e != null && e.zoomBoosted) {
                return true;
            }
        }
        return false;
    }

    enum L0Coverage {
        NONE,
        PARTIAL,
        ALL_L0
    }

    static L0Coverage classifyL0Coverage(
            long canonicalKey, ColumnEmptyMaskView mask, PyramidDataSource dataSource) {
        return CutSetTreeQueries.classifyL0Coverage(canonicalKey, mask, dataSource);
    }

    static void evaluateWithDataInto(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long canonicalKey,
            PyramidDataSource dataSource,
            LodDesiredField.MutableDesiredNodeResult out) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int packedDelta = dataSource.packedDeltaXzYU16(stripped);
        LodDesiredField.evaluateNodeMetersInto(
                camera,
                radii,
                stripped,
                VclodV5Codec.decodeDeltaMeters(packedDelta & 0xFF),
                VclodV5Codec.decodeDeltaMeters((packedDelta >>> 8) & 0xFF),
                out);
    }

    static double ringRadiusForLod(int lodLevel, LodDesiredField.BaselineRingRadii radii) {
        return switch (lodLevel) {
            case 1 -> radii.r1Blocks();
            case 2 -> radii.r2Blocks();
            case 3 -> radii.r3Blocks();
            default -> radii.rMaxBlocks();
        };
    }

    static double nearestHorizBoxDistSq(
            double minX, double minZ, double ext, double camX, double camZ) {
        double maxX = minX + ext;
        double maxZ = minZ + ext;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }

    static double nearestHorizDistSq(long canonicalKey, LodDesiredField.CameraFieldInput camera) {
        return nearestHorizBoxDistSq(
                PackedNodeKey.originSectionX(canonicalKey) * 16.0,
                PackedNodeKey.originSectionZ(canonicalKey) * 16.0,
                PackedNodeKey.extentMeters(canonicalKey),
                camera.camX(),
                camera.camZ());
    }

    static void recordHide(
            PyramidResidencyCache.NodeEntry e,
            boolean hiddenByL0,
            boolean forRefinement,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides) {
        if (hideSet.add(e.tieredKey)) {
            plannedHides.add(
                    new PlannedHide(
                            e.tieredKey,
                            hiddenByL0,
                            forRefinement,
                            e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                            false,
                            false));
        }
    }

    static long horizontalColumnGroupKey(long canonicalKey, boolean fine1mUpgrade) {
        return (PackedNodeKey.stripTier(canonicalKey) & ~0xFFL) | (fine1mUpgrade ? 1L : 0L);
    }
}
