package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for FR-4: dual-node Stale Culling (before dequeue/execution and before main-thread
 * upload) and forward/flight-direction weighted priority scheduling.
 */
final class FlightAwareSchedulingTest {

    private static SubchunkExtractor.ExtractedSection dummyExtracted() {
        SectionSnapshot snapshot =
                new SectionSnapshot(
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new byte[VoxelCoords.PADDED_VOLUME],
                        new int[256],
                        0,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(0, 0, false));
        return new SubchunkExtractor.ExtractedSection(
                snapshot, new long[VoxelCoords.OCCUPANCY_WORDS], List.of(), 0, 0);
    }

    @Test
    void dropsStaleSectionsBeforeExecutionAndBeforeUpload() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 48L << 20, 128)) {
            coordinator.updateCameraState(0, 0, 0, 1.0, 0.0, 0.0, 8);

            // 1. Pre-completed section at (6, 0, 0) enters pendingUploads while within retention (6
            // <= 8).
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            6, 0, 0, true, false, FlightAwareSchedulingTest::dummyExtracted));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.pendingUploadCount() < 1 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(1, coordinator.pendingUploadCount());

            // 2. Block worker thread with an active job, then enqueue a section at (7, 0, 0).
            CountDownLatch workerBusy = new CountDownLatch(1);
            CountDownLatch releaseWorker = new CountDownLatch(1);
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            0,
                            0,
                            0,
                            true,
                            false,
                            () -> {
                                workerBusy.countDown();
                                try {
                                    releaseWorker.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException _) {
                                    Thread.currentThread().interrupt();
                                }
                                return dummyExtracted();
                            }));
            assertTrue(workerBusy.await(5, TimeUnit.SECONDS));

            AtomicInteger staleTaskExecuted = new AtomicInteger();
            coordinator.enqueueSection(
                    7,
                    0,
                    0,
                    false,
                    () -> {
                        staleTaskExecuted.incrementAndGet();
                        return dummyExtracted();
                    });
            assertTrue(coordinator.isSectionTracked(7, 0, 0));

            // 3. Camera flies far to (-10, 0, 0): both (6,0,0) in pendingUploads and (7,0,0) in
            // queue are now > 8 away!
            coordinator.updateCameraState(-10, 0, 0, -1.0, 0.0, 0.0, 8);
            releaseWorker.countDown();

            // Wait for worker pool to drain queue
            long drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((coordinator.queuedCount() > 0 || coordinator.inFlightCount() > 0)
                    && System.nanoTime() < drainDeadline) {
                Thread.sleep(2);
            }

            // (7, 0, 0) must have been culled before executing its task, and tracking released.
            assertEquals(
                    0,
                    staleTaskExecuted.get(),
                    "Queued stale section must be dropped before meshing");
            assertFalse(coordinator.isSectionTracked(7, 0, 0));

            // (6, 0, 0) was already meshed before camera moved -> must be culled before upload on
            // drain!
            List<TerrainCoordinator.CompletedSection> drained = coordinator.drainPendingUploads(16);
            assertTrue(
                    drained.stream().noneMatch(s -> s.sectionX() == 6),
                    "Completed stale section must be dropped before main-thread upload");
            assertEquals(0L, coordinator.pendingUploadBytes());
        }
    }

    @Test
    void prioritizesForwardSectionsAheadOfEqualDistanceBehindSections() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 48L << 20, 128)) {
            // Camera at (0, 0, 0) looking/flying toward +X
            coordinator.updateCameraState(0, 0, 0, 1.0, 0.0, 0.0, 32);

            // Occupy both in-flight slots (maxInFlight = 1 * 2 = 2) so subsequent enqueues wait in
            // backgroundHeap
            CountDownLatch workerBusy = new CountDownLatch(1);
            CountDownLatch releaseWorker = new CountDownLatch(1);
            coordinator.submitSection(
                    0,
                    0,
                    0,
                    true,
                    false,
                    () -> {
                        workerBusy.countDown();
                        try {
                            releaseWorker.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return dummyExtracted();
                    });
            coordinator.submitSection(
                    0,
                    1,
                    0,
                    true,
                    false,
                    () -> {
                        try {
                            releaseWorker.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException _) {
                            Thread.currentThread().interrupt();
                        }
                        return dummyExtracted();
                    });
            assertTrue(workerBusy.await(5, TimeUnit.SECONDS));

            List<Integer> executionOrderX = Collections.synchronizedList(new ArrayList<>());
            // Enqueue behind (-5, 0, 0) first, then side (0, 0, 5), then forward (+5, 0, 0) last!
            coordinator.enqueueSection(
                    -5,
                    0,
                    0,
                    false,
                    () -> {
                        executionOrderX.add(-5);
                        return dummyExtracted();
                    });
            coordinator.enqueueSection(
                    0,
                    0,
                    5,
                    false,
                    () -> {
                        executionOrderX.add(0);
                        return dummyExtracted();
                    });
            coordinator.enqueueSection(
                    5,
                    0,
                    0,
                    false,
                    () -> {
                        executionOrderX.add(5);
                        return dummyExtracted();
                    });

            releaseWorker.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (executionOrderX.size() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }

            assertEquals(
                    List.of(5, 0, -5),
                    executionOrderX,
                    "Forward (+5) must execute before sideways (0) and behind (-5) at equal distance");
        }
    }
}
