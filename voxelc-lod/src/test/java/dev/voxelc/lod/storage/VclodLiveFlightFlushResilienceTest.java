package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD tests for {@link VclodRegionDiskCache} live-flight read/write resilience:
 *
 * <ul>
 *   <li>Brand-new unbaked regions must NOT falsely trip {@code hasPreExistingDiskData} on section
 *       #2;
 *   <li>Long unbaked flight flushes must trim clean RAM regions within {@code
 *       MAX_CLEAN_RAM_REGIONS};
 *   <li>Delayed flushes beyond {@code 256c/512c} from live camera must still persist all 4 pyramid
 *       tiers;
 *   <li>Idempotent fast L1-only {@code close()} persists dirty pages within {@code <= 250 ms} and
 *       reopening automatically backfills missing {@code LOD 2..4} parents asynchronously;
 *   <li>Multi-page async flush sweeps yield to concurrent {@code LoadDeque} horizon reads between
 *       pages.
 * </ul>
 */
final class VclodLiveFlightFlushResilienceTest {

    private static VclodCodec.RegionEntry smallLod1Entry(int sx, int sy, int sz) {
        int[] quads = {
            (2 << 20) | (3 << 16) | (3 << 12) | (sx & 7), 1 | (3 << QuadData.POROSITY_AO2_SHIFT)
        };
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                (short) 0x7FFF,
                (byte) 0xF0,
                quads,
                pal);
    }

    @Test
    void brandNewRegionWithMultipleSmallSectionsDoesNotFalselyDeferFlushAsPreExisting(
            @TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Stage 10 tiny sections (< 128 KiB total) into a brand-new unbaked page (2, 0).
            // Previously section #1 added rKey to knownRegionKeys, causing section #2 to falsely
            // set
            // hasPreExistingDiskData = true and suppress quiescent RD+2 flushing for 60 seconds!
            for (int sy = 0; sy < 10; sy++) {
                cache.putEntry(smallLod1Entry(34, sy, 2), t0 + sy);
            }
            assertFalse(
                    cache.hasPersistedRegion(4, 0),
                    "Unflushed brand-new region must not report persisted");

            cache.updateCameraBounds(
                    0, 0, 12); // Page (2,0) starts at chunk 32 -> dist 32 > RD+2 (14)
            int flushed = cache.flushDueRegions(t0 + 1_000_000L);
            assertEquals(
                    1,
                    flushed,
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
            assertTrue(
                    cache.retainedRamRegionCount() <= VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                    "Flushing unbaked exploration regions must enforce MAX_CLEAN_RAM_REGIONS="
                            + VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS
                            + ", got "
                            + cache.retainedRamRegionCount());
        }
    }

    @Test
    void liveFlushBeyond512ChunksFromCameraStillPersistsAllFourPyramidLevels(
            @TempDir Path tempDir) {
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
                assertTrue(
                        store.hasPage(lod, 0, 0),
                        "Live-baked page flushed after teleport must persist LOD "
                                + lod
                                + " without silent drop");
            }
        }
    }

    @Test
    void fastLod1ExitCloseIsIdempotentPreservesPagesAndBackfillsParentsOnReopen(
            @TempDir Path tempDir) throws Exception {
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
        assertTrue(
                firstCloseMs <= 250.0,
                "Fast L1-only close() must complete <= 250 ms, took " + firstCloseMs + " ms");

        // Second close() must be a strict zero-work idempotent no-op!
        long c1 = System.nanoTime();
        cache.close();
        double secondCloseMs = (System.nanoTime() - c1) / 1_000_000.0;
        assertEquals(
                writesAfterFirstClose,
                cache.totalDiskWrites(),
                "Repeated close() must be idempotent");
        assertTrue(
                secondCloseMs < 20.0,
                "Repeated close() must return immediately, took " + secondCloseMs + " ms");

        // Reopen: all 8 L1 pages must survive, and background rollup must automatically backfill
        // L2..L4!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            VclodPyramidDiskStore store = reopened.pyramidStore();
            for (int p = 0; p < 8; p++) {
                assertTrue(
                        store.hasPage(1, p * 2, 0),
                        "Fast L1-only close() must persist LOD 1 quadrant for page " + p);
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
            assertTrue(
                    allParentsReady,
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

            // Trigger async sweep (now yields page-by-page) AND immediately request cold load of
            // page (20, 0).
            cache.scheduleDueFlushesAsync(t0 + 10_000_000_000L);
            cache.requestAsyncLod1RegionLoad(20 << 1, 0);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!cache.isRegionLoadedInRam(20 << 1, 0) && System.nanoTime() < deadline) {
                Thread.sleep(2L);
            }
            assertTrue(
                    cache.isRegionLoadedInRam(20 << 1, 0),
                    "Concurrent cold load must complete promptly while multi-page async flush yields between pages");

            // All 6 dirty pages must eventually finish flushing via continuation tasks!
            while (cache.pendingDirtyRegionCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertEquals(
                    0,
                    cache.pendingDirtyRegionCount(),
                    "Continuation flush tasks must drain all 6 dirty pages after yielding to loads");
        }
    }

    @Test
    void rollupLodLevelCooperativelyAbortsWhenPreempted() {
        List<VclodV5Codec.PageNodeEntry> children = new ArrayList<>();
        int[] quads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        for (int cx = 0; cx < 8; cx++) {
            for (int cz = 0; cz < 8; cz++) {
                long nk = PackedNodeKey.fromSection(0, cx, 4, cz);
                children.add(
                        new VclodV5Codec.PageNodeEntry(
                                nk,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                (short) 0x7FFF,
                                (short) 64,
                                (short) 79,
                                quads,
                                new int[0],
                                pal));
            }
        }
        AtomicInteger polls = new AtomicInteger();
        List<VclodV5Codec.PageNodeEntry> aborted =
                VclodV5Codec.rollupLodLevel(children, 2, () -> polls.incrementAndGet() >= 3);
        assertTrue(aborted.isEmpty(), "Cooperative abortCheck must stop rollup promptly");
        List<VclodV5Codec.PageNodeEntry> full =
                VclodV5Codec.rollupLodLevel(children, 2, () -> false);
        assertFalse(full.isEmpty(), "Non-aborted rollup must produce LOD 2 parent super-nodes");
    }

    @Test
    void asyncWarmPreExistingSmallDeltaFlushesPromptlyAfterQuietSettle(@TempDir Path tempDir)
            throws Exception {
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
            assertTrue(
                    reopened.hasDirtyRegionInPage(0, 0),
                    "Warm small delta within coalesce window must not flush prematurely");

            // After quiet settle (>= 5s) with no new writes: async live flush must roll up instead
            // of waiting 60s!
            reopened.scheduleDueFlushesAsync(t0 + 6_000_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (reopened.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    reopened.hasDirtyRegionInPage(0, 0),
                    "Warm small delta outside RD+2 must flush after quiet settle instead of blocking coarsening 60s");
        }
    }

    @Test
    void asyncDirtyOuterQuadrantOnPageTouchingRdPlus2FlushesAtQuadrantGranularity(
            @TempDir Path tempDir) throws Exception {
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
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Outer dirty quadrant (0,1) must flush even when sibling clean quadrant (0,0) touches RD+2");
        }
    }

    @Test
    void agedInRdBrandNewPagesFlushAsynchronouslyInThreeToSixSeconds(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(8, 8, 12); // Page (0,0) and (1,0) are inside RD!
            cache.putEntry(smallLod1Entry(2, 4, 2), t0);

            // At +1s: still coalesced in RAM.
            cache.scheduleDueFlushesAsync(t0 + 1_000_000_000L);
            Thread.sleep(40L);
            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "In-RD brand-new page within 3s quiet settle should remain coalesced");

            // At +3.5s quiet: must flush asynchronously on I/O worker instead of waiting 9-18s!
            cache.scheduleDueFlushesAsync(t0 + 3_500_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Quiet in-RD brand-new page must flush asynchronously after 3s");
            assertEquals(
                    1L, cache.totalDiskWrites(), "Single coalesced write keeps write-amp ~1.0x");

            // Continuous updates on page (1,0) inside RD must flush by 6.5s max-age (not 18s).
            for (int sec = 0; sec <= 6; sec++) {
                cache.putEntry(
                        smallLod1Entry(18 + (sec & 3), 4 + (sec / 4), 2),
                        t0 + sec * 1_000_000_000L);
            }
            cache.scheduleDueFlushesAsync(t0 + 6_500_000_000L);
            long maxAgeDeadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(1, 0) && System.nanoTime() < maxAgeDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(1, 0),
                    "Continuously updated in-RD brand-new page must flush by 6s max-age instead of piling up until close()");
        }
    }

    @Test
    void unloadFlushAllAsyncSkipsWarmPassiveDeltasAndFastCloseCompletesUnder65Ms(
            @TempDir Path tempDir) {
        // Seed 4 warm pages in the 24..64 KiB compressed band (previously deferred in runtime but
        // dumped at close()).
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            for (int px = 0; px < 4; px++) {
                for (int cz = 0; cz < 16; cz++) {
                    for (int cx = 0; cx < 12; cx++) {
                        seeder.putEntry(
                                variedLod1Entry((px << 4) + cx, 4, cz, px * 31 + cx * 7 + cz, 32),
                                1_000L);
                    }
                }
            }
            seeder.flushAllSync();
            VclodPyramidDiskStore st = seeder.pyramidStore();
            for (int px = 0; px < 4; px++) {
                int diskBytes =
                        st.sumLod1CompressedBytesForPage(px, 0)
                                + st.pageCompressedBytes(2, px, 0)
                                + st.pageCompressedBytes(3, px, 0)
                                + st.pageCompressedBytes(4, px, 0);
                assertTrue(
                        diskBytes >= 24 * 1024,
                        "Seeded warm page " + px + " must be >= 24 KiB, got " + diskBytes);
            }
        }

        // Reopen warm cache: touch passive deltas on warm pages 0..2, real syncEdit on page 3, and
        // brand-new page 5.
        VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir);
        warm.updateCameraBounds(8, 8, 12);
        long now = System.nanoTime();
        for (int px = 0; px < 3; px++) {
            warm.putEntry(variedLod1Entry((px << 4) + 1, 4, 1, 900 + px, 16), now, false);
        }
        warm.putEntry(
                variedLod1Entry((3 << 4) + 1, 5, 1, 7777, 16), now, true); // real player syncEdit
        warm.putEntry(smallLod1Entry((5 << 4) + 2, 4, 2), now, false); // brand-new unpersisted page

        // Mimic ClientFramePipeline.resetGpuAndVisibility(true) immediately followed by shutdown
        // close()!
        warm.flushAllAsync();
        long closeStart = System.nanoTime();
        warm.close();
        double closeMs = (System.nanoTime() - closeStart) / 1_000_000.0;
        assertTrue(
                closeMs <= 65.0,
                "Unload flushAllAsync() + close() with warm passive deltas must complete <= 65 ms, took "
                        + closeMs
                        + " ms");

        // Reopen and verify brand-new page 5 and syncEdit page 3 both survived cleanly!
        try (VclodRegionDiskCache verify = new VclodRegionDiskCache(tempDir)) {
            assertTrue(
                    verify.pyramidStore().hasPage(1, 5 * 2, 0),
                    "Brand-new unpersisted page must survive fast unload+close");
            List<VclodCodec.RegionEntry> syncRegion = verify.loadRegion(3 * 2, 0);
            long expectedKey = PackedNodeKey.packLod0((3 << 4) + 1, 5, 1);
            assertTrue(
                    syncRegion.stream()
                            .anyMatch(e -> PackedNodeKey.stripTier(e.sectionKey()) == expectedKey),
                    "Real player syncEdit on warm page must persist across unload+close");
        }
    }

    @Test
    void requestEarlyStopForCloseAbortsLiveCompactionCooperativelyWithoutDataLoss(
            @TempDir Path tempDir) throws Exception {
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        pyramidDir,
                        256L * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L,
                        TestBlockCompressors.identity())) {
            store.configureCompactionPacingForTest(0L, 0L);
            for (int iter = 0; iter < 12; iter++) {
                List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                for (int cx = 0; cx < 4; cx++) {
                    VclodCodec.RegionEntry e = variedLod1Entry(cx, 4, 0, iter * 17 + cx, 32);
                    nodes.add(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.stripTier(e.sectionKey()),
                                    (byte) 1,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 64,
                                    (short) 79,
                                    e.packedVoxelQuads(),
                                    new int[0],
                                    e.biomePalette()));
                }
                store.writePageUnbounded(1, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            }
            store.requestEarlyStopForClose();
            assertEquals(
                    0,
                    store.compactIfFragmented(false),
                    "Live compaction must abort immediately once requestEarlyStopForClose() is set");
            assertEquals(0L, store.totalCompactions());
        }
        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        pyramidDir,
                        256L * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L,
                        TestBlockCompressors.identity())) {
            assertTrue(
                    reopened.hasPage(1, 0, 0),
                    "Aborted compaction must leave all live pages intact on reopen");
        }
    }

    @Test
    void heavyConcurrentFlushAllAsyncFollowedImmediatelyByCloseStaysUnder80MsWithZeroLockStall(
            @TempDir Path tempDir) throws Exception {
        // 1) Pre-seed a multi-segment store (>= 5 segments) so reopen exercises FileChannel
        // scanAndVerifyChannel
        //    and shutdown exercises bounded parallel unmap without Windows PTE teardown spikes.
        Path pyramidDir = tempDir.resolve("pyramid_v5");
        BlockCompressor comp = TestBlockCompressors.identity();
        try (VclodPyramidDiskStore seeder =
                new VclodPyramidDiskStore(
                        pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L, comp)) {
            for (int px = 0; px < 14; px++) {
                List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                for (int cx = 0; cx < 8; cx++) {
                    for (int cz = 0; cz < 8; cz++) {
                        VclodCodec.RegionEntry e =
                                variedLod1Entry((px << 4) + cx, 4, cz, px * 53 + cx * 11 + cz, 192);
                        nodes.add(
                                new VclodV5Codec.PageNodeEntry(
                                        PackedNodeKey.stripTier(e.sectionKey()),
                                        (byte) 1,
                                        (byte) 0,
                                        (byte) 0xF0,
                                        (short) 0x7FFF,
                                        (short) 64,
                                        (short) 79,
                                        e.packedVoxelQuads(),
                                        new int[0],
                                        e.biomePalette()));
                    }
                }
                seeder.writeLod1QuadrantUnbounded(
                        px << 1, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            }
            assertTrue(
                    seeder.liveSegmentCount() >= 5,
                    "Expected >= 5 segments to exercise channel scan + parallel close, got "
                            + seeder.liveSegmentCount());
        }

        // 2) Open VclodRegionDiskCache, hammer concurrent async reads + 12 dirty virgin pages, call
        // flushAllAsync()
        //    and IMMEDIATELY call close(): must NEVER stall on page.ioMonitor / ioOwnerLock and
        // finish <= 80 ms!
        VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, comp);
        cache.updateCameraBounds(0, 0, 12);
        long now = System.nanoTime();
        for (int px = 0; px < 14; px++) {
            cache.requestAsyncLod1RegionLoad(px << 1, 0);
        }
        for (int p = 20; p < 32; p++) {
            for (int q = 0; q < 4; q++) {
                int cx = (p << 4) + ((q & 1) << 3) + 1;
                int cz = ((q >>> 1) << 3) + 1;
                cache.putEntry(variedLod1Entry(cx, 4, cz, p * 97 + q, 24), now, false);
            }
        }
        cache.flushAllAsync();
        long closeStart = System.nanoTime();
        cache.close();
        double closeMs = (System.nanoTime() - closeStart) / 1_000_000.0;
        assertTrue(
                closeMs <= 80.0,
                "Concurrent flushAllAsync() + immediate close() under heavy dirty/read load must finish <= 80 ms, took "
                        + closeMs
                        + " ms");

        // 3) Reopen via scanAndVerifyChannel and confirm pre-seeded segments + flushed data are
        // 100% readable!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir, comp)) {
            for (int px = 0; px < 14; px++) {
                assertTrue(
                        reopened.pyramidStore().hasPage(1, px << 1, 0),
                        "Pre-seeded multi-segment page "
                                + px
                                + " must survive channel-scan mount and parallel close");
            }
        }
    }

    @Test
    void virginFrontierInRdPagesFlushAtShortQuietWindowWhileWarmPagesStayDeferred(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(8, 8, 12);
            cache.putEntry(smallLod1Entry(2, 4, 2), t0);

            // Virgin frontier page (0 disk bytes): quiet for 1.6s -> must flush asynchronously
            // BEFORE close()!
            cache.scheduleDueFlushesAsync(t0 + 1_600_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Newly-baked virgin frontier page (existingDiskBytes==0) must flush at ~1.5s quiet age");
        }
    }

    @Test
    void partiallyPersistedFrontierPageStillFlushesNewlyBakedVirginQuadrantAndColumnsPromptly(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Seed Quadrant (0,0) of page (0,0) with >= 24 KiB compressed data and flush to disk,
            // leaving Quadrant (1,0) [cx=8..15, cz=0..7] unpersisted (virgin frontier half of the
            // 16x16 page).
            cache.updateCameraBounds(4, 4, 12);
            for (int cx = 0; cx < 8; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    cache.putEntry(variedLod1Entry(cx, 4, cz, cx * 19 + cz * 7, 96), t0, false);
                    cache.putEntry(variedLod1Entry(cx, 5, cz, cx * 23 + cz * 11, 96), t0, false);
                }
            }
            assertTrue(cache.flushAllSync() >= 1);
            int diskBytes =
                    cache.pyramidStore().sumLod1CompressedBytesForPage(0, 0)
                            + cache.pyramidStore().pageCompressedBytes(2, 0, 0)
                            + cache.pyramidStore().pageCompressedBytes(3, 0, 0)
                            + cache.pyramidStore().pageCompressedBytes(4, 0, 0);
            assertTrue(
                    diskBytes >= 24 * 1024,
                    "Seeded Quadrant 0 must exceed 24 KiB warm-defer floor, got " + diskBytes);
            assertFalse(cache.hasPersistedRegion(1, 0), "Quadrant (1,0) must still be unpersisted");

            // Fly into Quadrant (1,0): stage brand-new virgin columns whose raw bytes (< 3 *
            // diskBytes)
            // previously tripped page-level warmDeltaDeferred for 180 seconds!
            long t1 = t0 + 1_000_000_000L;
            cache.putEntry(smallLod1Entry(10, 4, 2), t1, false);
            cache.putEntry(smallLod1Entry(14, 4, 6), t1, false);
            assertTrue(cache.hasDirtyRegionInPage(0, 0));

            // Move camera outside RD+2 and schedule async due flushes after 3.5s quiet settle.
            cache.updateCameraBounds(40, 4, 12);
            cache.scheduleDueFlushesAsync(t1 + 3_500_000_000L);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Newly-baked virgin Quadrant (1,0) on a partially-persisted page must NOT be deferred 180s by warmDeltaDeferred");
            assertTrue(
                    cache.hasPersistedRegion(1, 0),
                    "Quadrant (1,0) must be persisted and rolled up into LOD 2..4 promptly");
            assertTrue(
                    cache.loadSuperNodePageSync(2, 0, 0).stream()
                            .anyMatch(n ->
                                    PackedNodeKey.originSectionX(n.nodeKey()) == 8
                                            || PackedNodeKey.originSectionX(n.nodeKey()) == 12),
                    "LOD 2 page (0,0) must include rolled-up super-nodes for newly baked Quadrant (1,0)");

            // Contrast: a small passive rewrite on ALREADY-persisted column (2, 2) must STILL stay
            // deferred!
            long t2 = t1 + 10_000_000_000L;
            cache.putEntry(variedLod1Entry(2, 4, 2, 999, 8), t2, false);
            assertTrue(cache.hasDirtyRegionInPage(0, 0));
            cache.scheduleDueFlushesAsync(t2 + 5_000_000_000L);
            Thread.sleep(50L);
            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Passive rewrite of an already-persisted column must still remain warmDeltaDeferred");
        }
    }

    @Test
    void backfilledMissingColumnSurvivesCleanRamEvictionToctouAndFlushesToDiskAndL4(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        // 1) Seed half of Quadrant (0,0) [cx=0..3, cz=0..7] with >= 24 KiB compressed data (leaving
        // cx=4..7 MISSING!),
        //    flush to disk, and reopen fresh so Quadrant (0,0) has persisted disk data.
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.updateCameraBounds(4, 4, 12);
            for (int cx = 0; cx < 4; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    seeder.putEntry(variedLod1Entry(cx, 4, cz, cx * 29 + cz * 13, 120), t0, false);
                    seeder.putEntry(variedLod1Entry(cx, 5, cz, cx * 37 + cz * 17, 120), t0, false);
                }
            }
            assertTrue(seeder.flushAllSync() >= 1);
            int diskBytes =
                    seeder.pyramidStore().sumLod1CompressedBytesForPage(0, 0)
                            + seeder.pyramidStore().pageCompressedBytes(2, 0, 0)
                            + seeder.pyramidStore().pageCompressedBytes(3, 0, 0)
                            + seeder.pyramidStore().pageCompressedBytes(4, 0, 0);
            assertTrue(
                    diskBytes >= 24 * 1024,
                    "Seeded partial quadrant must exceed 24 KiB floor, got " + diskBytes);
        }

        // 2) Reopen, warm Quadrant (0,0) into RAM, then simulate clean-RAM LRU eviction
        // (tryEvictCleanRam)
        //    racing ahead of an in-flight LANE_CODEC worker that commits missing column (5, 3) via
        // putColumnAtomic!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.updateCameraBounds(5, 3, 16);
            reopened.requestAsyncLod1RegionLoad(0, 0);
            long loadDeadline = System.nanoTime() + 5_000_000_000L;
            while (!reopened.isLod1RegionLoadedInRam(0, 0) && System.nanoTime() < loadDeadline) {
                Thread.sleep(5L);
            }
            assertTrue(reopened.isLod1RegionLoadedInRam(0, 0));
            assertTrue(reopened.hasLoadedColumnLod1Data(0, 0));
            assertFalse(
                    reopened.hasLoadedColumnLod1Data(5, 3),
                    "Column (5,3) must initially be missing on disk");

            // Force clean-RAM eviction of page (0,0) BEFORE the worker commits column (5,3)!
            assertTrue(reopened.evictCleanPageRamForTest(0, 0), "Clean-RAM eviction must succeed");
            assertFalse(
                    reopened.isLod1RegionLoadedInRam(0, 0),
                    "Clean-RAM eviction must unload Quadrant (0,0)");

            // Worker completes putColumnAtomic for genuinely missing column (5,3) (non-syncEdit).
            long t1 = t0 + 1_000_000_000L;
            reopened.putColumnAtomic(5, 3, 0, 8, List.of(smallLod1Entry(5, 4, 3)), t1, false);

            // Live background flush MUST settle and roll up in-RD expanding backfill once quiet
            // (never deferred 180s!).
            reopened.scheduleDueFlushesAsync(t1 + 8_500_000_000L);
            long flushDeadline = System.nanoTime() + 5_000_000_000L;
            while (reopened.hasDirtyRegionInPage(0, 0) && System.nanoTime() < flushDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    reopened.hasDirtyRegionInPage(0, 0),
                    "Backfilled missing column after clean-RAM eviction must NOT be silently deferred");
            assertTrue(
                    reopened.totalBytesWritten() > 0L,
                    "Backfilled missing column must actually write to disk (never generated>0, written=0)");
        }

        // 3) Reopen again and verify column (5,3) survived on disk AND is rolled up into LOD 2..4!
        try (VclodRegionDiskCache verify = new VclodRegionDiskCache(tempDir)) {
            verify.requestAsyncLod1RegionLoad(0, 0);
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (!verify.isLod1RegionLoadedInRam(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertTrue(
                    verify.hasLoadedColumnLod1Data(5, 3),
                    "Missing column (5,3) backfilled after clean-RAM eviction MUST persist across reopen");
            assertTrue(
                    verify.loadSuperNodePageSync(2, 0, 0).stream()
                            .anyMatch(n -> PackedNodeKey.originSectionX(n.nodeKey()) == 4),
                    "LOD 2 super-node covering cx=4..7 must be rolled up on disk");
        }
    }

    @Test
    void tricklingInRdBackfillCoalescesToBoundWriteAmpWhileBulkExpansionFlushesPromptly(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        // Seed warm page (0,0) with >= 40 KiB persisted on disk (columns cx=0..3, cz=0..7).
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.updateCameraBounds(4, 4, 16);
            for (int cx = 0; cx < 4; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    seeder.putEntry(variedLod1Entry(cx, 4, cz, cx * 29 + cz * 13, 140), t0, false);
                    seeder.putEntry(variedLod1Entry(cx, 5, cz, cx * 37 + cz * 17, 140), t0, false);
                }
            }
            assertTrue(seeder.flushAllSync() >= 1);
        }

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(4, 4, 16);
            cache.requestAsyncLod1RegionLoad(0, 0);
            long loadDeadline = System.nanoTime() + 5_000_000_000L;
            while (!cache.isLod1RegionLoadedInRam(0, 0) && System.nanoTime() < loadDeadline) {
                Thread.sleep(5L);
            }
            // Trickle 6 missing columns spaced 3s apart (18s total) -> MUST NOT trigger repeated
            // O(N^2) RMW flushes!
            long now = t0 + 1_000_000_000L;
            for (int i = 0; i < 6; i++) {
                cache.putColumnAtomic(4, i, 0, 8, List.of(smallLod1Entry(4, 4, i)), now, false);
                now += 3_000_000_000L;
                cache.scheduleDueFlushesAsync(now);
                Thread.sleep(20L);
            }
            assertEquals(
                    0L,
                    cache.totalDiskWrites(),
                    "Small 3s trickles inside RD+2 must coalesce instead of rewriting warm page O(N^2) times");

            // Bulk backfill exceeding geometric growth floor (>= max(128 KiB, maxPrevDiskBytes))
            // MUST flush within 3s!
            for (int cx = 5; cx < 8; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    cache.putEntry(
                            variedLod1Entry(cx, 4, cz, 500 + cx * 31 + cz * 19, 450), now, false);
                    cache.putEntry(
                            variedLod1Entry(cx, 5, cz, 700 + cx * 31 + cz * 19, 450), now, false);
                }
            }
            cache.scheduleDueFlushesAsync(now + 3_000_000_000L);
            long flushDeadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < flushDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Bulk in-RD hole repair meeting geometric doubling threshold must flush promptly within 3s");
            double writeAmp =
                    (double) cache.totalBytesWritten() / Math.max(1L, cache.totalBytesGenerated());
            assertTrue(
                    writeAmp <= 2.5,
                    "Coalesced geometric flush must keep write amplification <= 2.5x, got "
                            + writeAmp);
        }
    }

    @Test
    void commitFlushClearsUntouchedQuadrantsAndReanchorsPostSnapshotDirtyState() {
        PyramidPageRecord page =
                new PyramidPageRecord(0, 0, VclodRegionDiskCache.packRegionKey(0, 0));
        long t0 = 1_000_000_000L;
        long tMid = 10_000_000_000L;

        // Stage substantial data in both q=0 (cx=0..3) and q=1 (cx=8..11) at t0.
        for (int cx = 0; cx < 4; cx++) {
            VclodCodec.RegionEntry e0 = variedLod1Entry(cx, 4, 0, cx * 17, 300);
            page.putEntry(
                    0,
                    PackedNodeKey.columnKey(0, cx, 0),
                    new PyramidPageRecord.SectionLodKey(e0.sectionKey(), (byte) 1),
                    e0,
                    t0,
                    false);
            VclodCodec.RegionEntry e1 = variedLod1Entry(8 + cx, 4, 0, cx * 23, 300);
            page.putEntry(
                    1,
                    PackedNodeKey.columnKey(0, 8 + cx, 0),
                    new PyramidPageRecord.SectionLodKey(e1.sectionKey(), (byte) 1),
                    e1,
                    t0,
                    false);
        }
        int q0BytesBeforeSnap = page.quadrant(0).estimatedDirtyBytes;
        assertTrue(q0BytesBeforeSnap > 5_000);
        assertTrue(page.quadrant(1).estimatedDirtyBytes > 5_000);

        PyramidPageRecord.FlushSnapshot snap =
                page.captureDirtyFlushSnapshot(VclodPyramidPageFlusher.DETERMINISTIC_ENTRY_ORDER);
        assertNotNull(snap);
        assertEquals(0b0011, snap.dirtyQuadrantMask());

        // Simulate one tiny chunk arriving in q=0 ONLY while flush is in-flight at tMid (q=1
        // untouched).
        VclodCodec.RegionEntry postSnapTiny = smallLod1Entry(5, 4, 0);
        page.putEntry(
                0,
                PackedNodeKey.columnKey(0, 5, 0),
                new PyramidPageRecord.SectionLodKey(postSnapTiny.sectionKey(), (byte) 1),
                postSnapTiny,
                tMid,
                false);

        int remainingDirty = page.commitFlush(snap, 1 << 1, 1L, 40_000L, true);
        assertEquals(
                1,
                remainingDirty,
                "Only q=0 received post-snapshot mutations; untouched q=1 must be cleared on commitFlush");
        assertFalse(
                page.quadrant(1).dirty,
                "Untouched q=1 must not stay dirty and trigger redundant re-encodes");
        assertEquals(0, page.quadrant(1).estimatedDirtyBytes);
        assertTrue(
                page.quadrant(0).dirty,
                "q=0 received post-snapshot chunk and must stay dirty so zero data is lost");
        assertEquals(
                postSnapTiny.rawByteEstimate(),
                page.quadrant(0).estimatedDirtyBytes,
                "q=0 estimatedDirtyBytes must reflect ONLY post-snapshot delta, not pre-flush payload");
        assertEquals(
                tMid,
                page.quadrant(0).firstDirtyNanos,
                "q=0 firstDirtyNanos must re-anchor to post-snapshot arrival so maxAgeDue does not machine-gun reflush");
    }

    @Test
    void persistedPageOutsideRdWithAllFourQuadrantsDirtyRespectsQuietSettleWindow(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(8, 8, 16);
            for (int cx = 0; cx < 16; cx += 4) {
                for (int cz = 0; cz < 16; cz += 4) {
                    cache.putEntry(variedLod1Entry(cx, 4, cz, cx * 31 + cz * 17, 250), t0, false);
                }
            }
            assertTrue(cache.flushAllSync() >= 1);
            long writesAfterInitial = cache.totalDiskWrites();

            // Fly outside RD+2 of page (0,0), then stage small new unpersisted columns across all 4
            // quadrants.
            // Within 200ms (< 1.5s quiet settle window), a persisted page must coalesce instead of
            // RMW-thrashing.
            cache.updateCameraBounds(80, 80, 12);
            long t1 = t0 + 5_000_000_000L;
            cache.putEntry(smallLod1Entry(1, 4, 1), t1, false);
            cache.putEntry(smallLod1Entry(9, 4, 1), t1, false);
            cache.putEntry(smallLod1Entry(1, 4, 9), t1, false);
            cache.putEntry(smallLod1Entry(9, 4, 9), t1, false);
            cache.scheduleDueFlushesAsync(t1 + 200_000_000L);
            Thread.sleep(250L);
            assertEquals(
                    writesAfterInitial,
                    cache.totalDiskWrites(),
                    "Persisted page outside RD+2 must still honor quiet settle window even when 4 quadrants are dirty");

            // Once quiet settle window (2s >= 1.5s) elapses, the coalesced outside-RD update MUST
            // flush promptly.
            cache.scheduleDueFlushesAsync(t1 + 2_000_000_000L);
            long flushDeadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < flushDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Coalesced outside-RD update must persist promptly after quiet settle window");
        }
    }

    @Test
    void hasDirtyLod1PageIsWaitFreeAndPartialQuadrantNewColumnSurvivesDirtyLoadRace(
            @TempDir Path tempDir) throws Exception {
        // Seed half of Quadrant (0,0) [cx=0..3, cz=0..7] with >= 24 KiB compressed data, leaving
        // cx=4..7 UNPERSISTED on disk.
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    seeder.putEntry(variedLod1Entry(cx, 4, cz, cx * 29 + cz * 13, 140), 1_000L);
                    seeder.putEntry(variedLod1Entry(cx, 5, cz, cx * 37 + cz * 17, 140), 1_000L);
                }
            }
            seeder.flushAllSync();
        }

        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tempDir)) {
            warm.updateCameraBounds(4, 4, 12);
            long now = System.nanoTime();
            // Stage brand-new unpersisted column (6, 1) BEFORE disk load finishes (so
            // persistedLod1ColMaskKnown == false, fullLod1InRam == false).
            warm.putColumnAtomic(6, 1, 0, 8, List.of(smallLod1Entry(6, 4, 1)), now, false);

            // [R8-B1] Wait-free contract: hasDirtyLod1Page MUST NEVER block on page.stateLock!
            var scopeField = VclodRegionDiskCache.class.getDeclaredField("activeScope");
            scopeField.setAccessible(true);
            VclodRegionScopeState scope = (VclodRegionScopeState) scopeField.get(warm);
            PyramidPageRecord page = scope.getPage(0, 0);
            assertNotNull(page);
            var lockHeld = new java.util.concurrent.CountDownLatch(1);
            var releaseLock = new java.util.concurrent.CountDownLatch(1);
            Thread holder =
                    new Thread(() -> {
                        synchronized (page.stateLock) {
                            lockHeld.countDown();
                            try {
                                releaseLock.await(5, java.util.concurrent.TimeUnit.SECONDS);
                            } catch (InterruptedException _) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    });
            holder.start();
            assertTrue(lockHeld.await(2, java.util.concurrent.TimeUnit.SECONDS));
            try {
                boolean dirty =
                        java.util.concurrent.CompletableFuture.supplyAsync(
                                        () -> warm.hasDirtyLod1Page(0, 0))
                                .get(250, java.util.concurrent.TimeUnit.MILLISECONDS);
                assertTrue(
                        dirty, "Unproven dirty partial quadrant MUST report hasDirtyLod1Page=true");
            } finally {
                releaseLock.countDown();
                holder.join(2_000L);
            }

            // [R8-B2] Disk decode racing while qd.dirty==true MUST still record exact disk column
            // mask and flag unpersisted column (6, 1) for prompt flush & L2 rollup (never 180s
            // deferred with writes=0).
            warm.requestAsyncLod1RegionLoad(0, 0);
            long loadDeadline = System.nanoTime() + 5_000_000_000L;
            while (!warm.isLod1RegionLoadedInRam(0, 0) && System.nanoTime() < loadDeadline) {
                Thread.sleep(5L);
            }
            assertTrue(warm.isColumnKnownBackedByLod1(0, 0));
            assertTrue(
                    warm.isColumnKnownMissingLod1(7, 1),
                    "finishDiskLoad while qd.dirty==true must still publish exact persisted"
                            + " column mask");
            warm.scheduleDueFlushesAsync(now + 8_500_000_000L);
            long flushDeadline = System.nanoTime() + 5_000_000_000L;
            while (warm.hasDirtyRegionInPage(0, 0) && System.nanoTime() < flushDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    warm.hasDirtyRegionInPage(0, 0),
                    "New column (6, 1) in partially-persisted warm quadrant must flush promptly");
            assertTrue(warm.totalBytesWritten() > 0L);
            assertTrue(
                    warm.loadSuperNodePageSync(2, 0, 0).stream()
                            .anyMatch(n -> PackedNodeKey.originSectionX(n.nodeKey()) == 4),
                    "Flushed column (6, 1) must roll up into L2 super-node covering cx=4..7");

            // Purely passive rewrite of an already-persisted column (0, 0) on a warm page with
            // known persisted column mask must NOT deadlock L2..L4 coarsening for 180s, while a
            // genuinely new unpersisted column (7, 1) immediately re-engages the coarsen fence.
            warm.putColumnAtomic(
                    0, 0, 0, 4, List.of(variedLod1Entry(0, 3, 0, 111, 200)), now + 9_000_000_000L);
            assertTrue(warm.hasDirtyRegionInPage(0, 0));
            assertFalse(
                    warm.hasDirtyLod1Page(0, 0),
                    "Warm passive rewrite of already-persisted column must not block coarsening");
            warm.putColumnAtomic(
                    7, 1, 0, 4, List.of(variedLod1Entry(7, 3, 1, 222, 200)), now + 9_100_000_000L);
            assertTrue(
                    warm.hasDirtyLod1Page(0, 0),
                    "New unpersisted column (7, 1) must immediately re-engage hasDirtyLod1Page");
        }
    }

    private static VclodCodec.RegionEntry variedLod1Entry(
            int sx, int sy, int sz, int salt, int quadCount) {
        int[] quads = new int[quadCount * 2];
        for (int i = 0; i < quadCount; i++) {
            int x = (i + salt) & 7;
            int y = ((i >>> 3) + salt) & 7;
            int z = ((i >>> 6) + salt) & 7;
            quads[i * 2] = (x << 20) | (y << 16) | (z << 12) | ((salt + i) & 0xFFF);
            quads[i * 2 + 1] = ((salt * 31 + i) & 0x7FFF) | (3 << QuadData.POROSITY_AO2_SHIFT);
        }
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                (short) 0x7FFF,
                (byte) 0xF0,
                quads,
                pal);
    }
}
