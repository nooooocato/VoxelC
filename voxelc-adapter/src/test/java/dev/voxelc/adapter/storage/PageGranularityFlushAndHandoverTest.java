package dev.voxelc.adapter.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TDD tests for Task 3:
 *
 * <ul>
 *   <li>Native {@code 16×16} ({@code 256 m}) page coalescing in {@link VclodRegionDiskCache}
 *       eliminating 4× quadrant RMW/Rollup/write amplification and dead bytes;
 *   <li>Page-level {@code RD + 2} quiescence deferring partial-page flushes until the whole page
 *       clears;
 *   <li>Strict separation of {@link VclodRegionDiskCache#hasPersistedPyramidPage} from RAM-only
 *       staging;
 *   <li>Interoperability of live {@code LZ4-fast} and offline {@code LZ4-HC(6)} pages in {@link
 *       VclodPyramidDiskStore}.
 * </ul>
 */
final class PageGranularityFlushAndHandoverTest {

    private static VclodCodec.RegionEntry sampleLod1Entry(int sx, int sy, int sz) {
        int[] quads = {0x0020_0000 | (sx & 7), 0x0100_0005, 0x0020_0010 | (sz & 7), 0x0100_0005};
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                (short) 0x7FFF,
                (byte) 0xF0,
                quads,
                pal);
    }

    @Test
    void fourSiblingQuadrantsCoalesceIntoSinglePageFlushWithZeroDeadBytes(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(0, 0, 12);
            // Stage all 4 sibling 8x8 quadrants of 16x16 page (2, 2): chunks [32..47, 32..47]
            cache.putEntry(sampleLod1Entry(33, 4, 33), t0); // rx=4, rz=4
            cache.putEntry(sampleLod1Entry(41, 4, 33), t0); // rx=5, rz=4
            cache.putEntry(sampleLod1Entry(33, 4, 41), t0); // rx=4, rz=5
            cache.putEntry(sampleLod1Entry(41, 4, 41), t0); // rx=5, rz=5
            assertEquals(4, cache.pendingDirtyRegionCount());

            int flushedRegions = cache.flushDueRegions(t0 + 1_000_000L);
            assertEquals(
                    4, flushedRegions, "All 4 sibling quadrants of page (2,2) must flush together");
            assertEquals(0, cache.pendingDirtyRegionCount());
            assertEquals(
                    1L,
                    cache.totalDiskWrites(),
                    "4 sibling quadrants of the same 256m page must coalesce into 1 physical page flush, not 4");
            VclodPyramidDiskStore store = cache.pyramidStore();
            assertEquals(
                    7L,
                    store.totalPagesWritten(),
                    "Single coalesced page flush must write 4 (1,rx,rz) LOD 1 quadrants + 3 LOD 2..4 super-node pages");
            assertEquals(
                    store.totalBytesWritten(),
                    store.liveIndexedRecordBytes(),
                    "Fresh coalesced 256m page flush must produce 0 dead bytes (1.0x write amplification)");
        }

        // Reopen and verify all 4 quadrants survived intact on disk.
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPersistedPyramidPage(2, 2));
            assertEquals(
                    1, reopened.loadRegion(4, 4).stream().filter(e -> e.lodLevel() == 1).count());
            assertEquals(
                    1, reopened.loadRegion(5, 4).stream().filter(e -> e.lodLevel() == 1).count());
            assertEquals(
                    1, reopened.loadRegion(4, 5).stream().filter(e -> e.lodLevel() == 1).count());
            assertEquals(
                    1, reopened.loadRegion(5, 5).stream().filter(e -> e.lodLevel() == 1).count());
        }
    }

    @Test
    void partialPageStraddlingRdPlus2DefersFlushUntilEntire256mPageLeavesRdPlus2(
            @TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Page (1, 0) spans chunks X=[16..31], Z=[0..15]: quadrants rx=2 (16..23) and rx=3
            // (24..31).
            cache.putEntry(sampleLod1Entry(18, 4, 2), t0); // rx=2, rz=0
            cache.putEntry(sampleLod1Entry(26, 4, 2), t0); // rx=3, rz=0

            // Camera at (6, 2), RD=12 -> RD+2=14. Chunk 18 is dist 12 (INSIDE), chunk 26 is dist 20
            // (OUTSIDE).
            // Page (1,0) straddles RD+2, so NEITHER quadrant should trigger a premature partial
            // page flush!
            cache.updateCameraBounds(6, 2, 12);
            assertEquals(
                    0,
                    cache.flushDueRegions(t0 + 1_000_000L),
                    "Straddling 256m page must stay coalesced in RAM until all 16x16 chunks clear RD+2");
            assertEquals(0L, cache.totalDiskWrites());

            // Move camera to (-10, 2), RD=12 -> closest chunk of page (1,0) is X=16 (dist 26 > 14):
            // whole page clears!
            cache.updateCameraBounds(-10, 2, 12);
            assertEquals(2, cache.flushDueRegions(t0 + 2_000_000L));
            assertEquals(
                    1L,
                    cache.totalDiskWrites(),
                    "Both quadrants must flush together in 1 page write once whole page leaves RD+2");
            assertEquals(
                    cache.pyramidStore().totalBytesWritten(),
                    cache.pyramidStore().liveIndexedRecordBytes());
        }
    }

    @Test
    void persistedPyramidPageCheckIsDistinctFromRamOnlyLiveStaging(@TempDir Path tempDir) {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            // Pre-bake & persist page (0, 0)
            cache.putEntry(sampleLod1Entry(2, 4, 2), t0);
            cache.flushAllSync();
            assertTrue(cache.hasAnyKnownPyramidPages());
            assertTrue(cache.hasPersistedPyramidPage(0, 0));

            // Fly into unbaked page (2, 0) -> live-staged in RAM only, NOT yet persisted on disk!
            cache.putEntry(sampleLod1Entry(34, 4, 2), t0 + 100L);
            assertTrue(cache.hasRegionData(4, 0), "Live-staged region must be visible in RAM");
            assertFalse(
                    cache.hasPersistedPyramidPage(2, 0),
                    "RAM-only live-staged page must NOT report persisted until flushed to pyramid_v5");

            cache.flushAllSync();
            assertTrue(
                    cache.hasPersistedPyramidPage(2, 0),
                    "Once flushed, page (2, 0) must report persisted in knownPyramidPageCoords");
        }
    }

    @Test
    void liveFastLz4AndOfflineHc6PagesCoexistInSamePyramidStore(@TempDir Path tempDir)
            throws Exception {
        int epoch = VclodV5Codec.CURRENT_GEOMETRY_EPOCH;
        long policyHash = 0x55AA_1234_9988_7766L;
        int[] vq = {0x0020_0000, 0x0100_0005, 0x0020_0010, 0x0100_0005};
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        VclodV5Codec.PageNodeEntry nodeA =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 2, 4, 2),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        pal);
        VclodV5Codec.PageNodeEntry nodeB =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 18, 4, 2),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x7FFF,
                        (short) 64,
                        (short) 79,
                        vq,
                        new int[0],
                        pal);

        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(tempDir, epoch, policyHash)) {
            // 1. Live write via writePage (LZ4-fast)
            int liveComp =
                    store.writePage(1, 0, 0, 8, 8, List.of(nodeA), VclodCodec.IDENTITY_KEY_LOOKUP);
            assertTrue(liveComp > 0);

            // 2. Offline pre-encoded write via appendPreEncodedPage (LZ4-HC level 6)
            VclodCodec.ReusableByteBuffer rawBuf = new VclodCodec.ReusableByteBuffer(4096);
            int rawLen =
                    VclodV5Codec.encodeRawPage(
                            List.of(nodeB), VclodCodec.IDENTITY_KEY_LOOKUP, rawBuf);
            int crc =
                    VclodV5Codec.computeCrc32(
                            ByteBuffer.wrap(rawBuf.array(), 0, rawLen)
                                    .order(ByteOrder.LITTLE_ENDIAN),
                            0,
                            rawLen);
            LZ4Compressor hc6 = LZ4Factory.fastestInstance().highCompressor(6);
            byte[] comp = new byte[VclodV5Codec.HEADER_BYTES + hc6.maxCompressedLength(rawLen)];
            int hcLen =
                    hc6.compress(
                            rawBuf.array(),
                            0,
                            rawLen,
                            comp,
                            VclodV5Codec.HEADER_BYTES,
                            comp.length - VclodV5Codec.HEADER_BYTES);
            byte[] framed = new byte[VclodV5Codec.HEADER_BYTES + hcLen];
            VclodV5Codec.writeHeader(
                    ByteBuffer.wrap(framed, 0, VclodV5Codec.HEADER_BYTES)
                            .order(ByteOrder.LITTLE_ENDIAN),
                    0,
                    epoch,
                    policyHash,
                    1,
                    rawLen,
                    crc);
            System.arraycopy(
                    comp, VclodV5Codec.HEADER_BYTES, framed, VclodV5Codec.HEADER_BYTES, hcLen);
            assertTrue(store.appendPreEncodedPage(1, 1, 0, framed) > 0);

            // 3. Both LZ4-fast and LZ4-HC(6) pages decode cleanly in the same store!
            VclodPyramidDiskStore.PageLoadOutcome outLive =
                    store.loadPageIntoOffHeapScratch(
                            1, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            VclodPyramidDiskStore.PageLoadOutcome outHc =
                    store.loadPageIntoOffHeapScratch(
                            1, 1, 0, VclodCodec.IDENTITY_ID_RESOLVER, null);
            assertTrue(outLive.hit());
            assertEquals(1, outLive.entryCount());
            assertTrue(outHc.hit());
            assertEquals(1, outHc.entryCount());
        }
    }
}
