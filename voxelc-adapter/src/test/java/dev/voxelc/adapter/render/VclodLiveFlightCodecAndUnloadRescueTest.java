package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.LiveChunkUnloadRescuer;
import dev.voxelc.adapter.world.TerrainCoordinator;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.VclodCodec;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD tests for live-flight codec headroom and {@link LiveChunkUnloadRescuer#needsArchiveRescue}.
 */
final class VclodLiveFlightCodecAndUnloadRescueTest {

    private static VclodCodec.RegionEntry lod1Entry(int sx, int sy, int sz) {
        int[] quads = {
                (2 << 20) | (3 << 16) | (3 << 12) | (sx & 7),
                1 | (3 << dev.voxelc.core.layout.QuadData.POROSITY_AO2_SHIFT)
        };
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz), (byte) 1, (short) 0x7FFF, (byte) 0xF0,
                quads, new int[]{0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void codecQueueCapProvidesFastFlightHeadroom() {
        assertTrue(TerrainCoordinator.MAX_QUEUED_CODEC_TASKS >= 2048,
                "MAX_QUEUED_CODEC_TASKS must provide high-speed C2ME flight headroom (>= 2048)");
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

            // 1. Persisted quadrant (0, 0) warm in RAM WITH column (2, 2) present -> no rescue needed!
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 2, 2),
                    "Column already present in warm persisted region must skip redundant unload capture");

            // 2. Persisted quadrant (0, 0) warm in RAM WITHOUT column (3, 2) (e.g. dropped by LANE_CODEC!) -> RESCUE!
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 3, 2),
                    "Missing column in warm persisted region must trigger unload rescue");

            // 3. Unpersisted sibling quadrant (1, 0) in the SAME partially persisted page (0, 0) -> RESCUE!
            assertTrue(LiveChunkUnloadRescuer.needsArchiveRescue(cache, 10, 2),
                    "Unpersisted sibling quadrant of partially persisted page must trigger unload rescue");
        }

        // 4. Cold reopened persisted region (not yet loaded in RAM) -> skip unload capture (fast pre-baked fly-by)!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPersistedPyramidPage(0, 0));
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(reopened.isRegionLoadedInRam(0, 0));
            assertFalse(LiveChunkUnloadRescuer.needsArchiveRescue(reopened, 2, 2),
                    "Cold persisted pre-baked region must skip unload rescue cleanly");
        }
    }
}
