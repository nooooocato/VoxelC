package dev.voxelc.lod.rollup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.TestBlockCompressors;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 tests for {@link ColumnAtomicArchiver} and {@link VclodRegionDiskCache#putColumnAtomic}:
 * explicit empty-section tombstones and zero {@code verticalStrataBreak} across demolish + flush +
 * reopen.
 */
final class ColumnAtomicAndFluidRollupTest {

    private static VclodCodec.RegionEntry solidSectionEntry(int sx, int sy, int sz) {
        int[] quads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, 2, 0xF0, true),
            QuadData.packWord1Raw(12, false, false, 0, 3, 1)
        };
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                quads,
                new int[] {0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void columnAtomicArchiverBuildsContiguousSpanWithExplicitTombstones() {
        int cx = 7;
        int cz = -3;
        List<VclodCodec.RegionEntry> occupied =
                List.of(solidSectionEntry(cx, 2, cz), solidSectionEntry(cx, 6, cz));
        List<VclodCodec.RegionEntry> atomic =
                ColumnAtomicArchiver.buildAtomicColumnRegionEntries(cx, cz, 2, 6, occupied);
        assertEquals(5, atomic.size());
        assertEquals(
                0,
                ColumnAtomicArchiver.countVerticalStrataBreaks(atomic),
                "Atomic column with explicit tombstones must have 0 vertical strata breaks");
        assertTrue(atomic.get(1).isTombstone());
        assertTrue(atomic.get(2).isTombstone());
        assertTrue(atomic.get(3).isTombstone());
    }

    @Test
    void columnAtomicArchiverEmitsTombstonesForDemolishedStrataAndClearsPersistedRemnants(
            @TempDir Path tempDir) throws Exception {
        int cx = 4;
        int cz = 5;
        int minSy = 2;
        int maxSy = 6;

        try (VclodRegionDiskCache cache =
                new VclodRegionDiskCache(
                        tempDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        0L,
                        TestBlockCompressors.identity())) {
            cache.updateCameraBounds(100, 100, 12);

            List<VclodCodec.RegionEntry> initial = new ArrayList<>();
            for (int sy = minSy; sy <= maxSy; sy++) {
                initial.add(solidSectionEntry(cx, sy, cz));
            }
            cache.putColumnAtomic(cx, cz, minSy, maxSy, initial, 1_000L);
            assertEquals(1, cache.flushDueRegions(10_000_000_000L));

            // Demolish sy=3 and sy=5, retaining only sy=2, 4, 6 -> must commit explicit tombstones
            // for 3 & 5.
            List<VclodCodec.RegionEntry> demolished =
                    List.of(
                            solidSectionEntry(cx, 2, cz),
                            solidSectionEntry(cx, 4, cz),
                            solidSectionEntry(cx, 6, cz));
            cache.putColumnAtomic(cx, cz, minSy, maxSy, demolished, 20_000_000_000L);

            VclodCodec.RegionEntry ramSy3 =
                    cache.findSectionInRam(PackedNodeKey.packLod0(cx, 3, cz), (byte) 1);
            VclodCodec.RegionEntry ramSy5 =
                    cache.findSectionInRam(PackedNodeKey.packLod0(cx, 5, cz), (byte) 1);
            assertNotNull(ramSy3);
            assertNotNull(ramSy5);
            assertTrue(ramSy3.isTombstone(), "Demolished sy=3 must hold explicit tombstone in RAM");
            assertTrue(ramSy5.isTombstone(), "Demolished sy=5 must hold explicit tombstone in RAM");

            assertEquals(1, cache.flushDueRegions(30_000_000_000L));
        }

        // Reopen from disk and confirm zero stale LOD 1 sy=3 / sy=5 remnants remain persisted.
        try (VclodRegionDiskCache reopened =
                new VclodRegionDiskCache(
                        tempDir,
                        VclodRegionDiskCache.DEFAULT_FLUSH_AGE_NANOS,
                        1,
                        0L,
                        TestBlockCompressors.identity())) {
            List<VclodCodec.RegionEntry> faultLoad = new ArrayList<>();
            reopened.collectColumnBestLodEntries(cx, cz, (byte) 1, faultLoad);
            List<VclodCodec.RegionEntry> lod1Col = new ArrayList<>();
            reopened.collectLoadedColumnBestLodEntries(cx, cz, (byte) 1, 1, lod1Col);
            assertEquals(
                    3,
                    lod1Col.size(),
                    "Only live LOD 1 sections sy=2, 4, 6 must survive column-atomic flush");
            for (VclodCodec.RegionEntry e : lod1Col) {
                int sy = PackedNodeKey.ny(e.sectionKey());
                assertTrue(sy == 2 || sy == 4 || sy == 6);
            }
            assertTrue(reopened.hasLoadedColumnSectionLod1(cx, 2, cz));
            assertTrue(!reopened.hasLoadedColumnSectionLod1(cx, 3, cz));
            assertTrue(reopened.hasLoadedColumnSectionLod1(cx, 4, cz));
            assertTrue(!reopened.hasLoadedColumnSectionLod1(cx, 5, cz));
            assertTrue(reopened.hasLoadedColumnSectionLod1(cx, 6, cz));

            // Verify the raw .vclod5 LOD 1 quadrant on disk explicitly persisted interior
            // tombstones sy=3 & sy=5
            // (so offline VclodOfflineAnalyzer honors open-cavern/demolished continuity) while
            // stripping
            // exterior tombstones cleanly.
            var scratch = new dev.voxelc.lod.storage.VclodPyramidDiskStore.ReaderScratch();
            assertTrue(
                    reopened.pyramidStore()
                            .loadPageConcurrent(
                                    1,
                                    cx >> 3,
                                    cz >> 3,
                                    VclodCodec.IDENTITY_ID_RESOLVER,
                                    null,
                                    false,
                                    scratch));
            assertTrue(scratch.outcome().hit());
            var dec = scratch.decoded();
            int interiorTombstonesFound = 0;
            for (int i = 0; i < dec.decodedEntryCount(); i++) {
                long nk = dec.entryNodeKey(i);
                int sy = PackedNodeKey.originSectionY(nk);
                if (dec.entryVoxelQuadCount(i) == 0
                        && dec.entryGeneralQuadCount(i) == 0
                        && (dec.entryFullOpaque8(i) & 0xFF) == 0) {
                    assertTrue(
                            sy == 3 || sy == 5,
                            "Only interior tombstones (sy=3,5) may persist on disk, found sy="
                                    + sy);
                    interiorTombstonesFound++;
                }
            }
            assertEquals(
                    2,
                    interiorTombstonesFound,
                    "Both interior open-cavern tombstones (sy=3 & sy=5) must persist on disk");
        }
    }
}
