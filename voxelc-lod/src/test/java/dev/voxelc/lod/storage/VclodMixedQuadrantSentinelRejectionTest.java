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
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression tests for mixed valid + all-{@code [SENTINEL]} dirty quadrants on the same {@code 256
 * m} page and async sentinel rejection dirty-state convergence.
 */
final class VclodMixedQuadrantSentinelRejectionTest {

    private static final String WORLD_SCOPE = "mixed_quad_sentinel_test__minecraft_overworld";
    private static final long VALID_PACK_HASH = 0x5643_4C44_BEEF_4321L;
    private static final int MAT_STONE = 15;
    private static final int MAT_UNMAPPED = 999;

    private static final VclodCodec.MaterialKeyLookup CUSTOM_LOOKUP =
            matId ->
                    matId == MAT_STONE
                            ? new VclodCodec.MaterialKey(
                                    "custom:stone", VclodCodec.MaterialKey.ROLE_TOP)
                            : null;

    private static final VclodCodec.MaterialIdResolver CUSTOM_RESOLVER =
            key -> (key != null && "custom:stone".equals(key.spriteKey())) ? MAT_STONE : -1;

    private static VclodCodec.RegionEntry lod1Entry(int sx, int sy, int sz, int matId) {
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

    @Test
    void syncFlushWithMixedValidAndSentinelQuadrantsNeverMarksRejectedQuadrantPersisted(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.setRequireMaterialPaletteAdapter(true);
            cache.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            cache.switchWorldScope(WORLD_SCOPE);

            // q=0 (region 0,0 -> chunk 2,2): valid MAT_STONE
            // q=1 (region 1,0 -> chunk 10,2): all-[SENTINEL] MAT_UNMAPPED
            cache.putEntry(lod1Entry(2, 4, 2, MAT_STONE), 10L, true);
            cache.putEntry(lod1Entry(10, 4, 2, MAT_UNMAPPED), 10L, true);
            cache.flushAllSync();

            assertTrue(cache.pyramidStore().hasPage(1, 0, 0), "Valid q=0 must be persisted");
            assertTrue(cache.hasPersistedRegion(0, 0), "Valid q=0 must report persisted");
            assertTrue(cache.isQuadrantRolledUpOnDisk(0, 0), "Valid q=0 must report rolled up");
            assertTrue(cache.isColumnKnownBackedByLod1(2, 2), "Valid q=0 column must be backed");

            assertFalse(
                    cache.pyramidStore().hasPage(1, 1, 0),
                    "Rejected sentinel q=1 must NOT exist on disk");
            assertFalse(
                    cache.hasPersistedRegion(1, 0),
                    "Rejected sentinel q=1 must NOT falsely report hasPersistedRegion == true");
            assertFalse(
                    cache.isQuadrantRolledUpOnDisk(1, 0),
                    "Rejected sentinel q=1 must NOT falsely report isQuadrantRolledUpOnDisk == true");
            assertFalse(
                    cache.isColumnKnownBackedByLod1(10, 2),
                    "Rejected sentinel q=1 column must NOT falsely report isColumnKnownBackedByLod1 == true");
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Page (0,0) must not remain permanently dirty after handling mixed flush");

            List<VclodV5Codec.PageNodeEntry> lod2 = cache.loadSuperNodePageSync(2, 0, 0);
            assertFalse(lod2.isEmpty(), "Valid q=0 must still produce clean LOD 2 parent rollup");
            for (VclodV5Codec.PageNodeEntry n : lod2) {
                int[] vq = n.packedVoxelQuads();
                for (int i = 0; i + 1 < vq.length; i += 2) {
                    assertTrue(
                            (vq[i + 1] & 0xFFFF) != 0,
                            "LOD 2 parent rollup must contain zero sentinel quads");
                }
            }
        }
    }

    @Test
    void asyncFlushWithMixedValidAndSentinelQuadrantsNeverMarksRejectedQuadrantPersisted(
            @TempDir Path tempDir) throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.setRequireMaterialPaletteAdapter(true);
            cache.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            cache.switchWorldScope(WORLD_SCOPE);

            cache.putEntry(lod1Entry(2, 4, 2, MAT_STONE), t0, true);
            cache.putEntry(lod1Entry(10, 4, 2, MAT_UNMAPPED), t0, true);
            cache.scheduleDueFlushesAsync(t0 + 10_000_000_000L);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "Async mixed flush must converge without leaving page permanently dirty");

            assertTrue(cache.pyramidStore().hasPage(1, 0, 0), "Valid q=0 must be persisted");
            assertTrue(cache.hasPersistedRegion(0, 0), "Valid q=0 must report persisted");
            assertTrue(cache.isQuadrantRolledUpOnDisk(0, 0), "Valid q=0 must report rolled up");
            assertTrue(cache.isColumnKnownBackedByLod1(2, 2), "Valid q=0 column must be backed");

            assertFalse(
                    cache.pyramidStore().hasPage(1, 1, 0),
                    "Rejected sentinel q=1 must NOT exist on disk after async flush");
            assertFalse(
                    cache.hasPersistedRegion(1, 0),
                    "Rejected sentinel q=1 must NOT falsely report hasPersistedRegion == true after async flush");
            assertFalse(
                    cache.isQuadrantRolledUpOnDisk(1, 0),
                    "Rejected sentinel q=1 must NOT falsely report isQuadrantRolledUpOnDisk == true after async flush");
            assertFalse(
                    cache.isColumnKnownBackedByLod1(10, 2),
                    "Rejected sentinel q=1 column must NOT falsely report isColumnKnownBackedByLod1 == true after async flush");
        }
    }

    @Test
    void asyncFlushAllSentinelPageDropsRejectedDirtyStateWithoutRetrySpin(@TempDir Path tempDir)
            throws Exception {
        long t0 = 1_000_000_000L;
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir)) {
            cache.setRequireMaterialPaletteAdapter(true);
            cache.setMaterialPaletteAdapter(VALID_PACK_HASH, CUSTOM_LOOKUP, CUSTOM_RESOLVER);
            cache.switchWorldScope(WORLD_SCOPE);

            cache.putEntry(lod1Entry(2, 4, 2, MAT_UNMAPPED), t0, true);
            cache.scheduleDueFlushesAsync(t0 + 10_000_000_000L);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (cache.hasDirtyRegionInPage(0, 0) && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertFalse(
                    cache.hasDirtyRegionInPage(0, 0),
                    "All-sentinel rejected page must clear dirty state instead of spinning on async retry");
            assertEquals(0, cache.pendingDirtyRegionCount());
            assertEquals(0L, cache.totalDiskWrites());
            assertFalse(cache.hasPersistedRegion(0, 0));
            assertFalse(cache.isColumnKnownBackedByLod1(2, 2));
        }
    }
}
