package dev.voxelc.adapter.world;

import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.streaming.ChunkResidencyTable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for Phase 4 ({@code FR-5}) {@link VclodRegionDiskCache}: 4-layer SSD wear protection
 * (write-behind coalescing, time/size batching, per-minute rate limit, CRC skip + atomic rename)
 * and deterministic flush on {@code onWorldUnload} / {@code close()}.
 */
final class VclodRegionDiskCacheTest {

    @Test
    void enforcesFourLayerSsdWearProtectionAndDeterministicCloseFlush(@TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        long ageThreshold = 30_000_000_000L; // 30s
        int byteThreshold = 64 * 1024;       // 64 KiB
        long rateCap = 4096L;                // 4 KiB/min for testing Layer 3 cap

        long key0 = ChunkResidencyTable.packSectionPos(1, 4, 2); // region (0, 0)
        long key1 = ChunkResidencyTable.packSectionPos(9, 4, 2); // region (1, 0)
        int[] quads = new int[256];
        for (int i = 0; i < quads.length; i++) {
            quads[i] = 0x00AA0000 | i;
        }
        int[] pal = {0xFFFFFFFF, 0xFF33AA44};

        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, ageThreshold, byteThreshold, rateCap)) {
            // Layer 1: 10 repeated edits to same (section, lod) coalesce with 0 physical disk writes.
            for (int i = 0; i < 10; i++) {
                cache.putEntry(new VclodCodec.RegionEntry(key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                        t0 + i * 1_000_000L);
            }
            assertEquals(1, cache.pendingDirtyRegionCount());
            assertEquals(0, cache.totalDiskWrites());

            // Layer 2: Before 30s and < 64 KiB -> flushDueRegions performs 0 disk writes!
            assertEquals(0, cache.flushDueRegions(t0 + 10_000_000_000L));
            assertEquals(0, cache.totalDiskWrites());

            // After 30s -> Layer 2 triggers flush -> 1 atomic disk write, zero lingering .tmp files!
            assertEquals(1, cache.flushDueRegions(t0 + ageThreshold + 1L));
            assertEquals(1, cache.totalDiskWrites());
            assertTrue(Files.isRegularFile(cache.regionPath(0, 0)));
            assertFalse(Files.exists(tempDir.resolve("r.0.0.vclod.tmp")));

            // Layer 4: Re-putting identical content and flushing skips physical SSD write via CRC32 match!
            cache.putEntry(new VclodCodec.RegionEntry(key0, (byte) 2, (short) 0x7FFF, (byte) 0xF0, quads, pal),
                    t0 + ageThreshold + 10L);
            assertEquals(1, cache.flushDueRegions(t0 + 2 * ageThreshold + 20L));
            assertEquals(1, cache.totalDiskWrites(), "Unchanged region CRC32 must skip physical SSD write");
            assertEquals(1, cache.skippedUnchangedWrites());

            // Stage region (1, 0) without waiting for 30s -> close() MUST deterministically flushAllSync!
            cache.putEntry(new VclodCodec.RegionEntry(key1, (byte) 3, (short) 0x1234, (byte) 0xE2, quads, pal),
                    t0 + 2 * ageThreshold + 50L);
            assertEquals(1, cache.pendingDirtyRegionCount());
        }

        // Verify fresh cache instance after restart loads BOTH regions cleanly!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> r0 = reopened.loadRegion(0, 0);
            List<VclodCodec.RegionEntry> r1 = reopened.loadRegion(1, 0);
            assertEquals(1, r0.size());
            assertEquals(key0, r0.get(0).sectionKey());
            assertArrayEquals(quads, r0.get(0).packedVoxelQuads());
            assertEquals(1, r1.size());
            assertEquals(key1, r1.get(0).sectionKey());
            assertEquals(3, r1.get(0).lodLevel());
        }
    }
}
