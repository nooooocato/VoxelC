package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.schema.meshing.SectionSnapshot;
import dev.voxelc.schema.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for FR-3: dual-gated main-thread upload budget ({@code 2.0 ms} default time budget +
 * {@code 75%} staging slab watermark) with guaranteed minimum 1-section progress.
 */
final class DualBudgetUploadTest {

    private static TerrainCoordinator.CompletedSection dummyCompleted(
            int sx, int sy, int sz, long epoch) {
        SectionSnapshot snapshot =
                new SectionSnapshot(
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new boolean[VoxelCoords.PADDED_VOLUME],
                        new byte[VoxelCoords.PADDED_VOLUME],
                        new int[256],
                        0,
                        (_, _, _, _) -> new SectionSnapshot.FaceMaterial(0, 0, false));
        return new TerrainCoordinator.CompletedSection(
                sx,
                sy,
                sz,
                epoch,
                new SubchunkExtractor.ExtractedSection(
                        snapshot, new long[VoxelCoords.OCCUPANCY_WORDS], List.of(), 0, 0));
    }

    private static void submitAndWait(TerrainCoordinator coordinator, int count) throws Exception {
        int accepted = 0;
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (accepted < count && System.nanoTime() < deadline) {
            TerrainCoordinator.SubmitResult res =
                    coordinator.submitSection(
                            accepted,
                            0,
                            0,
                            true,
                            false,
                            () -> dummyCompleted(0, 0, 0, 0L).extracted());
            if (res == TerrainCoordinator.SubmitResult.ACCEPTED) {
                accepted++;
            } else {
                Thread.sleep(1);
            }
        }
        assertEquals(count, accepted, "All sections must be accepted into coordinator");
        while (coordinator.pendingUploadCount() < count && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        assertEquals(count, coordinator.pendingUploadCount());
    }

    @Test
    void defaultUploadTimeBudgetEnforcesSubPointThreeFiveMillisecondDrainCap() {
        assertTrue(
                SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS <= 350_000L,
                "Render-Thread staging drain budget must be <= 0.35 ms/f (350,000 ns), got "
                        + SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS);
    }

    @Test
    void drainsUpToMaxUploadsWhenWithinTimeAndSlabBudgets() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            submitAndWait(coordinator, 10);

            List<Integer> uploadedX = new ArrayList<>();
            AtomicLong clockNanos = new AtomicLong(1_000_000L);
            int uploaded =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            6L << 20,
                            () -> 1L << 20,
                            () -> clockNanos.addAndGet(10_000L),
                            sec -> uploadedX.add(sec.sectionX()));

            assertEquals(10, uploaded);
            assertEquals(10, uploadedX.size());
            assertEquals(0, coordinator.pendingUploadCount());
        }
    }

    @Test
    void stopsEarlyOnTimeBudgetAfterUploadingAtLeastOneSection() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            submitAndWait(coordinator, 5);

            AtomicLong clockNanos = new AtomicLong(0L);
            List<Integer> uploadedX = new ArrayList<>();
            int uploaded =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            800_000L,
                            6L << 20,
                            () -> 0L,
                            clockNanos::get,
                            sec -> {
                                uploadedX.add(sec.sectionX());
                                // Simulate first upload taking 1.0 ms (> 0.8 ms budget)
                                clockNanos.addAndGet(1_000_000L);
                            });

            assertEquals(1, uploaded, "Must guarantee at least 1 section then stop on time budget");
            assertEquals(1, uploadedX.size());
            assertEquals(4, coordinator.pendingUploadCount());
        }
    }

    @Test
    void stopsEarlyOnSlabWatermarkAfterUploadingAtLeastOneSection() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            submitAndWait(coordinator, 5);

            AtomicLong stagingUsed = new AtomicLong(6L << 20); // Already at 75% watermark!
            List<Integer> uploadedX = new ArrayList<>();
            int uploaded =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            800_000L,
                            6L << 20,
                            stagingUsed::get,
                            () -> 1_000_000L,
                            sec -> {
                                uploadedX.add(sec.sectionX());
                                stagingUsed.addAndGet(512L << 10);
                            });

            assertEquals(
                    1,
                    uploaded,
                    "Must guarantee at least 1 section even if slab watermark is reached");
            assertTrue(coordinator.pendingUploadCount() == 4);
        }
    }

    @Test
    void syncUploadsNeverDropOnHardStagingCapacityCutoffAndDeliverNextFrame() {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            for (int sx = 0; sx < 4; sx++) {
                int x = sx;
                coordinator.enqueueSectionSync(
                        x, 0, 0, () -> dummyCompleted(x, 0, 0, 0L).extracted());
            }
            assertEquals(4, coordinator.pendingUploadCount());

            AtomicLong stagingUsed = new AtomicLong(0L);
            long hardCap = 4L << 20;
            List<Integer> frame1Uploaded = new ArrayList<>();
            int uploadedFrame1 =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            3L << 20,
                            hardCap,
                            stagingUsed::get,
                            () -> 1_000_000L,
                            sec -> {
                                frame1Uploaded.add(sec.sectionX());
                                // Push staging usage over hardCap after the first upload.
                                stagingUsed.addAndGet(hardCap);
                            });

            assertEquals(1, uploadedFrame1, "Should stop after hitting hard staging capacity");
            assertEquals(List.of(0), frame1Uploaded);
            assertEquals(
                    3,
                    coordinator.pendingUploadCount(),
                    "Remaining sync uploads must stay queued rather than being polled and dropped");

            // Next frame resets staging slab usage; all remaining 3 sync edits must arrive intact.
            stagingUsed.set(0L);
            List<Integer> frame2Uploaded = new ArrayList<>();
            int uploadedFrame2 =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            3L << 20,
                            hardCap,
                            stagingUsed::get,
                            () -> 2_000_000L,
                            sec -> frame2Uploaded.add(sec.sectionX()));

            assertEquals(3, uploadedFrame2);
            assertEquals(List.of(1, 2, 3), frame2Uploaded);
            assertEquals(0, coordinator.pendingUploadCount());
        }
    }

    @Test
    void priorityUploadsNeverDropOnTimeOrWatermarkCutoffAndDeliverNextFrame() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            for (int sx = 10; sx < 14; sx++) {
                int x = sx;
                coordinator.enqueueSection(
                        x, 0, 0, true, () -> dummyCompleted(x, 0, 0, 0L).extracted());
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (coordinator.pendingUploadCount() < 4 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }
            assertEquals(4, coordinator.pendingUploadCount());

            // Frame 1 hits time budget after uploading 1 priority section.
            AtomicLong clockNanos = new AtomicLong(0L);
            List<Integer> allUploaded = new ArrayList<>();
            int uploadedFrame1 =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            500_000L,
                            6L << 20,
                            8L << 20,
                            () -> 0L,
                            clockNanos::get,
                            sec -> {
                                allUploaded.add(sec.sectionX());
                                clockNanos.addAndGet(1_000_000L);
                            });

            assertEquals(1, uploadedFrame1);
            assertEquals(
                    3,
                    coordinator.pendingUploadCount(),
                    "Remaining priority uploads must stay queued after time-budget cutoff");

            // Frame 2 hits staging watermark after uploading 1 more priority section.
            AtomicLong stagingUsed = new AtomicLong(6L << 20);
            int uploadedFrame2 =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            6L << 20,
                            8L << 20,
                            stagingUsed::get,
                            () -> 5_000_000L,
                            sec -> {
                                allUploaded.add(sec.sectionX());
                                stagingUsed.addAndGet(1L << 20);
                            });

            assertEquals(1, uploadedFrame2);
            assertEquals(
                    2,
                    coordinator.pendingUploadCount(),
                    "Remaining priority uploads must stay queued after watermark cutoff");

            // Frame 3 drains the remaining 2 priority sections with zero loss.
            int uploadedFrame3 =
                    SectionUploadController.drainWithDualBudget(
                            coordinator,
                            64,
                            SectionUploadController.DEFAULT_UPLOAD_TIME_BUDGET_NANOS,
                            6L << 20,
                            8L << 20,
                            () -> 0L,
                            () -> 10_000_000L,
                            sec -> allUploaded.add(sec.sectionX()));

            assertEquals(2, uploadedFrame3);
            assertEquals(0, coordinator.pendingUploadCount());
            assertEquals(
                    4,
                    allUploaded.size(),
                    "All 4 priority sections must be delivered across frames");
            assertTrue(allUploaded.containsAll(List.of(10, 11, 12, 13)));
        }
    }
}
