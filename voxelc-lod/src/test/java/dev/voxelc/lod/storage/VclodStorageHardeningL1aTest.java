package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.VclodV5SegmentFormat;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 hardening tests for {@code Track L-1a} Phase 2: tier-bit stripping, bounded {@code <= 256 MiB}
 * static {@code 1 m} disk LRU + RAM LRU, randomized torn-tail crash recovery, and safe {@code <=
 * 100 ms} cooperative exit flush.
 */
final class VclodStorageHardeningL1aTest {

    private static List<VclodV5Codec.PageNodeEntry> fine1mQuadrantNodes(int rx, int rz, int seed) {
        int sx = rx * 8;
        int sz = rz * 8;
        long dirtyTierKey = PackedNodeKey.withTier(PackedNodeKey.fromSection(0, sx, 4, sz), 3);
        int[] vq = new int[32];
        for (int i = 0; i < 16; i++) {
            int cx = i & 7;
            int cz = (i >>> 3) & 1;
            vq[i * 2] =
                    QuadData.packWord0Raw(cx, (i + seed) & 7, cz, cx + 1, cz + 1, 2, 0xF0, true);
            vq[i * 2 + 1] = QuadData.packWord1Raw(1 + ((seed + i) & 7), false, false, 0, 3, 1);
        }
        return List.of(
                new VclodV5Codec.PageNodeEntry(
                        dirtyTierKey,
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        new int[] {0xFFFFFFFF, 0xFF79C05A},
                        new byte[0],
                        true,
                        2,
                        4,
                        true));
    }

    private static VclodCodec.RegionEntry ramEntryWithTier(int sx, int sy, int sz, int tier) {
        long key = PackedNodeKey.withTier(PackedNodeKey.packLod0(sx, sy, sz), tier);
        int[] quads = {
            QuadData.packWord0Raw(0, 0, 0, 4, 4, 2, 0xF0, true),
            QuadData.packWord1Raw(3, false, false, 0, 3, 1)
        };
        return new VclodCodec.RegionEntry(
                key,
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                new int[] {0xFFFFFFFF, 0xFF79C05A},
                new int[0],
                (byte) 0,
                new byte[0],
                true);
    }

    @Test
    void tierBitsClearedAtEveryRamAndPersistedVclod5Boundary(@TempDir Path tempDir)
            throws Exception {
        long rawWithTier = PackedNodeKey.withTier(PackedNodeKey.packLod0(3, 5, 7), 3);
        assertTrue((rawWithTier & PackedNodeKey.TIER_BITS) != 0L);

        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        tempDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        VclodRegionDiskCache.DEFAULT_FLUSH_THRESHOLD_BYTES,
                        VclodStatic1mDiskLru.DEFAULT_MAX_BYTES,
                        VclodRegionDiskCache.MAX_CLEAN_RAM_REGIONS,
                        TestBlockCompressors.identity())) {
            cache.putEntry(ramEntryWithTier(3, 5, 7, 3), 1_000L);
            VclodCodec.RegionEntry fromRam = cache.findSectionInRam(rawWithTier, (byte) 1);
            assertNotNull(fromRam);
            assertEquals(
                    0L,
                    fromRam.sectionKey() & PackedNodeKey.TIER_BITS,
                    "Cached RAM RegionEntry must clear tier bits [56:55]");

            assertEquals(1, cache.flushDueRegions(10_000_000_000L));
            VclodPyramidDiskStore store = cache.pyramidStore();
            assertNotNull(store);
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            assertTrue(
                    store.loadPageConcurrent(
                            1,
                            0,
                            0,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (_, _) -> false,
                            false,
                            scratch));
            int count = scratch.decoded().decodedEntryCount();
            assertTrue(count > 0);
            for (int i = 0; i < count; i++) {
                assertEquals(
                        0L,
                        scratch.decoded().entryNodeKey(i) & PackedNodeKey.TIER_BITS,
                        "Persisted .vclod5 nodeKey must always have [56:55] stripped");
            }
        }
    }

    @Test
    void static1mDiskLruEvictsOldestAccessedWithinCapAndPersistsAcrossReopen(@TempDir Path tempDir)
            throws Exception {
        assertEquals(256L * 1024L * 1024L, VclodStatic1mDiskLru.DEFAULT_MAX_BYTES);
        BlockCompressor compressor = TestBlockCompressors.identity();

        long capBytes;
        int rx0 = 0;
        int rx1 = 2;
        int rx2 = 4;
        int rx3 = 6;
        try (VclodPyramidDiskStore probe =
                new VclodPyramidDiskStore(
                        tempDir.resolve("probe"),
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1234L,
                        compressor,
                        64L * 1024L)) {
            int comp =
                    probe.writeLod1QuadrantUnbounded(
                            rx0, 0, fine1mQuadrantNodes(rx0, 0, 1), VclodCodec.IDENTITY_KEY_LOOKUP);
            long oneRecordBytes = VclodV5SegmentFormat.totalRecordBytes(comp);
            capBytes = oneRecordBytes * 2L + (oneRecordBytes / 2L);
        }

        Path storeDir = tempDir.resolve("lru");
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        storeDir,
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1234L,
                        compressor,
                        capBytes)) {
            store.writeLod1QuadrantUnbounded(
                    rx0, 0, fine1mQuadrantNodes(rx0, 0, 1), VclodCodec.IDENTITY_KEY_LOOKUP);
            store.writeLod1QuadrantUnbounded(
                    rx1, 0, fine1mQuadrantNodes(rx1, 0, 2), VclodCodec.IDENTITY_KEY_LOOKUP);

            // Touch rx0 via concurrent read so rx1 becomes the deterministic oldest-accessed
            // victim.
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            assertTrue(
                    store.loadPageConcurrent(
                            1,
                            rx0,
                            0,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (_, _) -> false,
                            false,
                            scratch));

            store.writeLod1QuadrantUnbounded(
                    rx2, 0, fine1mQuadrantNodes(rx2, 0, 3), VclodCodec.IDENTITY_KEY_LOOKUP);
            assertTrue(
                    store.fine1mDiskLruBytes() <= capBytes,
                    "1m disk LRU bytes must stay bounded <= configured cap");
            assertTrue(store.fine1mDiskLruEvictions() >= 1L);
            assertTrue(store.hasPage(1, rx0, 0), "Recently read rx0 must survive LRU eviction");
            assertTrue(
                    store.isFine1mLruTracked(rx0, 0),
                    "Recently read rx0 must stay tracked as fine1m");
            assertTrue(
                    store.hasPage(1, rx1, 0),
                    "Evicted rx1 must remain on disk downgraded in-place to 2m");
            assertFalse(
                    store.isFine1mLruTracked(rx1, 0),
                    "Oldest-accessed rx1 must leave 1m LRU after downgrade");
            assertTrue(
                    store.loadPageConcurrent(
                            1,
                            rx1,
                            0,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (_, _) -> false,
                            false,
                            scratch));
            assertFalse(
                    scratch.decoded().entryFine1m(0),
                    "Evicted rx1 must decode as pure 2m (fine1m == false)");
            assertTrue(store.hasPage(1, rx2, 0), "Newly written rx2 must be retained");
            assertTrue(
                    store.isFine1mLruTracked(rx2, 0),
                    "Newly written rx2 must remain tracked as fine1m");
        }

        // Reconnect / reopen must restore exact LRU order so touching rx2 and adding rx3 downgrades
        // rx0.
        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        storeDir,
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0x1234L,
                        compressor,
                        capBytes)) {
            assertTrue(reopened.hasPage(1, rx0, 0));
            assertTrue(reopened.isFine1mLruTracked(rx0, 0));
            assertTrue(reopened.hasPage(1, rx1, 0));
            assertFalse(reopened.isFine1mLruTracked(rx1, 0));
            assertTrue(reopened.hasPage(1, rx2, 0));
            assertTrue(reopened.isFine1mLruTracked(rx2, 0));

            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            assertTrue(
                    reopened.loadPageConcurrent(
                            1,
                            rx2,
                            0,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (_, _) -> false,
                            false,
                            scratch));
            reopened.writeLod1QuadrantUnbounded(
                    rx3, 0, fine1mQuadrantNodes(rx3, 0, 4), VclodCodec.IDENTITY_KEY_LOOKUP);

            assertTrue(reopened.fine1mDiskLruBytes() <= capBytes);
            assertTrue(reopened.hasPage(1, rx0, 0), "Downgraded rx0 must keep 2m terrain on disk");
            assertFalse(
                    reopened.isFine1mLruTracked(rx0, 0),
                    "After reopen, older untouched rx0 must downgrade before rx2");
            assertTrue(
                    reopened.loadPageConcurrent(
                            1,
                            rx0,
                            0,
                            VclodCodec.IDENTITY_ID_RESOLVER,
                            (_, _) -> false,
                            false,
                            scratch));
            assertFalse(
                    scratch.decoded().entryFine1m(0),
                    "Downgraded rx0 must decode as pure 2m (fine1m == false)");
            assertTrue(reopened.hasPage(1, rx2, 0));
            assertTrue(reopened.isFine1mLruTracked(rx2, 0));
            assertTrue(reopened.hasPage(1, rx3, 0));
            assertTrue(reopened.isFine1mLruTracked(rx3, 0));
        }
    }

    @Test
    void ramHotCacheEvictsOldestAccessedCleanQuadrantAndPreservesRecentlyRead(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        tempDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        VclodStatic1mDiskLru.DEFAULT_MAX_BYTES,
                        2,
                        TestBlockCompressors.identity())) {
            cache.updateCameraBounds(0, 0, 12);
            // Populate page (0,0) and page (2,0), flush both so they become clean RAM pages.
            cache.putEntry(ramEntryWithTier(0, 4, 0, 0), t0);
            cache.putEntry(ramEntryWithTier(32, 4, 0, 0), t0 + 1);
            cache.flushDueRegions(t0 + 10_000_000_000L);

            // Access page (0,0) so page (2,0) becomes oldest accessed in RAM.
            assertNotNull(cache.findSectionInRam(PackedNodeKey.packLod0(0, 4, 0), (byte) 1));

            // Populate and flush page (4,0) exceeding maxCleanRamRegions=2 -> evicts clean LRU page
            // (2,0).
            cache.putEntry(ramEntryWithTier(64, 4, 0, 0), t0 + 20_000_000_000L);
            cache.flushDueRegions(t0 + 30_000_000_000L);

            assertNotNull(
                    cache.findSectionInRam(PackedNodeKey.packLod0(0, 4, 0), (byte) 1),
                    "Recently touched clean page (0,0) must remain in RAM hot cache");
            assertNull(
                    cache.findSectionInRam(PackedNodeKey.packLod0(32, 4, 0), (byte) 1),
                    "Untouched clean LRU page (2,0) must be trimmed when clean RAM quadrants > cap");
        }
    }

    @Test
    void tornTailTruncationAndCorruptTrailerCrcRecoveryPreservesAllCommittedPages(
            @TempDir Path tempDir) throws Exception {
        BlockCompressor compressor = TestBlockCompressors.identity();
        int totalPages = 6;
        Random rng = new Random(42L);

        for (int trial = 0; trial < 8; trial++) {
            Path dir = tempDir.resolve("trial_" + trial);
            long[] offsets = new long[totalPages + 1];
            try (VclodPyramidDiskStore store =
                    new VclodPyramidDiskStore(
                            dir,
                            256 * 1024L,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            0xCAFEBABEL,
                            compressor)) {
                long cursor = 0L;
                for (int i = 0; i < totalPages; i++) {
                    offsets[i] = cursor;
                    int comp =
                            store.writeLod1QuadrantUnbounded(
                                    i,
                                    0,
                                    fine1mQuadrantNodes(i, 0, i + 10),
                                    VclodCodec.IDENTITY_KEY_LOOKUP);
                    assertTrue(comp > 0);
                    cursor += VclodV5SegmentFormat.totalRecordBytes(comp);
                }
                offsets[totalPages] = cursor;
            }

            Path segFile = dir.resolve(VclodV5SegmentFormat.packFileName(0));
            assertTrue(Files.isRegularFile(segFile));
            long lastStart = offsets[totalPages - 1];
            long lastEnd = offsets[totalPages];
            assertEquals(lastEnd, Files.size(segFile));

            if (trial == 0) {
                // Uncommitted record: zero out RECORD_MAGIC (simulates crash before final magic
                // commit store).
                try (FileChannel ch =
                        FileChannel.open(
                                segFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    ch.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN), lastStart);
                }
            } else if (trial == 1) {
                // Corrupt trailing CRC32 byte of last record.
                try (FileChannel ch =
                        FileChannel.open(
                                segFile, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                    ByteBuffer one = ByteBuffer.allocate(1);
                    ch.read(one, lastEnd - 1);
                    one.flip();
                    byte flipped = (byte) (one.get(0) ^ 0x55);
                    one.clear();
                    one.put(flipped).flip();
                    ch.write(one, lastEnd - 1);
                }
            } else {
                // Randomized mid-record truncation inside the final record.
                long cutPoint =
                        lastStart + 1L + rng.nextInt((int) Math.max(1L, lastEnd - lastStart - 1L));
                try (FileChannel ch = FileChannel.open(segFile, StandardOpenOption.WRITE)) {
                    ch.truncate(cutPoint);
                }
            }

            try (VclodPyramidDiskStore reopened =
                    new VclodPyramidDiskStore(
                            dir,
                            256 * 1024L,
                            VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                            0xCAFEBABEL,
                            compressor)) {
                assertEquals(
                        lastStart,
                        Files.size(segFile),
                        "Corrupt/torn tail must be truncated cleanly back to last committed boundary");
                for (int i = 0; i < totalPages - 1; i++) {
                    assertTrue(
                            reopened.hasPage(1, i, 0),
                            "Previously committed page "
                                    + i
                                    + " must never be lost on tail recovery");
                }
                assertFalse(
                        reopened.hasPage(1, totalPages - 1, 0),
                        "Damaged/uncommitted final record must be dropped cleanly");

                // Subsequent append after crash recovery must succeed cleanly.
                int appended =
                        reopened.writeLod1QuadrantUnbounded(
                                99,
                                0,
                                fine1mQuadrantNodes(99, 0, 99),
                                VclodCodec.IDENTITY_KEY_LOOKUP);
                assertTrue(appended > 0);
                assertTrue(reopened.hasPage(1, 99, 0));
            }
        }
    }

    @Test
    void cooperativeExitFlushCompletesWithin100MsWithZeroForceAndDefaultFlushAgeInRange(
            @TempDir Path tempDir) throws Exception {
        assertTrue(
                VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS >= 2_000_000_000L
                        && VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS <= 5_000_000_000L,
                "DEFAULT_FLUSH_AGE_NANOS must lie within 2..5 s");

        // Warmup instance so classloading/JIT does not skew <= 100 ms timing measurement.
        try (VclodRegionDiskCache warmup =
                new VclodRegionDiskCache(
                        tempDir.resolve("warm"), TestBlockCompressors.identity())) {
            warmup.putEntry(ramEntryWithTier(0, 4, 0, 0), 1_000L, true);
            warmup.flushDueRegions(10_000_000_000L);
        }

        Path liveDir = tempDir.resolve("live");
        VclodRegionDiskCache cache =
                new VclodRegionDiskCache(liveDir, TestBlockCompressors.identity());
        List<PyramidPageRecord> dirtyPages = new ArrayList<>();
        for (int p = 0; p < 8; p++) {
            cache.putEntry(ramEntryWithTier(p * 16, 4, 0, 0), 1_000L + p, p < 2);
        }
        cache.scheduleDueFlushesAsync(10_000_000_000L);
        long t0 = System.nanoTime();
        cache.close();
        long elapsedNs = System.nanoTime() - t0;

        VclodPyramidDiskStore store = cache.pyramidStore();
        assertTrue(
                store == null || store.totalCloseFlushes() == 0L,
                "closeSegmentResources() must do 0 FileChannel.force(false) calls");
        assertTrue(
                elapsedNs <= 100_000_000L,
                "Cooperative close() must finish within <= 100 ms, took "
                        + (elapsedNs / 1_000_000.0)
                        + " ms");
        assertTrue(dirtyPages.isEmpty());
    }
}
