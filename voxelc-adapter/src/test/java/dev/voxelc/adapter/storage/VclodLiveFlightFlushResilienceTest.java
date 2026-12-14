package dev.voxelc.adapter.storage;

import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD tests for {@link VclodRegionDiskCache} live-flight read/write resilience:
 * <ul>
 *   <li>Brand-new unbaked regions must NOT falsely trip {@code hasPreExistingDiskData} on section #2;</li>
 *   <li>Long unbaked flight flushes must trim clean RAM regions within {@code MAX_CLEAN_RAM_REGIONS};</li>
 *   <li>Delayed flushes beyond {@code 256c/512c} from live camera must still persist all 4 pyramid tiers;</li>
 *   <li>Idempotent fast L1-only {@code close()} persists dirty pages within {@code <= 250 ms} and
 *       reopening automatically backfills missing {@code LOD 2..4} parents asynchronously;</li>
 *   <li>Multi-page async flush sweeps yield to concurrent {@code LoadDeque} horizon reads between pages.</li>
 * </ul>
 */
final class VclodLiveFlightFlushResilienceTest {

    private static VclodCodec.RegionEntry smallLod1Entry(int sx, int sy, int sz) {
        int[] quads = {
                (2 << 20) | (3 << 16) | (3 << 12) | (sx & 7),
                1 | (3 << dev.voxelc.core.layout.QuadData.POROSITY_AO2_SHIFT)
        };
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz), (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal);
    }

    @Test
    void brandNewRegionWithMultipleSmallSectionsDoesNotFalselyDeferFlushAsPreExisting(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Stage 10 tiny sections (< 128 KiB total) into a brand-new unbaked page (2, 0).
            // Previously section #1 added rKey to knownRegionKeys, causing section #2 to falsely set
            // hasPreExistingDiskData = true and suppress quiescent RD+2 flushing for 60 seconds!
            for (int sy = 0; sy < 10; sy++) {
                cache.putEntry(smallLod1Entry(34, sy, 2), t0 + sy);
            }
            assertFalse(cache.hasPersistedRegion(4, 0), "Unflushed brand-new region must not report persisted");

            cache.updateCameraBounds(0, 0, 12); // Page (2,0) starts at chunk 32 -> dist 32 > RD+2 (14)
            int flushed = cache.flushDueRegions(t0 + 1_000_000L);
            assertEquals(1, flushed,
                    "Brand-new unbaked region with small dirty bytes must flush immediately once outside RD+2");
            assertTrue(cache.hasPersistedRegion(4, 0));
            assertTrue(cache.hasPersistedPyramidPage(2, 0));
        }
    }

    @Test
    void longUnbakedExplorationTrimsCleanRamRegionsAfterFlush(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            int totalPages = 32; // 32 * 4 = 128 distinct 8x8 regions (> MAX_CLEAN_RAM_REGIONS = 96)
            for (int px = 0; px < totalPages; px++) {
                for (int qz = 0; qz < 2; qz++) {
                    for (int qx = 0; qx < 2; qx++) {
                        int cx = (px << 4) + (qx << 3) + 1;
                        int cz = (qz << 3) + 1;
                        cache.putEntry(smallLod1Entry(cx, 4, cz), t0 + px * 1000L);
                    }
                }
                cache.updateCameraBounds((px + 2) * 16, 8, 12);
                cache.flushDueRegions(t0 + 10_000_000_000L);
            }
            cache.flushAllSync();
            assertEquals(0, cache.pendingDirtyRegionCount());
            assertTrue(cache.retainedRamRegionCount() <= VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                    "Flushing unbaked exploration regions must enforce MAX_CLEAN_RAM_REGIONS="
                            + VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS + ", got " + cache.retainedRamRegionCount());
        }
    }

    @Test
    void liveFlushBeyond512ChunksFromCameraStillPersistsAllFourPyramidLevels(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(8, 8, 12);
            cache.putEntry(smallLod1Entry(2, 4, 2), t0);
            cache.putEntry(smallLod1Entry(10, 4, 2), t0);

            // Simulate teleport / fast Elytra moving 600 chunks away BEFORE flush runs!
            cache.updateCameraBounds(608, 8, 12);
            int flushed = cache.flushDueRegions(t0 + 1_000_000L);
            assertEquals(2, flushed);
            VclodPyramidDiskStore store = cache.pyramidStore();
            for (int lod = 1; lod <= 4; lod++) {
                assertTrue(store.hasPage(lod, 0, 0),
                        "Live-baked page flushed after teleport must persist LOD " + lod + " without silent drop");
            }
        }
    }

    @Test
    void fastLod1ExitCloseIsIdempotentPreservesPagesAndBackfillsParentsOnReopen(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
        cache.updateCameraBounds(8, 8, 12);
        // Stage 8 distinct dirty pages in RAM without flushing before close().
        for (int p = 0; p < 8; p++) {
            cache.putEntry(smallLod1Entry(p * 16 + 2, 4, 2), t0);
        }

        long c0 = System.nanoTime();
        cache.close();
        double firstCloseMs = (System.nanoTime() - c0) / 1_000_000.0;
        long writesAfterFirstClose = cache.totalDiskWrites();
        assertTrue(firstCloseMs <= 250.0, "Fast L1-only close() must complete <= 250 ms, took " + firstCloseMs + " ms");

        // Second close() must be a strict zero-work idempotent no-op!
        long c1 = System.nanoTime();
        cache.close();
        double secondCloseMs = (System.nanoTime() - c1) / 1_000_000.0;
        assertEquals(writesAfterFirstClose, cache.totalDiskWrites(), "Repeated close() must be idempotent");
        assertTrue(secondCloseMs < 20.0, "Repeated close() must return immediately, took " + secondCloseMs + " ms");

        // Reopen: all 8 L1 pages must survive, and background rollup must automatically backfill L2..L4!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            VclodPyramidDiskStore store = reopened.pyramidStore();
            for (int p = 0; p < 8; p++) {
                assertTrue(store.hasPage(1, p * 2, 0), "Fast L1-only close() must persist LOD 1 quadrant for page " + p);
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            boolean allParentsReady = false;
            while (System.nanoTime() < deadline) {
                allParentsReady = true;
                for (int p = 0; p < 8; p++) {
                    if (!reopened.hasPyramidPage(2, p, 0)
                            || !reopened.hasPyramidPage(3, p, 0)
                            || !reopened.hasPyramidPage(4, p, 0)) {
                        allParentsReady = false;
                        break;
                    }
                }
                if (allParentsReady) {
                    break;
                }
                Thread.sleep(10L);
            }
            assertTrue(allParentsReady,
                    "Reopening cache after fast L1-only close() must asynchronously backfill LOD 2..4 parents");
        }
    }

    @Test
    void asyncSweepYieldsToHighPriorityLoadsBetweenPages(@TempDir Path tempDir) throws Exception {
        // Pre-seed 1 readable cold page (20, 0) on disk first.
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(smallLod1Entry(20 * 16 + 2, 4, 2), 1L);
            seeder.flushAllSync();
        }
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            long t0 = 1_000_000_000L;
            // Stage 6 brand-new dirty pages (0..5) and make them quiescent outside RD+2.
            for (int p = 0; p < 6; p++) {
                cache.putEntry(smallLod1Entry(p * 16 + 2, 4, 2), t0);
            }
            cache.updateCameraBounds(20 * 16, 0, 12);

            // Trigger async sweep (now yields page-by-page) AND immediately request cold load of page (20, 0).
            cache.scheduleDueFlushesAsync(t0 + 10_000_000_000L);
            cache.requestAsyncLod1RegionLoad(20 << 1, 0);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!cache.isRegionLoadedInRam(20 << 1, 0) && System.nanoTime() < deadline) {
                Thread.sleep(2L);
            }
            assertTrue(cache.isRegionLoadedInRam(20 << 1, 0),
                    "Concurrent cold load must complete promptly while multi-page async flush yields between pages");

            // All 6 dirty pages must eventually finish flushing via continuation tasks!
            while (cache.pendingDirtyRegionCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertEquals(0, cache.pendingDirtyRegionCount(),
                    "Continuation flush tasks must drain all 6 dirty pages after yielding to loads");
        }
    }

    @Test
    void rollupLodLevelCooperativelyAbortsWhenPreempted() {
        List<VclodV5Codec.PageNodeEntry> children = new java.util.ArrayList<>();
        int[] quads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        for (int cx = 0; cx < 8; cx++) {
            for (int cz = 0; cz < 8; cz++) {
                long nk = dev.voxelc.core.layout.PackedNodeKey.fromSection(0, cx, 4, cz);
                children.add(new VclodV5Codec.PageNodeEntry(
                        nk, (byte) 1, (byte) 0, (byte) 0xF0, (short) 0x7FFF,
                        (short) 64, (short) 79, quads, new int[0], pal));
            }
        }
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger();
        List<VclodV5Codec.PageNodeEntry> aborted = VclodV5Codec.rollupLodLevel(
                children, 2, () -> polls.incrementAndGet() >= 3);
        assertTrue(aborted.isEmpty(), "Cooperative abortCheck must stop rollup promptly");
        List<VclodV5Codec.PageNodeEntry> full = VclodV5Codec.rollupLodLevel(children, 2, () -> false);
        assertFalse(full.isEmpty(), "Non-aborted rollup must produce LOD 2 parent super-nodes");
    }

    @Test
    void asyncWarmPreExistingSmallDeltaFlushesPromptlyAfterQuietSettle(@TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(smallLod1Entry(2, 4, 2), t0);
            assertEquals(1, seeder.flushAllSync());
        }
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.updateCameraBounds(200, 200, 12); // Page (0,0) far outside RD+2
            reopened.putEntry(smallLod1Entry(3, 4, 2), t0 + 10L);
            assertTrue(reopened.hasDirtyRegionInPage(0, 0));

            // Immediately at +1s: warm delta stays coalesced
            reopened.scheduleDueFlushesAsync(t0 + 1_000_000_000L);
            Thread.sleep(50L);
            assertTrue(reopened.hasDirtyRegionInPage(0, 0),
                    "Warm small delta within coalesce window must not flush prematurely");

            // After quiet settle (>= 5s) with no new writes: async live flush must roll up instead of waiting 60s!
            reopened.scheduleDueFlushesAsync(t0 + 6_000_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (reopened.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(reopened.hasDirtyRegionInPage(0, 0),
                    "Warm small delta outside RD+2 must flush after quiet settle instead of blocking coarsening 60s");
        }
    }

    @Test
    void asyncDirtyOuterQuadrantOnPageTouchingRdPlus2FlushesAtQuadrantGranularity(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Camera at (-6, -9) with RD=8 -> page (0,0) corner (0,0) is 9 <= 10 (inside RD+2),
            // while dirty outer quadrant (0,1) [cz=8..15] is 17 > 10 (outside RD+2)!
            cache.updateCameraBounds(-6, -9, 8);
            cache.putEntry(smallLod1Entry(2, 4, 14), t0);
            assertTrue(cache.hasDirtyRegionInPage(0, 0));

            cache.scheduleDueFlushesAsync(t0 + 2_000_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(cache.hasDirtyRegionInPage(0, 0),
                    "Outer dirty quadrant (0,1) must flush even when sibling clean quadrant (0,0) touches RD+2");
        }
    }
}
