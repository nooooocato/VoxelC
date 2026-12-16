package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless residency-tree queries, union-AABB L0 reconciliation, and rolling-slice
 * coarsen/refine candidate collectors extracted from {@link CutSetMaskSolver}.
 */
final class CutSetTreeQueries {

    private static final double DIAG_SECTION_METERS = 22.627416997969522;

    private CutSetTreeQueries() {
    }

    static List<CutSetMaskSolver.CoarsenCandidate> collectCoarsenCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            CutSetSolverPacingState pacing,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet) {
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        int n = entries.size();
        if (n == 0) {
            return List.of();
        }
        boolean pressureOrZoom = directive.targetRetireSlots() > 0
                || camera.zoomActive()
                || cache.activeZoomExtraSlots() > 0;
        int scanCap = pacing != null ? pacing.beginCoarsenSlice(n, pressureOrZoom) : n;
        boolean rollingSlice = pacing != null && scanCap < n;
        int start = rollingSlice ? Math.floorMod(pacing.coarsenCursor(), n) : 0;
        long scanBudgetNs = rollingSlice ? pacing.coarsenScanBudgetNanos() : 0L;
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.CoarsenCandidate> candidates = new ArrayList<>();
        PrimitiveLongHashSet blockedColumns = null;
        PrimitiveLongHashSet seenKeys = rollingSlice ? new PrimitiveLongHashSet(32) : null;
        PrimitiveLongHashSet completedCols = rollingSlice ? new PrimitiveLongHashSet(16) : null;
        boolean retireEmpty = retireSet.isEmpty();
        boolean unhideEmpty = unhideSet.isEmpty();
        double r1FineSq = radii.r1Fine1mBlocks() * radii.r1Fine1mBlocks();

        int scanned = 0;
        for (; scanned < scanCap; scanned++) {
            if (scanBudgetNs > 0L && scanned >= 512 && (scanned & 255) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry e = entries.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN || e.childCount == 0) {
                continue;
            }
            if (seenKeys != null && seenKeys.contains(e.tieredKey)) {
                continue;
            }
            if (!pressureOrZoom && canFastRejectCoarsenByDistance(e, camera, radii, mask, r1FineSq)) {
                continue;
            }
            if ((!retireEmpty && retireSet.contains(e.tieredKey))
                    || (!unhideEmpty && unhideSet.contains(e.tieredKey))
                    || !CutSetMaskSolver.hasNonRetiredChild(e, retireSet)) {
                continue;
            }
            if (e.nodeShift > 0 && CutSetMaskSolver.classifyL0Coverage(e.canonicalKey, mask, dataSource)
                    != CutSetMaskSolver.L0Coverage.NONE) {
                if (blockedColumns == null) {
                    blockedColumns = new PrimitiveLongHashSet(8);
                }
                blockedColumns.add(CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false));
                continue;
            }
            if (e.nodeShift == 0 && mask.isL0Known(
                    PackedNodeKey.originSectionX(e.canonicalKey),
                    PackedNodeKey.originSectionY(e.canonicalKey),
                    PackedNodeKey.originSectionZ(e.canonicalKey))) {
                continue;
            }
            CutSetMaskSolver.CoarsenCandidate cand = evaluateCoarsenEntry(
                    e, cache, camera, radii, dataSource, directive, descScratch, desiredScratch, retireSet);
            if (cand == null) {
                continue;
            }
            candidates.add(cand);
            if (seenKeys != null) {
                seenKeys.add(e.tieredKey);
            }
            if (rollingSlice && e.nodeShift > 0) {
                long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                if (completedCols.add(colKey)) {
                    boolean blocked = completeSiblingNyCoarsen(
                            e, cache, camera, radii, mask, dataSource, directive, descScratch, desiredScratch,
                            retireSet, unhideSet, retireEmpty, unhideEmpty, seenKeys, candidates);
                    if (blocked) {
                        if (blockedColumns == null) {
                            blockedColumns = new PrimitiveLongHashSet(8);
                        }
                        blockedColumns.add(colKey);
                    }
                }
            }
        }
        if (pacing != null) {
            pacing.advanceCoarsenCursor(start, scanned, n);
        }
        if (blockedColumns != null && !candidates.isEmpty()) {
            PrimitiveLongHashSet blocked = blockedColumns;
            candidates.removeIf(c -> blocked.contains(
                    CutSetMaskSolver.horizontalColumnGroupKey(c.parent().canonicalKey, false)));
        }
        return candidates;
    }

    private static boolean canFastRejectCoarsenByDistance(
            PyramidResidencyCache.NodeEntry e,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            double r1FineSq) {
        if (e.nodeShift == 0) {
            return CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) <= r1FineSq;
        }
        int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
        int ext = 1 << e.nodeShift;
        if (mask.mayIntersectL0Columns(x0, x0 + ext, z0, z0 + ext)) {
            return false;
        }
        double minDist = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
        int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
        double maxFarChildOffset = ((1 << e.nodeShift) - (1 << childShift)) * DIAG_SECTION_METERS;
        double rejectDist = Math.min(
                minDist, minDist * 1.25 + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS - maxFarChildOffset);
        return rejectDist > 0.0
                && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) <= rejectDist * rejectDist;
    }

    private static CutSetMaskSolver.CoarsenCandidate evaluateCoarsenEntry(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet) {
        CutSetMaskSolver.evaluateWithDataInto(camera, radii, e.canonicalKey, dataSource, desiredScratch);
        double dist = desiredScratch.nearestDistMeters;
        boolean distanceEligible;
        if (e.nodeShift == 0) {
            double thresh = radii.r1Fine1mBlocks()
                    + (directive.admissionPaused() ? 0.0 : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS);
            distanceEligible = !desiredScratch.fine1mDesired && dist > thresh;
        } else {
            double ringR = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
            double hyst = directive.admissionPaused() ? 0.0 : CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
            int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
            boolean farChildOutOfRing = !desiredScratch.zoomBoosted
                    && dist >= ringR - 16.0
                    && CutSetMaskSolver.farthestChildHorizDist(e.canonicalKey, childShift, camera)
                            > ringR * 1.25 + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS;
            distanceEligible = farChildOutOfRing
                    || (desiredScratch.desiredLod >= e.lodLevel && dist > ringR + hyst);
        }
        if (!distanceEligible && directive.targetRetireSlots() == 0 && cache.activeZoomExtraSlots() == 0) {
            return null;
        }
        descScratch.clear();
        collectNonRetiredDescendants(e.tieredKey, cache, retireSet, descScratch);
        if (descScratch.isEmpty()) {
            return null;
        }
        boolean anyZoomChild = CutSetMaskSolver.hasAnyZoomBoostedDescendant(descScratch, cache);
        return new CutSetMaskSolver.CoarsenCandidate(e, dist, descScratch.size(), anyZoomChild, distanceEligible);
    }

    private static boolean completeSiblingNyCoarsen(
            PyramidResidencyCache.NodeEntry seed,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            DualWatermarkPressureController.ControlDirective directive,
            PrimitiveLongList descScratch,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet unhideSet,
            boolean retireEmpty,
            boolean unhideEmpty,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.CoarsenCandidate> candidates) {
        int shift = seed.nodeShift;
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(seed.canonicalKey);
        int nz = PackedNodeKey.nz(seed.canonicalKey);
        int seedNy = PackedNodeKey.ny(seed.canonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (ny == seedNy) {
                continue;
            }
            long sibTiered = PackedNodeKey.withTier(PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib == null || sib.state != PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                    || sib.childCount == 0
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!unhideEmpty && unhideSet.contains(sibTiered))
                    || !CutSetMaskSolver.hasNonRetiredChild(sib, retireSet)) {
                continue;
            }
            if (CutSetMaskSolver.classifyL0Coverage(sib.canonicalKey, mask, dataSource)
                    != CutSetMaskSolver.L0Coverage.NONE) {
                return true;
            }
            if (seenKeys.contains(sibTiered)) {
                continue;
            }
            CutSetMaskSolver.CoarsenCandidate sibCand = evaluateCoarsenEntry(
                    sib, cache, camera, radii, dataSource, directive, descScratch, desiredScratch, retireSet);
            if (sibCand != null) {
                seenKeys.add(sibTiered);
                candidates.add(sibCand);
            }
        }
        return false;
    }

    static List<CutSetMaskSolver.RefineCandidate> collectRefineCandidates(
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            long dataRev,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet) {
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        int n = entries.size();
        if (n == 0) {
            return List.of();
        }
        boolean zoomActive = camera.zoomActive();
        int scanCap = pacing != null ? pacing.beginRefineSlice(n, zoomActive) : n;
        boolean rollingSlice = pacing != null && scanCap < n;
        int start = rollingSlice ? Math.floorMod(pacing.refineCursor(), n) : 0;
        long scanBudgetNs = rollingSlice ? pacing.refineScanBudgetNanos() : 0L;
        long scanStartNs = scanBudgetNs > 0L ? System.nanoTime() : 0L;

        List<CutSetMaskSolver.RefineCandidate> candidates = new ArrayList<>();
        LodDesiredField.MutableDesiredNodeResult desiredScratch = new LodDesiredField.MutableDesiredNodeResult();
        PrimitiveLongHashSet seenKeys = rollingSlice ? new PrimitiveLongHashSet(32) : null;
        PrimitiveLongHashSet completedCols = rollingSlice ? new PrimitiveLongHashSet(16) : null;
        boolean retireEmpty = retireSet.isEmpty();
        boolean hideEmpty = hideSet.isEmpty();
        boolean allowFine1m = camera.allowFine1m();
        double r1FineMax = radii.r1Fine1mBlocks() * 1.26;
        double r1FineMaxSq = r1FineMax * r1FineMax;

        int scanned = 0;
        for (; scanned < scanCap; scanned++) {
            if (scanBudgetNs > 0L && scanned >= 256 && (scanned & 127) == 0
                    && (System.nanoTime() - scanStartNs) >= scanBudgetNs) {
                break;
            }
            int idx = start + scanned;
            if (idx >= n) {
                idx -= n;
            }
            PyramidResidencyCache.NodeEntry e = entries.get(idx);
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            if (e.nodeShift == 0) {
                if (!allowFine1m || e.tier != ResidencyTier.L1_2M || e.derivedChild) {
                    continue;
                }
                if (!zoomActive && CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) > r1FineMaxSq) {
                    continue;
                }
                if (dataRev > 0L && pacing != null && pacing.isKnownMissingFine1m(e.canonicalKey, dataRev)) {
                    continue;
                }
                if ((!retireEmpty && retireSet.contains(e.tieredKey))
                        || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                    continue;
                }
                CutSetMaskSolver.evaluateWithDataInto(camera, radii, e.canonicalKey, dataSource, desiredScratch);
                if (!desiredScratch.fine1mDesired) {
                    continue;
                }
                if (dataSource.hasNodeData(e.canonicalKey, ResidencyTier.L1_1M)) {
                    candidates.add(new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), true));
                } else if (dataRev > 0L && pacing != null
                        && !dataSource.isDataLoadPending(e.canonicalKey, ResidencyTier.L1_1M)) {
                    pacing.recordMissingFine1m(e.canonicalKey, dataRev);
                }
            } else {
                if (!zoomActive) {
                    double maxRefineDist = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii) * 1.26;
                    if (CutSetMaskSolver.nearestHorizDistSq(e.canonicalKey, camera) > maxRefineDist * maxRefineDist) {
                        continue;
                    }
                }
                if ((!retireEmpty && retireSet.contains(e.tieredKey))
                        || (!hideEmpty && hideSet.contains(e.tieredKey))) {
                    continue;
                }
                if (seenKeys != null && seenKeys.contains(e.tieredKey)) {
                    continue;
                }
                if (tryAddSuperRefineCandidate(e, camera, radii, dataSource, desiredScratch, seenKeys, candidates)
                        && rollingSlice) {
                    long colKey = CutSetMaskSolver.horizontalColumnGroupKey(e.canonicalKey, false);
                    if (completedCols.add(colKey)) {
                        completeSiblingNyRefine(
                                e, cache, camera, radii, dataSource, desiredScratch,
                                retireSet, hideSet, retireEmpty, hideEmpty, seenKeys, candidates);
                    }
                }
            }
        }
        if (pacing != null) {
            pacing.advanceRefineCursor(start, scanned, n);
        }
        return candidates;
    }

    private static boolean tryAddSuperRefineCandidate(
            PyramidResidencyCache.NodeEntry e,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        CutSetMaskSolver.evaluateWithDataInto(camera, radii, e.canonicalKey, dataSource, desiredScratch);
        if (desiredScratch.desiredLod >= e.lodLevel) {
            return false;
        }
        double ringR = CutSetMaskSolver.ringRadiusForLod(e.lodLevel - 1, radii);
        int childShift = e.nodeShift == 2 ? 0 : (e.nodeShift - 1);
        boolean farChildWithinRingCap = desiredScratch.zoomBoosted
                || desiredScratch.nearestDistMeters < ringR - 16.0
                || CutSetMaskSolver.farthestChildHorizDist(e.canonicalKey, childShift, camera) <= ringR * 1.25 + 16.0;
        if (!farChildWithinRingCap) {
            return false;
        }
        if (seenKeys != null) {
            seenKeys.add(e.tieredKey);
        }
        candidates.add(new CutSetMaskSolver.RefineCandidate(e, desiredScratch.toImmutable(), false));
        return true;
    }

    private static void completeSiblingNyRefine(
            PyramidResidencyCache.NodeEntry seed,
            PyramidResidencyCache cache,
            LodDesiredField.CameraFieldInput camera,
            LodDesiredField.BaselineRingRadii radii,
            PyramidDataSource dataSource,
            LodDesiredField.MutableDesiredNodeResult desiredScratch,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            boolean retireEmpty,
            boolean hideEmpty,
            PrimitiveLongHashSet seenKeys,
            List<CutSetMaskSolver.RefineCandidate> candidates) {
        int shift = seed.nodeShift;
        int ext = 1 << shift;
        int nx = PackedNodeKey.nx(seed.canonicalKey);
        int nz = PackedNodeKey.nz(seed.canonicalKey);
        int seedNy = PackedNodeKey.ny(seed.canonicalKey);
        int minNy = Math.floorDiv(camera.minSecY(), ext);
        int maxNy = Math.floorDiv(camera.maxSecY(), ext);
        for (int ny = minNy; ny <= maxNy; ny++) {
            if (ny == seedNy) {
                continue;
            }
            long sibTiered = PackedNodeKey.withTier(PackedNodeKey.pack(shift, nx, nz, ny), ResidencyTier.SUPER);
            if (seenKeys.contains(sibTiered)
                    || (!retireEmpty && retireSet.contains(sibTiered))
                    || (!hideEmpty && hideSet.contains(sibTiered))) {
                continue;
            }
            PyramidResidencyCache.NodeEntry sib = cache.entry(sibTiered);
            if (sib != null && sib.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                tryAddSuperRefineCandidate(sib, camera, radii, dataSource, desiredScratch, seenKeys, candidates);
            }
        }
    }

    static void reconcileL0Precedence(
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PyramidDataSource dataSource,
            boolean dataRevisionChanged,
            CutSetSolverPacingState pacing,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> urgentSplitNodes,
            List<PyramidResidencyCache.NodeEntry> parentsWithVacatedL0,
            int[] stats) {
        boolean useUnionAabb = false;
        boolean unionEmpty = false;
        int uMinX = 0;
        int uMaxX = 0;
        int uMinZ = 0;
        int uMaxZ = 0;
        if (pacing != null) {
            int[] box = pacing.unionAabbScratch;
            useUnionAabb = pacing.populateUnionL0Aabb(mask, box);
            if (useUnionAabb) {
                uMinX = box[0];
                uMaxX = box[1];
                uMinZ = box[2];
                uMaxZ = box[3];
                unionEmpty = uMinX > uMaxX || uMinZ > uMaxZ;
            }
        }
        List<PyramidResidencyCache.NodeEntry> entries = cache.allEntries();
        boolean retireEmpty = retireSet.isEmpty();
        int aabbSkipped = 0;
        for (int i = 0, n = entries.size(); i < n; i++) {
            PyramidResidencyCache.NodeEntry e = entries.get(i);
            if (useUnionAabb) {
                int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
                int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
                int ext = 1 << e.nodeShift;
                boolean disjoint = unionEmpty
                        || (x0 + ext) <= uMinX || x0 > uMaxX
                        || (z0 + ext) <= uMinZ || z0 > uMaxZ;
                if (disjoint) {
                    if (e.nodeShift == 0) {
                        if (!e.hiddenByL0) {
                            aabbSkipped++;
                            continue;
                        }
                    } else if (e.childCount == 0) {
                        if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                            aabbSkipped++;
                            continue;
                        }
                    } else if (!e.hadL0SkippedChild && !dataRevisionChanged) {
                        aabbSkipped++;
                        continue;
                    }
                }
            }
            if (!retireEmpty && retireSet.contains(e.tieredKey)) {
                continue;
            }
            if (e.nodeShift == 0) {
                reconcileShift0L0Precedence(e, cache, mask, retireSet, hideSet, unhideSet, plannedHides, stats);
            } else if (e.childCount == 0) {
                CutSetMaskSolver.L0Coverage cov = CutSetMaskSolver.classifyL0Coverage(e.canonicalKey, mask, dataSource);
                if (cov == CutSetMaskSolver.L0Coverage.ALL_L0) {
                    if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                        CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
                        stats[2]++;
                    }
                } else if (cov == CutSetMaskSolver.L0Coverage.NONE) {
                    if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN) {
                        if (e.hiddenEmptyRefined) {
                            if (dataRevisionChanged
                                    && CutSetMaskSolver.hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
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
                    && CutSetMaskSolver.hasUncoveredNonL0SubCell(e, cache, mask, dataSource, retireSet)) {
                parentsWithVacatedL0.add(e);
            }
        }
        if (pacing != null && aabbSkipped > 0) {
            pacing.recordL0AabbSkippedNodes(aabbSkipped);
        }
    }

    private static void reconcileShift0L0Precedence(
            PyramidResidencyCache.NodeEntry e,
            PyramidResidencyCache cache,
            ColumnEmptyMaskView mask,
            PrimitiveLongHashSet retireSet,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            int[] stats) {
        int sx = PackedNodeKey.originSectionX(e.canonicalKey);
        int sy = PackedNodeKey.originSectionY(e.canonicalKey);
        int sz = PackedNodeKey.originSectionZ(e.canonicalKey);
        if (mask.isL0Known(sx, sy, sz)) {
            if (e.tier == ResidencyTier.L1_1M) {
                retireSet.add(e.tieredKey);
                PyramidResidencyCache.NodeEntry l12mParent = cache.entry(e.parentTieredKey);
                if (l12mParent != null && !retireSet.contains(l12mParent.tieredKey)) {
                    CutSetMaskSolver.recordHide(l12mParent, true, false, hideSet, plannedHides);
                }
                stats[2]++;
            } else if (e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
                stats[2]++;
            } else if (e.childCount == 0 && !e.hiddenByL0) {
                CutSetMaskSolver.recordHide(e, true, false, hideSet, plannedHides);
            }
        } else if (e.state == PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN
                && e.hiddenByL0
                && !CutSetMaskSolver.hasNonRetiredChild(e, retireSet)) {
            unhideSet.add(e.tieredKey);
            stats[3]++;
        }
    }

    static boolean hasNonRetiredFallbackRootInBounds(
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
            if (CutSetMaskSolver.containsKey(retireSet, rootKey)) {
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

    static void collectNonRetiredFallbackRootsInBounds(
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
            if (CutSetMaskSolver.containsKey(retireSet, rootKey)) {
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

    static void collectNonRetiredDescendants(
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
}
