package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.WorldSectionResidencyTable;
import dev.voxelc.testutil.AllocationAssertions;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for callback-driven {@link VclodHorizonStreamer} column state transitions:
 * queued-then-trimmed / stale-dropped / 85%-arena-rejected / evicted horizon columns must retry
 * instead of remaining permanently stranded in {@code horizonColumns}.
 */
final class VclodHorizonStreamerCallbackTest {

    @TempDir
    Path tempDir;

    @Test
    void droppedRejectedAndEvictedHorizonColumnsRetryAndOnlyConfirmedUploadsTrackAsResident() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(new ConfigTable(), 12, 16.0f, 0.0, 68.0, 0.0, -64, 384);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            long validKey = VclodCodec.packV4SectionKey(6, 4, 0);
            long headlessKey = VclodCodec.packV4SectionKey(7, 0, 0);

            // Seed one valid sky-lit column (6, 0) and one headless unlit underground column (7, 0).
            int[] quads = new int[]{0x00AA0001, 0x00AA0002, 0x00AA0003, 0x00AA0004};
            int[] pal = new int[]{0xFFFFFFFF, 0xFF33AA44};
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    validKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    headlessKey, (byte) 2, (short) 0x7FFF, (byte) 0x00, quads, pal), 2L);

            // First pump(s): dispatches BOTH (6, 4, 0) AND dark/cave-top (7, 0, 0) (never skip uniformLight==0!).
            // Bounded loop avoids 0.35ms PUMP_TIME_BUDGET_NANOS flaking under parallel CI/JaCoCo load.
            int dispatched1 = 0;
            for (int p = 0; p < 4 && dispatched1 < 2; p++) {
                dispatched1 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                        (sx, sy, sz) -> false, diskCache);
            }
            assertEquals(2, dispatched1,
                    "Both sky-lit (6,4,0) and zero-skylight/cave (7,0,0) horizon sections must be dispatched");
            assertEquals(0, streamer.trackedHorizonColumnCount(),
                    "Horizon column must NOT be marked resident before GPU upload confirmation");
            assertEquals(0, streamer.countEmptyTrackedHorizonColumns((sx, sy, sz) -> false, -4, 15),
                    "Unconfirmed columns must never leak into empty tracked horizon holes");

            // Confirm (7, 0, 0) upload so only (6, 4, 0) exercises drop/reject/evict retries below.
            streamer.onSectionUploadOutcome(7, 0, 0, (byte) 2, true, false);
            assertEquals(1, streamer.trackedHorizonColumnCount());

            // While in-flight, another pump must NOT double-dispatch (6, 4, 0).
            int dispatchedWhileInFlight = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(0, dispatchedWhileInFlight, "In-flight horizon column must not be double-dispatched");

            // Case 1: Worker thread drops/trims the job -> must clear in-flight, rewind scanRing, and RETRY!
            Thread dropWorker = new Thread(() -> streamer.onSectionDropped(6, 4, 0), "test-horizon-drop");
            dropWorker.start();
            dropWorker.join(2000L);

            int retriedAfterDrop = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(1, retriedAfterDrop, "Dropped horizon column must be retried instead of stranded");
            assertEquals(1, streamer.trackedHorizonColumnCount());

            // Case 2: Arena rejects upload at 85% pressure (uploaded=false, empty=false) -> must RETRY!
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 2, false, false);
            assertEquals(1, streamer.trackedHorizonColumnCount());

            int retriedAfterReject = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(1, retriedAfterReject, "85%-arena-rejected horizon column must be retried instead of stranded");

            // Case 3: Confirmed GPU upload -> promotes to resident horizon column with 0 empty holes!
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 2, true, false);
            assertEquals(2, streamer.trackedHorizonColumnCount(),
                    "Confirmed GPU upload must promote horizon column to resident");
            assertEquals(0, streamer.countEmptyTrackedHorizonColumns(
                    (sx, sy, sz) -> (sx == 6 && sy == 4 && sz == 0) || (sx == 7 && sy == 0 && sz == 0), -4, 15));

            // Already resident -> must NOT re-dispatch.
            int dispatchedAfterUpload = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> (sx == 6 && sy == 4 && sz == 0) || (sx == 7 && sy == 0 && sz == 0), diskCache);
            assertEquals(0, dispatchedAfterUpload);

            // Live chunk arrives in ClientChunkCache -> MUST NOT retire .vclod before live LOD 0 commits to GPU!
            streamer.onLiveChunkLoaded(6, 0);
            assertEquals(2, streamer.trackedHorizonColumnCount(),
                    "onLiveChunkLoaded must NOT drop .vclod proxy before live LOD 0 commits to GPU");

            // Live LOD 0 GPU commit confirms -> atomically retires (6, 0) from horizon tracking!
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 0, true, false);
            assertEquals(1, streamer.trackedHorizonColumnCount(),
                    "Confirmed live LOD 0 GPU commit must retire replaced .vclod column");

            // Case 4: Arena evicts (7, 0) -> clears resident tracking, rewinds scanRing, and RETRIES!
            streamer.onArenaSectionEvicted(7, 0);
            assertEquals(0, streamer.trackedHorizonColumnCount());

            int retriedAfterEvict = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertTrue(retriedAfterEvict >= 1, "Evicted horizon column must be retried on next pump");
        }
    }

    @Test
    void teleportOrRevisitWithLiveChunkLoadedServesVclodUntilLod0GpuCommit() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            long key = VclodCodec.packV4SectionKey(8, 4, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            diskCache.putEntry(new VclodCodec.RegionEntry(key, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Chunk (8, 0) is ALREADY loaded in ClientChunkCache (e.g. /tp or fast revisit),
            // yet live LOD 0 has NOT uploaded to GPU (residentPredicate == false)!
            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> cx == 8 && cz == 0, 0.0, 0.0, 16, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(1, dispatched,
                    "Live chunk loaded without GPU-resident LOD 0 must still stream .vclod to avoid empty loading moat");

            streamer.onSectionUploadOutcome(8, 4, 0, (byte) 1, true, false);
            assertEquals(1, streamer.trackedHorizonColumnCount());

            // Once live LOD 0 uploads to GPU, .vclod retires and is NOT re-dispatched for (8, 0).
            streamer.onSectionUploadOutcome(8, 4, 0, (byte) 0, true, false);
            assertEquals(0, streamer.trackedHorizonColumnCount());
            int afterLod0 = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> cx == 8 && cz == 0, 0.0, 0.0, 16, 3, clipmap, coordinator,
                    (sx, sy, sz) -> sx == 8 && sy == 4 && sz == 0, diskCache);
            assertEquals(0, afterLod0);
        }
    }

    @Test
    @Tag("integration")
    void horizonSteadyStatePumpAndCallbacksAllocateZeroHeapBytes() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            long key = VclodCodec.packV4SectionKey(6, 4, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            diskCache.putEntry(new VclodCodec.RegionEntry(key, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 2, true, false);
            VclodHorizonStreamer.LiveChunkLoadedPredicate noLive = (cx, cz) -> false;
            VclodHorizonStreamer.ResidentSectionPredicate resident6 = (sx, sy, sz) -> sx == 6 && sy == 4 && sz == 0;

            AllocationAssertions.assertZeroAllocations(
                    500,
                    100,
                    () -> {
                        streamer.pumpOutOfRdHorizon(
                                true, noLive, 0.0, 0.0, 16, 3, clipmap, coordinator, resident6, diskCache);
                        streamer.onLiveChunkLoaded(6, 0);
                        streamer.countEmptyTrackedHorizonColumns(resident6, -4, 15);
                    },
                    "VclodHorizonStreamer steady-state hot path");
        }
    }

    @Test
    void travelAheadPrefetchWarmsRdEdgeRegionsAndUnloadFallbackObeys300UsBudget() throws Exception {
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        // Region ahead of +X travel at RD=12: chunk (11, 0) lies inside [RD-2, RD] -> region (1, 0).
        long aheadKey = VclodCodec.packV4SectionKey(11, 4, 0);
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(new VclodCodec.RegionEntry(aheadKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            writer.flushAllSync();
        }

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        try (VclodRegionDiskCache reader = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reader.hasRegionData(1, 0));
            assertFalse(reader.isRegionLoadedInRam(1, 0));

            int prefetched = streamer.prefetchTravelAheadRegions(0, 0, 12, 1.0, 0.0, reader);
            assertTrue(prefetched >= 1, "Travel-ahead [RD-2, RD] prefetch must request async load for ahead region");

            long deadline = System.nanoTime() + 3_000_000_000L;
            while (!reader.isRegionLoadedInRam(1, 0) && System.nanoTime() < deadline) {
                Thread.sleep(2L);
            }
            assertTrue(reader.isRegionLoadedInRam(1, 0));
            assertTrue(reader.findSectionInRam(aheadKey, (byte) 2) != null,
                    "Prefetched region must hit findSectionInRam so unload skips captureForLod");
        }

        // Verify <= 0.3 ms/f (300_000 ns) unload fallback capture budget resets per frame.
        streamer.beginFrame(1L);
        assertTrue(streamer.hasUnloadCaptureBudgetRemaining());
        streamer.recordUnloadCaptureNanos(200_000L);
        assertTrue(streamer.hasUnloadCaptureBudgetRemaining());
        streamer.recordUnloadCaptureNanos(150_000L);
        assertFalse(streamer.hasUnloadCaptureBudgetRemaining(),
                "Unload fallback captureForLod must stop once 0.3 ms/f budget is exhausted");
        streamer.beginFrame(2L);
        assertTrue(streamer.hasUnloadCaptureBudgetRemaining(),
                "beginFrame must reset the 0.3 ms/f unload fallback capture budget");
    }

    @Test
    void unloadBudgetExhaustionPreservesExistingGpuSlotsWithoutPermanentHoles() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);
        CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
        SectionCompileHooks compileHooks = new SectionCompileHooks();
        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();

        // Mark (14, 4, 0) as already GPU-resident at LOD 0 inside ChunkResidencyTable & arena.
        long secKey = VclodCodec.packV4SectionKey(14, 4, 0);
        streamDriver.scheduler().onSectionDirty(14, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
        long[] k = new long[1]; byte[] l = new byte[1]; int[] f = new int[1]; long[] g = new long[1];
        assertEquals(1, streamDriver.scheduler().pollNextBatch(1, k, l, f, g));
        assertTrue(streamDriver.scheduler().onSectionUploadOutcome(14, 4, 0, (byte) 0, true, false));

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            // Exhaust the 0.3 ms/f unload capture budget BEFORE unloading chunk (14, 0).
            streamer.beginFrame(10L);
            streamer.recordUnloadCaptureNanos(VclodHorizonStreamer.UNLOAD_CAPTURE_BUDGET_NANOS + 10_000L);
            assertFalse(streamer.hasUnloadCaptureBudgetRemaining());

            boolean[] hardEvicted = {false};
            streamer.onLiveChunkUnloading(
                    14, 0, 4, 1,
                    idx -> false,
                    (sy, targetLod) -> null,
                    true, 0.0, 68.0, 0.0, 64, 3,
                    clipmap, streamDriver, coordinator, compileHooks,
                    (sx, sy, sz) -> sx == 14 && sy == 4 && sz == 0,
                    assetContext, diskCache, (cx, cz) -> hardEvicted[0] = true);

            assertFalse(hardEvicted[0], "Unloading within horizon must NOT hard-evict the column");
            assertEquals(1, streamer.trackedHorizonColumnCount(),
                    "Existing GPU-resident slot must be preserved in horizon tracking even when 0.3ms unload budget is exhausted");
            assertEquals(0, streamer.countEmptyTrackedHorizonColumns(
                    (sx, sy, sz) -> sx == 14 && sy == 4 && sz == 0, 4, 4));
        }
    }

    @Test
    void pumpOutOfRdHorizonSkipsPastAsyncLoadingRegionAndStillPumpsAboveHalfQueue() throws Exception {
        // Put region (1, 0) on disk ONLY (not loaded in RAM yet) at ring 16: chunk (16, 0).
        // Put region (0, 1) loaded in RAM via putEntry at ring 16..32: chunk (0, 33) -> region (0, 1).
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        long unloadedDiskKey = VclodCodec.packV4SectionKey(16, 4, 0); // rx=0? wait: 16>>5=0; use rx=1 -> cx=32!
        unloadedDiskKey = VclodCodec.packV4SectionKey(32, 4, 0); // region (1, 0), ring 32
        // Wait: test smaller ring so scan reaches ring 1..5 quickly: place cam at (0,0),
        // let unloaded disk region be (-32, 0) [rx=-1, rz=0] at ring 32? No, scan rings 1..32 is 32*8*16 = ~4000 cols;
        // set cam at (-1, 0) so chunk (0, 0) is in region (0,0) and chunk (-1, 0) is in region (-1,0) on ring 1!
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(new VclodCodec.RegionEntry(
                    VclodCodec.packV4SectionKey(-1, 4, 0), (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            writer.flushAllSync();
        }

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        // Cam at block (8, 68, 8) -> camCx = 0, camCz = 0.
        // Ring 1 contains chunk (-1, 0) [rx=-1, rz=0, unloaded on disk!].
        // Ring 2 contains chunk (2, 0) [rx=0, rz=0, loaded in RAM!].
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 8.0, 68.0, 8.0, -64, 384, 12);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            assertTrue(diskCache.hasRegionData(-1, 0));
            assertFalse(diskCache.isRegionLoadedInRam(-1, 0));

            // Add RAM-loaded region (0, 0) on ring 2 BEFORE pumping:
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    VclodCodec.packV4SectionKey(2, 4, 0), (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);
            assertTrue(diskCache.isRegionLoadedInRam(0, 0));

            // Saturate coordinator queue to 60% (> 50%, still well below maxQueuedSections - 8)
            int halfPlus = (coordinator.maxQueuedSections() / 2) + 2;
            for (int i = 0; i < halfPlus; i++) {
                coordinator.enqueuePackedSection(100 + i, 4, 100, false, 0L, () -> null);
            }

            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 8.0, 8.0, 16, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertTrue(dispatched >= 1,
                    "Out-of-RD horizon must NOT stall behind ring 1 async disk load OR starve at >50% queue depth (dispatched=" + dispatched + ")");
        }
    }

    @Test
    void unloadBudgetExhaustionFallsBackToRamCachedLod2WhenTargetLod1Misses() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);
        CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
        SectionCompileHooks compileHooks = new SectionCompileHooks();
        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();

        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        long secKey = VclodCodec.packV4SectionKey(4, 4, 0);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            // Seed LOD 2 in RAM (as pre-cached during LOD 0 streaming), while chunk (4,0) unloads needing targetLod=1.
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            streamer.beginFrame(11L);
            streamer.recordUnloadCaptureNanos(VclodHorizonStreamer.UNLOAD_CAPTURE_BUDGET_NANOS + 10_000L);
            assertFalse(streamer.hasUnloadCaptureBudgetRemaining());

            streamer.onLiveChunkUnloading(
                    4, 0, 4, 1,
                    idx -> false,
                    (sy, targetLod) -> null,
                    true, 0.0, 68.0, 0.0, 64, 3,
                    clipmap, streamDriver, coordinator, compileHooks,
                    (sx, sy, sz) -> false,
                    assetContext, diskCache, (cx, cz) -> {});

            assertTrue(coordinator.queuedCount() + coordinator.pendingUploadCount() + coordinator.inFlightCount() >= 1,
                    "Unload with exhausted 0.3ms budget must still enqueue RAM-cached LOD 2 fallback instead of dropping a hole");
        }
    }

    @Test
    void pumpOutOfRdHorizonReplacesStaleLod0SlotWhenLiveChunkUnloaded() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            long secKey = VclodCodec.packV4SectionKey(6, 4, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            VclodHorizonStreamer.ResidentSectionPredicate staleLod0 = new VclodHorizonStreamer.ResidentSectionPredicate() {
                @Override
                public boolean isResident(int sx, int sy, int sz) {
                    return sx == 6 && sy == 4 && sz == 0;
                }

                @Override
                public int residentLod(int sx, int sy, int sz) {
                    return (sx == 6 && sy == 4 && sz == 0) ? 0 : -1;
                }
            };

            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, staleLod0, diskCache);
            assertEquals(1, dispatched,
                    "Unloaded chunk holding a leftover LOD 0 GPU slot must be replaced with .vclod macro LOD");
        }
    }

    @Test
    void unloadBudgetExhaustionOnExistingLod0StillReconcilesWithVclodOnNextPump() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);
        CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
        SectionCompileHooks compileHooks = new SectionCompileHooks();
        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();

        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        long secKey = VclodCodec.packV4SectionKey(6, 4, 0);

        VclodHorizonStreamer.ResidentSectionPredicate staleLod0 = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override
            public boolean isResident(int sx, int sy, int sz) {
                return sx == 6 && sy == 4 && sz == 0;
            }

            @Override
            public int residentLod(int sx, int sy, int sz) {
                return (sx == 6 && sy == 4 && sz == 0) ? 0 : -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            // Exhaust 0.3ms budget BEFORE unload while RAM cache doesn't have (6, 4, 0) yet.
            streamer.beginFrame(12L);
            streamer.recordUnloadCaptureNanos(VclodHorizonStreamer.UNLOAD_CAPTURE_BUDGET_NANOS + 10_000L);
            streamer.onLiveChunkUnloading(
                    6, 0, 4, 1,
                    idx -> false,
                    (sy, targetLod) -> null,
                    true, 0.0, 68.0, 0.0, 64, 3,
                    clipmap, streamDriver, coordinator, compileHooks,
                    staleLod0, assetContext, diskCache, (cx, cz) -> {});
            assertEquals(1, streamer.trackedHorizonColumnCount(),
                    "Preserved slot keeps horizon tracking alive");

            // Now .vclod entry becomes available in RAM; next pump MUST reconcile & replace stale LOD 0!
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);
            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, staleLod0, diskCache);
            assertEquals(1, dispatched,
                    "Column preserved due to unload budget exhaustion must NOT block pumpOutOfRdHorizon from replacing stale LOD 0");
        }
    }

    @Test
    void pumpOutOfRdHorizonSkipsLiveLoadedSectionAlreadyTrackedInCoordinator() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            long secKey = VclodCodec.packV4SectionKey(3, 3, 0);
            int[] quads = new int[]{0x00AA0001, 0x00AA0002};
            int[] pal = new int[]{0xFFFFFFFF};
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Simulate CowSectionStreamDriver already queuing/meshing live LOD 0 for (3, 3, 0).
            java.util.concurrent.CountDownLatch releaseLive = new java.util.concurrent.CountDownLatch(1);
            try {
                coordinator.enqueuePackedSection(3, 3, 0, false, 12345L, () -> {
                    try {
                        releaseLive.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException _) {
                        Thread.currentThread().interrupt();
                    }
                    return BackgroundSectionPacker.emptyAirPayload(0);
                });
                assertTrue(coordinator.isSectionTracked(3, 3, 0));

                int dispatched = streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> cx == 3 && cz == 0, 0.0, 0.0, 16, 3, clipmap, coordinator,
                        (sx, sy, sz) -> false, diskCache);
                assertEquals(0, dispatched,
                        "Horizon streamer must NOT enqueue competing .vclod LOD 2 over an already-tracked live LOD 0 job");
            } finally {
                releaseLive.countDown();
            }
        }
    }

    @Test
    void partialColumnLod2UploadNeverClearsReconcileWhileSiblingSectionStaysStaleLod0() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        CowSectionStreamDriver streamDriver = new CowSectionStreamDriver();
        SectionCompileHooks compileHooks = new SectionCompileHooks();
        ResourcePackAssetContext assetContext = ResourcePackAssetContext.createDefault();

        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        long sy2Key = VclodCodec.packV4SectionKey(5, 2, 0);
        long sy3Key = VclodCodec.packV4SectionKey(5, 3, 0);

        int[] liveLods = {0, 0}; // [0]=sy2, [1]=sy3 -> both start at stale LOD 0
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override
            public boolean isResident(int sx, int sy, int sz) {
                return sx == 5 && sz == 0 && (sy == 2 || sy == 3);
            }

            @Override
            public int residentLod(int sx, int sy, int sz) {
                if (sx != 5 || sz != 0) return -1;
                if (sy == 2) return liveLods[0];
                if (sy == 3) return liveLods[1];
                return -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(sy2Key, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(sy3Key, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Deterministically saturate coordinator queue so onLiveChunkUnloading hits the
            // saturation guard and preserves both sy=2 & sy=3 with FLAG_NEEDS_MACRO_RECONCILE.
            streamer.beginFrame(15L);
            streamer.recordUnloadCaptureNanos(VclodHorizonStreamer.UNLOAD_CAPTURE_BUDGET_NANOS + 10_000L);
            CountDownLatch holdWorkers = new CountDownLatch(1);
            try {
                int fillCap = coordinator.maxQueuedSections();
                for (int i = 0; i < fillCap + 16; i++) {
                    coordinator.enqueuePackedSection(90 + i, 3, 90, false, 0L, () -> {
                        try {
                            holdWorkers.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return null;
                    });
                }
                streamer.onLiveChunkUnloading(
                        5, 0, 2, 2,
                        idx -> false, (sy, targetLod) -> null,
                        true, 0.0, 68.0, 0.0, 64, 3,
                        clipmap, streamDriver, coordinator, compileHooks,
                        pred, assetContext, diskCache, (cx, cz) -> {});
            } finally {
                holdWorkers.countDown();
            }

            // Simulate sy=2 alone finishing LOD 2 upload while sy=3 stays stale LOD 0!
            liveLods[0] = 2;
            streamer.onSectionUploadOutcome(5, 2, 0, (byte) 2, true, false);

            // Drain dummy jobs so pumpOutOfRdHorizon can run cleanly.
            try (TerrainCoordinator freshCoord = new TerrainCoordinator()) {
                int dispatched = streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, freshCoord, pred, diskCache);
                assertEquals(1, dispatched,
                        "Uploading sy=2 LOD 2 must NEVER clear reconcile while sibling sy=3 stays stale LOD 0");

                // Once sy=3 commits LOD 2, a subsequent pump reconciles & clears the flag (dispatches 0).
                liveLods[1] = 2;
                streamer.onSectionUploadOutcome(5, 3, 0, (byte) 2, true, false);
                assertEquals(0, streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, freshCoord, pred, diskCache));
            }
        }
    }

    @Test
    void coldAsyncRegionLoadKeepsNearScanPendingAndRewindsImmediatelyOnCompletion() throws Exception {
        int[] quads = new int[] { 0x00AA0001, 0x00AA0002 };
        int[] pal = new int[] { 0xFFFFFFFF };
        long farKey = VclodCodec.packV4SectionKey(0, 3, 25); // ring 25 from origin (region 0, 3)

        // Flush a persisted region to disk, then re-open diskCache so region (0, 3) starts cold.
        try (VclodRegionDiskCache writerCache = new VclodRegionDiskCache(tempDir)) {
            writerCache.putEntry(new VclodCodec.RegionEntry(farKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            writerCache.flushAllSync();
        }

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        VclodHorizonStreamer.ResidentSectionPredicate noneResident = (sx, sy, sz) -> false;

        try (VclodRegionDiskCache coldCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            assertFalse(coldCache.isRegionLoadedInRam(0, 3), "Precondition: cold region (0, 3) starts unloaded");

            // Pump enough times for scanRing to pass ring 25 without reaching maxFrustumDistance=128.
            int dispatched = 0;
            for (int i = 0; i < 60 && dispatched == 0; i++) {
                dispatched += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 128, 3, clipmap, coordinator, noneResident, coldCache);
                Thread.sleep(2L);
            }

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!coldCache.isRegionLoadedInRam(0, 3) && System.nanoTime() < deadline) {
                Thread.sleep(2L);
            }
            assertTrue(coldCache.isRegionLoadedInRam(0, 3), "Cold region (0, 3) should complete async load");

            if (dispatched == 0) {
                assertTrue(streamer.isNearRingScanPending(coldCache),
                        "Near scan must remain pending while ring 25 awaits async retry");
                dispatched += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 128, 3, clipmap, coordinator, noneResident, coldCache);
            }
            assertTrue(dispatched >= 1,
                    "Completed async region load at ring 25 must rewind and dispatch before scan reaches ring 128");
        }
    }

    @Test
    void unloadedColumnWithStaleLiveCommittedAndArenaEvictionRewindsAndRestreamsVclod() throws Exception {
        int[] quads = new int[] { 0x00AA0001, 0x00AA0002 };
        int[] pal = new int[] { 0xFFFFFFFF };
        long keyA = VclodCodec.packV4SectionKey(-14, 3, 6);
        long keyB = VclodCodec.packV4SectionKey(-15, 3, 7);

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        VclodHorizonStreamer.ResidentSectionPredicate noneResident = (sx, sy, sz) -> false;

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(keyA, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(keyB, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Part A: late LOD 0 upload arrives after chunk unloaded (liveChunkLoaded = false) -> must not poison (-14, 6).
            streamer.onSectionUploadOutcome(-14, 3, 6, (byte) 0, true, false, false);
            int dispatchedA = 0;
            for (int i = 0; i < 30; i++) {
                dispatchedA += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> cx == -15 && cz == 7,
                        0.0, 0.0, 32, 3, clipmap, coordinator, noneResident, diskCache);
            }
            assertTrue(dispatchedA >= 1,
                    "Late LOD 0 commit after chunk unload must not block (-14, 6) from horizon streaming");

            // Part B: (-15, 7) committed LOD 0 while scanRing passed it, then arena evicted -> must rewind and restream.
            streamer.onSectionUploadOutcome(-15, 3, 7, (byte) 0, true, false, true);
            streamer.onArenaSectionEvicted(-15, 7);
            int dispatchedB = 0;
            for (int i = 0; i < 30; i++) {
                dispatchedB += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 32, 3, clipmap, coordinator, noneResident, diskCache);
            }
            assertTrue(dispatchedB >= 1,
                    "Arena eviction on a FLAG_LIVE_COMMITTED column (-15, 7) must rewind scanRing and restream .vclod");
        }
    }

    @Test
    void supersededLod0CommitAndPartialDropNeverLeakHorizonInFlight() throws Exception {
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        long key2 = VclodCodec.packV4SectionKey(-15, 2, 7);
        long key3 = VclodCodec.packV4SectionKey(-15, 3, 7);

        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        VclodHorizonStreamer.ResidentSectionPredicate noneResident = (sx, sy, sz) -> false;

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(key2, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(key3, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            int dispatched = 0;
            for (int i = 0; i < 30 && dispatched == 0; i++) {
                dispatched += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 32, 3, clipmap, coordinator, noneResident, diskCache);
            }
            assertEquals(2, dispatched);

            // First: live LOD 0 supersedes both sy=3 and sy=2 while .vclod jobs were in flight -> zero leaked inFlight!
            streamer.onSectionUploadOutcome(-15, 3, 7, (byte) 0, true, false, true);
            streamer.onSectionUploadOutcome(-15, 2, 7, (byte) 0, true, false, true);
            String afterLiveState = streamer.debugColumnStateForTest(-15, 7);
            assertTrue(afterLiveState.contains("inFlight=0"),
                    "Live LOD 0 commit must clear superseded horizon inFlight bits: " + afterLiveState);

            // Second: column (-15, 7) unloads (arena evicted), re-streams sy=2 & sy=3; sy=2 uploads and sy=3 drops.
            streamer.onArenaSectionEvicted(-15, 7);
            int reDispatched = 0;
            for (int i = 0; i < 30 && reDispatched == 0; i++) {
                reDispatched += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 32, 3, clipmap, coordinator, noneResident, diskCache);
            }
            assertEquals(2, reDispatched);
            streamer.onSectionUploadOutcome(-15, 2, 7, (byte) 2, true, false);
            streamer.onSectionDropped(-15, 3, 7);

            // sy=2 stays resident (horizonSectionBit(2) = 1 << 18 = 0x40000) and sy=3 clears inFlight cleanly.
            String state = streamer.debugColumnStateForTest(-15, 7);
            assertTrue(state.contains("inFlight=0"),
                    "Partial drop must not leak horizon inFlight: " + state);
            assertTrue(state.contains("mask=0x40000"),
                    "Resident sibling sy=2 must remain tracked with aligned horizonSectionBit(2): " + state);
        }
    }

    @Test
    void pumpOutOfRdHorizonPrioritizesForwardLookConeAndSkipsInteriorLiveRdRings() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 130.0, 0.0, -64, 384, 32);
        VclodHorizonStreamer.ResidentSectionPredicate noneResident = (sx, sy, sz) -> false;
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        // Looking toward +Z (fwdX=0, fwdZ=1) at RD=32:
        // Place one cached column directly behind at (0, 3, -34) and one directly ahead at (0, 3, +34).
        long behindKey = VclodCodec.packV4SectionKey(0, 3, -34);
        long aheadKey = VclodCodec.packV4SectionKey(0, 3, 34);
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(behindKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(aheadKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Single call with liveRdChunks=32 must skip rings 1..30 AND reach ring 34 ahead (+Z) immediately!
            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false,
                    0.0, 0.0, 0.0, 1.0, 32,
                    64, 3, clipmap, coordinator, noneResident, diskCache);
            assertTrue(dispatched >= 1, "Forward-cone pass must reach ring 34 in a single frame when skipping RD=32 interior");
            String aheadState = streamer.debugColumnStateForTest(0, 34);
            assertTrue(aheadState.contains("inFlight="), "Forward column (0, 34) must be dispatched immediately: " + aheadState);
            assertFalse(aheadState.contains("inFlight=0"), "Forward column (0, 34) must have non-zero inFlight bit: " + aheadState);
        }
    }

    @Test
    void horizonStreamerReconcilesLodUpgradeAndDowngradeAcrossHysteresisBoundary() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        // 1440p with RD=8, maxFrustum=64 -> R0=144m, R1~685.5m, R2=1024m.
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(dev.voxelc.api.ConfigKey.MAX_FRUSTUM_DISTANCE, 64, dev.voxelc.api.ConfigKey.LAYER_SESSION);
        int colCx = 50; // x = 808m
        int colSy = 4;
        int colCz = 0;
        long secKey = VclodCodec.packV4SectionKey(colCx, colSy, colCz);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        java.util.concurrent.atomic.AtomicInteger gpuLod = new java.util.concurrent.atomic.AtomicInteger(-1);
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override public boolean isResident(int sx, int sy, int sz) {
                return sx == colCx && sy == colSy && sz == colCz && gpuLod.get() >= 0;
            }
            @Override public int residentLod(int sx, int sy, int sz) {
                return (sx == colCx && sy == colSy && sz == colCz) ? gpuLod.get() : -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);

            // 1. Camera at x=0 (808m away > R1): must load LOD 2!
            clipmap.updateFrame(cfg, 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
            int d1 = 0;
            for (int i = 0; i < 100 && d1 == 0; i++) {
                d1 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 1.0, 0.0, 8, 64, 3, clipmap, coordinator, pred, diskCache);
            }
            assertEquals(1, d1, "Far column must dispatch initial LOD 2");
            TerrainCoordinator.CompletedSection c1 = null;
            for (int i = 0; i < 100 && c1 == null; i++) {
                c1 = coordinator.pollBackgroundUpload();
                if (c1 == null) Thread.sleep(5);
            }
            assertEquals(2, c1.packed().lodLevel(), "Far column at 808m must load LOD 2");
            gpuLod.set(2);
            streamer.onSectionUploadOutcome(colCx, colSy, colCz, (byte) 2, true, false);

            // 2. Camera flies closer to x=400m (408m away, well inside R1 - 32m): must upgrade LOD 2 -> LOD 1!
            clipmap.updateFrame(cfg, 1440, 1.428148f, 400.0, 68.0, 0.0, -64, 384, 8);
            int d2 = 0;
            for (int i = 0; i < 100 && d2 == 0; i++) {
                d2 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 400.0, 0.0, 1.0, 0.0, 8, 64, 3, clipmap, coordinator, pred, diskCache);
            }
            assertEquals(1, d2, "Flying closer past R1 - 32m hysteresis must re-dispatch LOD 2 -> LOD 1 upgrade");
            TerrainCoordinator.CompletedSection c2 = null;
            for (int i = 0; i < 100 && c2 == null; i++) {
                c2 = coordinator.pollBackgroundUpload();
                if (c2 == null) Thread.sleep(5);
            }
            assertEquals(1, c2.packed().lodLevel(), "Approached column must upgrade from LOD 2 to LOD 1");
            gpuLod.set(1);
            streamer.onSectionUploadOutcome(colCx, colSy, colCz, (byte) 1, true, false);

            // Steady state at x=400m must emit 0 redundant dispatches.
            assertEquals(0, streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 400.0, 0.0, 1.0, 0.0, 8, 64, 3, clipmap, coordinator, pred, diskCache));

            // 3. Camera flies back away to x=0 (808m away > R1 + 32m): must downgrade LOD 1 -> LOD 2!
            clipmap.updateFrame(cfg, 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
            int d3 = 0;
            for (int i = 0; i < 100 && d3 == 0; i++) {
                d3 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 1.0, 0.0, 8, 64, 3, clipmap, coordinator, pred, diskCache);
            }
            assertEquals(1, d3, "Flying away past R1 + 32m hysteresis must re-dispatch LOD 1 -> LOD 2 downgrade");
            TerrainCoordinator.CompletedSection c3 = null;
            for (int i = 0; i < 100 && c3 == null; i++) {
                c3 = coordinator.pollBackgroundUpload();
                if (c3 == null) Thread.sleep(5);
            }
            assertEquals(2, c3.packed().lodLevel(), "Retreated column must downgrade from LOD 1 back to LOD 2");
        }
    }

    @Test
    void lateUnloadedLod0UploadMarksHorizonColumnForReconcileAndReplacement() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        long keyA = VclodCodec.packV4SectionKey(10, 3, 0);
        long keyB = VclodCodec.packV4SectionKey(10, 4, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        java.util.concurrent.atomic.AtomicInteger lodA = new java.util.concurrent.atomic.AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicInteger lodB = new java.util.concurrent.atomic.AtomicInteger(-1);
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override public boolean isResident(int sx, int sy, int sz) {
                return residentLod(sx, sy, sz) >= 0;
            }
            @Override public int residentLod(int sx, int sy, int sz) {
                if (sx == 10 && sz == 0 && sy == 3) return lodA.get();
                if (sx == 10 && sz == 0 && sy == 4) return lodB.get();
                return -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(keyA, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(keyB, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            assertEquals(2, streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, pred, diskCache));
            lodA.set(1);
            lodB.set(1);
            streamer.onSectionUploadOutcome(10, 3, 0, (byte) 1, true, false);
            streamer.onSectionUploadOutcome(10, 4, 0, (byte) 1, true, false);

            // Late unloaded LOD 0 overwrites sy=4 after column is already horizon-resident.
            lodB.set(0);
            streamer.onSectionUploadOutcome(10, 4, 0, (byte) 0, true, false, false);

            int replaced = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, pred, diskCache);
            assertEquals(1, replaced,
                    "Late unloaded LOD 0 must mark column for reconcile so pumpOutOfRdHorizon replaces it with LOD 1");
        }
    }

    @Test
    void earlySiblingDropBeforeFirstUploadStillReconcilesMissingLowerSection() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        long lowKey = VclodCodec.packV4SectionKey(12, 3, 0);
        long highKey = VclodCodec.packV4SectionKey(12, 5, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        java.util.concurrent.atomic.AtomicInteger lowLod = new java.util.concurrent.atomic.AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicInteger highLod = new java.util.concurrent.atomic.AtomicInteger(-1);
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override public boolean isResident(int sx, int sy, int sz) {
                return residentLod(sx, sy, sz) >= 0;
            }
            @Override public int residentLod(int sx, int sy, int sz) {
                if (sx == 12 && sz == 0 && sy == 3) return lowLod.get();
                if (sx == 12 && sz == 0 && sy == 5) return highLod.get();
                return -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(lowKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(highKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            assertEquals(2, streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, pred, diskCache));
            // Drop lower sy=3 BEFORE upper sy=5 uploads (FLAG_RESIDENT is still 0!).
            streamer.onSectionDropped(12, 3, 0);
            highLod.set(1);
            streamer.onSectionUploadOutcome(12, 5, 0, (byte) 1, true, false);

            // Next pump MUST still reconcile and re-dispatch dropped lower sy=3 (no floating roof pillar hole!).
            int retried = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 16, 3, clipmap, coordinator, pred, diskCache);
            assertEquals(1, retried,
                    "Early sibling drop before first upload must keep FLAG_NEEDS_MACRO_RECONCILE set to prevent floating holes");
        }
    }

    @Test
    void velocityLookAheadPreUpgradesAheadLod2ToLod1BeforeReachingStaticR1() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        // 480p RD=12 -> R0=208m, R1=304m (R1 - 32m = 272m).
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(dev.voxelc.api.ConfigKey.MAX_FRUSTUM_DISTANCE, 64, dev.voxelc.api.ConfigKey.LAYER_SESSION);
        clipmap.updateFrame(cfg, 480, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        int colCx = 21; // x = 344m (> R1=304m, so static LOD = 2)
        int colSy = 4;
        long secKey = VclodCodec.packV4SectionKey(colCx, colSy, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        java.util.concurrent.atomic.AtomicInteger gpuLod = new java.util.concurrent.atomic.AtomicInteger(-1);
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override public boolean isResident(int sx, int sy, int sz) {
                return sx == colCx && sy == colSy && sz == 0 && gpuLod.get() >= 0;
            }
            @Override public int residentLod(int sx, int sy, int sz) {
                return (sx == colCx && sy == colSy && sz == 0) ? gpuLod.get() : -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(secKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);

            // Stationary at x=0: (21, 4, 0) at 344m loads LOD 2.
            int d1 = 0;
            for (int i = 0; i < 40 && d1 == 0; i++) {
                d1 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 12,
                        64, 3, clipmap, coordinator, pred, diskCache);
            }
            assertEquals(1, d1);
            TerrainCoordinator.CompletedSection c1 = null;
            for (int i = 0; i < 100 && c1 == null; i++) {
                c1 = coordinator.pollBackgroundUpload();
                if (c1 == null) Thread.sleep(5);
            }
            assertEquals(2, c1.packed().lodLevel());
            gpuLod.set(2);
            streamer.onSectionUploadOutcome(colCx, colSy, 0, (byte) 2, true, false);

            // Now flying +X at 64 m/s (2s lead = 128m -> leadDist = 216m < R1 - 32m = 272m):
            // even after moving just +2 chunks (x=32m, static dist = 312m > R1!), velocity look-ahead MUST upgrade to LOD 1!
            clipmap.updateFrame(cfg, 480, 1.428148f, 32.0, 68.0, 0.0, -64, 384, 12);
            int d2 = 0;
            for (int i = 0; i < 20 && d2 == 0; i++) {
                d2 += streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 32.0, 0.0, 1.0, 0.0, 64.0, 0.0, 12,
                        64, 3, clipmap, coordinator, pred, diskCache);
            }
            assertEquals(1, d2, "Velocity look-ahead must proactively upgrade ahead LOD 2 -> LOD 1 before static R1");
            TerrainCoordinator.CompletedSection c2 = null;
            for (int i = 0; i < 100 && c2 == null; i++) {
                c2 = coordinator.pollBackgroundUpload();
                if (c2 == null) Thread.sleep(5);
            }
            assertEquals(1, c2.packed().lodLevel(), "Velocity-led ahead column must upgrade to LOD 1");
        }
    }

    @Test
    void continuousFlightStillReachesFarHorizonAndDowngradesBehindLod1TailToLod2() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        // 480p RD=8 -> R0=144m, R1=208m (R1 + 32m = 240m = 15 chunks).
        ConfigTable cfg = ConfigTable.defaults();
        cfg.setInt(dev.voxelc.api.ConfigKey.MAX_FRUSTUM_DISTANCE, 64, dev.voxelc.api.ConfigKey.LAYER_SESSION);

        int behindCx = -10; // starts 10 chunks behind x=0 -> after flying to x=160 (cx=10), 20 chunks = 320m behind (> 240m)!
        int farAheadCx = 46; // far ahead LOD 2 column
        long behindKey = VclodCodec.packV4SectionKey(behindCx, 4, 0);
        long farKey = VclodCodec.packV4SectionKey(farAheadCx, 4, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        java.util.concurrent.atomic.AtomicInteger behindLod = new java.util.concurrent.atomic.AtomicInteger(1);
        java.util.concurrent.atomic.AtomicInteger farLod = new java.util.concurrent.atomic.AtomicInteger(-1);
        VclodHorizonStreamer.ResidentSectionPredicate pred = new VclodHorizonStreamer.ResidentSectionPredicate() {
            @Override public boolean isResident(int sx, int sy, int sz) {
                return residentLod(sx, sy, sz) >= 0;
            }
            @Override public int residentLod(int sx, int sy, int sz) {
                if (sx == behindCx && sy == 4 && sz == 0) return behindLod.get();
                if (sx == farAheadCx && sy == 4 && sz == 0) return farLod.get();
                return -1;
            }
        };

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(behindKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(behindKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 2L);
            diskCache.putEntry(new VclodCodec.RegionEntry(farKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 3L);

            // Simulate continuous 2-chunk flight steps from cx=0 to cx=14 without stopping!
            boolean downgradedBehind = false;
            boolean loadedFarAhead = false;
            for (int step = 0; step < 8; step++) {
                double camX = step * 32.0; // +2 chunks every step (previously hard-reset scanRing every single step!)
                clipmap.updateFrame(cfg, 480, 1.428148f, camX, 68.0, 0.0, -64, 384, 8);
                for (int frame = 0; frame < 6; frame++) {
                    streamer.pumpOutOfRdHorizon(
                            true, (cx, cz) -> false, camX, 0.0, 1.0, 0.0, 32.0, 0.0, 8,
                            64, 3, clipmap, coordinator, pred, diskCache);
                    TerrainCoordinator.CompletedSection done;
                    while ((done = coordinator.pollBackgroundUpload()) != null) {
                        int lod = done.packed().lodLevel();
                        if (done.sectionX() == behindCx && lod == 2) {
                            behindLod.set(2);
                            downgradedBehind = true;
                        } else if (done.sectionX() == farAheadCx && lod == 2) {
                            farLod.set(2);
                            loadedFarAhead = true;
                        }
                        streamer.onSectionUploadOutcome(done.sectionX(), done.sectionY(), done.sectionZ(), (byte) lod, true, false);
                    }
                    Thread.sleep(2);
                }
            }
            assertTrue(loadedFarAhead, "Outer forwardScanRing must reach far LOD 2 even during continuous 2-chunk flight");
            assertTrue(downgradedBehind, "Outer 360 scanRing must downgrade behind-you LOD 1 tail to LOD 2 during continuous flight");
        }
    }

    @Test
    void worldJoinInteriorPreSeedsDirtyLiveChunksFromVclodWhileKeepingStateDirtyForLod0() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        streamer.bindScheduler(driver.scheduler());
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1440, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        long interiorKey = VclodCodec.packV4SectionKey(2, 4, 0); // ring 2, well inside RD=12!
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(interiorKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            // Mark live interior section STATE_DIRTY (waiting in LOD 0 backlog, NOT yet in coordinator, resLod=-1).
            driver.scheduler().onSectionDirty(2, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
            long liveNodeKey = dev.voxelc.core.streaming.NodeKey.packLod0(2, 4, 0);
            assertEquals(WorldSectionResidencyTable.STATE_DIRTY, driver.scheduler().residency().stateOf(liveNodeKey));

            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> cx == 2 && cz == 0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 12,
                    64, 3, clipmap, coordinator, (sx, sy, sz) -> false, diskCache);
            assertEquals(1, dispatched,
                    "World-join interior STATE_DIRTY chunk without GPU slot must be pre-seeded from .vclod immediately");

            // Confirming .vclod LOD 1 upload must keep STATE_DIRTY intact so LOD 0 still upgrades it!
            driver.onSectionUploadOutcome(2, 4, 0, (byte) 1, true, false);
            assertEquals(WorldSectionResidencyTable.STATE_DIRTY, driver.scheduler().residency().stateOf(liveNodeKey),
                    "Interior .vclod LOD 1 pre-seed must keep STATE_DIRTY so live LOD 0 still meshes and replaces it");
        }
    }

    @Test
    void nearRingScanPendingCompletesOnceScanAndForwardOuterPassNearCap() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 720, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);

        long knownKey = VclodCodec.packV4SectionKey(10, 4, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(knownKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            for (int f = 0; f < 40; f++) {
                streamer.beginFrame(f);
                streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 8,
                        64, 3, clipmap, coordinator, (sx, sy, sz) -> false, diskCache, 48, true, false);
                if (!streamer.isNearRingScanPending(diskCache)) {
                    break;
                }
            }
            assertFalse(streamer.isNearRingScanPending(diskCache),
                    "isNearRingScanPending must clear once scanRing and forwardScanRing pass nearCap (never pinned by forwardNearRing)");
            assertFalse(streamer.isForwardNearRingScanPending(diskCache));
        }
    }

    @Test
    void nearTransitionLaneUpgradesLod2ToLod1In360DegreesDuringSmoothMovement() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 720, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);
        int r1Chunks = (int) Math.ceil(clipmap.ringOuterRadiusBlocks(1) / 16.0);
        // Place a column directly BEHIND the +Z forward cone just outside R1 so it initially loads at LOD 2.
        int behindCz = -(r1Chunks + 3);
        long colKey = VclodCodec.packV4SectionKey(0, 4, behindCz);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(colKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(colKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            java.util.concurrent.atomic.AtomicInteger residentLod = new java.util.concurrent.atomic.AtomicInteger(-1);
            VclodHorizonStreamer.ResidentSectionPredicate resPred = new VclodHorizonStreamer.ResidentSectionPredicate() {
                @Override
                public boolean isResident(int sx, int sy, int sz) {
                    return sx == 0 && sy == 4 && sz == behindCz && residentLod.get() >= 0;
                }

                @Override
                public int residentLod(int sx, int sy, int sz) {
                    return (sx == 0 && sy == 4 && sz == behindCz) ? residentLod.get() : -1;
                }
            };

            // Initial scan at z = 0 looking +Z: behindCz loads at LOD 2.
            for (int f = 0; f < 40 && residentLod.get() < 0; f++) {
                streamer.beginFrame(f);
                streamer.pumpOutOfRdHorizon(
                        true, (cx, cz) -> false, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 8,
                        96, 3, clipmap, coordinator, resPred, diskCache, 64, true, false);
                drainUploadedHorizon(coordinator, streamer, residentLod);
            }
            assertEquals(2, residentLod.get(), "Column outside R1 must start at LOD 2");

            // Smoothly backpedal in 2-chunk increments (never triggering >= 6 single-step teleport) while STILL looking +Z!
            double camZ = 0.0;
            for (int step = 0; step < 6 && residentLod.get() != 1; step++) {
                camZ -= 32.0; // -2 chunks per step toward behindCz, still facing +Z
                clipmap.updateFrame(ConfigTable.defaults(), 720, 1.428148f, 0.0, 68.0, camZ, -64, 384, 8);
                for (int f = 0; f < 25 && residentLod.get() != 1; f++) {
                    streamer.beginFrame(100 + step * 25L + f);
                    streamer.pumpOutOfRdHorizon(
                            true, (cx, cz) -> false, 0.0, camZ, 0.0, 1.0, 0.0, 0.0, 8,
                            96, 3, clipmap, coordinator, resPred, diskCache, 64, true, false);
                    drainUploadedHorizon(coordinator, streamer, residentLod);
                }
            }
            assertEquals(1, residentLod.get(),
                    "360-deg near transition lane must upgrade LOD 2 -> LOD 1 behind the camera during smooth 2-chunk movement");
        }
    }

    @Test
    void interiorPreSeedStillSeedsUncompiledSurfaceSectionsAfterOneUndergroundLod0Commits() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        CowSectionStreamDriver driver = new CowSectionStreamDriver();
        streamer.bindScheduler(driver.scheduler());
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1080, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 12);

        long bedrockKey = VclodCodec.packV4SectionKey(2, 0, 0);
        long surfaceKey = VclodCodec.packV4SectionKey(2, 4, 0);
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};

        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            diskCache.putEntry(new VclodCodec.RegionEntry(bedrockKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(surfaceKey, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            // Underground sy=0 has already committed LOD 0 (setting FLAG_LIVE_COMMITTED on the column),
            // while surface sy=4 is still STATE_DIRTY and has no GPU slot yet.
            driver.scheduler().onSectionDirty(2, 0, 0, WorldSectionResidencyTable.DIRTY_GEO);
            driver.scheduler().onSectionDirty(2, 4, 0, WorldSectionResidencyTable.DIRTY_GEO);
            driver.onSectionUploadOutcome(2, 0, 0, (byte) 0, true, false);
            streamer.onSectionUploadOutcome(2, 0, 0, (byte) 0, true, false);

            VclodHorizonStreamer.ResidentSectionPredicate onlyBedrockResident = new VclodHorizonStreamer.ResidentSectionPredicate() {
                @Override public boolean isResident(int sx, int sy, int sz) { return sx == 2 && sy == 0 && sz == 0; }
                @Override public int residentLod(int sx, int sy, int sz) { return isResident(sx, sy, sz) ? 0 : -1; }
            };

            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> cx == 2 && cz == 0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 12,
                    64, 3, clipmap, coordinator, onlyBedrockResident, diskCache);
            assertEquals(1, dispatched,
                    "Pass 0 interior pre-seed must still seed uncompiled surface sy=4 even after underground sy=0 set FLAG_LIVE_COMMITTED");
        }
    }

    @Test
    void upgradingColumnAfterPartialEvictionTombstonesOrphanCoarseSectionsAtHigherSy() throws Exception {
        VclodHorizonStreamer streamer = new VclodHorizonStreamer();
        ClipmapLodManager clipmap = new ClipmapLodManager();
        clipmap.updateFrame(ConfigTable.defaults(), 1080, 1.428148f, 0.0, 68.0, 0.0, -64, 384, 8);

        int cx = 12;
        int cz = 0;
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             TerrainCoordinator coordinator = new TerrainCoordinator()) {
            // LOD 1 covers sy=4 only; GPU still holds an orphan LOD 4 cap at sy=10 after horizonResidentMask was cleared.
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    VclodCodec.packV4SectionKey(cx, 4, cz), (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);

            VclodHorizonStreamer.ResidentSectionPredicate staleLod4Cap = new VclodHorizonStreamer.ResidentSectionPredicate() {
                @Override
                public boolean isResident(int sx, int sy, int sz) {
                    return sx == cx && sz == cz && (sy == 4 || sy == 10);
                }

                @Override
                public int residentLod(int sx, int sy, int sz) {
                    return isResident(sx, sy, sz) ? 4 : -1;
                }
            };

            // Simulate prior partial arena eviction wiping ColumnHorizonIndex.residentMask to 0L.
            streamer.onArenaSectionEvicted(cx, cz);

            int dispatched = streamer.pumpOutOfRdHorizon(
                    true, (x, z) -> false, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 8,
                    64, 4, clipmap, coordinator, staleLod4Cap, diskCache);
            assertEquals(2, dispatched,
                    "Must enqueue LOD 1 replacement for sy=4 AND EMPTY_TOMBSTONE for orphan LOD 4 cap at sy=10");
        }
    }

    private static void drainUploadedHorizon(
            TerrainCoordinator coordinator,
            VclodHorizonStreamer streamer,
            java.util.concurrent.atomic.AtomicInteger residentLod) throws Exception {
        long deadline = System.nanoTime() + 1_000_000_000L;
        while ((coordinator.queuedCount() > 0 || coordinator.inFlightCount() > 0) && System.nanoTime() < deadline) {
            Thread.sleep(2L);
        }
        TerrainCoordinator.CompletedSection u;
        while ((u = coordinator.pollBackgroundUpload()) != null) {
            int lod = u.packed().lodLevel() & 0xFF;
            if (u.sectionX() == 0 && u.sectionY() == 4) {
                residentLod.set(lod);
            }
            streamer.onSectionUploadOutcome(
                    u.sectionX(), u.sectionY(), u.sectionZ(), (byte) lod, true, false);
        }
    }
}
