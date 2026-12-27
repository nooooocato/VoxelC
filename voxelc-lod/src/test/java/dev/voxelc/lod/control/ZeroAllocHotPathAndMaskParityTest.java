package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import dev.voxelc.lod.PrimitiveLongObjectMap;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies zero-allocation hot-path lookups ({@link PrimitiveLongObjectMap}, {@link
 * PrimitiveLongHashSet}, {@link PrimitiveLongLongMap}, {@link
 * VclodRegionDiskCache#findSectionInRam}) and exact parity of {@link
 * ClipDerivedChildBuilder#computeSubCellMask64}.
 */
final class ZeroAllocHotPathAndMaskParityTest {

    @Test
    void primitiveCollectionsHandleSentinelZeroAndDeletionsCorrectly() {
        PrimitiveLongObjectMap<String> objMap = new PrimitiveLongObjectMap<>();
        assertNull(objMap.get(0L));
        assertNull(objMap.get(Long.MIN_VALUE));
        objMap.put(Long.MIN_VALUE, "sentinel");
        objMap.put(0L, "zero");
        for (int i = 1; i <= 64; i++) {
            objMap.put(i * 17L, "v" + i);
        }
        assertEquals("sentinel", objMap.get(Long.MIN_VALUE));
        assertEquals("zero", objMap.get(0L));
        assertEquals("v32", objMap.get(32 * 17L));
        assertEquals(66, objMap.size());
        assertEquals("sentinel", objMap.remove(Long.MIN_VALUE));
        assertNull(objMap.get(Long.MIN_VALUE));
        assertEquals(65, objMap.size());

        PrimitiveLongHashSet set = new PrimitiveLongHashSet(4);
        assertTrue(set.add(Long.MIN_VALUE));
        assertFalse(set.add(Long.MIN_VALUE));
        assertTrue(set.add(0L));
        for (long k = 1; k <= 50; k++) {
            assertTrue(set.add(k * 31L));
        }
        assertTrue(set.contains(Long.MIN_VALUE));
        assertTrue(set.contains(0L));
        assertTrue(set.remove(Long.MIN_VALUE));
        assertFalse(set.contains(Long.MIN_VALUE));
        for (long k = 1; k <= 25; k++) {
            assertTrue(set.remove(k * 31L));
        }
        for (long k = 26; k <= 50; k++) {
            assertTrue(set.contains(k * 31L));
        }
        assertEquals(26, set.size());

        PrimitiveLongLongMap map = new PrimitiveLongLongMap(4);
        map.put(Long.MIN_VALUE, 5L);
        map.put(0L, 10L);
        for (long k = 1; k <= 30; k++) {
            map.put(k * 13L, k);
        }
        int drained = map.removeValuesAtMost(10L);
        assertEquals(12, drained);
        assertFalse(map.containsKey(Long.MIN_VALUE));
        assertFalse(map.containsKey(0L));
        assertFalse(map.containsKey(10 * 13L));
        assertTrue(map.containsKey(11 * 13L));
        assertEquals(20, map.size());
    }

    @Test
    void subCellMask64MatchesExactQuadScanAcrossLod2AndLod4Parents() {
        // Build synthetic quads covering several cells across all 6 directions.
        int[] quads = {
            packW0(0, 2, 0, 3, 2, 2), 0x0000_0001, // UP at y=2, x=[0..2], z=[0..1]
            packW0(12, 8, 12, 4, 4, 2), 0x0000_0002, // UP at y=8, x=[12..15], z=[12..15]
            packW0(5, 4, 6, 3, 3, 0), 0x0000_0003, // EAST at x=5, z=[6..8], y=[4..6]
            packW0(9, 1, 10, 4, 3, 4), 0x0000_0004 // SOUTH at z=10, x=[9..12], y=[1..3]
        };

        long l2Key = PackedNodeKey.pack(2, 1, 2, 0);
        VclodV5Codec.PageNodeEntry l2Entry =
                new VclodV5Codec.PageNodeEntry(
                        l2Key,
                        (byte) 2,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 63,
                        quads,
                        new int[0],
                        new int[] {0xFFFF_FFFF},
                        new byte[0],
                        false);
        long l2Mask = ClipDerivedChildBuilder.computeSubCellMask64(l2Entry);
        int ox2 = PackedNodeKey.originSectionX(l2Key);
        int oy2 = PackedNodeKey.originSectionY(l2Key);
        int oz2 = PackedNodeKey.originSectionZ(l2Key);
        for (int dx = 0; dx < 4; dx++) {
            for (int dy = 0; dy < 4; dy++) {
                for (int dz = 0; dz < 4; dz++) {
                    long child = PackedNodeKey.packLod0(ox2 + dx, oy2 + dy, oz2 + dz);
                    boolean expected =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(l2Entry, child);
                    boolean fast =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                                    l2Entry, l2Mask, child);
                    assertEquals(
                            expected,
                            fast,
                            "L2->L1 mask64 parity mismatch at (" + dx + "," + dy + "," + dz + ")");
                }
            }
        }

        long l4Key = PackedNodeKey.pack(4, 0, 0, 0);
        VclodV5Codec.PageNodeEntry l4Entry =
                new VclodV5Codec.PageNodeEntry(
                        l4Key,
                        (byte) 4,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 255,
                        quads,
                        new int[0],
                        new int[] {0xFFFF_FFFF},
                        new byte[0],
                        false);
        long l4Mask = ClipDerivedChildBuilder.computeSubCellMask64(l4Entry);
        long[] l4Exact = ClipDerivedChildBuilder.computeExactCellMask4096(l4Entry);
        for (int dx = 0; dx < 16; dx++) {
            for (int dy = 0; dy < 16; dy++) {
                for (int dz = 0; dz < 16; dz++) {
                    long child = PackedNodeKey.packLod0(dx, dy, dz);
                    boolean expected =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(l4Entry, child);
                    boolean fast64 =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                                    l4Entry, l4Mask, child);
                    boolean fastExact =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                                    l4Entry, l4Mask, l4Exact, child);
                    assertEquals(
                            expected,
                            fast64,
                            "L4->L1 mask64 parity mismatch at (" + dx + "," + dy + "," + dz + ")");
                    assertEquals(
                            expected,
                            fastExact,
                            "L4->L1 exactCellMask4096 parity mismatch at ("
                                    + dx
                                    + ","
                                    + dy
                                    + ","
                                    + dz
                                    + ")");
                }
            }
        }

        long l3Key = PackedNodeKey.pack(3, 0, 0, 0);
        VclodV5Codec.PageNodeEntry l3Entry =
                new VclodV5Codec.PageNodeEntry(
                        l3Key,
                        (byte) 3,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 0,
                        (short) 127,
                        quads,
                        new int[0],
                        new int[] {0xFFFF_FFFF},
                        new byte[0],
                        false);
        long l3Mask = ClipDerivedChildBuilder.computeSubCellMask64(l3Entry);
        long[] l3Exact = ClipDerivedChildBuilder.computeExactCellMask4096(l3Entry);
        for (int dx = 0; dx < 8; dx++) {
            for (int dy = 0; dy < 8; dy++) {
                for (int dz = 0; dz < 8; dz++) {
                    long child = PackedNodeKey.packLod0(dx, dy, dz);
                    boolean expected =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(l3Entry, child);
                    boolean fastExact =
                            ClipDerivedChildBuilder.hasClippedQuadsInChildBounds(
                                    l3Entry, l3Mask, l3Exact, child);
                    assertEquals(
                            expected,
                            fastExact,
                            "L3->L1 exactCellMask4096 parity mismatch at ("
                                    + dx
                                    + ","
                                    + dy
                                    + ","
                                    + dz
                                    + ")");
                }
            }
        }
    }

    @Test
    void fine1mEntriesPreFoldOffRenderThreadAndHotLookupsRemainZeroAlloc(@TempDir Path tmpDir)
            throws Exception {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tmpDir)) {
            long secKey = PackedNodeKey.packLod0(3, 4, 5);
            VclodCodec.RegionEntry fineEntry =
                    new VclodCodec.RegionEntry(
                            secKey,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(0, 0, 0, 2, 2, 2), 1, packW0(4, 2, 4, 2, 2, 2), 2},
                            new int[] {0xFFFF_FFFF},
                            new int[0],
                            (byte) 0,
                            new byte[0],
                            true);
            cache.putColumnAtomic(3, 5, 0, 7, List.of(fineEntry), 1_000L, false);

            VclodCodec.RegionEntry folded = cache.findFolded2mSectionInRam(secKey);
            assertNotNull(
                    folded, "fine1m putColumnAtomic must pre-fold 2m entry off the Render Thread");
            assertFalse(folded.fine1m(), "Pre-folded entry must be 2m (fine1m == false)");
            assertTrue(cache.mayHaveRenderableLod1SectionInRam(3, 4, 5));
            assertFalse(cache.mayHaveRenderableLod1SectionInRam(3, 5, 5));
            assertTrue(cache.hasAnyDataInPage(0, 0));
            assertFalse(cache.hasAnyDataInPage(5, 5));

            long[] snap1 = cache.knownHorizonPageCoordsSnapshot();
            long[] snap2 = cache.knownHorizonPageCoordsSnapshot();
            assertEquals(1, snap1.length);
            assertTrue(
                    snap1 == snap2,
                    "Unchanged knownHorizonPageCoordsSnapshot must return cached primitive array");

            for (int i = 0; i < 20_000; i++) {
                cache.findFolded2mSectionInRam(secKey);
                cache.mayHaveRenderableLod1SectionInRam(3, 4, 5);
                cache.hasAnyDataInPage(0, 0);
                cache.knownHorizonPageCoordsSnapshot();
            }

            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean mx
                    && mx.isThreadAllocatedMemorySupported()) {
                long tid = Thread.currentThread().threadId();
                long before = mx.getThreadAllocatedBytes(tid);
                int hits = 0;
                for (int i = 0; i < 10_000; i++) {
                    if (cache.findFolded2mSectionInRam(secKey) != null) {
                        hits++;
                    }
                    if (cache.mayHaveRenderableLod1SectionInRam(3, 4, 5)) {
                        hits++;
                    }
                    if (cache.hasAnyDataInPage(0, 0)) {
                        hits++;
                    }
                    if (cache.knownHorizonPageCoordsSnapshot().length == 1) {
                        hits++;
                    }
                }
                long allocated = mx.getThreadAllocatedBytes(tid) - before;
                assertEquals(40_000, hits);
                assertEquals(
                        0L,
                        allocated,
                        "Pre-folded 2m / bitmask / cached page snapshot lookups must allocate 0 bytes on Render Thread");
            }
        }
    }

    @Test
    void diskCacheHotRamLookupsAllocateZeroBytes(@TempDir Path tmpDir) throws Exception {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tmpDir)) {
            long secKey = PackedNodeKey.packLod0(3, 4, 5);
            VclodCodec.RegionEntry entry =
                    new VclodCodec.RegionEntry(
                            secKey,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(0, 0, 0, 1, 1, 2), 1},
                            new int[] {0xFFFF_FFFF});
            cache.putColumnAtomic(3, 5, 0, 7, List.of(entry), 1_000L, false);

            assertTrue(cache.hasLoadedColumnData(3, 5));
            assertTrue(cache.hasLoadedColumnLod1Data(3, 5));
            assertFalse(cache.hasLoadedColumnData(4, 5));
            assertNotNull(cache.findSectionInRam(secKey, (byte) 1));
            assertNull(cache.findSectionInRam(PackedNodeKey.packLod0(4, 4, 5), (byte) 1));

            // Warm up JIT past Tier-4 C2 invocation threshold before measuring allocations
            for (int i = 0; i < 20_000; i++) {
                cache.hasLoadedColumnData(3, 5);
                cache.hasLoadedColumnLod1Data(3, 5);
                cache.findSectionInRam(secKey, (byte) 1);
                cache.findSectionInRam(PackedNodeKey.packLod0(4, 4, 5), (byte) 1);
                cache.isRegionLoadedInRam(0, 0);
            }

            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean mx
                    && mx.isThreadAllocatedMemorySupported()) {
                long tid = Thread.currentThread().threadId();
                long before = mx.getThreadAllocatedBytes(tid);
                int hits = 0;
                for (int i = 0; i < 10_000; i++) {
                    if (cache.hasLoadedColumnData(3, 5)) {
                        hits++;
                    }
                    if (cache.hasLoadedColumnLod1Data(3, 5)) {
                        hits++;
                    }
                    if (cache.findSectionInRam(secKey, (byte) 1) != null) {
                        hits++;
                    }
                    if (cache.findSectionInRam(PackedNodeKey.packLod0(4, 4, 5), (byte) 1) == null) {
                        hits++;
                    }
                    if (cache.isRegionLoadedInRam(0, 0)) {
                        hits++;
                    }
                }
                long allocated = mx.getThreadAllocatedBytes(tid) - before;
                assertEquals(50_000, hits);
                assertEquals(
                        0L,
                        allocated,
                        "50,000 hot RAM lookups on VclodRegionDiskCache must allocate 0 bytes");
            }
        }
    }

    @Test
    void superNodePageCacheRefreshesInPlaceOnFlushWithoutLeavingNullGap(@TempDir Path tmpDir)
            throws Exception {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tmpDir)) {
            long secA = PackedNodeKey.packLod0(1, 4, 1);
            VclodCodec.RegionEntry entryA =
                    new VclodCodec.RegionEntry(
                            secA,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(0, 0, 0, 2, 2, 2), 1},
                            new int[] {0xFFFF_FFFF});
            cache.putColumnAtomic(1, 1, 0, 7, List.of(entryA), 1_000L, true);
            cache.flushAllSync();

            // Load L2 page (0,0) into RAM superNodePages cache.
            assertFalse(cache.loadSuperNodePageSync(2, 0, 0).isEmpty());
            assertNotNull(
                    cache.getCachedSuperNodePage(2, 0, 0),
                    "L2 super-node page must be cached in RAM after sync load");

            // Write a second column in the same 256m page and flush again (triggers L2 rollup +
            // in-place refresh).
            long secB = PackedNodeKey.packLod0(2, 4, 2);
            VclodCodec.RegionEntry entryB =
                    new VclodCodec.RegionEntry(
                            secB,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(0, 0, 0, 2, 2, 2), 1},
                            new int[] {0xFFFF_FFFF});
            cache.putColumnAtomic(2, 2, 0, 7, List.of(entryB), 2_000L, true);
            cache.flushAllSync();

            assertNotNull(
                    cache.getCachedSuperNodePage(2, 0, 0),
                    "Flushing/rolling up an updated page must refresh cached L2 super-node page in-place (never null gap)");
        }
    }

    @Test
    void tinyNonSyncWarmDeltaOnLargePersistedPageDefersPast3sAgeDueWhileSyncEditFlushes(
            @TempDir Path tmpDir) throws Exception {
        // Seed a >128 KiB persisted L1 page so warm rewrite deferral engages (preventing 6.7x
        // writeAmp).
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tmpDir)) {
            int[] heavyQuads = new int[4096];
            for (int i = 0; i < 2048; i++) {
                heavyQuads[i * 2] = packW0(i & 15, (i >>> 4) & 15, (i >>> 8) & 15, 1, 1, i % 6);
                heavyQuads[i * 2 + 1] = 1 + (i % 7);
            }
            for (int cx = 0; cx < 8; cx++) {
                for (int cz = 0; cz < 8; cz++) {
                    long sec = PackedNodeKey.packLod0(cx, 4, cz);
                    seeder.putColumnAtomic(
                            cx,
                            cz,
                            0,
                            7,
                            List.of(
                                    new VclodCodec.RegionEntry(
                                            sec,
                                            (byte) 1,
                                            (short) 0x7FFF,
                                            (byte) 0xF0,
                                            heavyQuads,
                                            new int[] {0xFFFF_FFFF})),
                            1_000L,
                            true);
                }
            }
            seeder.flushAllSync();
        }

        try (VclodRegionDiskCache warm = new VclodRegionDiskCache(tmpDir)) {
            long writesAtOpen = warm.totalDiskWrites();
            long t0 = 10_000_000_000L;
            // Stage a tiny 1-quad non-syncEdit delta in the pre-existing >128 KiB page:
            // must be deferred even after 10s (> 3s DEFAULT_FLUSH_AGE_NANOS)!
            warm.putEntry(
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(0, 5, 0),
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(0, 0, 0, 1, 1, 2), 1},
                            new int[] {0xFFFF_FFFF}),
                    t0,
                    false);
            assertEquals(
                    0,
                    warm.flushDueRegions(t0 + 10_000_000_000L),
                    "Tiny non-syncEdit warm delta on >=128 KiB persisted page must not trigger 3s ageDue rewrite");
            assertEquals(writesAtOpen, warm.totalDiskWrites());

            // Now mark a real player syncEdit on the same page: must flush promptly after 3s
            // ageDue!
            warm.putEntry(
                    new VclodCodec.RegionEntry(
                            PackedNodeKey.packLod0(0, 5, 0),
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {packW0(1, 0, 0, 1, 1, 2), 1},
                            new int[] {0xFFFF_FFFF}),
                    t0,
                    true);
            assertTrue(
                    warm.flushDueRegions(t0 + 4_000_000_000L) > 0,
                    "Player syncEdit must flush promptly at 3s ageDue");
        }
    }

    @Test
    void activelyStreamedPageCoalescesAcross3sEarliestAgeAndFlushesAfter3sQuiet(
            @TempDir Path tmpDir) throws Exception {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tmpDir)) {
            cache.updateCameraBounds(0, 0, 12);
            long t = 1_000_000_000L;
            // Stream 6 columns into the same 256m page at 1s intervals (total span 5s > 3s earliest
            // age):
            // quiet-age coalescing must NOT prematurely flush mid-page while columns keep arriving!
            for (int step = 0; step < 6; step++) {
                long sec = PackedNodeKey.packLod0(step, 4, 0);
                cache.putColumnAtomic(
                        step,
                        0,
                        0,
                        7,
                        List.of(
                                new VclodCodec.RegionEntry(
                                        sec,
                                        (byte) 1,
                                        (short) 0x7FFF,
                                        (byte) 0xF0,
                                        new int[] {packW0(0, 0, 0, 2, 2, 2), 1},
                                        new int[] {0xFFFF_FFFF})),
                        t + step * 1_000_000_000L,
                        false);
                assertEquals(
                        0,
                        cache.flushDueRegions(t + step * 1_000_000_000L + 500_000_000L),
                        "Actively streamed 256m page must coalesce rather than flushing every 3s mid-flight");
            }
            // Once quiet for >= 3s after the latest write (step 5 at t+5s -> check at t+8.5s), it
            // flushes once!
            assertTrue(
                    cache.flushDueRegions(t + 8_500_000_000L) > 0,
                    "Page must flush cleanly after 3s of quiet following active streaming");
        }
    }

    private static int packW0(int x, int y, int z, int w, int h, int dir) {
        return (x & 0xF)
                | ((y & 0xF) << 4)
                | ((z & 0xF) << 8)
                | (((w - 1) & 0xF) << 12)
                | (((h - 1) & 0xF) << 16)
                | ((dir & 0x7) << 20);
    }
}
