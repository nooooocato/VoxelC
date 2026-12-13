package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.adapter.world.VclodRegionDiskCache;
import dev.voxelc.core.lod.VclodCodec;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD tests for Task 3:
 * <ul>
 *   <li>{@link TerrainCoordinator#MAX_QUEUED_CODEC_TASKS} expanded to {@code 512} for fast-flight headroom;</li>
 *   <li>{@link ClientFramePipeline#shouldSkipLegacyUnloadCapture} checks region-level persistence and
 *       per-column RAM presence so partial persisted pages and shed columns still trigger unload rescue;</li>
 *   <li>Primitive super-node slicing parity when legacy multi-tier RAM import is explicitly requested.</li>
 * </ul>
 */
final class VclodLiveFlightCodecAndUnloadRescueTest {

    private static VclodCodec.RegionEntry lod1Entry(int sx, int sy, int sz) {
        int[] quads = {
                (2 << 20) | (3 << 16) | (3 << 12) | (sx & 7),
                1 | (3 << dev.voxelc.core.layout.QuadData.POROSITY_AO2_SHIFT)
        };
        return new VclodCodec.RegionEntry(
                VclodCodec.packV4SectionKey(sx, sy, sz), (byte) 1, (short) 0x7FFF, (byte) 0xF0,
                quads, new int[]{0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void codecQueueCapProvidesFastFlightHeadroom() {
        assertEquals(512, TerrainCoordinator.MAX_QUEUED_CODEC_TASKS,
                "MAX_QUEUED_CODEC_TASKS must be expanded to 512 to prevent fast-flight live-bake shedding");
    }

    @Test
    void unloadRescueTriggersForUnpersistedQuadrantAndMissingColumnInWarmRegion(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Persist ONLY quadrant (rx=0, rz=0) of page (0, 0) (chunk (2, 2)).
            cache.putEntry(lod1Entry(2, 4, 2), t0);
            cache.flushAllSync();
            assertTrue(cache.hasPersistedPyramidPage(0, 0));
            assertTrue(cache.hasPersistedRegion(0, 0));
            assertFalse(cache.hasPersistedRegion(1, 0),
                    "Unflushed sibling quadrant (1, 0) must NOT report persisted");

            // 1. Persisted quadrant (0, 0) warm in RAM WITH column (2, 2) present -> skip legacy unload capture!
            assertTrue(ClientFramePipeline.shouldSkipLegacyUnloadCapture(cache, 2, 2),
                    "Column already present in warm persisted region must skip redundant unload capture");

            // 2. Persisted quadrant (0, 0) warm in RAM WITHOUT column (3, 2) (e.g. dropped by LANE_CODEC!) -> RESCUE!
            assertFalse(ClientFramePipeline.shouldSkipLegacyUnloadCapture(cache, 3, 2),
                    "Missing column in warm persisted region must NOT skip unload rescue");

            // 3. Unpersisted sibling quadrant (1, 0) in the SAME partially persisted page (0, 0) -> RESCUE!
            assertFalse(ClientFramePipeline.shouldSkipLegacyUnloadCapture(cache, 10, 2),
                    "Unpersisted sibling quadrant of partially persisted page must NOT skip unload rescue");
        }

        // 4. Cold reopened persisted region (not yet loaded in RAM) -> skip legacy unload capture (fast pre-baked fly-by)!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPersistedPyramidPage(0, 0));
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(reopened.isRegionLoadedInRam(0, 0));
            assertTrue(ClientFramePipeline.shouldSkipLegacyUnloadCapture(reopened, 2, 2),
                    "Cold persisted pre-baked region must skip legacy unload capture cleanly");
        }
    }
}
