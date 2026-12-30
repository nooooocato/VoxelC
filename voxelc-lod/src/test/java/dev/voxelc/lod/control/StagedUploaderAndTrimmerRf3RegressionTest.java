package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.layout.ResidencyTier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Red-green regression tests locking Phase 3 RF-3 fixes for {@link StagedAtomicColumnUploader},
 * {@link CutSetCowReplacementPlanner}, and {@link CutSetUrgentSplitPlanner}.
 */
final class StagedUploaderAndTrimmerRf3RegressionTest {

    private static PyramidDataSource fullColumnDataSource() {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 16, 16, QuadDirection.UP.dir(), 0xF0, true);
        int w1 = QuadData.packWord1Raw(15, false, false, 9, 0, 2);
        VclodV5Codec.PageNodeEntry template =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.pack(2, 0, 0, 0),
                        (byte) 2,
                        (byte) 0x0F,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 16,
                        new int[] {w0, w1},
                        new int[0],
                        new int[] {0xFF66AA33},
                        new byte[0],
                        false,
                        0,
                        0);
        return new PyramidDataSource() {
            @Override
            public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
                int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
                return sy1 > -4 && sy0 <= 11;
            }

            @Override
            public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                return tier != ResidencyTier.L1_1M && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                return 8;
            }

            @Override
            public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                return 0;
            }

            @Override
            public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                return template;
            }

            @Override
            public long dataRevision() {
                return 1L;
            }
        };
    }

    private static UploadTicket ticket(long tieredKey, int lod, int shift) {
        return new UploadTicket(tieredKey, lod, shift, false, false, false, 8, 0, 1L);
    }

    private static LodDesiredField.CameraFieldInput cameraAt(
            double x, double y, double z, int rd, int horizon, int maxLod) {
        return new LodDesiredField.CameraFieldInput(
                x, y, z, 0.0f, 0.0f, 1.0f, 70.0f, 70.0f, 1440, 1.5f, rd, horizon, false, 1.0f,
                15.0f, maxLod, -4, 11, false, 1.0f);
    }

    private static InMemoryHorizonArenaOracle newArena() {
        return new InMemoryHorizonArenaOracle(
                new InMemoryHorizonArenaOracle.PoolCapacities(
                        8_000_000L, 800_000L, 32_768, 16_384, 32_768),
                3,
                true);
    }

    @Test
    void cruiseToStopDoesNotBypassActiveStageOrRetireLiveChildrenAfter25Frames() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(newArena());
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Warm up at z=-80 so the 3-ny L2 column at (nx=0, nz=3) (z=192..256m) settles as ACTIVE L2
        // with zero root backlog, matching CutSetWarmCruiseAtomicPacingBudgetContractTest.
        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }

        // Advance camera to z=120, horizon=14 (100% inside warmed horizon) so column (0, 3)
        // enters r1 under warm cruise (REFINE_AND_RETENTION, warm deadline -> warmStageCap == 16)
        // and enters active multi-frame staging!
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        boolean enteredStage = false;
        for (int i = 0; i < 16 && !enteredStage; i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
            enteredStage = controller.pacingState().stagedUploader.hasActiveStage();
        }
        assertTrue(enteredStage, "Warm cruise multi-ny L2->L1 refine must enter active staging");

        // Player stops -> hostHorizSpeedMps=0.0, FULL -> warmStageCap == MAX_VALUE!
        controller.setHostHorizSpeedMps(0.0);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        controller.stepFrame(f++, refineCam, mask, ds);
        assertFalse(
                controller.pacingState().stagedUploader.hasActiveStage(),
                "Switching to stationary FULL must complete/clear the active stage cleanly rather"
                        + " than bypassing it and leaking stagedResidentKeys");

        // Advance past MAX_STALE_STAGE_FRAMES (24): ZERO live ACTIVE L1 children in the stopped
        // horizon may be retired by a stale stage timeout, and cache invariants must stay clean!
        int stagedColL1Retires = 0;
        for (int i = 0; i < 35; i++) {
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(f++, refineCam, mask, ds);
            for (long rk : step.emittedDelta().retireKeys()) {
                long canon = PackedNodeKey.stripTier(rk);
                if (PackedNodeKey.nodeShift(canon) == 0) {
                    int sx = PackedNodeKey.originSectionX(canon);
                    int sz = PackedNodeKey.originSectionZ(canon);
                    if (sx >= 0 && sx < 4 && sz >= 12 && sz < 16) {
                        stagedColL1Retires++;
                    }
                }
            }
            assertTrue(
                    controller.cache().auditInvariants(mask, ds).isClean(),
                    "Frame +" + i + " cache invariants must stay clean after cruise-to-stop");
        }
        assertEquals(
                0,
                stagedColL1Retires,
                "Active L1 children committed during stop must NEVER be retired 25 frames later");
    }

    @Test
    void stagedZeroUploadCommitPreservesPlannedHandoffRetires() {
        long fallbackKey =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(0, 16, 4, 16), ResidencyTier.L1_2M);
        long stagedSuperKey =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 16, 4, 16), ResidencyTier.SUPER);
        CutSetMaskSolver.PlannedUpload stagedPu =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(stagedSuperKey, 2, 2),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);

        List<CutSetMaskSolver.PlannedHandoffRetire> handoffs = new ArrayList<>();
        handoffs.add(new CutSetMaskSolver.PlannedHandoffRetire(fallbackKey, stagedSuperKey));
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(4);
        retireSet.add(fallbackKey);

        // Zero-upload atomic flip: fresh uploads list is empty while stagedCommitUploads carries
        // stagedSuperKey -> pruneOrphanedHandoffRetires MUST keep fallbackKey in retireSet!
        CutSetCowReplacementPlanner.pruneOrphanedHandoffRetires(
                List.of(), List.of(stagedPu), handoffs, retireSet);
        assertTrue(
                retireSet.contains(fallbackKey),
                "Fallback L1_2M replaced by a 0-upload staged commit MUST stay in retireSet");
        assertEquals(1, handoffs.size());

        // Also verify pruneUploadsUnderRetiredAncestors drops staged commits under retired parents
        // and clears them from unhideSet.
        long parentKey =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 16, 0, 16), ResidencyTier.SUPER);
        CutSetMaskSolver.PlannedUpload childUnderRetiredParent =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(stagedSuperKey, 2, 2),
                        parentKey,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        List<CutSetMaskSolver.PlannedUpload> stagedList =
                new ArrayList<>(List.of(childUnderRetiredParent));
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(4);
        unhideSet.add(stagedSuperKey);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet retireParentSet = new PrimitiveLongHashSet(4);
        retireParentSet.add(parentKey);
        CutSetCowReplacementPlanner.pruneUploadsUnderRetiredAncestors(
                new ArrayList<>(),
                new ArrayList<>(),
                stagedList,
                new ArrayList<>(),
                hideSet,
                unhideSet,
                new ArrayList<>(),
                retireParentSet);
        assertTrue(stagedList.isEmpty(), "Staged commit under retired parent must be pruned");
        assertFalse(
                unhideSet.contains(stagedSuperKey),
                "Pruned staged commit must also be removed from unhideSet");
    }

    @Test
    void midStagingL0DropAndVanishedParentImmediatelyClearActiveStage() {
        // Case A: Mid-staging L0 covers all keys -> COMMIT_NOW with empty groupPlanned must clear
        // active stage immediately instead of stalling 24 frames!
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long colKey = PackedNodeKey.columnKey(2, 0, 0);
        long k1 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 0), ResidencyTier.L1_2M);
        long k2 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 1, 0), ResidencyTier.L1_2M);
        CutSetMaskSolver.PlannedUpload p1 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(k1, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload p2 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(k2, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        List<UploadTicket> outU = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> outP = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> outSC = new ArrayList<>();
        PrimitiveLongHashSet upSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(4);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(4);

        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        List.of(p1, p2),
                        null,
                        null,
                        outU,
                        outP,
                        outSC,
                        upSet,
                        hideSet,
                        unhideSet,
                        retireSet,
                        null));
        uploader.recordStagedUploaded(k1, false, 0);

        // Next frame: L0 covered both keys -> empty groupPlanned!
        outU.clear();
        outP.clear();
        outSC.clear();
        retireSet.clear();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.COMMIT_NOW,
                uploader.planOrStageColumn(
                        false, colKey, 2L, 16, List.of(), null, null, outU, outP, outSC, upSet,
                        hideSet, unhideSet, retireSet, null));
        assertTrue(retireSet.contains(k1), "Orphaned staged key must be retired");
        assertFalse(
                uploader.hasActiveStage(),
                "Empty stagedCommitUploads on COMMIT_NOW must immediately clear active stage");

        // Case B: Vanished refine parent in prioritizeOrInjectActiveRefineStage must abort
        // immediately instead of stalling 24 frames!
        StagedAtomicColumnUploader vanished = new StagedAtomicColumnUploader();
        long sampleParent = PackedNodeKey.pack(2, 0, 5, 0);
        vanished.setActiveSampleCanonicalKey(sampleParent);
        outU.clear();
        outP.clear();
        outSC.clear();
        retireSet.clear();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                vanished.planOrStageColumn(
                        false,
                        CutSetMaskSolver.horizontalColumnGroupKey(sampleParent, false),
                        1L,
                        1,
                        List.of(p1, p2),
                        null,
                        null,
                        outU,
                        outP,
                        outSC,
                        upSet,
                        hideSet,
                        unhideSet,
                        retireSet,
                        null));
        vanished.recordStagedUploaded(k1, false, 0);
        PyramidResidencyCache emptyCache = new PyramidResidencyCache();
        LodDesiredField.CameraFieldInput cam = cameraAt(8.0, 90.0, 8.0, 4, 48, 2);
        vanished.prioritizeOrInjectActiveRefineStage(
                List.of(),
                cam,
                LodDesiredField.solveBaselineRingRadii(cam),
                fullColumnDataSource(),
                1L,
                emptyCache,
                retireSet,
                hideSet);
        assertFalse(
                vanished.hasActiveStage(),
                "Vanished refine parent must abort active stage immediately");
        assertTrue(
                retireSet.contains(k1),
                "Vanished refine parent abort must immediately retire staged hidden keys");
    }

    @Test
    void fillMissingSubCellsSplitsResidentActiveSiblingInLockstepOnPartialL0() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        // L3(3, 0, 0, 2) covers sx=0..7, sy=0..7, sz=16..23 -> sub-column (sx=0..3, sz=16..19) has
        // L2(ny=0: sy=0..3) and L2(ny=1: sy=4..7). Mark one section inside L2(ny=1) as L0 ->
        // PARTIAL!
        mask.setSectionState(0, 4, 16, true, false);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        long l3Canon = PackedNodeKey.fromSection(3, 0, 0, 16);
        long l3Tiered = PackedNodeKey.withTier(l3Canon, ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l3Tiered, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        // L2(ny=0) is ALREADY resident as ACTIVE L2; L2(ny=1) was previously ALL_L0 and skipped.
        long l2LowCanon = PackedNodeKey.fromSection(2, 0, 0, 16);
        long l2LowTiered = PackedNodeKey.withTier(l2LowCanon, ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l2LowTiered, 2, 2),
                l3Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidResidencyCache.NodeEntry parent = cache.entry(l3Tiered);

        LodDesiredField.CameraFieldInput cam = cameraAt(32.0, 90.0, 320.0, 4, 48, 3);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        List<UploadTicket> uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> planned = new ArrayList<>();
        List<CutSetMaskSolver.PlannedReparent> reparents = new ArrayList<>();
        List<CutSetMaskSolver.PlannedHandoffRetire> handoffs = new ArrayList<>();
        PrimitiveLongHashSet uploadedKeys = new PrimitiveLongHashSet(16);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(8);
        List<CutSetMaskSolver.PlannedHide> plannedHides = new ArrayList<>();
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);
        int[] stats = new int[4];
        boolean[] pending = {false};

        int used =
                CutSetUrgentSplitPlanner.fillMissingSubCells(
                        parent,
                        true,
                        2L,
                        cam,
                        radii,
                        cache,
                        mask,
                        ds,
                        256,
                        uploads,
                        planned,
                        reparents,
                        handoffs,
                        uploadedKeys,
                        hideSet,
                        unhideSet,
                        plannedHides,
                        retireSet,
                        stats,
                        pending);
        assertTrue(used > 0, "fillMissingSubCells must emit split uploads for PARTIAL L2(ny=1)");
        assertTrue(
                hideSet.contains(l2LowTiered),
                "Resident ACTIVE sibling L2(ny=0) MUST be hidden and split in lockstep with"
                        + " PARTIAL L2(ny=1) so mixedLodCols stays 0");
    }

    @Test
    void multiNyStagedCommitPartialFailureRollsBackWholeColumnWithoutDesync() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        InMemoryHorizonArenaOracle backing = newArena();
        Set<Long> arenaResident = new HashSet<>();
        boolean[] injectMissingLru = {false};
        HorizonArenaPort faultPort =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        for (long rk : delta.retireKeys()) {
                            arenaResident.remove(rk);
                        }
                        if (injectMissingLru[0] && !delta.uploads().isEmpty()) {
                            // Fail the LAST fresh upload (belonging to a different ny parent than
                            // already-staged ny=0 children) with transient OUTCOME_MISSING_LRU.
                            int n = delta.uploads().size();
                            byte[] outcomes = new byte[n];
                            List<UploadTicket> okUploads = new ArrayList<>(n - 1);
                            for (int i = 0; i < n; i++) {
                                if (i == n - 1) {
                                    outcomes[i] = ApplyResult.OUTCOME_MISSING_LRU;
                                } else {
                                    outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                    okUploads.add(delta.uploads().get(i));
                                    arenaResident.add(delta.uploads().get(i).tieredNodeKey());
                                }
                            }
                            backing.applyDelta(
                                    new CutSetDelta(
                                            delta.frameIndex(),
                                            delta.worldEpoch(),
                                            okUploads,
                                            delta.hideKeys(),
                                            delta.unhideKeys(),
                                            delta.retireKeys()));
                            injectMissingLru[0] = false;
                            return new ApplyResult(
                                    n - 1,
                                    delta.hideKeys().length,
                                    delta.unhideKeys().length,
                                    delta.retireKeys().length,
                                    0,
                                    outcomes,
                                    n);
                        }
                        ApplyResult res = backing.applyDelta(delta);
                        for (int i = 0; i < delta.uploads().size(); i++) {
                            if (res.outcomeAt(i) == ApplyResult.OUTCOME_UPLOADED) {
                                arenaResident.add(delta.uploads().get(i).tieredNodeKey());
                            }
                        }
                        return res;
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return backing.snapshotPressure(frameIndex);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return backing.drainQuarantine(completedFrameIndex);
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        arenaResident.clear();
                        backing.resetForEpoch(newWorldEpoch);
                    }
                };
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(faultPort);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        // Stage enough batches so ny=0 children are pre-uploaded while ny=1 still has fresh
        // uploads.
        for (int i = 0; i < 48 && !controller.pacingState().stagedUploader.hasActiveStage(); i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
        }
        assertTrue(controller.pacingState().stagedUploader.hasActiveStage());
        // Stage 2 more batches so multiple ny slices exist across staged + fresh on stop.
        controller.stepFrame(f++, refineCam, mask, ds);
        controller.stepFrame(f++, refineCam, mask, ds);
        assertTrue(controller.pacingState().stagedUploader.hasActiveStage());

        // Cruise-to-stop mixed COMMIT_NOW with injected OUTCOME_MISSING_LRU on last fresh upload.
        controller.setHostHorizSpeedMps(0.0);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        injectMissingLru[0] = true;
        controller.stepFrame(f++, refineCam, mask, ds);

        assertFalse(
                controller.pacingState().stagedUploader.hasActiveStage(),
                "Partial failure on mixed staged COMMIT_NOW must abort active stage");
        assertTrue(
                controller.cache().auditInvariants(mask, ds).isClean(),
                "Cache invariants must stay clean after partial staged commit rollback");
        // Every resident cache entry MUST still be resident in GPU arena (zero CPU/GPU desync).
        List<Long> desyncKeys = new ArrayList<>();
        for (PyramidResidencyCache.NodeSnapshot snap :
                controller.cache().inspectAllResidentNodes()) {
            if (!arenaResident.contains(snap.tieredNodeKey())) {
                desyncKeys.add(snap.tieredNodeKey());
            }
        }
        assertTrue(
                desyncKeys.isEmpty(),
                "CPU cache has resident keys retired from GPU arena (desync): " + desyncKeys);
    }

    @Test
    void fillMissingSubCellsSplitsUnhidingAndCrossParentNySiblingsInLockstep() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 4, 16, true, false);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        long l3NegTiered =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(3, 0, -8, 16), ResidencyTier.SUPER);
        long l3PosTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 16), ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l3NegTiered, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                ticket(l3PosTiered, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        // Cross-parent ACTIVE L2(ny=-1: sy=-4..-1) under L3(ny=-1).
        long l2NegTiered =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(2, 0, -4, 16), ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l2NegTiered, 2, 2),
                l3NegTiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        // Same-parent DORMANT_HIDDEN L2(ny=0: sy=0..3) scheduled in unhideSet on the same frame.
        long l2ZeroTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 16), ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l2ZeroTiered, 2, 2),
                l3PosTiered,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);

        LodDesiredField.CameraFieldInput cam = cameraAt(32.0, 90.0, 320.0, 4, 48, 3);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(8);
        unhideSet.add(l2ZeroTiered);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(8);
        List<CutSetMaskSolver.PlannedHide> plannedHides = new ArrayList<>();
        int[] stats = new int[4];
        boolean[] pending = {false};

        int used =
                CutSetUrgentSplitPlanner.fillMissingSubCells(
                        cache.entry(l3PosTiered),
                        true,
                        2L,
                        cam,
                        radii,
                        cache,
                        mask,
                        ds,
                        256,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(16),
                        hideSet,
                        unhideSet,
                        plannedHides,
                        new PrimitiveLongHashSet(8),
                        stats,
                        pending);
        assertTrue(used > 0);
        assertTrue(
                hideSet.contains(l2ZeroTiered),
                "Same-frame unhiding sibling L2(ny=0) MUST be hidden and split in lockstep");
        assertFalse(
                unhideSet.contains(l2ZeroTiered),
                "Split unhiding sibling MUST be removed from unhideSet");
        assertTrue(
                hideSet.contains(l2NegTiered),
                "Cross-parent ACTIVE sibling L2(ny=-1) MUST be hidden and split in lockstep");
        boolean l2ZeroWasActive = false;
        boolean l2NegWasActive = false;
        for (CutSetMaskSolver.PlannedHide ph : plannedHides) {
            if (ph.tieredKey() == l2ZeroTiered) {
                l2ZeroWasActive = ph.wasActive();
            } else if (ph.tieredKey() == l2NegTiered) {
                l2NegWasActive = ph.wasActive();
            }
        }
        assertTrue(l2ZeroWasActive, "Unhiding sibling PlannedHide must record wasActive=true");
        assertTrue(
                l2NegWasActive,
                "Cross-parent ACTIVE sibling PlannedHide must record wasActive=true");
    }

    @Test
    void admitNewInHorizonRootsAtomicAbortsStagedRootOnEmptyOrDirectCoarseSwitch() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        PyramidResidencyCache cache = new PyramidResidencyCache();
        LodDesiredField.CameraFieldInput cam = cameraAt(8.0, 90.0, 8.0, 4, 48, 2);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);

        long colKey = PackedNodeKey.columnKey(2, 0, 5);
        long stagedKey =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 20), ResidencyTier.L1_2M);
        CutSetMaskSolver.PlannedUpload p1 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(stagedKey, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload p2 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(
                                PackedNodeKey.withTier(
                                        PackedNodeKey.fromSection(0, 0, 1, 20),
                                        ResidencyTier.L1_2M),
                                1,
                                0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);

        // Case 1: Empty candidates must abort dangling root stage immediately.
        CutSetSolverPacingState pacingEmpty = new CutSetSolverPacingState();
        pacingEmpty.stagedUploader.planOrStageColumn(
                true,
                colKey,
                1L,
                1,
                List.of(p1, p2),
                null,
                null,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                cache);
        pacingEmpty.stagedUploader.recordStagedUploaded(stagedKey, false, 0);
        PrimitiveLongHashSet retireEmpty = new PrimitiveLongHashSet(4);
        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(),
                2,
                ResidencyTier.SUPER,
                2,
                2L,
                cam,
                radii,
                mask,
                ds,
                cache,
                pacingEmpty,
                0L,
                64,
                64,
                new boolean[] {false},
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                retireEmpty,
                new int[4]);
        assertFalse(
                pacingEmpty.stagedUploader.hasActiveStage(),
                "Empty root candidates must abort active root stage immediately");
        assertTrue(
                retireEmpty.contains(stagedKey),
                "Aborting empty-candidates root stage must retire staged hidden keys");

        // Case 2: Switching active staged root column to pureSkeleton direct coarse must abort
        // active root stage instead of committing active root while leaving hidden stage dangling.
        CutSetSolverPacingState pacingSwitch = new CutSetSolverPacingState();
        pacingSwitch.stagedUploader.planOrStageColumn(
                true,
                colKey,
                1L,
                1,
                List.of(p1, p2),
                null,
                null,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                cache);
        pacingSwitch.stagedUploader.recordStagedUploaded(stagedKey, false, 0);
        long rootCanon = PackedNodeKey.pack(2, 0, 5, 0);
        long rootTiered = PackedNodeKey.withTier(rootCanon, ResidencyTier.SUPER);
        RootHorizonGridScanner.RootCandidate pureSkel =
                new RootHorizonGridScanner.RootCandidate(
                        rootCanon, rootTiered, 320.0, CutSetMaskSolver.L0Coverage.NONE, false);
        PrimitiveLongHashSet retireSwitch = new PrimitiveLongHashSet(4);
        List<UploadTicket> outUploads = new ArrayList<>();
        boolean[] rootPending = {false};
        CutSetColumnAtomicityPlanner.admitNewInHorizonRootsAtomic(
                List.of(pureSkel),
                2,
                ResidencyTier.SUPER,
                2,
                2L,
                cam,
                radii,
                mask,
                ds,
                cache,
                pacingSwitch,
                0L,
                64,
                64,
                rootPending,
                outUploads,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                retireSwitch,
                new int[4]);
        assertFalse(
                pacingSwitch.stagedUploader.hasActiveStage(),
                "Switching staged root column to pureSkeleton must abort active root stage");
        assertTrue(
                retireSwitch.contains(stagedKey),
                "Switching staged root column to pureSkeleton must retire staged hidden keys");
        assertTrue(
                rootPending[0], "Aborted root switch must signal rootPending for next-frame admit");
        assertTrue(
                outUploads.isEmpty(), "Aborted root switch must defer active root upload 1 frame");
    }

    @Test
    void stagedDerivedKeyUpgradedToNativeBeforeFlipDoesNotLockCoarseSlotAsNative() {
        boolean[] nativeL1Available = {false};
        long[] dataRev = {1L};
        PyramidDataSource baseDs = fullColumnDataSource();
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx0 = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sx1 = sx0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sz0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int sz1 = sz0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        return sx1 > 0
                                && sx0 < 4
                                && sz1 > 12
                                && sz0 < 16
                                && baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.L1_2M) {
                            return nativeL1Available[0]
                                    && hasNonEmptyTerrainInBounds(canonicalNodeKey);
                        }
                        return baseDs.hasNodeData(canonicalNodeKey, tier);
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        InMemoryHorizonArenaOracle backing = newArena();
        Map<Long, UploadTicket> arenaLastTicket = new HashMap<>();
        HorizonArenaPort trackingPort =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        ApplyResult res = backing.applyDelta(delta);
                        for (long rk : delta.retireKeys()) {
                            arenaLastTicket.remove(rk);
                        }
                        for (int i = 0; i < delta.uploads().size(); i++) {
                            if (res.outcomeAt(i) == ApplyResult.OUTCOME_UPLOADED) {
                                UploadTicket ut = delta.uploads().get(i);
                                arenaLastTicket.put(ut.tieredNodeKey(), ut);
                            }
                        }
                        return res;
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return backing.snapshotPressure(frameIndex);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return backing.drainQuarantine(completedFrameIndex);
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        arenaLastTicket.clear();
                        backing.resetForEpoch(newWorldEpoch);
                    }
                };
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(trackingPort);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }

        // Start staging L2->L1 refine on column (0, 3) while L1 native data is NOT yet loaded
        // (emits DERIVED LOD-2 children into hidden staging).
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        for (int i = 0; i < 48 && !controller.pacingState().stagedUploader.hasActiveStage(); i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
        }
        assertTrue(
                controller.pacingState().stagedUploader.hasActiveStage(),
                "Column refine with DERIVED L1 tickets must enter active staging");

        // Native L1 data arrives before the atomic flip frame!
        nativeL1Available[0] = true;
        dataRev[0] = 2L;
        controller.setHostHorizSpeedMps(0.0);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        boolean sawFlipWithDerivedPreserved = false;
        for (int i = 0; i < 6 && controller.pacingState().stagedUploader.hasActiveStage(); i++) {
            boolean wasActive = controller.pacingState().stagedUploader.hasActiveStage();
            controller.stepFrame(f++, refineCam, mask, ds);
            assertNoMixedActiveMacroColumns(controller.cache());
            if (wasActive && !controller.pacingState().stagedUploader.hasActiveStage()) {
                sawFlipWithDerivedPreserved = controller.cache().derivedEntries().size() > 0;
            }
        }
        assertFalse(
                controller.pacingState().stagedUploader.hasActiveStage(),
                "Stationary FULL must complete the staged flip");
        assertTrue(
                sawFlipWithDerivedPreserved,
                "Flip frame MUST preserve derivedChild=true for previously staged DERIVED slots"
                        + " until Phase-4 COW replacement upgrades VRAM to native LOD 1");

        // Step a few frames so Phase-4 upgradeDerivedNodesToNative can COW-upgrade every staged
        // DERIVED slot to NATIVE LOD 1.
        for (int i = 0; i < 8; i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
            assertNoMixedActiveMacroColumns(controller.cache());
        }

        int checkedL1 = 0;
        for (PyramidResidencyCache.NodeSnapshot snap :
                controller.cache().inspectAllResidentNodes()) {
            if (snap.tier() != ResidencyTier.L1_2M) {
                continue;
            }
            long canon = PackedNodeKey.stripTier(snap.tieredNodeKey());
            int sx = PackedNodeKey.originSectionX(canon);
            int sz = PackedNodeKey.originSectionZ(canon);
            if (sx < 0 || sx >= 4 || sz < 12 || sz >= 16) {
                continue;
            }
            checkedL1++;
            UploadTicket gpuTicket = arenaLastTicket.get(snap.tieredNodeKey());
            assertTrue(gpuTicket != null, "Resident L1 slot must exist in GPU arena");
            assertFalse(
                    gpuTicket.derivedChild(),
                    "Previously staged DERIVED slot must be COW-upgraded to NATIVE in GPU arena,"
                            + " never permanently locked as coarse DERIVED geometry");
            assertEquals(
                    1,
                    gpuTicket.lodLevel(),
                    "GPU slot must hold native LOD 1 geometry after upgrade");
        }
        assertTrue(checkedL1 > 0, "Expected resident L1 children in refined column (0, 3)");
    }

    @Test
    void activeStageZeroUploadFlipReportsPendingWorkWhenOtherRefineColumnsRemain() {
        PyramidDataSource baseDs = fullColumnDataSource();
        // Restrict terrain strictly to two 3-ny L2 columns: (nx=0, nz=3) and (nx=1, nz=3) so there
        // are zero root admissions, zero coarsens, and zero quarantine entries to mask false
        // quiescence on the 0-upload flip frame of the first column.
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx0 = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sx1 = sx0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sz0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int sz1 = sz0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        return sx1 > 0
                                && sx0 < 8
                                && sz1 > 12
                                && sz0 < 16
                                && baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier != ResidencyTier.L1_1M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(newArena());
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Warm up at z=-80 so BOTH L2(nx=0,nz=3) and L2(nx=1,nz=3) settle cleanly as ACTIVE L2.
        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        64.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 20; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }

        // Move camera to x=64, z=120 so BOTH L2(0,3) and L2(1,3) need L2->L1 refine, with
        // FULL warm pacing (hostHorizSpeedMps=15.0 -> warmStageCap=20 -> 0-upload atomic flip
        // on final frame, with zero deferred cruise phases masking false quiescence).
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        64.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);

        boolean observedZeroUploadFlip = false;
        boolean sawActiveStage = false;
        for (int i = 0; i < 40; i++) {
            boolean wasActive = controller.pacingState().stagedUploader.hasActiveStage();
            NestedMonotoneResidencyController.StepResult step =
                    controller.stepFrame(f++, refineCam, mask, ds);
            boolean nowActive = controller.pacingState().stagedUploader.hasActiveStage();
            if (nowActive) {
                sawActiveStage = true;
            }
            if (wasActive
                    && !nowActive
                    && step.emittedDelta().uploads().isEmpty()
                    && step.emittedDelta().unhideKeys().length > 0) {
                observedZeroUploadFlip = true;
                assertTrue(
                        step.hasPendingWork(),
                        "0-upload atomic flip via active-stage fast-path MUST keep"
                                + " hasPendingWork=true so unscanned refine columns are not"
                                + " falsely declared quiescent");
                break;
            }
        }
        assertTrue(sawActiveStage, "Warm cruise refine must enter active staging");
        assertTrue(
                observedZeroUploadFlip,
                "Expected a 0-upload staged atomic flip frame during warm cruise");
    }

    @Test
    void fillMissingSubCellsDefersOnPhase3CoarseningUnhidingSiblingWithChildren() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 4, 16, true, false);

        PyramidResidencyCache cache = new PyramidResidencyCache();
        long l3Tiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 16), ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l3Tiered, 3, 3),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        // L2(ny=0) is DORMANT_HIDDEN with a resident L1 child being retired by Phase-3 coarsening
        // on the same frame (so L2(ny=0) is in unhideSet AND childCount == 1).
        long l2ZeroTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 16), ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l2ZeroTiered, 2, 2),
                l3Tiered,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        long l1ChildTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 16), ResidencyTier.L1_2M);
        cache.registerResident(
                ticket(l1ChildTiered, 1, 0),
                l2ZeroTiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        LodDesiredField.CameraFieldInput cam = cameraAt(32.0, 90.0, 320.0, 4, 48, 3);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(4);
        unhideSet.add(l2ZeroTiered);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(4);
        retireSet.add(l1ChildTiered);
        List<UploadTicket> uploads = new ArrayList<>();
        boolean[] pending = {false};

        int used =
                CutSetUrgentSplitPlanner.fillMissingSubCells(
                        cache.entry(l3Tiered),
                        true,
                        2L,
                        cam,
                        radii,
                        cache,
                        mask,
                        ds,
                        256,
                        uploads,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(16),
                        new PrimitiveLongHashSet(8),
                        unhideSet,
                        new ArrayList<>(),
                        retireSet,
                        new int[4],
                        pending);
        for (UploadTicket ut : uploads) {
            long canon = PackedNodeKey.stripTier(ut.tieredNodeKey());
            int sx = PackedNodeKey.originSectionX(canon);
            int sz = PackedNodeKey.originSectionZ(canon);
            assertFalse(
                    sx >= 0 && sx < 4 && sz >= 16 && sz < 20,
                    "Sub-column (sx=0..3, sz=16..19) MUST defer when sibling L2(ny=0) is"
                            + " coarsening-unhiding in Phase 3 (unhideSet + childCount > 0)");
        }
        assertTrue(pending[0], "Deferred sub-column fill must set pendingWork=true");
    }

    @Test
    void splitStraddlingColumnsAtomicHandlesPhase2AndPhase3UnhidingSiblings() {
        PyramidDataSource ds = fullColumnDataSource();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 4, 16, true, false);
        LodDesiredField.CameraFieldInput cam = cameraAt(32.0, 90.0, 320.0, 4, 48, 2);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);

        long l2OneTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 16), ResidencyTier.SUPER);
        long l2ZeroTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 16), ResidencyTier.SUPER);

        // Case A: Phase-2 vacated-L0 unhide sibling (childCount == 0) in unhideSet MUST be split
        // in lockstep, removed from unhideSet, and recorded with wasActive=true.
        PyramidResidencyCache cacheA = new PyramidResidencyCache();
        cacheA.registerResident(
                ticket(l2OneTiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cacheA.registerResident(
                ticket(l2ZeroTiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);
        PrimitiveLongHashSet hideSetA = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet unhideSetA = new PrimitiveLongHashSet(8);
        unhideSetA.add(l2ZeroTiered);
        List<CutSetMaskSolver.PlannedHide> plannedHidesA = new ArrayList<>();
        boolean[] pendingA = {false};
        int usedA =
                CutSetUrgentSplitPlanner.splitStraddlingColumnsAtomic(
                        List.of(cacheA.entry(l2OneTiered)),
                        2L,
                        cam,
                        radii,
                        cacheA,
                        mask,
                        ds,
                        256,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(16),
                        hideSetA,
                        unhideSetA,
                        plannedHidesA,
                        new PrimitiveLongHashSet(8),
                        new int[4],
                        pendingA);
        assertTrue(usedA > 0, "Case A must emit split uploads for straddling column");
        assertTrue(
                hideSetA.contains(l2ZeroTiered),
                "Phase-2 unhiding sibling L2(ny=0) MUST be split & hidden in lockstep");
        assertFalse(
                unhideSetA.contains(l2ZeroTiered),
                "Split Phase-2 unhiding sibling MUST be removed from unhideSet");
        boolean l2ZeroWasActive = false;
        for (CutSetMaskSolver.PlannedHide ph : plannedHidesA) {
            if (ph.tieredKey() == l2ZeroTiered) {
                l2ZeroWasActive = ph.wasActive();
            }
        }
        assertTrue(l2ZeroWasActive, "Split Phase-2 unhiding sibling must record wasActive=true");

        // Case B: Phase-3 coarsening-unhiding sibling (childCount > 0) in unhideSet MUST defer
        // urgent column split 1 frame (hiding overlapping seed only) instead of mixing LODs.
        PyramidResidencyCache cacheB = new PyramidResidencyCache();
        cacheB.registerResident(
                ticket(l2OneTiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cacheB.registerResident(
                ticket(l2ZeroTiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        long l1ChildTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 16), ResidencyTier.L1_2M);
        cacheB.registerResident(
                ticket(l1ChildTiered, 1, 0),
                l2ZeroTiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PrimitiveLongHashSet hideSetB = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet unhideSetB = new PrimitiveLongHashSet(8);
        unhideSetB.add(l2ZeroTiered);
        PrimitiveLongHashSet retireSetB = new PrimitiveLongHashSet(8);
        retireSetB.add(l1ChildTiered);
        List<UploadTicket> uploadsB = new ArrayList<>();
        boolean[] pendingB = {false};
        int usedB =
                CutSetUrgentSplitPlanner.splitStraddlingColumnsAtomic(
                        List.of(cacheB.entry(l2OneTiered)),
                        2L,
                        cam,
                        radii,
                        cacheB,
                        mask,
                        ds,
                        256,
                        uploadsB,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(16),
                        hideSetB,
                        unhideSetB,
                        new ArrayList<>(),
                        retireSetB,
                        new int[4],
                        pendingB);
        assertEquals(0, usedB, "Case B must defer urgent column split 1 frame");
        assertTrue(uploadsB.isEmpty(), "Case B must emit zero split uploads");
        assertTrue(pendingB[0], "Case B must set pendingWork=true");
        assertTrue(
                hideSetB.contains(l2OneTiered),
                "Case B must still hide L0-overlapping seed slice to prevent overlap");
    }

    @Test
    void multiNyStagedCommitFailureRollsBackZeroUploadEmptyHideAndReparentSiblings() {
        PyramidDataSource baseDs = fullColumnDataSource();
        boolean[] negSliceEmptyForRefine = {false};
        long[] dataRev = {1L};
        // Column (nx=0, nz=3): warms up with ny=-1, ny=0, ny=1 all ACTIVE L2. Before refine,
        // ny=-1 turns empty so refining ny=-1 produces 0 uploads (ONLY emptySliceHides
        // forRefinement PlannedHide), while ny=0 is staged and ny=1 has fresh uploads!
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx0 = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sx1 = sx0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                        int sz0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int sz1 = sz0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int ext = PackedNodeKey.extentSections(canonicalNodeKey);
                        if (sx1 <= 0 || sx0 >= 4 || sz1 <= 12 || sz0 >= 16) {
                            return false;
                        }
                        if (negSliceEmptyForRefine[0] && ext == 1 && sy < 0) {
                            return false;
                        }
                        return baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier != ResidencyTier.L1_1M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        InMemoryHorizonArenaOracle backing = newArena();
        boolean[] injectMissingLru = {false};
        HorizonArenaPort faultPort =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        if (injectMissingLru[0] && !delta.uploads().isEmpty()) {
                            int n = delta.uploads().size();
                            byte[] outcomes = new byte[n];
                            List<UploadTicket> okUploads = new ArrayList<>(n - 1);
                            for (int i = 0; i < n; i++) {
                                if (i == n - 1) {
                                    outcomes[i] = ApplyResult.OUTCOME_MISSING_LRU;
                                } else {
                                    outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                    okUploads.add(delta.uploads().get(i));
                                }
                            }
                            backing.applyDelta(
                                    new CutSetDelta(
                                            delta.frameIndex(),
                                            delta.worldEpoch(),
                                            okUploads,
                                            delta.hideKeys(),
                                            delta.unhideKeys(),
                                            delta.retireKeys()));
                            injectMissingLru[0] = false;
                            return new ApplyResult(
                                    n - 1,
                                    delta.hideKeys().length,
                                    delta.unhideKeys().length,
                                    delta.retireKeys().length,
                                    0,
                                    outcomes,
                                    n);
                        }
                        return backing.applyDelta(delta);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return backing.snapshotPressure(frameIndex);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return backing.drainQuarantine(completedFrameIndex);
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        backing.resetForEpoch(newWorldEpoch);
                    }
                };
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(faultPort);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }
        long l2NegTiered =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, -1), ResidencyTier.SUPER);
        long l2ZeroTiered =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 0), ResidencyTier.SUPER);
        long l2PosTiered =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 3, 1), ResidencyTier.SUPER);
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2NegTiered).state,
                "Warmup must establish ACTIVE L2(ny=-1)");

        // Switch ny=-1 L1 sub-sections to empty so refining ny=-1 emits 0 uploads (only
        // emptySliceHides forRefinement PlannedHide), then stage batches across ny=0 under cruise.
        negSliceEmptyForRefine[0] = true;
        dataRev[0] = 2L;
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        for (int i = 0; i < 48 && !controller.pacingState().stagedUploader.hasActiveStage(); i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
        }
        assertTrue(controller.pacingState().stagedUploader.hasActiveStage());
        controller.stepFrame(f++, refineCam, mask, ds);
        controller.stepFrame(f++, refineCam, mask, ds);
        assertTrue(controller.pacingState().stagedUploader.hasActiveStage());

        // Cruise-to-stop mixed COMMIT_NOW with injected OUTCOME_MISSING_LRU on last fresh upload.
        controller.setHostHorizSpeedMps(0.0);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);
        injectMissingLru[0] = true;
        controller.stepFrame(f++, refineCam, mask, ds);

        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2NegTiered).state,
                "0-upload emptySliceHides sibling L2(ny=-1) MUST roll back to ACTIVE when ny=1"
                        + " fails");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2ZeroTiered).state,
                "Staged sibling L2(ny=0) must remain ACTIVE after column rollback");
        assertEquals(
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                controller.cache().entry(l2PosTiered).state,
                "Failed sibling L2(ny=1) must remain ACTIVE after column rollback");

        // Direct contract check on propagateColumnFailures for 0-upload PlannedReparent,
        // forRefinement PlannedHide, non-refinement L0 hide isolation, and nodeShift==0 isolation.
        long l2ColNeg =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 1, 4, -1), ResidencyTier.SUPER);
        long l2ColPos = PackedNodeKey.withTier(PackedNodeKey.pack(2, 1, 4, 1), ResidencyTier.SUPER);
        long l2ColL0Hide =
                PackedNodeKey.withTier(PackedNodeKey.pack(2, 1, 4, 0), ResidencyTier.SUPER);
        long l1ChildPos =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 4, 4, 16), ResidencyTier.L1_2M);
        long l1FallbackNeg =
                PackedNodeKey.withTier(
                        PackedNodeKey.fromSection(0, 4, -1, 16), ResidencyTier.L1_2M);
        long standaloneL1Fail =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 0), ResidencyTier.L1_2M);
        long standaloneL1Ok =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 1, 0), ResidencyTier.L1_2M);
        PrimitiveLongLongMap parentMap = new PrimitiveLongLongMap(8);
        parentMap.put(l1ChildPos, l2ColPos);
        PrimitiveLongHashSet failedGroups = new PrimitiveLongHashSet(4);
        failedGroups.add(l2ColPos);
        failedGroups.add(standaloneL1Fail);
        PrimitiveLongHashSet capFailed = new PrimitiveLongHashSet(4);
        capFailed.add(l2ColPos);
        List<CutSetMaskSolver.PlannedUpload> plannedU =
                List.of(
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l1ChildPos, 1, 0),
                                l2ColPos,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(standaloneL1Fail, 1, 0),
                                PyramidResidencyCache.NO_PARENT,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(standaloneL1Ok, 1, 0),
                                PyramidResidencyCache.NO_PARENT,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false));
        List<CutSetMaskSolver.PlannedReparent> reparents =
                List.of(new CutSetMaskSolver.PlannedReparent(l1FallbackNeg, l2ColNeg));
        List<CutSetMaskSolver.PlannedHide> hides =
                List.of(
                        new CutSetMaskSolver.PlannedHide(l2ColNeg, false, true, true, false, false),
                        new CutSetMaskSolver.PlannedHide(
                                l2ColL0Hide, true, false, true, false, false));
        StagedAtomicColumnUploader.propagateColumnFailures(
                List.of(), plannedU, reparents, hides, parentMap, failedGroups, capFailed);
        assertTrue(
                failedGroups.contains(l2ColNeg),
                "0-upload PlannedReparent & forRefinement hide sibling must be marked failed");
        assertTrue(
                capFailed.contains(l2ColNeg),
                "Capacity failure must propagate to 0-upload sibling in same column");
        assertFalse(
                failedGroups.contains(l2ColL0Hide),
                "Non-refinement L0 hide in same column must NOT be rolled back");
        assertFalse(
                failedGroups.contains(standaloneL1Ok),
                "Standalone nodeShift==0 fallback L1 root must NOT propagate column failure");
    }

    @Test
    void stagedPreUploadEmptyDormantParentAbortsBatchInsteadOfCrashingOnFlip() {
        PyramidDataSource baseDs = fullColumnDataSource();
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx0 = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sx1 = sx0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sz0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int sz1 = sz0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        return sx1 > 0
                                && sx0 < 4
                                && sz1 > 12
                                && sz0 < 16
                                && baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier != ResidencyTier.L1_1M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }
                };
        // Mark one section inside L2(0, 3, 0) as L0 so admitting L2(0, 3) is a straddling root
        // bootstrap emitting DORMANT_HIDDEN L2 super-nodes followed by ACTIVE L1 children.
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 0, 12, true, false);
        InMemoryHorizonArenaOracle backing = newArena();
        boolean[] injectEmptyDormantParent = {true};
        boolean[] sawInjected = {false};
        HorizonArenaPort faultPort =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        if (injectEmptyDormantParent[0] && !delta.uploads().isEmpty()) {
                            int n = delta.uploads().size();
                            int targetSuperIdx = -1;
                            for (int i = 0; i < n; i++) {
                                if (delta.uploads().get(i).nodeShift() >= 2) {
                                    targetSuperIdx = i;
                                    break;
                                }
                            }
                            if (targetSuperIdx >= 0) {
                                byte[] outcomes = new byte[n];
                                List<UploadTicket> okUploads = new ArrayList<>(n - 1);
                                for (int i = 0; i < n; i++) {
                                    if (i == targetSuperIdx) {
                                        outcomes[i] = ApplyResult.OUTCOME_EMPTY_SHED;
                                    } else {
                                        outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                        okUploads.add(delta.uploads().get(i));
                                    }
                                }
                                backing.applyDelta(
                                        new CutSetDelta(
                                                delta.frameIndex(),
                                                delta.worldEpoch(),
                                                okUploads,
                                                delta.hideKeys(),
                                                delta.unhideKeys(),
                                                delta.retireKeys()));
                                injectEmptyDormantParent[0] = false;
                                sawInjected[0] = true;
                                return new ApplyResult(
                                        n - 1,
                                        delta.hideKeys().length,
                                        delta.unhideKeys().length,
                                        delta.retireKeys().length,
                                        0,
                                        outcomes,
                                        n);
                            }
                        }
                        return backing.applyDelta(delta);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return backing.snapshotPressure(frameIndex);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return backing.drainQuarantine(completedFrameIndex);
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        backing.resetForEpoch(newWorldEpoch);
                    }
                };
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(faultPort);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(CutSetSolverPacingState.CruiseSolverPhase.FULL);

        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 24, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 6 && !sawInjected[0]; i++) {
            controller.stepFrame(f++, cam, mask, ds);
        }
        assertTrue(
                sawInjected[0],
                "Expected staged preUploadOnly batch containing DORMANT_HIDDEN L2 parent");
        assertFalse(
                controller.pacingState().stagedUploader.hasActiveStage(),
                "OUTCOME_EMPTY_SHED on a preUploadOnly DORMANT_HIDDEN parent MUST abort active"
                        + " stage immediately instead of leaving orphan staged children");

        // Switch to stationary FULL and step: must NOT throw IllegalStateException on flip!
        controller.setHostHorizSpeedMps(0.0);
        for (int i = 0; i < 6; i++) {
            controller.stepFrame(f++, cam, mask, ds);
        }
        assertTrue(
                controller.cache().auditInvariants(mask, ds).isClean(),
                "Cache invariants must stay clean after aborted empty-parent pre-upload batch");
    }

    @Test
    void mixedShiftFillMissingSubCellsPartialFailureRollsBackWithoutPermanentMixedLod() {
        PyramidDataSource baseDs = fullColumnDataSource();
        // Restrict terrain to sub-column (sx=0..3, sz=16..19) inside L3(3, 0, 0, 16) (sy=0..7) so
        // fillMissingSubCells(L3) emits new L2(ny=1, gRoot=L3) + its L1s alongside lockstep split
        // L1s of already-resident L2(ny=0, gRoot=L2(ny=0)).
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx0 = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sx1 = sx0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sy0 = PackedNodeKey.originSectionY(canonicalNodeKey);
                        int sy1 = sy0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        int sz0 = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        int sz1 = sz0 + PackedNodeKey.extentSections(canonicalNodeKey);
                        return sx1 > 0
                                && sx0 < 4
                                && sy1 > 0
                                && sy0 < 8
                                && sz1 > 16
                                && sz0 < 20
                                && baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier != ResidencyTier.L1_1M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                        return 8;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return 1L;
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        mask.setSectionState(0, 4, 16, true, false); // L2(ny=1) is PARTIAL

        long l3Tiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 16), ResidencyTier.SUPER);
        long l2ZeroTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 16), ResidencyTier.SUPER);
        long l2OneTiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 16), ResidencyTier.SUPER);

        InMemoryHorizonArenaOracle backing = newArena();
        boolean[] injectL2ZeroChildFail = {true};
        boolean[] sawInjected = {false};
        HorizonArenaPort faultPort =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        if (injectL2ZeroChildFail[0] && !delta.uploads().isEmpty()) {
                            int n = delta.uploads().size();
                            int failIdx = -1;
                            for (int i = 0; i < n; i++) {
                                UploadTicket ut = delta.uploads().get(i);
                                long c = PackedNodeKey.stripTier(ut.tieredNodeKey());
                                if (ut.nodeShift() == 0
                                        && PackedNodeKey.originSectionY(c) >= 0
                                        && PackedNodeKey.originSectionY(c) < 4) {
                                    failIdx = i;
                                    break;
                                }
                            }
                            if (failIdx >= 0) {
                                byte[] outcomes = new byte[n];
                                List<UploadTicket> okUploads = new ArrayList<>(n - 1);
                                for (int i = 0; i < n; i++) {
                                    if (i == failIdx) {
                                        outcomes[i] = ApplyResult.OUTCOME_MISSING_LRU;
                                    } else {
                                        outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                        okUploads.add(delta.uploads().get(i));
                                    }
                                }
                                backing.applyDelta(
                                        new CutSetDelta(
                                                delta.frameIndex(),
                                                delta.worldEpoch(),
                                                okUploads,
                                                delta.hideKeys(),
                                                delta.unhideKeys(),
                                                delta.retireKeys()));
                                injectL2ZeroChildFail[0] = false;
                                sawInjected[0] = true;
                                return new ApplyResult(
                                        n - 1,
                                        delta.hideKeys().length,
                                        delta.unhideKeys().length,
                                        delta.retireKeys().length,
                                        0,
                                        outcomes,
                                        n);
                            }
                        }
                        return backing.applyDelta(delta);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return backing.snapshotPressure(frameIndex);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return backing.drainQuarantine(completedFrameIndex);
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {
                        backing.resetForEpoch(newWorldEpoch);
                    }
                };
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(faultPort);
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);

        // Pre-populate L3(DORMANT_HIDDEN, hadL0SkippedChild=true) + resident ACTIVE L2(ny=0).
        UploadTicket l3Ticket = ticket(l3Tiered, 3, 3);
        UploadTicket l2ZeroTicket = ticket(l2ZeroTiered, 2, 2);
        backing.applyDelta(
                new CutSetDelta(
                        1L,
                        0L,
                        List.of(l3Ticket, l2ZeroTicket),
                        new long[] {l3Tiered},
                        new long[0],
                        new long[0]));
        controller
                .cache()
                .registerResident(
                        l3Ticket,
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        controller.cache().setHadL0SkippedChild(l3Tiered, true);
        controller
                .cache()
                .registerResident(
                        l2ZeroTicket,
                        l3Tiered,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);

        // Camera far enough that L2 is desired outside L0 (so Frame F+1 would unhide L2(ny=0) as
        // ACTIVE L2 if L2(ny=1) committed without rolling back!).
        LodDesiredField.CameraFieldInput cam = cameraAt(32.0, 90.0, 560.0, 4, 48, 3);
        controller.stepFrame(2L, cam, mask, ds);
        assertTrue(
                sawInjected[0],
                "Expected fillMissingSubCells to emit lockstep L1 child for resident L2(ny=0)");
        assertFalse(
                controller.cache().isResident(l2OneTiered),
                "New L2(ny=1) under L3(ny=0) MUST roll back atomically when lockstep sibling"
                        + " L2(ny=0) hits OUTCOME_MISSING_LRU");

        // Frame F+1: normal step must NOT leave mixed ACTIVE L2(ny=0) alongside ACTIVE L1(ny=1).
        controller.stepFrame(3L, cam, mask, ds);
        assertTrue(
                controller.cache().auditInvariants(mask, ds).isClean(),
                "Cache invariants must remain clean on Frame F+1");
        boolean hasActiveL2InCol = false;
        boolean hasActiveL1InCol = false;
        for (PyramidResidencyCache.NodeSnapshot snap :
                controller.cache().inspectAllResidentNodes()) {
            if (snap.state() != PyramidResidencyCache.NodeResidencyState.ACTIVE) {
                continue;
            }
            long c = PackedNodeKey.stripTier(snap.tieredNodeKey());
            int sx = PackedNodeKey.originSectionX(c);
            int sz = PackedNodeKey.originSectionZ(c);
            if (sx >= 0 && sx < 4 && sz >= 16 && sz < 20) {
                if (snap.lodLevel() == 2) {
                    hasActiveL2InCol = true;
                } else if (snap.lodLevel() == 1) {
                    hasActiveL1InCol = true;
                }
            }
        }
        assertFalse(
                hasActiveL2InCol && hasActiveL1InCol,
                "Mixed-shift rollback failure must NEVER leave permanent mixed ACTIVE L2 + L1 in"
                        + " sub-column (0..3, 16..19)");

        // Reverse direction unit check: L3 failure must also propagate to resident L2(ny=0).
        PrimitiveLongLongMap parentMap = new PrimitiveLongLongMap(8);
        long l1UnderL2One =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 5, 16), ResidencyTier.L1_2M);
        long l1UnderL2Zero =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 1, 16), ResidencyTier.L1_2M);
        parentMap.put(l2OneTiered, l3Tiered);
        parentMap.put(l1UnderL2One, l2OneTiered);
        parentMap.put(l1UnderL2Zero, l2ZeroTiered);
        PrimitiveLongHashSet failedGroups = new PrimitiveLongHashSet(4);
        failedGroups.add(l3Tiered);
        PrimitiveLongHashSet capFailed = new PrimitiveLongHashSet(4);
        List<CutSetMaskSolver.PlannedUpload> planned =
                List.of(
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l2OneTiered, 2, 2),
                                l3Tiered,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l1UnderL2One, 1, 0),
                                l2OneTiered,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l1UnderL2Zero, 1, 0),
                                l2ZeroTiered,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                true));
        List<CutSetMaskSolver.PlannedHide> hides =
                List.of(
                        new CutSetMaskSolver.PlannedHide(
                                l2ZeroTiered, false, true, true, true, true));
        StagedAtomicColumnUploader.propagateColumnFailures(
                List.of(), planned, List.of(), hides, parentMap, failedGroups, capFailed);
        assertTrue(
                failedGroups.contains(l2ZeroTiered),
                "Failure on L2(ny=1) under L3 MUST propagate down to lockstep sibling L2(ny=0)");
    }

    @Test
    void stagedEmptyActiveKeyPromotedToDormantHiddenIsEvictedFromStagedEmptyKeys() {
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long colKey = PackedNodeKey.columnKey(2, 0, 0);
        long l2A = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 0), ResidencyTier.SUPER);
        long l2B = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 1), ResidencyTier.SUPER);
        long l1UnderA0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 0), ResidencyTier.L1_2M);
        long l1UnderA1 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 1, 0, 0), ResidencyTier.L1_2M);

        CutSetMaskSolver.PlannedUpload activeA =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l2A, 2, 2),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload activeB =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l2B, 2, 2),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);

        List<UploadTicket> outU = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> outP = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> outSC = new ArrayList<>();
        PrimitiveLongHashSet upSet = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet hideSet = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet unhideSet = new PrimitiveLongHashSet(8);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);

        // Batch 1: L2_A is pre-uploaded as ACTIVE and returns OUTCOME_EMPTY_SHED -> stagedEmptyKeys
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        true,
                        colKey,
                        1L,
                        1,
                        List.of(activeA, activeB),
                        null,
                        null,
                        outU,
                        outP,
                        outSC,
                        upSet,
                        hideSet,
                        unhideSet,
                        retireSet,
                        null));
        uploader.recordStagedEmpty(l2A);

        // Batch 2 (resume): mid-staging L0 arrives inside L2_A, promoting L2_A to DORMANT_HIDDEN
        // parent of L1 children. L2_A MUST be evicted from stagedEmptyKeys rather than skipped
        // silently while committing its L1 children.
        CutSetMaskSolver.PlannedUpload dormantA =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l2A, 2, 2),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload child0 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1UnderA0, 1, 0),
                        l2A,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload child1 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1UnderA1, 1, 0),
                        l2A,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);

        // Sub-case 1: another staged batch (cap=1) must re-emit dormantA as preUploadOnly so
        // NestedMonotoneResidencyController catches OUTCOME_EMPTY_SHED and aborts.
        outU.clear();
        outP.clear();
        outSC.clear();
        upSet.clear();
        hideSet.clear();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        true,
                        colKey,
                        2L,
                        1,
                        List.of(dormantA, child0, child1),
                        null,
                        null,
                        outU,
                        outP,
                        outSC,
                        upSet,
                        hideSet,
                        unhideSet,
                        retireSet,
                        null));
        assertTrue(
                upSet.contains(l2A),
                "DORMANT_HIDDEN parent previously in stagedEmptyKeys must be re-emitted on resume");

        // Sub-case 2: COMMIT_NOW (cap=16) must also emit dormantA rather than skipping it.
        uploader.recordStagedEmpty(l2A);
        outU.clear();
        outP.clear();
        outSC.clear();
        upSet.clear();
        hideSet.clear();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.COMMIT_NOW,
                uploader.planOrStageColumn(
                        true,
                        colKey,
                        3L,
                        16,
                        List.of(dormantA, child0, child1),
                        null,
                        null,
                        outU,
                        outP,
                        outSC,
                        upSet,
                        hideSet,
                        unhideSet,
                        retireSet,
                        null));
        assertTrue(
                upSet.contains(l2A),
                "DORMANT_HIDDEN parent previously in stagedEmptyKeys must be emitted on"
                        + " COMMIT_NOW so children never register under a missing parent");
    }

    @Test
    void propagateColumnFailuresConvergesReverseOrderedL4L3L2Chain() {
        long l4Root = PackedNodeKey.withTier(PackedNodeKey.pack(4, 0, 0, 0), ResidencyTier.SUPER);
        long l3Q0Ny0 = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 0, 0), ResidencyTier.SUPER);
        long l3Q0Ny1 = PackedNodeKey.withTier(PackedNodeKey.pack(3, 0, 0, 1), ResidencyTier.SUPER);
        long l3Q1Ny0 = PackedNodeKey.withTier(PackedNodeKey.pack(3, 1, 0, 0), ResidencyTier.SUPER);
        long l3Q1Ny1 = PackedNodeKey.withTier(PackedNodeKey.pack(3, 1, 0, 1), ResidencyTier.SUPER);
        long l2Q0Old = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 0), ResidencyTier.SUPER);
        long l2Q0New = PackedNodeKey.withTier(PackedNodeKey.pack(2, 0, 0, 1), ResidencyTier.SUPER);
        long l2Q1Old = PackedNodeKey.withTier(PackedNodeKey.pack(2, 2, 0, 0), ResidencyTier.SUPER);
        long l2Q1New = PackedNodeKey.withTier(PackedNodeKey.pack(2, 2, 0, 1), ResidencyTier.SUPER);
        long l1Q0Old =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 0, 0, 0), ResidencyTier.L1_2M);
        long l1Q1Old =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(0, 8, 0, 0), ResidencyTier.L1_2M);

        PrimitiveLongLongMap parentMap = new PrimitiveLongLongMap(16);
        parentMap.put(l3Q0Ny1, l4Root);
        parentMap.put(l3Q1Ny1, l4Root);
        parentMap.put(l2Q0New, l3Q0Ny0);
        parentMap.put(l2Q1New, l3Q1Ny0);
        parentMap.put(l1Q0Old, l2Q0Old);
        parentMap.put(l1Q1Old, l2Q1Old);

        // Deliberately reverse-ordered list requiring >2 fixpoint passes to propagate
        // L2_Q1 -> L3_Q1 -> L4 -> L3_Q0 -> L2_Q0.
        List<CutSetMaskSolver.PlannedUpload> planned =
                List.of(
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l1Q0Old, 1, 0),
                                l2Q0Old,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l2Q0New, 2, 2),
                                l3Q0Ny0,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l3Q0Ny1, 3, 3),
                                l4Root,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l3Q1Ny1, 3, 3),
                                l4Root,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l2Q1New, 2, 2),
                                l3Q1Ny0,
                                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                                false,
                                false,
                                true),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l1Q1Old, 1, 0),
                                l2Q1Old,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                true));

        PrimitiveLongHashSet failedGroups = new PrimitiveLongHashSet(8);
        failedGroups.add(l2Q1Old);
        PrimitiveLongHashSet capFailed = new PrimitiveLongHashSet(8);
        capFailed.add(l2Q1Old);

        StagedAtomicColumnUploader.propagateColumnFailures(
                List.of(), planned, List.of(), List.of(), parentMap, failedGroups, capFailed);

        assertTrue(failedGroups.contains(l3Q1Ny0), "Hop 1: L3_Q1 must fail");
        assertTrue(failedGroups.contains(l4Root), "Hop 2: L4 root must fail");
        assertTrue(failedGroups.contains(l3Q0Ny0), "Hop 3: L3_Q0 must fail");
        assertTrue(
                failedGroups.contains(l2Q0Old),
                "Hop 4: reverse-ordered L4->L3->L2 fixpoint MUST propagate failure to L2_Q0");
        assertTrue(
                capFailed.contains(l2Q0Old),
                "Capacity failure must also reach L2_Q0 across full reverse-ordered L4 chain");
    }

    @Test
    void derivedToNativeUpgradeIsColumnAtomicAcrossVerticalSlicesUnderFrameCap() {
        PyramidResidencyCache cache = new PyramidResidencyCache();
        for (int sx = 0; sx < 3; sx++) {
            for (int sy = 0; sy < 4; sy++) {
                long canon = PackedNodeKey.packLod0(sx, sy, 0);
                long tk = PackedNodeKey.withTier(canon, ResidencyTier.L1_2M);
                cache.registerResident(
                        new UploadTicket(tk, 2, 0, false, true, false, 64, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
            }
        }
        // Columns sx=0 and sx=1 have all 4 vertical slices native-ready; sx=2 has sy=0 still
        // pending async load while sy=1..3 are ready.
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                        return !(sx == 2 && sy == 0);
                    }

                    @Override
                    public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
                        return PackedNodeKey.originSectionX(canonicalNodeKey) == 2
                                && PackedNodeKey.originSectionY(canonicalNodeKey) == 0;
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
                        return 64;
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return 0;
                    }

                    @Override
                    public dev.voxelc.lod.VclodV5Codec.PageNodeEntry cachedParentEntry(
                            long canonicalParentKey) {
                        return null;
                    }
                };
        List<UploadTicket> uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> planned = new ArrayList<>();
        boolean[] pending = {false};
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                2L,
                cache,
                ds,
                2,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                new ArrayList<>(),
                uploads,
                planned,
                pending);

        int[] counts = new int[3];
        for (UploadTicket ut : uploads) {
            counts[PackedNodeKey.originSectionX(PackedNodeKey.stripTier(ut.tieredNodeKey()))]++;
        }
        assertEquals(
                0,
                counts[2],
                "Column sx=2 with pending sy=0 must NOT partially upgrade sy=1..3 into mixed LODs");
        for (int sx = 0; sx < 2; sx++) {
            assertTrue(
                    counts[sx] == 0 || counts[sx] == 4,
                    "Column sx="
                            + sx
                            + " must upgrade all 4 vertical slices atomically (got "
                            + counts[sx]
                            + ")");
        }
        assertTrue(
                counts[0] == 4 || counts[1] == 4,
                "First ready column must commit all 4 slices without starving under cap=2");
        assertTrue(pending[0], "Deferred ready column and pending column must flag pendingWork");
    }

    @Test
    void multiBatchStagedDerivedWithMidStageNativeArrivalNeverMixesColumnLods() {
        PyramidDataSource baseDs = fullColumnDataSource();
        boolean[] nativeL1Available = {false};
        long[] dataRev = {1L};
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.L1_1M) {
                            return false;
                        }
                        if (PackedNodeKey.nodeShift(canonicalNodeKey) == 0) {
                            return nativeL1Available[0]
                                    && baseDs.hasNodeData(canonicalNodeKey, tier);
                        }
                        return baseDs.hasNodeData(canonicalNodeKey, tier);
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return baseDs.deltaXzU8(canonicalNodeKey);
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return baseDs.deltaYU8(canonicalNodeKey);
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return baseDs.estimatedVoxelQuads(canonicalNodeKey, tier);
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return baseDs.estimatedGeneralQuads(canonicalNodeKey, tier);
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }

                    @Override
                    public long dataRevision() {
                        return dataRev[0];
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(newArena());
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, ds);
        }
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        controller.setHostHorizSpeedMps(15.0);
        controller.setFrameSolveBudgetNanos(
                CutSetSolverPacingState.MAX_SHARED_WARM_SOLVE_BUDGET_NANOS, false);
        controller.setCruiseSolverPhase(
                CutSetSolverPacingState.CruiseSolverPhase.REFINE_AND_RETENTION);
        for (int i = 0; i < 48 && !controller.pacingState().stagedUploader.hasActiveStage(); i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
        }
        assertTrue(controller.pacingState().stagedUploader.hasActiveStage());

        // Native L1 arrives AFTER Batch 1 pre-upload while 2+ more staged pre-upload batches
        // remain (reproduces exact 3-batch freecam-explore stop01/stop02 mixedLodCols=15/1!).
        nativeL1Available[0] = true;
        dataRev[0] = 2L;
        for (int i = 0; i < 16; i++) {
            controller.stepFrame(f++, refineCam, mask, ds);
            assertNoMixedActiveMacroColumns(controller.cache());
        }
    }

    @Test
    void midLoopAsyncLod1LoadDuringRefineNeverEmitsMixedLodColumn() {
        PyramidDataSource baseDs = fullColumnDataSource();
        boolean[] refineStarted = {false};
        int[] l1Probes = {0};
        PyramidDataSource racyDs =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.L1_1M) {
                            return false;
                        }
                        if (PackedNodeKey.nodeShift(canonicalNodeKey) == 0) {
                            // Simulates IO thread flipping isLod1RegionLoadedInRam mid-loop!
                            return refineStarted[0]
                                    && PackedNodeKey.originSectionY(canonicalNodeKey) >= 1
                                    && baseDs.hasNodeData(canonicalNodeKey, tier);
                        }
                        return baseDs.hasNodeData(canonicalNodeKey, tier);
                    }

                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return baseDs.hasNonEmptyTerrainInBounds(canonicalNodeKey);
                    }

                    @Override
                    public int deltaXzU8(long canonicalNodeKey) {
                        return baseDs.deltaXzU8(canonicalNodeKey);
                    }

                    @Override
                    public int deltaYU8(long canonicalNodeKey) {
                        return baseDs.deltaYU8(canonicalNodeKey);
                    }

                    @Override
                    public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return baseDs.estimatedVoxelQuads(canonicalNodeKey, tier);
                    }

                    @Override
                    public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
                        return baseDs.estimatedGeneralQuads(canonicalNodeKey, tier);
                    }

                    @Override
                    public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }
                };
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(newArena());
        controller.pacingState().setSoftNonUrgentBudgetNanos(0L);
        LodDesiredField.CameraFieldInput initCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, -80.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 28, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        long f = 1L;
        for (int i = 0; i < 32; i++) {
            controller.stepFrame(f++, initCam, mask, racyDs);
        }
        LodDesiredField.CameraFieldInput refineCam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 120.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 14, false,
                        1.0f, 12.0f, 2, -4, 7, false);
        refineStarted[0] = true;
        for (int i = 0; i < 8; i++) {
            controller.stepFrame(f++, refineCam, mask, racyDs);
            assertNoMixedActiveMacroColumns(controller.cache());
        }
    }

    @Test
    void
            derivedToNativeCowReplaceEmptyGeometryRetiresObsoleteDerivedSliceInsteadOfMixingColumnLods() {
        PyramidDataSource baseDs = fullColumnDataSource();
        long l2Tiered =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);

        java.util.Set<Long> retiredInArena = new java.util.HashSet<>();
        HorizonArenaPort selectiveEmptyArena =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        for (long rk : delta.retireKeys()) {
                            retiredInArena.add(rk);
                        }
                        byte[] outcomes = new byte[delta.uploads().size()];
                        int uploaded = 0;
                        for (int i = 0; i < delta.uploads().size(); i++) {
                            UploadTicket ut = delta.uploads().get(i);
                            if (ut.replacesExistingSlot() && ut.tieredNodeKey() == l1Sy1) {
                                outcomes[i] = ApplyResult.OUTCOME_EMPTY_GEOMETRY;
                            } else {
                                outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                                uploaded++;
                            }
                        }
                        return new ApplyResult(
                                uploaded,
                                delta.hideKeys().length,
                                delta.unhideKeys().length,
                                delta.retireKeys().length,
                                0,
                                outcomes,
                                outcomes.length);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return new ArenaPressureSnapshot(
                                frameIndex,
                                0,
                                100_000,
                                0,
                                100_000,
                                10,
                                4_096,
                                0,
                                100_000,
                                0,
                                100_000,
                                0,
                                0,
                                0,
                                0,
                                0.2);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return 0;
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {}
                };

        NestedMonotoneResidencyController controller =
                new NestedMonotoneResidencyController(selectiveEmptyArena);
        PyramidResidencyCache cache = controller.cache();
        cache.registerResident(
                ticket(l2Tiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Sy0, 2, 0, false, true, false, 8, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        cache.registerResident(
                new UploadTicket(l1Sy1, 2, 0, false, true, false, 8, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 192.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 24, false,
                        1.0f, 12.0f, 2, 0, 3, false);
        controller.stepFrame(2L, cam, mask, baseDs);

        assertFalse(
                cache.isResident(l1Sy1),
                "Obsolete DERIVED slice returning OUTCOME_EMPTY_GEOMETRY on COW native upgrade"
                        + " must be retired from cache");
        assertTrue(
                retiredInArena.contains(l1Sy1),
                "Obsolete DERIVED slice returning OUTCOME_EMPTY_GEOMETRY on COW native upgrade"
                        + " must be retired from GPU arena");
        assertNoMixedActiveMacroColumns(cache);
    }

    @Test
    void multiBatchStagedNativeL2RefinementPreservesNativeFlagAcrossBatches() {
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long l2Ny1 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 4, 16), ResidencyTier.SUPER);
        long l2Ny0 =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 16), ResidencyTier.SUPER);
        long l3Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(3, 0, 0, 16), ResidencyTier.SUPER);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l2Ny1);

        List<CutSetMaskSolver.PlannedUpload> groupPlanned =
                List.of(
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l2Ny1, 2, 2),
                                l3Parent,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false),
                        new CutSetMaskSolver.PlannedUpload(
                                ticket(l2Ny0, 2, 2),
                                l3Parent,
                                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                                false,
                                false,
                                false));

        List<UploadTicket> batch1Uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> batch1Planned = new ArrayList<>();
        StagedAtomicColumnUploader.StageDecision d1 =
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        groupPlanned,
                        null,
                        null,
                        batch1Uploads,
                        batch1Planned,
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null);
        assertEquals(StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED, d1);
        assertEquals(1, batch1Uploads.size());
        uploader.recordStagedUploaded(l2Ny1, false, 2);

        List<UploadTicket> batch2Uploads = new ArrayList<>();
        List<CutSetMaskSolver.PlannedUpload> batch2Planned = new ArrayList<>();
        StagedAtomicColumnUploader.StageDecision d2 =
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        2L,
                        1,
                        groupPlanned,
                        null,
                        null,
                        batch2Uploads,
                        batch2Planned,
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null);
        assertEquals(StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED, d2);
        assertEquals(1, batch2Uploads.size());
        assertFalse(
                batch2Uploads.get(0).derivedChild(),
                "Batch 2 native L2 sibling must NOT be rewritten into derivedChild=true when Batch"
                        + " 1 staged native L2 at the same lodLevel=2");
        assertEquals(2, batch2Uploads.get(0).lodLevel());
    }

    @Test
    void planOrStageColumnAbortOnDerivedRegressionNeverRetiresLiveResidentSlot() {
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        PyramidResidencyCache cache = new PyramidResidencyCache();
        long l2Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l1Sy0);

        CutSetMaskSolver.PlannedUpload nativeSy0 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1Sy0, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload nativeSy1 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1Sy1, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        List.of(nativeSy0, nativeSy1),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        cache));
        uploader.recordStagedUploaded(l1Sy0, false, 1);

        // Simulate l1Sy0 becoming live resident in cache before Batch 2 triggers derived abort.
        cache.registerResident(
                ticket(l1Sy0, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);

        CutSetMaskSolver.PlannedUpload derivedSy1 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(l1Sy1, 2, 0, false, true, false, 8, 0, 2L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.SKIP_BUSY,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        2L,
                        1,
                        List.of(nativeSy0, derivedSy1),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        retireSet,
                        cache));
        assertFalse(
                retireSet.contains(l1Sy0),
                "Aborting staged column on NATIVE->DERIVED regression must NEVER retire an"
                        + " already-resident live node in cache");
    }

    @Test
    void derivedIntermediateSuperNodeWithLiveChildrenIsNeverRetiredByUpgradeOrEmptyCow() {
        long l2Derived =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l1Child =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);

        // Subcase A: CutSetCowReplacementPlanner must never retire a DORMANT_HIDDEN derived
        // super-node that still owns live children (childCount > 0).
        PyramidResidencyCache cacheA = new PyramidResidencyCache();
        cacheA.registerResident(
                new UploadTicket(l2Derived, 3, 2, false, true, false, 8, 0, 1L),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cacheA.registerResident(
                ticket(l1Child, 1, 0),
                l2Derived,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource emptyL2Ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        return false;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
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
                        return 0;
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
        PrimitiveLongHashSet retireA = new PrimitiveLongHashSet(8);
        CutSetCowReplacementPlanner.upgradeDerivedNodesToNative(
                2L,
                cacheA,
                emptyL2Ds,
                64,
                retireA,
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new boolean[] {false});
        assertFalse(
                retireA.contains(l2Derived),
                "DORMANT_HIDDEN derived super-node with childCount > 0 must NEVER be retired by"
                        + " upgradeDerivedNodesToNative");

        // Subcase B: NestedMonotoneResidencyController must never retire a DORMANT_HIDDEN derived
        // super-node with live children when COW native upgrade returns OUTCOME_EMPTY_SHED.
        int[] emptyShedCowObserved = {0};
        HorizonArenaPort emptyShedArena =
                new HorizonArenaPort() {
                    @Override
                    public ApplyResult applyDelta(CutSetDelta delta) {
                        byte[] outcomes = new byte[delta.uploads().size()];
                        for (int i = 0; i < delta.uploads().size(); i++) {
                            if (delta.uploads().get(i).replacesExistingSlot()) {
                                outcomes[i] = ApplyResult.OUTCOME_EMPTY_SHED;
                                emptyShedCowObserved[0]++;
                            } else {
                                outcomes[i] = ApplyResult.OUTCOME_UPLOADED;
                            }
                        }
                        return new ApplyResult(
                                0,
                                delta.hideKeys().length,
                                delta.unhideKeys().length,
                                delta.retireKeys().length,
                                0,
                                outcomes,
                                outcomes.length);
                    }

                    @Override
                    public ArenaPressureSnapshot snapshotPressure(long frameIndex) {
                        return new ArenaPressureSnapshot(
                                frameIndex,
                                0,
                                100_000,
                                0,
                                100_000,
                                10,
                                4_096,
                                0,
                                100_000,
                                0,
                                100_000,
                                0,
                                0,
                                0,
                                0,
                                0.2);
                    }

                    @Override
                    public int drainQuarantine(long completedFrameIndex) {
                        return 0;
                    }

                    @Override
                    public void resetForEpoch(long newWorldEpoch) {}
                };
        NestedMonotoneResidencyController ctrlB =
                new NestedMonotoneResidencyController(emptyShedArena);
        ctrlB.cache()
                .registerResident(
                        new UploadTicket(l2Derived, 3, 2, false, true, false, 8, 0, 1L),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                        false,
                        false);
        ctrlB.cache()
                .registerResident(
                        ticket(l1Child, 1, 0),
                        l2Derived,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 192.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 24, false,
                        1.0f, 12.0f, 2, 0, 3, false);
        ctrlB.stepFrame(2L, cam, mask, fullColumnDataSource());
        assertTrue(
                emptyShedCowObserved[0] > 0,
                "Subcase B must actually exercise a COW replace returning OUTCOME_EMPTY_SHED");
        assertTrue(
                ctrlB.cache().isResident(l2Derived),
                "DORMANT_HIDDEN derived super-node with childCount > 0 must NOT be retired on"
                        + " OUTCOME_EMPTY_SHED COW replace");
        assertEquals(
                0,
                ctrlB.cache().auditInvariants(mask, fullColumnDataSource()).orphanedChildCount(),
                "Live child under DORMANT_HIDDEN derived super-node must never be orphaned");
    }

    @Test
    void commitNowOrphanCleanupNeverRetiresLiveResidentSlotAndRootStageGatesPriorityHandoff() {
        // Subcase A ([R10-B1]): On COMMIT_NOW atomic flip, a previously staged key that became
        // live in cache mid-staging (and moved from groupPlanned to PlannedReparent) must NEVER be
        // added to retireSet.
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long l2Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l2Parent);
        CutSetMaskSolver.PlannedUpload puSy0 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1Sy0, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload puSy1 =
                new CutSetMaskSolver.PlannedUpload(
                        ticket(l1Sy1, 1, 0),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        PyramidResidencyCache cache = new PyramidResidencyCache();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        true,
                        colKey,
                        1L,
                        1,
                        List.of(puSy0, puSy1),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        cache));
        uploader.recordStagedUploaded(l1Sy0, false, 1);
        uploader.recordStagedUploaded(l1Sy1, false, 1);

        // Mid-staging: l1Sy0 becomes live in cache (so next frame's groupPlanned omits l1Sy0 and
        // reparents it instead).
        cache.registerResident(
                ticket(l1Sy0, 1, 0),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PrimitiveLongHashSet retireSet = new PrimitiveLongHashSet(8);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.COMMIT_NOW,
                uploader.planOrStageColumn(
                        true,
                        colKey,
                        2L,
                        16,
                        List.of(puSy1),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        retireSet,
                        cache));
        assertFalse(
                retireSet.contains(l1Sy0),
                "COMMIT_NOW orphan cleanup must NEVER retire an already-resident live slot in"
                        + " cache");

        // Subcase B ([R10-B1] solver gate): While a root bootstrap stage is active (after
        // emitting Batch 1 with remaining > 0), admitPriorityHandoffLod1Roots must be deferred so
        // it cannot upload a standalone fallback L1 over an uncommitted staged root key.
        PyramidResidencyCache solverCache = new PyramidResidencyCache();
        CutSetSolverPacingState pacing = new CutSetSolverPacingState();
        pacing.setHostHorizSpeedMps(15.0);
        pacing.setSoftNonUrgentBudgetNanos(50_000_000L);
        pacing.setWarmStrictDeadlineEnabled(true);
        RootHorizonGridScanner scanner = new RootHorizonGridScanner();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        // L2 root (shift=2, nx=0, nz=3 => sx in 0..3, sz in 12..15): mark (0, 12) resident in L0
        // so root coverage is PARTIAL (forcing bootstrap split into 15*2+1 = 31 uploads > warm
        // cruise stage cap 20), leaving isRootStageActive()=true and remaining > 0 while column
        // (3, 15) was just removed from L0.
        mask.setSectionState(0, 0, 12, true, false);
        mask.setSectionState(3, 0, 15, true, false);
        mask.removeColumn(3, 15);
        LodDesiredField.CameraFieldInput cam1 =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 176.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 24, false,
                        1.0f, 12.0f, 2, 0, 3, false);
        LodDesiredField.CameraFieldInput cam2 = cam1;
        pacing.updateFrameMotion(1L, cam1);
        long rootCanon = PackedNodeKey.pack(2, 0, 3, 0);
        PyramidDataSource singleL2RootDs =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 2) {
                            return canonicalNodeKey == rootCanon;
                        }
                        if (shift == 0) {
                            int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                            int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                            return sx >= 0 && sx < 4 && sz >= 12 && sz < 16 && (sy == 0 || sy == 1);
                        }
                        return false;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        if (tier == ResidencyTier.SUPER) {
                            return canonicalNodeKey == rootCanon;
                        }
                        return tier == ResidencyTier.L1_2M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                };
        DualWatermarkPressureController.ControlDirective normalDir =
                new DualWatermarkPressureController.ControlDirective(
                        2L, false, false, false, 64, 0, true, false, 0.2, 0.2, 1.0);
        CutSetMaskSolver.SolvePlan plan =
                CutSetMaskSolver.solve(
                        2L,
                        1L,
                        solverCache,
                        cam2,
                        mask,
                        singleL2RootDs,
                        normalDir,
                        128,
                        3,
                        List.of(),
                        false,
                        scanner,
                        pacing);
        assertTrue(
                pacing.stagedUploader.isRootStageActive(),
                "Precondition: Frame 2 must activate multi-batch root staging");
        assertTrue(
                plan.plannedUploads().stream()
                        .noneMatch(pu ->
                                !pu.preUploadOnly()
                                        && pu.parentTieredKey() == PyramidResidencyCache.NO_PARENT
                                        && pu.ticket().nodeShift() == 0),
                "Active root stage must gate admitPriorityHandoffLod1Roots so it cannot emit"
                        + " standalone fallback L1 roots while root staging is in progress");
    }

    @Test
    void fillMissingSubCellsRejectsConflictWithUnhidingL1AndActiveFine1mSibling() {
        long l2Canon = PackedNodeKey.fromSection(2, 0, 0, 12);
        long l2Tiered = PackedNodeKey.withTier(l2Canon, ResidencyTier.SUPER);
        long l1Sy0 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long l1Sy0Fine =
                PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_1M);
        long l1Sy1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 2, 24, false, 1.0f,
                        12.0f, 2, 0, 3, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();

        // Subcase A: sy=0 is DERIVED L1_2M (lod=2, DORMANT_HIDDEN) scheduled in unhideSet this
        // frame; sy=1 has native L1 (lod=1). fillMissingSubCells must reject sy=1 to prevent
        // same-frame mixed ACTIVE lod=2 + lod=1.
        PyramidResidencyCache cacheA = new PyramidResidencyCache();
        cacheA.registerResident(
                ticket(l2Tiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cacheA.entry(l2Tiered).hadL0SkippedChild = true;
        cacheA.registerResident(
                new UploadTicket(l1Sy0, 2, 0, false, true, false, 8, 0, 1L),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                true);
        PyramidDataSource nativeSy1Only =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                        int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        return sx == 0 && sz == 12 && (sy == 0 || sy == 1);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.L1_2M
                                && PackedNodeKey.originSectionX(canonicalNodeKey) == 0
                                && PackedNodeKey.originSectionZ(canonicalNodeKey) == 12
                                && PackedNodeKey.originSectionY(canonicalNodeKey) == 1;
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
                };
        PrimitiveLongHashSet unhideA = new PrimitiveLongHashSet(4);
        unhideA.add(l1Sy0);
        List<UploadTicket> uploadsA = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cacheA.entry(l2Tiered),
                true,
                2L,
                cam,
                radii,
                cacheA,
                mask,
                nativeSy1Only,
                32,
                uploadsA,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                unhideA,
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});
        assertTrue(
                uploadsA.stream().noneMatch(u -> u.tieredNodeKey() == l1Sy1),
                "fillMissingSubCells must reject NATIVE L1 (lod=1) when sibling sy=0 DERIVED"
                        + " (lod=2) is scheduled in unhideSet on the same frame");

        // Subcase B: sy=0 has ACTIVE L1_1M (lod=1) with L1_2M DORMANT_HIDDEN; sy=1 lacks native
        // L1 so backfill would synthesize DERIVED L1_2M (lod=2). Must reject to prevent mixing
        // ACTIVE L1_1M (lod=1) with ACTIVE DERIVED L1_2M (lod=2).
        PyramidResidencyCache cacheB = new PyramidResidencyCache();
        cacheB.registerResident(
                ticket(l2Tiered, 2, 2),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cacheB.entry(l2Tiered).hadL0SkippedChild = true;
        cacheB.registerResident(
                ticket(l1Sy0, 1, 0),
                l2Tiered,
                PyramidResidencyCache.NodeResidencyState.DORMANT_HIDDEN,
                false,
                false);
        cacheB.registerResident(
                new UploadTicket(l1Sy0Fine, 1, 0, true, false, false, 16, 0, 1L),
                l1Sy0,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        PyramidDataSource baseDs = fullColumnDataSource();
        PyramidDataSource derivedSy1Only =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                        int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                        int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                        return sx == 0 && sz == 12 && (sy == 0 || sy == 1);
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.SUPER;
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
                        return rekeyedParentEntry(baseDs, canonicalParentKey);
                    }
                };
        List<UploadTicket> uploadsB = new ArrayList<>();
        CutSetUrgentSplitPlanner.fillMissingSubCells(
                cacheB.entry(l2Tiered),
                true,
                2L,
                cam,
                radii,
                cacheB,
                mask,
                derivedSy1Only,
                32,
                uploadsB,
                new ArrayList<>(),
                new ArrayList<>(),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new PrimitiveLongHashSet(8),
                new ArrayList<>(),
                new PrimitiveLongHashSet(8),
                new int[4],
                new boolean[] {false});
        assertTrue(
                uploadsB.stream().noneMatch(u -> u.tieredNodeKey() == l1Sy1),
                "fillMissingSubCells must reject DERIVED L1_2M (lod=2) when sibling sy=0 has"
                        + " ACTIVE L1_1M (lod=1)");
    }

    @Test
    void commitNowReconcilesDerivedToDerivedLodMismatchWithStagedVramLod() {
        // [R10-B3]: Batch 1 stages k1 & k2 as DERIVED from L3 (lod=3). Before 0-upload COMMIT_NOW,
        // L2 finishes loading so the fresh plan proposes k1 & k2 as DERIVED from L2 (lod=2).
        // COMMIT_NOW must preserve staged VRAM lod=3 in outStagedCommitUploads so CPU cache and
        // GPU VRAM never desync.
        StagedAtomicColumnUploader uploader = new StagedAtomicColumnUploader();
        long l2Parent =
                PackedNodeKey.withTier(PackedNodeKey.fromSection(2, 0, 0, 12), ResidencyTier.SUPER);
        long k1 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 0, 12), ResidencyTier.L1_2M);
        long k2 = PackedNodeKey.withTier(PackedNodeKey.packLod0(0, 1, 12), ResidencyTier.L1_2M);
        long colKey = StagedAtomicColumnUploader.horizontalGroupColumnKey(l2Parent);
        CutSetMaskSolver.PlannedUpload d3k1 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k1, 3, 0, false, true, false, 8, 0, 1L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload d3k2 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k2, 3, 0, false, true, false, 8, 0, 1L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.STAGED_BATCH_EMITTED,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        1L,
                        1,
                        List.of(d3k1, d3k2),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null));
        uploader.recordStagedUploaded(k1, true, 3);
        uploader.recordStagedUploaded(k2, true, 3);

        CutSetMaskSolver.PlannedUpload d2k1 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k1, 2, 0, false, true, false, 8, 0, 2L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        CutSetMaskSolver.PlannedUpload d2k2 =
                new CutSetMaskSolver.PlannedUpload(
                        new UploadTicket(k2, 2, 0, false, true, false, 8, 0, 2L),
                        l2Parent,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false,
                        false);
        List<CutSetMaskSolver.PlannedUpload> outStagedCommit = new ArrayList<>();
        assertEquals(
                StagedAtomicColumnUploader.StageDecision.COMMIT_NOW,
                uploader.planOrStageColumn(
                        false,
                        colKey,
                        2L,
                        16,
                        List.of(d2k1, d2k2),
                        null,
                        null,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        outStagedCommit,
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        new PrimitiveLongHashSet(8),
                        null));
        assertEquals(2, outStagedCommit.size());
        for (CutSetMaskSolver.PlannedUpload pu : outStagedCommit) {
            assertTrue(pu.ticket().derivedChild(), "Staged VRAM slot is derived");
            assertEquals(
                    3,
                    pu.ticket().lodLevel(),
                    "COMMIT_NOW must reconcile DERIVED(lod=2) plan back to actual staged VRAM"
                            + " lod=3");
        }
    }

    @Test
    void coarseSplitInR1TruncatedFallbackAdvancesResumeCursorInsteadOfLivelocking() {
        // Root cause of PartialPageRollup:731 flake: when pendingCoarseSplitInR1=true and the
        // warm 80us fallback scan truncates, sameInputs included !pendingCoarseSplitInR1 so
        // startColIdx reset to 0 on every subsequent frame forever instead of advancing
        // fallbackResumeColIndex.
        RootHorizonGridScanner scanner = new RootHorizonGridScanner();
        PyramidResidencyCache cache = new PyramidResidencyCache();
        ColumnEmptyMaskTable mask = new ColumnEmptyMaskTable();
        LodDesiredField.CameraFieldInput cam =
                new LodDesiredField.CameraFieldInput(
                        8.0, 96.0, 8.0, 0.0, 0.0, 1.0, 70.0f, 70.0f, 720, 3.0f, 4, 48, false, 1.0f,
                        12.0f, 4, 0, 1, false);
        LodDesiredField.BaselineRingRadii radii = LodDesiredField.solveBaselineRingRadii(cam);

        long l4Canon = PackedNodeKey.fromSection(4, 0, 0, 0);
        long l4Tiered = PackedNodeKey.withTier(l4Canon, ResidencyTier.SUPER);
        cache.registerResident(
                ticket(l4Tiered, 4, 4),
                PyramidResidencyCache.NO_PARENT,
                PyramidResidencyCache.NodeResidencyState.ACTIVE,
                false,
                false);
        // Simulate coarse super-node split inside R1 (increments coarseSuperSplitWriteSeq).
        cache.markHidden(l4Tiered, false);

        // Pre-populate 64 resident fallback L1 columns in page (-1, 0) so admittedColumns==0 while
        // colTotal==64 (> minColsBeforeTimeCap=24), forcing deterministic 1ns time-cap truncation.
        long missingPageCanon = PackedNodeKey.fromSection(4, -16, 0, 0);
        for (int sx = -8; sx < 0; sx++) {
            for (int sz = 0; sz < 8; sz++) {
                long l1Tk =
                        PackedNodeKey.withTier(
                                PackedNodeKey.packLod0(sx, 0, sz), ResidencyTier.L1_2M);
                cache.registerResident(
                        ticket(l1Tk, 1, 0),
                        PyramidResidencyCache.NO_PARENT,
                        PyramidResidencyCache.NodeResidencyState.ACTIVE,
                        false,
                        false);
            }
        }
        PyramidDataSource ds =
                new PyramidDataSource() {
                    @Override
                    public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
                        int shift = PackedNodeKey.nodeShift(canonicalNodeKey);
                        if (shift == 0) {
                            int sx = PackedNodeKey.originSectionX(canonicalNodeKey);
                            int sy = PackedNodeKey.originSectionY(canonicalNodeKey);
                            int sz = PackedNodeKey.originSectionZ(canonicalNodeKey);
                            return sy == 0 && sx >= -8 && sx < 0 && sz >= 0 && sz < 8;
                        }
                        return canonicalNodeKey == l4Canon;
                    }

                    @Override
                    public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
                        return tier == ResidencyTier.L1_2M
                                && hasNonEmptyTerrainInBounds(canonicalNodeKey);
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
                };

        // Prime scanner so scanCandidates runs appendRecentlySplitCoarseRootsWithinR1 ->
        // pendingCoarseSplitInR1 = true.
        List<RootHorizonGridScanner.RootCandidate> cands = new ArrayList<>();
        List<Long> missingR1 = new ArrayList<>();
        boolean[] pending = {false};
        scanner.scanCandidates(
                4,
                ResidencyTier.SUPER,
                16,
                cam,
                radii,
                mask,
                ds,
                false,
                cache,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                cands,
                missingR1,
                pending);
        scanner.finishRootAdmissionPass(true);
        // Second scan hits stationary skip -> calls appendRecentlySplitCoarseRootsWithinR1!
        cands.clear();
        missingR1.clear();
        scanner.scanCandidates(
                4,
                ResidencyTier.SUPER,
                16,
                cam,
                radii,
                mask,
                ds,
                false,
                cache,
                new PrimitiveLongHashSet(4),
                new PrimitiveLongHashSet(4),
                cands,
                missingR1,
                pending);
        if (!missingR1.contains(missingPageCanon)) {
            missingR1.add(missingPageCanon);
        }

        boolean settled = false;
        for (long f = 2L; f <= 16L; f++) {
            boolean[] fbPending = {false};
            scanner.admitBoundedFallbackLod1RootsPaced(
                    missingR1,
                    4,
                    f,
                    cam,
                    radii,
                    mask,
                    ds,
                    false,
                    cache,
                    64,
                    new ArrayList<>(),
                    new ArrayList<>(),
                    new PrimitiveLongHashSet(4),
                    new PrimitiveLongHashSet(4),
                    new PrimitiveLongHashSet(4),
                    fbPending,
                    1L);
            if (!fbPending[0]) {
                settled = true;
                break;
            }
        }
        assertTrue(
                settled,
                "Truncated fallback scan with pendingCoarseSplitInR1=true must advance"
                        + " fallbackResumeColIndex and settle within <= 16 frames instead of"
                        + " livelocking at startColIdx=0");
    }

    private static VclodV5Codec.PageNodeEntry rekeyedParentEntry(
            PyramidDataSource baseDs, long canonicalParentKey) {
        VclodV5Codec.PageNodeEntry t = baseDs.cachedParentEntry(canonicalParentKey);
        int sy0 = PackedNodeKey.originSectionY(canonicalParentKey);
        int ext = PackedNodeKey.extentSections(canonicalParentKey);
        return new VclodV5Codec.PageNodeEntry(
                canonicalParentKey,
                (byte) 2,
                (byte) 0x0F,
                (byte) 0xF0,
                (short) 0x7FFF,
                (short) (sy0 * 16),
                (short) ((sy0 + ext) * 16),
                t.packedVoxelQuads(),
                t.macroCards16(),
                t.localBiomePalette(),
                new byte[0],
                false,
                0,
                0);
    }

    private static void assertNoMixedActiveMacroColumns(PyramidResidencyCache cache) {
        PrimitiveLongLongMap lodByCol = new PrimitiveLongLongMap(64);
        java.util.Map<Long, String> infoByCol = new java.util.HashMap<>();
        for (PyramidResidencyCache.NodeSnapshot snap : cache.inspectAllResidentNodes()) {
            if (snap.state() != PyramidResidencyCache.NodeResidencyState.ACTIVE
                    || snap.lodLevel() <= 0) {
                continue;
            }
            long canon = PackedNodeKey.stripTier(snap.tieredNodeKey());
            int span = 1 << snap.nodeShift();
            int x0 = PackedNodeKey.originSectionX(canon);
            int y0 = PackedNodeKey.originSectionY(canon);
            int z0 = PackedNodeKey.originSectionZ(canon);
            String desc =
                    "tier="
                            + snap.tier()
                            + " shift="
                            + snap.nodeShift()
                            + " lod="
                            + snap.lodLevel()
                            + " derived="
                            + snap.derivedChild()
                            + " origin=("
                            + x0
                            + ","
                            + y0
                            + ","
                            + z0
                            + ")";
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long ck = PackedNodeKey.columnKey(0, x0 + dx, z0 + dz);
                    long prev = lodByCol.getOrDefault(ck, -1L);
                    if (prev >= 0L) {
                        assertEquals(
                                prev,
                                (long) snap.lodLevel(),
                                "Horizontal column ("
                                        + (x0 + dx)
                                        + ","
                                        + (z0 + dz)
                                        + ") mixed ACTIVE macro LODs: first=["
                                        + infoByCol.get(ck)
                                        + "] vs second=["
                                        + desc
                                        + "]");
                    } else {
                        lodByCol.put(ck, snap.lodLevel());
                        infoByCol.put(ck, desc);
                    }
                }
            }
        }
    }
}
