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
 * RF-21 red-locked contract tests covering two residency-control invariants:
 *
 * <ul>
 *   <li>{@code [R20-REV-B1]} Async super-node refresh must not busy-spin full {@code
 *       cache.allEntries()} scans on every frame while I/O is still in flight ({@code
 *       readableDataVersion} unchanged), and an in-epoch {@link
 *       CutSetSolverPacingState#invalidate()} during in-flight I/O must not drop the pending COW
 *       refresh once {@code ramLoadGeneration} subsequently advances.
 *   <li>{@code [R21-B1]} An out-of-{@code R1 + 24 m} standalone fallback {@code L1_2M} root whose
 *       owning {@code L2} slice is clean and confirmed empty (quantized away during rollup) in a
 *       horizontal column that already has a super-pyramid must retire cleanly so sibling {@code
 *       L2}/{@code L3} slices can coarsen, whereas dirty-page or pure-{@code L1}-only columns must
 *       preserve the fallback root.
 * </ul>
 */
final class EmptyRollupFallbackAndAsyncRefreshSpinContractTest {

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
    void asyncSuperRefreshDoesNotBusySpinWhileLoadInFlightAndSurvivesInEpochInvalidate() {
        // [R20-REV-B1]: An ACTIVE L3(0,0,0) super-node at desiredLod == 3 is neither dormant
        // (Phase 3 coarsen skips it) nor refining (Phase 6 skips it), so ONLY Phase 4's
        // refreshUpdatedSuperNodesInPlace probes dataSource.hasNodeData(l3Canon, SUPER).
        long l3Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Tiered = PackedNodeKey.withTier(l3Canon, ResidencyTier.SUPER);

        List<UploadTicket> recordedUploads = new ArrayList<>();
        NestedMonotoneResidencyController ctrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(recordedUploads));
        ctrl.cache()
                .registerResident(
                        nativeTicket(l3Tiered, 3, 3, 100, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        LodDesiredField.CameraFieldInput camLod3 =
                new LodDesiredField.CameraFieldInput(
                        0.0, 64.0, -500.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 3, 0, 7, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(camLod3);
        LodDesiredField.DesiredNodeResult l3Eval =
                LodDesiredField.evaluateNode(camLod3, l3Canon, 0, 0);
        assertEquals(3, l3Eval.desiredLod(), "Precondition: ACTIVE L3 must sit at desiredLod == 3");
        assertTrue(
                l3Eval.nearestDistMeters()
                                > radii.r2Blocks()
                                        + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                        && l3Eval.nearestDistMeters() < radii.r3Blocks(),
                "Precondition: L3 must sit cleanly between R2 + 24 m and R3");

        long[] dataRev = {1L};
        long[] ramLoadGen = {0L};
        boolean[] l3HasData = {true};
        boolean[] l3LoadPending = {false};
        int[] l3LiveVq = {100};
        int[] l3HasNodeDataCalls = {0};

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l3Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER && canonicalNodeKey == l3Canon) {
                            l3HasNodeDataCalls[0]++;
                            return l3HasData[0];
                        }
                        return false;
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
                        return canonicalNodeKey == l3Canon ? l3LiveVq[0] : 0;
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

        // Baseline frame: establish dataRev == 1 as observed.
        ctrl.stepFrame(1L, camLod3, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                100,
                ctrl.cache().entry(l3Tiered).estimatedVoxelQuads,
                "Baseline frame must preserve L3 cached estimatedVoxelQuads");

        // Frame 2: dataRev bumps 1 -> 2 while L3's page is evicted and loading asynchronously.
        dataRev[0] = 2L;
        l3HasData[0] = false;
        l3LoadPending[0] = true;
        l3LiveVq[0] = 250;
        ctrl.stepFrame(2L, camLod3, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                100,
                ctrl.cache().entry(l3Tiered).estimatedVoxelQuads,
                "Uncached L3 must not be COW-refreshed while async load is still pending");

        // Frames 3 & 4: I/O still in flight (dataRev == 2, ramLoadGen == 0, readableVer unchanged).
        // Super-refresh must short-circuit instead of busy-spinning full cache.allEntries() scans.
        l3HasNodeDataCalls[0] = 0;
        ctrl.stepFrame(3L, camLod3, ColumnEmptyMaskView.EMPTY, ds);
        ctrl.stepFrame(4L, camLod3, ColumnEmptyMaskView.EMPTY, ds);
        assertEquals(
                0,
                l3HasNodeDataCalls[0],
                "While super-refresh load is still in flight with unchanged readableDataVersion,"
                        + " Frames 3..4 must not busy-spin hasNodeData(L3, SUPER)");

        // Simulate an unrelated in-epoch rollback calling pacingState.invalidate() mid-I/O.
        ctrl.pacingState().invalidate();

        // Frame 5: Async load completes (ramLoadGen 0 -> 1, dataRev stays 2, liveVq == 250).
        ramLoadGen[0] = 1L;
        l3HasData[0] = true;
        l3LoadPending[0] = false;
        ctrl.stepFrame(5L, camLod3, ColumnEmptyMaskView.EMPTY, ds);

        boolean emittedL3CowRefresh =
                recordedUploads.stream()
                        .anyMatch(t ->
                                t.tieredNodeKey() == l3Tiered
                                        && t.replacesExistingSlot()
                                        && t.estimatedVoxelQuads() == 250);
        assertTrue(
                emittedL3CowRefresh,
                "In-epoch pacingState.invalidate() during in-flight I/O must not drop the pending"
                        + " L3 COW refresh once ramLoadGeneration advances");
        PyramidResidencyCache.NodeEntry l3After = ctrl.cache().entry(l3Tiered);
        assertNotNull(l3After, "L3 must remain resident after COW refresh");
        assertEquals(
                250,
                l3After.estimatedVoxelQuads,
                "L3 cache entry must reflect refreshed 250-quad geometry after COW upload");
    }

    @Test
    void outOfR1FallbackInConfirmedEmptyRolledUpL2SliceRetiresAndUnblocksColumnCoarsen() {
        // [R21-B1]: Exact pack_0006.vclod5 freecam_stop_2 Catch-22 at desiredLod == 3:
        // - L4(nx=0, ny=0, nz=0) [sy=0..15] is DORMANT_HIDDEN.
        // - L3(nx=0, ny=0, nz=0) [sy=0..7] is DORMANT_HIDDEN with ACTIVE L2(0,0,0) child
        //   [sx=0..3, sy=0..3, sz=0..3].
        // - L3(nx=0, ny=1, nz=0) [sy=8..15] and L2(nx=0, ny=2, nz=1) [sx=0..3, sy=8..11, sz=4..7]
        //   are absent from cache and confirmed empty on a clean persisted page (6-quad L1
        //   quantized to 0 in rolled-up super-nodes), while L2(nx=0, ny=0, nz=1)
        //   [sx=0..3, sy=0..3, sz=4..7] has 1256-quad terrain.
        // - Standalone fallback L1_2M roots sit at (3, 8, 7) (inside empty L2(0,2,1) & L3(0,1,0),
        //   with NO ACTIVE super-node in column (3, 7)) and (3, 0, 7) (covered by L3(0,0,0)).
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long l3Ny0Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Ny0 = PackedNodeKey.withTier(l3Ny0Canon, ResidencyTier.SUPER);
        long l2Ny0Nz0Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Ny0Nz0 = PackedNodeKey.withTier(l2Ny0Nz0Canon, ResidencyTier.SUPER);
        long l2Ny0Nz1Canon = PackedNodeKey.fromSection(2, 0, 0, 4);
        long fb8Canon = PackedNodeKey.packLod0(3, 8, 7);
        long fb8Tiered = PackedNodeKey.withTier(fb8Canon, ResidencyTier.L1_2M);
        long fb0Canon = PackedNodeKey.packLod0(3, 0, 7);
        long fb0Tiered = PackedNodeKey.withTier(fb0Canon, ResidencyTier.L1_2M);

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
                        nativeTicket(l2Ny0Nz0, 2, 2, 16, 0L),
                        l3Ny0,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(fb8Tiered, 1, 0, 6, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        ctrl.cache()
                .registerResident(
                        nativeTicket(fb0Tiered, 1, 0, 12, 0L),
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
        assertEquals(3, l4Eval.desiredLod(), "Precondition: L4 must NOT coarsen at desiredLod 3");
        assertTrue(
                l3Eval.nearestDistMeters()
                                > radii.r2Blocks()
                                        + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                        && l3Eval.nearestDistMeters() < radii.r3Blocks(),
                "Precondition: L3 must sit strictly between R2 + 24 m and R3");
        double fb8HorizDist = Math.sqrt(CutSetMaskSolver.nearestHorizDistSq(fb8Canon, cam));
        assertTrue(
                fb8HorizDist
                        > radii.r1Blocks() + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS,
                "Precondition: fallback (3, 8, 7) must sit past R1 + 24 m");

        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon
                                || canonicalNodeKey == l3Ny0Canon
                                || canonicalNodeKey == l2Ny0Nz0Canon
                                || canonicalNodeKey == l2Ny0Nz1Canon
                                || canonicalNodeKey == fb8Canon
                                || canonicalNodeKey == fb0Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == l4Ny0Canon
                                    || canonicalNodeKey == l3Ny0Canon
                                    || canonicalNodeKey == l2Ny0Nz0Canon
                                    || canonicalNodeKey == l2Ny0Nz1Canon;
                        }
                        return tier == ResidencyTier.L1_2M
                                && (canonicalNodeKey == fb8Canon || canonicalNodeKey == fb0Canon);
                    }

                    @Override
                    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
                        return false;
                    }

                    @Override
                    public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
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
                        return sx == 3 && sz == 7;
                    }

                    @Override
                    public boolean hasAnyLod1InColumnYRange(
                            int sx, int sz, int minSyInclusive, int maxSyExclusive) {
                        return sx == 3
                                && sz == 7
                                && ((8 >= minSyInclusive && 8 < maxSyExclusive)
                                        || (0 >= minSyInclusive && 0 < maxSyExclusive));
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
                        if (canonicalNodeKey == l2Ny0Nz1Canon) {
                            return 1256;
                        }
                        if (canonicalNodeKey == fb8Canon) {
                            return 6;
                        }
                        if (canonicalNodeKey == fb0Canon) {
                            return 12;
                        }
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

        for (long frame = 1L; frame <= 5L; frame++) {
            ctrl.stepFrame(frame, cam, ColumnEmptyMaskView.EMPTY, ds);
            assertZeroMixedLodColumns(ctrl.cache());
        }

        assertFalse(
                ctrl.cache().isResident(fb8Tiered),
                "Out-of-R1 fallback L1_2M(3, 8, 7) in clean confirmed-empty rolled-up L2(0, 2, 1)"
                        + " must retire when horizontal column has a super-pyramid");
        assertFalse(
                ctrl.cache().hasFallbackL1Roots(),
                "Zero fallback L1_2M roots may remain after empty-rollup eviction and L3 coarsen");

        PyramidResidencyCache.NodeEntry l3Entry = ctrl.cache().entry(l3Ny0);
        assertNotNull(l3Entry, "L3(0, 0, 0) must remain resident");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                l3Entry.state,
                "Retiring quantized-away fallback L1_2M(3, 8, 7) must unblock L3(0, 0, 0) to"
                        + " coarsen to ACTIVE L3");
        assertFalse(
                ctrl.cache().isResident(l2Ny0Nz0),
                "L2(0, 0, 0) child must retire once L3(0, 0, 0) coarsens");

        long activeL2Count =
                ctrl.cache().allEntries().stream()
                        .filter(e ->
                                e.state == PyramidResidencyCache.NodeResidencyState.ACTIVE
                                        && e.lodLevel == 2)
                        .count();
        assertEquals(0L, activeL2Count, "Zero ACTIVE L2 nodes may remain at desiredLod == 3");
    }

    @Test
    void outOfR1FallbackOnDirtyOrL1OnlyColumnIsPreserved() {
        // Positive control for [R21-B1]: out-of-R1 fallback L1_2M(3, 8, 7) MUST NOT be retired if
        // (A) its owning L2(0, 2, 1) page is still dirty, OR
        // (B) the horizontal column is pure L1-only with zero super-nodes in cache and zero
        // non-empty super terrain in any vertical L2 slice.
        long l4Ny0Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Ny0 = PackedNodeKey.withTier(l4Ny0Canon, ResidencyTier.SUPER);
        long l3Ny0Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3Ny0 = PackedNodeKey.withTier(l3Ny0Canon, ResidencyTier.SUPER);
        long l2Ny0Nz0Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Ny0Nz0 = PackedNodeKey.withTier(l2Ny0Nz0Canon, ResidencyTier.SUPER);
        long l2Ny0Nz1Canon = PackedNodeKey.fromSection(2, 0, 0, 4);
        long l2EmptyCanon = PackedNodeKey.fromSection(2, 0, 8, 4);
        long fb8Canon = PackedNodeKey.packLod0(3, 8, 7);
        long fb8Tiered = PackedNodeKey.withTier(fb8Canon, ResidencyTier.L1_2M);

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.0, 96.0, -500.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 128, false,
                        1.0f, 12.0f, 4, 0, 15, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        double fb8HorizDist = Math.sqrt(CutSetMaskSolver.nearestHorizDistSq(fb8Canon, cam));
        assertTrue(
                fb8HorizDist
                        > radii.r1Blocks() + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS,
                "Precondition: fallback (3, 8, 7) must sit past R1 + 24 m");

        // Subcase A: Dirty super-node page (isSuperNodePageDirty(L2(0, 2, 1)) == true).
        NestedMonotoneResidencyController dirtyCtrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(new ArrayList<>()));
        dirtyCtrl
                .cache()
                .registerResident(
                        nativeTicket(l4Ny0, 4, 4, 64, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        dirtyCtrl
                .cache()
                .registerResident(
                        nativeTicket(l3Ny0, 3, 3, 32, 0L),
                        l4Ny0,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        dirtyCtrl
                .cache()
                .registerResident(
                        nativeTicket(l2Ny0Nz0, 2, 2, 16, 0L),
                        l3Ny0,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        dirtyCtrl
                .cache()
                .registerResident(
                        nativeTicket(fb8Tiered, 1, 0, 6, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        PyramidDataSource dirtyDs =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == l4Ny0Canon
                                || canonicalNodeKey == l3Ny0Canon
                                || canonicalNodeKey == l2Ny0Nz0Canon
                                || canonicalNodeKey == l2Ny0Nz1Canon
                                || canonicalNodeKey == fb8Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == l4Ny0Canon
                                    || canonicalNodeKey == l3Ny0Canon
                                    || canonicalNodeKey == l2Ny0Nz0Canon
                                    || canonicalNodeKey == l2Ny0Nz1Canon;
                        }
                        return tier == ResidencyTier.L1_2M && canonicalNodeKey == fb8Canon;
                    }

                    @Override
                    public boolean isSuperNodePageDirty(long canonicalSuperKey) {
                        return canonicalSuperKey == l2EmptyCanon;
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
                        return sx == 3 && sz == 7;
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
                        return canonicalNodeKey == fb8Canon ? 6 : 32;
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

        for (long frame = 1L; frame <= 5L; frame++) {
            dirtyCtrl.stepFrame(frame, cam, ColumnEmptyMaskView.EMPTY, dirtyDs);
        }
        assertTrue(
                dirtyCtrl.cache().isResident(fb8Tiered),
                "Subcase A: fallback L1_2M(3, 8, 7) must NOT be retired while owning L2(0, 2, 1)"
                        + " page is dirty");

        // Subcase B: Clean L1-only column with zero super-nodes in cache and zero non-empty L2
        // slices in that horizontal column.
        NestedMonotoneResidencyController l1OnlyCtrl =
                new NestedMonotoneResidencyController(recordingAcceptAllPort(new ArrayList<>()));
        l1OnlyCtrl
                .cache()
                .registerResident(
                        nativeTicket(fb8Tiered, 1, 0, 6, 0L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        PyramidDataSource l1OnlyDs =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return canonicalNodeKey == fb8Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.L1_2M && canonicalNodeKey == fb8Canon;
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
                        return sx == 3 && sz == 7;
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
                        return 6;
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

        for (long frame = 1L; frame <= 5L; frame++) {
            l1OnlyCtrl.stepFrame(frame, cam, ColumnEmptyMaskView.EMPTY, l1OnlyDs);
        }
        assertTrue(
                l1OnlyCtrl.cache().isResident(fb8Tiered),
                "Subcase B: fallback L1_2M(3, 8, 7) on a clean L1-only column with no super-pyramid"
                        + " must NOT be retired");
    }
}
