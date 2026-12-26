package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Headless unit tests for {@link TerrainCoordinator} (Spec Section 4.2). */
final class TerrainCoordinatorTest {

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
    void shortCircuitsAirOnlySectionsAndEnforcesOutOfFrustumBudget() {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            AtomicBoolean invoked = new AtomicBoolean(false);
            TerrainCoordinator.SubmitResult airRes =
                    coordinator.submitSection(
                            0,
                            0,
                            0,
                            true,
                            true,
                            () -> {
                                invoked.set(true);
                                return dummyExtracted();
                            });
            assertEquals(TerrainCoordinator.SubmitResult.SKIPPED_AIR_ONLY, airRes);
            assertFalse(invoked.get(), "Air-only section must never invoke extraction task");

            coordinator.beginFrame();
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            1, 0, 0, false, false, TerrainCoordinatorTest::dummyExtracted));
            assertEquals(
                    TerrainCoordinator.SubmitResult.REJECTED_OUT_OF_FRUSTUM_BUDGET,
                    coordinator.submitSection(
                            2, 0, 0, false, false, TerrainCoordinatorTest::dummyExtracted));

            coordinator.beginFrame();
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            2, 0, 0, false, false, TerrainCoordinatorTest::dummyExtracted));
        }
    }

    @Test
    void enforcesInFlightCapAndDropsStaleEpochJobsOnWorldSwitch() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            Set<String> workerNames = ConcurrentHashMap.newKeySet();

            for (int i = 0; i < TerrainCoordinator.MAX_IN_FLIGHT; i++) {
                assertEquals(
                        TerrainCoordinator.SubmitResult.ACCEPTED,
                        coordinator.submitSection(
                                i,
                                0,
                                0,
                                true,
                                false,
                                () -> {
                                    workerNames.add(Thread.currentThread().getName());
                                    assertTrue(Thread.currentThread().isDaemon());
                                    assertEquals(
                                            Thread.NORM_PRIORITY - 1,
                                            Thread.currentThread().getPriority());
                                    started.countDown();
                                    try {
                                        release.await(5, TimeUnit.SECONDS);
                                    } catch (InterruptedException _) {
                                        Thread.currentThread().interrupt();
                                    }
                                    return dummyExtracted();
                                }));
            }

            assertEquals(
                    TerrainCoordinator.SubmitResult.REJECTED_IN_FLIGHT_CAP,
                    coordinator.submitSection(
                            99, 0, 0, true, false, TerrainCoordinatorTest::dummyExtracted));

            assertTrue(started.await(5, TimeUnit.SECONDS));
            long nextEpoch = coordinator.onWorldSwitch();
            assertEquals(1L, nextEpoch);
            release.countDown();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.inFlightCount() > 0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(0, coordinator.inFlightCount());
            assertEquals(
                    0,
                    coordinator.pendingUploadCount(),
                    "In-flight jobs from stale epoch must be dropped on world switch");
            assertTrue(workerNames.stream().allMatch(n -> n.startsWith("voxelc-mesher-")));
        }
    }

    @Test
    void enforcesPendingUploadCapAndDrainsBoundedBatch() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            int accepted = 0;
            while (accepted < TerrainCoordinator.MAX_PENDING_UPLOADS) {
                TerrainCoordinator.SubmitResult res =
                        coordinator.submitSection(
                                accepted,
                                0,
                                0,
                                true,
                                false,
                                TerrainCoordinatorTest::dummyExtracted);
                if (res == TerrainCoordinator.SubmitResult.ACCEPTED) {
                    accepted++;
                } else {
                    Thread.sleep(2);
                }
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.pendingUploadCount() < TerrainCoordinator.MAX_PENDING_UPLOADS
                    && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(TerrainCoordinator.MAX_PENDING_UPLOADS, coordinator.pendingUploadCount());
            assertEquals(
                    TerrainCoordinator.SubmitResult.REJECTED_PENDING_UPLOAD_CAP,
                    coordinator.submitSection(
                            100, 0, 0, true, false, TerrainCoordinatorTest::dummyExtracted));

            List<TerrainCoordinator.CompletedSection> batch = coordinator.drainPendingUploads(16);
            assertEquals(16, batch.size());
            assertEquals(
                    TerrainCoordinator.MAX_PENDING_UPLOADS - 16, coordinator.pendingUploadCount());
        }
    }

    @Test
    void enqueueSectionDrainsAllSectionsWithoutDroppingUnderBackpressure() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            int total = 64;
            for (int i = 0; i < total; i++) {
                coordinator.enqueueSection(i, 0, 0, TerrainCoordinatorTest::dummyExtracted);
            }
            int drainedTotal = 0;
            long deadline = System.currentTimeMillis() + 5_000L;
            while (drainedTotal < total && System.currentTimeMillis() < deadline) {
                List<TerrainCoordinator.CompletedSection> batch =
                        coordinator.drainPendingUploads(16);
                drainedTotal += batch.size();
                if (batch.isEmpty()) {
                    Thread.sleep(1L);
                }
            }
            assertEquals(
                    total, drainedTotal, "enqueueSection must eventually drain all 64 sections");
            assertEquals(0, coordinator.queuedCount());
        }
    }

    @Test
    void prioritySectionBypassesBackgroundBacklogAndUploadCap() throws InterruptedException {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            coordinator.updateCameraSection(0, 0, 0);
            // Flood background queue with distant sections
            for (int i = 0; i < 40; i++) {
                coordinator.enqueueSection(
                        50 + i, 0, 0, false, TerrainCoordinatorTest::dummyExtracted);
            }
            assertTrue(coordinator.isSectionTracked(55, 0, 0));

            // Enqueue high-priority near-camera edit
            coordinator.enqueueSection(0, 0, 1, true, TerrainCoordinatorTest::dummyExtracted);
            assertTrue(coordinator.isSectionTracked(0, 0, 1));

            // Wait briefly for priority task to finish, then drain with maxUploads=1
            boolean foundPriority = false;
            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline && !foundPriority) {
                List<TerrainCoordinator.CompletedSection> drained =
                        coordinator.drainPendingUploads(1);
                for (TerrainCoordinator.CompletedSection sec : drained) {
                    if (sec.sectionX() == 0 && sec.sectionY() == 0 && sec.sectionZ() == 1) {
                        foundPriority = true;
                    }
                }
                if (!foundPriority) {
                    Thread.sleep(1L);
                }
            }
            assertTrue(
                    foundPriority,
                    "High-priority edit must drain immediately ahead of distant backlog");
            coordinator.onWorldSwitch();
            assertFalse(coordinator.isSectionTracked(55, 0, 0));
        }
    }

    @Test
    void computesConservativeDefaultMesherThreadCountAndDefaults() {
        assertEquals(1, TerrainCoordinator.computeMesherThreadCount(1));
        assertEquals(1, TerrainCoordinator.computeMesherThreadCount(2));
        assertEquals(2, TerrainCoordinator.computeMesherThreadCount(3));
        assertEquals(2, TerrainCoordinator.computeMesherThreadCount(8));
        assertEquals(2, TerrainCoordinator.computeMesherThreadCount(16));
        assertEquals(1, TerrainCoordinator.DEFAULT_PRIORITY_THREAD_COUNT);
        assertEquals(TerrainCoordinator.MESHER_THREAD_COUNT * 2, TerrainCoordinator.MAX_IN_FLIGHT);
        assertEquals(128, TerrainCoordinator.MAX_PENDING_UPLOADS);
        assertEquals(48L * 1024L * 1024L, TerrainCoordinator.MAX_PENDING_UPLOAD_BYTES);
    }

    @Test
    void enforcesByteWatermarkBackpressureBeforeCountCapAndKeepsPriorityUnblocked()
            throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(2, 512L, 128)) {
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            1, 0, 0, true, false, TerrainCoordinatorTest::dummyExtracted));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.pendingUploadCount() < 1 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(1, coordinator.pendingUploadCount());
            assertTrue(
                    coordinator.pendingUploadBytes() >= 512L,
                    "Completed section payload bytes must be tracked");

            // Byte watermark reached -> background submission rejected even though count (1) < 128
            assertEquals(
                    TerrainCoordinator.SubmitResult.REJECTED_PENDING_UPLOAD_CAP,
                    coordinator.submitSection(
                            2, 0, 0, true, false, TerrainCoordinatorTest::dummyExtracted));

            // Priority lane must bypass byte-watermark backpressure and drain immediately
            coordinator.enqueueSection(0, 0, 2, true, TerrainCoordinatorTest::dummyExtracted);
            boolean foundPriority = false;
            long prioDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!foundPriority && System.nanoTime() < prioDeadline) {
                List<TerrainCoordinator.CompletedSection> drained =
                        coordinator.drainPendingUploads(0);
                foundPriority =
                        drained.stream()
                                .anyMatch(s ->
                                        s.sectionX() == 0
                                                && s.sectionY() == 0
                                                && s.sectionZ() == 2);
                if (!foundPriority) {
                    Thread.sleep(2);
                }
            }
            assertTrue(
                    foundPriority,
                    "Priority mesher must remain unblocked by background byte watermark");

            // Draining background section releases byte watermark
            List<TerrainCoordinator.CompletedSection> bgDrained =
                    coordinator.drainPendingUploads(1);
            assertEquals(1, bgDrained.size());
            assertEquals(0L, coordinator.pendingUploadBytes());
            assertEquals(
                    TerrainCoordinator.SubmitResult.ACCEPTED,
                    coordinator.submitSection(
                            2, 0, 0, true, false, TerrainCoordinatorTest::dummyExtracted));
        }
    }

    @Test
    void enqueueSectionSyncPublishesImmediatelyToPriorityQueueWithoutAsyncLag() {
        try (TerrainCoordinator coordinator =
                new TerrainCoordinator(1, TerrainCoordinator.MAX_PENDING_UPLOAD_BYTES, 128)) {
            coordinator.enqueueSectionSync(3, 4, 5, TerrainCoordinatorTest::dummyExtracted);

            assertTrue(coordinator.isSectionTracked(3, 4, 5));
            TerrainCoordinator.CompletedSection ready = coordinator.pollSyncUpload();
            assertNotNull(
                    ready,
                    "Render-thread compileSync section must be immediately ready for same-frame GPU upload");
            assertEquals(3, ready.sectionX());
            assertEquals(4, ready.sectionY());
            assertEquals(5, ready.sectionZ());
            assertNotNull(ready.packed());
            assertFalse(coordinator.isSectionTracked(3, 4, 5));
        }
    }
}
