package dev.voxelc.core.streaming;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link AdaptiveStreamingBudgetController}: verifies closed-loop RT headroom
 * backoff, unload-rescue deduction, stage rollover, radial swap cost EMA, AIMD staging overflow
 * backoff/recovery, strict {@code horizon > lod0} watermark invariants, continuous flight demand
 * with pose-jump fallback and post-braking backlog continuity, gradual codec backpressure,
 * zero-allocation reuse, and {@code reset()}.
 */
final class AdaptiveStreamingBudgetControllerTest {

    private static final long SLAB_8_MIB = 8L << 20;

    @Test
    void tightensStreamingEnvelopeOnNonStreamingRtAndUnloadRescueWhilePreservingFloors() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();

        // Low non-streaming RT (0.15 ms) at rest -> steady target 1.15 ms -> ~1.00 ms streaming envelope.
        ctrl.recordFrameTiming(550_000L, 400_000L);
        assertEquals(150_000L, ctrl.emaNonStreamingRtNanos());
        AdaptiveStreamingBudgetController.FrameBudget idle = ctrl.planFrame(
                SLAB_8_MIB, 0L, 32, false, 16, 0, 0, false, 0.25,
                0.0, 0.0, 0.0, 1_000_000_000L, 16, 0, 4096, true);
        assertEquals(1_000_000L, idle.totalStreamingBudgetNanos());
        assertEquals(idle.totalStreamingBudgetNanos(),
                idle.snapshotTimeBudgetNanos() + idle.uploadTimeBudgetNanos() + idle.horizonTimeBudgetNanos(),
                "Stage slices must partition the unified streaming envelope cleanly");

        // Unload rescue consumed 0.40 ms -> streaming budget drops by 0.40 ms to keep total RT <= 1.15 ms.
        AdaptiveStreamingBudgetController.FrameBudget withUnload = ctrl.planFrame(
                SLAB_8_MIB, 400_000L, 32, false, 16, 0, 0, false, 0.25,
                0.0, 0.0, 0.0, 1_016_000_000L, 16, 0, 4096, true);
        assertEquals(600_000L, withUnload.totalStreamingBudgetNanos());

        // Heavy non-streaming RT (1.20 ms) -> streaming backs off cleanly to minimal forward-progress floor.
        for (int i = 0; i < 20; i++) {
            ctrl.recordFrameTiming(1_400_000L, 200_000L);
        }
        assertTrue(ctrl.emaNonStreamingRtNanos() > 1_100_000L);
        AdaptiveStreamingBudgetController.FrameBudget tight = ctrl.planFrame(
                SLAB_8_MIB, 0L, 64, true, 48, 0, 0, false, 0.30,
                0.0, 0.0, 0.0, 1_032_000_000L, 16, 0, 4096, true);
        assertEquals(AdaptiveStreamingBudgetController.MIN_TOTAL_STREAMING_BUDGET_NANOS,
                tight.totalStreamingBudgetNanos());
        assertTrue(tight.snapshotTimeBudgetNanos() >= AdaptiveStreamingBudgetController.MIN_STAGE_BUDGET_NANOS);
        assertTrue(tight.uploadTimeBudgetNanos() >= AdaptiveStreamingBudgetController.MIN_STAGE_BUDGET_NANOS);
        assertTrue(tight.horizonTimeBudgetNanos() >= AdaptiveStreamingBudgetController.MIN_STAGE_BUDGET_NANOS);
    }

    @Test
    void rollsUnusedEarlierStageTimeIntoHorizonAndPreservesNearHoleFloorOnOvershoot() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();
        ctrl.recordFrameTiming(200_000L, 0L);

        // No near holes: unused time flows to Horizon, overshoot clamps to MIN_STAGE_BUDGET_NANOS.
        AdaptiveStreamingBudgetController.FrameBudget noHoles = ctrl.planFrame(
                SLAB_8_MIB, 0L, 32, false, 24, 0, 0, false, 0.20,
                0.0, 0.0, 0.0, 1_000_000_000L, 16, 0, 4096, true);
        long unusedFlow = noHoles.remainingHorizonBudgetNanos(50_000L);
        assertEquals(noHoles.totalStreamingBudgetNanos() - 50_000L, unusedFlow);
        assertTrue(unusedFlow > noHoles.horizonTimeBudgetNanos(),
                "Unused snapshot/upload time must flow into Horizon");
        assertEquals(AdaptiveStreamingBudgetController.MIN_STAGE_BUDGET_NANOS,
                noHoles.remainingHorizonBudgetNanos(noHoles.totalStreamingBudgetNanos() + 250_000L));

        // Active near-ring holes: overshoot preserves NEAR_HOLE_HORIZON_FLOOR_NANOS.
        AdaptiveStreamingBudgetController.FrameBudget withHoles = ctrl.planFrame(
                SLAB_8_MIB, 0L, 32, false, 24, 12, 0, false, 0.20,
                0.0, 0.0, 0.0, 1_016_000_000L, 16, 0, 4096, true);
        assertEquals(AdaptiveStreamingBudgetController.NEAR_HOLE_HORIZON_FLOOR_NANOS,
                withHoles.remainingHorizonBudgetNanos(withHoles.totalStreamingBudgetNanos() + 250_000L),
                "Near-ring holes must preserve elevated forward-progress floor even after earlier overshoot");

        // Upload rollover: fast snapshot completion flows unused time to upload stage.
        long fastSnapUploadBudget = withHoles.remainingUploadBudgetNanos(10_000L);
        assertTrue(fastSnapUploadBudget > withHoles.uploadTimeBudgetNanos());
        long overshootSnapUploadBudget = withHoles.remainingUploadBudgetNanos(withHoles.totalStreamingBudgetNanos());
        assertEquals(AdaptiveStreamingBudgetController.MIN_STAGE_BUDGET_NANOS, overshootSnapUploadBudget);
    }

    @Test
    void adaptsRadialSwapCapFromMeasuredPerSwapEmaAndThrottlesUnderPoolPressure() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();
        assertEquals(AdaptiveStreamingBudgetController.INITIAL_EMA_NS_PER_RADIAL_SWAP, ctrl.emaNsPerRadialSwap());

        // Zero transitions must not corrupt EMA.
        ctrl.recordRadialHorizonOutcome(900_000L, 0);
        assertEquals(AdaptiveStreamingBudgetController.INITIAL_EMA_NS_PER_RADIAL_SWAP, ctrl.emaNsPerRadialSwap());

        // Very fast swaps (10 us -> clamped to 25 us floor) drive EMA toward 25 us and raise swap cap to 28.
        for (int i = 0; i < 20; i++) {
            ctrl.recordRadialHorizonOutcome(100_000L, 10);
        }
        assertTrue(ctrl.emaNsPerRadialSwap() >= AdaptiveStreamingBudgetController.MIN_EMA_NS_PER_RADIAL_SWAP
                && ctrl.emaNsPerRadialSwap() <= 25_500L,
                "Expected EMA near 25 us floor, got " + ctrl.emaNsPerRadialSwap());
        AdaptiveStreamingBudgetController.FrameBudget fastBudget = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 16, 0, false, 0.25,
                60.0, 0.0, 0.0, 1_000_000_000L, 32, 0, 4096, true);
        assertEquals(AdaptiveStreamingBudgetController.MAX_RADIAL_SWAPS, fastBudget.maxRadialSwaps());

        // Heavy terrain swaps (500 us -> clamped to 400 us cap) tighten swap cap cleanly down to floor 4.
        for (int i = 0; i < 25; i++) {
            ctrl.recordRadialHorizonOutcome(2_000_000L, 4);
        }
        assertTrue(ctrl.emaNsPerRadialSwap() >= 380_000L);
        assertTrue(ctrl.emaNsPerRadialSwap() <= AdaptiveStreamingBudgetController.MAX_EMA_NS_PER_RADIAL_SWAP);
        AdaptiveStreamingBudgetController.FrameBudget slowBudget = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 16, 0, false, 0.25,
                60.0, 0.0, 0.0, 1_016_000_000L, 32, 0, 4096, true);
        assertEquals(AdaptiveStreamingBudgetController.MIN_RADIAL_SWAPS, slowBudget.maxRadialSwaps());

        // Pool utilization >= 0.72 or admission paused caps swaps at 8 even when swaps are cheap.
        ctrl.reset();
        for (int i = 0; i < 20; i++) {
            ctrl.recordRadialHorizonOutcome(250_000L, 10);
        }
        AdaptiveStreamingBudgetController.FrameBudget highUtil = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 16, 0, false, 0.75,
                60.0, 0.0, 0.0, 2_000_000_000L, 32, 0, 4096, true);
        assertTrue(highUtil.maxRadialSwaps() <= AdaptiveStreamingBudgetController.THROTTLED_MAX_RADIAL_SWAPS);
        AdaptiveStreamingBudgetController.FrameBudget paused = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 16, 0, true, 0.30,
                60.0, 0.0, 0.0, 2_016_000_000L, 32, 0, 4096, true);
        assertTrue(paused.maxRadialSwaps() <= AdaptiveStreamingBudgetController.THROTTLED_MAX_RADIAL_SWAPS);
    }

    @Test
    void aimdStagingRatioBacksOffOnOverflowRecoversGentlyAndAlwaysPreservesHorizonHeadroom() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();
        assertEquals(0.86, ctrl.effectiveTotalStagingRatio(), 1e-9);

        // Overflow backs off by -0.06 per frame down to 0.70 floor.
        ctrl.recordStagingFlush(1);
        assertEquals(0.80, ctrl.effectiveTotalStagingRatio(), 1e-9);
        ctrl.recordStagingFlush(3);
        assertEquals(0.74, ctrl.effectiveTotalStagingRatio(), 1e-9);
        ctrl.recordStagingFlush(1);
        assertEquals(0.70, ctrl.effectiveTotalStagingRatio(), 1e-9);
        ctrl.recordStagingFlush(2);
        assertEquals(0.70, ctrl.effectiveTotalStagingRatio(), 1e-9);

        // 7 clean frames do not bump ratio yet; 8th clean frame recovers +0.01.
        for (int i = 0; i < 7; i++) {
            ctrl.recordStagingFlush(0);
        }
        assertEquals(0.70, ctrl.effectiveTotalStagingRatio(), 1e-9);
        ctrl.recordStagingFlush(0);
        assertEquals(0.71, ctrl.effectiveTotalStagingRatio(), 1e-9);

        // Sustained clean flushes cap cleanly at 0.90.
        for (int i = 0; i < 300; i++) {
            ctrl.recordStagingFlush(0);
        }
        assertEquals(0.90, ctrl.effectiveTotalStagingRatio(), 1e-9);

        // Verify strict horizon > lod0 watermark invariant across rest, flight, near-backlog, and overflow floor.
        double[] speeds = {0.0, 16.0, 60.0, 90.0};
        int[] nearCounts = {0, 8, 24};
        for (int overflowStep = 0; overflowStep < 5; overflowStep++) {
            if (overflowStep > 0) {
                ctrl.recordStagingFlush(1);
            }
            for (double speed : speeds) {
                for (int near : nearCounts) {
                    AdaptiveStreamingBudgetController.FrameBudget fb = ctrl.planFrame(
                            SLAB_8_MIB, 0L, 128, true, 96, near, 4, false, 0.30,
                            speed, 0.0, 0.0, 1_000_000_000L, 32, 0, 4096, true);
                    assertTrue(fb.horizonStagingWatermarkBytes() > fb.lod0StagingWatermarkBytes(),
                            "Horizon staging watermark must strictly exceed LOD 0 watermark in all regimes");
                    long headroom = fb.horizonStagingWatermarkBytes() - fb.lod0StagingWatermarkBytes();
                    long minExpectedHeadroom = Math.round(SLAB_8_MIB * 0.119);
                    assertTrue(headroom >= minExpectedHeadroom,
                            "Expected >= 12% slab headroom reserved for Horizon, got " + headroom);
                }
            }
        }

        // Peak flight reserves ~30% headroom compared to ~12% at rest.
        ctrl.reset();
        AdaptiveStreamingBudgetController.FrameBudget rest = ctrl.planFrame(
                SLAB_8_MIB, 0L, 64, false, 64, 0, 0, false, 0.20,
                0.0, 0.0, 0.0, 1_000_000_000L, 16, 0, 4096, true);
        long restHeadroom = rest.horizonStagingWatermarkBytes() - rest.lod0StagingWatermarkBytes();
        AdaptiveStreamingBudgetController.FrameBudget sprint = ctrl.planFrame(
                SLAB_8_MIB, 0L, 64, false, 64, 16, 0, false, 0.20,
                70.0, 0.0, 0.0, 1_016_000_000L, 32, 0, 4096, true);
        long sprintHeadroom = sprint.horizonStagingWatermarkBytes() - sprint.lod0StagingWatermarkBytes();
        assertTrue(sprintHeadroom > restHeadroom * 2L,
                "Peak flight/near-backlog must reserve ~30% vs ~12% at rest");
    }

    @Test
    void detectsPoseJumpFlightDemandPreservesPostBrakingBacklogAndScalesAsyncLoads() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();

        // Stationary -> no concentric backlog, baseline 16 async loads; walking stays low without backlog trigger.
        AdaptiveStreamingBudgetController.FrameBudget idle = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 0.0, 0.0, 984_000_000L, 16, 0, 4096, true);
        assertFalse(idle.concentricBacklogActive());
        assertEquals(AdaptiveStreamingBudgetController.MIN_ASYNC_LOADS_PER_FRAME, idle.maxAsyncLoadsPerFrame());

        AdaptiveStreamingBudgetController.FrameBudget walk = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                4.3, 0.0, 0.0, 1_000_000_000L, 16, 0, 4096, true);
        assertFalse(walk.concentricBacklogActive());
        assertTrue(walk.maxAsyncLoadsPerFrame() >= AdaptiveStreamingBudgetController.MIN_ASYNC_LOADS_PER_FRAME
                && walk.maxAsyncLoadsPerFrame() <= 18);

        // Discrete pose-jump (+12 blocks in 50 ms) with reportedSpeed == 0 -> detects flight demand!
        AdaptiveStreamingBudgetController.FrameBudget poseJump = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 12.0, 0.0, 1_050_000_000L, 32, 0, 4096, true);
        assertTrue(ctrl.flightDemand() >= 0.5, "Discrete pose jump must raise continuous flightDemand");
        assertTrue(poseJump.concentricBacklogActive());
        assertEquals(AdaptiveStreamingBudgetController.MAX_ASYNC_LOADS_PER_FRAME, poseJump.maxAsyncLoadsPerFrame());

        // Simulate 180-degree turnaround braking (2 seconds later, stationary, speed=0) WITH near-ring backlog.
        AdaptiveStreamingBudgetController.FrameBudget postBrakeBacklog = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 5, 4, false, 0.10,
                0.0, 12.0, 0.0, 3_500_000_000L, 32, 0, 4096, true);
        assertTrue(ctrl.flightDemand() < 0.05, "Flight demand should decay after 2+ seconds stationary");
        assertTrue(postBrakeBacklog.concentricBacklogActive(),
                "Remaining near-ring backlog must keep concentricBacklogActive true after braking");
        assertTrue(postBrakeBacklog.maxAsyncLoadsPerFrame() > AdaptiveStreamingBudgetController.MIN_ASYNC_LOADS_PER_FRAME);

        // Once near-ring backlog settles to 0 after stopping -> concentricBacklogActive drops cleanly to false.
        AdaptiveStreamingBudgetController.FrameBudget settled = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 12.0, 0.0, 5_000_000_000L, 32, 0, 4096, true);
        assertFalse(settled.concentricBacklogActive());
    }

    @Test
    void scalesUnloadRescueCapsSmoothlyUnderGradualCodecBackpressureAndReusesZeroAllocBudget() {
        AdaptiveStreamingBudgetController ctrl = new AdaptiveStreamingBudgetController();

        AdaptiveStreamingBudgetController.FrameBudget lowCodec = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 0.0, 0.0, 1_000_000_000L, 16, 2048, 4096, true);
        assertEquals(AdaptiveStreamingBudgetController.DEFAULT_UNLOAD_DEEP_BUDGET_NANOS,
                lowCodec.unloadRescueDeepBudgetNanos());
        assertEquals(Integer.MAX_VALUE, lowCodec.unloadRescueMaxSectionsPerColumn());
        long lowDeep = lowCodec.unloadRescueDeepBudgetNanos();
        int lowSec = lowCodec.unloadRescueMaxSectionsPerColumn();

        AdaptiveStreamingBudgetController.FrameBudget midCodec = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 0.0, 0.0, 1_016_000_000L, 16, 3072, 4096, true);
        assertSame(lowCodec, midCodec, "planFrame must reuse a single FrameBudget instance (0 B/frame allocation)");
        long midDeep = midCodec.unloadRescueDeepBudgetNanos();
        int midSec = midCodec.unloadRescueMaxSectionsPerColumn();
        assertTrue(midDeep < lowDeep && midDeep > AdaptiveStreamingBudgetController.MIN_UNLOAD_DEEP_BUDGET_NANOS);
        assertTrue(midSec < lowSec && midSec > AdaptiveStreamingBudgetController.MIN_UNLOAD_SECTIONS_PER_COLUMN);

        AdaptiveStreamingBudgetController.FrameBudget highCodec = ctrl.planFrame(
                SLAB_8_MIB, 0L, 0, false, 0, 0, 0, false, 0.10,
                0.0, 0.0, 0.0, 1_032_000_000L, 16, 3900, 4096, true);
        assertSame(lowCodec, highCodec);
        assertEquals(AdaptiveStreamingBudgetController.MIN_UNLOAD_DEEP_BUDGET_NANOS,
                highCodec.unloadRescueDeepBudgetNanos());
        assertEquals(AdaptiveStreamingBudgetController.MIN_UNLOAD_SECTIONS_PER_COLUMN,
                highCodec.unloadRescueMaxSectionsPerColumn());

        // Reset restores all closed-loop state to clean defaults.
        ctrl.recordStagingFlush(2);
        ctrl.recordRadialHorizonOutcome(800_000L, 2);
        ctrl.reset();
        assertEquals(AdaptiveStreamingBudgetController.INITIAL_STAGING_RATIO, ctrl.effectiveTotalStagingRatio(), 1e-9);
        assertEquals(AdaptiveStreamingBudgetController.INITIAL_EMA_NS_PER_RADIAL_SWAP, ctrl.emaNsPerRadialSwap());
        assertEquals(AdaptiveStreamingBudgetController.INITIAL_NON_STREAMING_RT_NANOS, ctrl.emaNonStreamingRtNanos());
        assertEquals(0.0, ctrl.flightDemand(), 1e-9);
    }
}
