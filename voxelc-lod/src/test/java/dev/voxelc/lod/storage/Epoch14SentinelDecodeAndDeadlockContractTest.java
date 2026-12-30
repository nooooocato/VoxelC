package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-lock contract tests for {@code voxelc-lod} storage invariants:
 *
 * <ul>
 *   <li>Geometry epoch bump to {@code 14} and hard-drop eviction of legacy Epoch-13 pages;
 *   <li>Decode-time hard-drop of multi-entry pages when any voxel quad resolves to sentinel {@code
 *       liveMat == 0} across resource-pack switches;
 *   <li>Warm unproven dirty quadrants ({@code !persistedLod1ColMaskKnown}) resolving
 *       already-persisted columns via read-only probe with zero warm write amplification while
 *       flushing genuinely unpersisted columns promptly without deadlocking {@code LOD 2..4}
 *       coarsening for {@code 180 s}.
 * </ul>
 */
final class Epoch14SentinelDecodeAndDeadlockContractTest {

    private static final String WORLD_SCOPE = "epoch14_test__minecraft_overworld";
    private static final long OPTICAL_HASH_A = 0x1111L;
    private static final long OPTICAL_HASH_B = 0x2222L;
    private static final int MAT_STONE = 15;
    private static final int MAT_GRASS = 22;
    private static final String KEY_STONE = "pack:stone_05_random_04";
    private static final String KEY_GRASS = "pack:grass_05_random_04";

    private static final VclodCodec.MaterialKeyLookup PACK_A_LOOKUP =
            matId ->
                    switch (matId) {
                        case MAT_STONE ->
                                new VclodCodec.MaterialKey(
                                        KEY_STONE, VclodCodec.MaterialKey.ROLE_TOP);
                        case MAT_GRASS ->
                                new VclodCodec.MaterialKey(
                                        KEY_GRASS, VclodCodec.MaterialKey.ROLE_TOP);
                        default -> null;
                    };

    private static final VclodCodec.MaterialIdResolver PACK_A_RESOLVER =
            key -> {
                if (key == null) {
                    return -1;
                }
                return switch (key.spriteKey()) {
                    case KEY_STONE -> MAT_STONE;
                    case KEY_GRASS -> MAT_GRASS;
                    default -> -1;
                };
            };

    private static final VclodCodec.MaterialIdResolver PACK_B_PARTIAL_RESOLVER =
            key -> {
                if (key == null) {
                    return -1;
                }
                return switch (key.spriteKey()) {
                    case KEY_STONE -> MAT_STONE;
                    case KEY_GRASS -> -1;
                    default -> -1;
                };
            };

    private static final VclodCodec.MaterialIdResolver PACK_B_FULL_RESOLVER =
            key -> {
                if (key == null) {
                    return -1;
                }
                return switch (key.spriteKey()) {
                    case KEY_STONE -> 31;
                    case KEY_GRASS -> 42;
                    default -> -1;
                };
            };

    private static int[] twoMaterialVoxelQuads(int firstMatId, int secondMatId) {
        int w0a = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1a = QuadData.packWord1Raw(firstMatId, false, false, 0, 3, 0);
        int w0b = QuadData.packWord0Raw(4, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1b = QuadData.packWord1Raw(secondMatId, false, false, 0, 3, 0);
        return new int[] {w0a, w1a, w0b, w1b};
    }

    private static VclodV5Codec.PageNodeEntry twoMaterialPageNode(int sx, int sy, int sz) {
        return new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                (byte) 0,
                (byte) 0xF0,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (short) (sy << 4),
                (short) ((sy << 4) + 15),
                twoMaterialVoxelQuads(MAT_STONE, MAT_GRASS),
                new int[0],
                new int[] {0xFFFFFFFF});
    }

    private static VclodCodec.RegionEntry twoMaterialRegionEntry(int sx, int sy, int sz) {
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                twoMaterialVoxelQuads(MAT_STONE, MAT_GRASS),
                new int[] {0xFFFFFFFF});
    }

    private static VclodCodec.RegionEntry singleMaterialRegionEntry(
            int sx, int sy, int sz, int matId) {
        int w0 = QuadData.packWord0Raw(0, 0, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(matId, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF});
    }

    private static VclodCodec.RegionEntry variedLod1Entry(
            int sx, int sy, int sz, int salt, int quadCount) {
        int[] quads = new int[quadCount * 2];
        int rng = salt * 0x9E3779B9 + sx * 31 + sy * 17 + sz * 13;
        for (int i = 0; i < quadCount; i++) {
            rng = rng * 1664525 + 1013904223;
            int x = (i + salt) & 7;
            int y = ((i >>> 3) + salt) & 7;
            int z = ((i >>> 6) + salt) & 7;
            int dir = (rng >>> 24) % 6;
            int w0 =
                    QuadData.packWord0Raw(
                            x,
                            y,
                            z,
                            1 + ((rng >>> 16) & 3),
                            1 + ((rng >>> 18) & 3),
                            dir,
                            (rng >>> 20) & 0xFF,
                            false);
            int matId = 1 + ((rng >>> 8) & 0xFF);
            int w1 = QuadData.packWord1Raw(matId, false, false, (rng >>> 4) & 7, 3, 0);
            quads[i * 2] = w0;
            quads[i * 2 + 1] = w1;
        }
        int[] pal = {0xFFFFFFFF, 0xFF79C05A};
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                pal);
    }

    private static boolean containsPageKey(long[] keys, long targetKey) {
        for (long key : keys) {
            if (key == targetKey) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasZeroMaterialQuad(int[] packedVoxelQuads) {
        for (int i = 0; i + 1 < packedVoxelQuads.length; i += 2) {
            if ((packedVoxelQuads[i + 1] & 0xFFFF) == 0) {
                return true;
            }
        }
        return false;
    }

    @Test
    void geometryEpochIsFourteenAndHardDropsEpochThirteenPages(@TempDir Path tempDir)
            throws Exception {
        assertEquals(
                14,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                "CURRENT_GEOMETRY_EPOCH must be bumped to 14 to hard-drop pre-fix Epoch-13 pages");

        ByteBuffer hdrBuf =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdrBuf, 0, 13, OPTICAL_HASH_A, 1, 64, 0x12345678);
        VclodV5Codec.PageHeader parsed =
                VclodV5Codec.parseAndValidateHeader(hdrBuf, 0, 14, OPTICAL_HASH_A);
        assertEquals(
                VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH,
                parsed.status(),
                "Epoch-13 header validated against expectedGeometryEpoch=14 must hard-drop");
        assertFalse(parsed.isUsable());

        Path epoch13Dir = tempDir.resolve("epoch13_store");
        long pageKey = VclodV5Codec.packPageKey(1, 0, 0);
        try (VclodPyramidDiskStore writer13 =
                new VclodPyramidDiskStore(epoch13Dir, 13, OPTICAL_HASH_A)) {
            int compLen =
                    writer13.writePageUnbounded(
                            1, 0, 0, List.of(twoMaterialPageNode(2, 4, 2)), PACK_A_LOOKUP);
            assertTrue(compLen > 0, "Epoch-13 seed page must write cleanly");
            assertTrue(containsPageKey(writer13.knownPageKeysSnapshot(), pageKey));
        }

        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        epoch13Dir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            boolean loaded =
                    reopened.loadPageConcurrent(1, 0, 0, PACK_A_RESOLVER, null, false, scratch);
            assertFalse(loaded, "Reopened Epoch-14 store must refuse to load legacy Epoch-13 page");
            assertFalse(scratch.outcome().hit());
            assertFalse(
                    containsPageKey(reopened.knownPageKeysSnapshot(), pageKey),
                    "Epoch-13 page must be absent/evicted from knownPageKeysSnapshot()");
            assertFalse(reopened.hasPage(1, 0, 0));
        }

        Path currentDir = tempDir.resolve("epoch_current_store");
        try (VclodPyramidDiskStore writerCurrent =
                new VclodPyramidDiskStore(
                        currentDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            int compLen =
                    writerCurrent.writePageUnbounded(
                            1, 0, 0, List.of(twoMaterialPageNode(2, 4, 2)), PACK_A_LOOKUP);
            assertTrue(compLen > 0, "Current-epoch positive control page must write cleanly");
        }

        try (VclodPyramidDiskStore reopenedCurrent =
                new VclodPyramidDiskStore(
                        currentDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            assertTrue(
                    containsPageKey(reopenedCurrent.knownPageKeysSnapshot(), pageKey),
                    "Current-epoch positive control page must remain indexed after reopen");
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            boolean loaded =
                    reopenedCurrent.loadPageConcurrent(
                            1, 0, 0, PACK_A_RESOLVER, null, false, scratch);
            assertTrue(loaded, "Current-epoch positive control page must load cleanly");
            assertTrue(scratch.outcome().hit());
            assertEquals(VclodV5Codec.HeaderStatus.VALID, scratch.outcome().status());
            assertEquals(1, scratch.decoded().decodedEntryCount());
        }
    }

    @Test
    void diskStoreHardDropsMultiEntryPageWhenAnyVoxelQuadResolvesToSentinelZero(
            @TempDir Path tempDir) throws Exception {
        long pageKey = VclodV5Codec.packPageKey(1, 0, 0);

        // 1. Concurrent decode path (loadPageConcurrent): palCount == 3 with 1 unresolved key.
        Path concurrentDir = tempDir.resolve("concurrent_pack_switch");
        try (VclodPyramidDiskStore writer =
                new VclodPyramidDiskStore(
                        concurrentDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            int compLen =
                    writer.writePageUnbounded(
                            1, 0, 0, List.of(twoMaterialPageNode(2, 4, 2)), PACK_A_LOOKUP);
            assertTrue(compLen > 0);
        }

        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        concurrentDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_B)) {
            assertTrue(
                    containsPageKey(reopened.knownPageKeysSnapshot(), pageKey),
                    "Precondition: page must be indexed prior to decode-time sentinel rejection");
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            boolean loaded =
                    reopened.loadPageConcurrent(
                            1, 0, 0, PACK_B_PARTIAL_RESOLVER, null, false, scratch);
            assertFalse(
                    loaded,
                    "loadPageConcurrent must hard-drop multi-entry page when any voxel quad"
                            + " resolves to sentinel liveMat == 0");
            assertFalse(scratch.outcome().hit());
            assertTrue(
                    reopened.totalPagesHardDropped() >= 1L,
                    "Hard-dropped sentinel-decode page must increment totalPagesHardDropped()");
            assertFalse(
                    containsPageKey(reopened.knownPageKeysSnapshot(), pageKey),
                    "Hard-dropped page must be removed from knownPageKeysSnapshot()");
            assertFalse(reopened.hasPage(1, 0, 0));
        }

        // 2. Single-thread off-heap scratch path (loadPageIntoOffHeapScratch).
        Path offHeapDir = tempDir.resolve("offheap_pack_switch");
        try (VclodPyramidDiskStore writer =
                new VclodPyramidDiskStore(
                        offHeapDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            int compLen =
                    writer.writePageUnbounded(
                            1, 0, 0, List.of(twoMaterialPageNode(2, 4, 2)), PACK_A_LOOKUP);
            assertTrue(compLen > 0);
        }

        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        offHeapDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_B)) {
            assertTrue(containsPageKey(reopened.knownPageKeysSnapshot(), pageKey));
            VclodPyramidDiskStore.MutablePageLoadOutcome out =
                    new VclodPyramidDiskStore.MutablePageLoadOutcome();
            boolean loaded =
                    reopened.loadPageIntoOffHeapScratch(
                            1, 0, 0, PACK_B_PARTIAL_RESOLVER, null, false, out);
            assertFalse(
                    loaded,
                    "loadPageIntoOffHeapScratch must hard-drop multi-entry page when any voxel"
                            + " quad resolves to sentinel liveMat == 0");
            assertFalse(out.hit());
            assertTrue(
                    reopened.totalPagesHardDropped() >= 1L,
                    "loadPageIntoOffHeapScratch hard-drop must increment totalPagesHardDropped()");
            assertFalse(
                    containsPageKey(reopened.knownPageKeysSnapshot(), pageKey),
                    "Hard-dropped page must be evicted from knownPageKeysSnapshot()");
            assertFalse(reopened.hasPage(1, 0, 0));
        }

        // 3. End-to-end VclodRegionDiskCache path (loadRegion + loadSuperNodePageSync).
        Path cacheDir = tempDir.resolve("region_cache_pack_switch");
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(cacheDir)) {
            seeder.setMaterialPaletteAdapter(OPTICAL_HASH_A, PACK_A_LOOKUP, PACK_A_RESOLVER);
            seeder.switchWorldScope(WORLD_SCOPE);
            seeder.putEntry(twoMaterialRegionEntry(2, 4, 2), 10L, true);
            seeder.putEntry(singleMaterialRegionEntry(3, 4, 2, MAT_GRASS), 11L, true);
            seeder.flushAllSync();
            assertTrue(seeder.totalDiskWrites() > 0L);
            assertTrue(seeder.hasPyramidPage(2, 0, 0));
        }

        try (VclodRegionDiskCache reopened = new VclodRegionDiskCache(cacheDir)) {
            reopened.setMaterialPaletteAdapter(
                    OPTICAL_HASH_B, PACK_A_LOOKUP, PACK_B_PARTIAL_RESOLVER);
            reopened.switchWorldScope(WORLD_SCOPE);
            List<VclodCodec.RegionEntry> regionEntries = reopened.loadRegion(0, 0);
            for (VclodCodec.RegionEntry entry : regionEntries) {
                assertFalse(
                        hasZeroMaterialQuad(entry.packedVoxelQuads()),
                        "loadRegion must never return a RegionEntry containing liveMat == 0");
            }
            assertTrue(
                    regionEntries.stream().noneMatch(e -> (e.lodLevel() & 0xFF) == 1),
                    "LOD 1 quadrant with unresolved pack-private material must be hard-dropped");

            List<VclodV5Codec.PageNodeEntry> lod2Nodes = reopened.loadSuperNodePageSync(2, 0, 0);
            for (VclodV5Codec.PageNodeEntry node : lod2Nodes) {
                assertFalse(
                        hasZeroMaterialQuad(node.packedVoxelQuads()),
                        "loadSuperNodePageSync must never return a PageNodeEntry containing"
                                + " liveMat == 0");
            }
        }

        // 4. Positive control: both keys resolve to liveMat > 0 under switched opticalPolicyHash.
        Path positiveDir = tempDir.resolve("positive_pack_switch");
        try (VclodPyramidDiskStore writer =
                new VclodPyramidDiskStore(
                        positiveDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_A)) {
            int compLen =
                    writer.writePageUnbounded(
                            1, 0, 0, List.of(twoMaterialPageNode(2, 4, 2)), PACK_A_LOOKUP);
            assertTrue(compLen > 0);
        }

        try (VclodPyramidDiskStore reopened =
                new VclodPyramidDiskStore(
                        positiveDir, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, OPTICAL_HASH_B)) {
            VclodPyramidDiskStore.ReaderScratch scratch = new VclodPyramidDiskStore.ReaderScratch();
            boolean loaded =
                    reopened.loadPageConcurrent(
                            1, 0, 0, PACK_B_FULL_RESOLVER, null, false, scratch);
            assertTrue(
                    loaded,
                    "Multi-entry page where all keys resolve to liveMat > 0 must soft-serve"
                            + " STALE_OPTICAL_POLICY");
            assertTrue(scratch.outcome().hit());
            assertEquals(
                    VclodV5Codec.HeaderStatus.STALE_OPTICAL_POLICY,
                    scratch.outcome().status(),
                    "Switched opticalPolicyHash with valid material remapping must report"
                            + " STALE_OPTICAL_POLICY");
            assertEquals(0L, reopened.totalPagesHardDropped());
            assertTrue(reopened.totalPagesSoftServedStale() >= 1L);

            VclodV5Codec.OffHeapPageDecodeScratch decoded = scratch.decoded();
            assertEquals(1, decoded.decodedEntryCount());
            assertEquals(2, decoded.entryVoxelQuadCount(0));
            int vOff = decoded.entryVoxelByteOffset(0);
            int mat0 = decoded.voxelQuadBuffer().getInt(vOff + 4) & 0xFFFF;
            int mat1 = decoded.voxelQuadBuffer().getInt(vOff + 12) & 0xFFFF;
            assertTrue(mat0 > 0, "First decoded voxel quad must carry liveMat > 0");
            assertTrue(mat1 > 0, "Second decoded voxel quad must carry liveMat > 0");
        }
    }

    @Test
    void warmUnprovenDirtyQuadrantFlushesPromptlyWithout180sCoarsenDeadlock(@TempDir Path tempDir)
            throws Exception {
        try (VclodRegionDiskCache seeder = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 4; cx++) {
                    seeder.putEntry(variedLod1Entry(cx, 4, cz, cx * 29 + cz * 13 + 1, 160), 1_000L);
                    seeder.putEntry(variedLod1Entry(cx, 5, cz, cx * 37 + cz * 17 + 5, 160), 1_000L);
                }
            }
            seeder.flushAllSync();
            assertTrue(
                    seeder.pyramidStore().sumLod1CompressedBytesForPage(0, 0) >= 24 * 1024,
                    "Precondition: seeded Quadrant (0, 0) must exceed 24 KiB compressed warm-defer"
                            + " threshold");
        }

        // Subcase A: Already-persisted column (0, 0) in an unproven warm quadrant must resolve
        // persistedLod1ColMaskKnown via read-only probe, releasing hasDirtyLod1Page promptly with
        // zero warm SSD write amplification.
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(48, 48, 12);
            long now = System.nanoTime();
            cache.putColumnAtomic(
                    0, 0, 0, 8, List.of(variedLod1Entry(0, 4, 0, 901, 40)), now, false);

            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Passive column write must mark page (0, 0) dirty");
            assertTrue(
                    cache.hasDirtyLod1Page(0, 0),
                    "Unproven warm dirty quadrant (!persistedLod1ColMaskKnown) must report"
                            + " hasDirtyLod1Page == true");

            cache.scheduleDueFlushesAsync(now + 10_000_000_000L);
            long probeDeadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyLod1Page(0, 0) && System.nanoTime() < probeDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyLod1Page(0, 0),
                    "Read-only probe on unproven warm quadrant must release the coarsen-blocking"
                            + " dirty fence promptly without 180s deadlock");
            assertEquals(
                    0L,
                    cache.totalBytesWritten(),
                    "Already-persisted passive rewrite on a >= 24 KiB warm page must stay"
                            + " write-deferred with zero disk bytes written");
            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Warm passive rewrite of already-persisted column (0, 0) must remain"
                            + " write-deferred in RAM");

            cache.putColumnAtomic(
                    0,
                    0,
                    0,
                    8,
                    List.of(variedLod1Entry(0, 4, 0, 902, 40)),
                    now + 12_000_000_000L,
                    false);
            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Second passive rewrite of column (0, 0) must mark page (0, 0) dirty");
            assertFalse(
                    cache.hasDirtyLod1Page(0, 0),
                    "After read-only probe publishes persistedLod1ColMaskKnown, passive rewrite of"
                            + " already-persisted column (0, 0) must keep hasDirtyLod1Page =="
                            + " false");
            assertEquals(
                    0L,
                    cache.totalBytesWritten(),
                    "Second passive rewrite of already-persisted column (0, 0) must keep zero warm"
                            + " write amplification");
        }

        // Subcase B: Genuinely new unpersisted column (6, 1) outside RD + 2 in an unproven warm
        // quadrant must trigger auto-probe, detect the unpersisted column, and flush promptly.
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.updateCameraBounds(48, 48, 12);
            long now = System.nanoTime();
            cache.putColumnAtomic(
                    6, 1, 0, 8, List.of(variedLod1Entry(6, 4, 1, 903, 40)), now, false);

            assertTrue(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Passive write of unpersisted column (6, 1) must mark page (0, 0) dirty");
            assertTrue(
                    cache.hasDirtyLod1Page(0, 0),
                    "Unproven warm dirty quadrant with unpersisted column (6, 1) must report"
                            + " hasDirtyLod1Page == true");

            cache.scheduleDueFlushesAsync(now + 10_000_000_000L);
            long flushDeadline = System.nanoTime() + 5_000_000_000L;
            while ((cache.hasDirtyRegionInPage(0, 0)
                            || cache.hasDirtyLod1Page(0, 0)
                            || cache.totalBytesWritten() == 0L)
                    && System.nanoTime() < flushDeadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Unpersisted column (6, 1) in unproven warm quadrant must flush promptly"
                            + " within 10s rather than deferring for 180s");
            assertFalse(
                    cache.hasDirtyLod1Page(0, 0),
                    "Flushed unpersisted column (6, 1) must release the coarsen-blocking dirty"
                            + " fence");
            assertTrue(
                    cache.totalBytesWritten() > 0L,
                    "Flushing genuinely unpersisted column (6, 1) must write bytes to disk");
        }

        try (VclodRegionDiskCache verify = new VclodRegionDiskCache(tempDir)) {
            verify.requestAsyncLod1RegionLoad(0, 0);
            long loadDeadline = System.nanoTime() + 5_000_000_000L;
            while (!verify.isLod1RegionLoadedInRam(0, 0) && System.nanoTime() < loadDeadline) {
                Thread.sleep(5L);
            }
            assertTrue(
                    verify.isLod1RegionLoadedInRam(0, 0),
                    "Reopened Quadrant (0, 0) must load LOD 1 data from disk");
            assertTrue(
                    verify.hasLoadedColumnLod1Data(6, 1),
                    "Flushed unpersisted column (6, 1) must be persisted and loaded on reopen");
        }
    }
}
