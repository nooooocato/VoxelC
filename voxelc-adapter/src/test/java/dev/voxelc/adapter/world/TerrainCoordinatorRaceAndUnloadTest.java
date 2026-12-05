package dev.voxelc.adapter.world;

import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.core.config.TerrainConfig;
import dev.voxelc.core.layout.QuadDirection;
import dev.voxelc.core.meshing.SectionSnapshot;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD suite locking down Phase 3 Task 1 (FR-C4):
 * dual-point per-section monotonic sequence validation, unconditional {@code syncPendingUploads},
 * {@link TerrainCoordinator#onChunkUnload(int, int)} zombie/leak prevention, and moving
 * {@code installSectionCompileHook} out of {@link VoxelCRegistrySync}.
 */
final class TerrainCoordinatorRaceAndUnloadTest {

    private static SubchunkExtractor.ExtractedSection dummySection(int marker) {
        SubchunkExtractor.BlockClassification solid = new SubchunkExtractor.BlockClassification(
                true, false, FluidQuadExtractor.FluidKind.NONE, 0f, 1.0f, false, false, 0xFF000000 | marker);
        SubchunkExtractor.SubchunkSource source = new SubchunkExtractor.SubchunkSource() {
            @Override
            public SubchunkExtractor.BlockClassification classify(int x, int y, int z) {
                return (x == 0 && y == 0 && z == 0) ? solid : SubchunkExtractor.BlockClassification.AIR;
            }

            @Override
            public int samplePackedLight(int x, int y, int z) {
                return 0xF0;
            }

            @Override
            public SectionSnapshot.FaceMaterial resolveSolidFaceMaterial(int x, int y, int z, QuadDirection dir) {
                return new SectionSnapshot.FaceMaterial(Math.max(1, marker), 0, false);
            }

            @Override
            public List<SubchunkExtractor.StaticModelQuad> extractStaticModelQuads(int x, int y, int z) {
                return List.of();
            }

            @Override
            public boolean shouldRenderFluidFace(int x, int y, int z, QuadDirection dir) {
                return false;
            }
        };
        int[] palette = new int[256];
        java.util.Arrays.fill(palette, 0xFFFFFFFF);
        return SubchunkExtractor.extract(source, palette);
    }

    @Test
    void rejectsStaleBackgroundUploadAtBothCompletionAndSameFrameDrain() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            // Case A: background completes 0.1ms BEFORE compileSync, sitting in pendingUploads
            CountDownLatch bgQueued = new CountDownLatch(1);
            coordinator.enqueueSection(0, 1, 0, () -> {
                SubchunkExtractor.ExtractedSection s = dummySection(111);
                bgQueued.countDown();
                return s;
            });
            // Wait until background item sits in pendingUploads
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.pendingUploadCount() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertTrue(coordinator.pendingUploadCount() >= 1);

            // Synchronous piston/player edit arrives afterwards on same coordinate (0,1,0)
            coordinator.enqueueSectionSync(0, 1, 0, () -> dummySection(222));

            // Point 2 (drain): sync drains first; stale background item in pendingUploads MUST be dropped
            TerrainCoordinator.CompletedSection syncItem = coordinator.pollSyncUpload();
            assertNotNull(syncItem, "Sync edit must land in syncPendingUploads");
            assertNull(coordinator.pollBackgroundUpload(),
                    "Point 2 drain must reject older background upload so it never overwrites sync edit");

            // Case B: background worker still in-flight when sync completes -> rejected at Point 1 completion
            CountDownLatch insideBgWorker = new CountDownLatch(1);
            CountDownLatch releaseBgWorker = new CountDownLatch(1);
            coordinator.submitSection(2, 3, 4, true, false, () -> {
                insideBgWorker.countDown();
                try {
                    releaseBgWorker.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return dummySection(333);
            });
            assertTrue(insideBgWorker.await(5, TimeUnit.SECONDS));

            coordinator.enqueueSectionSync(2, 3, 4, () -> dummySection(444));
            assertNotNull(coordinator.pollSyncUpload());

            releaseBgWorker.countDown();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.inFlightCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertNull(coordinator.pollBackgroundUpload(),
                    "Point 1 completion guard must drop stale in-flight background result before pendingUploads.add");
        }
    }

    @Test
    void multiSectionPistonCompileSyncRoutesToUnboundedSyncQueueSeparateFromBackground() {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            coordinator.enqueueSectionSync(1, 0, 0, () -> dummySection(1));
            coordinator.enqueueSectionSync(1, 1, 0, () -> dummySection(2));
            coordinator.enqueueSectionSync(1, 2, 0, () -> dummySection(3));

            List<TerrainCoordinator.CompletedSection> drained = coordinator.drainPendingUploads(1);
            assertEquals(3, drained.size(),
                    "All 3 sync sections must drain even when background maxUploads is smaller");
        }
    }

    @Test
    void onChunkUnloadDropsQueuedPendingAndInFlightAndPrunesSequenceMap() throws Exception {
        try (TerrainCoordinator coordinator = new TerrainCoordinator(1, 1024L * 1024L, 16)) {
            CountDownLatch inFlightEntered = new CountDownLatch(1);
            CountDownLatch releaseInFlight = new CountDownLatch(1);

            // In-flight worker in chunk column (5, -3)
            coordinator.submitSection(5, 2, -3, true, false, () -> {
                inFlightEntered.countDown();
                try {
                    releaseInFlight.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
                return dummySection(10);
            });
            assertTrue(inFlightEntered.await(5, TimeUnit.SECONDS));

            // Completed sync upload waiting in queue for same chunk column (5, -3)
            coordinator.enqueueSectionSync(5, 4, -3, () -> dummySection(20));
            // Also keep another column (9, 9) alive to prove surgical column cleanup
            coordinator.enqueueSectionSync(9, 0, 9, () -> dummySection(30));

            coordinator.onChunkUnload(5, -3);
            releaseInFlight.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (coordinator.inFlightCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }

            List<TerrainCoordinator.CompletedSection> remaining = coordinator.drainPendingUploads(64);
            assertFalse(remaining.stream().anyMatch(s -> s.sectionX() == 5 && s.sectionZ() == -3),
                    "Unloaded chunk column (5, -3) must never resurrect via queued/pending/in-flight uploads");
            assertTrue(remaining.stream().anyMatch(s -> s.sectionX() == 9 && s.sectionZ() == 9));

            assertEquals(1, coordinator.trackedSequenceMapSize(),
                    "Per-section sequence map must prune unloaded chunk column entries to prevent leaks");
        }
    }

    @Test
    void installSectionCompileHookMovedOutOfRegistrySync() {
        assertThrows(NoSuchMethodException.class,
                () -> VoxelCRegistrySync.class.getDeclaredMethod(
                        "installSectionCompileHook", TerrainCoordinator.class, SectionCompileHooks.class));
        assertTrue(TerrainConfig.DEFAULT_MAX_FRUSTUM_DISTANCE > 0);
    }
}
