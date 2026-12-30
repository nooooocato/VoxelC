package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RF-20 regression tests locking two permanent coarsen deadlocks:
 *
 * <ul>
 *   <li>{@code [R20-B2]} Dropped COW super-node refresh when {@code dataRevision} increments while
 *       a resident {@code DORMANT_HIDDEN} super-node's page is temporarily uncached ({@code
 *       hasNodeData == false}, {@code isDataLoadPending == true}) and later finishes loading with
 *       unchanged {@code dataRevision} and incremented {@code ramLoadGeneration}.
 *   <li>{@code [R20-B3]} Orphaned standalone fallback {@code L1_2M} root inside an absent {@code
 *       L3(ny=1)} sibling beneath a {@code DORMANT_HIDDEN} {@code L4(ny=0)} ancestor blocking
 *       {@code L3(ny=0)} from coarsening its {@code ACTIVE L2} children even after {@code L3(ny=1)}
 *       rolls up native super-node data.
 * </ul>
 */
final class StaleSuperRefreshAndOrphanFallbackRecoveryTest {

    private static UploadTicket nativeTicket(
            long tieredKey, int lod, int shift, int voxelQuads, long frameIndex) {
        return new UploadTicket(
                tieredKey, lod, shift, false, false, false, voxelQuads, 0, frameIndex);
    }

    private static HorizonArenaPort recordingAcceptAllPort(List<UploadTicket> recordedUploads) {
        return new HorizonArenaPort() {
            @Override
            public ApplyResult applyDelta(CutSetDelta delta) {
                List<UploadTicket> ups = delta.uploads();
                if (ups.isEmpty()) {
                    return new ApplyResult(
                            0,
                            delta.hideKeys().length,
                            delta.unhideKeys().length,
                            delta.retireKeys().length,
                            0);
                }
                recordedUploads.addAll(ups);
                byte[] outcomes = new byte[ups.size()];
                return new ApplyResult(
                        ups.size(),
                        delta.hideKeys().length,
                        delta.unhideKeys().length,
                        delta.retireKeys().length,
                        0,
                        outcomes);
            }

            @Override
            public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                return new ArenaPressureSnapshot(
                        frameIndex,
                        0L,
                        1_000_000L,
                        0L,
                        1_000_000L,
                        4,
                        4096,
                        0,
                        4096,
                        0,
                        4096,
                        0L,
                        0L,
                        0,
                        0,
                        0.0);
            }

            @Override
            public int drainQuarantine(long completedFrameIndex) {
                return 0;
            }

            @Override
            public void resetForEpoch(long newWorldEpoch) {}
        };
    }

    private static void assertZeroMixedLodColumns(PyramidResidencyCache cache) {
        Map<Long, Integer> activeLodByColumn = new HashMap<>();
        for (PyramidResidencyCache.NodeEntry e : cache.allEntries()) {
            if (e.state != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            int x0 = PackedNodeKey.originSectionX(e.canonicalKey);
            int z0 = PackedNodeKey.originSectionZ(e.canonicalKey);
            int ext = PackedNodeKey.extentSections(e.canonicalKey);
            for (int sx = x0; sx < x0 + ext; sx++) {
                for (int sz = z0; sz < z0 + ext; sz++) {
                    long colKey = (((long) sx) << 32) | (sz & 0xFFFFFFFFL);
                    Integer prev = activeLodByColumn.putIfAbsent(colKey, e.lodLevel);
                    if (prev != null) {
                        assertEquals(
                                prev.intValue(),
                                e.lodLevel,
                                "Horizontal column ("
                                        + sx
                                        + ", "
                                        + sz
                                        + ") must never mix ACTIVE LODs");
                    }
                }
            }
        }
    }

    @Test
    void superRefreshResumesAfterAsyncLoadAndUnblocksDormantSuperCoarsening() {
        // [R20-B2]: Resident DORMANT_HIDDEN L3(0,0,0) (cached vq=100) has ACTIVE L2(0,0,0) child.
        // Frame 1: dataRev bumps 1 -> 2 while L3's page is temporarily uncached/async-loading
        // (hasNodeData=false, isDataLoadPending=true).
        // Frame 2+: async load finishes (ramLoadGeneration 0 -> 1, dataRev stays 2,
        // hasNodeData=true, isDataLoadPending=false, liveVq=250) at desiredLod == 3 (dist > R2 +
        // 24 m). Solver must resume the deferred COW super-node refresh and unblock L3 coarsening.
        long l3Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Tiered = PackedNodeKey.withTier(l3Canon, ResidencyTier.SUPER);
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);

        List<UploadTicket> recordedUploads = new ArrayList<>();
        NestedMonotoneResidencyController ctrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(recordedUploads));
        ctrl.cache()
                .registerResident(
                        nativeTicket(l3Tiered, 3, 3, 100, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(l2Tiered, 2, 2, 50, 0L),
                        l3Tiered,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        LodDesiredField.CameraFieldInput camLod2 =
                new LodDesiredField.CameraFieldInput(
                        0.0, 64.0, -250.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 3, 0, 7, false);
        LodDesiredField.CameraFieldInput camLod3 =
                new LodDesiredField.CameraFieldInput(
                        0.0, 64.0, -500.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 3, 0, 7, false);

        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camLod3);
        LodDesiredField.DesiredNodeResult lod2Eval =
                LodDesiredField.evaluateNode(camLod2, l3Canon, 0, 0);
        LodDesiredField.DesiredNodeResult lod3Eval =
                LodDesiredField.evaluateNode(camLod3, l3Canon, 0, 0);
        assertEquals(2, lod2Eval.desiredLod(), "Precondition: Frame 1 camera must sit in LOD 2");
        assertEquals(3, lod3Eval.desiredLod(), "Precondition: Frame 2+ camera must sit in LOD 3");
        assertTrue(
                lod3Eval.nearestDistMeters()
                                > radii.r2Blocks()
                                        + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                        && lod3Eval.nearestDistMeters() < radii.r3Blocks(),
                "Precondition: L3 must be past R2 + 24 m coarsen hysteresis and inside R3");

        long[] dataRev = {1L};
        long[] ramLoadGen = {0L};
        boolean[] l3HasData = {true};
        boolean[] l3LoadPending = {false};
        boolean[] l3PageDirty = {false};
        int[] l3LiveVq = {100};

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l3Canon || canonicalNodeKey == l2Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier != ResidencyTier.SUPER) {
                            return false;
                        }
                        if (canonicalNodeKey == l3Canon) {
                            return l3HasData[0];
                        }
                        return canonicalNodeKey == l2Canon;
                    }

                    @Override
                    public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER
                                && canonicalNodeKey == l3Canon
                                && l3LoadPending[0];
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return ramLoadGen[0];
                    }

                    @Override
                    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
                        return canonicalSuperKey == l3Canon && l3PageDirty[0];
                    }

                    @Override
                    public boolean hasAnyDataInPage(int pageX, int pageZ) {
                        return pageX == 0 && pageZ == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InRegion(int regionX, int regionZ) {
                        return false;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return false;
                    }

                    @Override
                    public boolean hasAnyFine1mData() {
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return canonicalNodeKey == l3Canon ? l3LiveVq[0] : 50;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }
                };

        // Baseline frame at dataRev=1 so lastObservedDataRevision starts at 1.
        ctrl.stepFrame(1L, camLod2, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                100,
                ctrl.cache().entry(l3Tiered).estimatedVoxelQuads,
                "Baseline frame must preserve L3 cached estimatedVoxelQuads");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                ctrl.cache().entry(l3Tiered).state,
                "Baseline frame must keep L3 DORMANT_HIDDEN in LOD 2 ring");

        // Frame 1: dataRev bumps 1 -> 2 while L3's page is evicted and loading asynchronously.
        dataRev[0] = 2L;
        l3HasData[0] = false;
        l3LoadPending[0] = true;
        l3PageDirty[0] = true;
        l3LiveVq[0] = 250;
        ctrl.stepFrame(2L, camLod2, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                100,
                ctrl.cache().entry(l3Tiered).estimatedVoxelQuads,
                "Uncached L3 must not be refreshed while async load is still pending");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                ctrl.cache().entry(l3Tiered).state,
                "L3 must remain DORMANT_HIDDEN on Frame 1 before async load completes");

        // Frame 2..5: Async load completes (ramLoadGeneration 0 -> 1, dataRev STAYS 2).
        ramLoadGen[0] = 1L;
        l3HasData[0] = true;
        l3LoadPending[0] = false;
        for (long frame = 3L; frame <= 6L; frame++) {
            ctrl.stepFrame(frame, camLod3, ColumnEmptyMaskView.EMPTY, ds);
        }

        boolean emittedL3CowRefresh =
                recordedUploads.stream()
                        .anyMatch(t ->
                                t.tieredNodeKey() == l3Tiered
                                        && t.replacesExistingSlot()
                                        && t.estimatedVoxelQuads() == 250);
        assertTrue(
                emittedL3CowRefresh,
                "After async super-node load finishes with unchanged dataRev=2 and bumped"
                        + " ramLoadGeneration, solver must emit COW refresh upload for L3");
        PyramidResidencyCache.NodeEntry l3After = ctrl.cache().entry(l3Tiered);
        assertNotNull(l3After, "L3 must remain resident after COW refresh and coarsen");
        assertEquals(
                250,
                l3After.estimatedVoxelQuads,
                "L3 cache entry must reflect refreshed 250-quad geometry after COW upload");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                l3After.state,
                "Freshly COW-refreshed L3 must unblock coarsening and transition to ACTIVE");
        assertFalse(
                ctrl.cache().isResident(l2Tiered),
                "Coarsening L3 to ACTIVE must retire its L2 child");
    }

    @Test
    void dormantL4BackfillsMissingL3SiblingForOrphanFallbackAndUnblocksColumnCoarsen() {
        // [R20-B3]: Exact freecam_stop_2 topology at desiredLod == 3:
        // - L4(nx=0, nz=0, ny=0) [sy=0..15] is DORMANT_HIDDEN in cache.
        // - L3(nx=0, nz=0, ny=0) [sy=0..7] is DORMANT_HIDDEN with ACTIVE L2(nx=1, nz=0, ny=0)
        //   child [sx=4..7, sy=0..3, sz=0..3], parent = L4(ny=0).
        // - L3(nx=0, nz=0, ny=1) [sy=8..15] is absent (null) in cache, while a standalone fallback
        //   L1_2M root sits at (sx=0, sy=8, sz=0) (outside L2(1,0,0)'s horizontal column so
        //   Phase-1 eviction cannot delete it), and dataSource now reports rolled-up native data
        //   for L3(ny=1) covering that fallback column.
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long l3Ny0Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Ny0 = PackedNodeKey.withTier(l3Ny0Canon, ResidencyTier.SUPER);
        long l3Ny1Canon = PackedNodeKey.fromSection(3, 0, 8, 0);
        long l3Ny1 = PackedNodeKey.withTier(l3Ny1Canon, ResidencyTier.SUPER);
        long l2ChildCanon = PackedNodeKey.fromSection(2, 4, 0, 0);
        long l2Child = PackedNodeKey.withTier(l2ChildCanon, ResidencyTier.SUPER);
        long l2AboveFbCanon = PackedNodeKey.fromSection(2, 0, 8, 0);
        long fbCanon = PackedNodeKey.packLod0(0, 8, 0);
        long fbTiered = PackedNodeKey.withTier(fbCanon, ResidencyTier.L1_2M);

        List<UploadTicket> recordedUploads = new ArrayList<>();
        NestedMonotoneResidencyController ctrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(recordedUploads));
        ctrl.cache()
                .registerResident(
                        nativeTicket(l4Ny0, 4, 4, 64, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(l3Ny0, 3, 3, 32, 0L),
                        l4Ny0,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(l2Child, 2, 2, 16, 0L),
                        l3Ny0,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(fbTiered, 1, 0, 12, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.0, 96.0, -500.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 4, 0, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        LodDesiredField.DesiredNodeResult l3Eval =
                LodDesiredField.evaluateNode(cam, l3Ny0Canon, 0, 0);
        LodDesiredField.DesiredNodeResult l4Eval =
                LodDesiredField.evaluateNode(cam, l4Ny0Canon, 0, 0);
        assertEquals(3, l3Eval.desiredLod(), "Precondition: L3 must target desiredLod == 3");
        assertEquals(3, l4Eval.desiredLod(), "Precondition: L4 must NOT be eligible to coarsen");
        assertTrue(
                l3Eval.nearestDistMeters()
                                > radii.r2Blocks()
                                        + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                        && l3Eval.nearestDistMeters() < radii.r3Blocks(),
                "Precondition: distance must sit strictly between R2 + 24 m and R3");

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon
                                || canonicalNodeKey == l3Ny0Canon
                                || canonicalNodeKey == l3Ny1Canon
                                || canonicalNodeKey == l2ChildCanon
                                || canonicalNodeKey == l2AboveFbCanon
                                || canonicalNodeKey == fbCanon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == l4Ny0Canon
                                    || canonicalNodeKey == l3Ny0Canon
                                    || canonicalNodeKey == l3Ny1Canon
                                    || canonicalNodeKey == l2ChildCanon;
                        }
                        return tier == ResidencyTier.L1_2M && canonicalNodeKey == fbCanon;
                    }

                    @Override
                    public boolean superNodeCoversFallbackColumn(
                            long canonicalSuperKey, long canonicalCellKey) {
                        return canonicalSuperKey == l3Ny1Canon || canonicalSuperKey == l4Ny0Canon;
                    }

                    @Override
                    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
                        return false;
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return 1L;
                    }

                    @Override
                    public boolean hasAnyDataInPage(int pageX, int pageZ) {
                        return pageX == 0 && pageZ == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InRegion(int regionX, int regionZ) {
                        return regionX == 0 && regionZ == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return sx == 0 && sz == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(
                            int sx, int sz, int minSyInclusive, int maxSyExclusive) {
                        return sx == 0 && sz == 0 && 8 >= minSyInclusive && 8 < maxSyExclusive;
                    }

                    @Override
                    public boolean hasAnyFine1mData() {
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 32;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }
                };

        for (long frame = 1L; frame <= 6L; frame++) {
            ctrl.stepFrame(frame, cam, ColumnEmptyMaskView.EMPTY, ds);
        }

        assertFalse(
                ctrl.cache().isResident(fbTiered),
                "Orphaned fallback L1_2M root at (0, 8, 0) must be retired once L3(ny=1) has"
                        + " rolled-up data");
        assertFalse(
                ctrl.cache().hasFallbackL1Roots(),
                "Zero fallback L1_2M roots may remain after orphan backfill recovery");

        PyramidResidencyCache.NodeEntry l3Ny1Entry = ctrl.cache().entry(l3Ny1);
        assertNotNull(l3Ny1Entry, "Missing sibling L3(ny=1) must be backfilled under L4(ny=0)");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                l3Ny1Entry.state,
                "Backfilled sibling L3(ny=1) must be admitted as ACTIVE at desiredLod == 3");
        assertEquals(
                l4Ny0,
                l3Ny1Entry.parentTieredKey,
                "Backfilled L3(ny=1) must link under DORMANT_HIDDEN L4(ny=0) to preserve nested"
                        + " monotone invariant");

        PyramidResidencyCache.NodeEntry l3Ny0Entry = ctrl.cache().entry(l3Ny0);
        assertNotNull(l3Ny0Entry, "L3(ny=0) must remain resident");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                l3Ny0Entry.state,
                "Once L3(ny=1) replaces the orphan fallback, L3(ny=0) must coarsen its L2 child"
                        + " to ACTIVE L3");
        assertFalse(
                ctrl.cache().isResident(l2Child),
                "L2 child must be retired once L3(ny=0) coarsens");

        long activeL2Count =
                ctrl.cache().allEntries().stream()
                        .filter(e ->
                                e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                                        && e.lodLevel == 2)
                        .count();
        assertEquals(0L, activeL2Count, "Zero ACTIVE L2 nodes may remain at desiredLod == 3");
        assertZeroMixedLodColumns(ctrl.cache());
    }

    @Test
    void cleanSuperRefreshStillSkipsWhenAlreadyCompletedForSameDataRev() {
        // Positive control for [R20-B2]: when hasNodeData == true and estimatedVoxelQuads already
        // matches on Frame 1 (dataRev = 2), Frame 2 with unchanged dataRev = 2 and
        // ramLoadGeneration must skip the super-node refresh sweep and emit 0 redundant COW
        // uploads.
        long l3Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Tiered = PackedNodeKey.withTier(l3Canon, ResidencyTier.SUPER);
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);

        List<UploadTicket> recordedUploads = new ArrayList<>();
        NestedMonotoneResidencyController ctrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(recordedUploads));
        ctrl.cache()
                .registerResident(
                        nativeTicket(l3Tiered, 3, 3, 100, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(l2Tiered, 2, 2, 50, 0L),
                        l3Tiered,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        LodDesiredField.CameraFieldInput camLod2 =
                new LodDesiredField.CameraFieldInput(
                        0.0, 64.0, -250.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 3, 0, 7, false);

        int[] l3LiveVq = {100};
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l3Canon || canonicalNodeKey == l2Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER
                                && (canonicalNodeKey == l3Canon || canonicalNodeKey == l2Canon);
                    }

                    @Override
                    public long dataRevision() {
                        return 2L;
                    }

                    @Override
                    public long ramLoadGeneration() {
                        return 1L;
                    }

                    @Override
                    public boolean hasAnyDataInPage(int pageX, int pageZ) {
                        return pageX == 0 && pageZ == 0;
                    }

                    @Override
                    public boolean hasAnyLod1InRegion(int regionX, int regionZ) {
                        return false;
                    }

                    @Override
                    public boolean hasAnyLod1InColumn(int sx, int sz) {
                        return false;
                    }

                    @Override
                    public boolean hasAnyFine1mData() {
                        return false;
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return 0;
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return canonicalNodeKey == l3Canon ? l3LiveVq[0] : 50;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return null;
                    }
                };

        // Frame 1: dataRev=2, hasNodeData=true, liveVq matches cached 100 -> completes cleanly.
        ctrl.stepFrame(1L, camLod2, ColumnEmptyMaskView.EMPTY, ds);
        assertTrue(
                recordedUploads.isEmpty(),
                "Frame 1 with matching estimatedVoxelQuads must emit 0 COW uploads");

        // Frame 2: unchanged dataRev=2 and ramLoadGeneration=1. Even if liveVq reports a
        // different value without a revision bump, the completed-revision gate must skip the
        // super-refresh scan and emit 0 redundant COW uploads.
        l3LiveVq[0] = 300;
        ctrl.stepFrame(2L, camLod2, ColumnEmptyMaskView.EMPTY, ds);
        long redundantCowUploads =
                recordedUploads.stream().filter(UploadTicket::replacesExistingSlot).count();
        assertEquals(
                0L,
                redundantCowUploads,
                "Frame 2 with unchanged dataRev=2 and ramLoadGeneration must emit 0 redundant COW"
                        + " uploads");
    }
}
