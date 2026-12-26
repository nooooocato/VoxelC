package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Targeted L0 regression tests for Bug 3 (atomic top-down fallback L1 columns &amp; partial {@code
 * fillMissingSubCells}) and Bug 4 (no nuclear L4 root wipe, staged fallback retires, 24 m coarsen
 * hysteresis with zoom off, and atomic Phase-6 fallback handoff).
 */
final class CutSetSolverBug3And4RegressionTest {

    private static DualWatermarkPressureController.ControlDirective openDirective(
            long frame, int maxAdmit) {
        return new DualWatermarkPressureController.ControlDirective(
                frame, false, false, false, maxAdmit, 0, true, false, 0.10, 0.10, 1.0);
    }

    @Test
    void bug3FallbackLod1AdmitsColumnsAtomicallyTopDownAndPartialFillBackfillsReadySiblings() {
        // Part A: Tight budget=3 with two ocean columns (each having sy=3 water + sy=2 seabed = 2
        // sections).
        // Must admit column 1 atomically (BOTH sy=3 and sy=2) and defer column 2 intact (NEVER sy=2
        // alone!).
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        TestPyramidDataSource ds = new TestPyramidDataSource();
        ds.lod1Sections.add(PackedNodeKey.packLod0(4, 2, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(4, 3, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(5, 2, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(5, 3, 0));

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        0.0, 76.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.5f, 4, 16, false, 1.0f,
                        12.0f, 3, 0, 7, false);

        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        1L, 0L, cache, cam, mask, ds, openDirective(1L, 3), 100, 3, List.of());
        Set<Long> uploaded = new HashSet<>();
        for (UploadTicket t : plan.delta().uploads()) {
            uploaded.add(PackedNodeKey.stripTier(t.tieredNodeKey()));
        }
        assertEquals(
                2,
                uploaded.size(),
                "Tight budget=3 must admit exactly 1 complete 2-section column atomically");
        assertTrue(
                uploaded.contains(PackedNodeKey.packLod0(4, 3, 0))
                        && uploaded.contains(PackedNodeKey.packLod0(4, 2, 0)),
                "Column (4,0) must admit BOTH sy=3 water and sy=2 seabed together");
        assertFalse(
                uploaded.contains(PackedNodeKey.packLod0(5, 2, 0)),
                "Column (5,0) must NOT split sy=2 seabed without sy=3 water");
        assertTrue(plan.hasPendingWork());

        // Part B: Even under degenerate budget=1 (< column height), top-down ordering must admit
        // sy=3 water FIRST!
        CutSetMaskSolver.SolvePlan tinyPlan =
                CutSetMaskSolver.solve(
                        2L, 0L, cache, cam, mask, ds, openDirective(2L, 1), 100, 3, List.of());
        assertEquals(1, tinyPlan.delta().uploads().size());
        long firstKey =
                PackedNodeKey.stripTier(tinyPlan.delta().uploads().getFirst().tieredNodeKey());
        assertEquals(
                3,
                PackedNodeKey.originSectionY(firstKey),
                "Degenerate budget=1 must still prioritize sy=3 water surface over sy=2 seabed");

        // Part C: Partial fillMissingSubCells backfills ready vacated L1 columns while 1 sibling is
        // quarantined!
        PyramidResidencyCache fillCache = new PyramidResidencyCache();
        ColumnEmptyMaskTable fillMask = new ColumnEmptyMaskTable();
        TestPyramidDataSource fillDs = new TestPyramidDataSource();
        long l2Canon = PackedNodeKey.fromSection(2, 4, 0, 0);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        fillDs.superNodes.add(l2Canon);
        fillDs.lod1Sections.add(PackedNodeKey.packLod0(4, 3, 0));
        fillDs.lod1Sections.add(PackedNodeKey.packLod0(5, 3, 0));
        fillDs.lod1Sections.add(PackedNodeKey.packLod0(6, 3, 0));
        fillDs.lod1Sections.add(PackedNodeKey.packLod0(6, 2, 0));
        fillDs.lod1Sections.add(PackedNodeKey.packLod0(7, 3, 0));
        fillMask.setSectionState(4, 3, 0, true, false); // keep L2 PARTIAL

        fillCache.registerResident(
                new UploadTicket(l2Tiered, 2, 2, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        fillCache.setHadL0SkippedChild(l2Tiered, true);
        long residentChild =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(7, 3, 0), ResidencyTier.L1_2M);
        fillCache.registerResident(
                new UploadTicket(residentChild, 1, 0, false, false, false, 8, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        long quarantinedSibling =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(5, 3, 0), ResidencyTier.L1_2M);
        fillCache.registerResident(
                new UploadTicket(quarantinedSibling, 1, 0, false, false, false, 8, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        fillCache.retireNode(quarantinedSibling, 10L);

        CutSetMaskSolver.SolvePlan fillPlan =
                CutSetMaskSolver.solve(
                        5L,
                        0L,
                        fillCache,
                        cam,
                        fillMask,
                        fillDs,
                        openDirective(5L, 64),
                        100,
                        3,
                        List.of());
        Set<Long> filled = new HashSet<>();
        for (UploadTicket t : fillPlan.delta().uploads()) {
            filled.add(PackedNodeKey.stripTier(t.tieredNodeKey()));
        }
        assertTrue(
                filled.contains(PackedNodeKey.packLod0(6, 3, 0))
                        && filled.contains(PackedNodeKey.packLod0(6, 2, 0)),
                "Partial fillMissingSubCells must backfill ready column (6,0) even when sibling (5,0) is quarantined");
        assertTrue(
                fillPlan.hasPendingWork(),
                "Quarantined sibling must keep pendingWork=true for next frame retry");
    }

    @Test
    void bug4NoNuclearRootWipeCoarsenHysteresisWithZoomOffStagedFallbackRetiresAndAtomicHandoff() {
        // 1. Transient splitStraddlingNodeRecursively failure (async load / missing child data or 0
        // budget)
        //    must NEVER wipe owning L4 root subtree!
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        TestPyramidDataSource ds = new TestPyramidDataSource();
        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Tiered = PackedNodeKey.withTier(l4Canon, ResidencyTier.SUPER);
        long l3A = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3ATiered = PackedNodeKey.withTier(l3A, ResidencyTier.SUPER);
        long l3B = PackedNodeKey.fromSection(3, 8, 0, 0);
        long l3BTiered = PackedNodeKey.withTier(l3B, ResidencyTier.SUPER);
        long l2Pending = PackedNodeKey.fromSection(2, 0, 0, 0);
        ds.superNodes.addAll(List.of(l4Canon, l3A, l3B));
        ds.pendingSuperNodes.add(
                l2Pending); // async load pending -> splitStraddlingNodeRecursively returns -1
        ds.lod1Sections.add(PackedNodeKey.packLod0(0, 3, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(4, 3, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(8, 3, 0));
        mask.setSectionState(
                4, 3, 0, true, false); // makes l3A a straddler while l2Pending is async-loading

        cache.registerResident(
                new UploadTicket(l4Tiered, 4, 4, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l3ATiered, 3, 3, false, false, false, 16, 0, 1L),
                l4Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l3BTiered, 3, 3, false, false, false, 16, 0, 1L),
                l4Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        64.0, 76.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.5f, 4, 32, false, 1.0f,
                        12.0f, 4, 0, 7, false);
        CutSetMaskSolver.SolvePlan straddlePlan =
                CutSetMaskSolver.solve(
                        5L, 0L, cache, cam, mask, ds, openDirective(5L, 64), 100, 3, List.of());
        Set<Long> retired = new HashSet<>();
        for (long rk : straddlePlan.delta().retireKeys()) {
            retired.add(rk);
        }
        assertFalse(
                retired.contains(l4Tiered),
                "Transient split failure must NEVER nuke the owning L4 root");
        assertFalse(
                retired.contains(l3BTiered),
                "Transient split failure must NEVER nuke sibling L3 nodes");
        assertTrue(
                Arrays.stream(straddlePlan.delta().hideKeys()).anyMatch(k -> k == l3ATiered),
                "Transient split failure must hide ONLY the straddling L3A so it never overlaps live L0_LIVE");
        assertTrue(
                straddlePlan.hasPendingWork(),
                "Transient split failure must set pendingWork=true to retry");

        // 2. Coarsen hysteresis (24 m) must apply when zoomActive == false and !admissionPaused!
        PyramidResidencyCache hystCache = new PyramidResidencyCache();
        TestPyramidDataSource hystDs = new TestPyramidDataSource();
        LodDesiredField.CameraFieldInput hystCam =
                new LodDesiredField.CameraFieldInput(
                        0.0, 76.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.5f, 4, 64, false, 1.0f,
                        12.0f, 3, 0, 7, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(hystCam);
        int l2OriginSx = ((int) Math.ceil((radii.r1Blocks() + 8.0) / 16.0) + 3) & ~3;
        long l2Node = PackedNodeKey.fromSection(2, l2OriginSx, 0, 0);
        long l2Tk = PackedNodeKey.withTier(l2Node, ResidencyTier.SUPER);
        long l1Child = PackedNodeKey.packLod0(l2OriginSx, 3, 0);
        long l1Tk = PackedNodeKey.withTier(l1Child, ResidencyTier.L1_2M);
        hystDs.superNodes.add(l2Node);
        hystDs.lod1Sections.add(l1Child);
        double exactCamX = l2OriginSx * 16.0 - (radii.r1Blocks() + 8.0);
        LodDesiredField.CameraFieldInput nearEdgeCam =
                new LodDesiredField.CameraFieldInput(
                        exactCamX, 76.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.5f, 4, 64, false,
                        1.0f, 12.0f, 3, 0, 7, false);
        hystCache.registerResident(
                new UploadTicket(l2Tk, 2, 2, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        hystCache.registerResident(
                new UploadTicket(l1Tk, 1, 0, false, false, false, 8, 0, 1L),
                l2Tk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        CutSetMaskSolver.SolvePlan hystPlan =
                CutSetMaskSolver.solve(
                        10L,
                        0L,
                        hystCache,
                        nearEdgeCam,
                        new ColumnEmptyMaskTable(),
                        hystDs,
                        openDirective(10L, 64),
                        100,
                        3,
                        List.of());
        assertEquals(
                0,
                hystPlan.coarsenCount(),
                "L2 parent within 24m coarsen hysteresis must NOT coarsen when zoomActive==false & !admissionPaused");

        // 3. Fallback L1 handoff must NOT retire fallback L1 when pacedBudget == 0 (saturated),
        //    and MUST retire + upload owning super-node atomically when budget allows!
        PyramidResidencyCache handoffCache = new PyramidResidencyCache();
        TestPyramidDataSource handoffDs = new TestPyramidDataSource();
        long ownerL3 = PackedNodeKey.fromSection(3, 0, 0, 0);
        long ownerL3Tk = PackedNodeKey.withTier(ownerL3, ResidencyTier.SUPER);
        long fbL1 = PackedNodeKey.packLod0(4, 3, 0);
        long fbL1Tk = PackedNodeKey.withTier(fbL1, ResidencyTier.L1_2M);
        handoffDs.superNodes.add(ownerL3);
        handoffDs.lod1Sections.add(fbL1);
        handoffCache.registerResident(
                new UploadTicket(fbL1Tk, 1, 0, false, false, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput handoffCam =
                new LodDesiredField.CameraFieldInput(
                        0.0, 76.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 720, 2.5f, 4, 32, false, 1.0f,
                        12.0f, 3, 0, 7, false);
        CutSetMaskSolver.SolvePlan zeroBudgetPlan =
                CutSetMaskSolver.solve(
                        1L,
                        0L,
                        handoffCache,
                        handoffCam,
                        new ColumnEmptyMaskTable(),
                        handoffDs,
                        openDirective(1L, 0),
                        100,
                        3,
                        List.of());
        assertEquals(
                0,
                zeroBudgetPlan.delta().retireKeys().length,
                "Fallback L1 root must NEVER be retired before owning super-node commits in Phase 6");

        CutSetMaskSolver.SolvePlan commitPlan =
                CutSetMaskSolver.solve(
                        2L,
                        0L,
                        handoffCache,
                        handoffCam,
                        new ColumnEmptyMaskTable(),
                        handoffDs,
                        openDirective(2L, 8),
                        100,
                        3,
                        List.of());
        boolean uploadedOwner =
                commitPlan.delta().uploads().stream().anyMatch(u -> u.tieredNodeKey() == ownerL3Tk);
        boolean retiredFallback =
                Arrays.stream(commitPlan.delta().retireKeys()).anyMatch(k -> k == fbL1Tk);
        assertTrue(
                uploadedOwner && retiredFallback,
                "Phase 6 handoff must upload owning super-node and retire fallback L1 atomically on the same frame");

        // 4. fillMissingSubCells must NEVER leak fallbackOverlap retires when a child fails
        // quarantine/budget!
        PyramidResidencyCache leakCache = new PyramidResidencyCache();
        ColumnEmptyMaskTable leakMask = new ColumnEmptyMaskTable();
        TestPyramidDataSource leakDs = new TestPyramidDataSource();
        long l3Parent = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3ParentTk = PackedNodeKey.withTier(l3Parent, ResidencyTier.SUPER);
        long l2ChildA = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2ChildATk = PackedNodeKey.withTier(l2ChildA, ResidencyTier.SUPER);
        long l2ChildB = PackedNodeKey.fromSection(2, 4, 0, 0);
        long l2ChildBTk = PackedNodeKey.withTier(l2ChildB, ResidencyTier.SUPER);
        long fbInsideA = PackedNodeKey.packLod0(0, 3, 0);
        long fbInsideATk = PackedNodeKey.withTier(fbInsideA, ResidencyTier.L1_2M);
        leakDs.superNodes.addAll(List.of(l3Parent, l2ChildA, l2ChildB));
        leakDs.lod1Sections.add(fbInsideA);
        leakDs.lod1Sections.add(PackedNodeKey.packLod0(4, 3, 0));
        leakDs.lod1Sections.add(PackedNodeKey.packLod0(7, 3, 0));
        leakMask.setSectionState(7, 3, 0, true, false); // keep l3Parent PARTIAL

        leakCache.registerResident(
                new UploadTicket(l3ParentTk, 3, 3, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        leakCache.setHadL0SkippedChild(l3ParentTk, true);
        leakCache.registerResident(
                new UploadTicket(l2ChildBTk, 2, 2, false, false, false, 16, 0, 1L),
                l3ParentTk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        leakCache.registerResident(
                new UploadTicket(l2ChildATk, 2, 2, false, false, false, 16, 0, 1L),
                l3ParentTk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        leakCache.retireNode(l2ChildATk, 10L); // quarantine l2ChildA
        leakCache.registerResident(
                new UploadTicket(fbInsideATk, 1, 0, false, false, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        CutSetMaskSolver.SolvePlan leakPlan =
                CutSetMaskSolver.solve(
                        5L,
                        0L,
                        leakCache,
                        handoffCam,
                        leakMask,
                        leakDs,
                        openDirective(5L, 64),
                        100,
                        3,
                        List.of());
        boolean leakedFallbackRetire =
                Arrays.stream(leakPlan.delta().retireKeys()).anyMatch(k -> k == fbInsideATk);
        assertFalse(
                leakedFallbackRetire,
                "Aborted fillMissingSubCells column must NEVER leak fallbackOverlap into retireSet");
    }

    private static final class TestPyramidDataSource implements PyramidDataSource {
        final Set<Long> superNodes = new HashSet<>();
        final Set<Long> pendingSuperNodes = new HashSet<>();
        final Set<Long> lod1Sections = new HashSet<>();

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            long k = PackedNodeKey.stripTier(canonicalNodeKey);
            return tier == ResidencyTier.SUPER ? superNodes.contains(k) : lod1Sections.contains(k);
        }

        @Override
        public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
            return tier == ResidencyTier.SUPER
                    && pendingSuperNodes.contains(PackedNodeKey.stripTier(canonicalNodeKey));
        }

        @Override
        public boolean hasAnyLod1InColumn(int cx, int cz) {
            for (long k : lod1Sections) {
                if (PackedNodeKey.originSectionX(k) == cx
                        && PackedNodeKey.originSectionZ(k) == cz) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            long k = PackedNodeKey.stripTier(canonicalNodeKey);
            if (PackedNodeKey.nodeShift(k) == 0) {
                return lod1Sections.contains(k);
            }
            return superNodes.contains(k) || pendingSuperNodes.contains(k);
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
            return 16;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 0;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return null;
        }
    }
}
