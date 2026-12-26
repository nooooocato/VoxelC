package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.render.ShaderPipelineManager;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SteadyFrameBarrierTest {

    @Test
    void waitsForBothVoxelCAndVanillaQueuesAndRequiresConsecutiveSteadyFrames() throws Exception {
        SteadyFrameCoordinator coordinator = new SteadyFrameCoordinator();

        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coordinator.awaitSteadyFrame(4, true);
        assertFalse(future.isDone());

        // Frame 1: VoxelC terrain still pending -> not steady
        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        1L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        3,
                        0,
                        false));
        assertFalse(future.isDone());

        // Frame 2: VoxelC idle, but Vanilla chunk compile queue still busy while
        // requireVanillaIdle=true
        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        2L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        2,
                        false));
        assertFalse(future.isDone());

        // Frames 3, 4, 5: 3 consecutive steady frames (need 4)
        for (long f = 3L; f <= 5L; f++) {
            coordinator.onWorldFrameCompleted(
                    new SteadyFrameCoordinator.FrameConvergenceSample(
                            f,
                            true,
                            null,
                            false,
                            ShaderPipelineManager.PipelineState.READY,
                            false,
                            0,
                            0,
                            false));
        }
        assertFalse(future.isDone());

        // Frame 6: Late upload happens -> resets consecutive steady frame counter back to 0!
        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        6L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        0,
                        true));
        assertFalse(future.isDone());
        assertEquals(0, coordinator.consecutiveSteadyFrames());

        // Frames 7..9: 3 steady frames -> still waiting for 4th
        for (long f = 7L; f <= 9L; f++) {
            coordinator.onWorldFrameCompleted(
                    new SteadyFrameCoordinator.FrameConvergenceSample(
                            f,
                            true,
                            null,
                            false,
                            ShaderPipelineManager.PipelineState.READY,
                            false,
                            0,
                            0,
                            false));
        }
        assertFalse(future.isDone());

        // Frame 10: 4th consecutive steady frame -> completes!
        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        10L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        0,
                        false));
        assertTrue(future.isDone());
        SteadyFrameCoordinator.SteadyFrameOutcome outcome = future.get(1, TimeUnit.SECONDS);
        assertTrue(outcome.ok());
        assertEquals(10L, outcome.convergedFrameIndex());
        assertEquals(4, outcome.steadyFramesObserved());
    }

    @Test
    void ignoresVanillaQueueWhenVanillaShortCircuitedAndNotRequested() throws Exception {
        SteadyFrameCoordinator coordinator = new SteadyFrameCoordinator();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coordinator.awaitSteadyFrame(2, false);

        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        1L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        5,
                        false));
        assertFalse(future.isDone());

        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        2L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        5,
                        false));
        assertTrue(future.isDone());
        assertTrue(future.get(1, TimeUnit.SECONDS).ok());
    }

    @Test
    void failsFastWhenClientEntersBlockingScreenOrMinimizedWindow() throws Exception {
        SteadyFrameCoordinator coordinator = new SteadyFrameCoordinator();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coordinator.awaitSteadyFrame(4, false);

        coordinator.onClientStateCheck(
                false, "net.minecraft.client.gui.screens.TitleScreen", false);
        assertTrue(future.isDone());
        SteadyFrameCoordinator.SteadyFrameOutcome noWorld = future.get(1, TimeUnit.SECONDS);
        assertFalse(noWorld.ok());
        assertTrue(noWorld.error().contains("TitleScreen") || noWorld.error().contains("world"));

        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> iconifiedFuture =
                coordinator.awaitSteadyFrame(4, false);
        coordinator.onClientStateCheck(true, null, true);
        assertTrue(iconifiedFuture.isDone());
        SteadyFrameCoordinator.SteadyFrameOutcome iconified =
                iconifiedFuture.get(1, TimeUnit.SECONDS);
        assertFalse(iconified.ok());
        assertTrue(
                iconified.error().toLowerCase().contains("iconified")
                        || iconified.error().toLowerCase().contains("minimized"));
    }

    @Test
    void completesFuturesOutsideMonitorSoCrossThreadContinuationCannotDeadlock() throws Exception {
        SteadyFrameCoordinator coordinator = new SteadyFrameCoordinator();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coordinator.awaitSteadyFrame(1, false);
        CompletableFuture<Integer> crossThreadRead = new CompletableFuture<>();
        future.thenRun(() -> {
            // If SteadyFrameCoordinator still held synchronized(this), waiting for another thread
            // to call a synchronized method on coordinator would deadlock immediately.
            CompletableFuture.supplyAsync(coordinator::consecutiveSteadyFrames)
                    .whenComplete((v, err) -> {
                        if (err != null) {
                            crossThreadRead.completeExceptionally(err);
                        } else {
                            crossThreadRead.complete(v);
                        }
                    });
            crossThreadRead.orTimeout(2, TimeUnit.SECONDS).join();
        });

        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        1L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        0,
                        0,
                        false));
        assertEquals(1, crossThreadRead.get(2, TimeUnit.SECONDS));
    }

    @Test
    void ignoresTerrainPendingAndUploadsWhenStreamingFrozenCaptureBarrierRequested()
            throws Exception {
        SteadyFrameCoordinator coordinator = new SteadyFrameCoordinator();
        CompletableFuture<SteadyFrameCoordinator.SteadyFrameOutcome> future =
                coordinator.awaitSteadyFrame(2, false, true);

        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        1L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        22_415,
                        18,
                        true));
        assertFalse(future.isDone());
        assertEquals(0, coordinator.consecutiveSteadyFrames());

        coordinator.onWorldFrameCompleted(
                new SteadyFrameCoordinator.FrameConvergenceSample(
                        2L,
                        true,
                        null,
                        false,
                        ShaderPipelineManager.PipelineState.READY,
                        false,
                        22_415,
                        18,
                        true));
        assertTrue(future.isDone());
        assertTrue(future.get(1, TimeUnit.SECONDS).ok());
        assertEquals(0, coordinator.consecutiveSteadyFrames());
    }
}
