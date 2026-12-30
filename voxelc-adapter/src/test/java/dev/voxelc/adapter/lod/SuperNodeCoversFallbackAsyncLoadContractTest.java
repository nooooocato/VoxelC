package dev.voxelc.adapter.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.storage.Lz4BlockCompressor;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * RF-20 ({@code [R20-B1]}) red-lock contract tests for {@link
 * VclodPyramidDataSource#superNodeCoversFallbackColumn(long, long)}: when a persisted {@code LOD
 * 2..4} super-node page exists on disk but is not yet loaded in RAM, checking fallback coverage
 * must schedule {@link VclodRegionDiskCache#requestAsyncSuperNodePageLoad(int, int, int)} so
 * coarsening never deadlocks.
 */
final class SuperNodeCoversFallbackAsyncLoadContractTest {

    private static VclodCodec.RegionEntry nonEmptyLod1Entry(int sx, int sy, int sz) {
        int w0 = QuadData.packWord0Raw(0, 4, 0, 4, 4, QuadDirection.UP.dir(), 0xF0, false);
        int w1 = QuadData.packWord1Raw(5, false, false, 0, 3, 0);
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(sx, sy, sz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                new int[] {w0, w1},
                new int[] {0xFFFFFFFF, 0xFF79C05A});
    }

    @Test
    void superNodeCoversFallbackColumnTriggersAsyncLoadWhenPersistedPageNotCached(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache writerCache =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            writerCache.putColumnAtomic(0, 0, 0, 7, List.of(nonEmptyLod1Entry(0, 4, 0)), 1_000L);
            writerCache.putColumnAtomic(1, 0, 0, 7, List.of(nonEmptyLod1Entry(1, 4, 0)), 1_000L);
            assertTrue(
                    writerCache.flushAllSync() > 0,
                    "flushAllSync must persist LOD 1 and rolled-up LOD 2..4 super-node pages");
        }

        try (VclodRegionDiskCache reopenedCache =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            assertTrue(
                    reopenedCache.hasPyramidPage(2, 0, 0),
                    "Reopened cache must discover persisted LOD 2 page (0, 0) on disk");
            assertFalse(
                    reopenedCache.isSuperNodePageLoaded(2, 0, 0),
                    "Persisted LOD 2 page (0, 0) must start unloaded in RAM after reopen");
            assertNull(
                    reopenedCache.getCachedSuperNodePage(2, 0, 0),
                    "Cached super-node page (2, 0, 0) must be null before async load is queued");

            VclodPyramidDataSource dataSource = new VclodPyramidDataSource(reopenedCache);
            long superKey = PackedNodeKey.fromSection(2, 0, 4, 0);
            long cellKey = PackedNodeKey.packLod0(0, 4, 0);
            long beforeGen = reopenedCache.ramLoadGeneration();

            assertFalse(
                    dataSource.superNodeCoversFallbackColumn(superKey, cellKey),
                    "Initial superNodeCoversFallbackColumn must return false while page is not in RAM");

            long deadline = System.nanoTime() + 3_000_000_000L;
            while ((!reopenedCache.isSuperNodePageLoaded(2, 0, 0)
                            || reopenedCache.ramLoadGeneration() <= beforeGen)
                    && System.nanoTime() < deadline) {
                reopenedCache.drainRecentlyLoadedSuperNodePages(_ -> {});
                LockSupport.parkNanos(1_000_000L);
            }

            assertTrue(
                    reopenedCache.isSuperNodePageLoaded(2, 0, 0),
                    "superNodeCoversFallbackColumn must trigger async load for persisted uncached LOD 2 page (0, 0)");
            assertTrue(
                    reopenedCache.ramLoadGeneration() > beforeGen,
                    "Async super-node page load must increment ramLoadGeneration so solver re-evaluates");
            assertTrue(
                    dataSource.superNodeCoversFallbackColumn(superKey, cellKey),
                    "Follow-up superNodeCoversFallbackColumn must return true once LOD 2 page (0, 0) loads");
        }
    }

    @Test
    void superNodeCoversFallbackColumnReturnsFalseWithoutHangingWhenNoPersistedPageExists(
            @TempDir Path tempDir) {
        try (VclodRegionDiskCache emptyCache =
                new VclodRegionDiskCache(tempDir, Lz4BlockCompressor.fast())) {
            VclodPyramidDataSource dataSource = new VclodPyramidDataSource(emptyCache);
            long superKey = PackedNodeKey.fromSection(2, 10 << 4, 4, 10 << 4);
            long cellKey = PackedNodeKey.packLod0(10 << 4, 4, 10 << 4);
            long beforeGen = emptyCache.ramLoadGeneration();

            assertFalse(
                    emptyCache.hasPyramidPage(2, 10, 10),
                    "Empty cache must have no persisted LOD 2 page at (10, 10)");
            assertFalse(
                    dataSource.superNodeCoversFallbackColumn(superKey, cellKey),
                    "superNodeCoversFallbackColumn must return false when no persisted page exists");
            assertFalse(
                    emptyCache.hasPendingAsyncLoads(),
                    "Missing disk page must not schedule any pending async loads");
            assertNull(
                    emptyCache.getCachedSuperNodePage(2, 10, 10),
                    "Missing disk page must remain uncached in RAM");
            assertEquals(
                    beforeGen,
                    emptyCache.ramLoadGeneration(),
                    "Missing disk page must not advance ramLoadGeneration");
        }
    }
}
