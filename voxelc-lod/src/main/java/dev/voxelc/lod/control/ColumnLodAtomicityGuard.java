package dev.voxelc.lod.control;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless horizontal-column LOD atomicity verifier shared by {@link
 * StagedAtomicColumnUploader}, {@link CutSetUrgentSplitPlanner}, {@link
 * CutSetFallbackHandoffPlanner}, and {@link CutSetMaskSolver}.
 *
 * <p>Guarantees that no single horizontal chunk column {@code (sx, sz)} commits two distinct {@code
 * ACTIVE} macro LOD levels in the same frame across candidate uploads, reparents, reconciled staged
 * VRAM slots, same-frame earlier {@code plannedUploads}/{@code stagedCommitUploads}, or
 * existing/unhiding {@link PyramidResidencyCache} entries across {@code L1_1M}, {@code L1_2M}, and
 * {@code SUPER} ({@code shift 2..4}).
 */
final class ColumnLodAtomicityGuard {

    /**
     * Local keys being hidden or retired by the current candidate column transition (not yet copied
     * into frame-level {@code hideSet}/{@code retireSet}).
     */
    record LocalExclusions(
            List<Long> hideKeys,
            List<CutSetMaskSolver.PlannedHide> plannedHides,
            List<PyramidResidencyCache.NodeEntry> hidingEntries,
            PrimitiveLongList retires,
            List<CutSetMaskSolver.PlannedHandoffRetire> handoffRetires) {
        static final LocalExclusions EMPTY = new LocalExclusions(null, null, null, null, null);
    }

    private ColumnLodAtomicityGuard() {}

    /**
     * Returns {@code true} iff admitting {@code colCands} as {@code ACTIVE} whole-column roots
     * (retiring only each candidate's own covered fallback {@code L1_2M} roots) causes zero
     * horizontal column-LOD conflicts with {@code cache}, {@code unhideSet}, or same-frame uploads.
     */
    static boolean canCommitWholeColumnActiveRootWithoutConflict(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            int rootShift,
            ResidencyTier rootTier,
            int rootLod,
            long frameIndex,
            PyramidDataSource dataSource,
            PyramidResidencyCache cache,
            List<CutSetMaskSolver.PlannedUpload> sameFramePlannedUploads,
            List<CutSetMaskSolver.PlannedUpload> sameFrameStagedCommits,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        if (colCands == null || colCands.isEmpty()) {
            return true;
        }
        List<CutSetMaskSolver.PlannedUpload> candPlanned = new ArrayList<>(colCands.size());
        List<CutSetMaskSolver.PlannedHandoffRetire> candHandoffs = null;
        PrimitiveLongList fbs = null;
        for (int i = 0, n = colCands.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate cand = colCands.get(i);
            UploadTicket ticket =
                    CutSetMaskSolver.buildNativeTicket(
                            cand.canonicalKey(),
                            rootTier,
                            rootLod,
                            rootShift,
                            false,
                            frameIndex,
                            dataSource);
            candPlanned.add(
                    new CutSetMaskSolver.PlannedUpload(
                            ticket,
                            PyramidResidencyCache.NO_PARENT,
                            PyramidResidencyCache.NodeResidencyState.ACTIVE,
                            false,
                            false,
                            false));
            if (cand.handoffFallbackL1() && cache != null) {
                if (fbs == null) {
                    fbs = new PrimitiveLongList();
                    candHandoffs = new ArrayList<>();
                } else {
                    fbs.clear();
                }
                CutSetTreeQueries.collectNonRetiredFallbackRootsInBounds(
                        cand.canonicalKey(), cache, retireSet, fbs);
                for (int j = 0, fn = fbs.size(); j < fn; j++) {
                    candHandoffs.add(
                            new CutSetMaskSolver.PlannedHandoffRetire(
                                    fbs.get(j), cand.tieredKey()));
                }
            }
        }
        LocalExclusions excl =
                candHandoffs == null
                        ? LocalExclusions.EMPTY
                        : new LocalExclusions(null, null, null, null, candHandoffs);
        return !hasExternalColumnLodConflict(
                candPlanned,
                List.of(),
                sameFramePlannedUploads,
                sameFrameStagedCommits,
                excl,
                cache,
                hideSet,
                unhideSet,
                retireSet);
    }

    static boolean canWholeColumnFallbackDirectCoarse(
            List<RootHorizonGridScanner.RootCandidate> colCands,
            PyramidResidencyCache cache,
            PyramidDataSource dataSource,
            PrimitiveLongHashSet retireSet) {
        for (int i = 0, n = colCands.size(); i < n; i++) {
            RootHorizonGridScanner.RootCandidate c = colCands.get(i);
            if (c.cov() != CutSetMaskSolver.L0Coverage.NONE) {
                return false;
            }
            if (c.handoffFallbackL1()
                    && !CutSetFallbackHandoffPlanner.superNodeCoversFallbackRootsInSubBounds(
                            c.canonicalKey(), c.canonicalKey(), cache, dataSource, retireSet)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks internal + same-frame + {@code cache}/{@code unhideSet} column-LOD conflicts across
     * all horizontal chunk columns spanned by {@code colPlanned} and {@code colReparents}.
     */
    static boolean hasExternalColumnLodConflict(
            List<CutSetMaskSolver.PlannedUpload> colPlanned,
            List<CutSetMaskSolver.PlannedReparent> colReparents,
            List<CutSetMaskSolver.PlannedUpload> sameFramePlannedUploads,
            List<CutSetMaskSolver.PlannedUpload> sameFrameStagedCommits,
            LocalExclusions localExclusions,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        if ((colPlanned == null || colPlanned.isEmpty())
                && (colReparents == null || colReparents.isEmpty())) {
            return false;
        }
        LocalExclusions excl = localExclusions != null ? localExclusions : LocalExclusions.EMPTY;
        PrimitiveLongLongMap lodByCol = new PrimitiveLongLongMap(32);
        boolean anyActive = false;
        if (colPlanned != null) {
            for (int i = 0, n = colPlanned.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = colPlanned.get(i);
                if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    continue;
                }
                UploadTicket t = pu.ticket();
                if (isHiddenOrRetired(t.tieredNodeKey(), hideSet, retireSet, excl)) {
                    continue;
                }
                if (recordColumnLodConflict(
                        lodByCol,
                        PackedNodeKey.stripTier(t.tieredNodeKey()),
                        t.nodeShift(),
                        t.lodLevel())) {
                    return true;
                }
                if (t.lodLevel() > 0) {
                    anyActive = true;
                }
            }
        }
        return hasReparentOrExternalConflict(
                lodByCol,
                anyActive,
                colPlanned,
                colReparents,
                null,
                sameFramePlannedUploads,
                sameFrameStagedCommits,
                cache,
                hideSet,
                unhideSet,
                retireSet,
                excl);
    }

    /**
     * Checks reconciled effective VRAM LODs for an active staged column (across {@code
     * groupPlanned}, {@code groupReparents}, same-frame earlier uploads, and {@code cache}/{@code
     * unhideSet}) before mutating output Delta lists.
     */
    static boolean hasReconciledStagedColumnLodConflict(
            List<CutSetMaskSolver.PlannedUpload> groupPlanned,
            List<CutSetMaskSolver.PlannedReparent> groupReparents,
            List<CutSetMaskSolver.PlannedUpload> sameFramePlannedUploads,
            List<CutSetMaskSolver.PlannedUpload> sameFrameStagedCommits,
            LocalExclusions localExclusions,
            PrimitiveLongHashSet stagedResidentKeys,
            PrimitiveLongHashSet stagedEmptyKeys,
            PrimitiveLongLongMap stagedDerivedLodByKey,
            PrimitiveLongLongMap stagedColLod,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet) {
        LocalExclusions excl = localExclusions != null ? localExclusions : LocalExclusions.EMPTY;
        PrimitiveLongLongMap lodByCol = new PrimitiveLongLongMap(32);
        boolean anyActive = false;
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
                effLod =
                        StagedAtomicColumnUploader.alignFreshUploadToStagedColumnLod(
                                        pu, stagedColLod)
                                .ticket()
                                .lodLevel();
            }
            if (recordColumnLodConflict(
                    lodByCol, PackedNodeKey.stripTier(key), pu.ticket().nodeShift(), effLod)) {
                return true;
            }
            if (effLod > 0) {
                anyActive = true;
            }
        }
        return hasReparentOrExternalConflict(
                lodByCol,
                anyActive,
                groupPlanned,
                groupReparents,
                stagedEmptyKeys,
                sameFramePlannedUploads,
                sameFrameStagedCommits,
                cache,
                hideSet,
                unhideSet,
                retireSet,
                excl);
    }

    private static boolean hasReparentOrExternalConflict(
            PrimitiveLongLongMap lodByCol,
            boolean anyActiveInPlanned,
            List<CutSetMaskSolver.PlannedUpload> planned,
            List<CutSetMaskSolver.PlannedReparent> reparents,
            PrimitiveLongHashSet skipPlannedKeys,
            List<CutSetMaskSolver.PlannedUpload> sameFramePlannedUploads,
            List<CutSetMaskSolver.PlannedUpload> sameFrameStagedCommits,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        boolean anyActive = anyActiveInPlanned;
        if (reparents != null && cache != null) {
            for (int i = 0, n = reparents.size(); i < n; i++) {
                PyramidResidencyCache.NodeEntry e = cache.entry(reparents.get(i).childTieredKey());
                if (e == null
                        || e.lodLevel <= 0
                        || isHiddenOrRetired(e.tieredKey, hideSet, retireSet, excl)
                        || !isActiveOrUnhiding(e, unhideSet)) {
                    continue;
                }
                if (recordColumnLodConflict(lodByCol, e.canonicalKey, e.nodeShift, e.lodLevel)) {
                    return true;
                }
                anyActive = true;
            }
        }
        if (!anyActive) {
            return false;
        }
        if (hasSameFrameUploadConflict(
                        lodByCol, sameFramePlannedUploads, true, hideSet, retireSet, excl)
                || hasSameFrameUploadConflict(
                        lodByCol, sameFrameStagedCommits, false, hideSet, retireSet, excl)) {
            return true;
        }
        return hasCacheColumnLodConflict(
                lodByCol,
                planned,
                reparents,
                skipPlannedKeys,
                cache,
                hideSet,
                unhideSet,
                retireSet,
                excl);
    }

    private static boolean hasSameFrameUploadConflict(
            PrimitiveLongLongMap lodByCol,
            List<CutSetMaskSolver.PlannedUpload> list,
            boolean skipPreUploadOnly,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            CutSetMaskSolver.PlannedUpload pu = list.get(i);
            if ((skipPreUploadOnly && pu.preUploadOnly())
                    || pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            UploadTicket t = pu.ticket();
            if (t.lodLevel() <= 0
                    || isHiddenOrRetired(t.tieredNodeKey(), hideSet, retireSet, excl)) {
                continue;
            }
            if (conflictsWithLodByCol(
                    lodByCol,
                    PackedNodeKey.stripTier(t.tieredNodeKey()),
                    t.nodeShift(),
                    t.lodLevel())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCacheColumnLodConflict(
            PrimitiveLongLongMap lodByCol,
            List<CutSetMaskSolver.PlannedUpload> planned,
            List<CutSetMaskSolver.PlannedReparent> reparents,
            PrimitiveLongHashSet skipPlannedKeys,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        if (cache == null || cache.allEntries().isEmpty()) {
            return false;
        }
        PrimitiveLongHashSet probedHoriz = new PrimitiveLongHashSet(32);
        if (planned != null) {
            for (int i = 0, n = planned.size(); i < n; i++) {
                CutSetMaskSolver.PlannedUpload pu = planned.get(i);
                if (pu.initialState() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                    continue;
                }
                long key = pu.ticket().tieredNodeKey();
                if (skipPlannedKeys != null && skipPlannedKeys.contains(key)) {
                    continue;
                }
                if (probeFootprintInCache(
                        lodByCol,
                        probedHoriz,
                        PackedNodeKey.stripTier(key),
                        pu.ticket().nodeShift(),
                        cache,
                        hideSet,
                        unhideSet,
                        retireSet,
                        excl)) {
                    return true;
                }
            }
        }
        if (reparents != null) {
            for (int i = 0, n = reparents.size(); i < n; i++) {
                PyramidResidencyCache.NodeEntry e = cache.entry(reparents.get(i).childTieredKey());
                if (e == null || !isActiveOrUnhiding(e, unhideSet)) {
                    continue;
                }
                if (probeFootprintInCache(
                        lodByCol,
                        probedHoriz,
                        e.canonicalKey,
                        e.nodeShift,
                        cache,
                        hideSet,
                        unhideSet,
                        retireSet,
                        excl)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean probeFootprintInCache(
            PrimitiveLongLongMap lodByCol,
            PrimitiveLongHashSet probedHoriz,
            long canonicalKey,
            int nodeShift,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        int span = 1 << Math.clamp(nodeShift, 0, 4);
        int x0 = PackedNodeKey.originSectionX(canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(canonicalKey);
        for (int dz = 0; dz < span; dz++) {
            int sz = z0 + dz;
            for (int dx = 0; dx < span; dx++) {
                int sx = x0 + dx;
                if (probeHorizKeyInCache(
                                lodByCol,
                                probedHoriz,
                                PackedNodeKey.pack(0, sx, sz, 0),
                                cache,
                                hideSet,
                                unhideSet,
                                retireSet,
                                excl)
                        || probeHorizKeyInCache(
                                lodByCol,
                                probedHoriz,
                                PackedNodeKey.pack(2, sx >> 2, sz >> 2, 0),
                                cache,
                                hideSet,
                                unhideSet,
                                retireSet,
                                excl)
                        || probeHorizKeyInCache(
                                lodByCol,
                                probedHoriz,
                                PackedNodeKey.pack(3, sx >> 3, sz >> 3, 0),
                                cache,
                                hideSet,
                                unhideSet,
                                retireSet,
                                excl)
                        || probeHorizKeyInCache(
                                lodByCol,
                                probedHoriz,
                                PackedNodeKey.pack(4, sx >> 4, sz >> 4, 0),
                                cache,
                                hideSet,
                                unhideSet,
                                retireSet,
                                excl)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean probeHorizKeyInCache(
            PrimitiveLongLongMap lodByCol,
            PrimitiveLongHashSet probedHoriz,
            long horizKey,
            PyramidResidencyCache cache,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet unhideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        if (!probedHoriz.add(horizKey)) {
            return false;
        }
        for (PyramidResidencyCache.NodeEntry e = cache.firstInHorizColumn(horizKey);
                e != null;
                e = e.horizNext) {
            if (e.lodLevel <= 0
                    || isHiddenOrRetired(e.tieredKey, hideSet, retireSet, excl)
                    || !isActiveOrUnhiding(e, unhideSet)) {
                continue;
            }
            if (conflictsWithLodByCol(lodByCol, e.canonicalKey, e.nodeShift, e.lodLevel)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isActiveOrUnhiding(
            PyramidResidencyCache.NodeEntry e, PrimitiveLongHashSet unhideSet) {
        return e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                || (unhideSet != null && CutSetMaskSolver.containsKey(unhideSet, e.tieredKey));
    }

    private static boolean isHiddenOrRetired(
            long tieredKey,
            PrimitiveLongHashSet hideSet,
            PrimitiveLongHashSet retireSet,
            LocalExclusions excl) {
        if ((retireSet != null && CutSetMaskSolver.containsKey(retireSet, tieredKey))
                || (hideSet != null && CutSetMaskSolver.containsKey(hideSet, tieredKey))) {
            return true;
        }
        if (excl.hideKeys() != null) {
            for (int i = 0, n = excl.hideKeys().size(); i < n; i++) {
                if (excl.hideKeys().get(i) == tieredKey) {
                    return true;
                }
            }
        }
        if (excl.plannedHides() != null) {
            for (int i = 0, n = excl.plannedHides().size(); i < n; i++) {
                if (excl.plannedHides().get(i).tieredKey() == tieredKey) {
                    return true;
                }
            }
        }
        if (excl.hidingEntries() != null) {
            for (int i = 0, n = excl.hidingEntries().size(); i < n; i++) {
                if (excl.hidingEntries().get(i).tieredKey == tieredKey) {
                    return true;
                }
            }
        }
        if (excl.retires() != null) {
            for (int i = 0, n = excl.retires().size(); i < n; i++) {
                if (excl.retires().get(i) == tieredKey) {
                    return true;
                }
            }
        }
        if (excl.handoffRetires() != null) {
            for (int i = 0, n = excl.handoffRetires().size(); i < n; i++) {
                if (excl.handoffRetires().get(i).fallbackTieredKey() == tieredKey) {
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

    private static boolean conflictsWithLodByCol(
            PrimitiveLongLongMap lodByCol, long canonicalKey, int nodeShift, int lodLevel) {
        int span = 1 << Math.clamp(nodeShift, 0, 4);
        int x0 = PackedNodeKey.originSectionX(canonicalKey);
        int z0 = PackedNodeKey.originSectionZ(canonicalKey);
        for (int dz = 0; dz < span; dz++) {
            for (int dx = 0; dx < span; dx++) {
                long expected =
                        lodByCol.getOrDefault(PackedNodeKey.columnKey(0, x0 + dx, z0 + dz), -1L);
                if (expected >= 0L && expected != lodLevel) {
                    return true;
                }
            }
        }
        return false;
    }
}
