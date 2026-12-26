package dev.voxelc.lod.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.PrimitiveLongObjectMap;
import dev.voxelc.lod.PyramidPageRecord;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.lod.VclodV5Codec;
import dev.voxelc.lod.harness.InMemoryHorizonArenaOracle;
import dev.voxelc.lod.storage.TestBlockCompressors;
import dev.voxelc.lod.storage.VclodPyramidDiskStore;
import dev.voxelc.lod.storage.VclodRegionDiskCache;
import dev.voxelc.lod.storage.VclodSuperNodePageCache;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Carbon §5 mandatory full-scale {@code 512c} + full overworld Y ({@code minSecY = -4, maxSecY =
 * 19}) boundary regression tests:
 *
 * <ol>
 *   <li>{@code 3,217} persisted {@code LOD 4} pages (only {@code ny = 0} non-empty, {@code ny = +1}
 *       empty) converge cleanly and run 120 consecutive stationary frames with {@code
 *       asyncPageLoadRequests == 0}, {@code superNodeCacheEvictions == 0}, and {@code
 *       step.hasPendingWork() == false}.
 *   <li>{@link PyramidPageRecord#mightHaveNonEmptyNy} short-circuits empty {@code ny = +1} air
 *       slices in O(1) even when a page is not RAM-cached.
 *   <li>{@link PrimitiveLongObjectMap#removeBatch} removes batched victims in a single table
 *       rebuild with sentinel, duplicate, and missing-key safety.
 *   <li>{@link RootHorizonGridScanner} uses O(1) skip when stationary and incremental rim scanning
 *       when moving smoothly.
 * </ol>
 */
final class Full512cSkySliceQuiescenceTest {

    private static final int OVERWORLD_MIN_SEC_Y = -4;
    private static final int OVERWORLD_MAX_SEC_Y = 19;
    private static final int HORIZON_RADIUS_CHUNKS = 512;
    private static final int TARGET_LOD4_PAGE_COUNT = 3_217;

    @Test
    void full512cSkySliceConvergesToZeroAsyncReadsZeroEvictionsAndZeroPendingWorkFor120Frames(
            @TempDir Path tempDir) throws Exception {
        assertEquals(4_096, VclodSuperNodePageCache.MAX_CACHED_PAGES);
        assertEquals(192L * 1024L * 1024L, VclodSuperNodePageCache.MAX_CACHED_PREPACKED_BYTES);

        // Build exactly 3,217 persisted LOD 4 pages covering px^2 + pz^2 <= 1025 (full 512c
        // circle).
        List<int[]> pageCoords = collectCirclePageCoords(TARGET_LOD4_PAGE_COUNT);
        assertEquals(TARGET_LOD4_PAGE_COUNT, pageCoords.size());

        Path pyramidDir = tempDir.resolve("pyramid_v5");
        int[] singleQuad = {
            QuadData.packWord0Raw(0, 4, 0, 16, 16, 2, 0xF0, false),
            QuadData.packWord1Raw(1, false, false, 0, 0, 0)
        };
        int[] whitePalette = {0xFFFFFFFF};
        try (VclodPyramidDiskStore seedStore =
                new VclodPyramidDiskStore(
                        pyramidDir,
                        VclodPyramidDiskStore.DEFAULT_SEGMENT_BYTES,
                        VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                        0L,
                        TestBlockCompressors.identity())) {
            for (int[] coord : pageCoords) {
                int px = coord[0];
                int pz = coord[1];
                // Only ny = 0 (Y = 0..255m) has terrain; ny = +1 (Y = 256..319m) and ny = -1 are
                // empty air.
                long lod4Key = PackedNodeKey.pack(4, px, pz, 0);
                VclodV5Codec.PageNodeEntry entry =
                        new VclodV5Codec.PageNodeEntry(
                                lod4Key,
                                (byte) 4,
                                (byte) 0x0F,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 0,
                                (short) 96,
                                singleQuad,
                                new int[0],
                                whitePalette,
                                new byte[0],
                                false,
                                0,
                                0,
                                true);
                int comp =
                        seedStore.writePageUnbounded(
                                4, px, pz, List.of(entry), VclodCodec.IDENTITY_KEY_LOOKUP);
                assertTrue(comp > 0, "Seed LOD 4 page (" + px + "," + pz + ") must write cleanly");
            }
        }

        try (VclodRegionDiskCache diskCache =
                new VclodRegionDiskCache(tempDir, TestBlockCompressors.identity())) {
            assertEquals(
                    TARGET_LOD4_PAGE_COUNT,
                    diskCache.knownPyramidPageCoordsSnapshot().length,
                    "All 3,217 persisted LOD 4 pages must be discovered on mount");

            DiskBacked512cDataSource dataSource = new DiskBacked512cDataSource(diskCache);
            InMemoryHorizonArenaOracle arenaOracle =
                    new InMemoryHorizonArenaOracle(
                            new InMemoryHorizonArenaOracle.PoolCapacities(
                                    1_200_000L, 180_000L, 16_384, 8_192, 16_384),
                            3,
                            true);
            NestedMonotoneResidencyController controller =
                    new NestedMonotoneResidencyController(
                            arenaOracle, DualWatermarkPressureController.ControlConfig.DEFAULT);

            // Stationary camera at (0, 128, 0) with 512c horizon and full overworld Y [-4..19] (ny
            // in [-1, 0, +1]).
            LodDesiredField.CameraFieldInput camera =
                    new LodDesiredField.CameraFieldInput(
                            8.0,
                            128.0,
                            8.0,
                            0.0,
                            0.0,
                            -1.0,
                            70.0f,
                            70.0f,
                            1440,
                            1.5f,
                            16,
                            HORIZON_RADIUS_CHUNKS,
                            false,
                            1.0f,
                            12.0f,
                            4,
                            OVERWORLD_MIN_SEC_Y,
                            OVERWORLD_MAX_SEC_Y,
                            false);

            long frame = 1L;
            boolean converged = false;
            for (int iter = 0; iter < 180; iter++) {
                NestedMonotoneResidencyController.StepResult step =
                        controller.stepFrame(
                                frame++, camera, ColumnEmptyMaskView.EMPTY, dataSource);
                awaitAsyncLoads(diskCache);
                // Drain super-node load notifications to advance dataSource revision cleanly.
                dataSource.drainLoadEvents();
                if (!step.hasPendingWork() && !diskCache.hasPendingAsyncLoads()) {
                    // Run one confirming frame to ensure zero stragglers.
                    NestedMonotoneResidencyController.StepResult confirm =
                            controller.stepFrame(
                                    frame++, camera, ColumnEmptyMaskView.EMPTY, dataSource);
                    if (!confirm.hasPendingWork() && confirm.emittedDelta().isEmpty()) {
                        converged = true;
                        break;
                    }
                }
            }
            assertTrue(
                    converged, "512c 3,217-page horizon must converge cleanly without thrashing");
            assertEquals(
                    0L,
                    diskCache.superNodeCacheEvictions(),
                    "4,096-page super-node cache must hold all 3,217 LOD 4 pages with 0 evictions");
            assertEquals(
                    TARGET_LOD4_PAGE_COUNT,
                    diskCache.superNodeCachedPageCount(),
                    "All 3,217 LOD 4 pages must remain resident in super-node RAM cache");
            // Confirm ny = +1 sky slice bit is 0 while ny = 0 bit is 1 across all 3,217 pages.
            for (int[] coord : pageCoords) {
                assertTrue(diskCache.mightHaveNonEmptyNy(4, coord[0], coord[1], 0));
                assertFalse(
                        diskCache.mightHaveNonEmptyNy(4, coord[0], coord[1], 1),
                        "Empty ny=+1 air slice must be recorded false after first decode for ("
                                + coord[0]
                                + ","
                                + coord[1]
                                + ")");
                assertFalse(
                        diskCache.mightHaveNonEmptyNy(4, coord[0], coord[1], -1),
                        "Empty ny=-1 slice must be recorded false after first decode");
            }

            long asyncLoadsBefore = diskCache.asyncSuperNodePageLoadRequests();
            long dataSourceLoadsBefore = dataSource.asyncLoadRequests();
            long evictionsBefore = diskCache.superNodeCacheEvictions();
            long skippedScansBefore = controller.rootScanner().skippedFullScans();
            long slotsScannedBefore = controller.rootScanner().totalSlotsScanned();

            // Run 120 consecutive stationary frames and assert strict quiescence!
            for (int f = 0; f < 120; f++) {
                NestedMonotoneResidencyController.StepResult step =
                        controller.stepFrame(
                                frame++, camera, ColumnEmptyMaskView.EMPTY, dataSource);
                assertFalse(
                        step.hasPendingWork(),
                        "Quiescent frame " + f + " must report hasPendingWork() == false");
                assertTrue(
                        step.emittedDelta().isEmpty(),
                        "Quiescent frame " + f + " must emit empty CutSetDelta");
            }

            assertEquals(
                    0L,
                    diskCache.asyncSuperNodePageLoadRequests() - asyncLoadsBefore,
                    "120 quiescent 512c frames must trigger strictly 0 async super-node page loads");
            assertEquals(
                    0L,
                    dataSource.asyncLoadRequests() - dataSourceLoadsBefore,
                    "120 quiescent 512c frames must trigger strictly 0 dataSource async load calls");
            assertEquals(
                    0L,
                    diskCache.superNodeCacheEvictions() - evictionsBefore,
                    "120 quiescent 512c frames must trigger strictly 0 super-node cache evictions");
            assertEquals(
                    120L,
                    controller.rootScanner().skippedFullScans() - skippedScansBefore,
                    "RootHorizonGridScanner must fast-skip all 120 stationary frames");
            assertEquals(
                    0L,
                    controller.rootScanner().totalSlotsScanned() - slotsScannedBefore,
                    "RootHorizonGridScanner must scan 0 root grid slots during 120 stationary frames");

            // Smooth movement within < 25% horizon radius must engage incremental rim scanning
            // cleanly.
            long incBefore = controller.rootScanner().incrementalScans();
            LodDesiredField.CameraFieldInput shiftedCamera =
                    new LodDesiredField.CameraFieldInput(
                            40.0,
                            128.0,
                            8.0,
                            0.0,
                            0.0,
                            -1.0,
                            70.0f,
                            70.0f,
                            1440,
                            1.5f,
                            16,
                            HORIZON_RADIUS_CHUNKS,
                            false,
                            1.0f,
                            12.0f,
                            4,
                            OVERWORLD_MIN_SEC_Y,
                            OVERWORLD_MAX_SEC_Y,
                            false);
            controller.stepFrame(frame++, shiftedCamera, ColumnEmptyMaskView.EMPTY, dataSource);
            assertEquals(
                    incBefore + 1L,
                    controller.rootScanner().incrementalScans(),
                    "Small camera shift must use incremental rim scan instead of full 12,675-slot enumeration");
        }
    }

    @Test
    void primitiveLongObjectMapRemoveBatchRebuildsOnceAndPreservesSentinelAndSurvivors() {
        PrimitiveLongObjectMap<String> map = new PrimitiveLongObjectMap<>();
        map.put(Long.MIN_VALUE, "sentinel");
        for (int i = 0; i < 200; i++) {
            map.put(i * 17L + 3L, "v" + i);
        }
        assertEquals(201, map.size());

        // Batch includes sentinel, duplicates, non-existent keys, and 64 present keys.
        long[] batch = new long[72];
        int w = 0;
        batch[w++] = Long.MIN_VALUE;
        batch[w++] = Long.MIN_VALUE; // duplicate sentinel
        batch[w++] = 999_999L; // missing key
        for (int i = 0; i < 64; i++) {
            batch[w++] = (i * 2) * 17L + 3L;
        }
        batch[w++] = 3L; // duplicate of i=0

        int removed = map.removeBatch(batch, w);
        assertEquals(65, removed, "Must remove sentinel + 64 unique present keys exactly once");
        assertEquals(136, map.size());
        assertNull(map.get(Long.MIN_VALUE));
        for (int i = 0; i < 200; i++) {
            long k = i * 17L + 3L;
            if (i < 128 && (i & 1) == 0) {
                assertNull(map.get(k), "Evicted key " + k + " must be removed");
            } else {
                assertEquals("v" + i, map.get(k), "Surviving key " + k + " must remain intact");
            }
        }
        assertEquals(map.size(), map.values().size());

        // Removing all remaining keys clears the map cleanly.
        long[] allRemaining = map.keysSnapshot();
        assertEquals(136, map.removeBatch(allRemaining, allRemaining.length));
        assertTrue(map.isEmpty());
        assertEquals(0, map.values().size());
    }

    private static List<int[]> collectCirclePageCoords(int targetCount) {
        double horizonMetersSq = (HORIZON_RADIUS_CHUNKS * 16.0) * (HORIZON_RADIUS_CHUNKS * 16.0);
        List<int[]> coords = new ArrayList<>(targetCount + 256);
        for (int px = -34; px <= 34; px++) {
            for (int pz = -34; pz <= 34; pz++) {
                double distSq =
                        CutSetMaskSolver.nearestHorizBoxDistSq(
                                px * 256.0, pz * 256.0, 256.0, 8.0, 8.0);
                if (distSq <= horizonMetersSq) {
                    coords.add(new int[] {px, pz});
                }
            }
        }
        coords.sort((a, b) -> {
            double da =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            a[0] * 256.0, a[1] * 256.0, 256.0, 8.0, 8.0);
            double db =
                    CutSetMaskSolver.nearestHorizBoxDistSq(
                            b[0] * 256.0, b[1] * 256.0, 256.0, 8.0, 8.0);
            int cmp = Double.compare(da, db);
            if (cmp != 0) {
                return cmp;
            }
            cmp = Integer.compare(a[0], b[0]);
            return cmp != 0 ? cmp : Integer.compare(a[1], b[1]);
        });
        return List.copyOf(coords.subList(0, targetCount));
    }

    private static void awaitAsyncLoads(VclodRegionDiskCache diskCache)
            throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (diskCache.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
            Thread.sleep(2L);
        }
        assertFalse(
                diskCache.hasPendingAsyncLoads(),
                "Async super-node page loads must complete promptly");
    }

    /**
     * Pure {@code :voxelc-lod} disk-backed {@link PyramidDataSource} mirroring {@code
     * VclodPyramidDataSource}'s O(1) {@code mightHaveNonEmptyNy} short-circuit before {@code
     * isSuperNodePageLoaded}.
     */
    private static final class DiskBacked512cDataSource implements PyramidDataSource {
        private final VclodRegionDiskCache diskCache;
        private long revision = 1L;
        private long asyncLoadRequests;

        DiskBacked512cDataSource(VclodRegionDiskCache diskCache) {
            this.diskCache = diskCache;
        }

        void drainLoadEvents() {
            int loaded = diskCache.drainRecentlyLoadedSuperNodePages(_ -> {});
            if (loaded > 0) {
                revision++;
            }
        }

        long asyncLoadRequests() {
            return asyncLoadRequests;
        }

        @Override
        public boolean hasNodeData(long canonicalNodeKey, ResidencyTier tier) {
            long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(canonical);
            if (shift <= 0) {
                return false;
            }
            int px = PackedNodeKey.originSectionX(canonical) >> 4;
            int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
            int ny = PackedNodeKey.ny(canonical);
            if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, ny)) {
                return false;
            }
            VclodSuperNodePageCache.CachedSuperNodePage page =
                    diskCache.getCachedSuperNodePage(shift, px, pz);
            if (page == null) {
                if (diskCache.hasPyramidPage(shift, px, pz)
                        && diskCache.requestAsyncSuperNodePageLoad(shift, px, pz)) {
                    asyncLoadRequests++;
                }
                return false;
            }
            VclodV5Codec.PageNodeEntry entry = page.findEntry(canonical);
            return entry != null
                    && (entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0);
        }

        @Override
        public boolean hasNonEmptyTerrainInBounds(long canonicalNodeKey) {
            long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(canonical);
            if (shift <= 0) {
                return false;
            }
            int px = PackedNodeKey.originSectionX(canonical) >> 4;
            int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
            int ny = PackedNodeKey.ny(canonical);
            // O(1) air-layer short-circuit BEFORE checking isSuperNodePageLoaded or queuing async
            // disk reads!
            if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, ny)) {
                return false;
            }
            if (!diskCache.isSuperNodePageLoaded(shift, px, pz)) {
                if (diskCache.hasPyramidPage(shift, px, pz)) {
                    if (diskCache.requestAsyncSuperNodePageLoad(shift, px, pz)) {
                        asyncLoadRequests++;
                    }
                    return true;
                }
                return false;
            }
            VclodSuperNodePageCache.CachedSuperNodePage page =
                    diskCache.getCachedSuperNodePage(shift, px, pz);
            if (page == null) {
                return false;
            }
            VclodV5Codec.PageNodeEntry entry = page.findEntry(canonical);
            return entry != null
                    && (entry.packedVoxelQuads().length > 0 || entry.macroCards16().length > 0);
        }

        @Override
        public boolean isDataLoadPending(long canonicalNodeKey, ResidencyTier tier) {
            long canonical = PackedNodeKey.stripTier(canonicalNodeKey);
            int shift = PackedNodeKey.nodeShift(canonical);
            if (shift <= 0) {
                return false;
            }
            int px = PackedNodeKey.originSectionX(canonical) >> 4;
            int pz = PackedNodeKey.originSectionZ(canonical) >> 4;
            int ny = PackedNodeKey.ny(canonical);
            if (!diskCache.mightHaveNonEmptyNy(shift, px, pz, ny)) {
                return false;
            }
            if (!diskCache.isSuperNodePageLoaded(shift, px, pz)
                    && diskCache.hasPyramidPage(shift, px, pz)) {
                if (diskCache.requestAsyncSuperNodePageLoad(shift, px, pz)) {
                    asyncLoadRequests++;
                }
                return true;
            }
            return false;
        }

        @Override
        public int deltaXzU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public int deltaYU8(long canonicalNodeKey) {
            return 0;
        }

        @Override
        public int estimatedVoxelQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 1;
        }

        @Override
        public int estimatedGeneralQuads(long canonicalNodeKey, ResidencyTier tier) {
            return 0;
        }

        @Override
        public VclodV5Codec.PageNodeEntry cachedParentEntry(long canonicalParentKey) {
            return null;
        }

        @Override
        public long dataRevision() {
            return revision;
        }

        @Override
        public boolean hasAnyDataInPage(int pageX, int pageZ) {
            return diskCache.hasAnyDataInPage(pageX, pageZ);
        }

        @Override
        public long[] knownDataPageCoordsSnapshot() {
            return diskCache.knownHorizonPageCoordsSnapshot();
        }
    }
}
