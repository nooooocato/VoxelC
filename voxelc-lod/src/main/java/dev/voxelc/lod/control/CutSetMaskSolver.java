package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Pure stateless 1-Slice Nested Monotone cut-set solver ({@code Track L-1a FR-1..FR-3}).
 *
 * <p>Computes deterministic {@link CutSetDelta} batches targeting {@link HorizonArenaPort} while
 * guaranteeing:
 * <ul>
 *   <li>Parent stays resident ({@code DORMANT_HIDDEN}) whenever any child is resident; coarsening
 *       is strictly a {@code 0 B} allocation visibility transition ({@code unhideKeys + retireKeys}).</li>
 *   <li>Unified section-key precedence {@code L0 > L1f(1m) > L1(2m)} with {@code 64b+}
 *       {@code l0CpuEmptyMask} suppression ({@code 0} holes, {@code 0} overlaps, {@code 0} ghosts).</li>
 *   <li>Memory-only {@code DERIVED} Clip-Derived Child synthesis via {@link ClipDerivedChildBuilder}
 *       for partial live-RD edges lacking native {@code L1} data.</li>
 *   <li>Strict canonical key tier-stripping ({@link PackedNodeKey#stripTier(long)}) before every
 *       {@link PyramidDataSource} lookup.</li>
 * </ul>
 */
public final class CutSetMaskSolver {

    private static final double ROOT_EVICT_HYSTERESIS_METERS = 32.0;
    private static final double COARSEN_DISTANCE_HYSTERESIS_METERS = 24.0;
    private static final long[] EMPTY_LONGS = new long[0];

    private CutSetMaskSolver() {
    }

    /** Planned cache mutation record so {@link NestedMonotoneResidencyController} can commit or roll back cleanly. */
    record PlannedUpload(
            UploadTicket ticket,
            long parentTieredKey,
            PyramidResidencyCache.NodeResidencyState initialState,
            boolean zoomBoosted,
            boolean hiddenByL0,
            boolean urgentRdEdge
    ) {
    }

    /** Planned hide/unhide transition record. */
    record PlannedHide(
            long tieredKey, boolean hiddenByL0, boolean forRefinement,
            boolean wasActive, boolean urgentRdEdge, boolean hadL0SkippedChild) {
    }

    /** Immutable solver output pairing the emitted {@link CutSetDelta} with cache commit/rollback metadata. */
    public record SolvePlan(
            CutSetDelta delta,
            List<PlannedUpload> plannedUploads,
            List<PlannedHide> plannedHides,
            long[] plannedUnhides,
            long[] plannedRetires,
            long retireReadyFrame,
            int coarsenCount,
            int derivedChildrenSynthesized,
            int l0SuppressedCount,
            int l0UnhiddenCount
    ) {
    }

    private record CoarsenCandidate(
            PyramidResidencyCache.NodeEntry parent,
            double distMeters,
            int descendantCount,
            boolean zoomBoosted,
            boolean distanceEligible
    ) {
    }

    private record RefineCandidate(
            PyramidResidencyCache.NodeEntry node,
            LodDesiredField.DesiredNodeResult desired,
            boolean fine1mUpgrade
    ) {
    }

    private record ChildTicketOutcome(
            UploadTicket ticket,
            boolean emptyAirSkip,
            boolean unavailable
    ) {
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
        Objects.requireNonNull(cache, "cache");
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(directive, "directive");
        ColumnEmptyMaskView mask = l0Mask != null ? l0Mask : ColumnEmptyMaskView.EMPTY;
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);

        List<UploadTicket> uploads = new ArrayList<>();
        List<PlannedUpload> plannedUploads = new ArrayList<>();
        List<PlannedHide> plannedHides = new ArrayList<>();
        Set<Long> hideSet = new LinkedHashSet<>();
        Set<Long> unhideSet = new LinkedHashSet<>();
        Set<Long> retireSet = new LinkedHashSet<>();
        Set<Long> uploadedKeySet = new HashSet<>();

        long retireReadyFrame = frameIndex + Math.max(1, quarantineFrames);
        double horizonMeters = camera.horizonRadiusChunks() * 16.0;
        double evictHorizonMeters = horizonMeters + ROOT_EVICT_HYSTERESIS_METERS;
        int[] stats = new int[4]; // [coarsenCount, derivedCount, l0Suppressed, l0Unhidden]

        // Phase 1: Out-of-horizon root eviction (0 B allocation).
        List<Long> descScratch = new ArrayList<>();
        evictOutOfHorizonRoots(cache, camera, evictHorizonMeters, descScratch, retireSet);

        // Phase 2: Immediate L0 & l0CpuEmptyMask precedence reconciliation (0 B hides/unhides)
        // plus discovery of partial-L0 straddling nodes and newly-vacated L0 siblings.
        List<PyramidResidencyCache.NodeEntry> urgentSplitNodes = new ArrayList<>();
        List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0 = new ArrayList<>();
        reconcileL0Precedence(
                cache, mask, dataSource, retireSet, hideSet, unhideSet, plannedHides,
                urgentSplitNodes, parentsWithVacatedL0, stats);

        // Phase 3: 0 B Coarsening (distance-based, zoom-exit, vacated-L0 full-coarsen, and pressure-driven).
        List<PyramidResidencyCache.NodeEntry> remainingVacatedParents = new ArrayList<>();
        int zoomExtraCount = runZeroByteCoarsening(
                cache, camera, radii, mask, dataSource, directive,
                parentsWithVacatedL0, remainingVacatedParents, descScratch,
                retireSet, unhideSet, hideSet, plannedHides, stats);

        // Phase 4: Pass-through COW halo re-bake & DERIVED->NATIVE in-place upgrades (0 net-new inflight, never paused).
        passThroughCowReplacements(cowReplacementTickets, cache, retireSet, uploads, plannedUploads);
        upgradeDerivedNodesToNative(frameIndex, cache, dataSource, retireSet, uploads, plannedUploads);

        // Phase 5: Urgent RD-edge splits & missing-sibling fills (uses ClipDerivedChildBuilder when native L1 absent).
        int physicalBudget = Math.max(0, physicalSlotHeadroom);
        int pacedBudget = directive.admissionPaused() ? 0 : Math.min(directive.maxNewAdmissionSlots(), physicalBudget);
        int usedUrgent = processUrgentRdEdgeUpdates(
                frameIndex, cache, mask, dataSource, physicalBudget,
                remainingVacatedParents, urgentSplitNodes,
                uploads, plannedUploads, uploadedKeySet, hideSet, unhideSet, plannedHides, retireSet, stats);
        pacedBudget = Math.max(0, pacedBudget - usedUrgent);
        int remainingPhysical = Math.max(0, physicalBudget - usedUrgent);

        // Phase 6: Paced new root admissions & top-down refinements (strictly gated by !admissionPaused & pacedBudget).
        if (!directive.admissionPaused() && pacedBudget > 0) {
            int beforeRoots = uploads.size();
            pacedBudget = admitNewInHorizonRoots(
                    frameIndex, camera, radii, mask, dataSource, cache, pacedBudget, remainingPhysical,
                    uploads, plannedUploads, uploadedKeySet, hideSet, plannedHides, retireSet, stats);
            remainingPhysical = Math.max(0, remainingPhysical - (uploads.size() - beforeRoots));
        }

        if (directive.allowRefinement() && pacedBudget > 0) {
            admitPacedRefinements(
                    frameIndex, camera, radii, mask, dataSource, cache, directive, pacedBudget, remainingPhysical, zoomExtraCount,
                    uploads, plannedUploads, uploadedKeySet, hideSet, plannedHides, retireSet, stats);
        }

        pruneUploadsUnderRetiredAncestors(uploads, plannedUploads, hideSet, plannedHides, retireSet);

        long[] hideKeys = toLongArray(hideSet);
        long[] unhideKeys = toLongArray(unhideSet);
        long[] retireKeys = toLongArray(retireSet);
        CutSetDelta delta = (uploads.isEmpty() && hideKeys.length == 0
                && unhideKeys.length == 0 && retireKeys.length == 0)
                ? CutSetDelta.EMPTY
                : new CutSetDelta(frameIndex, worldEpoch, uploads, hideKeys, unhideKeys, retireKeys);

        return new SolvePlan(
                delta,
                List.copyOf(plannedUploads),
                List.copyOf(plannedHides),
                unhideKeys,
                retireKeys,
                retireReadyFrame,
                stats[0],
                stats[1],
                stats[2],
                stats[3]);
    }

    private static void evictOutOfHorizonRoots(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            double evictHorizonMeters,
            List<Long> descScratch,
            Set<Long> retireSet) {
        List<Long> evictRoots = new ArrayList<>();
        for (long rootKey : cache.rootTieredKeys()) {
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root != null && nearestHorizDist(root.canonicalKey, camera) > evictHorizonMeters) {
                evictRoots.add(rootKey);
            }
        }
        for (long rootKey : evictRoots) {
            descScratch.clear();
            cache.collectDescendants(rootKey, descScratch);
            retireSet.addAll(descScratch);
            retireSet.add(rootKey);
        }
    }

    private static void reconcileL0Precedence(
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            Set<Long> retireSet,
            Set<Long> hideSet,
            Set<Long> unhideSet,
            List<PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats) {
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (containsKey(retireSet, e.tieredKey)) {
                continue;
            }
            if (e.nodeShift == 0) {
                reconcileShift0L0Precedence(e, cache, mask, retireSet, hideSet, unhideSet, plannedHides, stats);
            } else if (!hasNonRetiredChild(e, retireSet)) {
                L0Coverage cov = classifyL0Coverage(e.canonicalKey, mask, dataSource);
                if (cov == L0Coverage.ALL_L0) {
                    if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                        recordHide(e, true, false, hideSet, plannedHides);
                        stats[2]++;
                    }
                } else if (cov == L0Coverage.NONE) {
                    if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                        unhideSet.add(e.tieredKey);
                        stats[3]++;
                    }
                } else {
                    urgentSplitNodes.add(e);
                }
            } else if (e.hadL0SkippedChild && hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                parentsWithVacatedL0.add(e);
            }
        }
    }

    private static void reconcileShift0L0Precedence(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            Set<Long> retireSet,
            Set<Long> hideSet,
            Set<Long> unhideSet,
            List<PlannedHide> plannedHides,
            int[] stats) {
        int sx = PackedNodeKey.originSectionX(e.canonicalKey);
        int sy = PackedNodeKey.originSectionY(e.canonicalKey);
        int sz = PackedNodeKey.originSectionZ(e.canonicalKey);
        if (mask.isL0Known(sx, sy, sz)) {
            if (e.tier == ResidencyTier.L1_1M) {
                retireSet.add(e.tieredKey);
                PyramidResidencyCache.NodeEntry l12mParent = cache.entry(e.parentTieredKey);
                if (l12mParent != null && !retireSet.contains(l12mParent.tieredKey)) {
                    recordHide(l12mParent, true, false, hideSet, plannedHides);
                }
                stats[2]++;
            } else if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                recordHide(e, true, false, hideSet, plannedHides);
                stats[2]++;
            } else if (e.childCount == 0 && !e.hiddenByL0) {
                recordHide(e, true, false, hideSet, plannedHides);
            }
        } else if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                && e.hiddenByL0
                && !hasNonRetiredChild(e, retireSet)) {
            unhideSet.add(e.tieredKey);
            stats[3]++;
        }
    }

    private static int runZeroByteCoarsening(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            List<PyramidResidencyCache.NodeEntry> remainingVacatedParents,
            List<Long> descScratch,
            Set<Long> retireSet,
            Set<Long> unhideSet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            int[] stats) {
        int pressureRetireNeeded = directive.targetRetireSlots();
        int retiredByCoarsen = 0;

        for (PyramidResidencyCache.NodeEntry parent : parentsWithVacatedL0) {
            if (retireSet.contains(parent.tieredKey)) {
                continue;
            }
            L0Coverage cov = classifyL0Coverage(parent.canonicalKey, mask, dataSource);
            if (cov == L0Coverage.NONE) {
                LodDesiredField.DesiredNodeResult desired = evaluateWithData(camera, radii, parent.canonicalKey, dataSource);
                if (directive.admissionPaused() || desired.desiredLod() >= parent.lodLevel || pressureRetireNeeded > 0) {
                    int freed = coarsenParent(parent, cache, retireSet, unhideSet, hideSet, plannedHides);
                    if (freed > 0) {
                        retiredByCoarsen += freed;
                        stats[0]++;
                        continue;
                    }
                }
            }
            remainingVacatedParents.add(parent);
        }

        List<CoarsenCandidate> coarsenCandidates = collectCoarsenCandidates(
                cache, camera, radii, mask, dataSource, directive, descScratch, retireSet, unhideSet);

        int zoomExtraCount = cache.activeZoomExtraSlots();
        int maxCoarsenOps = Math.max(64, pressureRetireNeeded + 64);
        int coarsenOps = 0;
        for (CoarsenCandidate cand : coarsenCandidates) {
            if (retireSet.contains(cand.parent().tieredKey) || !hasNonRetiredChild(cand.parent(), retireSet)) {
                continue;
            }
            boolean overZoomCap = cand.zoomBoosted()
                    && (!camera.zoomActive() || zoomExtraCount > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS);
            boolean needPressure = retiredByCoarsen < pressureRetireNeeded;
            if (!cand.distanceEligible() && !overZoomCap && !needPressure) {
                continue;
            }
            int freed = coarsenParent(cand.parent(), cache, retireSet, unhideSet, hideSet, plannedHides);
            if (freed > 0) {
                retiredByCoarsen += freed;
                if (cand.zoomBoosted()) {
                    zoomExtraCount = Math.max(0, zoomExtraCount - freed);
                }
                stats[0]++;
                coarsenOps++;
                if (!cand.distanceEligible() && !overZoomCap && retiredByCoarsen >= pressureRetireNeeded) {
                    break;
                }
                if (coarsenOps >= maxCoarsenOps && retiredByCoarsen >= pressureRetireNeeded) {
                    break;
                }
            }
        }
        return zoomExtraCount;
    }

    private static List<CoarsenCandidate> collectCoarsenCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            List<Long> descScratch,
            Set<Long> retireSet,
            Set<Long> unhideSet) {
        List<CoarsenCandidate> candidates = new ArrayList<>();
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || e.childCount == 0
                    || containsKey(retireSet, e.tieredKey)
                    || containsKey(unhideSet, e.tieredKey)
                    || !hasNonRetiredChild(e, retireSet)) {
                continue;
            }
            if (e.nodeShift > 0 && classifyL0Coverage(e.canonicalKey, mask, dataSource) != L0Coverage.NONE) {
                continue;
            }
            if (e.nodeShift == 0 && mask.isL0Known(
                    PackedNodeKey.originSectionX(e.canonicalKey),
                    PackedNodeKey.originSectionY(e.canonicalKey),
                    PackedNodeKey.originSectionZ(e.canonicalKey))) {
                continue;
            }
            // Fast conservative rejection when no pressure coarsen is needed and zoom is inactive:
            // since concave deltaGain <= 1.25, nodes well inside ringR cannot coarsen by distance.
            if (directive.targetRetireSlots() == 0 && !camera.zoomActive()) {
                double rawDist = nearestHorizDist(e.canonicalKey, camera);
                double minDistToCoarsen = e.nodeShift == 0
                        ? radii.r1Fine1mBlocks()
                        : ringRadiusForLod(e.lodLevel - 1, radii);
                if (rawDist <= minDistToCoarsen) {
                    continue;
                }
            }
            LodDesiredField.DesiredNodeResult desired = evaluateWithData(camera, radii, e.canonicalKey, dataSource);
            double dist = desired.nearestDistMeters();
            boolean distanceEligible;
            if (e.nodeShift == 0) {
                double thresh = radii.r1Fine1mBlocks()
                        + (directive.admissionPaused() ? 0.0 : COARSEN_DISTANCE_HYSTERESIS_METERS);
                distanceEligible = !desired.fine1mDesired() && dist > thresh;
            } else {
                double ringR = ringRadiusForLod(e.lodLevel - 1, radii);
                double hyst = (directive.admissionPaused() || !camera.zoomActive())
                        ? 0.0 : COARSEN_DISTANCE_HYSTERESIS_METERS;
                distanceEligible = desired.desiredLod() >= e.lodLevel && (dist > ringR + hyst || !desired.zoomBoosted());
            }
            descScratch.clear();
            collectNonRetiredDescendants(e.tieredKey, cache, retireSet, descScratch);
            if (descScratch.isEmpty()) {
                continue;
            }
            boolean anyZoomChild = hasAnyZoomBoostedDescendant(descScratch, cache);
            candidates.add(new CoarsenCandidate(e, dist, descScratch.size(), anyZoomChild, distanceEligible));
        }
        candidates.sort((a, b) -> {
            if (a.distanceEligible() != b.distanceEligible()) {
                return a.distanceEligible() ? -1 : 1;
            }
            int cmpShift = Integer.compare(a.parent().nodeShift, b.parent().nodeShift);
            if (cmpShift != 0) {
                return cmpShift;
            }
            return Double.compare(b.distMeters(), a.distMeters());
        });
        return candidates;
    }

    private static void passThroughCowReplacements(
            List<UploadTicket> cowReplacementTickets,
            PyramidResidencyCache cache,
            Set<Long> retireSet,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads) {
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
                plannedUploads.add(new PlannedUpload(
                        cow, existing.parentTieredKey, existing.state,
                        existing.zoomBoosted, existing.hiddenByL0, false));
            }
        }
    }

    private static void upgradeDerivedNodesToNative(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            Set<Long> retireSet,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads) {
        int upgraded = 0;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (upgraded >= 64) {
                break;
            }
            if (!e.derivedChild || containsKey(retireSet, e.tieredKey)) {
                continue;
            }
            if (!dataSource.hasNodeData(e.canonicalKey, e.tier)) {
                continue;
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
            plannedUploads.add(new PlannedUpload(
                    nativeReplace, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
            upgraded++;
        }
    }

    private static int processUrgentRdEdgeUpdates(
            long frameIndex,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int physicalBudget,
            List<PyramidResidencyCache.NodeEntry> remainingVacatedParents,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> uploadedKeySet,
            Set<Long> hideSet,
            Set<Long> unhideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet,
            int[] stats) {
        int remaining = physicalBudget;
        int totalUsed = 0;
        for (PyramidResidencyCache.NodeEntry parent : remainingVacatedParents) {
            if (retireSet.contains(parent.tieredKey) || unhideSet.contains(parent.tieredKey)) {
                continue;
            }
            int used = fillMissingSubCells(
                    parent, frameIndex, cache, mask, dataSource, remaining,
                    uploads, plannedUploads, uploadedKeySet, hideSet, plannedHides, retireSet, stats);
            if (used < 0) {
                L0Coverage cov = classifyL0Coverage(parent.canonicalKey, mask, dataSource);
                if (cov == L0Coverage.NONE) {
                    if (coarsenParent(parent, cache, retireSet, unhideSet, hideSet, plannedHides) > 0) {
                        stats[0]++;
                    }
                }
                // If parent is still DORMANT_HIDDEN and straddling L0 while a vacated sibling waits on
                // N+3 quarantine or async disk load, keep existing siblings visible and retry next frame
                // rather than nuking the entire 256 m owning root subtree.
            } else {
                remaining = Math.max(0, remaining - used);
                totalUsed += used;
            }
        }
        for (PyramidResidencyCache.NodeEntry straddler : urgentSplitNodes) {
            if (retireSet.contains(straddler.tieredKey) || unhideSet.contains(straddler.tieredKey)) {
                continue;
            }
            int used = splitStraddlingNodeRecursively(
                    straddler.tieredKey, straddler.canonicalKey, straddler.nodeShift, straddler.lodLevel,
                    straddler.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                    frameIndex, cache, mask, dataSource, remaining,
                    uploads, plannedUploads, uploadedKeySet, hideSet, plannedHides, retireSet, stats);
            if (used < 0) {
                retireOwningRootSubtree(straddler, cache, retireSet, unhideSet, hideSet, plannedHides);
            } else {
                remaining = Math.max(0, remaining - used);
                totalUsed += used;
            }
        }
        return totalUsed;
    }

    private static void pruneUploadsUnderRetiredAncestors(
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet) {
        if (retireSet.isEmpty() || plannedUploads.isEmpty()) {
            return;
        }
        Set<Long> dropped = new HashSet<>();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (PlannedUpload pu : plannedUploads) {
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
        if (dropped.isEmpty()) {
            return;
        }
        plannedUploads.removeIf(pu -> dropped.contains(pu.ticket().tieredNodeKey()));
        uploads.removeIf(ut -> dropped.contains(ut.tieredNodeKey()));
        hideSet.removeAll(dropped);
        plannedHides.removeIf(ph -> dropped.contains(ph.tieredKey()));
    }

    private static int admitNewInHorizonRoots(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int budget,
            int physicalBudget,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> uploadedKeySet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet,
            int[] stats) {
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        ResidencyTier rootTier = rootShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int rootExtSec = 1 << rootShift;
        int camSx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camSz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        int hRad = camera.horizonRadiusChunks();
        double horizonMeters = hRad * 16.0;

        int minNx = Math.floorDiv(camSx - hRad, rootExtSec);
        int maxNx = Math.floorDiv(camSx + hRad, rootExtSec);
        int minNz = Math.floorDiv(camSz - hRad, rootExtSec);
        int maxNz = Math.floorDiv(camSz + hRad, rootExtSec);
        int minNy = Math.floorDiv(camera.minSecY(), rootExtSec);
        int maxNy = Math.floorDiv(camera.maxSecY(), rootExtSec);

        record RootCand(long canonicalKey, long tieredKey, double distMeters, L0Coverage cov) {
        }
        List<RootCand> candidates = new ArrayList<>();
        List<Long> missingRootBlocksForL1Fallback = null;
        for (int nx = minNx; nx <= maxNx; nx++) {
            for (int nz = minNz; nz <= maxNz; nz++) {
                for (int ny = minNy; ny <= maxNy; ny++) {
                    long canonical = PackedNodeKey.pack(rootShift, nx, nz, ny);
                    long tiered = PackedNodeKey.withTier(canonical, rootTier);
                    if (cache.isResident(tiered) || cache.isInQuarantine(tiered) || containsKey(uploadedKeySet, tiered)) {
                        continue;
                    }
                    double dist = nearestHorizDist(canonical, camera);
                    if (dist > horizonMeters) {
                        continue;
                    }
                    if (!dataSource.hasNonEmptyTerrainInBounds(canonical)) {
                        if (rootShift > 0 && dist <= radii.r1Blocks()) {
                            if (missingRootBlocksForL1Fallback == null) {
                                missingRootBlocksForL1Fallback = new ArrayList<>(8);
                            }
                            missingRootBlocksForL1Fallback.add(canonical);
                        }
                        continue;
                    }
                    if (rootShift > 0 && cache.hasAnyResidentInBounds(canonical)) {
                        // Already partially covered by fallback L1 roots in this block; continue admitting
                        // any newly unloaded L1 sections in this block without double-uploading rootShift.
                        if (dist <= radii.r1Blocks()) {
                            if (missingRootBlocksForL1Fallback == null) {
                                missingRootBlocksForL1Fallback = new ArrayList<>(8);
                            }
                            missingRootBlocksForL1Fallback.add(canonical);
                        }
                        continue;
                    }
                    if (!dataSource.hasNodeData(canonical, rootTier)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(canonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        continue; // Completely covered by L0; no need to spend a VRAM slot until L0 recedes.
                    }
                    candidates.add(new RootCand(canonical, tiered, dist, cov));
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(RootCand::distMeters));

        int remaining = budget;
        int remPhysical = physicalBudget;
        for (RootCand cand : candidates) {
            if (remaining <= 0 && remPhysical <= 0) {
                break;
            }
            if (cand.cov() == L0Coverage.NONE) {
                if (remaining <= 0) {
                    continue;
                }
                UploadTicket ticket = buildNativeTicket(
                        cand.canonicalKey(), rootTier, camera.maxActiveLod(), rootShift, false, frameIndex, dataSource);
                uploads.add(ticket);
                uploadedKeySet.add(cand.tieredKey());
                plannedUploads.add(new PlannedUpload(
                        ticket, PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                remaining--;
                remPhysical--;
            } else {
                // Partial L0 straddle on new root: bootstrap root (hidden) + non-L0 children atomically.
                // Allow urgent RD-edge bootstrap up to min(remPhysical, max(remaining, 256)) so a straddling
                // L4 root around RD never starves behind a smaller per-frame pacing cap.
                int straddleCap = Math.min(remPhysical, Math.max(remaining, 256));
                if (straddleCap <= 1) {
                    continue;
                }
                List<UploadTicket> subUploads = new ArrayList<>();
                List<PlannedUpload> subPlanned = new ArrayList<>();
                List<Long> subHides = new ArrayList<>();
                int[] localDerived = {0};
                UploadTicket rootTicket = buildNativeTicket(
                        cand.canonicalKey(), rootTier, camera.maxActiveLod(), rootShift, false, frameIndex, dataSource);
                subUploads.add(rootTicket);
                subPlanned.add(new PlannedUpload(
                        rootTicket, PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false, true));
                subHides.add(cand.tieredKey());

                boolean ok = collectRecursiveSplitForBootstrap(
                        cand.tieredKey(), cand.canonicalKey(), rootShift, camera.maxActiveLod(),
                        frameIndex, cache, mask, dataSource, straddleCap,
                        subUploads, subPlanned, subHides, uploadedKeySet, retireSet, localDerived);
                if (ok && subUploads.size() <= straddleCap) {
                    uploads.addAll(subUploads);
                    for (UploadTicket ut : subUploads) {
                        uploadedKeySet.add(ut.tieredNodeKey());
                    }
                    plannedUploads.addAll(subPlanned);
                    for (long hk : subHides) {
                        hideSet.add(hk);
                        plannedHides.add(new PlannedHide(hk, false, true, false, true, true));
                    }
                    stats[1] += localDerived[0];
                    remaining = Math.max(0, remaining - subUploads.size());
                    remPhysical = Math.max(0, remPhysical - subUploads.size());
                }
            }
        }

        // Fallback for freshly warmed RAM-only L1 chunks whose coarse L4 parent has not rolled up yet.
        if (missingRootBlocksForL1Fallback != null && remaining > 0) {
            for (long missingRoot : missingRootBlocksForL1Fallback) {
                if (remaining <= 0) {
                    break;
                }
                int x0 = PackedNodeKey.originSectionX(missingRoot);
                int y0 = Math.max(camera.minSecY(), PackedNodeKey.originSectionY(missingRoot));
                int z0 = PackedNodeKey.originSectionZ(missingRoot);
                int ext = PackedNodeKey.extentSections(missingRoot);
                int y1 = Math.min(camera.maxSecY() + 1, PackedNodeKey.originSectionY(missingRoot) + ext);
                for (int sx = x0; sx < x0 + ext && remaining > 0; sx++) {
                    for (int sz = z0; sz < z0 + ext && remaining > 0; sz++) {
                        for (int sy = y0; sy < y1 && remaining > 0; sy++) {
                            if (mask.isL0Known(sx, sy, sz)) {
                                continue;
                            }
                            long secCanonical = PackedNodeKey.packLod0(sx, sy, sz);
                            long secTiered = PackedNodeKey.withTier(secCanonical, ResidencyTier.L1_2M);
                            if (cache.isResident(secTiered) || cache.isInQuarantine(secTiered)
                                    || containsKey(uploadedKeySet, secTiered)) {
                                continue;
                            }
                            if (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)) {
                                continue;
                            }
                            UploadTicket ticket = buildNativeTicket(
                                    secCanonical, ResidencyTier.L1_2M, 1, 0, false, frameIndex, dataSource);
                            uploads.add(ticket);
                            uploadedKeySet.add(secTiered);
                            plannedUploads.add(new PlannedUpload(
                                    ticket, PyramidResidencyCache.NO_PARENT,
                                    PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                            remaining--;
                        }
                    }
                }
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
            PyramidResidencyCache cache,
            DualWatermarkPressureController.ControlDirective directive,
            int budget,
            int physicalBudget,
            int currentZoomExtra,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> uploadedKeySet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet,
            int[] stats) {
        List<RefineCandidate> candidates = new ArrayList<>();
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE
                    || containsKey(retireSet, e.tieredKey)
                    || containsKey(hideSet, e.tieredKey)) {
                continue;
            }
            if (e.nodeShift == 0 && (e.tier != ResidencyTier.L1_2M || e.derivedChild || !camera.allowFine1m())) {
                continue;
            }
            // Fast conservative rejection when zoom is inactive: concave deltaGain <= 1.25.
            if (!camera.zoomActive()) {
                double rawDist = nearestHorizDist(e.canonicalKey, camera);
                double maxRefineDist = (e.nodeShift == 0
                        ? radii.r1Fine1mBlocks()
                        : ringRadiusForLod(e.lodLevel - 1, radii)) * 1.26;
                if (rawDist > maxRefineDist) {
                    continue;
                }
            }
            LodDesiredField.DesiredNodeResult desired = evaluateWithData(camera, radii, e.canonicalKey, dataSource);
            if (e.nodeShift == 0) {
                if (e.tier == ResidencyTier.L1_2M
                        && !e.derivedChild
                        && desired.fine1mDesired()
                        && dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                    candidates.add(new RefineCandidate(e, desired, true));
                }
            } else if (desired.desiredLod() < e.lodLevel) {
                candidates.add(new RefineCandidate(e, desired, false));
            }
        }

        candidates.sort((a, b) -> {
            if (a.desired().zoomBoosted() != b.desired().zoomBoosted()) {
                return a.desired().zoomBoosted() ? -1 : 1;
            }
            return Double.compare(a.desired().nearestDistMeters(), b.desired().nearestDistMeters());
        });

        int remaining = budget;
        int remPhysical = physicalBudget;
        int zoomExtra = currentZoomExtra;
        for (RefineCandidate cand : candidates) {
            if (remaining <= 0) {
                break;
            }
            PyramidResidencyCache.NodeEntry parent = cand.node();
            boolean zoomDriven = cand.desired().zoomBoosted()
                    && (!cand.fine1mUpgrade() && cand.desired().nearestDistMeters() > ringRadiusForLod(parent.lodLevel - 1, radii));
            if (zoomDriven && !directive.allowZoomBoost()) {
                continue;
            }

            if (cand.fine1mUpgrade()) {
                long childTiered = PackedNodeKey.withTier(parent.canonicalKey, ResidencyTier.L1_1M);
                if (cache.isResident(childTiered) || cache.isInQuarantine(childTiered) || uploadedKeySet.contains(childTiered)) {
                    continue;
                }
                if (zoomDriven && zoomExtra + 1 > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS) {
                    continue;
                }
                UploadTicket ticket = buildNativeTicket(
                        parent.canonicalKey, ResidencyTier.L1_1M, 1, 0, true, frameIndex, dataSource);
                uploads.add(ticket);
                uploadedKeySet.add(childTiered);
                plannedUploads.add(new PlannedUpload(
                        ticket, parent.tieredKey, PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        zoomDriven, false, false));
                recordHide(parent, false, true, hideSet, plannedHides);
                remaining--;
                remPhysical--;
                if (zoomDriven) {
                    zoomExtra++;
                }
            } else {
                List<UploadTicket> childTickets = new ArrayList<>();
                List<PlannedUpload> childPlanned = new ArrayList<>();
                int[] localDerived = {0};
                boolean[] skippedAnyL0 = {false};
                boolean ready = buildDirectChildrenForRefine(
                        parent.tieredKey, parent.canonicalKey, parent.nodeShift, parent.lodLevel,
                        zoomDriven, frameIndex, cache, mask, dataSource,
                        childTickets, childPlanned, uploadedKeySet, localDerived, skippedAnyL0);
                int maxAtomicRefine = uploads.isEmpty() ? Math.min(remPhysical, Math.max(remaining, 256)) : remaining;
                if (!ready || childTickets.isEmpty() || childTickets.size() > maxAtomicRefine) {
                    continue;
                }
                if (zoomDriven && zoomExtra + childTickets.size() > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS) {
                    continue;
                }
                uploads.addAll(childTickets);
                for (UploadTicket ut : childTickets) {
                    uploadedKeySet.add(ut.tieredNodeKey());
                }
                plannedUploads.addAll(childPlanned);
                hideSet.add(parent.tieredKey);
                plannedHides.add(new PlannedHide(
                        parent.tieredKey, false, true,
                        parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false, skippedAnyL0[0]));
                stats[1] += localDerived[0];
                remaining = Math.max(0, remaining - childTickets.size());
                remPhysical = Math.max(0, remPhysical - childTickets.size());
                if (zoomDriven) {
                    zoomExtra += childTickets.size();
                }
            }
        }
    }

    private static boolean buildDirectChildrenForRefine(
            long parentTieredKey,
            long parentCanonicalKey,
            int parentShift,
            int parentLod,
            boolean zoomBoosted,
            long frameIndex,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            List<UploadTicket> outUploads,
            List<PlannedUpload> outPlanned,
            Set<Long> uploadedKeySet,
            int[] outDerivedCount,
            boolean[] outSkippedAnyL0) {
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
                    if (!dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        outSkippedAnyL0[0] = true;
                        continue;
                    }
                    if (cov == L0Coverage.PARTIAL && childShift > 0) {
                        // Partial L0 straddle handled by urgent recursive split, not simple refine.
                        return false;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (cache.isInQuarantine(childTiered) || cache.isResident(childTiered) || uploadedKeySet.contains(childTiered)) {
                        return false;
                    }
                    // For non-urgent paced refinement, require native data in RAM (hasNodeData schedules async disk load)
                    // so the already-resident parent remains seamlessly visible for 1-2 frames instead of minting coarse derived proxies.
                    if (!dataSource.hasNodeData(childCanonical, childTier)) {
                        return false;
                    }
                    UploadTicket ticket = buildNativeTicket(
                            childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                    outUploads.add(ticket);
                    outPlanned.add(new PlannedUpload(
                            ticket, parentTieredKey, PyramidResidencyCache.NodeResidencyState.ACTIVE,
                            zoomBoosted, false, false));
                }
            }
        }
        return true;
    }

    private static int splitStraddlingNodeRecursively(
            long parentTieredKey,
            long parentCanonicalKey,
            int parentShift,
            int parentLod,
            boolean parentWasActive,
            long frameIndex,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budget,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> uploadedKeySet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet,
            int[] stats) {
        List<UploadTicket> subUploads = new ArrayList<>();
        List<PlannedUpload> subPlanned = new ArrayList<>();
        List<Long> subHides = new ArrayList<>();
        int[] localDerived = {0};
        boolean ok = collectRecursiveSplitForBootstrap(
                parentTieredKey, parentCanonicalKey, parentShift, parentLod,
                frameIndex, cache, mask, dataSource, budget,
                subUploads, subPlanned, subHides, uploadedKeySet, retireSet, localDerived);
        if (!ok || subUploads.size() > budget) {
            return -1;
        }
        uploads.addAll(subUploads);
        for (UploadTicket ut : subUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(subPlanned);
        hideSet.add(parentTieredKey);
        plannedHides.add(new PlannedHide(parentTieredKey, false, true, parentWasActive, true, true));
        for (long hk : subHides) {
            hideSet.add(hk);
            plannedHides.add(new PlannedHide(hk, false, true, false, true, true));
        }
        stats[1] += localDerived[0];
        return subUploads.size();
    }

    private static boolean collectRecursiveSplitForBootstrap(
            long parentTieredKey,
            long parentCanonicalKey,
            int parentShift,
            int parentLod,
            long frameIndex,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budgetLimit,
            List<UploadTicket> subUploads,
            List<PlannedUpload> subPlanned,
            List<Long> subHides,
            Set<Long> globalUploadedKeys,
            Set<Long> retireSet,
            int[] localDerived) {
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
                    if (!dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (cache.isInQuarantine(childTiered) || retireSet.contains(childTiered)
                            || globalUploadedKeys.contains(childTiered)) {
                        return false;
                    }
                    if (subUploads.size() >= budgetLimit) {
                        return false;
                    }
                    if (cov == L0Coverage.PARTIAL && childShift > 0) {
                        if (!dataSource.hasNodeData(childCanonical, childTier)) {
                            return false;
                        }
                        UploadTicket midTicket = buildNativeTicket(
                                childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                        subUploads.add(midTicket);
                        subPlanned.add(new PlannedUpload(
                                midTicket, parentTieredKey,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false, true));
                        subHides.add(childTiered);
                        if (!collectRecursiveSplitForBootstrap(
                                childTiered, childCanonical, childShift, childLod,
                                frameIndex, cache, mask, dataSource, budgetLimit,
                                subUploads, subPlanned, subHides, globalUploadedKeys, retireSet, localDerived)) {
                            return false;
                        }
                    } else {
                        ChildTicketOutcome outcome = buildChildTicketOrDerived(
                                parentCanonicalKey, parentLod, childCanonical, childTier, childLod, childShift,
                                frameIndex, mask, dataSource, localDerived);
                        if (outcome.unavailable()) {
                            return false;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        subUploads.add(ticket);
                        subPlanned.add(new PlannedUpload(
                                ticket, parentTieredKey,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, true));
                    }
                }
            }
        }
        return true;
    }

    private static int fillMissingSubCells(
            PyramidResidencyCache.NodeEntry parent,
            long frameIndex,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int budget,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            Set<Long> uploadedKeySet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides,
            Set<Long> retireSet,
            int[] stats) {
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
        List<UploadTicket> localUploads = new ArrayList<>();
        List<PlannedUpload> localPlanned = new ArrayList<>();
        List<Long> localHides = new ArrayList<>();
        int[] localDerived = {0};

        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sy = y0; sy < y0 + ext; sy += step) {
                for (int sz = z0; sz < z0 + ext; sz += step) {
                    long childCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    if (!dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (cache.isResident(childTiered) && !retireSet.contains(childTiered)) {
                        continue;
                    }
                    if (cache.isInQuarantine(childTiered) || uploadedKeySet.contains(childTiered)) {
                        return -1;
                    }
                    if (localUploads.size() >= budget) {
                        return -1;
                    }
                    if (cov == L0Coverage.PARTIAL && childShift > 0) {
                        if (!dataSource.hasNodeData(childCanonical, childTier)) {
                            return -1;
                        }
                        UploadTicket mid = buildNativeTicket(
                                childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                        localUploads.add(mid);
                        localPlanned.add(new PlannedUpload(
                                mid, parent.tieredKey,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false, true));
                        localHides.add(childTiered);
                        boolean ok = collectRecursiveSplitForBootstrap(
                                childTiered, childCanonical, childShift, childLod,
                                frameIndex, cache, mask, dataSource, budget,
                                localUploads, localPlanned, localHides, uploadedKeySet, retireSet, localDerived);
                        if (!ok || localUploads.size() > budget) {
                            return -1;
                        }
                    } else {
                        ChildTicketOutcome outcome = buildChildTicketOrDerived(
                                parent.canonicalKey, parent.lodLevel, childCanonical, childTier, childLod, childShift,
                                frameIndex, mask, dataSource, localDerived);
                        if (outcome.unavailable()) {
                            return -1;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        localUploads.add(ticket);
                        localPlanned.add(new PlannedUpload(
                                ticket, parent.tieredKey,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, true));
                    }
                }
            }
        }
        uploads.addAll(localUploads);
        for (UploadTicket ut : localUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(localPlanned);
        for (long hk : localHides) {
            hideSet.add(hk);
            plannedHides.add(new PlannedHide(hk, false, true, false, true, true));
        }
        stats[1] += localDerived[0];
        return localUploads.size();
    }

    private static ChildTicketOutcome buildChildTicketOrDerived(
            long parentCanonicalKey,
            int parentLod,
            long childCanonicalKey,
            ResidencyTier childTier,
            int childLod,
            int childShift,
            long frameIndex,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            int[] outDerivedCount) {
        long strippedChild = PackedNodeKey.stripTier(childCanonicalKey);
        if (dataSource.hasNodeData(strippedChild, childTier)) {
            return ChildTicketOutcome.ready(buildNativeTicket(
                    strippedChild, childTier, childLod, childShift, false, frameIndex, dataSource));
        }
        // Missing native L1 sibling: synthesize memory-only DERIVED Clip-Derived Child from RAM-cached parent!
        long strippedParent = PackedNodeKey.stripTier(parentCanonicalKey);
        VclodV5Codec.PageNodeEntry parentEntry = dataSource.cachedParentEntry(strippedParent);
        if (parentEntry == null) {
            return ChildTicketOutcome.UNAVAILABLE;
        }
        int exposedFaceMask6 = computeExposedSiblingFaceMask6(strippedChild, mask);
        ClipDerivedChildBuilder.ClipDerivedChild derived =
                ClipDerivedChildBuilder.buildFromParent(parentEntry, strippedChild, exposedFaceMask6);
        if (derived.voxelQuadCount() <= 0) {
            return ChildTicketOutcome.EMPTY_AIR;
        }
        outDerivedCount[0]++;
        return ChildTicketOutcome.ready(derived.toUploadTicket(frameIndex, false));
    }

    private static int computeExposedSiblingFaceMask6(long childCanonicalKey, ColumnEmptyMaskView mask) {
        int sx = PackedNodeKey.originSectionX(childCanonicalKey);
        int sy = PackedNodeKey.originSectionY(childCanonicalKey);
        int sz = PackedNodeKey.originSectionZ(childCanonicalKey);
        int ext = PackedNodeKey.extentSections(childCanonicalKey);
        int faceMask = 0;
        if (mask.hasAnyL0InBounds(sx + ext, sx + ext + 1, sy, sy + ext, sz, sz + ext)) {
            faceMask |= (1 << QuadDirection.EAST.dir());
        }
        if (mask.hasAnyL0InBounds(sx - 1, sx, sy, sy + ext, sz, sz + ext)) {
            faceMask |= (1 << QuadDirection.WEST.dir());
        }
        if (mask.hasAnyL0InBounds(sx, sx + ext, sy, sy + ext, sz + ext, sz + ext + 1)) {
            faceMask |= (1 << QuadDirection.SOUTH.dir());
        }
        if (mask.hasAnyL0InBounds(sx, sx + ext, sy, sy + ext, sz - 1, sz)) {
            faceMask |= (1 << QuadDirection.NORTH.dir());
        }
        return faceMask;
    }

    private static UploadTicket buildNativeTicket(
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

    private static int coarsenParent(
            PyramidResidencyCache.NodeEntry parent,
            PyramidResidencyCache cache,
            Set<Long> retireSet,
            Set<Long> unhideSet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides) {
        List<Long> desc = new ArrayList<>();
        collectNonRetiredDescendants(parent.tieredKey, cache, retireSet, desc);
        if (desc.isEmpty()) {
            return 0;
        }
        for (long dk : desc) {
            retireSet.add(dk);
            unhideSet.remove(dk);
            hideSet.remove(dk);
        }
        hideSet.remove(parent.tieredKey);
        plannedHides.removeIf(h -> h.tieredKey() == parent.tieredKey || retireSet.contains(h.tieredKey()));
        unhideSet.add(parent.tieredKey);
        return desc.size();
    }

    private static void collectNonRetiredDescendants(
            long parentKey, PyramidResidencyCache cache, Set<Long> retireSet, List<Long> out) {
        PyramidResidencyCache.NodeEntry parent = cache.entry(parentKey);
        if (parent == null || parent.childCount == 0) {
            return;
        }
        for (int i = 0; i < parent.childCount; i++) {
            long ck = parent.childTieredKeys[i];
            if (!retireSet.contains(ck)) {
                collectNonRetiredDescendants(ck, cache, retireSet, out);
                out.add(ck);
            }
        }
    }

    private static boolean hasNonRetiredChild(PyramidResidencyCache.NodeEntry e, Set<Long> retireSet) {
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

    private static boolean containsKey(Set<Long> set, long key) {
        return !set.isEmpty() && set.contains(key);
    }

    private static boolean hasAnyZoomBoostedDescendant(List<Long> descKeys, PyramidResidencyCache cache) {
        for (long dk : descKeys) {
            PyramidResidencyCache.NodeEntry e = cache.entry(dk);
            if (e != null && e.zoomBoosted) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasUncoveredNonL0SubCell(
            PyramidResidencyCache.NodeEntry parent,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            Set<Long> retireSet) {
        if (parent.nodeShift <= 0) {
            return false;
        }
        int childShift = parent.nodeShift == 2 ? 0 : (parent.nodeShift - 1);
        ResidencyTier childTier = childShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int x0 = PackedNodeKey.originSectionX(parent.canonicalKey);
        int y0 = PackedNodeKey.originSectionY(parent.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(parent.canonicalKey);
        int ext = PackedNodeKey.extentSections(parent.canonicalKey);
        int step = 1 << childShift;
        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sy = y0; sy < y0 + ext; sy += step) {
                for (int sz = z0; sz < z0 + ext; sz += step) {
                    long subCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    if (!dataSource.hasNonEmptyTerrainInBounds(subCanonical)) {
                        continue;
                    }
                    if (classifyL0Coverage(subCanonical, mask, dataSource) == L0Coverage.ALL_L0) {
                        continue;
                    }
                    long subTiered = PackedNodeKey.withTier(subCanonical, childTier);
                    if (!cache.isResident(subTiered) || retireSet.contains(subTiered)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private enum L0Coverage {
        NONE,
        PARTIAL,
        ALL_L0
    }

    private static void retireOwningRootSubtree(
            PyramidResidencyCache.NodeEntry node,
            PyramidResidencyCache cache,
            Set<Long> retireSet,
            Set<Long> unhideSet,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides) {
        PyramidResidencyCache.NodeEntry root = node;
        while (root.parentTieredKey != PyramidResidencyCache.NO_PARENT) {
            PyramidResidencyCache.NodeEntry p = cache.entry(root.parentTieredKey);
            if (p == null) {
                break;
            }
            root = p;
        }
        List<Long> desc = new ArrayList<>();
        collectNonRetiredDescendants(root.tieredKey, cache, retireSet, desc);
        for (long dk : desc) {
            retireSet.add(dk);
            unhideSet.remove(dk);
            hideSet.remove(dk);
        }
        retireSet.add(root.tieredKey);
        unhideSet.remove(root.tieredKey);
        hideSet.remove(root.tieredKey);
        plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
    }

    private static L0Coverage classifyL0Coverage(
            long canonicalKey, ColumnEmptyMaskView mask, PyramidDataSource dataSource) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int x0 = PackedNodeKey.originSectionX(stripped);
        int y0 = PackedNodeKey.originSectionY(stripped);
        int z0 = PackedNodeKey.originSectionZ(stripped);
        int ext = PackedNodeKey.extentSections(stripped);
        if (!mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return L0Coverage.NONE;
        }
        boolean sawL0 = false;
        boolean sawNonL0 = false;
        for (int sx = x0; sx < x0 + ext; sx++) {
            for (int sz = z0; sz < z0 + ext; sz++) {
                boolean colLive = mask.isColumnLiveLoaded(sx, sz);
                if (!colLive && sawNonL0) {
                    continue;
                }
                for (int sy = y0; sy < y0 + ext; sy++) {
                    if (colLive && mask.isL0Occupied(sx, sy, sz)) {
                        sawL0 = true;
                        if (sawNonL0) {
                            return L0Coverage.PARTIAL;
                        }
                        continue;
                    }
                    if (!dataSource.hasNonEmptyTerrainInBounds(PackedNodeKey.packLod0(sx, sy, sz))) {
                        continue;
                    }
                    if (colLive && mask.isL0Known(sx, sy, sz)) {
                        sawL0 = true;
                    } else {
                        sawNonL0 = true;
                    }
                    if (sawL0 && sawNonL0) {
                        return L0Coverage.PARTIAL;
                    }
                    if (!colLive) {
                        break;
                    }
                }
            }
        }
        if (sawL0) {
            return L0Coverage.ALL_L0;
        }
        return L0Coverage.NONE;
    }

    private static LodDesiredField.DesiredNodeResult evaluateWithData(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long canonicalKey,
            PyramidDataSource dataSource) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int dxz = dataSource.deltaXzU8(stripped);
        int dy = dataSource.deltaYU8(stripped);
        return LodDesiredField.evaluateNodeMeters(
                camera, radii, stripped,
                VclodV5Codec.decodeDeltaMeters(dxz),
                VclodV5Codec.decodeDeltaMeters(dy));
    }

    private static double ringRadiusForLod(int lodLevel, LodDesiredField.BaselineRingRadii radii) {
        return switch (lodLevel) {
            case 1 -> radii.r1Blocks();
            case 2 -> radii.r2Blocks();
            case 3 -> radii.r3Blocks();
            default -> radii.rMaxBlocks();
        };
    }

    private static double nearestHorizDist(long canonicalKey, LodDesiredField.CameraFieldInput camera) {
        double minX = PackedNodeKey.originSectionX(canonicalKey) * 16.0;
        double minZ = PackedNodeKey.originSectionZ(canonicalKey) * 16.0;
        double ext = PackedNodeKey.extentMeters(canonicalKey);
        double maxX = minX + ext;
        double maxZ = minZ + ext;
        double dx = camera.camX() < minX ? (minX - camera.camX()) : (camera.camX() > maxX ? (camera.camX() - maxX) : 0.0);
        double dz = camera.camZ() < minZ ? (minZ - camera.camZ()) : (camera.camZ() > maxZ ? (camera.camZ() - maxZ) : 0.0);
        return Math.hypot(dx, dz);
    }

    private static void recordHide(
            PyramidResidencyCache.NodeEntry e,
            boolean hiddenByL0,
            boolean forRefinement,
            Set<Long> hideSet,
            List<PlannedHide> plannedHides) {
        if (hideSet.add(e.tieredKey)) {
            plannedHides.add(new PlannedHide(
                    e.tieredKey, hiddenByL0, forRefinement,
                    e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false));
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
