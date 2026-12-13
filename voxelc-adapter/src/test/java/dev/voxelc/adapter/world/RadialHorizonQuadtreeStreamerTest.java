package dev.voxelc.adapter.world;

import dev.voxelc.core.arena.SectionUploadPayload;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.core.layout.PackedNodeKey;
import dev.voxelc.core.layout.QuadData;
import dev.voxelc.core.lod.MacroCard16;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
                if (cz < minCx || cz > maxCx) continue;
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
            VclodHorizonStreamer.LiveChunkLoadedPredicate liveAtOrigin = (cx, cz) -> cx == 0 && cz == 0;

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
}
