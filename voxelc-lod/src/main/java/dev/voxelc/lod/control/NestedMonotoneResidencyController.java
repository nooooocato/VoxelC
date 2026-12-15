package dev.voxelc.lod.control;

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
 * Minecraft, Fabric, or LZ4 dependencies. Consumed directly by both {@code T-1}'s headless
 * {@code ResidencyFuzzOracle} and Wave 2's {@code :voxelc-adapter} runtime cutover.
 */
public final class NestedMonotoneResidencyController {

    private static final long[] EMPTY_LONGS = new long[0];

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
            boolean hasPendingWork
    ) {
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
            this(frameIndex, emittedDelta, applyResult, pressureSnapshot, directive, telemetry,
                    capacityRollbackExecuted, coarsenCount, derivedChildrenSynthesized, false);
        }
    }

    private final HorizonArenaPort arenaPort;
    private final PyramidResidencyCache cache = new PyramidResidencyCache();
    private final DualWatermarkPressureController pressureController;
    private long worldEpoch;
    private int lastFailedCapacityCount;
    private boolean streamingFrozen;
    private long lastObservedDataRevision;

    public NestedMonotoneResidencyController(HorizonArenaPort arenaPort) {
        this(arenaPort, DualWatermarkPressureController.ControlConfig.DEFAULT);
    }

    public NestedMonotoneResidencyController(
            HorizonArenaPort arenaPort,
            DualWatermarkPressureController.ControlConfig config) {
        this.arenaPort = Objects.requireNonNull(arenaPort, "arenaPort");
        this.pressureController = new DualWatermarkPressureController(
                Objects.requireNonNull(config, "config"));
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
     * <ol>
     *   <li>Drains {@code N+3} deferred-free quarantine on both {@link HorizonArenaPort} and {@link PyramidResidencyCache}.</li>
     *   <li>Samples {@link ArenaPressureSnapshot} and evaluates {@link DualWatermarkPressureController}.</li>
     *   <li>Solves nested-monotone {@link CutSetDelta} via {@link CutSetMaskSolver} (unless streaming-frozen).</li>
     *   <li>Applies the delta to {@link HorizonArenaPort}; if {@code failedCapacityCount > 0}, executes
     *       a {@code 0 B} monotone rollback restoring already-resident parents so {@code 0} holes and
     *       {@code 0} overlaps hold strictly at frame end.</li>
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
                    frameIndex, CutSetDelta.EMPTY, HorizonArenaPort.ApplyResult.EMPTY,
                    pressure, directive, cache.telemetrySnapshot(), false, 0, 0);
        }

        int physicalHeadroom = Math.max(0, pressure.sectionSlotHeadroom());
        long currentDataRev = dataSource.dataRevision();
        boolean dataRevisionChanged = currentDataRev != lastObservedDataRevision;
        CutSetMaskSolver.SolvePlan plan = CutSetMaskSolver.solve(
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
                dataRevisionChanged);

        CutSetDelta delta = plan.delta();
        if (delta.isEmpty()) {
            lastFailedCapacityCount = 0;
            if (!plan.hasPendingWork()) {
                lastObservedDataRevision = currentDataRev;
            }
            return new StepResult(
                    frameIndex, delta, HorizonArenaPort.ApplyResult.EMPTY,
                    pressure, directive, cache.telemetrySnapshot(), false,
                    plan.coarsenCount(), plan.derivedChildrenSynthesized(), plan.hasPendingWork());
        }

        HorizonArenaPort.ApplyResult applyResult = arenaPort.applyDelta(delta);
        boolean rollbackExecuted = false;
        if (applyResult.failedCapacityCount() == 0) {
            commitPlanToCache(plan);
            lastFailedCapacityCount = 0;
            if (!plan.hasPendingWork()) {
                lastObservedDataRevision = currentDataRev;
            }
        } else {
            rollbackExecuted = executeZeroByteCapacityRollback(frameIndex, plan);
            lastFailedCapacityCount = applyResult.failedCapacityCount();
            pressureController.notifyRollbackAfterFailedCapacity();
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
                plan.hasPendingWork() || rollbackExecuted);
    }

    /** Clears all horizon residency state and notifies {@link HorizonArenaPort} on world/dimension change. */
    public void resetForEpoch(long newWorldEpoch) {
        this.worldEpoch = newWorldEpoch;
        this.lastFailedCapacityCount = 0;
        this.lastObservedDataRevision = 0L;
        cache.resetForEpoch(newWorldEpoch);
        pressureController.reset();
        arenaPort.resetForEpoch(newWorldEpoch);
    }

    /** Freezes or resumes streaming mutations cleanly for Wave 2 {@code StreamingFreezeState} hooks. */
    public void setStreamingFrozen(boolean frozen) {
        this.streamingFrozen = frozen;
    }

    public boolean isStreamingFrozen() {
        return streamingFrozen;
    }

    public PyramidResidencyCache cache() {
        return cache;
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
        // 3. Uploads (parents must precede children in plan order; mark hidden parents first)
        for (CutSetMaskSolver.PlannedUpload pu : plan.plannedUploads()) {
            cache.registerResident(
                    pu.ticket(), pu.parentTieredKey(), pu.initialState(), pu.zoomBoosted(), pu.hiddenByL0());
        }
        // 4. Hides (superseded parents & L0-suppressed leaves)
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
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
    }

    /**
     * Executes a {@code 0 B} allocation rollback when {@link HorizonArenaPort#applyDelta} reports
     * {@code failedCapacityCount > 0}: preserves all 0-B coarsen/evict/L0-hide transitions, retires
     * every newly-attempted upload key idempotently, and unhides any already-resident parent whose
     * refinement batch failed — keeping {@code 0} holes and {@code 0} overlaps at frame end.
     */
    private boolean executeZeroByteCapacityRollback(long frameIndex, CutSetMaskSolver.SolvePlan plan) {
        // Commit the 0-B safe coarsen & L0-reconcile transitions first.
        for (long uk : plan.plannedUnhides()) {
            cache.markActive(uk);
        }
        for (long rk : plan.plannedRetires()) {
            cache.retireNode(rk, plan.retireReadyFrame());
        }
        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement()) {
                cache.markHidden(ph.tieredKey(), ph.hiddenByL0());
            }
        }

        // Roll back any net-new uploads and restore parents that were hidden solely for failed refinements.
        Set<Long> rollbackUnhides = new LinkedHashSet<>();
        Set<Long> rollbackRetires = new LinkedHashSet<>();
        for (CutSetMaskSolver.PlannedUpload pu : plan.plannedUploads()) {
            if (!pu.ticket().replacesExistingSlot()) {
                rollbackRetires.add(pu.ticket().tieredNodeKey());
                // If an urgent RD-edge fill failed on an already-resident split parent, retire its owning root cleanly
                // so neither a hole nor an L0 overlap remains on this frame.
                if (pu.urgentRdEdge() && pu.parentTieredKey() != PyramidResidencyCache.NO_PARENT
                        && cache.isResident(pu.parentTieredKey())) {
                    retireOwningRootInCache(pu.parentTieredKey(), plan.retireReadyFrame(), rollbackRetires);
                }
            }
        }

        for (CutSetMaskSolver.PlannedHide ph : plan.plannedHides()) {
            if (!ph.forRefinement() || !cache.isResident(ph.tieredKey())) {
                continue;
            }
            if (ph.urgentRdEdge()) {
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
        CutSetDelta rollbackDelta = new CutSetDelta(
                frameIndex, worldEpoch, List.of(), EMPTY_LONGS, unhideArr, retireArr);
        arenaPort.applyDelta(rollbackDelta);
        return true;
    }

    private void retireOwningRootInCache(long nodeTieredKey, long retireReadyFrame, Set<Long> rollbackRetires) {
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
