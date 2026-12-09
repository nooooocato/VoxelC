package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import java.nio.file.Path;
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
            long validKey = ChunkResidencyTable.packSectionPos(6, 4, 0);
            long headlessKey = ChunkResidencyTable.packSectionPos(7, 0, 0);

            // Seed one valid sky-lit column (6, 0) and one headless unlit underground column (7, 0).
            int[] quads = new int[]{0x00AA0001, 0x00AA0002, 0x00AA0003, 0x00AA0004};
            int[] pal = new int[]{0xFFFFFFFF, 0xFF33AA44};
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    validKey, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal), 1L);
            diskCache.putEntry(new VclodCodec.RegionEntry(
                    headlessKey, (byte) 2, (short) 0x7FFF, (byte) 0x00, quads, pal), 2L);

            // First pump: dispatches (6, 4, 0) into in-flight; headless (7, 0) and empty columns are NOT tracked.
            int dispatched1 = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(1, dispatched1, "Valid sky-lit horizon section must be dispatched");
            assertEquals(0, streamer.trackedHorizonColumnCount(),
                    "Horizon column must NOT be marked resident before GPU upload confirmation");
            assertEquals(0, streamer.countEmptyTrackedHorizonColumns((sx, sy, sz) -> false, -4, 15),
                    "Unconfirmed or headless columns must never leak into empty tracked horizon holes");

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
            assertEquals(0, streamer.trackedHorizonColumnCount());

            // Case 2: Arena rejects upload at 85% pressure (uploaded=false, empty=false) -> must RETRY!
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 2, false, false);
            assertEquals(0, streamer.trackedHorizonColumnCount());

            int retriedAfterReject = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertEquals(1, retriedAfterReject, "85%-arena-rejected horizon column must be retried instead of stranded");

            // Case 3: Confirmed GPU upload -> promotes to resident horizon column with 0 empty holes!
            streamer.onSectionUploadOutcome(6, 4, 0, (byte) 2, true, false);
            assertEquals(1, streamer.trackedHorizonColumnCount(),
                    "Confirmed GPU upload must promote horizon column to resident");
            assertEquals(0, streamer.countEmptyTrackedHorizonColumns(
                    (sx, sy, sz) -> sx == 6 && sy == 4 && sz == 0, -4, 15));

            // Already resident -> must NOT re-dispatch.
            int dispatchedAfterUpload = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> sx == 6 && sy == 4 && sz == 0, diskCache);
            assertEquals(0, dispatchedAfterUpload);

            // Case 4: Arena evicts section -> clears resident tracking, rewinds scanRing, and RETRIES!
            streamer.onArenaSectionEvicted(6, 0);
            assertEquals(0, streamer.trackedHorizonColumnCount());

            int retriedAfterEvict = streamer.pumpOutOfRdHorizon(
                    true, (cx, cz) -> false, 0.0, 0.0, 12, 3, clipmap, coordinator,
                    (sx, sy, sz) -> false, diskCache);
            assertTrue(retriedAfterEvict >= 1, "Evicted horizon column must be retried on next pump");
        }
    }

    @Test
    void travelAheadPrefetchWarmsRdEdgeRegionsAndUnloadFallbackObeys300UsBudget() throws Exception {
        int[] quads = new int[]{0x00AA0001, 0x00AA0002};
        int[] pal = new int[]{0xFFFFFFFF};
        // Region ahead of +X travel at RD=12: chunk (11, 0) lies inside [RD-2, RD] -> region (1, 0).
        long aheadKey = ChunkResidencyTable.packSectionPos(11, 4, 0);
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
}
