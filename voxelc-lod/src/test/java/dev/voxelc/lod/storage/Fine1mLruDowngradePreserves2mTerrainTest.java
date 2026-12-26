package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Carbon §5 mandatory boundary regression tests for {@code 1 m} disk LRU in-place {@code 2 m} fold
 * downgrade ({@code VclodFine1mDowngrader}):
 *
 * <ol>
 *   <li>Evicting a quadrant containing 1 {@code fine1m} structure + 63 normal {@code 2 m} terrain
 *       columns preserves {@code store.hasPage(1, rx, rz) == true}, folds ONLY {@code fine1m}
 *       entries to {@code 2 m} ({@code fine1m() == false}), preserves all 63 {@code 2 m} terrain
 *       chunks + custom {@code MaterialKey}s + beacons intact, and stays 100% consistent with
 *       {@link PyramidPageRecord#hasPersistedQuadrant(int)}.
 *   <li>Corrupt-CRC fallback removes the corrupt victim and notifies {@code onQuadrantEvicted} so
 *       {@link PyramidPageRecord} clears its persisted quadrant bit cleanly (zero split-brain).
 *   <li>{@link VclodRegionDiskCache#setFine1mBudgetMiB(int)} defaults to {@code 1024 MiB}, clamps
 *       {@code [128..4096] MiB}, and propagates live budget updates to {@link
 *       VclodPyramidDiskStore}.
 * </ol>
 */
final class Fine1mLruDowngradePreserves2mTerrainTest {

    private static final long TEST_OPTICAL_HASH = 0x1A2B_3C4D_5E6FL;

    @Test
    void lruEvictionFoldsFine1mTo2mInPlacePreservingAll63TerrainColumnsAndPageRecordParity(
            @TempDir Path tempDir) throws Exception {
        BlockCompressor compressor = TestBlockCompressors.identity();

        Map<Integer, VclodCodec.MaterialKey> idToKey =
                Map.of(
                        1, new VclodCodec.MaterialKey("minecraft:stone", (byte) 0),
                        2, new VclodCodec.MaterialKey("minecraft:grass_block", (byte) 2),
                        3, new VclodCodec.MaterialKey("minecraft:oak_planks", (byte) 1));
        Map<VclodCodec.MaterialKey, Integer> keyToId = new HashMap<>();
        idToKey.forEach((id, k) -> keyToId.put(k, id));
        VclodCodec.MaterialKeyLookup keyLookup =
                id -> idToKey.getOrDefault(id, VclodCodec.MaterialKey.SENTINEL);
        VclodCodec.MaterialIdResolver idResolver = key -> keyToId.getOrDefault(key, 0);

        // Measure one mixed (1 fine1m building + 63 2m terrain columns) quadrant record size.
        long capBytes;
        try (VclodPyramidDiskStore probe =
                new VclodPyramidDiskStore(
                        tempDir.resolve("probe"),
                        512 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        TEST_OPTICAL_HASH,
                        compressor,
                        16L * 1024L * 1024L)) {
            int comp =
                    probe.writeLod1QuadrantUnbounded(
                            0,
                            0,
                            mixedQuadrantEntries(0, 0, 1),
                            List.of(new VclodV5Codec.PageBeacon(8, 90, 8, 0xFFEEDD)),
                            keyLookup);
            long oneRecordBytes = VclodV5SegmentFormat.totalRecordBytes(comp);
            // Allow 2 fine1m quadrants; writing 5 quadrants triggers 3 LRU downgrades.
            capBytes = oneRecordBytes * 2L + (oneRecordBytes / 2L);
        }

        Path cacheDir = tempDir.resolve("cache");
        int totalQuadrants = 5;
        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        cacheDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        capBytes,
                        VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                        compressor)) {
            cache.setMaterialPaletteAdapter(TEST_OPTICAL_HASH, keyLookup, idResolver);

            // Stage & flush 5 distinct 8x8 quadrants (rx = 0, 2, 4, 6, 8 -> 5 distinct 256m pages).
            long t = 1_000_000_000L;
            for (int i = 0; i < totalQuadrants; i++) {
                int rx = i * 2;
                int rz = 0;
                for (VclodCodec.RegionEntry re : mixedQuadrantRamEntries(rx, rz, i + 10)) {
                    cache.putEntry(re, t);
                }
                cache.updateSectionBeacons(
                        PackedNodeKey.packLod0(rx * 8, 4, rz * 8),
                        List.of(new VclodV5Codec.PageBeacon(rx * 128 + 8, 92, 8, 0xFFCC44)));
                t += 10_000_000_000L;
                cache.flushDueRegions(t);
            }

            VclodPyramidDiskStore store = cache.pyramidStore();
            assertNotNull(store);
            assertTrue(
                    store.fine1mDiskLruBytes() <= capBytes,
                    "1m disk LRU bytes must remain <= configured cap ("
                            + store.fine1mDiskLruBytes()
                            + " > "
                            + capBytes
                            + ")");
            assertTrue(
                    store.fine1mDiskLruEvictions() >= 3L,
                    "Writing 5 mixed quadrants into a 2-quadrant cap must trigger >= 3 LRU downgrades");

            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            // Evicted oldest 3 quadrants (rx = 0, 2, 4) MUST remain on disk as pure 2m with all 64
            // columns intact!
            for (int i = 0; i < 3; i++) {
                int rx = i * 2;
                int rz = 0;
                assertTrue(
                        store.hasPage(1, rx, rz),
                        "Evicted quadrant ("
                                + rx
                                + ","
                                + rz
                                + ") must still exist on disk (in-place 2m downgrade)");
                assertFalse(
                        store.isFine1mLruTracked(rx, rz),
                        "Downgraded quadrant (" + rx + "," + rz + ") must no longer occupy 1m LRU");
                assertTrue(
                        cache.hasPersistedRegion(rx, rz),
                        "PyramidPageRecord.hasPersistedQuadrant must match store.hasPage == true");
                assertTrue(
                        cache.hasLod1RegionData(rx, rz),
                        "PyramidPageRecord.hasLod1RegionData must match store.hasPage == true");

                assertTrue(store.loadPageConcurrent(1, rx, rz, idResolver, null, false, scratch));
                assertTrue(scratch.outcome().hit());
                int count = scratch.decoded().decodedEntryCount();
                assertEquals(
                        64,
                        count,
                        "All 64 columns (1 downgraded building + 63 2m terrain) must survive");
                int total2mTerrainQuads = 0;
                int downgradedBuildingQuads = 0;
                for (int e = 0; e < count; e++) {
                    assertFalse(
                            scratch.decoded().entryFine1m(e),
                            "Every node in downgraded quadrant ("
                                    + rx
                                    + ","
                                    + rz
                                    + ") must have fine1m() == false");
                    int vqCount = scratch.decoded().entryVoxelQuadCount(e);
                    assertTrue(
                            vqCount > 0,
                            "Every preserved column in downgraded quadrant must keep > 0 quads");
                    long nk = scratch.decoded().entryNodeKey(e);
                    if (PackedNodeKey.originSectionX(nk) == rx * 8
                            && PackedNodeKey.originSectionZ(nk) == rz * 8) {
                        downgradedBuildingQuads += vqCount;
                    } else {
                        total2mTerrainQuads += vqCount;
                    }
                    // Verify MaterialKey round-trip remained lossless (materialId in {1, 2, 3},
                    // never 0 sentinel).
                    int vOff = scratch.decoded().entryVoxelByteOffset(e);
                    int w1 = scratch.decoded().voxelQuadBuffer().getInt(vOff + Integer.BYTES);
                    int matId = w1 & 0xFFFF;
                    assertTrue(
                            matId >= 1 && matId <= 3,
                            "Lossless MaterialKey capture must preserve exact material IDs, got "
                                    + matId);
                }
                assertTrue(
                        total2mTerrainQuads >= 63,
                        "All 63 innocent 2m terrain columns must retain their geometry (quads="
                                + total2mTerrainQuads
                                + ")");
                assertTrue(
                        downgradedBuildingQuads > 0,
                        "Folded fine1m building must retain non-empty 2m geometry");
                assertEquals(
                        1,
                        scratch.decoded().decodedBeaconCount(),
                        "Sparse page beacons must be preserved across in-place 1m -> 2m downgrade");
            }

            // Most recently written 2 quadrants (rx = 6, 8) stay tracked as fine1m.
            for (int i = 3; i < totalQuadrants; i++) {
                int rx = i * 2;
                assertTrue(store.hasPage(1, rx, 0));
                assertTrue(
                        store.isFine1mLruTracked(rx, 0),
                        "Newest quadrant rx=" + rx + " must remain fine1m within budget");
            }
        }

        // Reopen from disk and confirm downgraded 2m quadrants + surviving fine1m quadrants remain
        // 100% consistent.
        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(
                        cacheDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        capBytes,
                        VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                        compressor)) {
            reopened.setMaterialPaletteAdapter(TEST_OPTICAL_HASH, keyLookup, idResolver);
            VclodPyramidDiskStore reopenedStore = reopened.pyramidStore();
            assertNotNull(reopenedStore);
            assertTrue(reopenedStore.fine1mDiskLruBytes() <= capBytes);
            assertEquals(
                    0L,
                    reopenedStore.mountFine1mProbes(),
                    "Clean v2 watermark reopen must perform 0 redundant fine1m probes across downgraded 2m quadrants");
            assertEquals(
                    0L,
                    reopenedStore.totalBytesWritten(),
                    "Clean reopen under unchanged cap must write 0 bytes (no repeat downgrade thrashing)");
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            for (int i = 0; i < 3; i++) {
                int rx = i * 2;
                assertTrue(reopenedStore.hasPage(1, rx, 0));
                assertTrue(reopened.hasPersistedRegion(rx, 0));
                assertTrue(
                        reopenedStore.loadPageConcurrent(
                                1, rx, 0, idResolver, null, false, scratch));
                assertEquals(64, scratch.decoded().decodedEntryCount());
                for (int e = 0; e < 64; e++) {
                    assertFalse(scratch.decoded().entryFine1m(e));
                    assertTrue(scratch.decoded().entryVoxelQuadCount(e) > 0);
                }
            }
        }
    }

    @Test
    void corruptVictimFallsBackToCleanQuadrantEvictionCallbackAndBudgetSetterClamps128To4096MiB(
            @TempDir Path tempDir) throws Exception {
        BlockCompressor compressor = TestBlockCompressors.identity();

        // 1. Default 256 MiB cap & runtime setter clamping [128..4096] MiB.
        try (VclodRegionDiskCache defaults =
                new VclodRegionDiskCache(tempDir.resolve("defaults"), compressor)) {
            assertEquals(
                    256L * 1024L * 1024L,
                    defaults.fine1mBudgetBytes(),
                    "Default 1m disk LRU cap must be 256 MiB");
            defaults.setFine1mBudgetMiB(16);
            assertEquals(
                    128L * 1024L * 1024L,
                    defaults.fine1mBudgetBytes(),
                    "Minimum clamp must be 128 MiB");
            defaults.setFine1mBudgetMiB(9999);
            assertEquals(
                    4096L * 1024L * 1024L,
                    defaults.fine1mBudgetBytes(),
                    "Maximum clamp must be 4096 MiB");
            defaults.setFine1mBudgetMiB(512);
            assertEquals(512L * 1024L * 1024L, defaults.fine1mBudgetBytes());
        }

        // 2. Corrupt victim CRC triggers indexRemoveIfMatch + onQuadrantEvicted clearing
        // PyramidPageRecord.
        long oneRecordBytes;
        try (VclodPyramidDiskStore probe =
                new VclodPyramidDiskStore(
                        tempDir.resolve("probe_corrupt"),
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        TEST_OPTICAL_HASH,
                        compressor,
                        16L * 1024L * 1024L)) {
            int comp =
                    probe.writeLod1QuadrantUnbounded(
                            0,
                            0,
                            mixedQuadrantEntries(0, 0, 1).subList(0, 1),
                            VclodCodec.IDENTITY_KEY_LOOKUP);
            oneRecordBytes = VclodV5SegmentFormat.totalRecordBytes(comp);
        }
        long tightCap = oneRecordBytes + (oneRecordBytes / 2L);

        Path corruptCacheDir = tempDir.resolve("corrupt_cache");
        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        corruptCacheDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        tightCap,
                        1,
                        compressor)) {
            cache.putEntry(mixedQuadrantRamEntries(0, 0, 1).getFirst(), 1_000L);
            cache.flushDueRegions(10_000_000_000L);
            VclodPyramidDiskStore store = cache.pyramidStore();
            assertNotNull(store);
            assertTrue(store.hasPage(1, 0, 0));
            assertTrue(cache.hasLod1RegionData(0, 0));

            // Flip compressed payload bytes in mapped segment for quadrant (0,0) so CRC32 fails on
            // downgrade read.
            VclodPyramidDiskStore.PageLocation loc =
                    store.getLocationLocked(VclodV5Codec.packPageKey(1, 0, 0));
            assertNotNull(loc);
            int payloadByteOff =
                    (int)
                            (loc.recordOffset()
                                    + VclodV5SegmentFormat.RECORD_PREFIX_BYTES
                                    + VclodV5Codec.HEADER_BYTES
                                    + 8L);
            for (int i = 0; i < 4; i++) {
                byte prev = loc.segment().wholeView.get(payloadByteOff + i);
                loc.segment().wholeView.put(payloadByteOff + i, (byte) (prev ^ 0xFF));
            }

            // Flush quadrant (2, 0) exceeding tightCap -> triggers eviction of corrupt (0, 0) +
            // clean RAM trim.
            cache.updateCameraBounds(16, 0, 8);
            cache.putEntry(mixedQuadrantRamEntries(2, 0, 2).getFirst(), 20_000_000_000L);
            cache.flushDueRegions(30_000_000_000L);

            assertFalse(
                    store.hasPage(1, 0, 0),
                    "Corrupt victim quadrant must be evicted from store directory");
            assertFalse(
                    cache.hasLod1RegionData(0, 0),
                    "onQuadrantEvicted callback must clear PyramidPageRecord persistedLod1QuadrantMask (0 split-brain)");
        }
    }

    private static List<VclodV5Codec.PageNodeEntry> mixedQuadrantEntries(int rx, int rz, int seed) {
        List<VclodV5Codec.PageNodeEntry> out = new ArrayList<>(64);
        int baseSx = rx * 8;
        int baseSz = rz * 8;
        int[] palette = {0xFFFFFFFF, 0xFF79C05A};
        for (int lz = 0; lz < 8; lz++) {
            for (int lx = 0; lx < 8; lx++) {
                int sx = baseSx + lx;
                int sz = baseSz + lz;
                long key = PackedNodeKey.packLod0(sx, 4, sz);
                boolean isBuilding = (lx == 0 && lz == 0);
                int[] quads = isBuilding ? fine1mBuildingQuads(seed) : terrain2mQuads(lx, lz, seed);
                out.add(
                        new VclodV5Codec.PageNodeEntry(
                                key,
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 64,
                                (short) 79,
                                quads,
                                new int[0],
                                palette,
                                new byte[0],
                                isBuilding,
                                2,
                                2,
                                true));
            }
        }
        return out;
    }

    private static List<VclodCodec.RegionEntry> mixedQuadrantRamEntries(int rx, int rz, int seed) {
        List<VclodCodec.RegionEntry> out = new ArrayList<>(64);
        int baseSx = rx * 8;
        int baseSz = rz * 8;
        int[] palette = {0xFFFFFFFF, 0xFF79C05A};
        for (int lz = 0; lz < 8; lz++) {
            for (int lx = 0; lx < 8; lx++) {
                int sx = baseSx + lx;
                int sz = baseSz + lz;
                long key = PackedNodeKey.packLod0(sx, 4, sz);
                boolean isBuilding = (lx == 0 && lz == 0);
                int[] quads = isBuilding ? fine1mBuildingQuads(seed) : terrain2mQuads(lx, lz, seed);
                out.add(
                        new VclodCodec.RegionEntry(
                                key,
                                (byte) 1,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (byte) 0xF0,
                                quads,
                                palette,
                                new int[0],
                                (byte) 0,
                                new byte[0],
                                isBuilding));
            }
        }
        return out;
    }

    private static int[] fine1mBuildingQuads(int seed) {
        int[] vq = new int[32];
        for (int i = 0; i < 16; i++) {
            int cx = i & 7;
            int cz = (i >>> 3) & 1;
            vq[i * 2] = QuadData.packWord0Raw(cx, (i + seed) & 7, cz, 1, 1, 2, 0xF0, false);
            vq[i * 2 + 1] = QuadData.packWord1Raw(3, false, false, 0, 0, 0);
        }
        return vq;
    }

    private static int[] terrain2mQuads(int lx, int lz, int seed) {
        int y = (lx + lz + seed) & 7;
        return new int[] {
            QuadData.packWord0Raw(0, y, 0, 8, 8, 2, 0xF0, true),
            QuadData.packWord1Raw(2, false, false, 0, 0, 1),
            QuadData.packWord0Raw(0, 0, 0, 8, Math.max(1, y), 0, 0xE0, false),
            QuadData.packWord1Raw(1, false, false, 0, 0, 0)
        };
    }
}
