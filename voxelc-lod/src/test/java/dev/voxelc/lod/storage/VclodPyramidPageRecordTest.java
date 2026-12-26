package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.CanonicalColumnSectionCarrier;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract tests for {@link PyramidPageRecord} single-token sequence-fenced flushing, 1-decode
 * page-granular sibling loading, and exact persisted {@code LOD 1} vs super-node masks.
 */
final class VclodPyramidPageRecordTest {

    private static VclodCodec.RegionEntry lod1EntryWithTag(int sx, int sy, int sz, int tagWord) {
        int[] quads = {tagWord, 1};
        int[] pal = {0xFFFFFFFF};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                (short) 0x7FFF,
                (byte) 0xF0,
                quads,
                pal);
    }

    @Test
    void
            concurrentMutationsDuringAsyncAndBackpressureFlushConvergeToLatestVersionWithoutStaleOverwrite(
                    @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir, 1_000L, 64, 0L)) {
            cache.updateCameraBounds(200, 200, 8);
            long key0 = PackedNodeKey.packLod0(2, 4, 2);

            // Stage V1 and immediately trigger parallel async flush, then overwrite V2..V16
            // concurrently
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
            assertFalse(
                    cache.isPageRollupPending(0, 0),
                    "Completed sequence-fenced flush must never leave pending rollup fence stuck");
        }

        // Reopen from disk: page (0,0) MUST hold final V16 (0x0020_0010), NEVER an overwritten V1!
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> diskEntries = reopened.loadRegion(0, 0);
            VclodCodec.RegionEntry lod1 =
                    diskEntries.stream()
                            .filter(e ->
                                    e.lodLevel() == 1
                                            && e.sectionKey() == PackedNodeKey.packLod0(2, 4, 2))
                            .findFirst()
                            .orElseThrow();
            assertEquals(
                    0x0020_0010,
                    lod1.packedVoxelQuads()[0],
                    "Latest sequence mutation V16 must survive async/backpressure flushes without stale V1 overwrite");
        }
    }

    @Test
    void simultaneousSiblingQuadrantRequestsDecodePageOnceAndClearPhantomEmptyQuadrants(
            @TempDir Path tempDir) throws Exception {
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
            assertEquals(
                    1L,
                    reopened.totalLod1PageDecodes(),
                    "Concurrent sibling quadrant loads of one 256m page must share 1 atomic disk decode");
            assertTrue(reopened.hasLod1RegionData(0, 0));
            assertTrue(reopened.hasPersistedRegion(0, 0));
            assertFalse(
                    reopened.hasLod1RegionData(1, 0),
                    "Empty quadrant (1,0) must clear after page decode");
            assertFalse(
                    reopened.hasPersistedRegion(1, 0),
                    "Empty quadrant (1,0) must clear persisted mask");
            assertFalse(reopened.hasLod1RegionData(0, 1));
            assertFalse(reopened.hasLod1RegionData(1, 1));
        }
    }

    @Test
    void superNodeOnlyPageDoesNotFalselyClaimPersistedLod1Data(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        tempDir.resolve("pyramid_v5"), VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            long nk4 = PackedNodeKey.fromSection(4, 0, 0, 0);
            store.writePage(
                    4,
                    0,
                    0,
                    0,
                    0,
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    nk4,
                                    (byte) 4,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 0,
                                    (short) 255,
                                    new int[] {0x0020_0001, 1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(reopened.hasPyramidPage(4, 0, 0));
            assertFalse(
                    reopened.hasLod1RegionData(0, 0),
                    "LOD 2..4-only page must NOT falsify LOD 1 presence for quadtree near-ring handover");
            assertFalse(reopened.hasLod1RegionData(1, 0));
        }
    }

    @Test
    void finishDiskLoadWithoutLod1PagePreservesLod24PersistedQuadrantMask() {
        PyramidPageRecord page =
                new PyramidPageRecord(0, 0, VclodRegionDiskCache.packRegionKey(0, 0));
        page.persistedLodMask = (1 << 2) | (1 << 4);
        page.persistedQuadrantMask = 0xF;
        assertTrue(page.hasRegionData(0));
        assertFalse(page.hasLod1RegionData(0));

        // Simulate LOD-1-only decode attempt where no LOD-1 page exists on disk
        // (canClearPhantomQuadrants = false).
        page.finishDiskLoad(false, 0, false);
        assertTrue(
                page.hasRegionData(0),
                "LOD-1-only load miss on a LOD 2..4-only page must not wipe persistedQuadrantMask");
    }

    @Test
    void flusherPropagatesRealOctantFullOpaque8AndDeletesTombstonesFromPersistedDisk(
            @TempDir Path tempDir) {
        long secKeep = PackedNodeKey.packLod0(2, 4, 2);
        long secDemolish = PackedNodeKey.packLod0(3, 4, 2);
        byte expectedOctantMask = (byte) 0xA5;
        int[] quads = {0x0020_0001, 1};
        int[] pal = {0xFFFFFFFF};

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            secKeep,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            quads,
                            pal,
                            new int[0],
                            expectedOctantMask),
                    10L);
            writer.putEntry(
                    new VclodCodec.RegionEntry(
                            secDemolish,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            quads,
                            pal,
                            new int[0],
                            (byte) 0x0F),
                    11L);
            writer.flushAllSync();
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> entries = reopened.loadRegion(0, 0);
            VclodCodec.RegionEntry kept =
                    entries.stream()
                            .filter(e -> e.lodLevel() == 1 && e.sectionKey() == secKeep)
                            .findFirst()
                            .orElseThrow();
            assertEquals(
                    expectedOctantMask,
                    kept.octantFullOpaque8(),
                    "VclodPyramidPageFlusher & VclodPyramidPageDecoder must round-trip real octantFullOpaque8");

            // Demolish secDemolish via canonical tombstone and flush.
            reopened.putEntry(CanonicalColumnSectionCarrier.tombstoneRegionEntry(secDemolish), 20L);
            reopened.flushAllSync();
        }

        try (VclodRegionDiskCache afterDemolish = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> remaining = afterDemolish.loadRegion(0, 0);
            assertTrue(
                    remaining.stream()
                            .noneMatch(e -> e.lodLevel() == 1 && e.sectionKey() == secDemolish),
                    "Tombstone flush must erase demolished section from persisted LOD 1 page");
            assertTrue(
                    remaining.stream()
                            .anyMatch(e -> e.lodLevel() == 1 && e.sectionKey() == secKeep));

            // Demolish final remaining section on page -> empty persisted page cleared cleanly.
            afterDemolish.putEntry(
                    CanonicalColumnSectionCarrier.tombstoneRegionEntry(secKeep), 30L);
            afterDemolish.flushAllSync();
        }

        try (VclodRegionDiskCache cleared = new VclodRegionDiskCache(tempDir)) {
            List<VclodCodec.RegionEntry> none = cleared.loadRegion(0, 0);
            assertTrue(
                    none.stream().noneMatch(e -> e.lodLevel() == 1),
                    "Demolishing final section on a persisted page must leave zero zombie LOD 1 nodes on disk");
        }
    }

    @Test
    void warmQuadrantRmwNeverTouchesUntouchedSiblingQuadrants(@TempDir Path tempDir) {
        // Seed both (0,0) [cx=2,cz=2] and sibling (1,0) [cx=10,cz=2] of page (0,0).
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0001), 1L);
            seeder.putEntry(lod1EntryWithTag(10, 4, 2, 0x0020_0002), 2L);
            seeder.flushAllSync();
            assertTrue(seeder.pyramidStore().hasPage(1, 0, 0));
            assertTrue(seeder.pyramidStore().hasPage(1, 1, 0));
        }

        // Reopen cold, put a partial delta ONLY in quadrant (0,0), and verify sibling (1,0)
        // experiences 0 decodes & 0 rewrites.
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            long pagesWrittenBefore = reopened.pyramidStore().totalPagesWritten();
            reopened.putEntry(lod1EntryWithTag(3, 4, 2, 0x0020_0009), 20L);
            reopened.flushAllSync();
            // Only quadrant (0,0) + changed LOD 2..4 parents rewrite (<= 4 records, never sibling
            // (1,0)); 0 full-page decodes!
            long writtenDelta = reopened.pyramidStore().totalPagesWritten() - pagesWrittenBefore;
            assertTrue(
                    writtenDelta >= 1L && writtenDelta <= 4L,
                    "Only modified quadrant (0,0) and parents may write, wrote " + writtenDelta);
            assertEquals(0L, reopened.totalLod1PageDecodes());
            assertTrue(reopened.pyramidStore().hasPage(1, 0, 0));
            assertTrue(reopened.pyramidStore().hasPage(1, 1, 0));
            List<VclodCodec.RegionEntry> q0 = reopened.loadRegion(0, 0);
            List<VclodCodec.RegionEntry> q1 = reopened.loadRegion(1, 0);
            assertEquals(2, q0.stream().filter(e -> e.lodLevel() == 1).count());
            assertEquals(1, q1.stream().filter(e -> e.lodLevel() == 1).count());
        }
    }

    @Test
    void fullLoadedQuadrantFlushesWithoutSelfDecompressionOnDisk(@TempDir Path tempDir) {
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            seeder.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0001), 1L);
            seeder.flushAllSync();
        }
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            reopened.requestAsyncLod1RegionLoad(0, 0);
            long dl = System.nanoTime() + 5_000_000_000L;
            while (!reopened.isRegionLoadedInRam(0, 0) && System.nanoTime() < dl) {
                Thread.onSpinWait();
            }
            long decodesAfterLoad = reopened.totalLod1PageDecodes();
            assertTrue(reopened.pyramidStore().hasPage(1, 0, 0));
            reopened.putEntry(lod1EntryWithTag(3, 4, 2, 0x0020_000A), 10L);
            reopened.flushAllSync();
            assertEquals(
                    decodesAfterLoad,
                    reopened.totalLod1PageDecodes(),
                    "Full loaded quadrant in RAM must write at 1.0x without re-decompressing LOD 1 from disk");
            assertEquals(
                    2, reopened.loadRegion(0, 0).stream().filter(e -> e.lodLevel() == 1).count());
        }
    }

    @Test
    void exitPriorityFlushesDirtySyncEditsAheadOfFlyByTailsAndF3PlusTReloadPreservesDirtyMpHorizons(
            @TempDir Path tempDir) {
        // 1) Test setMaterialPaletteAdapter F3+T pre-reload dirty MP flush using pre-reload
        // keyLookup.
        long packA = 0x1111L;
        long packB = 0x2222L;
        try (VclodRegionDiskCache mp = new VclodRegionDiskCache(tempDir)) {
            mp.setMaterialPaletteAdapter(
                    packA,
                    matId -> new VclodCodec.MaterialKey("test:block_a_" + matId, (byte) 0),
                    key -> Integer.parseInt(key.spriteKey().substring("test:block_a_".length())));
            mp.switchWorldScope("mp_server.example__minecraft:overworld");
            mp.putEntry(lod1EntryWithTag(2, 4, 2, 0x0020_0011), 5L, true);
            assertTrue(mp.pendingDirtyRegionCount() > 0);

            // Simulate F3+T resource pack reload: MUST flush dirty MP LOD 1 using pre-reload packA
            // lookup BEFORE clearing scope!
            mp.setMaterialPaletteAdapter(
                    packB,
                    matId -> new VclodCodec.MaterialKey("test:block_b_" + matId, (byte) 0),
                    key ->
                            key.spriteKey().startsWith("test:block_a_")
                                    ? Integer.parseInt(
                                            key.spriteKey().substring("test:block_a_".length()))
                                    : 1);
            assertEquals(
                    0,
                    mp.pendingDirtyRegionCount(),
                    "F3+T pre-reload flush must drain dirty MP LOD 1 quadrants before scope reset");
            mp.switchWorldScope("mp_server.example__minecraft:overworld");
            assertTrue(
                    mp.hasLod1RegionData(0, 0),
                    "Flushed dirty MP quadrant must remain persisted after F3+T pack reload");
            List<VclodCodec.RegionEntry> survived = mp.loadRegion(0, 0);
            assertTrue(
                    survived.stream()
                            .anyMatch(e ->
                                    e.lodLevel() == 1 && e.packedVoxelQuads()[0] == 0x0020_0011));
        }

        // 2) Test DIRTY_SYNC_EDIT-first exit ordering across many dirty pages.
        try (VclodRegionDiskCache exitCache =
                new VclodRegionDiskCache(tempDir.resolve("exit_prio"))) {
            for (int p = 0; p < 16; p++) {
                exitCache.putEntry(
                        lod1EntryWithTag(p * 16 + 2, 4, 2, 0x0020_0100 + p), 10L + p, false);
            }
            // Mark page (15, 0) as DIRTY_SYNC_EDIT even though staged last!
            exitCache.putEntry(lod1EntryWithTag(15 * 16 + 3, 4, 2, 0x0020_0999), 100L, true);
            assertTrue(exitCache.isSyncEditPendingInPageForTest(15, 0));
            assertFalse(exitCache.isSyncEditPendingInPageForTest(0, 0));
        }
        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(tempDir.resolve("exit_prio"))) {
            assertTrue(
                    reopened.pyramidStore().hasPage(1, 30, 0),
                    "DIRTY_SYNC_EDIT quadrant (30, 0) must flush to disk cleanly on close()");
        }
    }

    @Test
    void lod2RollupBeforeSingleQuadrantLod1DoesNotFalsifyOtherQuadrants(@TempDir Path tempDir)
            throws Exception {
        try (VclodPyramidDiskStore store =
                new VclodPyramidDiskStore(
                        tempDir.resolve("pyramid_v5"), VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            // Write LOD 2 parent BEFORE writing only quadrant (0,0) of LOD 1.
            store.writePage(
                    2,
                    0,
                    0,
                    0,
                    0,
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(2, 0, 4, 0),
                                    (byte) 2,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 64,
                                    (short) 127,
                                    new int[] {0x0020_0001, 1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
            store.writeLod1QuadrantUnbounded(
                    0,
                    0,
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(0, 1, 4, 1),
                                    (byte) 1,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 64,
                                    (short) 79,
                                    new int[] {0x0020_0001, 1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertTrue(
                    reopened.hasLod1RegionData(0, 0),
                    "Persisted quadrant (0,0) must report LOD 1 data");
            assertFalse(
                    reopened.hasLod1RegionData(1, 0),
                    "Missing quadrant (1,0) must NOT falsify LOD 1 data");
            assertFalse(
                    reopened.hasLod1RegionData(0, 1),
                    "Missing quadrant (0,1) must NOT falsify LOD 1 data");
            assertFalse(
                    reopened.hasLod1RegionData(1, 1),
                    "Missing quadrant (1,1) must NOT falsify LOD 1 data");
            assertTrue(
                    reopened.hasPersistedRegion(1, 0),
                    "LOD 2 super-node coverage still applies to (1,0)");
            assertFalse(
                    reopened.isLod1RegionLoadedInRam(0, 0),
                    "Persisted LOD 1 quadrant (0,0) must await async load");
            assertTrue(
                    reopened.isLod1RegionLoadedInRam(1, 0),
                    "Virgin sibling quadrant (1,0) must not deadlock LOD 1 archival/lookups");
            assertTrue(
                    reopened.isLod1RegionLoadedInRam(0, 1),
                    "Virgin sibling quadrant (0,1) must not deadlock LOD 1 archival/lookups");
            assertTrue(
                    reopened.isLod1RegionLoadedInRam(1, 1),
                    "Virgin sibling quadrant (1,1) must not deadlock LOD 1 archival/lookups");
        }
    }

    @Test
    void staleEpochStoreDoesNotRegisterPhantomPagesOrPolluteKnownHorizonCoords(
            @TempDir Path tempDir) throws Exception {
        try (VclodPyramidDiskStore legacyStore =
                new VclodPyramidDiskStore(
                        tempDir.resolve("pyramid_v5"),
                        256 * 1024L,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH - 1,
                        0L)) {
            legacyStore.writeLod1QuadrantUnbounded(
                    0,
                    0,
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(0, 1, 4, 1),
                                    (byte) 1,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 64,
                                    (short) 79,
                                    new int[] {0x0020_0001, 1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
            legacyStore.writePage(
                    4,
                    0,
                    0,
                    0,
                    0,
                    List.of(
                            new VclodV5Codec.PageNodeEntry(
                                    PackedNodeKey.fromSection(4, 0, 0, 0),
                                    (byte) 4,
                                    (byte) 0,
                                    (byte) 0xF0,
                                    (short) 0x7FFF,
                                    (short) 0,
                                    (short) 255,
                                    new int[] {0x0020_0001, 1},
                                    new int[0],
                                    new int[] {0xFFFFFFFF})),
                    VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            assertEquals(
                    0,
                    reopened.knownHorizonPageCoordsSnapshot().length,
                    "Legacy geometryEpoch store must not leak stale page keys into quadtree horizon scanning");
            assertFalse(reopened.hasPyramidPage(4, 0, 0));
            assertFalse(reopened.hasLod1RegionData(0, 0));
            assertEquals(
                    VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH,
                    reopened.pyramidStore()
                            .loadPageIntoOffHeapScratch(
                                    4, 0, 0, VclodCodec.IDENTITY_ID_RESOLVER, null)
                            .status());
        }
    }

    @Test
    void closeSkipsNonSyncEditSmallWarmRewriteWhileFlushingSyncEditPages(@TempDir Path tempDir) {
        long t0 = 1_000_000L;
        int[] pal = {0xFFFFFFFF};
        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            int[] heavyQuads = new int[2048];
            for (int e = 0; e < 48; e++) {
                int seed = e * 0x45D9F3B + 1;
                for (int i = 0; i < heavyQuads.length; i++) {
                    seed ^= seed << 13;
                    seed ^= seed >>> 17;
                    seed ^= seed << 5;
                    heavyQuads[i] = seed;
                }
                writer.putEntry(
                        new VclodCodec.RegionEntry(
                                PackedNodeKey.packLod0(e & 7, (e >>> 3) - 2, (e >>> 3) & 7),
                                (byte) 1,
                                (short) 0x7FFF,
                                (byte) 0xF0,
                                heavyQuads.clone(),
                                pal),
                        t0);
            }
            assertEquals(1, writer.flushAllSync());
            assertTrue(writer.pyramidStore().sumLod1CompressedBytesForPage(0, 0) > 128 * 1024L);
        }

        long bytesWrittenInWarmClose;
        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            // Passive non-syncEdit small delta into warm >=128 KiB page (0,0) -> must defer & skip
            // on close().
            reopened.putEntry(lod1EntryWithTag(1, 4, 1, 0x0020_0444), t0 + 50L, false);
            // Real DIRTY_SYNC_EDIT in page (1,0) -> must still flush on close().
            reopened.putEntry(lod1EntryWithTag(17, 4, 1, 0x0020_0777), t0 + 60L, true);
            reopened.close();
            bytesWrittenInWarmClose = reopened.totalBytesWritten();
            assertEquals(
                    1L,
                    reopened.totalDiskWrites(),
                    "Only the DIRTY_SYNC_EDIT page should write on close(); small passive warm delta must skip");
            assertTrue(bytesWrittenInWarmClose < 10_000L);
        }

        try (VclodRegionDiskCache verify = new VclodRegionDiskCache(tempDir)) {
            assertTrue(
                    verify.hasLod1RegionData(2, 0),
                    "DIRTY_SYNC_EDIT page (1,0) quadrant (2,0) must be persisted");
        }
    }

    @Test
    void fine1mRegionEntryPreservesFlagThroughFlushReopenAndLod2Rollup(@TempDir Path tempDir) {
        long secKey = PackedNodeKey.packLod0(1, 4, 1);
        int w0 = QuadData.packWord0Raw(10, 11, 12, 2, 2, 2, 0xF0, false);
        int w1 = QuadData.packWord1Raw(5, false, false, 0, 0, 0);
        VclodCodec.RegionEntry fineEntry =
                new VclodCodec.RegionEntry(
                        secKey,
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        new int[] {w0, w1},
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0,
                        new byte[0],
                        true);
        VclodCodec.RegionEntry nonFine =
                new VclodCodec.RegionEntry(
                        secKey,
                        (byte) 1,
                        (short) 0x7FFF,
                        (byte) 0xF0,
                        new int[] {w0, w1},
                        new int[] {0xFFFFFFFF},
                        new int[0],
                        (byte) 0,
                        new byte[0],
                        false);
        assertFalse(
                fineEntry.contentEquals(nonFine),
                "RegionEntry.contentEquals must distinguish fine1m flag");

        try (VclodRegionDiskCache writer = new VclodRegionDiskCache(tempDir)) {
            writer.putEntry(fineEntry, 10_000L, true);
            assertEquals(1, writer.flushAllSync());
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(tempDir)) {
            VclodCodec.RegionEntry loaded =
                    reopened.loadRegion(0, 0).stream()
                            .filter(e -> e.lodLevel() == 1 && e.sectionKey() == secKey)
                            .findFirst()
                            .orElseThrow();
            assertTrue(
                    loaded.fine1m(),
                    "VclodPyramidPageFlusher must preserve RegionEntry.fine1m() across flush and reload");
            assertTrue(
                    reopened.hasPyramidPage(2, 0, 0),
                    "Flushed page must generate valid LOD 2 rollup");
        }
    }
}
