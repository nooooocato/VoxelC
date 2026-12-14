package dev.voxelc.adapter.storage;

import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.lod.PyramidPageRecord;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for {@link PyramidPageRecord} single-token sequence-fenced flushing,
 * 1-decode page-granular sibling loading, and exact persisted {@code LOD 1} vs super-node masks.
 */
final class VclodPyramidPageRecordTest {

    private static VclodCodec.RegionEntry lod1EntryWithTag(int sx, int sy, int sz, int tagWord) {
        int[] quads = {tagWord, 1};
        int[] pal = {0xFFFFFFFF};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal);
    }

    @Test
    void concurrentMutationsDuringAsyncAndBackpressureFlushConvergeToLatestVersionWithoutStaleOverwrite(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 1_000L, 64, 0L)) {
            cache.updateCameraBounds(200, 200, 8);
            long key0 = PackedNodeKey.packLod0(2, 4, 2);

            // Stage V1 and immediately trigger parallel async flush, then overwrite V2..V16 concurrently
            // AND trigger MAX_DIRTY_RAM_REGIONS backpressure.
            cache.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0001), t0);
            cache.scheduleDueFlushesAsync(t0 + 10_000_000L);
            for (int v = 2; v <= 16; v++) {
                cache.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0000 | v), t0 + v);
            }
            for (int r = 2; r < 142; r++) {
                cache.putEntry(lod1EntryWithTag(r * 8 + 1, 4, 1, 0x0020_0000 | r), t0 + 1000L + r);
            }
            cache.flushAllSync();
            assertEquals(0, cache.pendingDirtyRegionCount());
            assertFalse(cache.isPageRollupPending(0, 0),
                    "Completed sequence-fenced flush must never leave pending rollup fence stuck");
        }

        // Reopen from disk: page (0,0) MUST hold final V16 (0x0020_0010), NEVER an overwritten V1!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> diskEntries = reopened.loadRegion(0, 0);
            VclodCodec.RegionEntry lod1 = diskEntries.stream()
                    .filter(e -> e.lodLevel() == 1 && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2))
                    .findFirst()
                    .orElseThrow();
            assertEquals(0x0020_0010, lod1.packedVoxelQuads()[0],
                    "Latest sequence mutation V16 must survive async/backpressure flushes without stale V1 overwrite");
        }
    }

    @Test
    void simultaneousSiblingQuadrantRequestsDecodePageOnceAndClearPhantomEmptyQuadrants(@TempDir Path tempDir)
            throws Exception {
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0007), 1L); // quadrant (0, 0) ONLY
            seeder.flushAllSync();
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertEquals(0L, reopened.totalLod1PageDecodes());
            reopened.requestAsyncLod1RegionLoad(0, 0);
            reopened.requestAsyncLod1RegionLoad(1, 0);
            reopened.requestAsyncLod1RegionLoad(0, 1);
            reopened.requestAsyncLod1RegionLoad(1, 1);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (reopened.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
                Thread.sleep(2L);
            }
            assertEquals(1L, reopened.totalLod1PageDecodes(),
                    "Concurrent sibling quadrant loads of one 256m page must share 1 atomic disk decode");
            assertTrue(reopened.hasLod1RegionData(0, 0));
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(reopened.hasLod1RegionData(1, 0), "Empty quadrant (1,0) must clear after page decode");
            assertFalse(reopened.hasPersistedRegion(1, 0), "Empty quadrant (1,0) must clear persisted mask");
            assertFalse(reopened.hasLod1RegionData(0, 1));
            assertFalse(reopened.hasLod1RegionData(1, 1));
        }
    }

    @Test
    void superNodeOnlyPageDoesNotFalselyClaimPersistedLod1Data(@TempDir Path tempDir) throws Exception {
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                tempDir.resolve("pyramid_v5"), VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            long nk4 = PackedNodeKey.fromSection(4, 0, 0, 0);
            store.writePage(4, 0, 0, 0, 0, List.of(new VclodV5Codec.PageNodeEntry(
                    nk4, (byte) 4, (byte) 0, (byte) 0xF0, (short) 0x7FFF,
                    (short) 0, (short) 255, new int[]{0x0020_0001, 1}, new int[0], new int[]{0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPyramidPage(4, 0, 0));
            assertFalse(reopened.hasLod1RegionData(0, 0),
                    "LOD 2..4-only page must NOT falsify LOD 1 presence for quadtree near-ring handover");
            assertFalse(reopened.hasLod1RegionData(1, 0));
        }
    }

    @Test
    void finishDiskLoadWithoutLod1PagePreservesLod24PersistedQuadrantMask() {
        PyramidPageRecord page = new PyramidPageRecord(0, 0, VclodRegionDiskCache.packRegionKey(0, 0));
        page.persistedLodMask = (1 << 2) | (1 << 4);
        page.persistedQuadrantMask = 0xF;
        assertTrue(page.hasRegionData(0));
        assertFalse(page.hasLod1RegionData(0));

        // Simulate LOD-1-only decode attempt where no LOD-1 page exists on disk (canClearPhantomQuadrants = false).
        page.finishDiskLoad(false, 0, false);
        assertTrue(page.hasRegionData(0),
                "LOD-1-only load miss on a LOD 2..4-only page must not wipe persistedQuadrantMask");
    }

    @Test
    void flusherPropagatesRealOctantFullOpaque8AndDeletesTombstonesFromPersistedDisk(@TempDir Path tempDir) {
        long secKeep = PackedNodeKey.packLod0(2, 4, 2);
        long secDemolish = PackedNodeKey.packLod0(3, 4, 2);
        byte expectedOctantMask = (byte) 0xA5;
        int[] quads = {0x0020_0001, 1};
        int[] pal = {0xFFFFFFFF};

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(new VclodCodec.RegionEntry(
                    secKeep, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal, new int[0], expectedOctantMask), 10L);
            writer.putEntry(new VclodCodec.RegionEntry(
                    secDemolish, (byte) 1, (short) 0x7FFF, (byte) 0xF0, quads, pal, new int[0], (byte) 0x0F), 11L);
            writer.flushAllSync();
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> entries = reopened.loadRegion(0, 0);
            VclodCodec.RegionEntry kept = entries.stream()
                    .filter(e -> e.lodLevel() == 1 && e.sectionKey() == secKeep)
                    .findFirst().orElseThrow();
            assertEquals(expectedOctantMask, kept.octantFullOpaque8(),
                    "VclodPyramidPageFlusher & VclodPyramidPageDecoder must round-trip real octantFullOpaque8");

            // Demolish secDemolish via canonical tombstone and flush.
            reopened.putEntry(dev.voxelc.core.lod.CanonicalColumnSectionCarrier.tombstoneRegionEntry(secDemolish), 20L);
            reopened.flushAllSync();
        }

        try (VclodRegionDiskCache afterDemolish = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> remaining = afterDemolish.loadRegion(0, 0);
            assertTrue(remaining.stream().noneMatch(e -> e.lodLevel() == 1 && e.sectionKey() == secDemolish),
                    "Tombstone flush must erase demolished section from persisted LOD 1 page");
            assertTrue(remaining.stream().anyMatch(e -> e.lodLevel() == 1 && e.sectionKey() == secKeep));

            // Demolish final remaining section on page -> empty persisted page cleared cleanly.
            afterDemolish.putEntry(
                    dev.voxelc.core.lod.CanonicalColumnSectionCarrier.tombstoneRegionEntry(secKeep), 30L);
            afterDemolish.flushAllSync();
        }

        try (VclodRegionDiskCache cleared = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> none = cleared.loadRegion(0, 0);
            assertTrue(none.stream().noneMatch(e -> e.lodLevel() == 1),
                    "Demolishing final section on a persisted page must leave zero zombie LOD 1 nodes on disk");
        }
    }
}
