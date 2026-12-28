package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.lod.control.CutSetSolverPacingState.CruiseSolverPhase;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for 2-phase Stage-1 frame-pacing interleaving ({@link
 * Stage1CruiseInterleavePolicy}) and warm interleaved upload budget clamping in {@link
 * WorldStreamingStage1Coordinator}.
 */
final class Stage1CruiseInterleavePolicyTest {

    @Test
    void calmCruiseAlternatesEvenSnapshotsAndOddSolverWithoutStacking() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        for (long f = 0L; f < 20L; f++) {
            Stage1CruiseInterleavePolicy.PhasePlan plan =
                    policy.selectPhase(f, false, false, false, 0.40, 30.0, false, false, 12);
            if ((f & 1L) == 0L) {
                assertEquals(
                        Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                        plan,
                        "Even frame " + f);
                assertTrue(plan.runSnapshots());
                assertFalse(plan.runSolver());
                assertTrue(plan.interleaved());
            } else {
                assertEquals(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, plan, "Odd frame " + f);
                assertFalse(plan.runSnapshots());
                assertTrue(plan.runSolver());
                assertTrue(plan.interleaved());
            }
        }
    }

    @Test
    void criticalStatesBypassInterleaveImmediatelyToRunBoth() {
        // High-priority player block edits run immediately on frame 0 with BOTH phases.
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, false, false, false, 0.30, 0.0, true, false, 0));
        // High-speed flight (>= 38 m/s: 45 m/s Lane 4B and 90 m/s Leg D sprint) bypasses
        // interleaving.
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, false, false, false, 0.30, 38.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        1L, false, false, false, 0.30, 45.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, false, false, false, 0.30, 90.0, false, false, 0));
        // Post-teleport grace, initial bootstrap, streaming freeze, and VRAM pressure >= 0.75 all
        // run BOTH.
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, false, false, true, 0.30, 0.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, false, true, false, 0.30, 0.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L, true, false, false, 0.30, 0.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L,
                        false,
                        false,
                        false,
                        VmaRegionArena.PRESSURE_LOW_WATER,
                        0.0,
                        false,
                        false,
                        0));
    }

    @Test
    void
            chunkCrossingLatchesForNextOddSolverAndHighRetainedCountPrioritizesSolverWithAntiStarvationCap() {
        // Even frame on calm chunk crossing stays SNAPSHOT_ONLY (prevents back-to-back SOLVER_ONLY
        // spikes on f & f+1),
        // and latches movedChunk so the immediately following odd SOLVER_ONLY frame runs
        // COARSEN_AND_HANDOFF.
        Stage1CruiseInterleavePolicy latchPolicy = new Stage1CruiseInterleavePolicy();
        assertEquals(
                CruiseSolverPhase.COARSEN_AND_HANDOFF,
                latchPolicy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 0));
        // Next solver phase would normally be REFINE_AND_RETENTION; crossing on an even frame
        // latches COARSEN_AND_HANDOFF.
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                latchPolicy.selectPhase(2L, false, false, false, 0.30, 30.0, false, true, 0));
        Stage1CruiseInterleavePolicy.PhasePlan nextOdd =
                latchPolicy.selectPhase(3L, false, false, false, 0.30, 30.0, false, false, 0);
        assertEquals(Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, nextOdd);
        assertEquals(
                CruiseSolverPhase.COARSEN_AND_HANDOFF,
                latchPolicy.selectSolverPhase(nextOdd, false, 0));

        // Even frame with > 64 retained columns gives solver immediate ownership.
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY,
                Stage1CruiseInterleavePolicy.decidePhase(
                        2L, false, false, false, 0.30, 30.0, false, false, 65));

        // Consecutive high-retained solver overrides cap skipped snapshot frames at
        // MAX_CONSECUTIVE_SNAPSHOT_SKIPS.
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        for (int i = 0; i < Stage1CruiseInterleavePolicy.MAX_CONSECUTIVE_SNAPSHOT_SKIPS; i++) {
            assertEquals(
                    Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY,
                    policy.selectPhase(i * 2L, false, false, false, 0.30, 10.0, false, false, 65));
        }
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                policy.selectPhase(10L, false, false, false, 0.30, 10.0, false, false, 65),
                "Anti-starvation cap must yield a snapshot frame after consecutive solver-only overrides");
    }

    @Test
    void windowedSpeedTrackerSeparates30msCruiseFrom45msColdFlightAnd90msSprint() {
        // (1) 30 m/s e2a-live cruise with discrete 10 Hz 3.0 m steps at ~115 FPS (8.7 ms/frame):
        //     must NEVER trip >= 38 m/s bypass once settled!
        Stage1CruiseInterleavePolicy cruise = new Stage1CruiseInterleavePolicy();
        long nowNs = 1_000_000_000L;
        double z = 0.0;
        long nextStepNs = nowNs + 100_000_000L;
        for (int f = 0; f < 300; f++) {
            if (nowNs >= nextStepNs) {
                z += 3.0;
                nextStepNs += 100_000_000L;
            }
            double speed = cruise.updateHorizontalSpeed(0.0, z, nowNs);
            if (f >= 60) {
                assertTrue(
                        speed >= 25.0 && speed < Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                        "30 m/s 10 Hz cruise must stay below 38 m/s bypass; got "
                                + speed
                                + " at frame "
                                + f);
            }
            nowNs += 8_700_000L;
        }

        // (2) 45 m/s Lane 4B cold backward flight with 20 TPS 2.25 m ticks at ~300 FPS (3.33
        // ms/frame):
        //     once the 500 ms window fills (>= 160 frames = 533 ms), must stay >= 38 m/s on 100% of
        // frames!
        Stage1CruiseInterleavePolicy cold45 = new Stage1CruiseInterleavePolicy();
        nowNs = 1_000_000_000L;
        z = 0.0;
        nextStepNs = nowNs + 50_000_000L;
        for (int f = 0; f < 500; f++) {
            if (nowNs >= nextStepNs) {
                z -= 2.25;
                nextStepNs += 50_000_000L;
            }
            double speed = cold45.updateHorizontalSpeed(0.0, z, nowNs);
            if (f >= 160) {
                assertTrue(
                        speed >= Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                        "45 m/s 20 TPS flight must bypass interleaving (>= 38 m/s); got "
                                + speed
                                + " at frame "
                                + f);
            }
            nowNs += 3_333_333L;
        }

        // Stopping decays back below 38 m/s once the 500 ms window clears so calm/settled
        // interleaving resumes.
        for (int f = 0; f < 180; f++) {
            cold45.updateHorizontalSpeed(0.0, z, nowNs);
            nowNs += 3_333_333L;
        }
        assertTrue(
                cold45.horizontalSpeedBlocksPerSec()
                        < Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                "Settled camera must decay back below 38 m/s");

        // (3) 90 m/s Leg D sprint (9.0 m step) engages >= 38 m/s immediately on frame 0 and resets
        // cleanly on teleport!
        Stage1CruiseInterleavePolicy sprint90 = new Stage1CruiseInterleavePolicy();
        assertEquals(0.0, sprint90.updateHorizontalSpeed(0.0, 0.0, 1_000_000_000L));
        double firstSprintStep = sprint90.updateHorizontalSpeed(0.0, 9.0, 1_008_700_000L);
        assertTrue(
                firstSprintStep >= Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                "90 m/s 9.0 m sprint step must bypass interleaving immediately on frame 0");
        assertEquals(
                0.0,
                sprint90.updateHorizontalSpeed(500.0, 9.0, 1_017_400_000L),
                "Teleport >= 64 m must reset horizontal speed tracker cleanly");
    }

    @Test
    void interleavedUploadBudgetClampsTo120UsWhilePreservingNonInterleavedCaps() {
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_INTERLEAVE_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, false, true, 400_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, false, false, 400_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_TELEPORT_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, true, true, 400_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_BOOTSTRAP_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        true, false, true, 100_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_COLD_BURST_SNAP_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SnapshotBudgetNanos(
                        false, false, true, 1_500_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_COLD_BURST_UPLOAD_BUDGET_CAP_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1UploadBudgetNanos(
                        false, false, false, true, 1_500_000L));
        assertEquals(
                WorldStreamingStage1Coordinator.STAGE1_COLD_BURST_SOLVER_BUDGET_MAX_NANOS,
                WorldStreamingStage1Coordinator.resolveStage1SolverBudgetNanos(
                        false, false, true, 1_500_000L));
    }

    @Test
    void calmCruiseSolverSubPhaseSplitsChunkCrossingCoarsenAndNextTickRefineWithFullBypasses() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();

        // Steady calm SOLVER_ONLY ticks alternate COARSEN_AND_HANDOFF <-> REFINE_AND_RETENTION
        // cleanly.
        assertEquals(
                CruiseSolverPhase.COARSEN_AND_HANDOFF,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 12));
        assertEquals(
                CruiseSolverPhase.REFINE_AND_RETENTION,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 12));
        assertEquals(
                CruiseSolverPhase.COARSEN_AND_HANDOFF,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 12));

        // Chunk crossing triggers COARSEN_AND_HANDOFF first even when the next tick was scheduled
        // for refine,
        // and the VERY NEXT calm solver tick ALWAYS executes REFINE_AND_RETENTION (zero
        // starvation!).
        assertEquals(
                CruiseSolverPhase.COARSEN_AND_HANDOFF,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, true, 12));
        assertEquals(
                CruiseSolverPhase.REFINE_AND_RETENTION,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 12));

        // Pathological consecutive chunk-border oscillation yields REFINE_AND_RETENTION after
        // anti-starvation ceiling.
        for (int i = 0; i < Stage1CruiseInterleavePolicy.MAX_CONSECUTIVE_COARSEN_ONLY_TICKS; i++) {
            assertEquals(
                    CruiseSolverPhase.COARSEN_AND_HANDOFF,
                    policy.selectSolverPhase(
                            Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, true, 0));
        }
        assertEquals(
                CruiseSolverPhase.REFINE_AND_RETENTION,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, true, 0),
                "Repeated chunk-border oscillation must yield a REFINE_AND_RETENTION tick");

        // Non-interleaved RUN_BOTH (45 m/s, 90 m/s, teleport, bootstrap, pressure) and >64 retained
        // ALWAYS run FULL.
        assertEquals(
                CruiseSolverPhase.FULL,
                policy.selectSolverPhase(Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH, true, 0));
        assertEquals(
                CruiseSolverPhase.FULL,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH, false, 0));
        assertEquals(
                CruiseSolverPhase.FULL,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, true, 65));
        assertEquals(
                CruiseSolverPhase.FULL,
                policy.selectSolverPhase(
                        Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY, false, 65));

        // Retention sweep deferral: BOTH calm interleaved phases (COARSEN_AND_HANDOFF and
        // REFINE_AND_RETENTION)
        // defer retention sweeps & L0 mask pruning onto the alternating even SNAPSHOT_ONLY frame,
        // while
        // bypassEnvelope, retained > 64, max defer cap, and FULL ticks run immediately.
        assertTrue(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.COARSEN_AND_HANDOFF,
                        false,
                        true,
                        20,
                        12,
                        100_000L,
                        250_000L,
                        0,
                        4));
        assertTrue(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.REFINE_AND_RETENTION,
                        false,
                        false,
                        12,
                        12,
                        120_000L,
                        250_000L,
                        1,
                        4));
        assertFalse(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.COARSEN_AND_HANDOFF,
                        true,
                        true,
                        20,
                        12,
                        100_000L,
                        250_000L,
                        0,
                        4));
        assertFalse(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.REFINE_AND_RETENTION,
                        false,
                        false,
                        70,
                        65,
                        100_000L,
                        250_000L,
                        0,
                        4));
        assertFalse(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.REFINE_AND_RETENTION,
                        false,
                        false,
                        20,
                        12,
                        100_000L,
                        250_000L,
                        4,
                        4));
        assertFalse(
                Stage1CruiseInterleavePolicy.shouldDeferRetentionSweep(
                        CruiseSolverPhase.FULL, false, true, 20, 12, 400_000L, 250_000L, 0, 4));

        assertFalse(
                Stage1CruiseInterleavePolicy.shouldPruneL0MaskOnSolverFrame(
                        CruiseSolverPhase.COARSEN_AND_HANDOFF, 12));
        assertFalse(
                Stage1CruiseInterleavePolicy.shouldPruneL0MaskOnSolverFrame(
                        CruiseSolverPhase.REFINE_AND_RETENTION, 64));
        assertTrue(
                Stage1CruiseInterleavePolicy.shouldPruneL0MaskOnSolverFrame(
                        CruiseSolverPhase.REFINE_AND_RETENTION, 65));
        assertTrue(
                Stage1CruiseInterleavePolicy.shouldPruneL0MaskOnSolverFrame(
                        CruiseSolverPhase.FULL, 0));
    }

    @Test
    void coldStreamingBacklogForcesRunBothAndFullEvenAtZeroSpeedWhileWarmCruiseStaysInterleaved() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();

        // Cold RD=16 C2ME yawSweep / post-flight settle: horizSpeed == 0, terrainPendingCount > 512
        // -> RUN_BOTH + FULL!
        for (int pending :
                new int[] {
                    Stage1CruiseInterleavePolicy.COLD_TERRAIN_PENDING_BYPASS_THRESHOLD + 1, 14_937
                }) {
            Stage1CruiseInterleavePolicy.PhasePlan planEven =
                    policy.selectPhase(
                            0L, false, false, false, 0.40, 0.0, false, false, 0, pending, 0);
            Stage1CruiseInterleavePolicy.PhasePlan planOdd =
                    policy.selectPhase(
                            1L, false, false, false, 0.40, 0.0, false, false, 0, pending, 0);
            assertEquals(Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH, planEven);
            assertEquals(Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH, planOdd);
            assertEquals(CruiseSolverPhase.FULL, policy.selectSolverPhase(planEven, false, 0));
            assertEquals(CruiseSolverPhase.FULL, policy.selectSolverPhase(planOdd, false, 0));
        }

        // Cold horizon archive / near-ring backlog (> 16) at zero speed -> RUN_BOTH + FULL!
        for (int horizonBacklog :
                new int[] {
                    Stage1CruiseInterleavePolicy.COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD + 1, 64
                }) {
            Stage1CruiseInterleavePolicy.PhasePlan plan =
                    policy.selectPhase(
                            2L, false, false, false, 0.40, 0.0, false, false, 0, 0, horizonBacklog);
            assertEquals(Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH, plan);
            assertEquals(CruiseSolverPhase.FULL, policy.selectSolverPhase(plan, false, 0));
        }

        // Warm e2a-live seg1 cruise (30 m/s, terrainPending <= 512, horizonBacklog <= 16) remains
        // 100% interleaved!
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                Stage1CruiseInterleavePolicy.decidePhase(
                        0L,
                        false,
                        false,
                        false,
                        0.40,
                        30.0,
                        false,
                        false,
                        12,
                        Stage1CruiseInterleavePolicy.COLD_TERRAIN_PENDING_BYPASS_THRESHOLD,
                        Stage1CruiseInterleavePolicy.COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD));
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SOLVER_ONLY,
                Stage1CruiseInterleavePolicy.decidePhase(
                        1L, false, false, false, 0.40, 30.0, false, false, 12, 200, 2));
    }

    @Test
    void fastFlightCooldownHoldsRunBothAndFullThroughYawSweepAndSettleAtZeroCost() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        long t = 1_000_000_000L;
        double z = 0.0;
        policy.updateHorizontalSpeed(0.0, z, t);
        // Simulate 1s of 45 m/s backward flight (20 TPS, 2.25 m / 50 ms).
        double speed = 0.0;
        for (int i = 1; i <= 20; i++) {
            t += 50_000_000L;
            z += 2.25;
            speed = policy.updateHorizontalSpeed(0.0, z, t);
        }
        assertTrue(
                speed >= Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                "45 m/s flight must trigger fast-flight bypass");

        // Stop moving completely for 9.0 s (simulating yawSweep + post-flight settle with ~7.6 s
        // bakeLag):
        // raw horizontal speed decays to 0, yet selectPhase MUST hold RUN_BOTH + FULL for 12.0 s!
        for (int i = 1; i <= 9; i++) {
            t += 1_000_000_000L;
            double rawSpeed = policy.updateHorizontalSpeed(0.0, z, t);
            Stage1CruiseInterleavePolicy.PhasePlan plan =
                    policy.selectPhase(
                            i, false, false, false, 0.40, rawSpeed, false, false, 0, 0, 0);
            assertEquals(
                    Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                    plan,
                    "45 m/s fast-flight cooldown must hold RUN_BOTH during settle pause at +"
                            + i
                            + "s");
            assertEquals(CruiseSolverPhase.FULL, policy.selectSolverPhase(plan, false, 0));
        }

        // After 13.0 s stationary, cooldown expires and interleaving resumes cleanly.
        t += 4_000_000_000L;
        double cooledSpeed = policy.updateHorizontalSpeed(0.0, z, t);
        assertTrue(cooledSpeed < Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS);
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                policy.selectPhase(
                        0L, false, false, false, 0.40, cooledSpeed, false, false, 0, 0, 0));

        // 4.5 m HTTP step (Lane 4B 45 m/s under C2ME jitter) engages RUN_BOTH immediately on step
        // 0.
        Stage1CruiseInterleavePolicy coldStepPolicy = new Stage1CruiseInterleavePolicy();
        coldStepPolicy.updateHorizontalSpeed(0.0, 0.0, 1_000_000_000L);
        double coldStepSpeed = coldStepPolicy.updateHorizontalSpeed(0.0, 4.5, 1_140_000_000L);
        assertTrue(
                coldStepSpeed >= Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS,
                "4.5 m cold-flight HTTP step must bypass interleaving even under 140 ms C2ME step jitter");

        // Stationary pending horizon (e.g. Lane 2 post-teleport settle under VVL) bypasses to
        // RUN_BOTH + FULL,
        // while active vertical dive (Leg C Y=400->110) stays interleaved!
        Stage1CruiseInterleavePolicy settlePolicy = new Stage1CruiseInterleavePolicy();
        long st = 2_000_000_000L;
        settlePolicy.updateHorizontalSpeed(0.0, 0.0, st);
        settlePolicy.updateVerticalMotion(54.0, st);
        settlePolicy.recordHorizonPendingWork(true);
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.RUN_BOTH,
                settlePolicy.selectPhase(0L, false, false, false, 0.40, 0.0, false, false, 0, 0, 0),
                "Stationary post-teleport pending horizon must stay RUN_BOTH + FULL until converged");
        // Vertical dive step keeps interleaving active even if horizon has pending work!
        st += 100_000_000L;
        settlePolicy.updateHorizontalSpeed(0.0, 0.0, st);
        settlePolicy.updateVerticalMotion(44.0, st);
        assertEquals(
                Stage1CruiseInterleavePolicy.PhasePlan.SNAPSHOT_ONLY,
                settlePolicy.selectPhase(0L, false, false, false, 0.40, 0.0, false, false, 0, 0, 0),
                "Active vertical dive must remain interleaved");
    }

    @Test
    void stationaryL0CatchupActivatesOnlyOnWorldJoinOrTeleportLatchNeverPostCruiseLegB() {
        Stage1CruiseInterleavePolicy p = new Stage1CruiseInterleavePolicy();
        long t = 1_000_000_000L;
        // World join: armed by default -> engages when stationary with large in-range L0 backlog.
        assertTrue(
                p.updateWorldJoinL0Catchup(t, false, 0.0, 0.40, 300, 4000, false, true),
                "Armed world-join latch with large in-range L0 dirty backlog must engage catch-up");
        assertFalse(
                p.updateWorldJoinL0Catchup(t, false, 0.0, 0.40, 300, 4000, false, false),
                "Out-of-range dirty backlog must not engage catch-up");
        assertFalse(
                p.updateWorldJoinL0Catchup(t, true, 0.0, 0.40, 300, 4000, false, true),
                "Frozen streaming must not engage catch-up");
        assertFalse(
                p.updateWorldJoinL0Catchup(t, false, 0.0, 0.80, 300, 4000, false, true),
                "High arena utilization (>= 75%) must not engage catch-up");
        // Converging L0 permanently latches catch-up OFF.
        assertFalse(p.updateWorldJoinL0Catchup(t, false, 0.0, 0.40, 2000, 128, false, false));
        // Post-cruise Leg B stationary yaw sweep (horizSpeed=0, dirty=800) must stay OFF!
        assertFalse(
                p.updateWorldJoinL0Catchup(t, false, 0.0, 0.40, 2000, 800, false, true),
                "Post-cruise stationary Leg B yaw sweep must never re-trigger world-join catch-up");

        // Re-arm on teleport: survives brief dirty==0 gap while server sends destination chunks!
        p.armWorldJoinL0Catchup(t);
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 100_000_000L, false, 0.0, 0.40, 3000, 0, false, false),
                "Armed teleport latch waits cleanly while dirty==0 before destination chunks arrive");
        assertTrue(
                p.updateWorldJoinL0Catchup(
                        t + 500_000_000L, false, 0.0, 0.40, 3000, 6000, false, true),
                "Once destination dirty backlog arrives, teleport latch must engage full catch-up");
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 600_000_000L, false, 30.0, 0.40, 3000, 6000, false, true),
                "Warm 30 m/s cruise must disarm latch immediately");
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 700_000_000L, false, 0.0, 0.40, 3000, 6000, false, true),
                "Once disarmed by movement, stopping must stay disarmed until next teleport/world join");

        // Armed teleport with no incoming backlog expires cleanly after 4s timeout.
        p.armWorldJoinL0Catchup(t);
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 4_500_000_000L, false, 0.0, 0.40, 2000, 0, false, false));
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 4_600_000_000L, false, 0.0, 0.40, 2000, 2000, false, true),
                "Expired armed latch must not re-fire later");

        // Active vertical dive (Leg C) suppresses catch-up even if armed.
        p.armWorldJoinL0Catchup(t);
        p.updateHorizontalSpeed(0.0, 0.0, t);
        p.updateVerticalMotion(400.0, t);
        p.updateHorizontalSpeed(0.0, 0.0, t + 100_000_000L);
        p.updateVerticalMotion(390.0, t + 100_000_000L);
        assertFalse(
                p.updateWorldJoinL0Catchup(
                        t + 100_000_000L, false, 0.0, 0.40, 100, 3000, false, true),
                "Leg C vertical dive must stay untouched by world-join L0 catch-up");
    }

    @Test
    void bootstrapViewCenterAnchorCoversPreSpawnOriginFramesAndDisarmsOnRealSpawnArrival() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        policy.recordInitialViewCenter(-13662, 4785);

        // Pre-spawn frames where LocalPlayer is still at (0, 0) anchor cleanly at the delivered
        // view center.
        assertTrue(policy.shouldAnchorBootstrapAtInitialViewCenter(0.0, 0.0, false));
        assertEquals((-13662 << 4) + 8.0, policy.pendingInitialViewCenterBlockX());
        assertEquals((4785 << 4) + 8.0, policy.pendingInitialViewCenterBlockZ());
        assertTrue(policy.shouldAnchorBootstrapAtInitialViewCenter(8.5, 8.5, false));

        // Once ClientboundPlayerPositionPacket arrives, anchor disarms permanently so later /tp 0
        // 100 0 is unaffected!
        assertFalse(policy.shouldAnchorBootstrapAtInitialViewCenter(-218600.0, 76575.0, false));
        assertFalse(
                policy.shouldAnchorBootstrapAtInitialViewCenter(0.0, 0.0, false),
                "Disarmed anchor must never re-activate on a subsequent teleport to world origin");

        // Near-origin spawns (< 8 chunks) never anchor, and timeout caps worst-case wait cleanly.
        policy.recordInitialViewCenter(2, -3);
        assertFalse(policy.shouldAnchorBootstrapAtInitialViewCenter(0.0, 0.0, false));

        policy.recordInitialViewCenter(-13662, 4785);
        for (int i = 0;
                i < Stage1CruiseInterleavePolicy.MAX_BOOTSTRAP_VIEW_CENTER_ANCHOR_FRAMES;
                i++) {
            assertTrue(policy.shouldAnchorBootstrapAtInitialViewCenter(0.0, 0.0, false));
        }
        assertFalse(
                policy.shouldAnchorBootstrapAtInitialViewCenter(0.0, 0.0, false),
                "Anchor must expire cleanly after MAX_BOOTSTRAP_VIEW_CENTER_ANCHOR_FRAMES");
    }

    @Test
    void heavyColdDirtyStormUnlocksPostFlightCatchupWithoutRegressingWarmCruiseLegBOrLegC() {
        int stormFloor = WorldStreamingStage1Coordinator.COLD_BURST_IN_RANGE_DIRTY_THRESHOLD;
        // Unfamiliar-area arrival/hover (3,200 in-range dirty) engages RUN_BOTH + FULL even when
        // speed < 38 m/s!
        assertTrue(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, 0.35, stormFloor, stormFloor, true));
        assertTrue(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, 0.35, 6_000, stormFloor, true));

        // Warm 30 m/s Leg A (400 dirty) and Leg B stationary yaw sweep (800 dirty) remain strictly
        // OFF!
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, 0.35, 400, stormFloor, true));
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, 0.35, 800, stormFloor, true));

        // Leg C vertical dive, streaming freeze, high VRAM pressure (>= 75%), and out-of-range-only
        // dirty stay OFF!
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, true, 0.35, 6_000, stormFloor, true));
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        true, false, 0.35, 6_000, stormFloor, true));
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, VmaRegionArena.PRESSURE_LOW_WATER, 6_000, stormFloor, true));
        assertFalse(
                Stage1CruiseInterleavePolicy.isHeavyColdDirtyStorm(
                        false, false, 0.35, 6_000, stormFloor, false));
    }

    @Test
    void unifiedStage1RegimeKeepsWarmCruiseCalmAndSynchronizesBurstAndPressureRecovery() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        // Warm 30 m/s cruise (no unrendered surface burst, horizon backlog <= 32, VRAM < 75%) ->
        // CALM_INTERLEAVED.
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CALM_INTERLEAVED,
                policy.resolveRegime(false, false, false, 0.42, 30.0, false, false, 16));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CALM_INTERLEAVED,
                policy.resolveRegime(true, false, false, 0.42, 90.0, false, true, 64),
                "Frozen streaming under normal VRAM pressure stays CALM_INTERLEAVED");

        // VRAM pressure >= 75% overrides everything into PRESSURE_RECOVERY.
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.PRESSURE_RECOVERY,
                policy.resolveRegime(
                        false,
                        true,
                        true,
                        VmaRegionArena.PRESSURE_LOW_WATER,
                        90.0,
                        true,
                        true,
                        64));

        // Unrendered surface burst, fast speed >= 38 m/s, bootstrap, teleport, high-prio edit, or
        // >32 horizon backlog -> CATCHUP_BURST.
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, false, false, 0.42, 0.0, false, true, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, false, false, 0.42, 38.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, true, false, 0.42, 0.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, false, true, 0.42, 0.0, false, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, false, false, 0.42, 0.0, true, false, 0));
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(
                        false,
                        false,
                        false,
                        0.42,
                        0.0,
                        false,
                        false,
                        Stage1CruiseInterleavePolicy.COLD_HORIZON_BACKLOG_BYPASS_THRESHOLD + 1));

        // 12 s post-fast-flight hold keeps Stage1Regime in CATCHUP_BURST even after camera stops
        // (horizSpeed == 0)!
        long t = 1_000_000_000L;
        policy.updateHorizontalSpeed(0.0, 0.0, t);
        policy.updateHorizontalSpeed(0.0, 9.0, t + 100_000_000L);
        assertTrue(policy.isFastFlightHoldActive());
        double stoppedSpeed = policy.updateHorizontalSpeed(0.0, 9.0, t + 2_000_000_000L);
        assertTrue(stoppedSpeed < Stage1CruiseInterleavePolicy.FAST_BYPASS_SPEED_MPS);
        assertTrue(policy.isFastFlightHoldActive());
        assertEquals(
                Stage1CruiseInterleavePolicy.Stage1Regime.CATCHUP_BURST,
                policy.resolveRegime(false, false, false, 0.42, stoppedSpeed, false, false, 0),
                "Active 12s fast-flight hold must keep Stage1Regime in CATCHUP_BURST during settle pause");

        // RD-scaled surface burst floor keeps RD=16/24 warm cruise crescents interleaved while
        // triggering on true cold storms.
        assertEquals(512, Stage1CruiseInterleavePolicy.resolveColdSurfaceBurstThreshold(8));
        assertEquals(512, Stage1CruiseInterleavePolicy.resolveColdSurfaceBurstThreshold(12));
        assertEquals(640, Stage1CruiseInterleavePolicy.resolveColdSurfaceBurstThreshold(16));
        assertEquals(960, Stage1CruiseInterleavePolicy.resolveColdSurfaceBurstThreshold(24));
    }

    @Test
    void thirtyMpsCruiseRampUpAndCoalescedJitterNeverArmsTwelveSecondFastFlightHold() {
        // Case A: Early ramp-up at 30 m/s (10 Hz 3.0 m discrete steps starting right after seed)
        // must NEVER false-arm the 12s fast-flight hold before the 500 ms window settles.
        Stage1CruiseInterleavePolicy ramp = new Stage1CruiseInterleavePolicy();
        long t = 1_000_000_000L;
        ramp.updateHorizontalSpeed(0.0, 0.0, t);
        // Pose 1 arrives 5 ms after seed; Pose 2 arrives 105 ms after seed -> 6.0 m / 0.105 s
        ramp.updateHorizontalSpeed(0.0, 3.0, t + 5_000_000L);
        ramp.updateHorizontalSpeed(0.0, 6.0, t + 105_000_000L);
        assertFalse(
                ramp.isFastFlightHoldActive(),
                "30 m/s early ramp-up before 500 ms window settles must NOT arm 12s fast-flight hold");

        // Case B: Mid-cruise HTTP/frame hiccup coalescing two 3.0 m steps (6.0 m in one frame)
        // or a single 100 ms fencepost tick at 38.3 m/s must NOT lock 12s CATCHUP_BURST.
        Stage1CruiseInterleavePolicy jitter = new Stage1CruiseInterleavePolicy();
        long nowNs = 2_000_000_000L;
        double z = 0.0;
        long nextStepNs = nowNs + 100_000_000L;
        for (int f = 0; f < 120; f++) {
            if (nowNs >= nextStepNs) {
                z += 3.0;
                nextStepNs += 100_000_000L;
            }
            jitter.updateHorizontalSpeed(0.0, z, nowNs);
            nowNs += 8_700_000L;
        }
        // Coalesced double step (6.0 m) after a 150 ms frame stall:
        nowNs += 150_000_000L;
        z += 6.0;
        jitter.updateHorizontalSpeed(0.0, z, nowNs);
        assertFalse(
                jitter.isFastFlightHoldActive(),
                "Coalesced 6.0 m (2x3.0 m) cruise jitter step must NOT arm 12s fast-flight hold");

        // Case C: Real 45 m/s sustained cold flight still arms fast-flight hold cleanly.
        Stage1CruiseInterleavePolicy cold45 = new Stage1CruiseInterleavePolicy();
        nowNs = 5_000_000_000L;
        z = 0.0;
        nextStepNs = nowNs + 50_000_000L;
        for (int f = 0; f < 220; f++) {
            if (nowNs >= nextStepNs) {
                z -= 2.25;
                nextStepNs += 50_000_000L;
            }
            cold45.updateHorizontalSpeed(0.0, z, nowNs);
            nowNs += 3_333_333L;
        }
        assertTrue(
                cold45.isFastFlightHoldActive(),
                "Sustained 45 m/s cold flight must arm fast-flight hold within ~730 ms");
    }

    @Test
    void slowFrameStationaryDrainEngagesOnlyBelow40FpsNeverOn120FpsCruiseOrDive() {
        Stage1CruiseInterleavePolicy fastFps = new Stage1CruiseInterleavePolicy();
        long t = 1_000_000_000L;
        fastFps.updateHorizontalSpeed(0.0, 0.0, t);
        for (int i = 0; i < 20; i++) {
            fastFps.updateFrameDtSec(0.008);
        }
        assertFalse(fastFps.isSlowFramePacing());
        assertFalse(fastFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 400));
        // Heavy stationary backlog (>= 512) latches and stays active until queue clears or camera
        // moves.
        assertTrue(fastFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 600));
        assertTrue(fastFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 120));
        assertFalse(fastFps.isSlowFrameStationaryDrain(false, 0.40, 2.0, 120));
        assertFalse(fastFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 120));

        Stage1CruiseInterleavePolicy slowFps = new Stage1CruiseInterleavePolicy();
        slowFps.updateHorizontalSpeed(0.0, 0.0, t);
        for (int i = 0; i < 20; i++) {
            slowFps.updateFrameDtSec(0.050);
        }
        assertTrue(slowFps.isSlowFramePacing());
        assertTrue(slowFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 600));
        assertFalse(slowFps.isSlowFrameStationaryDrain(true, 0.40, 0.0, 600));
        assertFalse(slowFps.isSlowFrameStationaryDrain(false, 0.40, 2.0, 600));
        slowFps.updateAngularMotion(180.0f, t);
        assertFalse(slowFps.isSlowFrameStationaryDrain(false, 0.40, 0.0, 600));
    }

    @Test
    void stationaryIdleDetectWakesDrainAt180MsWithoutFiringOn10HzWarmCruise() {
        Stage1CruiseInterleavePolicy policy = new Stage1CruiseInterleavePolicy();
        long t = 1_000_000_000L;
        double z = 0.0;
        policy.updateHorizontalSpeed(0.0, z, t);
        // Simulate 30 m/s 10 Hz cruise (3.0 m every 100 ms): must stay non-stationary across steps.
        for (int i = 1; i <= 8; i++) {
            t += 100_000_000L;
            z += 3.0;
            double spd = policy.updateHorizontalSpeed(0.0, z, t);
            assertFalse(policy.isHorizontallyStationary(spd));
            assertFalse(
                    policy.shouldExpandSolverCeiling(false, false, spd),
                    "30 m/s cruise must keep staged horizon upload cap active");
        }
        // 120 ms idle gap (jitter on 10 Hz flight): still NOT stationary.
        double spd120 = policy.updateHorizontalSpeed(0.0, z, t + 120_000_000L);
        assertFalse(policy.isHorizontallyStationary(spd120));
        // 200 ms motionless (camera stopped): wakes stationary drain immediately despite 500 ms
        // speed ring still reporting > 15 m/s!
        double spd200 = policy.updateHorizontalSpeed(0.0, z, t + 200_000_000L);
        assertTrue(spd200 > 10.0, "500 ms trailing window still reports >10 m/s at 200 ms");
        assertTrue(
                policy.isHorizontallyStationary(spd200),
                "180 ms motionless idle must wake stationary drain ~400 ms early");
        assertTrue(
                policy.isSlowFrameStationaryDrain(false, 0.40, spd200, 600),
                "Heavy stationary dirty backlog must latch immediately at 200 ms stop");
        assertTrue(policy.shouldExpandSolverCeiling(false, true, 15.0));
        assertTrue(policy.shouldExpandSolverCeiling(false, false, 45.0));
    }
}
