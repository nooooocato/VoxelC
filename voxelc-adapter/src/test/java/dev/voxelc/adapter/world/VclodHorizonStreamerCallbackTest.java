package dev.voxelc.adapter.world;

import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
