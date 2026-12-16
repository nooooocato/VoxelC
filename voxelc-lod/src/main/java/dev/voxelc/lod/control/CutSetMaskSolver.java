package dev.voxelc.lod.control;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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

    /** Planned zero-VRAM, zero-quarantine in-place reparenting of an already-resident node. */
    record PlannedReparent(long childTieredKey, long newParentTieredKey) {
    }

    /** Immutable solver output pairing the emitted {@link CutSetDelta} with cache commit/rollback metadata. */
    public record SolvePlan(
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
            boolean hasPendingWork
    ) {
        /** Backwards-compatible 11-arg constructor defaulting {@code plannedReparents = List.of()}. */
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
            this(delta, plannedUploads, plannedHides, List.of(), plannedUnhides, plannedRetires,
                    retireReadyFrame, coarsenCount, derivedChildrenSynthesized,
                    l0SuppressedCount, l0UnhiddenCount, hasPendingWork);
        }
    }

    private record CoarsenCandidate(
            PyramidResidencyCache.NodeEntry parent,
            double distMeters,
            int descendantCount,
            boolean zoomBoosted,
            boolean distanceEligible
    ) {
    }

    private record CoarsenColumnGroup(
            List<CoarsenCandidate> members,
            boolean distanceEligible,
            int nodeShift,
            double maxDistMeters,
            boolean anyZoomBoosted
    ) {
    }

    private record RefineCandidate(
            PyramidResidencyCache.NodeEntry node,
            LodDesiredField.DesiredNodeResult desired,
            boolean fine1mUpgrade
    ) {
    }

    private record RefineColumnGroup(
            List<RefineCandidate> members,
            boolean fine1mUpgrade,
            boolean anyZoomBoosted,
            double minDistMeters
    ) {
    }

    private record FallbackColCand(
            int sx,
            int sz,
            int y0,
            int y1,
            double distSq,
            boolean rootIsResident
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
        return solve(
                frameIndex, worldEpoch, cache, camera, l0Mask, dataSource, directive,
                physicalSlotHeadroom, quarantineFrames, cowReplacementTickets, false);
    }

    /** Solves one frame's batched nested-monotone residency transitions, optionally scanning for newly baked data. */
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
        Objects.requireNonNull(cache, "cache");
        Objects.requireNonNull(camera, "camera");
        Objects.requireNonNull(dataSource, "dataSource");
        Objects.requireNonNull(directive, "directive");
        ColumnEmptyMaskView mask = l0Mask != null ? l0Mask : ColumnEmptyMaskView.EMPTY;
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camera);

        List<UploadTicket> uploads = new ArrayList<>();
        List<PlannedUpload> plannedUploads = new ArrayList<>();
        List<PlannedHide> plannedHides = new ArrayList<>();
        List<PlannedReparent> plannedReparents = new ArrayList<>();
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet uploadedKeySet = new PrimitiveLongHashSet(4);

        long retireReadyFrame = frameIndex + Math.max(1, quarantineFrames);
        double horizonMeters = camera.horizonRadiusChunks() * 16.0;
        double evictHorizonMeters = horizonMeters + ROOT_EVICT_HYSTERESIS_METERS;
        int[] stats = new int[4]; // [coarsenCount, derivedCount, l0Suppressed, l0Unhidden]
        boolean[] pendingWork = {false};

        // Phase 1: Out-of-horizon root eviction & expired/overlapped fallback L1 retirement (0 B allocation).
        List<Long> descScratch = new ArrayList<>();
        PrimitiveLongList primDescScratch = new PrimitiveLongList();
        LodDesiredField.MutableDesiredNodeResult desiredScratch = new LodDesiredField.MutableDesiredNodeResult();
        boolean hasFallbackL1Roots = evictOutOfHorizonRoots(
                cache, camera, radii, dataSource, directive, evictHorizonMeters, descScratch, retireSet);

        // Phase 2: Immediate L0 & l0CpuEmptyMask precedence reconciliation (0 B hides/unhides)
        // plus discovery of partial-L0 straddling nodes and newly-vacated/newly-baked sub-cells.
        List<PyramidResidencyCache.NodeEntry> urgentSplitNodes = new ArrayList<>();
        List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0 = new ArrayList<>();
        reconcileL0Precedence(
                cache, mask, dataSource, dataRevisionChanged, retireSet, hideSet, unhideSet, plannedHides,
                urgentSplitNodes, parentsWithVacatedL0, stats);

        // Phase 3: 0 B Coarsening (distance-based, zoom-exit, vacated-L0 full-coarsen, and pressure-driven).
        List<PyramidResidencyCache.NodeEntry> remainingVacatedParents = new ArrayList<>();
        int zoomExtraCount = runZeroByteCoarsening(
                cache, camera, radii, mask, dataSource, directive,
                parentsWithVacatedL0, remainingVacatedParents, primDescScratch, desiredScratch,
                retireSet, unhideSet, hideSet, plannedHides, stats, pendingWork);

        // Phase 4: Pass-through COW halo re-bake, DERIVED->NATIVE upgrades, and re-rolled super-node COW refreshes.
        passThroughCowReplacements(cowReplacementTickets, cache, retireSet, uploads, plannedUploads);
        upgradeDerivedNodesToNative(
                frameIndex, cache, dataSource, retireSet, unhideSet, hideSet, plannedHides,
                uploads, plannedUploads, pendingWork);
        if (dataRevisionChanged) {
            refreshUpdatedSuperNodesInPlace(
                    frameIndex, cache, dataSource, retireSet, unhideSet, hideSet,
                    uploads, plannedUploads, uploadedKeySet, pendingWork);
        }

        // Phase 5: Urgent RD-edge splits & missing-sibling fills (uses ClipDerivedChildBuilder when native L1 absent).
        int physicalBudget = Math.max(0, physicalSlotHeadroom);
        int pacedBudget = directive.admissionPaused() ? 0 : Math.min(directive.maxNewAdmissionSlots(), physicalBudget);
        int usedUrgent = processUrgentRdEdgeUpdates(
                frameIndex, cache, mask, dataSource, physicalBudget,
                remainingVacatedParents, urgentSplitNodes,
                uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, unhideSet, plannedHides, retireSet,
                stats, pendingWork);
        pacedBudget = Math.max(0, pacedBudget - usedUrgent);
        int remainingPhysical = Math.max(0, physicalBudget - usedUrgent);

        // Phase 6: Paced new root admissions & top-down refinements (strictly gated by !admissionPaused & pacedBudget).
        // Cap Phase 6 atomic bursts strictly below the 0.85 pause watermark (0.83 safety ceiling) so a single
        // straddling-root bootstrap or multi-slice refinement cannot bypass DualWatermarkPressureController's
        // post-unlatch ramp and trigger an immediate P_admit >= 0.85 bang-bang re-latch.
        double safeHeadroomFrac = Math.max(0.0, 0.83 - directive.pAdmit());
        double totalHeadroomFrac = Math.max(1e-6, 1.0 - directive.pAdmit());
        int safePauseBoundedCap = (int) Math.floor(physicalBudget * (safeHeadroomFrac / totalHeadroomFrac));
        int phase6Physical = Math.min(remainingPhysical, Math.max(pacedBudget, safePauseBoundedCap));
        if (!directive.admissionPaused() && pacedBudget > 0) {
            int beforeRoots = uploads.size();
            pacedBudget = admitNewInHorizonRoots(
                    frameIndex, camera, radii, mask, dataSource, dataRevisionChanged, cache, pacedBudget, phase6Physical,
                    uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, unhideSet, plannedHides, retireSet,
                    stats, pendingWork);
            phase6Physical = Math.max(0, phase6Physical - (uploads.size() - beforeRoots));
        }

        if (directive.allowRefinement() && pacedBudget > 0) {
            admitPacedRefinements(
                    frameIndex, camera, radii, mask, dataSource, cache, directive, pacedBudget, phase6Physical,
                    zoomExtraCount, hasFallbackL1Roots,
                    uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, plannedHides, retireSet,
                    stats, pendingWork);
        }

        pruneUploadsUnderRetiredAncestors(uploads, plannedUploads, plannedReparents, hideSet, plannedHides, retireSet);

        long[] hideKeys = hideSet.toArray();
        long[] unhideKeys = unhideSet.toArray();
        long[] retireKeys = retireSet.toArray();
        CutSetDelta delta = (uploads.isEmpty() && hideKeys.length == 0
                && unhideKeys.length == 0 && retireKeys.length == 0)
                ? CutSetDelta.EMPTY
                : new CutSetDelta(frameIndex, worldEpoch, uploads, hideKeys, unhideKeys, retireKeys);

        return new SolvePlan(
                delta,
                List.copyOf(plannedUploads),
                List.copyOf(plannedHides),
                List.copyOf(plannedReparents),
                unhideKeys,
                retireKeys,
                retireReadyFrame,
                stats[0],
                stats[1],
                stats[2],
                stats[3],
                pendingWork[0]);
    }

    private static boolean evictOutOfHorizonRoots(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            double evictHorizonMeters,
            List<Long> descScratch,
            PrimitiveLongHashSet retireSet) {
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        double fallbackMaxDist = radii.r1Blocks() + COARSEN_DISTANCE_HYSTERESIS_METERS;
        double evictHorizonSq = evictHorizonMeters * evictHorizonMeters;
        double fallbackMaxDistSq = fallbackMaxDist * fallbackMaxDist;
        boolean vramPressure = directive.pEvict() >= 0.75;
        List<Long> evictRoots = new ArrayList<>();
        boolean anySurvivingFallbackL1 = false;
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rootKey = cache.rootAt(i);
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root == null) {
                continue;
            }
            double distSq = nearestHorizDistSq(root.canonicalKey, camera);
            if (distSq > evictHorizonSq) {
                evictRoots.add(rootKey);
                continue;
            }
            if (rootShift > 0 && root.nodeShift == 0 && root.tier == ResidencyTier.L1_2M) {
                if (isOverlappedByResidentSuperNode(root.canonicalKey, rootShift, cache)) {
                    evictRoots.add(rootKey);
                    continue;
                }
                if (distSq > fallbackMaxDistSq) {
                    long owningSuperCanonical = PackedNodeKey.fromSection(
                            rootShift,
                            PackedNodeKey.originSectionX(root.canonicalKey),
                            PackedNodeKey.originSectionY(root.canonicalKey),
                            PackedNodeKey.originSectionZ(root.canonicalKey));
                    if (vramPressure || dataSource.hasNodeData(owningSuperCanonical, ResidencyTier.SUPER)) {
                        evictRoots.add(rootKey);
                        continue;
                    }
                }
                anySurvivingFallbackL1 = true;
            }
        }
        for (long rootKey : evictRoots) {
            descScratch.clear();
            cache.collectDescendants(rootKey, descScratch);
            retireSet.addAll(descScratch);
            retireSet.add(rootKey);
        }
        return anySurvivingFallbackL1;
    }

    private static boolean isOverlappedByResidentSuperNode(
            long canonicalSecKey, int rootShift, PyramidResidencyCache cache) {
        int sx = PackedNodeKey.originSectionX(canonicalSecKey);
        int sy = PackedNodeKey.originSectionY(canonicalSecKey);
        int sz = PackedNodeKey.originSectionZ(canonicalSecKey);
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancTiered = PackedNodeKey.withTier(
                    PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc != null && (anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE || pShift == 2)) {
                return true;
            }
        }
        return false;
    }

    private static void reconcileL0Precedence(
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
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
                        if (e.hiddenEmptyRefined) {
                            if (dataRevisionChanged
                                    && hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                                parentsWithVacatedL0.add(e);
                            }
                        } else {
                            unhideSet.add(e.tieredKey);
                            stats[3]++;
                        }
                    }
                } else {
                    urgentSplitNodes.add(e);
                }
            } else if ((e.hadL0SkippedChild || dataRevisionChanged)
                    && hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                parentsWithVacatedL0.add(e);
            }
        }
    }

    private static void reconcileShift0L0Precedence(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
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
                evaluateWithDataInto(camera, radii, parent.canonicalKey, dataSource, desiredScratch);
                if (directive.admissionPaused() || desiredScratch.desiredLod >= parent.lodLevel || pressureRetireNeeded > 0) {
                    int freed = coarsenParent(parent, cache, descScratch, retireSet, unhideSet, hideSet, plannedHides);
                    if (freed > 0) {
                        retiredByCoarsen += freed;
                        stats[0]++;
                        continue;
                    }
                }
            }
            remainingVacatedParents.add(parent);
        }

        List<CoarsenColumnGroup> coarsenGroups = groupCoarsenCandidatesByColumn(collectCoarsenCandidates(
                cache, camera, radii, mask, dataSource, directive, descScratch, desiredScratch, retireSet, unhideSet));

        int zoomExtraCount = cache.activeZoomExtraSlots();
        int maxCoarsenOps = Math.max(64, pressureRetireNeeded + 64);
        int coarsenOps = 0;
        for (CoarsenColumnGroup group : coarsenGroups) {
            boolean overZoomCap = group.anyZoomBoosted()
                    && (!camera.zoomActive() || zoomExtraCount > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS);
            boolean needPressure = retiredByCoarsen < pressureRetireNeeded;
            if (!group.distanceEligible() && !overZoomCap && !needPressure) {
                continue;
            }
            if (coarsenOps >= maxCoarsenOps && retiredByCoarsen >= pressureRetireNeeded) {
                pendingWork[0] = true;
                break;
            }
            int groupFreed = 0;
            for (CoarsenCandidate cand : group.members()) {
                if (retireSet.contains(cand.parent().tieredKey) || !hasNonRetiredChild(cand.parent(), retireSet)) {
                    continue;
                }
                int freed = coarsenParent(cand.parent(), cache, descScratch, retireSet, unhideSet, hideSet, plannedHides);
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
            if (groupFreed > 0 && !group.distanceEligible() && !overZoomCap && retiredByCoarsen >= pressureRetireNeeded) {
                break;
            }
        }
        return zoomExtraCount;
    }

    private static List<CoarsenColumnGroup> groupCoarsenCandidatesByColumn(List<CoarsenCandidate> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        Map<Long, List<CoarsenCandidate>> byCol = new LinkedHashMap<>();
        for (CoarsenCandidate cand : candidates) {
            long colKey = horizontalColumnGroupKey(cand.parent().canonicalKey, false);
            byCol.computeIfAbsent(colKey, _ -> new ArrayList<>(4)).add(cand);
        }
        List<CoarsenColumnGroup> groups = new ArrayList<>(byCol.size());
        for (List<CoarsenCandidate> members : byCol.values()) {
            boolean anyDist = false;
            boolean anyZoom = false;
            double maxDist = Double.NEGATIVE_INFINITY;
            int shift = members.get(0).parent().nodeShift;
            for (CoarsenCandidate c : members) {
                anyDist |= c.distanceEligible();
                anyZoom |= c.zoomBoosted();
                if (c.distMeters() > maxDist) {
                    maxDist = c.distMeters();
                }
            }
            groups.add(new CoarsenColumnGroup(members, anyDist, shift, maxDist, anyZoom));
        }
        groups.sort((a, b) -> {
            if (a.distanceEligible() != b.distanceEligible()) {
                return a.distanceEligible() ? -1 : 1;
            }
            int cmpShift = Integer.compare(a.nodeShift(), b.nodeShift());
            if (cmpShift != 0) {
                return cmpShift;
            }
            return Double.compare(b.maxDistMeters(), a.maxDistMeters());
        });
        return groups;
    }

    private static List<CoarsenCandidate> collectCoarsenCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        List<CoarsenCandidate> candidates = new ArrayList<>();
        PrimitiveLongHashSet blockedColumns = null;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || e.childCount == 0
                    || containsKey(retireSet, e.tieredKey)
                    || containsKey(unhideSet, e.tieredKey)
                    || !hasNonRetiredChild(e, retireSet)) {
                continue;
            }
            if (e.nodeShift > 0 && classifyL0Coverage(e.canonicalKey, mask, dataSource) != L0Coverage.NONE) {
                if (blockedColumns == null) {
                    blockedColumns = new PrimitiveLongHashSet(8);
                }
                blockedColumns.add(horizontalColumnGroupKey(e.canonicalKey, false));
                continue;
            }
            if (e.nodeShift == 0 && mask.isL0Known(
                    PackedNodeKey.originSectionX(e.canonicalKey),
                    PackedNodeKey.originSectionY(e.canonicalKey),
                    PackedNodeKey.originSectionZ(e.canonicalKey))) {
                continue;
            }
            // Fast conservative rejection when no pressure coarsen is needed and zoom is inactive:
            // since concave deltaGain <= 1.25, nodes well inside ringR cannot coarsen by distance
            // unless their farthest child extends past the outer ring cap.
            if (directive.targetRetireSlots() == 0 && !camera.zoomActive()) {
                double rawDist = nearestHorizDist(e.canonicalKey, camera);
                double minDistToCoarsen = e.nodeShift == 0
                        ? radii.r1Fine1mBlocks()
                        : ringRadiusForLod(e.lodLevel - 1, radii);
                if (rawDist <= minDistToCoarsen) {
                    if (e.nodeShift == 0) {
                        continue;
                    }
                    int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
                    double maxFarChildOffset = ((1 << e.nodeShift) - (1 << childShift)) * 22.627416997969522;
                    if (rawDist + maxFarChildOffset <= minDistToCoarsen * 1.25 + COARSEN_DISTANCE_HYSTERESIS_METERS) {
                        continue;
                    }
                }
            }
            evaluateWithDataInto(camera, radii, e.canonicalKey, dataSource, desiredScratch);
            double dist = desiredScratch.nearestDistMeters;
            boolean distanceEligible;
            if (e.nodeShift == 0) {
                double thresh = radii.r1Fine1mBlocks()
                        + (directive.admissionPaused() ? 0.0 : COARSEN_DISTANCE_HYSTERESIS_METERS);
                distanceEligible = !desiredScratch.fine1mDesired && dist > thresh;
            } else {
                double ringR = ringRadiusForLod(e.lodLevel - 1, radii);
                double hyst = directive.admissionPaused() ? 0.0 : COARSEN_DISTANCE_HYSTERESIS_METERS;
                int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
                boolean farChildOutOfRing = !desiredScratch.zoomBoosted
                        && dist >= ringR - 16.0
                        && farthestChildHorizDist(e.canonicalKey, childShift, camera)
                                > ringR * 1.25 + COARSEN_DISTANCE_HYSTERESIS_METERS;
                distanceEligible = farChildOutOfRing
                        || (desiredScratch.desiredLod >= e.lodLevel && dist > ringR + hyst);
            }
            descScratch.clear();
            collectNonRetiredDescendants(e.tieredKey, cache, retireSet, descScratch);
            if (descScratch.isEmpty()) {
                continue;
            }
            boolean anyZoomChild = hasAnyZoomBoostedDescendant(descScratch, cache);
            candidates.add(new CoarsenCandidate(e, dist, descScratch.size(), anyZoomChild, distanceEligible));
        }
        if (blockedColumns != null && !candidates.isEmpty()) {
            PrimitiveLongHashSet blocked = blockedColumns;
            candidates.removeIf(c -> blocked.contains(horizontalColumnGroupKey(c.parent().canonicalKey, false)));
        }
        return candidates;
    }

    private static void passThroughCowReplacements(
            List<UploadTicket> cowReplacementTickets,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet retireSet,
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
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            boolean[] pendingWork) {
        int upgraded = 0;
        boolean retiredObsolete = false;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (!e.derivedChild || containsKey(retireSet, e.tieredKey)) {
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
            if (upgraded >= 64) {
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
            plannedUploads.add(new PlannedUpload(
                    nativeReplace, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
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
    private static void refreshUpdatedSuperNodesInPlace(
            long frameIndex,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet hideSet,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            boolean[] pendingWork) {
        int refreshed = 0;
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.nodeShift <= 0
                    || e.derivedChild
                    || containsKey(retireSet, e.tieredKey)
                    || containsKey(uploadedKeySet, e.tieredKey)) {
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
            if (refreshed >= 64) {
                pendingWork[0] = true;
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
            plannedUploads.add(new PlannedUpload(
                    cow, e.parentTieredKey, e.state, e.zoomBoosted, e.hiddenByL0, false));
            if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    && !containsKey(unhideSet, e.tieredKey)) {
                hideSet.add(e.tieredKey);
            }
            refreshed++;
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
            List<PlannedReparent> plannedReparents,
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
            int used = fillMissingSubCells(
                    parent, frameIndex, cache, mask, dataSource, remaining,
                    uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, unhideSet, plannedHides, retireSet,
                    stats, pendingWork);
            if (used < 0) {
                L0Coverage cov = classifyL0Coverage(parent.canonicalKey, mask, dataSource);
                if (cov == L0Coverage.NONE) {
                    if (coarsenParent(parent, cache, new PrimitiveLongList(), retireSet, unhideSet, hideSet, plannedHides) > 0) {
                        stats[0]++;
                    }
                } else {
                    // Straddling parent waiting on N+3 quarantine or async disk load; retry next frame.
                    pendingWork[0] = true;
                }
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
                    uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, unhideSet, plannedHides, retireSet,
                    stats);
            if (used < 0) {
                // Keep the existing resident cut-set visible and retry next frame rather than nuking the
                // entire 256 m L4 root subtree on transient quarantine/async-load/budget waits.
                pendingWork[0] = true;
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
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet) {
        if (retireSet.isEmpty() || (plannedUploads.isEmpty() && plannedReparents.isEmpty())) {
            return;
        }
        PrimitiveLongHashSet dropped = new PrimitiveLongHashSet(16);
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

    private static int admitNewInHorizonRoots(
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            int budget,
            int physicalBudget,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        int rootShift = camera.maxActiveLod() <= 1 ? 0 : camera.maxActiveLod();
        ResidencyTier rootTier = rootShift == 0 ? ResidencyTier.L1_2M : ResidencyTier.SUPER;
        int rootExtSec = 1 << rootShift;
        int camSx = Math.floorDiv((int) Math.floor(camera.camX()), 16);
        int camSz = Math.floorDiv((int) Math.floor(camera.camZ()), 16);
        int hRad = camera.horizonRadiusChunks();
        double horizonMeters = hRad * 16.0;
        double horizonMetersSq = horizonMeters * horizonMeters;
        double r1BlocksSq = radii.r1Blocks() * radii.r1Blocks();

        int minNx = Math.floorDiv(camSx - hRad, rootExtSec);
        int maxNx = Math.floorDiv(camSx + hRad, rootExtSec);
        int minNz = Math.floorDiv(camSz - hRad, rootExtSec);
        int maxNz = Math.floorDiv(camSz + hRad, rootExtSec);
        int minNy = Math.floorDiv(camera.minSecY(), rootExtSec);
        int maxNy = Math.floorDiv(camera.maxSecY(), rootExtSec);

        List<RootCand> candidates = new ArrayList<>();
        List<Long> missingRootBlocksForL1Fallback = new ArrayList<>(8);
        long[] knownPages = dataSource.knownDataPageCoordsSnapshot();
        long gridSpan = (long) (maxNx - minNx + 1) * (long) (maxNz - minNz + 1);
        if (knownPages != null && gridSpan > (long) knownPages.length * 2L) {
            int rootsPerPage = Math.max(1, 16 >> rootShift);
            for (int p = 0; p < knownPages.length; p++) {
                long pk = knownPages[p];
                int px = (int) (pk >> 32);
                int pz = (int) pk;
                double pageDistSq = nearestHorizBoxDistSq(px * 256.0, pz * 256.0, 256.0, camera.camX(), camera.camZ());
                if (pageDistSq > horizonMetersSq) {
                    continue;
                }
                int rMinX = Math.max(minNx, px * rootsPerPage);
                int rMaxX = Math.min(maxNx, (px + 1) * rootsPerPage - 1);
                int rMinZ = Math.max(minNz, pz * rootsPerPage);
                int rMaxZ = Math.min(maxNz, (pz + 1) * rootsPerPage - 1);
                for (int nx = rMinX; nx <= rMaxX; nx++) {
                    for (int nz = rMinZ; nz <= rMaxZ; nz++) {
                        collectHorizonRootColumnCandidates(
                                rootShift, rootTier, rootExtSec, nx, nz, minNy, maxNy,
                                camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                                cache, uploadedKeySet, retireSet,
                                candidates, missingRootBlocksForL1Fallback, pendingWork);
                    }
                }
            }
        } else {
            for (int nx = minNx; nx <= maxNx; nx++) {
                int px = (nx << rootShift) >> 4;
                for (int nz = minNz; nz <= maxNz; nz++) {
                    int pz = (nz << rootShift) >> 4;
                    if (!dataSource.hasAnyDataInPage(px, pz)) {
                        continue;
                    }
                    collectHorizonRootColumnCandidates(
                            rootShift, rootTier, rootExtSec, nx, nz, minNy, maxNy,
                            camera, horizonMetersSq, r1BlocksSq, mask, dataSource, dataRevisionChanged,
                            cache, uploadedKeySet, retireSet,
                            candidates, missingRootBlocksForL1Fallback, pendingWork);
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(RootCand::distMeters));

        int remaining = budget;
        int remPhysical = physicalBudget;
        for (RootCand cand : candidates) {
            if (remaining <= 0 && remPhysical <= 0) {
                pendingWork[0] = true;
                break;
            }
            if (cand.handoffFallbackL1()) {
                // Zero-flash in-place reparenting: upload L4->L3->L2 as DORMANT_HIDDEN, reparent resident
                // fallback L1_2M nodes under L2 in-place (0 delete/re-upload/quarantine!), and upload only
                // missing siblings. Falls back to atomic single-root retire ONLY when intermediate L3/L2
                // nodes do not exist in dataSource (e.g., far-ring or super-only synthetic cache).
                int reparentCap = remPhysical;
                if (reparentCap <= 0) {
                    pendingWork[0] = true;
                    continue;
                }
                List<UploadTicket> subUploads = new ArrayList<>();
                List<PlannedUpload> subPlanned = new ArrayList<>();
                List<Long> subHides = new ArrayList<>();
                List<PlannedReparent> subReparents = new ArrayList<>();
                PrimitiveLongList subHiddenL0FallbackRetires = new PrimitiveLongList();
                int[] localDerived = {0};
                boolean[] missingIntermediateSuper = {false};
                UploadTicket rootTicket = buildNativeTicket(
                        cand.canonicalKey(), rootTier, camera.maxActiveLod(), rootShift, false, frameIndex, dataSource);
                subUploads.add(rootTicket);
                subPlanned.add(new PlannedUpload(
                        rootTicket, PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false,
                        cand.cov() == L0Coverage.PARTIAL));
                subHides.add(cand.tieredKey());

                boolean reparentOk = collectRecursiveSplitForBootstrap(
                        cand.tieredKey(), cand.canonicalKey(), rootShift, camera.maxActiveLod(),
                        frameIndex, cache, mask, dataSource, reparentCap, false, true,
                        subUploads, subPlanned, subHides, subReparents, subHiddenL0FallbackRetires,
                        uploadedKeySet, retireSet, localDerived, missingIntermediateSuper);
                if (reparentOk && subUploads.size() <= reparentCap) {
                    for (int ri = 0, rn = subHiddenL0FallbackRetires.size(); ri < rn; ri++) {
                        long fk = subHiddenL0FallbackRetires.get(ri);
                        retireSet.add(fk);
                        hideSet.remove(fk);
                        unhideSet.remove(fk);
                    }
                    if (!subHiddenL0FallbackRetires.isEmpty()) {
                        plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
                    }
                    uploads.addAll(subUploads);
                    for (UploadTicket ut : subUploads) {
                        uploadedKeySet.add(ut.tieredNodeKey());
                    }
                    plannedUploads.addAll(subPlanned);
                    plannedReparents.addAll(subReparents);
                    boolean hadL0 = cand.cov() == L0Coverage.PARTIAL;
                    for (long hk : subHides) {
                        hideSet.add(hk);
                        plannedHides.add(new PlannedHide(hk, false, true, false, hadL0, hadL0));
                    }
                    stats[1] += localDerived[0];
                    remaining = Math.max(0, remaining - subUploads.size());
                    remPhysical = Math.max(0, remPhysical - subUploads.size());
                } else if (missingIntermediateSuper[0] && cand.cov() == L0Coverage.NONE && remaining > 0) {
                    // Intermediate L3/L2 genuinely absent from dataSource: atomic single-frame root handoff.
                    PrimitiveLongList handoffRetires = new PrimitiveLongList();
                    collectNonRetiredFallbackRootsInBounds(cand.canonicalKey(), cache, retireSet, handoffRetires);
                    for (int ri = 0, rn = handoffRetires.size(); ri < rn; ri++) {
                        long fk = handoffRetires.get(ri);
                        retireSet.add(fk);
                        hideSet.remove(fk);
                        unhideSet.remove(fk);
                    }
                    plannedHides.removeIf(h -> retireSet.contains(h.tieredKey()));
                    uploads.add(rootTicket);
                    uploadedKeySet.add(cand.tieredKey());
                    plannedUploads.add(new PlannedUpload(
                            rootTicket, PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                    remaining--;
                    remPhysical--;
                } else {
                    pendingWork[0] = true;
                }
            } else if (cand.cov() == L0Coverage.NONE) {
                if (remaining <= 0) {
                    pendingWork[0] = true;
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
                int straddleCap = remPhysical;
                if (straddleCap <= 1) {
                    pendingWork[0] = true;
                    continue;
                }
                List<UploadTicket> subUploads = new ArrayList<>();
                List<PlannedUpload> subPlanned = new ArrayList<>();
                List<Long> subHides = new ArrayList<>();
                List<PlannedReparent> subReparents = new ArrayList<>();
                PrimitiveLongList subHiddenRetires = new PrimitiveLongList();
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
                        frameIndex, cache, mask, dataSource, straddleCap, false, true,
                        subUploads, subPlanned, subHides, subReparents, subHiddenRetires,
                        uploadedKeySet, retireSet, localDerived, null);
                if (ok && subUploads.size() <= straddleCap) {
                    for (int ri = 0, rn = subHiddenRetires.size(); ri < rn; ri++) {
                        long fk = subHiddenRetires.get(ri);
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
                        plannedHides.add(new PlannedHide(hk, false, true, false, true, true));
                    }
                    stats[1] += localDerived[0];
                    remaining = Math.max(0, remaining - subUploads.size());
                    remPhysical = Math.max(0, remPhysical - subUploads.size());
                } else {
                    pendingWork[0] = true;
                }
            }
        }

        // Fallback for freshly warmed RAM-only L1 chunks whose coarse L2..L4 parent has not rolled up yet.
        // Strictly gate every individual fallback chunk by its own nearestHorizDist <= radii.r1Blocks().
        if (!missingRootBlocksForL1Fallback.isEmpty()) {
            remaining = admitBoundedFallbackLod1Roots(
                    missingRootBlocksForL1Fallback, rootShift, frameIndex, camera, radii, mask, dataSource, cache,
                    remaining, uploads, plannedUploads, uploadedKeySet, hideSet, retireSet, pendingWork);
        }
        return remaining;
    }

    private record RootCand(long canonicalKey, long tieredKey, double distMeters, L0Coverage cov, boolean handoffFallbackL1) {
    }

    private static void collectHorizonRootColumnCandidates(
            int rootShift,
            ResidencyTier rootTier,
            int rootExtSec,
            int nx,
            int nz,
            int minNy,
            int maxNy,
            LodDesiredField.CameraFieldInput camera,
            double horizonMetersSq,
            double r1BlocksSq,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            List<RootCand> candidates,
            List<Long> missingRootBlocksForL1Fallback,
            boolean[] pendingWork) {
        double colMinX = (nx << rootShift) * 16.0;
        double colMinZ = (nz << rootShift) * 16.0;
        double colDistSq = nearestHorizBoxDistSq(colMinX, colMinZ, rootExtSec * 16.0, camera.camX(), camera.camZ());
        if (colDistSq > horizonMetersSq) {
            return;
        }
        boolean withinR1 = rootShift > 0 && colDistSq <= r1BlocksSq;
        double colDistMeters = -1.0;
        for (int ny = minNy; ny <= maxNy; ny++) {
            long canonical = PackedNodeKey.pack(rootShift, nx, nz, ny);
            long tiered = PackedNodeKey.withTier(canonical, rootTier);
            if (cache.isResident(tiered) || containsKey(uploadedKeySet, tiered)) {
                if (dataRevisionChanged && withinR1) {
                    PyramidResidencyCache.NodeEntry existingRoot = cache.entry(tiered);
                    if (existingRoot != null
                            && existingRoot.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                        missingRootBlocksForL1Fallback.add(canonical);
                    }
                }
                continue;
            }
            if (cache.isInQuarantine(tiered)) {
                if (dataSource.hasNonEmptyTerrainInBounds(canonical)) {
                    pendingWork[0] = true;
                }
                continue;
            }
            if (!dataSource.hasNonEmptyTerrainInBounds(canonical)) {
                if (withinR1) {
                    missingRootBlocksForL1Fallback.add(canonical);
                }
                continue;
            }
            if (rootShift > 0 && cache.hasAnyResidentInBounds(canonical, retireSet)) {
                if (dataSource.hasNodeData(canonical, rootTier)) {
                    L0Coverage cov = classifyL0Coverage(canonical, mask, dataSource);
                    if (cov != L0Coverage.ALL_L0) {
                        if (colDistMeters < 0.0) {
                            colDistMeters = Math.sqrt(colDistSq);
                        }
                        candidates.add(new RootCand(canonical, tiered, colDistMeters, cov, true));
                    }
                } else {
                    if (dataSource.isDataLoadPending(canonical, rootTier)) {
                        pendingWork[0] = true;
                    }
                    if (withinR1) {
                        missingRootBlocksForL1Fallback.add(canonical);
                    }
                }
                continue;
            }
            if (!dataSource.hasNodeData(canonical, rootTier)) {
                if (dataSource.isDataLoadPending(canonical, rootTier)) {
                    pendingWork[0] = true;
                } else if (withinR1) {
                    missingRootBlocksForL1Fallback.add(canonical);
                }
                continue;
            }
            L0Coverage cov = classifyL0Coverage(canonical, mask, dataSource);
            if (cov == L0Coverage.ALL_L0) {
                continue;
            }
            if (colDistMeters < 0.0) {
                colDistMeters = Math.sqrt(colDistSq);
            }
            candidates.add(new RootCand(canonical, tiered, colDistMeters, cov, false));
        }
    }

    private static int admitBoundedFallbackLod1Roots(
            List<Long> missingRootBlocksForL1Fallback,
            int rootShift,
            long frameIndex,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            int remaining,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            boolean[] pendingWork) {
        double maxFallbackDist = radii.r1Blocks();
        double maxFallbackDistSq = maxFallbackDist * maxFallbackDist;
        List<FallbackColCand> colCandidates = new ArrayList<>(32);
        for (long missingRoot : missingRootBlocksForL1Fallback) {
            boolean rootIsResident = rootShift > 0
                    && cache.isResident(PackedNodeKey.withTier(missingRoot, ResidencyTier.SUPER));
            int x0 = PackedNodeKey.originSectionX(missingRoot);
            int y0 = Math.max(camera.minSecY(), PackedNodeKey.originSectionY(missingRoot));
            int z0 = PackedNodeKey.originSectionZ(missingRoot);
            int ext = PackedNodeKey.extentSections(missingRoot);
            int y1 = Math.min(camera.maxSecY() + 1, PackedNodeKey.originSectionY(missingRoot) + ext);
            int minRx = x0 >> 3;
            int maxRx = (x0 + ext - 1) >> 3;
            int minRz = z0 >> 3;
            int maxRz = (z0 + ext - 1) >> 3;
            for (int rx = minRx; rx <= maxRx; rx++) {
                for (int rz = minRz; rz <= maxRz; rz++) {
                    if (nearestHorizBoxDistSq(rx * 128.0, rz * 128.0, 128.0, camera.camX(), camera.camZ())
                            > maxFallbackDistSq) {
                        continue;
                    }
                    if (!dataSource.hasAnyLod1InRegion(rx, rz)) {
                        continue;
                    }
                    int sxStart = Math.max(x0, rx << 3);
                    int sxEnd = Math.min(x0 + ext, (rx + 1) << 3);
                    int szStart = Math.max(z0, rz << 3);
                    int szEnd = Math.min(z0 + ext, (rz + 1) << 3);
                    for (int sx = sxStart; sx < sxEnd; sx++) {
                        for (int sz = szStart; sz < szEnd; sz++) {
                            double distSq = nearestHorizBoxDistSq(
                                    sx * 16.0, sz * 16.0, 16.0, camera.camX(), camera.camZ());
                            if (distSq > maxFallbackDistSq) {
                                continue;
                            }
                            if (!dataSource.hasAnyLod1InColumn(sx, sz)) {
                                continue;
                            }
                            colCandidates.add(new FallbackColCand(sx, sz, y0, y1, distSq, rootIsResident));
                        }
                    }
                }
            }
        }
        if (colCandidates.isEmpty()) {
            return remaining;
        }
        // Strict radial outward admission sorted by ascending (distSq, sx, sz) — zero row-scanline!
        colCandidates.sort((a, b) -> {
            int cmp = Double.compare(a.distSq(), b.distSq());
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a.sx(), b.sx());
            return cmp != 0 ? cmp : Integer.compare(a.sz(), b.sz());
        });

        List<UploadTicket> colTickets = new ArrayList<>(8);
        int admittedColumns = 0;
        for (FallbackColCand col : colCandidates) {
            int sx = col.sx();
            int sz = col.sz();
            int y0 = col.y0();
            int y1 = col.y1();
            boolean rootIsResident = col.rootIsResident();
            colTickets.clear();
            // Iterate top-down so surface water (sy=3) is always evaluated before seabed (sy=2).
            for (int sy = y1 - 1; sy >= y0; sy--) {
                if (mask.isL0Known(sx, sy, sz)) {
                    continue;
                }
                long secCanonical = PackedNodeKey.packLod0(sx, sy, sz);
                long secTiered = PackedNodeKey.withTier(secCanonical, ResidencyTier.L1_2M);
                if (cache.isResident(secTiered) || containsKey(uploadedKeySet, secTiered)) {
                    continue;
                }
                if (isCoveredByActiveSuperAncestorOrSplitL2(
                        sx, sy, sz, rootShift, cache, uploadedKeySet, hideSet, retireSet)) {
                    continue;
                }
                if (rootIsResident && rootShift >= 2) {
                    long l2Canonical = PackedNodeKey.fromSection(2, sx, sy, sz);
                    if (dataSource.hasNodeData(l2Canonical, ResidencyTier.SUPER)
                            || dataSource.isDataLoadPending(l2Canonical, ResidencyTier.SUPER)) {
                        continue;
                    }
                }
                if (cache.isInQuarantine(secTiered)) {
                    // Never admit deeper seabed sections below a quarantined surface section.
                    pendingWork[0] = true;
                    break;
                }
                if (!dataSource.hasNodeData(secCanonical, ResidencyTier.L1_2M)) {
                    if (dataSource.isDataLoadPending(secCanonical, ResidencyTier.L1_2M)) {
                        pendingWork[0] = true;
                        break;
                    }
                    continue;
                }
                colTickets.add(buildNativeTicket(
                        secCanonical, ResidencyTier.L1_2M, 1, 0, false, frameIndex, dataSource));
            }
            if (colTickets.isEmpty()) {
                continue;
            }
            if (colTickets.size() <= remaining) {
                for (UploadTicket ticket : colTickets) {
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(new PlannedUpload(
                            ticket, PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                }
                remaining -= colTickets.size();
                admittedColumns++;
                if (remaining <= 0) {
                    pendingWork[0] = true;
                    return 0;
                }
            } else if (admittedColumns > 0) {
                // Defer this column intact to the next frame so sy=3 water and sy=2 seabed are never split.
                pendingWork[0] = true;
            } else if (remaining > 0) {
                // Single column exceeds full frame budget: admit top-down so surface water always leads.
                for (int i = 0; i < remaining; i++) {
                    UploadTicket ticket = colTickets.get(i);
                    uploads.add(ticket);
                    uploadedKeySet.add(ticket.tieredNodeKey());
                    plannedUploads.add(new PlannedUpload(
                            ticket, PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, false));
                }
                pendingWork[0] = true;
                return 0;
            } else {
                pendingWork[0] = true;
                return 0;
            }
        }
        return remaining;
    }

    private static boolean isCoveredByActiveSuperAncestorOrSplitL2(
            int sx,
            int sy,
            int sz,
            int rootShift,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet) {
        for (int pShift = 2; pShift <= rootShift; pShift++) {
            long ancTiered = PackedNodeKey.withTier(
                    PackedNodeKey.fromSection(pShift, sx, sy, sz), ResidencyTier.SUPER);
            if (containsKey(retireSet, ancTiered)) {
                continue;
            }
            if (containsKey(uploadedKeySet, ancTiered) && !containsKey(hideSet, ancTiered)) {
                return true;
            }
            PyramidResidencyCache.NodeEntry anc = cache.entry(ancTiered);
            if (anc == null) {
                continue;
            }
            if (anc.state == PyramidResidencyCache.NodeResidencyState.ACTIVE && !containsKey(hideSet, ancTiered)) {
                return true;
            }
            if (pShift == 2 && anc.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                return true; // Resident split L2 parent owns backfilling via fillMissingSubCells.
            }
        }
        return false;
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
            boolean hasFallbackL1Roots,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        List<RefineCandidate> candidates = new ArrayList<>();
        LodDesiredField.MutableDesiredNodeResult desiredScratch = new LodDesiredField.MutableDesiredNodeResult();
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
                double maxRefineDist = (e.nodeShift == 0
                        ? radii.r1Fine1mBlocks()
                        : ringRadiusForLod(e.lodLevel - 1, radii)) * 1.26;
                if (nearestHorizDistSq(e.canonicalKey, camera) > maxRefineDist * maxRefineDist) {
                    continue;
                }
            }
            evaluateWithDataInto(camera, radii, e.canonicalKey, dataSource, desiredScratch);
            if (e.nodeShift == 0) {
                if (e.tier == ResidencyTier.L1_2M
                        && !e.derivedChild
                        && desiredScratch.fine1mDesired
                        && dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                    candidates.add(new RefineCandidate(e, desiredScratch.toImmutable(), true));
                }
            } else if (desiredScratch.desiredLod < e.lodLevel) {
                double ringR = ringRadiusForLod(e.lodLevel - 1, radii);
                int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
                boolean farChildWithinRingCap = desiredScratch.zoomBoosted
                        || desiredScratch.nearestDistMeters < ringR - 16.0
                        || farthestChildHorizDist(e.canonicalKey, childShift, camera) <= ringR * 1.25 + 16.0;
                if (farChildWithinRingCap) {
                    candidates.add(new RefineCandidate(e, desiredScratch.toImmutable(), false));
                }
            }
        }

        List<RefineColumnGroup> groups = groupRefineCandidatesByColumn(candidates);
        int[] counters = {budget, physicalBudget, currentZoomExtra, 0}; // [remaining, remPhysical, zoomExtra, structuralCommitted]
        for (RefineColumnGroup group : groups) {
            if (counters[0] <= 0) {
                pendingWork[0] = true;
                break;
            }
            tryCommitRefineColumnGroup(
                    group, frameIndex, radii, mask, dataSource, cache, directive, counters, hasFallbackL1Roots,
                    uploads, plannedUploads, plannedReparents, uploadedKeySet, hideSet, plannedHides, retireSet,
                    stats, pendingWork);
        }
    }

    private static List<RefineColumnGroup> groupRefineCandidatesByColumn(List<RefineCandidate> candidates) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        Map<Long, List<RefineCandidate>> byCol = new LinkedHashMap<>();
        for (RefineCandidate cand : candidates) {
            long groupKey = horizontalColumnGroupKey(cand.node().canonicalKey, cand.fine1mUpgrade());
            byCol.computeIfAbsent(groupKey, _ -> new ArrayList<>(4)).add(cand);
        }
        List<RefineColumnGroup> groups = new ArrayList<>(byCol.size());
        for (List<RefineCandidate> members : byCol.values()) {
            boolean fine1m = members.get(0).fine1mUpgrade();
            boolean anyZoom = false;
            double minDist = Double.POSITIVE_INFINITY;
            for (RefineCandidate c : members) {
                anyZoom |= c.desired().zoomBoosted();
                if (c.desired().nearestDistMeters() < minDist) {
                    minDist = c.desired().nearestDistMeters();
                }
            }
            groups.add(new RefineColumnGroup(members, fine1m, anyZoom, minDist));
        }
        groups.sort((a, b) -> {
            // Mandatory LOD-ring refinements (L4->L3->L2->L1) strictly precede optional L1_2M->L1_1M polish
            // so close fine1m upgrades never starve approaching L2->L1 ring boundaries during 90 m/s flight.
            if (a.fine1mUpgrade() != b.fine1mUpgrade()) {
                return a.fine1mUpgrade() ? 1 : -1;
            }
            if (a.anyZoomBoosted() != b.anyZoomBoosted()) {
                return a.anyZoomBoosted() ? -1 : 1;
            }
            return Double.compare(a.minDistMeters(), b.minDistMeters());
        });
        return groups;
    }

    private static void tryCommitRefineColumnGroup(
            RefineColumnGroup group,
            long frameIndex,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            DualWatermarkPressureController.ControlDirective directive,
            int[] counters,
            boolean hasFallbackL1Roots,
            List<UploadTicket> uploads,
            List<PlannedUpload> plannedUploads,
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
        List<UploadTicket> groupUploads = new ArrayList<>();
        List<PlannedUpload> groupPlanned = new ArrayList<>();
        List<PlannedHide> groupHides = new ArrayList<>();
        List<PlannedReparent> groupReparents = new ArrayList<>();
        List<PlannedHide> emptySliceHides = null;
        PrimitiveLongList groupFallbackRetires = null;
        int[] localDerived = {0};
        int groupZoomSlots = 0;

        for (RefineCandidate cand : group.members()) {
            PyramidResidencyCache.NodeEntry parent = cand.node();
            boolean zoomDriven = cand.desired().zoomBoosted()
                    && (!cand.fine1mUpgrade() && cand.desired().nearestDistMeters() > ringRadiusForLod(parent.lodLevel - 1, radii));
            if (zoomDriven && !directive.allowZoomBoost()) {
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
                UploadTicket ticket = buildNativeTicket(
                        parent.canonicalKey, ResidencyTier.L1_1M, 1, 0, true, frameIndex, dataSource);
                groupUploads.add(ticket);
                groupPlanned.add(new PlannedUpload(
                        ticket, parent.tieredKey, PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        zoomDriven, false, false));
                groupHides.add(new PlannedHide(
                        parent.tieredKey, false, true,
                        parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false));
            } else {
                boolean[] skippedAnyL0 = {false};
                if (hasFallbackL1Roots && groupFallbackRetires == null && parent.nodeShift > 2) {
                    groupFallbackRetires = new PrimitiveLongList();
                }
                boolean ready = buildDirectChildrenForRefine(
                        parent.tieredKey, parent.canonicalKey, parent.nodeShift, parent.lodLevel,
                        zoomDriven, frameIndex, cache, mask, dataSource,
                        groupUploads, groupPlanned, groupHides, groupReparents,
                        uploadedKeySet, retireSet, groupFallbackRetires,
                        localDerived, skippedAnyL0, pendingWork);
                if (!ready) {
                    return;
                }
                if (groupUploads.size() == beforeSlice && groupReparents.size() == beforeReparents) {
                    if (skippedAnyL0[0]) {
                        groupHides.add(new PlannedHide(
                                parent.tieredKey, true, false,
                                parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false, true));
                    } else if (parent.nodeShift == 2) {
                        if (emptySliceHides == null) {
                            emptySliceHides = new ArrayList<>(2);
                        }
                        emptySliceHides.add(new PlannedHide(
                                parent.tieredKey, false, true,
                                parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false, false));
                    } else {
                        return;
                    }
                    continue;
                }
                groupHides.add(new PlannedHide(
                        parent.tieredKey, false, true,
                        parent.state == PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false, skippedAnyL0[0]));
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
        boolean allowFirstStructuralAtomic = !group.fine1mUpgrade() && counters[3] == 0 && counters[0] >= 64;
        int maxAtomicRefine = (uploads.isEmpty() || allowFirstStructuralAtomic) ? counters[1] : counters[0];
        if (groupUploads.size() > maxAtomicRefine) {
            pendingWork[0] = true;
            return;
        }
        if (groupZoomSlots > 0 && counters[2] + groupZoomSlots > LodDesiredField.MAX_EXTRA_ZOOM_SLOTS) {
            return;
        }
        if (groupFallbackRetires != null && !groupFallbackRetires.isEmpty()) {
            for (int ri = 0, rn = groupFallbackRetires.size(); ri < rn; ri++) {
                long fk = groupFallbackRetires.get(ri);
                retireSet.add(fk);
                hideSet.remove(fk);
            }
        }
        uploads.addAll(groupUploads);
        for (UploadTicket ut : groupUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(groupPlanned);
        plannedReparents.addAll(groupReparents);
        for (PlannedHide ph : groupHides) {
            if (hideSet.add(ph.tieredKey())) {
                plannedHides.add(ph);
            }
        }
        stats[1] += localDerived[0];
        counters[0] = Math.max(0, counters[0] - groupUploads.size());
        counters[1] = Math.max(0, counters[1] - groupUploads.size());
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
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            List<UploadTicket> outUploads,
            List<PlannedUpload> outPlanned,
            List<PlannedHide> outHides,
            List<PlannedReparent> outReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongList outFallbackRetires,
            int[] outDerivedCount,
            boolean[] outSkippedAnyL0,
            boolean[] pendingWork) {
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
                    boolean hasFallback = hasNonRetiredFallbackRootInBounds(childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        outSkippedAnyL0[0] = true;
                        if (hasFallback && outFallbackRetires != null) {
                            collectNonRetiredFallbackRootsInBounds(childCanonical, cache, retireSet, outFallbackRetires);
                        }
                        continue;
                    }
                    if (cov == L0Coverage.PARTIAL && childShift > 0) {
                        return false;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (childShift == 0 && cache.isResident(childTiered) && !containsKey(retireSet, childTiered)) {
                        PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                        if (existingL1 != null && existingL1.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                            // Zero-flash in-place reparent of resident fallback L1_2M under refining L2!
                            outReparents.add(new PlannedReparent(childTiered, parentTieredKey));
                            continue;
                        }
                        return false;
                    }
                    if (cache.isInQuarantine(childTiered)) {
                        pendingWork[0] = true;
                        return false;
                    }
                    if (cache.isResident(childTiered) || uploadedKeySet.contains(childTiered)) {
                        if (!containsKey(retireSet, childTiered)) {
                            return false;
                        }
                    }
                    if (childShift > 0 && hasFallback) {
                        if (dataSource.hasNodeData(childCanonical, childTier)) {
                            List<UploadTicket> subU = new ArrayList<>();
                            List<PlannedUpload> subP = new ArrayList<>();
                            List<Long> subH = new ArrayList<>();
                            List<PlannedReparent> subR = new ArrayList<>();
                            PrimitiveLongList subRet = new PrimitiveLongList();
                            int[] subDer = {0};
                            boolean[] missInterm = {false};
                            UploadTicket midTicket = buildNativeTicket(
                                    childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                            subU.add(midTicket);
                            subP.add(new PlannedUpload(
                                    midTicket, parentTieredKey,
                                    PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, zoomBoosted, false, false));
                            subH.add(childTiered);
                            if (collectRecursiveSplitForBootstrap(
                                    childTiered, childCanonical, childShift, childLod,
                                    frameIndex, cache, mask, dataSource, 512, false, true,
                                    subU, subP, subH, subR, subRet, uploadedKeySet, retireSet, subDer, missInterm)) {
                                outUploads.addAll(subU);
                                outPlanned.addAll(subP);
                                outReparents.addAll(subR);
                                for (long hk : subH) {
                                    outHides.add(new PlannedHide(hk, false, true, false, false, false));
                                }
                                if (outFallbackRetires != null) {
                                    outFallbackRetires.addAll(subRet);
                                }
                                outDerivedCount[0] += subDer[0];
                                continue;
                            } else if (!missInterm[0]) {
                                pendingWork[0] = true;
                                return false;
                            }
                        }
                        if (outFallbackRetires != null) {
                            collectNonRetiredFallbackRootsInBounds(childCanonical, cache, retireSet, outFallbackRetires);
                        }
                    }
                    if (dataSource.hasNodeData(childCanonical, childTier)) {
                        UploadTicket ticket = buildNativeTicket(
                                childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                        outUploads.add(ticket);
                        outPlanned.add(new PlannedUpload(
                                ticket, parentTieredKey, PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                zoomBoosted, false, false));
                    } else if (dataSource.isDataLoadPending(childCanonical, childTier)) {
                        pendingWork[0] = true;
                        return false;
                    } else {
                        ChildTicketOutcome outcome = buildChildTicketOrDerived(
                                parentCanonicalKey, parentLod, childCanonical, childTier, childLod, childShift,
                                frameIndex, mask, dataSource, outDerivedCount);
                        if (outcome.unavailable()) {
                            return false;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        outUploads.add(ticket);
                        outPlanned.add(new PlannedUpload(
                                ticket, parentTieredKey, PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                zoomBoosted, false, false));
                    }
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
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats) {
        List<UploadTicket> subUploads = new ArrayList<>();
        List<PlannedUpload> subPlanned = new ArrayList<>();
        List<Long> subHides = new ArrayList<>();
        List<PlannedReparent> subReparents = new ArrayList<>();
        PrimitiveLongList subHiddenRetires = new PrimitiveLongList();
        int[] localDerived = {0};
        boolean ok = collectRecursiveSplitForBootstrap(
                parentTieredKey, parentCanonicalKey, parentShift, parentLod,
                frameIndex, cache, mask, dataSource, budget, true, true,
                subUploads, subPlanned, subHides, subReparents, subHiddenRetires,
                uploadedKeySet, retireSet, localDerived, null);
        if (!ok || subUploads.size() > budget) {
            return -1;
        }
        for (int ri = 0, rn = subHiddenRetires.size(); ri < rn; ri++) {
            long fk = subHiddenRetires.get(ri);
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
            boolean allowQuarantinedChildren,
            boolean allowFallbackReparent,
            List<UploadTicket> subUploads,
            List<PlannedUpload> subPlanned,
            List<Long> subHides,
            List<PlannedReparent> subReparents,
            PrimitiveLongList subHiddenL0FallbackRetires,
            PrimitiveLongHashSet globalUploadedKeys,
            PrimitiveLongHashSet retireSet,
            int[] localDerived,
            boolean[] outMissingIntermediateSuper) {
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
                    boolean hasFallback = allowFallbackReparent
                            && hasNonRetiredFallbackRootInBounds(childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        if (hasFallback && subHiddenL0FallbackRetires != null) {
                            collectNonRetiredFallbackRootsInBounds(
                                    childCanonical, cache, retireSet, subHiddenL0FallbackRetires);
                        }
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (childShift == 0 && allowFallbackReparent
                            && cache.isResident(childTiered) && !retireSet.contains(childTiered)) {
                        PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                        if (existingL1 != null && existingL1.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                            subReparents.add(new PlannedReparent(childTiered, parentTieredKey));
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
                    if ((cov == L0Coverage.PARTIAL || hasFallback) && childShift > 0) {
                        if (!dataSource.hasNodeData(childCanonical, childTier)) {
                            if (outMissingIntermediateSuper != null && !dataSource.isDataLoadPending(childCanonical, childTier)) {
                                outMissingIntermediateSuper[0] = true;
                            }
                            return false;
                        }
                        UploadTicket midTicket = buildNativeTicket(
                                childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                        subUploads.add(midTicket);
                        subPlanned.add(new PlannedUpload(
                                midTicket, parentTieredKey,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false,
                                cov == L0Coverage.PARTIAL));
                        subHides.add(childTiered);
                        if (!collectRecursiveSplitForBootstrap(
                                childTiered, childCanonical, childShift, childLod,
                                frameIndex, cache, mask, dataSource, budgetLimit, allowQuarantinedChildren,
                                allowFallbackReparent, subUploads, subPlanned, subHides, subReparents,
                                subHiddenL0FallbackRetires, globalUploadedKeys, retireSet, localDerived,
                                outMissingIntermediateSuper)) {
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
                                PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false,
                                cov == L0Coverage.PARTIAL));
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
            List<PlannedReparent> plannedReparents,
            PrimitiveLongHashSet uploadedKeySet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<PlannedHide> plannedHides,
            PrimitiveLongHashSet retireSet,
            int[] stats,
            boolean[] pendingWork) {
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
        boolean allowPartialColumns = classifyL0Coverage(parent.canonicalKey, mask, dataSource) != L0Coverage.NONE;

        List<UploadTicket> localUploads = new ArrayList<>();
        List<PlannedUpload> localPlanned = new ArrayList<>();
        List<Long> localHides = new ArrayList<>();
        List<PlannedReparent> localReparents = new ArrayList<>();
        PrimitiveLongList localFallbackRetires = new PrimitiveLongList();
        int totalLocalDerived = 0;
        boolean anyIncomplete = false;

        List<UploadTicket> colUploads = new ArrayList<>(4);
        List<PlannedUpload> colPlanned = new ArrayList<>(4);
        List<Long> colHides = new ArrayList<>(4);
        List<PlannedReparent> colReparents = new ArrayList<>(4);
        PrimitiveLongList colFallbackRetires = new PrimitiveLongList();
        int[] colDerived = {0};

        for (int sx = x0; sx < x0 + ext; sx += step) {
            for (int sz = z0; sz < z0 + ext; sz += step) {
                colUploads.clear();
                colPlanned.clear();
                colHides.clear();
                colReparents.clear();
                colFallbackRetires.clear();
                colDerived[0] = 0;
                boolean colComplete = true;
                int colBudget = budget - localUploads.size();

                // Top-down sy order so water surface (sy=3) and seabed (sy=2) backfill atomically per column.
                for (int sy = y0 + ext - step; sy >= y0; sy -= step) {
                    long childCanonical = PackedNodeKey.fromSection(childShift, sx, sy, sz);
                    boolean hasFallback = hasNonRetiredFallbackRootInBounds(childCanonical, cache, retireSet);
                    if (!hasFallback && !dataSource.hasNonEmptyTerrainInBounds(childCanonical)) {
                        continue;
                    }
                    L0Coverage cov = classifyL0Coverage(childCanonical, mask, dataSource);
                    if (cov == L0Coverage.ALL_L0) {
                        continue;
                    }
                    long childTiered = PackedNodeKey.withTier(childCanonical, childTier);
                    if (cache.isResident(childTiered) && !retireSet.contains(childTiered)) {
                        if (childShift == 0) {
                            PyramidResidencyCache.NodeEntry existingL1 = cache.entry(childTiered);
                            if (existingL1 != null && existingL1.parentTieredKey == PyramidResidencyCache.NO_PARENT) {
                                colReparents.add(new PlannedReparent(childTiered, parent.tieredKey));
                            }
                        }
                        continue;
                    }
                    if (cache.isInQuarantine(childTiered) || uploadedKeySet.contains(childTiered)) {
                        colComplete = false;
                        break;
                    }
                    if (colUploads.size() >= colBudget) {
                        colComplete = false;
                        break;
                    }
                    if ((cov == L0Coverage.PARTIAL || hasFallback) && childShift > 0) {
                        if (!dataSource.hasNodeData(childCanonical, childTier)) {
                            colComplete = false;
                            break;
                        }
                        UploadTicket mid = buildNativeTicket(
                                childCanonical, childTier, childLod, childShift, false, frameIndex, dataSource);
                        colUploads.add(mid);
                        colPlanned.add(new PlannedUpload(
                                mid, parent.tieredKey,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN, false, false, true));
                        colHides.add(childTiered);
                        boolean ok = collectRecursiveSplitForBootstrap(
                                childTiered, childCanonical, childShift, childLod,
                                frameIndex, cache, mask, dataSource, colBudget, false, true,
                                colUploads, colPlanned, colHides, colReparents, colFallbackRetires,
                                uploadedKeySet, retireSet, colDerived, null);
                        if (!ok || colUploads.size() > colBudget) {
                            colComplete = false;
                            break;
                        }
                    } else {
                        ChildTicketOutcome outcome = buildChildTicketOrDerived(
                                parent.canonicalKey, parent.lodLevel, childCanonical, childTier, childLod, childShift,
                                frameIndex, mask, dataSource, colDerived);
                        if (outcome.unavailable()) {
                            colComplete = false;
                            break;
                        }
                        if (outcome.emptyAirSkip()) {
                            continue;
                        }
                        UploadTicket ticket = outcome.ticket();
                        colUploads.add(ticket);
                        colPlanned.add(new PlannedUpload(
                                ticket, parent.tieredKey,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false, true));
                    }
                }

                if (!colComplete) {
                    anyIncomplete = true;
                    if (!allowPartialColumns) {
                        return -1;
                    }
                    continue;
                }
                if (!colUploads.isEmpty() || !colReparents.isEmpty()) {
                    localUploads.addAll(colUploads);
                    localPlanned.addAll(colPlanned);
                    localHides.addAll(colHides);
                    localReparents.addAll(colReparents);
                    localFallbackRetires.addAll(colFallbackRetires);
                    totalLocalDerived += colDerived[0];
                }
            }
        }
        if (anyIncomplete) {
            pendingWork[0] = true;
        }
        if (localUploads.isEmpty() && localReparents.isEmpty()) {
            return anyIncomplete ? -1 : 0;
        }
        for (int ri = 0, rn = localFallbackRetires.size(); ri < rn; ri++) {
            long fk = localFallbackRetires.get(ri);
            retireSet.add(fk);
            hideSet.remove(fk);
            unhideSet.remove(fk);
        }
        uploads.addAll(localUploads);
        for (UploadTicket ut : localUploads) {
            uploadedKeySet.add(ut.tieredNodeKey());
        }
        plannedUploads.addAll(localPlanned);
        plannedReparents.addAll(localReparents);
        for (long hk : localHides) {
            hideSet.add(hk);
            plannedHides.add(new PlannedHide(hk, false, true, false, true, true));
        }
        stats[1] += totalLocalDerived;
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

    private static final class PrimitiveLongList {
        private long[] data = new long[16];
        private int size;

        void clear() {
            size = 0;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        long get(int i) {
            return data[i];
        }

        void add(long value) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length << 1);
            }
            data[size++] = value;
        }

        void addAll(PrimitiveLongList other) {
            for (int i = 0; i < other.size; i++) {
                add(other.data[i]);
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
        collectNonRetiredDescendants(parent.tieredKey, cache, retireSet, desc);
        if (parent.nodeShift > 0) {
            collectNonRetiredFallbackRootsInBounds(parent.canonicalKey, cache, retireSet, desc);
        }
        if (desc.isEmpty()) {
            return 0;
        }
        for (int i = 0, n = desc.size(); i < n; i++) {
            long dk = desc.get(i);
            retireSet.add(dk);
            unhideSet.remove(dk);
            hideSet.remove(dk);
        }
        hideSet.remove(parent.tieredKey);
        plannedHides.removeIf(h -> h.tieredKey() == parent.tieredKey || retireSet.contains(h.tieredKey()));
        unhideSet.add(parent.tieredKey);
        return desc.size();
    }

    private static boolean hasNonRetiredFallbackRootInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet) {
        if (!cache.hasFallbackL1Roots()) {
            return false;
        }
        int x0 = PackedNodeKey.originSectionX(boundsCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(boundsCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonicalKey);
        int ext = PackedNodeKey.extentSections(boundsCanonicalKey);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rootKey = cache.rootAt(i);
            if (containsKey(retireSet, rootKey)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root == null || root.nodeShift != 0 || root.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(root.canonicalKey);
            int ry = PackedNodeKey.originSectionY(root.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(root.canonicalKey);
            if (rx >= x0 && rx < x0 + ext && ry >= y0 && ry < y0 + ext && rz >= z0 && rz < z0 + ext) {
                return true;
            }
        }
        return false;
    }

    private static void collectNonRetiredFallbackRootsInBounds(
            long boundsCanonicalKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
        if (!cache.hasFallbackL1Roots()) {
            return;
        }
        int x0 = PackedNodeKey.originSectionX(boundsCanonicalKey);
        int y0 = PackedNodeKey.originSectionY(boundsCanonicalKey);
        int z0 = PackedNodeKey.originSectionZ(boundsCanonicalKey);
        int ext = PackedNodeKey.extentSections(boundsCanonicalKey);
        for (int i = 0, n = cache.rootCount(); i < n; i++) {
            long rootKey = cache.rootAt(i);
            if (containsKey(retireSet, rootKey)) {
                continue;
            }
            PyramidResidencyCache.NodeEntry root = cache.entry(rootKey);
            if (root == null || root.nodeShift != 0 || root.tier != ResidencyTier.L1_2M) {
                continue;
            }
            int rx = PackedNodeKey.originSectionX(root.canonicalKey);
            int ry = PackedNodeKey.originSectionY(root.canonicalKey);
            int rz = PackedNodeKey.originSectionZ(root.canonicalKey);
            if (rx >= x0 && rx < x0 + ext && ry >= y0 && ry < y0 + ext && rz >= z0 && rz < z0 + ext) {
                collectNonRetiredDescendants(rootKey, cache, retireSet, out);
                out.add(rootKey);
            }
        }
    }

    private static void collectNonRetiredDescendants(
            long parentKey, PyramidResidencyCache cache, PrimitiveLongHashSet retireSet, PrimitiveLongList out) {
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

    private static boolean hasNonRetiredChild(PyramidResidencyCache.NodeEntry e, PrimitiveLongHashSet retireSet) {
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

    private static boolean containsKey(PrimitiveLongHashSet set, long key) {
        return !set.isEmpty() && set.contains(key);
    }

    private static boolean hasAnyZoomBoostedDescendant(PrimitiveLongList descKeys, PyramidResidencyCache cache) {
        for (int i = 0, n = descKeys.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = cache.entry(descKeys.get(i));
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
            PrimitiveLongHashSet retireSet) {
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
                    if (colLive && mask.isL0Known(sx, sy, sz)) {
                        if (!mask.isL0Empty(sx, sy, sz)) {
                            sawL0 = true;
                            if (sawNonL0) {
                                return L0Coverage.PARTIAL;
                            }
                            continue;
                        }
                        if (sawL0) {
                            continue;
                        }
                    } else if (sawNonL0) {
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

    private static void evaluateWithDataInto(
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            long canonicalKey,
            PyramidDataSource dataSource,
            LodDesiredField.MutableDesiredNodeResult out) {
        long stripped = PackedNodeKey.stripTier(canonicalKey);
        int dxz = dataSource.deltaXzU8(stripped);
        int dy = dataSource.deltaYU8(stripped);
        LodDesiredField.evaluateNodeMetersInto(
                camera, radii, stripped,
                VclodV5Codec.decodeDeltaMeters(dxz),
                VclodV5Codec.decodeDeltaMeters(dy),
                out);
    }

    private static double ringRadiusForLod(int lodLevel, LodDesiredField.BaselineRingRadii radii) {
        return switch (lodLevel) {
            case 1 -> radii.r1Blocks();
            case 2 -> radii.r2Blocks();
            case 3 -> radii.r3Blocks();
            default -> radii.rMaxBlocks();
        };
    }

    private static double nearestHorizBoxDistSq(double minX, double minZ, double ext, double camX, double camZ) {
        double maxX = minX + ext;
        double maxZ = minZ + ext;
        double dx = camX < minX ? (minX - camX) : (camX > maxX ? (camX - maxX) : 0.0);
        double dz = camZ < minZ ? (minZ - camZ) : (camZ > maxZ ? (camZ - maxZ) : 0.0);
        return dx * dx + dz * dz;
    }

    private static double nearestHorizDistSq(long canonicalKey, LodDesiredField.CameraFieldInput camera) {
        return nearestHorizBoxDistSq(
                PackedNodeKey.originSectionX(canonicalKey) * 16.0,
                PackedNodeKey.originSectionZ(canonicalKey) * 16.0,
                PackedNodeKey.extentMeters(canonicalKey),
                camera.camX(),
                camera.camZ());
    }

    private static double nearestHorizDist(long canonicalKey, LodDesiredField.CameraFieldInput camera) {
        return Math.sqrt(nearestHorizDistSq(canonicalKey, camera));
    }

    private static double farthestChildHorizDist(
            long parentCanonicalKey, int childShift, LodDesiredField.CameraFieldInput camera) {
        double minX = PackedNodeKey.originSectionX(parentCanonicalKey) * 16.0;
        double minZ = PackedNodeKey.originSectionZ(parentCanonicalKey) * 16.0;
        double ext = PackedNodeKey.extentMeters(parentCanonicalKey);
        double childExt = 16.0 * (1 << childShift);
        double farDx = farthestAxisChildDist(camera.camX(), minX, minX + ext, childExt);
        double farDz = farthestAxisChildDist(camera.camZ(), minZ, minZ + ext, childExt);
        return Math.sqrt(farDx * farDx + farDz * farDz);
    }

    private static double farthestAxisChildDist(double cam, double min, double max, double childExt) {
        double innerMin = min + childExt;
        double innerMax = max - childExt;
        if (cam < min) {
            return innerMax - cam;
        }
        if (cam > max) {
            return cam - innerMin;
        }
        return Math.max(0.0, Math.max(innerMax - cam, cam - innerMin));
    }

    private static void recordHide(
            PyramidResidencyCache.NodeEntry e,
            boolean hiddenByL0,
            boolean forRefinement,
            PrimitiveLongHashSet hideSet,
            List<PlannedHide> plannedHides) {
        if (hideSet.add(e.tieredKey)) {
            plannedHides.add(new PlannedHide(
                    e.tieredKey, hiddenByL0, forRefinement,
                    e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE, false, false));
        }
    }

    private static long horizontalColumnGroupKey(long canonicalKey, boolean fine1mUpgrade) {
        return (PackedNodeKey.stripTier(canonicalKey) & ~0xFFL) | (fine1mUpgrade ? 1L : 0L);
    }
}
