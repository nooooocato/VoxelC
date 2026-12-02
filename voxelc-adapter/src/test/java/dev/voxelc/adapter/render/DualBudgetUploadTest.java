package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.SubchunkExtractor;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.core.meshing.SectionSnapshot;
import dev.voxelc.core.meshing.VoxelCoords;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for FR-3: dual-gated main-thread upload budget ({@code 2.0 ms} default time budget +
 * {@code 75%} staging slab watermark) with guaranteed minimum 1-section progress.
 */
final class DualBudgetUploadTest {

    private static TerrainCoordinator.CompletedSection dummyCompleted(int sx, int sy, int sz, long epoch) {
        SectionSnapshot snapshot = new SectionSnapshot(
                new boolean[VoxelCoords.PADDED_VOLUME],
                new boolean[VoxelCoords.PADDED_VOLUME],
                new boolean[VoxelCoords.PADDED_VOLUME],
                new byte[VoxelCoords.PADDED_VOLUME],
                new int[256],
                0,
                (_, _, _, _) -> new SectionSnapshot.FaceMaterial(0, 0, false));
        return new TerrainCoordinator.CompletedSection(
                sx, sy, sz, epoch,
                new SubchunkExtractor.ExtractedSection(
                        snapshot, new long[VoxelCoords.OCCUPANCY_WORDS], List.of(), 0, 0));
    }

    @Test
    void drainsUpToMaxUploadsWhenWithinTimeAndSlabBudgets() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator()) {
            for (int i = 0; i < 10; i++) {
                coordinator.submitSection(i, 0, 0, true, false, () -> dummyCompleted(0, 0, 0, 0L).extracted());
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (coordinator.pendingUploadCount() < 10 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }

            List<Integer> uploadedX = new ArrayList<>();
            AtomicLong clockNanos = new AtomicLong(1_000_000L);
            int uploaded = SectionUploadController.drainWithDualBudget(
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
            for (int i = 0; i < 5; i++) {
                coordinator.submitSection(i, 0, 0, true, false, () -> dummyCompleted(0, 0, 0, 0L).extracted());
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (coordinator.pendingUploadCount() < 5 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }

            AtomicLong clockNanos = new AtomicLong(0L);
            List<Integer> uploadedX = new ArrayList<>();
            int uploaded = SectionUploadController.drainWithDualBudget(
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
            for (int i = 0; i < 5; i++) {
                coordinator.submitSection(i, 0, 0, true, false, () -> dummyCompleted(0, 0, 0, 0L).extracted());
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (coordinator.pendingUploadCount() < 5 && System.nanoTime() < deadline) {
                Thread.sleep(2);
            }

            AtomicLong stagingUsed = new AtomicLong(6L << 20); // Already at 75% watermark!
            List<Integer> uploadedX = new ArrayList<>();
            int uploaded = SectionUploadController.drainWithDualBudget(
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

            assertEquals(1, uploaded, "Must guarantee at least 1 section even if slab watermark is reached");
            assertTrue(coordinator.pendingUploadCount() == 4);
        }
    }
}
