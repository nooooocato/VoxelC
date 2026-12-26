package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link VclodEventQueue} deduplication, bounding, legacy cleanup, and sidecar
 * writing.
 */
final class VclodEventQueueTest {

    @Test
    void deduplicatesUpdatedPagesAndArchivedTilesAndAllowsReEnqueueAfterDrain() {
        VclodEventQueue q = new VclodEventQueue();
        q.recordPyramidPageUpdated(42L);
        q.recordPyramidPageUpdated(42L);
        q.recordPyramidPageUpdated(99L);

        List<Long> pages = new ArrayList<>();
        assertEquals(2, q.drainRecentlyUpdatedPyramidPages(pages::add));
        assertEquals(List.of(42L, 99L), pages);

        // After drain, the same key can be enqueued again cleanly.
        q.recordPyramidPageUpdated(42L);
        pages.clear();
        assertEquals(1, q.drainRecentlyUpdatedPyramidPages(pages::add));
        assertEquals(List.of(42L), pages);

        q.recordLod1TileArchived(7L);
        q.recordLod1TileArchived(7L);
        List<Long> tiles = new ArrayList<>();
        assertEquals(1, q.drainRecentlyArchivedLod1Tiles(tiles::add));
        assertEquals(List.of(7L), tiles);
    }

    @Test
    void purgesLegacyV4FilesWithoutTouchingV5StoreOrOtherFiles(@TempDir Path tempDir)
            throws Exception {
        Path legacy = Files.writeString(tempDir.resolve("r.0.0.vclod"), "old");
        Path legacyTmp = Files.writeString(tempDir.resolve("r.-1.2.vclod.tmp"), "tmp");
        Path keep = Files.writeString(tempDir.resolve("keep.txt"), "keep");

        VclodEventQueue.purgeLegacyV4Files(tempDir);
        assertFalse(Files.exists(legacy));
        assertFalse(Files.exists(legacyTmp));
        assertTrue(Files.exists(keep));

        VclodEventQueue.writeCloseMetricsSidecar(tempDir, 1234L, 12.5, 4096L, 8192L, 3L, 0);
        Path sidecar = tempDir.resolve("last_close_metrics.json");
        assertTrue(Files.exists(sidecar));
        assertTrue(Files.readString(sidecar).contains("\"pid\":1234"));
    }

    @Test
    void overflowSetsFlagAndResetsOnConsume() {
        VclodEventQueue q = new VclodEventQueue();
        assertFalse(q.consumeOverflowed());
        for (int i = 0; i < VclodEventQueue.MAX_RECENT_LOADED_QUEUE + 5; i++) {
            q.recordRegionLoaded(i);
        }
        assertTrue(
                q.consumeOverflowed(),
                "Exceeding queue cap must flag overflow for quadtree full-refresh sweep");
        assertFalse(q.consumeOverflowed(), "consumeOverflowed() must reset the latch");
    }
}
