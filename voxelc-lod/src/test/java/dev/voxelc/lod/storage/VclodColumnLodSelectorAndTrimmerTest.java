package dev.voxelc.lod.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.PyramidPageRecord.SectionLodKey;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.PackedNodeKey;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit tests for extracted {@link VclodColumnLodSelector} and {@link VclodCleanRamPageTrimmer}.
 */
final class VclodColumnLodSelectorAndTrimmerTest {

    @Test
    void columnLodSelectorEnforcesUniformOrBestPerSyOrderedTopDown() {
        PyramidPageRecord page = new PyramidPageRecord(0, 0, PyramidPageRecord.packRegionKey(0, 0));
        PyramidPageRecord.QuadrantData qd = page.quadrant(0);
        long colKey = PackedNodeKey.columnKey(0, 2, 3);
        long s0 = PackedNodeKey.packLod0(2, 0, 3);
        long s1 = PackedNodeKey.packLod0(2, 1, 3);
        long s2 = PackedNodeKey.packLod0(2, 2, 3);

        VclodCodec.RegionEntry e0L1 =
                new VclodCodec.RegionEntry(
                        s0, (byte) 1, (short) 0x7FFF, (byte) 0xF0, new int[] {1, 2}, new int[0]);
        VclodCodec.RegionEntry e1L1 =
                new VclodCodec.RegionEntry(
                        s1, (byte) 1, (short) 0x7FFF, (byte) 0xF0, new int[] {1, 2}, new int[0]);
        VclodCodec.RegionEntry e2L2 =
                new VclodCodec.RegionEntry(
                        s2, (byte) 2, (short) 0x7FFF, (byte) 0xF0, new int[] {1, 2}, new int[0]);
        page.putEntry(0, colKey, new SectionLodKey(s0, (byte) 1), e0L1, 1L);
        page.putEntry(0, colKey, new SectionLodKey(s1, (byte) 1), e1L1, 2L);
        page.putEntry(0, colKey, new SectionLodKey(s2, (byte) 2), e2L2, 3L);

        List<VclodCodec.RegionEntry> uniform = new ArrayList<>();
        assertEquals(
                2,
                VclodColumnLodSelector.collectFromQuadrantRam(
                        qd, 2, 3, (byte) 1, 4, true, uniform));
        assertEquals(1, PackedNodeKey.ny(uniform.get(0).sectionKey()));
        assertEquals(0, PackedNodeKey.ny(uniform.get(1).sectionKey()));

        List<VclodCodec.RegionEntry> mixed = new ArrayList<>();
        assertEquals(
                3,
                VclodColumnLodSelector.collectFromQuadrantRam(qd, 2, 3, (byte) 1, 4, false, mixed));
        assertEquals(2, PackedNodeKey.ny(mixed.get(0).sectionKey()));
        assertEquals(1, PackedNodeKey.ny(mixed.get(1).sectionKey()));
        assertEquals(0, PackedNodeKey.ny(mixed.get(2).sectionKey()));

        assertTrue(
                VclodColumnLodSelector.lodDistanceScore(2, 1)
                        < VclodColumnLodSelector.lodDistanceScore(1, 2));
    }

    @Test
    void cleanRamPageTrimmerEvictsFarCleanPagesBeforeNearPagesAndPreservesKeepPage(
            @TempDir Path tempDir) {
        VclodRegionScopeState scope =
                new VclodRegionScopeState(
                        "test", tempDir, 1L, _ -> VclodCodec.MaterialKey.SENTINEL, _ -> 1);
        PyramidPageRecord keep = scope.getOrCreatePage(0, 0);
        PyramidPageRecord near = scope.getOrCreatePage(1, 0);
        PyramidPageRecord far = scope.getOrCreatePage(10, 0);

        for (PyramidPageRecord p : List.of(keep, near, far)) {
            int cx = p.pageX << 4;
            int cz = p.pageZ << 4;
            long secKey = PackedNodeKey.packLod0(cx, 0, cz);
            p.putEntry(
                    0,
                    PackedNodeKey.columnKey(0, cx, cz),
                    new SectionLodKey(secKey, (byte) 1),
                    new VclodCodec.RegionEntry(
                            secKey,
                            (byte) 1,
                            (short) 0x7FFF,
                            (byte) 0xF0,
                            new int[] {1, 2},
                            new int[0]),
                    1L);
            p.dirtyQuadrantMask = 0;
            p.quadrant(0).dirty = false;
            p.touchAccess(10L);
        }
        // Make far more recently accessed than near, proving >4-page distance band beats recency.
        near.touchAccess(5L);
        far.touchAccess(100L);

        int evicted = VclodCleanRamPageTrimmer.trimIfNeeded(scope, keep, 2, 0, 0);
        assertEquals(1, evicted);
        assertEquals(0, far.ramQuadrantMask, "Far (>4 pages) clean page must be evicted first");
        assertTrue(keep.ramQuadrantMask != 0, "Pinned keep page must never be evicted");
        assertTrue(
                near.ramQuadrantMask != 0, "Near clean page must remain resident once within cap");
        assertFalse(far.quadrant(0).hasColumnData(10 << 4, 0));
    }
}
