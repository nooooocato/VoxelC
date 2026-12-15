package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.storage.VclodPyramidDiskStore;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.core.arena.ArenaPoolId;
import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaBufferFactory;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.core.lod.ClipmapLodManager;
import dev.voxelc.core.lod.MacroCard16;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD contract tests for {@link RadialHorizonQuadtreeStreamer}:
 * <ol>
 *   <li>Coarse-first {@code LOD 4} full-horizon skeleton fill -> center-outward concentric
 *       {@code 4 -> 3 -> 2 -> 1} refinement with zero spatial overlap;</li>
 *   <li>360-degree view-independent retention (turning head unloads 0 tiles), smooth outer
 *       {@code 1 -> 2 -> 3 -> 4} coarsening with 32 m hysteresis, and symmetric circular unload;</li>
 *   <li>Strict zero-overlap / zero-Z-fighting invariant between live {@code LOD 0} sections and
 *       {@code nodeShift = 2..4} super-nodes.</li>
 * </ol>
 */
final class RadialHorizonQuadtreeStreamerTest {

    private static final int[] SAMPLE_QUADS = {
            (2 << 20) | (3 << 16) | (3 << 12),
            1 | (3 << QuadData.POROSITY_AO2_SHIFT)
    };
    private static final int[] SAMPLE_CARDS = {
            MacroCard16.packW0(4, 4, 4, 0, 0),
            MacroCard16.packW1(8, 8, 2, 1, true, false),
            MacroCard16.packW2(0xFFFFFF, 0xFF),
            MacroCard16.packW3(15, 0, 0, 0, 0, MacroCard16.PRIO_P1_FENCE_GRATE, 0, false, false, 1)
    };
    private static final int[] WHITE_PAL = {0xFFFFFFFF};

    private static void seedPyramidGrid(Path tempDir, String scopeId, int minPage, int maxPage) throws Exception {
        Path pyramidDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId)).resolve("pyramid_v5");
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            for (int pz = minPage; pz <= maxPage; pz++) {
                for (int px = minPage; px <= maxPage; px++) {
                    List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                    // Place 1 section in each 4x4 sub-tile (step=4) so all LOD 1..4 tiles are non-empty and fast.
                    for (int lz = 0; lz < 16; lz += 4) {
                        for (int lx = 0; lx < 16; lx += 4) {
                            int cx = (px << 4) + lx;
                            int cz = (pz << 4) + lz;
                            long nk = PackedNodeKey.fromSection(0, cx, 4, cz);
                            int[] cards = (lx == 0 && lz == 0) ? SAMPLE_CARDS : new int[0];
                            nodes.add(new VclodV5Codec.PageNodeEntry(
                                    nk, (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                                    (short) 64, (short) 79, SAMPLE_QUADS, cards, WHITE_PAL));
                        }
                    }
                    store.seedLod1PageAndRollupParents(px, pz, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
                }
            }
        }
    }

    private static void waitForAsyncLoads(VclodRegionDiskCache cache) {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (cache.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static Map<Long, Integer> collectChunkCoverageCounts(VmaRegionArena arena, int minCx, int maxCx, int minCz, int maxCz) {
        Map<Long, Integer> counts = new HashMap<>();
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        for (int i = 0; i < n; i++) {
            long nk = keys[i];
            int shift = PackedNodeKey.nodeShift(nk);
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            int span = 1 << shift;
            for (int dz = 0; dz < span; dz++) {
                int cz = oz + dz;
                if (cz < minCz || cz > maxCz) continue;
                for (int dx = 0; dx < span; dx++) {
                    int cx = ox + dx;
                    if (cx < minCx || cx > maxCx) continue;
                    // Only count populated test grid coordinates (multiple of 4) for 16m LOD 1 parity.
                    if ((cx & 3) == 0 && (cz & 3) == 0) {
                        long col = VclodRegionDiskCache.packRegionKey(cx, cz);
                        counts.merge(col, 1, Integer::sum);
                    }
                }
            }
        }
        return counts;
    }

    private static int countNodesAtShift(VmaRegionArena arena, int shift) {
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (PackedNodeKey.nodeShift(keys[i]) == shift) {
                count++;
            }
        }
        return count;
    }

    @Test
    void coarseFirstFillsEntireHorizonWithLod4BeforeRefiningCenterOutwardConcentricRings(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_radial_rings__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2); // 5x5 = 25 pages covering [-32..47] chunks

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();

            // Radii: R1=96m (6c), R2=192m (12c), R3=320m (20c), Rmax=60c
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 960.0f};
            long frame = 1L;

            // Phase A: first frames fill LOD 4 skeleton center-outward before outer pages refine to LOD 3/2/1.
            boolean sawFullLod4SkeletonBeforeOuterRefined = false;
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 4, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                int lod4Count = countNodesAtShift(arena, 4);
                int lod3Count = countNodesAtShift(arena, 3);
                if (lod4Count == 25 && lod3Count == 0) {
                    sawFullLod4SkeletonBeforeOuterRefined = true;
                    break;
                }
            }
            assertTrue(sawFullLod4SkeletonBeforeOuterRefined,
                    "Coarse-first Phase A must fill all 25 LOD 4 root pages before refining outer tiles");

            // Phase B: continue pumping to steady state -> concentric rings LOD 1 / 2 / 3 / 4!
            for (int step = 0; step < 60; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                if (swaps == 0 && !cache.hasPendingAsyncLoads() && step > 10) {
                    break;
                }
            }

            assertTrue(countNodesAtShift(arena, 0) > 0, "Center ring <= R1 must refine to LOD 1 (shift=0)");
            assertTrue(countNodesAtShift(arena, 2) > 0, "Ring 2 (R1..R2] must hold canonical LOD 2 (shift=2) super-nodes");
            assertTrue(countNodesAtShift(arena, 3) > 0, "Ring 3 (R2..R3] must hold canonical LOD 3 (shift=3) super-nodes");
            assertTrue(countNodesAtShift(arena, 4) > 0, "Outer ring > R3 must remain canonical LOD 4 (shift=4) super-nodes");
            assertTrue(arena.allocatedGeneralQuadSlots() > 0,
                    "LOD 1/2 refined nodes must preserve MacroCard16 Stream-1 proxies");

            // Zero spatial overlap invariant: every populated grid cell across all 25 pages is covered EXACTLY once!
            Map<Long, Integer> coverage = collectChunkCoverageCounts(arena, -32, 47, -32, 47);
            assertEquals(25 * 16, coverage.size(), "All 25x16 populated cells across 5x5 pages must be covered");
            for (Map.Entry<Long, Integer> e : coverage.entrySet()) {
                assertEquals(1, e.getValue(),
                        "Zero double-coverage / Z-fighting allowed at cell " + e.getKey());
            }
        }
    }

    @Test
    void stationaryUnloadsZeroTilesWhileMovingCoarsensSmoothlyAndUnloadsSymmetrically(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_radial_unload__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 512.0f};
            long frame = 1L;

            for (int step = 0; step < 50; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 32, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            int steadyResident = arena.residentCount();
            assertTrue(steadyResident > 0);
            int steadyLod1 = countNodesAtShift(arena, 0);
            assertTrue(steadyLod1 > 0);

            // Stationary / turning head (0 view-cone bias): zero swaps, zero evictions!
            int idleSwaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                    8.0, 8.0, 0, 32, 4, frame++, 16, 4L * 1024L * 1024L);
            assertEquals(0, idleSwaps, "Steady-state camera must perform 0 swaps and 0 evictions");
            assertEquals(steadyResident, arena.residentCount());

            // Move far east to chunk +40 (640 m): western pages (-2, *) exceed maxRadius(32) + 3 = 35 chunks
            // and must unload symmetrically; former center (0, 0) must coarsen smoothly back to LOD 3/4!
            for (int step = 0; step < 40; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        40.0 * 16.0, 8.0, 0, 32, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            // Verify page (-2, 0) [-32..-17] is completely unloaded (dist from +40 is 57 > 35).
            assertEquals(-1, arena.findNodeSlot(PackedNodeKey.fromSection(4, -32, 0, 0)));
            for (int i = 0; i < arena.activePrimaryCount(); i++) {
                int ox = PackedNodeKey.originSectionX(arena.activePrimaryNodeKeysArray()[i]);
                assertTrue(ox >= -16, "Pages with px <= -2 must be symmetrically unloaded, found ox=" + ox);
            }
            // Verify former center (0, 0) coarsened away from LOD 1 (distance 40c = 640m > R1 + 32m).
            assertEquals(-1, arena.findSectionSlot(0, 4, 0),
                    "Former center LOD 1 section at (0,4,0) must have coarsened back into super-node");
        }
    }

    @Test
    void liveLod0OverlapNeverZFightWithSuperNodesAndBlocksCoarseningOverLiveChunks(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_radial_lod0_guard__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, 0, 0); // Single page (0, 0) covering [0..15]

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            // Pre-upload live LOD 0 section at (0, 4, 0) BEFORE quadtree streamer pumps!
            byte[] quadBytes = new byte[8];
            ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(SAMPLE_QUADS[0]).putInt(SAMPLE_QUADS[1]);
            arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), 1L, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .build());
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(0, 4, 0)));

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 512.0f};
            long frame = 2L;
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveAtOrigin = (cx, cz) -> cx == 0 && cz == 0;

            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, liveAtOrigin,
                        8.0, 8.0, 4, 32, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                // Hard invariant on EVERY frame: NO shift > 0 super-node may cover chunk (0, 0)!
                int n = arena.activePrimaryCount();
                long[] keys = arena.activePrimaryNodeKeysArray();
                for (int i = 0; i < n; i++) {
                    long nk = keys[i];
                    int shift = PackedNodeKey.nodeShift(nk);
                    if (shift > 0) {
                        int ox = PackedNodeKey.originSectionX(nk);
                        int oz = PackedNodeKey.originSectionZ(nk);
                        int span = 1 << shift;
                        boolean overlapsOrigin = ox <= 0 && 0 < ox + span && oz <= 0 && 0 < oz + span;
                        assertFalse(overlapsOrigin,
                                "Super-node shift=" + shift + " must NEVER overlap live LOD 0 at (0,4,0)");
                    }
                }
                int slot0 = arena.findSectionSlot(0, 4, 0);
                assertTrue(slot0 >= 0 && arena.sectionLodAtSlot(slot0) == 0,
                        "Live LOD 0 section at (0,4,0) must never be overwritten by LOD 1");
            }
            // Sibling chunk (4, 4, 0) inside the same page must have been filled cleanly!
            assertTrue(arena.findSectionSlot(4, 4, 0) >= 0,
                    "Non-LOD-0 sibling chunks inside page (0,0) must still populate cleanly");

            // Even if camera moves past R1 + 32m, as long as liveChunkPredicate(0,0) is true,
            // the 4x4 tile containing (0,0) must NOT coarsen into a LOD 2 super-node over live LOD 0!
            for (int step = 0; step < 20; step++) {
                streamer.pump(arena, cache, radii, liveAtOrigin,
                        160.0, 8.0, 4, 32, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            int slot0After = arena.findSectionSlot(0, 4, 0);
            assertTrue(slot0After >= 0 && arena.sectionLodAtSlot(slot0After) == 0);
            assertEquals(-1, arena.findNodeSlot(PackedNodeKey.fromSection(2, 0, 4, 0)),
                    "LOD 2 super-node must never coarsen over a tile containing a live LOD 0 chunk");
        }
    }

    private static Set<Long> snapshotResidentNodeKeys(VmaRegionArena arena) {
        Set<Long> set = new HashSet<>();
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        for (int i = 0; i < n; i++) {
            set.add(keys[i]);
        }
        return set;
    }

    private static void assertExactSingleCoverage(VmaRegionArena arena, int minCx, int maxCx, int minCz, int maxCz,
                                                  int expectedCells, String context) {
        Map<Long, Integer> cov = collectChunkCoverageCounts(arena, minCx, maxCx, minCz, maxCz);
        assertEquals(expectedCells, cov.size(), context + ": missing cells (holes)");
        for (Map.Entry<Long, Integer> e : cov.entrySet()) {
            assertEquals(1, e.getValue(), context + ": double coverage / Z-fighting at cell " + e.getKey());
        }
        assertZeroCrossShiftXzOverlap(arena, context);
    }

    private static void assertZeroCrossShiftXzOverlap(VmaRegionArena arena, String context) {
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        Map<Long, Integer> seenShiftByChunk = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long nk = keys[i];
            int shift = PackedNodeKey.nodeShift(nk);
            int ox = PackedNodeKey.originSectionX(nk);
            int oz = PackedNodeKey.originSectionZ(nk);
            int span = 1 << shift;
            for (int dz = 0; dz < span; dz++) {
                for (int dx = 0; dx < span; dx++) {
                    long col = VclodRegionDiskCache.packRegionKey(ox + dx, oz + dz);
                    Integer prev = seenShiftByChunk.putIfAbsent(col, shift);
                    if (prev != null && prev != shift) {
                        throw new AssertionError(context + ": cross-LOD XZ spatial overlap / Z-fighting at chunk ("
                                + (ox + dx) + "," + (oz + dz) + ") between shift=" + prev + " and shift=" + shift);
                    }
                }
            }
        }
    }

    @Test
    void rapidSpyglassZoomTogglesRefineForwardConeAndRestoreCleanConcentricRingsOnRelease(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_radial_spyglass__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2); // 5x5 = 25 pages

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            FocalZoomConeScheduler zoom = new FocalZoomConeScheduler();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 960.0f};
            long frame = 1L;

            zoom.updateZoomView(8.0, 64.0, 8.0, 1.0f, 0.0f, 0.0f, null, 480, 1.428148f, 1.0f, 64.0);
            for (int step = 0; step < 160; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L, zoom);
                boolean queuedLoads = cache.hasPendingAsyncLoads();
                waitForAsyncLoads(cache);
                if (swaps == 0 && !queuedLoads && step > 10) {
                    break;
                }
            }
            Set<Long> baselineKeys = snapshotResidentNodeKeys(arena);
            int baselineLod4 = countNodesAtShift(arena, 4);
            assertTrue(baselineLod4 > 0, "Expected outer LOD 4 ring before zoom");
            assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Baseline concentric rings");
            // Off-axis corner page (-2, -2) should stay untouched at LOD 4 whenever looking straight +X!
            long offAxisCornerLod4 = PackedNodeKey.fromSection(4, -32, 4, -32);
            assertTrue(arena.findNodeSlot(offAxisCornerLod4) >= 0,
                    "Expected off-axis corner page (-2,-2) to start at LOD 4");

            float[][] dirs = {{1.0f, 0.0f}, {0.0f, -1.0f}, {1.0f, 0.0f}};
            boolean sawZoomRefinement = false;
            for (int cycle = 0; cycle < dirs.length; cycle++) {
                zoom.updateZoomView(8.0, 64.0, 8.0, dirs[cycle][0], 0.0f, dirs[cycle][1],
                        null, 480, 14.28148f, 10.0f, 64.0);
                for (int step = 0; step < (cycle == 2 ? 20 : 4); step++) {
                    streamer.pump(arena, cache, radii, (_, _) -> false,
                            8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L, zoom);
                    waitForAsyncLoads(cache);
                    assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Mid-zoom cycle " + cycle);
                }
                if (countNodesAtShift(arena, 4) < baselineLod4) {
                    sawZoomRefinement = true;
                }
                assertTrue(arena.findNodeSlot(offAxisCornerLod4) >= 0,
                        "Spyglass narrow cone must NEVER refine off-axis page (-2,-2) outside the target cone");
                zoom.updateZoomView(8.0, 64.0, 8.0, dirs[cycle][0], 0.0f, dirs[cycle][1],
                        null, 480, 1.428148f, 1.0f, 64.0, false,
                        FocalZoomConeScheduler.STAGE1_DEFAULT_CONE_COS_THRESHOLD);
                for (int step = 0; step < 2; step++) {
                    streamer.pump(arena, cache, radii, (_, _) -> false,
                            8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L, zoom);
                    waitForAsyncLoads(cache);
                    assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Mid-release cycle " + cycle);
                }
            }
            assertTrue(sawZoomRefinement, "Spyglass zoom must refine forward outer tiles through the quadtree");

            for (int step = 0; step < 160; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L, zoom);
                boolean queuedLoads = cache.hasPendingAsyncLoads();
                waitForAsyncLoads(cache);
                assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Post-zoom convergence step " + step);
                if (swaps == 0 && !queuedLoads && step > 10) {
                    break;
                }
            }
            assertEquals(baselineKeys, snapshotResidentNodeKeys(arena),
                    "Releasing Spyglass must restore exact original concentric rings with 0 orphaned patches");
        }
    }

    @Test
    void abruptWindowResizeRadiiOscillationRestoresCleanConcentricRingsWithoutFracture(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_radial_resize__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii480p = {64.0f, 96.0f, 192.0f, 320.0f, 960.0f};
            float[] radii1440p = {64.0f, 224.0f, 448.0f, 800.0f, 960.0f};
            long frame = 1L;

            for (int step = 0; step < 160; step++) {
                int swaps = streamer.pump(arena, cache, radii480p, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                boolean queuedLoads = cache.hasPendingAsyncLoads();
                waitForAsyncLoads(cache);
                if (swaps == 0 && !queuedLoads && step > 10) {
                    break;
                }
            }
            Set<Long> baseline480p = snapshotResidentNodeKeys(arena);
            assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Baseline 480p rings");

            for (int cycle = 0; cycle < 2; cycle++) {
                for (int step = 0; step < 6; step++) {
                    streamer.pump(arena, cache, radii1440p, (_, _) -> false,
                            8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                    waitForAsyncLoads(cache);
                    assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Resize up cycle " + cycle);
                }
                for (int step = 0; step < 3; step++) {
                    streamer.pump(arena, cache, radii480p, (_, _) -> false,
                            8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                    waitForAsyncLoads(cache);
                    assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Resize down partial cycle " + cycle);
                }
            }

            for (int step = 0; step < 160; step++) {
                int swaps = streamer.pump(arena, cache, radii480p, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                boolean queuedLoads = cache.hasPendingAsyncLoads();
                waitForAsyncLoads(cache);
                assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Settle 480p step " + step);
                if (swaps == 0 && !queuedLoads && step > 10) {
                    break;
                }
            }
            assertEquals(baseline480p, snapshotResidentNodeKeys(arena),
                    "Window resize back to 480p must converge to exact pristine concentric rings");
        }
    }

    @Test
    void externalArenaPressureEvictionSelfHealsWithoutPermanentHoles(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_radial_heal__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 960.0f};
            long frame = 1L;

            for (int step = 0; step < 60; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                if (swaps == 0 && !cache.hasPendingAsyncLoads() && step > 10) {
                    break;
                }
            }
            assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Pre-eviction baseline");

            long evictedLod4 = Long.MIN_VALUE;
            long evictedLod2 = Long.MIN_VALUE;
            int n = arena.activePrimaryCount();
            long[] keys = arena.activePrimaryNodeKeysArray();
            for (int i = 0; i < n; i++) {
                int sh = PackedNodeKey.nodeShift(keys[i]);
                if (sh == 4 && evictedLod4 == Long.MIN_VALUE) evictedLod4 = keys[i];
                if (sh == 2 && evictedLod2 == Long.MIN_VALUE) evictedLod2 = keys[i];
            }
            assertTrue(evictedLod4 != Long.MIN_VALUE && evictedLod2 != Long.MIN_VALUE);
            assertTrue(arena.evictNode(evictedLod4));
            assertTrue(arena.evictNode(evictedLod2));

            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 60, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, -32, 47, -32, 47, 25 * 16, "Post-eviction self-healed coverage");
        }
    }

    @Test
    void tierAPromotionRefreshesResidentTierBMacroCardTiles(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_radial_tiera__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, 0, 0);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        boolean[] promotedToTierA = {false};
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            cache.setMaterialUvLookup((matId, outUv4) -> {
                if (promotedToTierA[0]) {
                    outUv4[0] = 0.0f; outUv4[1] = 0.0f; outUv4[2] = 1.0f; outUv4[3] = 1.0f;
                } else {
                    outUv4[0] = 0.25f; outUv4[1] = 0.50f; outUv4[2] = 0.3125f; outUv4[3] = 0.5625f;
                }
                return true;
            });
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 128.0f, 256.0f, 384.0f, 960.0f};
            long frame = 1L;
            for (int step = 0; step < 40; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 24, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                if (swaps == 0 && !cache.hasPendingAsyncLoads() && step > 10) {
                    break;
                }
            }
            // Locate the resident LOD 1 section at (0, 4, 0) carrying SAMPLE_CARDS.
            int slotBefore = arena.findSectionSlot(0, 4, 0);
            assertTrue(slotBefore >= 0, "Expected resident LOD 1 section (0, 4, 0)");
            var metaBefore = arena.sectionMetaAtSlot(slotBefore);
            assertTrue(metaBefore.generalQuadCount() > 0, "Expected MacroCard16 GeneralQuad in LOD 1 section");
            ByteBuffer gqPool = backend.poolBuffer(ArenaPoolId.STATIC_GENERAL_QUAD);
            var qBefore = MacroCard16.readGeneralQuad(
                    gqPool, metaBefore.generalQuadOffset() * GeneralQuadLayout.BYTE_SIZE);
            assertEquals(0.25f, qBefore.uvOriginU(), 1e-6f, "Initial Tier-B card must use atlas sub-rect u0=0.25");

            // Promote materials to Tier-A and notify the streamer.
            promotedToTierA[0] = true;
            streamer.onTierAMaterialsPromoted();
            for (int step = 0; step < 10; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 24, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            int slotAfter = arena.findSectionSlot(0, 4, 0);
            assertTrue(slotAfter >= 0);
            var metaAfter = arena.sectionMetaAtSlot(slotAfter);
            assertTrue(metaAfter.generalQuadCount() > 0);
            var qAfter = MacroCard16.readGeneralQuad(
                    gqPool, metaAfter.generalQuadOffset() * GeneralQuadLayout.BYTE_SIZE);
            assertEquals(0.0f, qAfter.uvOriginU(), 1e-6f,
                    "After Tier-A promotion, resident LOD 1/2 MacroCard16 tiles must refresh to sprite-local u0=0.0");
            assertEquals(1.0f, qAfter.uvAxisUU(), 1e-6f,
                    "After Tier-A promotion, resident LOD 1/2 MacroCard16 tiles must refresh to sprite-local span 1.0");
        }
    }

    @Test
    void lod4PayloadSplitsAtomicallyOverFirstLod0ChunkWithZeroBlankFrames(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_radial_zero_hole__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, 0, 0);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 512.0f};
            long frame = 1L;

            // 1. Cold world join while camera is far enough (camRx=3) that LOD 1 region (0,0) stays cold on disk,
            //    yet page (0,0) is within horizon so LOD 4 payload populates first.
            for (int step = 0; step < 15; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        400.0, 400.0, 0, 40, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
                if (arena.findNodeSlot(PackedNodeKey.fromSection(4, 0, 4, 0)) >= 0) {
                    break;
                }
            }
            assertTrue(arena.findNodeSlot(PackedNodeKey.fromSection(4, 0, 4, 0)) >= 0,
                    "Expected initial LOD 4 payload covering page (0,0)");
            assertFalse(cache.isRegionLoadedInRam(0, 0),
                    "LOD 1 region (0,0) must still be cold on disk before LOD 0 arrives");

            // 2. First single LOD 0 section uploads at (0, 4, 0) while camera stands near spawn (8, 8).
            byte[] quadBytes = new byte[8];
            ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(SAMPLE_QUADS[0]).putInt(SAMPLE_QUADS[1]);
            arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), frame++, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .build());

            // 3. Pump streamer through cold LOD 1 load + atomic handover: surrounding sibling chunks in page (0,0)
            //    must NEVER drop to blank (0 coverage) on ANY intermediate frame!
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate liveAtOrigin = (cx, cz) -> cx == 0 && cz == 0;
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, liveAtOrigin,
                        8.0, 8.0, 4, 32, 4, frame++, 8, 4L * 1024L * 1024L);
                Map<Long, Integer> cov = collectChunkCoverageCounts(arena, 0, 15, 0, 15);
                for (int cz = 0; cz < 16; cz += 4) {
                    for (int cx = 0; cx < 16; cx += 4) {
                        int c = cov.getOrDefault(VclodRegionDiskCache.packRegionKey(cx, cz), 0);
                        assertTrue(c >= 1,
                                "Step " + step + ": chunk (" + cx + "," + cz
                                        + ") dropped to blank hole during LOD 4 -> LOD 1 payload handover!");
                    }
                }
                waitForAsyncLoads(cache);
            }
            // Once settled, zero super-node overlaps (0,0), (0,4,0) stays LOD 0, and exact 1x coverage holds.
            assertExactSingleCoverage(arena, 0, 15, 0, 15, 16, "Post-handover page (0,0)");
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(0, 4, 0)));

            // 4. Unloading live chunk (0,0) downgrades stale LOD 0 slot (0,4,0) cleanly to LOD 1!
            streamer.onLiveChunkUnloaded(0, 0);
            for (int step = 0; step < 10; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 4, 32, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            int downgradedSlot = arena.findSectionSlot(0, 4, 0);
            assertTrue(downgradedSlot >= 0, "Unloaded chunk (0,4,0) must stay covered by LOD 1");
            assertEquals(1, arena.sectionLodAtSlot(downgradedSlot),
                    "Unloaded live chunk (0,4,0) must downgrade from LOD 0 to LOD 1 without leaving stale LOD 0");
        }
    }

    private static VclodCodec.RegionEntry simpleLod1Entry(int cx, int sy, int cz) {
        return new VclodCodec.RegionEntry(
                PackedNodeKey.packLod0(cx, sy, cz),
                (byte) 1,
                SectionVisibilityBuilder.ALL_VISIBLE,
                (byte) 0xF0,
                SAMPLE_QUADS,
                WHITE_PAL);
    }

    @Test
    void partialPageGrowthAndDelayedLod1ArchiveHealsEmptyAndPartialResidentTiles(@TempDir Path tempDir)
            throws Exception {
        // Reproduces r.1.1.mca live-flight gap: page (0,0) initially has only quadrant (0,0) (chunks 0..7, 0..7)
        // plus 1 single column (8, 8) in quadrant (1,1). Tiles in quadrant (1,1) become EMPTY or partial RESIDENT_LOD1.
        // Later, delayed LANE_CODEC putEntry() + page flush populate all 256 columns -> streamer must heal ALL holes!
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            cache.putEntry(simpleLod1Entry(8, 4, 8), 1L); // single hanging column in tile (2,2)
            cache.flushAllSync();

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 512.0f, 1024.0f, 2048.0f, 4096.0f};
            long frame = 1L;
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        128.0, 128.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            // Quadrant (0,0) and hanging column (8,8) are resident, while (10,10) and (14,14) are currently empty holes.
            assertTrue(arena.findSectionSlot(2, 4, 2) >= 0);
            assertTrue(arena.findSectionSlot(8, 4, 8) >= 0);
            assertEquals(-1, arena.findSectionSlot(10, 4, 10));
            assertEquals(-1, arena.findSectionSlot(14, 4, 14));

            // 1) Delayed LANE_CODEC archive populates column (10,10) in RAM inside already-RESIDENT_LOD1 tile (2,2)!
            cache.putEntry(simpleLod1Entry(10, 4, 10), 2L);
            for (int step = 0; step < 10; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        128.0, 128.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertTrue(arena.findSectionSlot(10, 4, 10) >= 0,
                    "Delayed putEntry() into an already RESIDENT_LOD1 tile must reconcile and fill the missing column");

            // 2) Remaining columns of page (0,0) finish baking & flush to disk -> previously EMPTY tile (3,3) must revive!
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 16; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 3L);
                }
            }
            cache.flushAllSync();
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        128.0, 128.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 0, 15, 0, 15, 16, "Healed page (0,0) after partial -> full growth");
        }
    }

    @Test
    void partialSuperNodePageGrowthAtomicallyRefreshesResidentLod2Tiles(@TempDir Path tempDir) throws Exception {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            // Seed page (3,0) [cx=48..63, cz=0..15] with only its west half (cx=48..55), leaving east half empty.
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 48; cx < 56; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            cache.flushAllSync();

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            // Camera at (0,0) with R1=256m, R2=1500m -> page (3,0) at x=768..1024m settles at LOD 2 super-nodes!
            float[] radii = {64.0f, 256.0f, 1500.0f, 3000.0f, 4096.0f};
            long frame = 1L;
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            Map<Long, Integer> covBefore = collectChunkCoverageCounts(arena, 48, 63, 0, 15);
            assertTrue(covBefore.getOrDefault(VclodRegionDiskCache.packRegionKey(48, 4), 0) >= 1);
            assertEquals(0, covBefore.getOrDefault(VclodRegionDiskCache.packRegionKey(60, 12), 0));

            // Now complete the east half (cx=56..63) and flush -> previously EMPTY LOD 2 tiles must revive & populate!
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 56; cx < 64; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 2L);
                }
            }
            cache.flushAllSync();
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 48, 63, 0, 15, 16, "Page (3,0) LOD 2 after east-half growth");
        }
    }

    @Test
    void pureRamUnpersistedLod1RegionsStreamAndSurviveDelayedUnloadRescueWithoutPersistedPages(
            @TempDir Path tempDir) throws Exception {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            // Archive pure-RAM LOD 1 entries ONLY for region (0, 0) [cx=0..7, cz=0..7] excluding (0, 0)
            // (simulating chunk (0, 0) still live at LOD 0 and shed by LANE_CODEC). NEVER call flushAllSync()!
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    if (cx == 0 && cz == 0) {
                        continue;
                    }
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            assertFalse(cache.hasAnyKnownPyramidPages(),
                    "Test precondition: zero pyramid_v5 pages persisted to disk yet");
            assertTrue(cache.hasAnyKnownHorizonData(),
                    "Pure-RAM LOD 1 region must report known horizon data");
            assertEquals(1, cache.knownHorizonPageCoordsSnapshot().length,
                    "Pure-RAM region (0,0) must surface page (0,0) in knownHorizonPageCoordsSnapshot");

            // Install live LOD 0 section at (0, 4, 0)
            SectionUploadPayload lod0Origin = SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), 1L, _ -> true, _ -> 0)
                    .nodeShift(0).lodLevel(0)
                    .voxelQuads(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN), 1)
                    .build();
            arena.uploadSection(lod0Origin);

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 320.0f, 700.0f, 1200.0f, 2048.0f};
            boolean[] originLive = {true};
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate livePred =
                    (cx, cz) -> originLive[0] && cx == 0 && cz == 0;

            long frame = 2L;
            // First pump with tiny swap budget should report nearPendingWork == true before settling.
            streamer.pump(arena, cache, radii, livePred, 64.0, 64.0, 4, 32, 4, frame++, 1, 4L * 1024L * 1024L);
            assertTrue(streamer.hasNearPendingWork(),
                    "Unsettled pure-RAM near-ring tiles must report hasNearPendingWork == true");

            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, livePred, 64.0, 64.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
            }
            assertFalse(streamer.hasNearPendingWork(),
                    "Settled pure-RAM near-ring tiles must clear hasNearPendingWork");
            assertTrue(streamer.activeResidentTileCount() >= 4,
                    "Settled pure-RAM quadrant must report resident tiles");
            assertExactSingleCoverage(arena, 0, 7, 0, 7, 4, "Pure-RAM LOD 1 + live LOD 0 at origin");
            assertEquals(64, arena.residentCount(), "All 64 columns in pure-RAM region (0,0) must be resident");
            int originSlot = arena.findSectionSlot(0, 4, 0);
            assertTrue(originSlot >= 0 && arena.sectionLodAtSlot(originSlot) == 0,
                    "Live chunk (0,0) must remain at LOD 0");

            // Now simulate live chunk (0,0) unloading BEFORE async LANE_CODEC unload rescue finishes:
            // Existing LOD 0 slot must NOT be wiped to an empty flash hole while LOD 1 is still missing!
            originLive[0] = false;
            streamer.onLiveChunkUnloaded(0, 0);
            streamer.pump(arena, cache, radii, livePred, 64.0, 64.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
            int slotWhileRescuing = arena.findSectionSlot(0, 4, 0);
            assertTrue(slotWhileRescuing >= 0 && arena.sectionLodAtSlot(slotWhileRescuing) == 0,
                    "Unloaded chunk awaiting async LOD 1 rescue must keep LOD 0 placeholder with zero flash hole");

            // Async LANE_CODEC rescue completes and archives LOD 1 for (0,4,0) -> next pump swaps atomically to LOD 1!
            cache.putEntry(simpleLod1Entry(0, 4, 0), 2L);
            streamer.pump(arena, cache, radii, livePred, 64.0, 64.0, 4, 32, 4, frame++, 16, 4L * 1024L * 1024L);
            int slotAfterRescue = arena.findSectionSlot(0, 4, 0);
            assertTrue(slotAfterRescue >= 0 && arena.sectionLodAtSlot(slotAfterRescue) == 1,
                    "Once async unload rescue archives LOD 1, quadtree must atomically replace unloaded LOD 0 with LOD 1");
            assertExactSingleCoverage(arena, 0, 7, 0, 7, 4, "Pure-RAM LOD 1 after delayed unload rescue");
            assertEquals(64, arena.residentCount(), "All 64 columns must stay resident at LOD 1 after rescue");
        }
    }

    @Test
    void coarseningPartialBoundaryPagePreservesDirtyLod1AndClearsPhantomPersistedQuadrant(@TempDir Path tempDir)
            throws Exception {
        // 1) Pre-bake ONLY west half (cx=0..7, cz=0..15) of boundary page (0,0), leaving east half (cx=8..15) unbaked.
        try (VclodRegionDiskCache prebaker = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    prebaker.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            prebaker.flushAllSync();
        }

        // 2) Reopen cache: registerPyramidStoreRegions initially indexes page (0,0); once west quadrant loads
        //    (populating siblings), empty east quadrants (1,0) and (1,1) MUST clear BOTH knownRegionKeys AND
        //    knownPersistedRegionKeys so newly flown terrain there is NOT blocked by warm-page 60s flush throttle!
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            assertTrue(cache.hasPyramidPage(2, 0, 0), "Pre-baked west half creates partial on-disk LOD 2 page");
            cache.requestAsyncLod1RegionLoad(0, 0);
            waitForAsyncLoads(cache);
            assertFalse(cache.hasRegionData(1, 0), "Empty unbaked east quadrant must clear knownRegionKeys");
            assertFalse(cache.hasPersistedRegion(1, 0),
                    "Empty unbaked east quadrant must ALSO clear knownPersistedRegionKeys");

            // 3) Simulate fast flight across boundary into east quadrant (1,0) [cx=8..15, cz=0..7]:
            //    archive pure-RAM LOD 1 WITHOUT flushing to disk yet (on-disk LOD 2 page is still stale/west-only!).
            long t0 = 1_000_000_000L;
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 8; cx < 16; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), t0);
                }
            }
            assertTrue(cache.isRegionDirty(1, 0));

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 160.0f, 400.0f, 800.0f, 2048.0f};
            long frame = 1L;
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        192.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 8, 15, 0, 7, 4, "Newly flown east quadrant resident at LOD 1");

            // 4) Fly far past R_1 + 32 m (camX=480, camZ=64 -> dist to east quadrant is 224m > 192m) while east
            //    quadrant is STILL dirty in RAM and on-disk LOD 2 page is missing east quadrant:
            //    Coverage Conservation Invariant MUST preserve resident LOD 1 instead of wiping to EMPTY hole!
            for (int step = 0; step < 20; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        480.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 8, 15, 0, 7, 4,
                    "Dirty east quadrant MUST NOT be wiped to EMPTY during LOD 1 -> LOD 2 transition");

            // 5) Camera leaves RD+2: because knownPersistedRegionKeys was properly cleared, flushDueRegions
            //    flushes the newly flown east quadrant immediately (NOT stalled for 60s!) and rolls up LOD 2.
            cache.updateCameraBounds(40, 4, 8);
            int flushed = cache.flushDueRegions(t0 + 1_000_000_000L);
            assertTrue(flushed >= 1, "Unbaked boundary quadrant must flush immediately once outside RD+2");
            assertFalse(cache.isRegionDirty(1, 0));

            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        480.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 8, 15, 0, 7, 4,
                    "Once flushed & rolled up, east quadrant must seamlessly coarsen to LOD 2 with zero holes");
            assertTrue(countNodesAtShift(arena, 2) > 0, "East quadrant must coarsen to LOD 2 super-nodes after flush");
        }
    }

    @Test
    void pendingParentRollupFenceBlocksCoarseningIntoStaleSuperNodeUntilRollupCompletes(@TempDir Path tempDir)
            throws Exception {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            for (int cz = 0; cz < 16; cz++) {
                for (int cx = 0; cx < 16; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            cache.flushAllSync();
            assertFalse(cache.isPageRollupPending(0, 0),
                    "Completed flushAllSync must clear pendingParentRollupPages fence");

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 160.0f, 400.0f, 800.0f, 2048.0f};
            long frame = 1L;
            // Start at page center (128, 128) so all 16 tiles in page (0,0) are inside R_1=160m and refine to LOD 1.
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        128.0, 128.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 0, 15, 0, 15, 16, "Page (0,0) resident at LOD 1");
            assertEquals(0, countNodesAtShift(arena, 2), "All tiles inside R_1 must be LOD 1");

            // Simulate an incomplete LOD 2..4 parent rollup fence on page (0,0) and fly past R_1 + 32 m.
            cache.setPageRollupPendingForTest(0, 0, true);
            for (int step = 0; step < 20; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        512.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertEquals(0, countNodesAtShift(arena, 2),
                    "Pending parent rollup fence must block LOD 1 -> LOD 2 coarsening into stale super-nodes");
            assertExactSingleCoverage(arena, 0, 15, 0, 15, 16,
                    "Resident LOD 1 must remain intact while parent rollup is pending");

            // Clear fence once rollup completes -> coarsening proceeds cleanly to LOD 2/3 with zero holes!
            cache.setPageRollupPendingForTest(0, 0, false);
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        512.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 2) > 0 || countNodesAtShift(arena, 3) > 0,
                    "Clearing rollup fence must immediately allow clean super-node coarsening");
            assertExactSingleCoverage(arena, 0, 15, 0, 15, 16,
                    "Post-rollup coarsening must preserve 100% single coverage");
        }
    }

    @Test
    void velocityCorridorPrefetchesForwardPagesAndPrioritizesForwardUploadsWhileDisabledRemainsNeutral(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_vel_prefetch__minecraft:overworld";
        // Seed a symmetric 5-page horizontal strip along X: px = -2, -1, 0, +1, +2 (pz = 0).
        Path pyramidDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId)).resolve("pyramid_v5");
        int[] sampleQuads = {(2 << 20) | (3 << 16) | (3 << 12), 1};
        int[] pal = {0xFFFFFFFF};
        try (VclodPyramidDiskStore seedStore = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            for (int px = -2; px <= 2; px++) {
                List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                for (int dz = 0; dz < 16; dz += 4) {
                    for (int dx = 0; dx < 16; dx += 4) {
                        long nk = PackedNodeKey.fromSection(0, (px << 4) + dx, 4, dz);
                        nodes.add(new VclodV5Codec.PageNodeEntry(
                                nk, (byte) 1, (byte) 0, (byte) 0xF0, (short) 0x7FFF,
                                (short) 64, (short) 79, sampleQuads, new int[0], pal));
                    }
                }
                seedStore.seedLod1PageAndRollupParentsUnbounded(
                        px, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP, () -> false);
            }
        }

        // 1) Flying fast (+X at 300 b/s -> lookAhead = 450 m, reaching px=+2 at X=512..768 m) with lookAheadChunks = 48:
        //    RAM corridor prefetch must warm forward page (+2, 0) ahead of west page (-2, 0)!
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 160.0f, 320.0f, 640.0f, 1024.0f};
            // Restrict horizon radius to 16c (256m) so px=+2 (512..768m) is OUTSIDE GPU horizon
            // and can ONLY be warmed in RAM by velocity corridor prefetch!
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    128.0, 128.0, 4, 16, 4, 1L, 1, 4L * 1024L * 1024L, null,
                    1.0, 0.0, 300.0, 48);
            waitForAsyncLoads(cache);
            assertTrue(cache.isSuperNodePageLoaded(4, 2, 0),
                    "Forward corridor page (+2, 0) must be pre-warmed in RAM along +X flight vector");
            assertFalse(cache.isSuperNodePageLoaded(4, -2, 0),
                    "Behind-camera page (-2, 0) must NOT be prefetched when flying +X");
        }

        // 2) With lookAheadChunks = 0 (disabled) OR normal walking speed (6 b/s < 16 b/s),
        //    corridor prefetch must NOT warm out-of-horizon page (+2, 0).
        RecordingArenaPoolBackend backendOff = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backendOff, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 160.0f, 320.0f, 640.0f, 1024.0f};
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    128.0, 128.0, 4, 16, 4, 1L, 1, 4L * 1024L * 1024L, null,
                    1.0, 0.0, 300.0, 0);
            waitForAsyncLoads(cache);
            assertFalse(cache.isSuperNodePageLoaded(4, 2, 0),
                    "Disabling lookAheadChunks (0) must disable velocity corridor prefetch");

            streamer.pump(arena, cache, radii, (_, _) -> false,
                    128.0, 128.0, 4, 16, 4, 2L, 1, 4L * 1024L * 1024L, null,
                    1.0, 0.0, 6.0, 48);
            waitForAsyncLoads(cache);
            assertFalse(cache.isSuperNodePageLoaded(4, 2, 0),
                    "Normal walking speed (6 b/s < 16 b/s) must NOT trigger speculative corridor prefetch");
        }
    }

    @Test
    void coarseningPastR3NeverWipesUnrolledResidentQuadrantWhenSiblingQuadrantIsPersisted(@TempDir Path tempDir)
            throws Exception {
        // 1) Persist ONLY west quadrant (0,0) [cx=0..7, cz=0..7] -> page (0,0) has NON-EMPTY LOD 2/3/4 on disk!
        try (VclodRegionDiskCache prebaker = new VclodRegionDiskCache(tempDir)) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    prebaker.putEntry(simpleLod1Entry(cx, 4, cz), 1L);
                }
            }
            prebaker.flushAllSync();
        }

        // 2) Reopen, probe page (0,0) so unbaked east quadrant (1,0) clears knownPersistedRegionKeys,
        //    then archive newly flown pure-RAM LOD 1 in quadrant (1,0) [cx=8..15, cz=0..7].
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.requestAsyncLod1RegionLoad(0, 0);
            waitForAsyncLoads(cache);
            assertTrue(cache.hasPersistedRegion(0, 0));
            assertFalse(cache.hasPersistedRegion(1, 0), "Unbaked east quadrant must not claim disk persistence");

            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 8; cx < 16; cx++) {
                    cache.putEntry(simpleLod1Entry(cx, 4, cz), 100L);
                }
            }
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 160.0f, 320.0f, 480.0f, 2048.0f};
            long frame = 1L;
            // Refine both quadrants (0,0) and (1,0) inside R_1.
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        128.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 0, 15, 0, 7, 8, "Both west and east quadrants resident before flight");

            // 3) Fly backward WAY past R_3 + 32 m (camX=1100 m -> dist > 844 m > 512 m) while east quadrant (1,0)
            //    has NOT yet been rolled up to on-disk LOD 4!
            //    West quadrant (0,0) may coarsen to LOD 3, but page (0,0) MUST NOT collapse into stale LOD 4 and wipe (1,0)!
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        1100.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 0, 15, 0, 7, 8,
                    "Flying past R_3 must NEVER collapse into partial LOD 4 and wipe unrolled east quadrant");

            // 4) Flush & roll up east quadrant -> now page (0,0) cleanly coarsens to LOD 4 with 100% coverage!
            cache.flushAllSync();
            for (int step = 0; step < 30; step++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        1100.0, 64.0, 4, 96, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertExactSingleCoverage(arena, 0, 15, 0, 7, 8,
                    "After full rollup, page (0,0) must merge cleanly to LOD 4 with zero holes");
            assertTrue(countNodesAtShift(arena, 4) > 0, "Fully rolled-up page must converge to LOD 4 past R_3");
        }
    }

    @Test
    void distantUnloadedRootsNeverFreezeNearRingRefinementAndFastFlightPreservesSymmetricRings(
            @TempDir Path tempDir) throws Exception {
        String scopeId = "sp_stage1_no_freeze_sym__minecraft:overworld";
        // Seed inner 3x3 pages (-1..1, -1..1) PLUS 16 distant outer pages (px=4..7, pz=0..3) at 64..127 chunks.
        seedPyramidGrid(tempDir, scopeId, -1, 1);
        Path pyramidDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId)).resolve("pyramid_v5");
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            for (int pz = 0; pz <= 3; pz++) {
                for (int px = 4; px <= 7; px++) {
                    List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
                    long nk = PackedNodeKey.fromSection(0, px << 4, 4, pz << 4);
                    nodes.add(new VclodV5Codec.PageNodeEntry(
                            nk, (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                            (short) 64, (short) 79, SAMPLE_QUADS, new int[0], WHITE_PAL));
                    store.seedLod1PageAndRollupParents(px, pz, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
                }
            }
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 2048.0f};
            long frame = 1L;

            // Load and install ONLY inner 3x3 LOD 4 first; intentionally do NOT pump enough frames to finish
            // loading all 16 distant pages -> distant roots remain UNLOADED while Phase A queues or waits.
            // With fast flight vector (+X, 120 b/s, lookAhead=48c), near ring around (0,0) MUST still refine
            // instead of locking behind distant UNLOADED roots!
            for (int step = 0; step < 12; step++) {
                // Only drain async loads after step 3 to simulate cold slow distant I/O keeping distant roots UNLOADED
                // while inner 3x3 pages (already loaded after step 2) must be allowed to refine!
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        0.0, 0.0, 0, 140, 4, frame++, 8, 4L * 1024L * 1024L, null,
                        1.0, 0.0, 120.0, 48);
                if (step < 4) {
                    waitForAsyncLoads(cache);
                }
            }
            waitForAsyncLoads(cache);
            assertTrue(countNodesAtShift(arena, 0) > 0 || countNodesAtShift(arena, 2) > 0,
                    "Inner ring near camera must refine even while distant outer roots remain UNLOADED");

            // Continue to steady state under high-speed +X flight vector at origin (0,0):
            // East (+X) and West (-X) tiles at exact mirror coordinates (4*k vs -4*(k+1)) must remain completely symmetric!
            for (int step = 0; step < 60; step++) {
                int swaps = streamer.pump(arena, cache, radii, (_, _) -> false,
                        0.0, 0.0, 0, 140, 4, frame++, 16, 4L * 1024L * 1024L, null,
                        1.0, 0.0, 120.0, 48);
                waitForAsyncLoads(cache);
                if (swaps == 0 && !cache.hasPendingAsyncLoads() && step > 10) {
                    break;
                }
            }
            assertZeroCrossShiftXzOverlap(arena, "Steady-state symmetric horizon");
            for (int k = 0; k < 4; k++) {
                int westOx = -4 * (k + 1);
                int eastOx = 4 * k;
                int slotW = arena.findSectionSlot(westOx, 4, 0);
                int slotE = arena.findSectionSlot(eastOx, 4, 0);
                boolean lod1W = slotW >= 0 && arena.sectionLodAtSlot(slotW) == 1;
                boolean lod1E = slotE >= 0 && arena.sectionLodAtSlot(slotE) == 1;
                assertEquals(lod1W, lod1E,
                        "High-speed +X velocity must NOT distort concentric LOD rings between west=" + westOx + " and east=" + eastOx);
            }
        }
    }

    @Test
    void urgentLod0OverlapPreemptsPhaseAAndPhaseCInSinglePumpWithZeroOverlap(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_stage1_urgent_overlap__minecraft:overworld";
        // Seed 5x5 pages (-2..2, -2..2): 25 pages total.
        seedPyramidGrid(tempDir, scopeId, -2, 2);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 96.0f, 192.0f, 320.0f, 960.0f};
            long frame = 1L;

            // Install page (0,0) at LOD 4 AND warm its LOD 1..3 RAM caches, AND warm 4 outer Phase A pages (px=1,2)
            // so Phase A genuinely competes with urgent LOD 0 overlap when maxSwapsPerFrame=2!
            cache.requestAsyncSuperNodePageLoad(4, 0, 0);
            cache.requestAsyncSuperNodePageLoad(3, 0, 0);
            cache.requestAsyncSuperNodePageLoad(2, 0, 0);
            cache.requestAsyncLod1RegionLoad(0, 0);
            cache.requestAsyncSuperNodePageLoad(4, 1, 0);
            cache.requestAsyncSuperNodePageLoad(4, 2, 0);
            cache.requestAsyncSuperNodePageLoad(4, 0, 1);
            cache.requestAsyncSuperNodePageLoad(4, 1, 1);
            waitForAsyncLoads(cache);

            // Pump once centered near (0,0) with maxSwaps=1 so ONLY page (0,0) LOD 4 installs.
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    8.0, 8.0, 0, 60, 4, frame++, 1, 4L * 1024L * 1024L);
            waitForAsyncLoads(cache);
            assertTrue(arena.findNodeSlot(PackedNodeKey.fromSection(4, 0, 4, 0)) >= 0,
                    "Precondition: page (0,0) LOD 4 skeleton must be resident");

            // Now upload live LOD 0 at (0, 4, 0) inside page (0,0) while 24 outer Phase A pages are still UNLOADED!
            byte[] quadBytes = new byte[8];
            ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(SAMPLE_QUADS[0]).putInt(SAMPLE_QUADS[1]);
            arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), frame++, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(ByteBuffer.wrap(quadBytes).order(ByteOrder.LITTLE_ENDIAN), 1)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .build());

            // ONE pump with tight budget maxSwapsPerFrame=2 while outer Phase A roots compete:
            // Urgent LOD 0 overlap MUST preempt Phase A and split page (0,0) immediately with ZERO cross-LOD overlap!
            streamer.pump(arena, cache, radii, (cx, cz) -> cx == 0 && cz == 0,
                    8.0, 8.0, 4, 60, 4, frame++, 2, 4L * 1024L * 1024L);
            assertZeroCrossShiftXzOverlap(arena, "Urgent LOD 0 overlap single-pump preemption");
            assertEquals(-1, arena.findNodeSlot(PackedNodeKey.fromSection(4, 0, 4, 0)),
                    "Overlapping LOD 4 super-node must be retired on the very first pump");
        }
    }

    @Test
    void behindCameraRetentionEvictionOfLod0SurfaceTriggersImmediateLod1BackfillWithZeroHoles(@TempDir Path tempDir)
            throws Exception {
        seedPyramidGrid(tempDir, "ret_heal", -2, 2);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("ret_heal");
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            // Wire the exact production eviction callback: external evictions notify quadtree; SWAP_RETIRE ignored.
            AtomicInteger externalNotifies = new AtomicInteger();
            arena.setDetailedEvictionListener((sx, sy, sz, lod, reason) -> {
                if (reason != VmaRegionArena.EvictionReason.SWAP_RETIRE) {
                    externalNotifies.incrementAndGet();
                    streamer.onExternalSectionEvicted(sx, sz);
                }
            });

            // R1 = 448 m keeps all four seeded columns (0..12, farthest 4x4 tile center at x=224m => 416.7m from camX=-192m)
            // strictly inside the LOD 1 ring so Phase C never races to coarsen cx=12 into LOD 2 under slow/instrumented runs.
            float[] radii = {64.0f, 448.0f, 512.0f, 768.0f, 1024.0f};
            long frame = 1L;
            int[] seededXs = {0, 4, 8, 12};
            // Upload live LOD 0 surface sections at seeded columns (0,4,0), (4,4,0), (8,4,0), (12,4,0).
            for (int cx : seededXs) {
                arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(cx, 4, 0), frame, _ -> true, _ -> 0)
                        .voxelQuads(ByteBuffer.allocate(8), 1)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .lodLevel(0)
                        .build());
            }
            for (int tick = 0; tick < 45; tick++) {
                streamer.pump(arena, cache, radii, (cx, cz) -> (cx == 0 || cx == 4 || cx == 8 || cx == 12) && cz == 0,
                        8.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            for (int cx : seededXs) {
                int slot = arena.findSectionSlot(cx, 4, 0);
                assertTrue(slot >= 0 && arena.sectionLodAtSlot(slot) == 0,
                        "Expected live LOD 0 at (" + cx + ",4,0) before retention sweep");
            }

            // Simulate long forward flight: camera moves to cx = -12, seeded columns are behind camera (> maxLod0Dist=8)
            // and evictOutOfRetentionWithGrace sweeps those LOD 0 surface sections WITHOUT calling onLiveChunkUnloaded!
            int swept = arena.evictOutOfRetentionWithGrace(
                    96, 96, 96, 8, frame + 100L, 60L,
                    (sx, sy, sz) -> false,
                    (sx, sy, sz) -> Math.max(Math.abs(sx - (-12)), Math.abs(sz)));
            assertEquals(4, swept, "Retention sweep must evict the 4 behind-camera LOD 0 surface sections");
            assertTrue(externalNotifies.get() >= 4, "DetailedEvictionListener must notify quadtree on RETENTION_SWEEP");
            for (int cx : seededXs) {
                assertEquals(-1, arena.findSectionSlot(cx, 4, 0), "LOD 0 surface must be absent immediately after sweep");
            }

            // Immediate quadtree pumps must prioritize needsLod1Reconcile and backfill LOD 1 across all 4 columns!
            int firstPumpTransitions = streamer.pump(arena, cache, radii, (cx, cz) -> false,
                    -12 * 16.0, 8.0, 4, 48, 4, frame + 101L, 8, 4L * 1024L * 1024L);
            assertTrue(firstPumpTransitions > 0, "First pump after RETENTION_SWEEP must immediately backfill LOD 1");
            for (int tick = 0; tick < 4; tick++) {
                streamer.pump(arena, cache, radii, (cx, cz) -> false,
                        -12 * 16.0, 8.0, 4, 48, 4, frame + 102L + tick, 8, 4L * 1024L * 1024L);
            }
            for (int cx : seededXs) {
                int slot = arena.findSectionSlot(cx, 4, 0);
                int lod = slot >= 0 ? arena.sectionLodAtSlot(slot) : -1;
                assertTrue(slot >= 0 && lod == 1,
                        "Quadtree must immediately backfill LOD 1 at (" + cx + ",4,0) after RETENTION_SWEEP"
                                + " (slot=" + slot + ", lod=" + lod + ")");
            }
            assertZeroCrossShiftXzOverlap(arena, "Post-retention-sweep LOD 1 backfill");
        }
    }

    @Test
    void strippedLod12Stream1ProxiesProgressivelyRehydrateWhenGeneralPoolDropsBelowLowWater(@TempDir Path tempDir)
            throws Exception {
        seedPyramidGrid(tempDir, "rehydrate_s1", -1, 1);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("rehydrate_s1");
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();

            // R1 = 96 m (covers page (0,0) tile (0,0) at LOD 1), R2 = 320 m (covers surrounding pages at LOD 2).
            float[] radii = {32.0f, 96.0f, 320.0f, 512.0f, 768.0f};
            long frame = 1L;
            for (int tick = 0; tick < 50; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 48, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }

            int lod1Slot = arena.findSectionSlot(0, 4, 0);
            assertTrue(lod1Slot >= 0 && arena.sectionLodAtSlot(lod1Slot) == 1,
                    "Precondition: (0,4,0) must be resident at LOD 1");
            assertTrue(arena.sectionMetaAtSlot(lod1Slot).generalQuadCount() > 0,
                    "Precondition: (0,4,0) must carry Stream-1 MacroCard16 general quads");
            int initialLod12GenQuads = arena.lod12GeneralQuadCount();
            assertTrue(initialLod12GenQuads > 0, "Precondition: arena must have resident LOD 1..2 general quads");

            // Simulate 85% GENERAL_QUADS VRAM pressure stripping Stream-1 proxies in-place (Stream-0 preserved!).
            int stripped = arena.stripLodGeneralQuadsInPlace(
                    100_000, true, null, null, 0,
                    (_, _, _) -> false,
                    (_, _, _) -> 10);
            assertTrue(stripped >= 1, "Pressure strip must reclaim at least one LOD 1..2 Stream-1 section");
            assertTrue(arena.strippedStream1SectionCount() >= 1,
                    "O(1) strippedStream1SectionCount must reflect active stripped slots");
            assertTrue(arena.isStream1Stripped(lod1Slot), "(0,4,0) must be marked Stream-1 stripped");
            assertEquals(0, arena.sectionMetaAtSlot(lod1Slot).generalQuadCount(),
                    "Stream-1 general quads must be 0 after in-place strip");
            assertTrue(arena.sectionMetaAtSlot(lod1Slot).voxelQuadCount() > 0,
                    "Stream-0 terrain quads must stay 100% intact during Stream-1 strip");

            // Now GENERAL_QUADS pool utilization is well below 62% low-water -> quadtree must progressively rehydrate!
            assertTrue(arena.isStream1RehydrateEligible());
            for (int tick = 0; tick < 20 && arena.strippedStream1SectionCount() > 0; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        8.0, 8.0, 0, 48, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }

            assertEquals(0, arena.strippedStream1SectionCount(),
                    "Progressive rehydration must clear all stripped LOD 1..2 slots once pressure subsides");
            int restoredLod1Slot = arena.findSectionSlot(0, 4, 0);
            assertTrue(restoredLod1Slot >= 0 && arena.sectionLodAtSlot(restoredLod1Slot) == 1);
            assertFalse(arena.isStream1Stripped(restoredLod1Slot));
            assertTrue(arena.sectionMetaAtSlot(restoredLod1Slot).generalQuadCount() > 0,
                    "Rehydrated (0,4,0) must restore its Stream-1 vegetation proxies");
            assertTrue(arena.lod12GeneralQuadCount() >= initialLod12GenQuads,
                    "All stripped LOD 1..2 Stream-1 proxies must be restored");
        }
    }

    @Test
    void residentLod1SectionsNeverExceedAuditorRingOuterBound(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_radial_ring_bounds__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2); // [-32..47] chunks = [-512..768] meters

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {128.0f, 342.0f, 684.0f, 1368.0f, 2048.0f};
            double maxLod1Dist = radii[1] + ClipmapLodManager.HYSTERESIS_BLOCKS + 16.0;
            long frame = 1L;

            // Phase 1: static spawn at (0.5, 0.5)
            for (int tick = 0; tick < 60; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        0.5, 0.5, 0, 80, 4, frame++, 32, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertLod1WithinOuterBound(arena, 0.5, 0.5, maxLod1Dist, "static origin");

            // Phase 2: step outward & back to exercise both refine (2->1) and coarsen (1->2) bounds
            double[] camXs = {16.5, 48.5, 96.5, 144.5, 96.5, 0.5};
            for (double camX : camXs) {
                for (int tick = 0; tick < 30; tick++) {
                    streamer.pump(arena, cache, radii, (_, _) -> false,
                            camX, 0.5, (int) Math.floor(camX / 16.0), 80, 4, frame++, 32, 4L * 1024L * 1024L);
                    waitForAsyncLoads(cache);
                }
                assertLod1WithinOuterBound(arena, camX, 0.5, maxLod1Dist, "camX=" + camX);
            }
        }
    }

    private static void assertLod1WithinOuterBound(
            VmaRegionArena arena, double camX, double camZ, double maxLod1Dist, String ctx) {
        int checked = 0;
        int n = arena.activePrimaryCount();
        long[] keys = arena.activePrimaryNodeKeysArray();
        for (int i = 0; i < n; i++) {
            long nk = keys[i];
            int slot = arena.findNodeSlot(nk);
            if (slot < 0 || arena.sectionLodAtSlot(slot) != 1) {
                continue;
            }
            checked++;
            int sx = PackedNodeKey.originSectionX(nk);
            int sz = PackedNodeKey.originSectionZ(nk);
            double dist = Math.hypot((sx * 16.0 + 8.0) - camX, (sz * 16.0 + 8.0) - camZ);
            assertTrue(dist <= maxLod1Dist,
                    ctx + ": LOD 1 section (" + sx + "," + sz + ") at dist=" + dist
                            + "m exceeds LodIntegrityAuditor outerBound=" + maxLod1Dist + "m");
        }
        assertTrue(checked > 0, ctx + ": expected active LOD 1 sections");
    }

    @Test
    void hasNearPendingWorkRemainsTrueWhileOverdueLod1TilesAwaitCoarsen(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_radial_coarsen_pending__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, -2, 2);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {128.0f, 342.0f, 684.0f, 1368.0f, 2048.0f};
            double maxLod1Dist = radii[1] + ClipmapLodManager.HYSTERESIS_BLOCKS + 16.0;
            long frame = 1L;

            for (int tick = 0; tick < 60; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        0.5, 0.5, 0, 80, 4, frame++, 32, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertFalse(streamer.hasNearPendingWork(), "Settled origin must clear hasNearPendingWork");

            // Teleport 200 m away and pump ONCE with tight maxSwapsPerFrame=2 so Phase C still has overdue LOD 1 tiles.
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    200.5, 0.5, 12, 80, 4, frame++, 2, 4L * 1024L * 1024L);
            waitForAsyncLoads(cache);
            assertTrue(streamer.hasNearPendingWork(),
                    "Overdue outer LOD 1 tiles awaiting Phase C coarsening must keep hasNearPendingWork == true");

            for (int tick = 0; tick < 60 && streamer.hasNearPendingWork(); tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        200.5, 0.5, 12, 80, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertFalse(streamer.hasNearPendingWork(), "Settled Phase C must clear hasNearPendingWork");
            assertLod1WithinOuterBound(arena, 200.5, 0.5, maxLod1Dist, "post-coarsen settle");
        }
    }

    @Test
    void phase05RetiresOverlappingSuperNodeAloneWhenHorizonPausedAndSiblingSwapFailsCapacity(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_phase05_paused_retire__minecraft:overworld";
        seedPyramidGrid(tempDir, scopeId, 0, 0);

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        // 100 section slots -> usable non-coarsen slots = 98 (>= 85 trips horizonAdmissionPaused).
        var cfg = new VmaBufferFactory.ArenaCapacityConfig(65_536, 4_096, 100, 100, 100);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {128.0f, 128.0f, 256.0f, 384.0f, 1024.0f};
            long frame = 1L;

            // Pump from 700 m away (> R3 = 384 m) so page (0,0) keeps its LOD 4 super-node cleanly without overlapping LOD 0.
            for (int tick = 0; tick < 12; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        700.5, 0.5, 0, 80, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 4) > 0, "Page (0,0) must have resident LOD 4 super-node");

            // Saturate remaining normal section slots (up to 98% reserve boundary) with in-frustum LOD 0 chunks
            // including (0,4,0) overlapping page (0,0) -> trips isHorizonAdmissionPaused() AND forces sibling
            // hole-punch swaps to hit FAILED_CAPACITY!
            ByteBuffer q16 = ByteBuffer.allocate(QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            var lod0 = arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(0, 4, 0), frame, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(q16.duplicate(), 1).build());
            assertTrue(lod0 != null);
            for (int idx = 1; idx < 97; idx++) {
                int sx = 100 + idx;
                arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(sx, 4, 0), frame, _ -> true, _ -> 0)
                        .lodLevel(0)
                        .voxelQuads(q16.duplicate(), 1).build());
            }
            assertTrue(arena.isHorizonAdmissionPaused(), "Arena must be at >= 85% horizon admission pause");

            // Single Phase 0.5 pump with sibling installs blocked by capacity MUST STILL retire overlapping super-node!
            frame++;
            for (int t = 0; t < 4; t++) {
                streamer.pump(arena, cache, radii, (cx, cz) -> cx == 0 && cz == 0,
                        8.0, 8.0, 2, 64, 4, frame++, 8, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertZeroCrossShiftXzOverlap(arena, "Phase 0.5 at >=85% VRAM with FAILED_CAPACITY sibling install");
            assertTrue(arena.containsSection(0, 4, 0), "Live LOD 0 section must remain intact");
        }
    }

    @Test
    void phaseCUsesTwoStepOutOfFrustumCoarsenDrainingWhenFragmentedSlabFails(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_phasec_coarsen_draining__minecraft:overworld";
        // Seed page (0,0) with 4 LOD 1 children of 32 quads each (= 128 contiguous quads) and 1 LOD 2 parent
        // of 112 quads: strictly net-reducing (1 < 4 slots, 112 < 128 quads), yet exceeds the 96 remaining free quads!
        int[] quads32 = new int[32 * 2];
        int[] quads112 = new int[112 * 2];
        for (int i = 0; i < quads112.length; i += 2) {
            int qidx = i / 2;
            quads112[i] = ((qidx & 7) << 12) | ((qidx >>> 3) << 6) | 1;
            quads112[i + 1] = 1;
            if (i < quads32.length) {
                quads32[i] = quads112[i];
                quads32[i + 1] = 1;
            }
        }
        Path pyramidDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId)).resolve("pyramid_v5");
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            List<VclodV5Codec.PageNodeEntry> lod1Nodes = new ArrayList<>();
            for (int lz = 0; lz < 4; lz++) {
                lod1Nodes.add(new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, lz, 4, 0), (byte) 1, (byte) 0, (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE, (short) 64, (short) 79,
                        quads32, new int[0], WHITE_PAL));
            }
            store.writeLod1OnlyUnbounded(0, 0, lod1Nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            store.writePage(2, 0, 0, 0, 0, List.of(new VclodV5Codec.PageNodeEntry(
                    PackedNodeKey.fromSection(2, 0, 4, 0), (byte) 2, (byte) 0, (byte) 0xF0,
                    SectionVisibilityBuilder.ALL_VISIBLE, (short) 64, (short) 127,
                    quads112, new int[0], WHITE_PAL)), VclodCodec.IDENTITY_KEY_LOOKUP);
            store.writePage(3, 0, 0, 0, 0, List.of(new VclodV5Codec.PageNodeEntry(
                    PackedNodeKey.fromSection(3, 0, 0, 0), (byte) 3, (byte) 0, (byte) 0xF0,
                    SectionVisibilityBuilder.ALL_VISIBLE, (short) 0, (short) 127,
                    SAMPLE_QUADS, new int[0], WHITE_PAL)), VclodCodec.IDENTITY_KEY_LOOKUP);
            store.writePage(4, 0, 0, 0, 0, List.of(new VclodV5Codec.PageNodeEntry(
                    PackedNodeKey.fromSection(4, 0, 0, 0), (byte) 4, (byte) 0, (byte) 0xF0,
                    SectionVisibilityBuilder.ALL_VISIBLE, (short) 0, (short) 255,
                    SAMPLE_QUADS, new int[0], WHITE_PAL)), VclodCodec.IDENTITY_KEY_LOOKUP);
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        var cfg = new VmaBufferFactory.ArenaCapacityConfig(4_096, 2_048, 2_048, 2_048, 2_048);
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, cfg)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            streamer.setTileInFrustumPredicate(_ -> false);
            float[] radii = {128.0f, 128.0f, 768.0f, 960.0f, 1280.0f};
            long frame = 1L;

            for (int tick = 0; tick < 30; tick++) {
                arena.drainDeferredFrees(frame);
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        32.5, 32.5, 0, 80, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            cache.requestAsyncSuperNodePageLoad(2, 0, 0);
            waitForAsyncLoads(cache);
            frame += 5L;
            arena.drainDeferredFrees(frame);
            int lod1CountBefore = countLodSectionsAtLod(arena, 1);
            assertEquals(4, lod1CountBefore, "Must have 4 contiguous 32-quad LOD 1 children before pressure");

            // Saturate usable 98% VOXEL_QUADS with 16-quad fillers, leaving only the 96 remaining free quads (< 112-quad parent!).
            int idx = 0;
            ByteBuffer q16 = ByteBuffer.allocate(16 * QuadData.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
            while (arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(500 + idx, 4, 0), frame, _ -> true, _ -> 0)
                    .lodLevel(0)
                    .voxelQuads(q16.duplicate(), 16).build()) != null) {
                idx++;
            }

            // Teleport far (> R1 + hysteresis) -> 1-step commitNodeSwap(96 quads) hits FAILED_CAPACITY ->
            // Step 1 of COARSEN_DRAINING retires all 4 LOD 1 children at `frame`.
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    600.5, 0.5, 0, 80, 4, frame, 16, 4L * 1024L * 1024L);
            waitForAsyncLoads(cache);
            assertEquals(0, countLodSectionsAtLod(arena, 1),
                    "COARSEN_DRAINING Step 1 must retire fragmented LOD 1 children immediately at frame F; pool="
                            + arena.poolUtilizationSummary() + " lod2=" + countNodesAtShift(arena, 2)
                            + " nearPending=" + streamer.hasNearPendingWork() + " fillers=" + idx);
            assertEquals(0, countNodesAtShift(arena, 2),
                    "LOD 2 parent must wait for N+3 drain before installing");

            // Advance F+1, F+2 (N+3 drain pending): parent must remain deferred cleanly.
            arena.drainDeferredFrees(frame + 1L);
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    600.5, 0.5, 0, 80, 4, frame + 1L, 16, 4L * 1024L * 1024L);
            assertEquals(0, countNodesAtShift(arena, 2), "Parent must remain deferred at F+1");

            arena.drainDeferredFrees(frame + 2L);
            streamer.pump(arena, cache, radii, (_, _) -> false,
                    600.5, 0.5, 0, 80, 4, frame + 2L, 16, 4L * 1024L * 1024L);
            assertEquals(0, countNodesAtShift(arena, 2), "Parent must remain deferred at F+2");

            // Advance F+3: N+3 frees coalesce cleanly -> Step 2 installs 96-quad parent super-node!
            for (int t = 3; t < 12; t++) {
                long f = frame + t;
                arena.drainDeferredFrees(f);
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        600.5, 0.5, 0, 80, 4, f, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 2) > 0,
                    "After N+3 COARSEN_DRAINING, 96-quad LOD 2 parent must install cleanly with zero deadlock");
        }
    }

    @Test
    void stalePartialSuperNodePageTriggersAsyncRollupRepairAndEliminatesOverdueLod1Deadlock(@TempDir Path tempDir)
            throws Exception {
        String scopeId = "sp_stale_l2__minecraft_overworld";
        Path pyramidDir = tempDir.resolve(scopeId).resolve("pyramid_v5");
        List<VclodV5Codec.PageNodeEntry> westNodes = List.of(new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.packLod0(0, 4, 0),
                (byte) 1, (byte) 0xFF, (byte) 0xF0, (short) 0x3F,
                (short) 64, (short) 79,
                SAMPLE_QUADS, new int[0], WHITE_PAL));
        List<VclodV5Codec.PageNodeEntry> eastNodes = List.of(new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.packLod0(8, 4, 0),
                (byte) 1, (byte) 0xFF, (byte) 0xF0, (short) 0x3F,
                (short) 64, (short) 79,
                SAMPLE_QUADS, new int[0], WHITE_PAL));
        try (VclodPyramidDiskStore disk = new VclodPyramidDiskStore(
                pyramidDir, 256 * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            disk.writeLod1QuadrantUnbounded(0, 0, westNodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            disk.writeLod1QuadrantUnbounded(1, 0, eastNodes, VclodCodec.IDENTITY_KEY_LOOKUP);
            // Roll up ONLY west quadrant into LOD 2..4 after east write -> simulates compacted stale cache.
            disk.rollupParentsFromLod1Unbounded(0, 0, westNodes, VclodCodec.IDENTITY_KEY_LOOKUP, () -> false);
        }

        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope(scopeId);
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {128.0f, 128.0f, 768.0f, 960.0f, 1280.0f};
            long frame = 1L;

            for (int tick = 0; tick < 20; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        160.0, 32.0, 4, 80, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertTrue(countLodSectionsAtLod(arena, 1) > 0, "East quadrant must load into RESIDENT_LOD1 near camera");

            for (int tick = 0; tick < 40; tick++) {
                streamer.pump(arena, cache, radii, (_, _) -> false,
                        600.0, 600.0, 4, 80, 4, frame++, 16, 4L * 1024L * 1024L);
                long deadline = System.nanoTime() + 3_000_000_000L;
                while ((cache.hasPendingAsyncLoads() || cache.isPageRollupPending(0, 0))
                        && System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            }
            assertEquals(0, countLodSectionsAtLod(arena, 1),
                    "Async parent-rollup repair must unblock coarsening of stale-supernode RESIDENT_LOD1 tiles"
                            + " (rollupPending=" + cache.isPageRollupPending(0, 0)
                            + ", lod2Nodes=" + countNodesAtShift(arena, 2)
                            + ", hasPending=" + streamer.hasNearPendingWork() + ")");
            assertTrue(countNodesAtShift(arena, 2) > 0,
                    "Repaired LOD 2 super-node must replace retired LOD 1 sections cleanly");
            assertFalse(streamer.hasNearPendingWork(),
                    "Repaired horizon must report zero overdue LOD 1 holes");
        }
    }

    @Test
    void unloadedStaleLod0BeyondRenderDistanceIsReconciledWithoutUnloadCallback(@TempDir Path tempDir)
            throws Exception {
        seedPyramidGrid(tempDir, "stale_lod0_teleport", -1, 1);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("stale_lod0_teleport");
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {128.0f, 320.0f, 700.0f, 1200.0f, 2048.0f};
            long frame = 1L;
            boolean[] chunk12Live = {true};
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate livePred =
                    (cx, cz) -> chunk12Live[0] && cx == 12 && cz == 0;

            arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(12, 4, 0), frame, _ -> true, _ -> 0)
                    .voxelQuads(ByteBuffer.allocate(8), 1)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .lodLevel(0)
                    .build());
            arena.uploadSection(SectionUploadPayload.builder(
                            new VmaRegionArena.SectionKey(12, 5, 0), frame, _ -> true, _ -> 0)
                    .voxelQuads(ByteBuffer.allocate(8), 1)
                    .generalQuads(ByteBuffer.allocate(0), 0)
                    .lodLevel(0)
                    .build());

            for (int tick = 0; tick < 25; tick++) {
                streamer.pump(arena, cache, radii, livePred,
                        192.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertEquals(0, arena.sectionLodAtSlot(arena.findSectionSlot(12, 4, 0)));

            // Simulate teleport away: live chunk unloads WITHOUT calling onLiveChunkUnloaded().
            chunk12Live[0] = false;
            for (int tick = 0; tick < 40; tick++) {
                streamer.pump(arena, cache, radii, livePred,
                        -192.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            assertEquals(0, countLodSectionsAtLod(arena, 0),
                    "Unloaded stale LOD 0 sections beyond RD+2 must reconcile/retire cleanly without orphaned slots");
            assertFalse(streamer.hasNearPendingWork(),
                    "Reconciled horizon must report zero pending near tiles");
        }
    }

    @Test
    void dirtyPartialLod1ArrivalDoesNotShatterUnreplacedUnloadedLod0Sections(@TempDir Path tempDir) {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 8192, 512)) {
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64f, 160f, 320f, 640f, 1280f};
            boolean[] chunkLive = {true};
            RadialHorizonQuadtreeStreamer.LiveChunkLoadedPredicate livePred =
                    (cx, cz) -> cx == 5 && cz == 0 && chunkLive[0];
            long frame = 1L;

            // Upload two vertical LOD 0 sections (sy=4 terrain, sy=5 canopy) for chunk (5, 0).
            for (int sy : new int[]{4, 5}) {
                arena.uploadSection(SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(5, sy, 0), frame, _ -> true, _ -> 0)
                        .voxelQuads(ByteBuffer.allocate(8), 1)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .lodLevel(0)
                        .build());
            }
            // Fast-flight unload: ONLY sy=5 arrived in dirty RAM diskCache while sy=4 is still in LANE_CODEC!
            cache.putEntry(new VclodCodec.RegionEntry(
                    PackedNodeKey.packLod0(5, 5, 0), (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE,
                    (byte) 0xF0, SAMPLE_QUADS, WHITE_PAL), 1_000L);
            for (int tick = 0; tick < 8; tick++) {
                streamer.pump(arena, cache, radii, livePred,
                        0.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
            }

            // Chunk (5, 0) unloads at cheb = 5 (= liveRdChunks + 1 < liveRdChunks + 3).
            chunkLive[0] = false;
            streamer.onLiveChunkUnloaded(5, 0);
            for (int tick = 0; tick < 8; tick++) {
                streamer.pump(arena, cache, radii, livePred,
                        0.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
            }
            int slot5 = arena.findSectionSlot(5, 5, 0);
            int slot4 = arena.findSectionSlot(5, 4, 0);
            assertTrue(slot5 >= 0 && arena.sectionLodAtSlot(slot5) == 1,
                    "Arrived sy=5 must upgrade cleanly to LOD 1");
            assertTrue(slot4 >= 0 && arena.sectionLodAtSlot(slot4) == 0,
                    "In-flight sy=4 must retain its LOD 0 slot while region is dirty instead of shattering into a hole");
            int noopSwaps = streamer.pump(arena, cache, radii, livePred,
                    0.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
            assertEquals(0, noopSwaps,
                    "Preserving an un-replaced unloaded LOD 0 slot in a dirty region must not emit phantom GPU transitions");

            // Once sy=4 finishes LANE_CODEC archival, it seamlessly upgrades to LOD 1 with zero gap.
            cache.putEntry(new VclodCodec.RegionEntry(
                    PackedNodeKey.packLod0(5, 4, 0), (byte) 1, SectionVisibilityBuilder.ALL_VISIBLE,
                    (byte) 0xF0, SAMPLE_QUADS, WHITE_PAL), 2_000L);
            for (int tick = 0; tick < 8; tick++) {
                streamer.pump(arena, cache, radii, livePred,
                        0.0, 8.0, 4, 48, 4, frame++, 16, 4L * 1024L * 1024L);
            }
            int slot4After = arena.findSectionSlot(5, 4, 0);
            assertTrue(slot4After >= 0 && arena.sectionLodAtSlot(slot4After) == 1,
                    "Once sy=4 arrives in diskCache, it must seamlessly replace its LOD 0 slot with LOD 1");
        }
    }

    @Test
    void fastFlightRefinesApproachingConcentricRingsEvenWhilePhaseAInstallsNewSkeletons(@TempDir Path tempDir)
            throws Exception {
        seedPyramidGrid(tempDir, "fast_flight_rings", -2, 3);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("fast_flight_rings");
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 192.0f, 384.0f, 700.0f, 1280.0f};
            long frame = 1L;
            // Warm initial position so pages around (0, 0) are cached in RAM.
            for (int i = 0; i < 12; i++) {
                streamer.pump(arena, cache, radii, null, 8.0, 8.0, 4, 64, 4, frame++, 16, 4L * 1024L * 1024L);
                waitForAsyncLoads(cache);
            }
            // Preload page super-nodes so flight ticks test pure scheduling without disk I/O wait.
            for (int pz = -2; pz <= 3; pz++) {
                for (int px = -2; px <= 3; px++) {
                    for (int lod = 2; lod <= 4; lod++) {
                        cache.loadSuperNodePageSync(lod, px, pz);
                    }
                }
            }
            // Advance camera at 90 m/s (+Z) across 6 frames while new far LOD 4 roots enter the horizon.
            double camZ = 8.0;
            for (int step = 0; step < 6; step++) {
                camZ += 32.0;
                streamer.pump(arena, cache, radii, null,
                        8.0, camZ, 4, 64, 4, frame++, 16, 4L * 1024L * 1024L,
                        null, 0.0, 1.0, 90.0, 32);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 2) > 0 && countNodesAtShift(arena, 3) > 0,
                    "Fast flight must continuously refine approaching LOD 2/3 concentric rings without waiting to stop"
                            + " (lod2=" + countNodesAtShift(arena, 2) + ", lod3=" + countNodesAtShift(arena, 3) + ")");
        }
    }

    @Test
    void zeroStagingBudgetStillQueuesAsyncLoadsAndProgressesPhaseBConcentricRefinement(@TempDir Path tempDir)
            throws Exception {
        seedPyramidGrid(tempDir, "zero_staging_phase_b", -1, 1);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("zero_staging_phase_b");
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 192.0f, 384.0f, 700.0f, 1280.0f};
            long frame = 1L;
            // Pump with maxStagingBytesPerFrame == 0L (simulating peak LOD 0 staging pressure).
            // Phase A and Phase B must still queue async disk loads and commit at least 1 refinement per frame.
            for (int tick = 0; tick < 24; tick++) {
                streamer.pump(arena, cache, radii, null,
                        8.0, 8.0, 4, 48, 4, frame++, 16, 0L,
                        null, 0.0, 1.0, 90.0, 32);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 2) > 0 || countNodesAtShift(arena, 3) > 0,
                    "Zero staging budget must not deadlock Phase A/B async loads or first concentric refinement"
                            + " (lod2=" + countNodesAtShift(arena, 2) + ", lod3=" + countNodesAtShift(arena, 3) + ")");
        }
    }

    @Test
    void adaptiveOverloadHonorsExplicitConcentricBacklogEvenAtZeroVelocity(@TempDir Path tempDir) throws Exception {
        seedPyramidGrid(tempDir, "adaptive_post_brake_backlog", -2, 2);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache cache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            cache.switchWorldScope("adaptive_post_brake_backlog");
            for (int pz = -2; pz <= 2; pz++) {
                for (int px = -2; px <= 2; px++) {
                    for (int lod = 2; lod <= 4; lod++) {
                        cache.loadSuperNodePageSync(lod, px, pz);
                    }
                }
            }
            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {64.0f, 192.0f, 384.0f, 700.0f, 1280.0f};
            long frame = 1L;
            // Pump with speed == 0.0 (post-braking) but concentricBacklogActive == true -> must refine concentric rings immediately!
            for (int step = 0; step < 6; step++) {
                streamer.pump(arena, cache, radii, null,
                        8.0, 8.0, 4, 64, 4, frame++, 16, 4L * 1024L * 1024L,
                        null, 0.0, 0.0, 0.0, 0,
                        800_000L, 32, true);
                waitForAsyncLoads(cache);
            }
            assertTrue(countNodesAtShift(arena, 2) > 0 || countNodesAtShift(arena, 3) > 0,
                    "Adaptive overload with concentricBacklogActive=true must refine concentric rings at 0 m/s");
        }
    }

    private static int countLodSectionsAtLod(VmaRegionArena arena, int lod) {
        int count = 0;
        for (int s = 0; s < arena.activeSectionSlotBound(); s++) {
            if (arena.residentAtSlot(s) != null && arena.sectionLodAtSlot(s) == lod) {
                count++;
            }
        }
        return count;
    }
}
