package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * L0 regression tests for Geometry-LOD inversion (pink {@code LOD 4} band flashing between {@code
 * L1} and {@code L2} during flight) and {@code L0 | L1} straddling seam holes:
 *
 * <ol>
 *   <li>When {@code L0} finishes vacating a close-range {@code DORMANT_HIDDEN} {@code L4} root
 *       while one child is quarantined, {@link CutSetMaskSolver} must NEVER panic-coarsen the
 *       {@code 256 m} {@code L4} root back to {@code ACTIVE} or retire surviving fine children, and
 *       must backfill ready vacated siblings immediately.
 *   <li>{@link CutSetTreeQueries#collectRefineCandidates} scans compact {@code
 *       activeSuperEntries()} first so a close-range {@code ACTIVE L4} appended behind {@code
 *       9,000} {@code L1_2M} nodes is discovered on tick 1 instead of waiting a dozen rolling
 *       fine1m cursor sweeps.
 *   <li>Straddling {@code PARTIAL} split with an existing fallback {@code L1_2M} root and missing
 *       intermediate {@code L2} synthesizes a {@code DERIVED} intermediate {@code L2} and reparents
 *       the fallback {@code L1_2M} cleanly instead of aborting and hiding the parent into a sky
 *       hole.
 * </ol>
 */
final class CutSetSolverLod4InversionAndSeamRegressionTest {

    private static DualWatermarkPressureController.ControlDirective openDirective(
            long frame, int maxAdmit) {
        return new DualWatermarkPressureController.ControlDirective(
                frame, false, false, false, maxAdmit, 0, true, false, 0.10, 0.10, 1.0);
    }

    @Test
    void vacatingL0NeverPanicCoarsensCloseRangeL4WhenOneChildIsQuarantined() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask =
                new ColumnEmptyMaskTable(); // L0 just finished vacating the entire L4!
        SimpleDataSource ds = new SimpleDataSource();

        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Tiered = PackedNodeKey.withTier(l4Canon, ResidencyTier.SUPER);
        long l3Resident = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3ResidentTk = PackedNodeKey.withTier(l3Resident, ResidencyTier.SUPER);
        long l3ReadyBackfill = PackedNodeKey.fromSection(3, 8, 0, 0);
        long l3ReadyBackfillTk = PackedNodeKey.withTier(l3ReadyBackfill, ResidencyTier.SUPER);
        long l3Quarantined = PackedNodeKey.fromSection(3, 0, 0, 8);
        long l3QuarantinedTk = PackedNodeKey.withTier(l3Quarantined, ResidencyTier.SUPER);

        ds.superNodes.addAll(List.of(l4Canon, l3Resident, l3ReadyBackfill, l3Quarantined));

        cache.registerResident(
                new UploadTicket(l4Tiered, 4, 4, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.setHadL0SkippedChild(l4Tiered, true);
        cache.registerResident(
                new UploadTicket(l3ResidentTk, 3, 3, false, false, false, 16, 0, 1L),
                l4Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l3QuarantinedTk, 3, 3, false, false, false, 16, 0, 1L),
                l4Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.retireNode(l3QuarantinedTk, 10L); // sits in N+3 quarantine at frame 5

        // Camera stands right beside the L4 block (dist ~ 16 m << r1 -> desiredLod == 1, NEVER 4!).
        LodDesiredField.CameraFieldInput nearCam =
                LodDesiredField.CameraFieldInput.standard(
                        -16.0, 80.0, 64.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 12, 128, false, 1.0f,
                        4);

        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        5L,
                        0L,
                        cache,
                        nearCam,
                        mask,
                        ds,
                        openDirective(5L, 128),
                        256,
                        3,
                        List.of());

        boolean unhidL4 = Arrays.stream(plan.delta().unhideKeys()).anyMatch(k -> k == l4Tiered);
        boolean retiredSurvivingL3 =
                Arrays.stream(plan.delta().retireKeys()).anyMatch(k -> k == l3ResidentTk);
        boolean backfilledReadyL3 =
                plan.delta().uploads().stream()
                        .anyMatch(u -> u.tieredNodeKey() == l3ReadyBackfillTk);

        assertFalse(
                unhidL4,
                "Close-range L4 (desiredLod=1) must NEVER panic-coarsen back to ACTIVE pink L4");
        assertFalse(
                retiredSurvivingL3,
                "Surviving L3 child must NOT be retired when sibling is quarantined");
        assertTrue(
                backfilledReadyL3,
                "Ready vacated L3 sibling must backfill immediately on the same frame");
        assertTrue(
                plan.hasPendingWork(),
                "Quarantined L3 sibling must keep pendingWork=true for retry");
    }

    @Test
    void activeSuperRefineDiscoversCloseL4OnTickOneBehindNineThousandL1Nodes() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setSoftNonUrgentBudgetNanos(0L);
        SimpleDataSource ds = new SimpleDataSource();

        // Populate 9,000 resident ACTIVE L1_2M sections (matching a 9.4k-section live arena).
        int count = 0;
        for (int cx = 60; cx < 160 && count < 9_000; cx++) {
            for (int cz = 0; cz < 90 && count < 9_000; cz++) {
                long canon = PackedNodeKey.packLod0(cx, 4, cz);
                long tk = PackedNodeKey.withTier(canon, ResidencyTier.L1_2M);
                cache.registerResident(
                        new UploadTicket(tk, 1, 0, false, false, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                count++;
            }
        }
        // Append 1 close-range ACTIVE L4 root at the VERY TAIL of denseEntries (index 9,000)!
        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Tiered = PackedNodeKey.withTier(l4Canon, ResidencyTier.SUPER);
        ds.superNodes.add(l4Canon);
        cache.registerResident(
                new UploadTicket(l4Tiered, 4, 4, false, false, false, 16, 0, 2L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        assertEquals(1, cache.activeSuperEntries().size());

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        -64.0, 80.0, 64.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 12, 256, false, 1.0f,
                        4);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        PrimitiveLongHashSet empty = new PrimitiveLongHashSet(4);

        List<CutSetMaskSolver.RefineCandidate> tick1 =
                CutSetTreeQueries.collectRefineCandidates(
                        cache, cam, radii, ds, 1L, pacing, empty, empty);
        assertTrue(
                tick1.stream().anyMatch(c -> c.node().tieredKey == l4Tiered && !c.fine1mUpgrade()),
                "Close-range ACTIVE L4 appended behind 9,000 L1_2M nodes must be discovered on tick 1");
    }

    @Test
    void partialStraddlerWithFallbackL1SynthesizesDerivedL2InsteadOfHidingParentHole() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        SimpleDataSource ds = new SimpleDataSource();

        // L3 root covering [0..7] x [0..7] x [0..7] with RAM-cached PageNodeEntry, missing native
        // L2 at (0,4,0),
        // an existing fallback L1_2M at (1,4,0), and L0 at (0,4,0) making L3 PARTIAL during handoff
        // bootstrap.
        long l3Canon = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l2Canon = PackedNodeKey.fromSection(2, 0, 4, 0);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long fbL1 = PackedNodeKey.packLod0(1, 4, 0);
        long fbL1Tk = PackedNodeKey.withTier(fbL1, ResidencyTier.L1_2M);

        int[] l3Quads = {
            QuadData.packWord0Raw(0, 8, 0, 8, 8, QuadDirection.UP.dir(), 0xF0, false),
            QuadData.packWord1Raw(5, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry l3Entry =
                new VclodV5Codec.PageNodeEntry(
                        l3Canon,
                        (byte) 3,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 127,
                        l3Quads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false);
        ds.superNodes.add(l3Canon);
        ds.cachedEntries.put(l3Canon, l3Entry);
        ds.lod1Sections.add(fbL1);
        ds.lod1Sections.add(PackedNodeKey.packLod0(0, 4, 0));
        ds.lod1Sections.add(PackedNodeKey.packLod0(2, 4, 0));

        // Existing fallback L1_2M root before L3 super-node finishes handoff, with live L0 at
        // (0,4,0).
        cache.registerResident(
                new UploadTicket(fbL1Tk, 1, 0, false, false, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        mask.setSectionState(0, 4, 0, true, false);

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        8.0, 80.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 4, 64, false, 1.0f, 3);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L, 0L, cache, cam, mask, ds, openDirective(2L, 128), 256, 3, List.of());

        boolean synthesizedDerivedL2 =
                plan.delta().uploads().stream()
                        .anyMatch(u -> u.tieredNodeKey() == l2Tiered && u.derivedChild());
        boolean reparentedFallbackL1 =
                plan.plannedReparents().stream()
                        .anyMatch(r ->
                                r.childTieredKey() == fbL1Tk && r.newParentTieredKey() == l2Tiered);

        assertTrue(
                synthesizedDerivedL2,
                "PARTIAL handoff with fallback L1 and missing native L2 must synthesize DERIVED intermediate L2");
        assertTrue(
                reparentedFallbackL1,
                "Existing fallback L1_2M inside DERIVED intermediate L2 must reparent cleanly with 0 gap");
    }

    @Test
    void partialSpawnL4RootDerivesMultiLevelChildrenFromL4AloneOnFrameOne() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        SimpleDataSource ds = new SimpleDataSource();

        // Only L4 root is RAM-ready (0 L3/L2/L1 pages in RAM yet), while spawn L0 chunk (0,4,0) is
        // already loaded.
        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        int[] l4Quads = {
            QuadData.packWord0Raw(0, 4, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, false),
            QuadData.packWord1Raw(5, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry l4Entry =
                new VclodV5Codec.PageNodeEntry(
                        l4Canon,
                        (byte) 4,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 0,
                        (short) 255,
                        l4Quads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        new byte[0],
                        false);
        ds.superNodes.add(l4Canon);
        ds.cachedEntries.put(l4Canon, l4Entry);
        mask.setSectionState(0, 4, 0, true, false);

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        8.0, 80.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 4, 64, false, 1.0f, 4);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        1L, 0L, cache, cam, mask, ds, openDirective(1L, 128), 256, 3, List.of());

        long derivedCount =
                plan.delta().uploads().stream().filter(UploadTicket::derivedChild).count();
        assertTrue(
                derivedCount > 0,
                "PARTIAL spawn L4 root must walk up to RAM-ready L4 ancestor and synthesize DERIVED children on frame 1");
    }

    @Test
    void farChildRingEdgeHasDeadbandHysteresisPreventingCoarsenRefineOscillation() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        SimpleDataSource ds = new SimpleDataSource();
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 0);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long l1Canon = PackedNodeKey.packLod0(0, 0, 0);
        long l1Tiered = PackedNodeKey.withTier(l1Canon, ResidencyTier.L1_2M);
        ds.superNodes.add(l2Canon);
        ds.lod1Sections.add(l1Canon);

        cache.registerResident(
                new UploadTicket(l2Tiered, 2, 2, false, false, false, 16, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Tiered, 1, 0, false, false, false, 16, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.BaselineRingRadii radii =
                new LodDesiredField.BaselineRingRadii(64.0, 96.0, 120.0, 240.0, 480.0, 1024.0);
        double ringR = CutSetMaskSolver.ringRadiusForLod(1, radii);
        // Place camera at dist = 135 m (< ringR + 24 m = 144 m): farthest child is ~183.7 m, which
        // exceeds the
        // pre-fix ringR*1.25+24 = 174 m cutoff yet lies cleanly inside the new +24 m deadband (<=
        // 198 m).
        double dist = 135.0;
        LodDesiredField.CameraFieldInput deadbandCam =
                LodDesiredField.CameraFieldInput.standard(
                        -dist, 80.0, 32.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 4, 256, false, 1.0f,
                        4);
        double farthest = CutSetTreeQueries.farthestChildHorizDist(l2Canon, 0, deadbandCam);
        assertTrue(
                farthest > ringR * 1.25 + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                        && farthest
                                <= ringR * 1.25
                                        + CutSetMaskSolver.COARSEN_DISTANCE_HYSTERESIS_METERS
                                        + 24.0,
                "Test setup must land inside the 24 m deadband (174, 198], farthest=" + farthest);

        List<CutSetMaskSolver.CoarsenCandidate> coarsens =
                CutSetTreeQueries.collectCoarsenCandidates(
                        cache,
                        deadbandCam,
                        radii,
                        new ColumnEmptyMaskTable(),
                        ds,
                        openDirective(5L, 128),
                        null,
                        new PrimitiveLongList(),
                        new LodDesiredField.MutableDesiredNodeResult(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4));
        assertTrue(
                coarsens.stream().noneMatch(c -> c.parent().tieredKey == l2Tiered),
                "Node inside 24 m farChildOutOfRing deadband must NOT oscillate into coarsen");

        // Once camera retreats past ringR*1.25 + 24 + 24 = 198 m, coarsen MUST engage normally.
        LodDesiredField.CameraFieldInput beyondCam =
                LodDesiredField.CameraFieldInput.standard(
                        -156.0, 80.0, 32.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 4, 256, false, 1.0f,
                        4);
        List<CutSetMaskSolver.CoarsenCandidate> beyondCoarsens =
                CutSetTreeQueries.collectCoarsenCandidates(
                        cache,
                        beyondCam,
                        radii,
                        new ColumnEmptyMaskTable(),
                        ds,
                        openDirective(6L, 128),
                        null,
                        new PrimitiveLongList(),
                        new LodDesiredField.MutableDesiredNodeResult(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4));
        assertTrue(
                beyondCoarsens.stream().anyMatch(c -> c.parent().tieredKey == l2Tiered),
                "Node beyond 24 m deadband must still coarsen cleanly");
    }

    @Test
    void missingLruOnStraddlingSplitHidesOnlyStraddlerWithoutNukingOwningL4Root() {
        dev.voxelc.lod.harness.InMemoryHorizonArenaOracle arena =
                new dev.voxelc.lod.harness.InMemoryHorizonArenaOracle();
        NestedMonotoneResidencyController controller = new NestedMonotoneResidencyController(arena);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        SimpleDataSource ds = new SimpleDataSource();

        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Tk = PackedNodeKey.withTier(l4Canon, ResidencyTier.SUPER);
        long l3Healthy = PackedNodeKey.fromSection(3, 8, 0, 0);
        long l3HealthyTk = PackedNodeKey.withTier(l3Healthy, ResidencyTier.SUPER);
        long l3Straddle = PackedNodeKey.fromSection(3, 0, 0, 0);
        long l3StraddleTk = PackedNodeKey.withTier(l3Straddle, ResidencyTier.SUPER);
        long l2Child = PackedNodeKey.fromSection(2, 4, 0, 0);
        long l2ChildTk = PackedNodeKey.withTier(l2Child, ResidencyTier.SUPER);
        ds.superNodes.addAll(
                List.of(
                        l4Canon,
                        l3Healthy,
                        l3Straddle,
                        l2Child,
                        PackedNodeKey.fromSection(2, 0, 0, 0)));
        for (int x = 0; x < 4; x++) {
            for (int z = 0; z < 4; z++) {
                ds.lod1Sections.add(PackedNodeKey.packLod0(x, 0, z));
            }
        }

        arena.applyDelta(
                new CutSetDelta(
                        1L,
                        controller.worldEpoch(),
                        List.of(
                                new UploadTicket(l4Tk, 4, 4, false, false, false, 16, 0, 1L),
                                new UploadTicket(l3HealthyTk, 3, 3, false, false, false, 16, 0, 1L),
                                new UploadTicket(
                                        l3StraddleTk, 3, 3, false, false, false, 16, 0, 1L)),
                        new long[] {l4Tk},
                        null,
                        null));
        controller
                .cache()
                .registerResident(
                        new UploadTicket(l4Tk, 4, 4, false, false, false, 16, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        controller
                .cache()
                .registerResident(
                        new UploadTicket(l3HealthyTk, 3, 3, false, false, false, 16, 0, 1L),
                        l4Tk,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        controller
                .cache()
                .registerResident(
                        new UploadTicket(l3StraddleTk, 3, 3, false, false, false, 16, 0, 1L),
                        l4Tk,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        long l0Tk = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 0), ResidencyTier.L0_LIVE);
        arena.applyDelta(
                new CutSetDelta(
                        2L,
                        controller.worldEpoch(),
                        List.of(new UploadTicket(l0Tk, 0, 0, false, false, false, 16, 0, 2L)),
                        null,
                        null,
                        null));
        mask.setSectionState(0, 0, 0, true, false);
        arena.injectOneShotUploadOutcome(
                l2ChildTk, HorizonArenaPort.ApplyResult.OUTCOME_MISSING_LRU);

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        8.0, 80.0, 8.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 4, 256, false, 1.0f, 4);
        controller.stepFrame(2L, cam, mask, ds);

        assertEquals(
                0,
                arena.countActiveSpatialOverlaps(),
                "Zero L0/LOD overlap after MISSING_LRU rollback");
        assertFalse(arena.isActive(l3StraddleTk), "Straddling L3 must stay hidden over live L0");
        assertTrue(
                controller.cache().isResident(l4Tk),
                "Owning 256 m L4 root must NOT be nuked on transient MISSING_LRU");
        assertTrue(
                arena.isActive(l3HealthyTk),
                "Healthy sibling L3 must stay ACTIVE without 256 m hole/flash");
    }

    @Test
    void dormantSuperCoarsenDiscoversFarStaleL3OnTickOneBehindNineThousandL1Nodes() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setSoftNonUrgentBudgetNanos(0L);
        SimpleDataSource ds = new SimpleDataSource();

        // Populate 9,000 resident ACTIVE L1_2M sections before the DORMANT_HIDDEN far L3 parent.
        int count = 0;
        for (int cx = 0; cx < 100 && count < 9_000; cx++) {
            for (int cz = 0; cz < 90 && count < 9_000; cz++) {
                long canon = PackedNodeKey.packLod0(cx, 4, cz);
                long tk = PackedNodeKey.withTier(canon, ResidencyTier.L1_2M);
                cache.registerResident(
                        new UploadTicket(tk, 1, 0, false, false, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
                count++;
            }
        }
        // Append 1 far-away DORMANT_HIDDEN L3 parent with an ACTIVE L2 child at cheb=88 (~1,408 m
        // away).
        long farL3Canon = PackedNodeKey.fromSection(3, 88, 0, 0);
        long farL3Tk = PackedNodeKey.withTier(farL3Canon, ResidencyTier.SUPER);
        long farL2Canon = PackedNodeKey.fromSection(2, 88, 0, 0);
        long farL2Tk = PackedNodeKey.withTier(farL2Canon, ResidencyTier.SUPER);
        ds.superNodes.addAll(List.of(farL3Canon, farL2Canon));
        cache.registerResident(
                new UploadTicket(farL3Tk, 3, 3, false, false, false, 16, 0, 2L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(farL2Tk, 2, 2, false, false, false, 16, 0, 2L),
                farL3Tk,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput cam =
                LodDesiredField.CameraFieldInput.standard(
                        0.0, 80.0, 0.0, 1.0, 0.0, 0.0, 70.0f, 70.0f, 1080, 12, 256, false, 1.0f, 4);
        LodDesiredField.BaselineRingRadii radii =
                new LodDesiredField.BaselineRingRadii(64.0, 96.0, 120.0, 240.0, 480.0, 2048.0);
        List<CutSetMaskSolver.CoarsenCandidate> tick1 =
                CutSetTreeQueries.collectCoarsenCandidates(
                        cache,
                        cam,
                        radii,
                        new ColumnEmptyMaskTable(),
                        ds,
                        openDirective(5L, 128),
                        pacing,
                        new PrimitiveLongList(),
                        new LodDesiredField.MutableDesiredNodeResult(),
                        new PrimitiveLongHashSet(4),
                        new PrimitiveLongHashSet(4));
        assertTrue(
                tick1.stream()
                        .anyMatch(c -> c.parent().tieredKey == farL3Tk && c.distanceEligible()),
                "Far stale DORMANT_HIDDEN L3 appended behind 9,000 L1_2M nodes must coarsen on tick 1");
    }

    private static final class SimpleDataSource implements PyramidDataSource {
        final Set<Long> superNodes = new HashSet<>();
        final Set<Long> lod1Sections = new HashSet<>();
        final Map<Long, VclodV5Codec.PageNodeEntry> cachedEntries = new HashMap<>();

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            long k = PackedNodeKey.stripTier(canonicalNodeKey);
            return tier == ResidencyTier.SUPER ? superNodes.contains(k) : lod1Sections.contains(k);
        }

        @Override
        public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
            return false;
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
                if (lod1Sections.contains(k)) {
                    return true;
                }
            } else if (superNodes.contains(k)) {
                return true;
            }
            int x0 = PackedNodeKey.originSectionX(k);
            int y0 = PackedNodeKey.originSectionY(k);
            int z0 = PackedNodeKey.originSectionZ(k);
            int ext = PackedNodeKey.extentSections(k);
            for (long l1 : lod1Sections) {
                int sx = PackedNodeKey.originSectionX(l1);
                int sy = PackedNodeKey.originSectionY(l1);
                int sz = PackedNodeKey.originSectionZ(l1);
                if (sx >= x0
                        && sx < x0 + ext
                        && sy >= y0
                        && sy < y0 + ext
                        && sz >= z0
                        && sz < z0 + ext) {
                    return true;
                }
            }
            for (VclodV5Codec.PageNodeEntry anc : cachedEntries.values()) {
                long ancKey = PackedNodeKey.stripTier(anc.nodeKey());
                if (PackedNodeKey.nodeShift(ancKey) > PackedNodeKey.nodeShift(k)
                        && x0 >= PackedNodeKey.originSectionX(ancKey)
                        && x0 + ext
                                <= PackedNodeKey.originSectionX(ancKey)
                                        + PackedNodeKey.extentSections(ancKey)
                        && y0 >= PackedNodeKey.originSectionY(ancKey)
                        && y0 + ext
                                <= PackedNodeKey.originSectionY(ancKey)
                                        + PackedNodeKey.extentSections(ancKey)
                        && z0 >= PackedNodeKey.originSectionZ(ancKey)
                        && z0 + ext
                                <= PackedNodeKey.originSectionZ(ancKey)
                                        + PackedNodeKey.extentSections(ancKey)) {
                    long mask64 = ClipDerivedChildBuilder.computeSubCellMask64(anc);
                    long[] exact4096 = ClipDerivedChildBuilder.computeExactCellMask4096(anc);
                    if (ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                            anc, mask64, exact4096, k)) {
                        return true;
                    }
                }
            }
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
            return 16;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 0;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return cachedEntries.get(PackedNodeKey.stripTier(canonicalParentKey));
        }
    }
}
