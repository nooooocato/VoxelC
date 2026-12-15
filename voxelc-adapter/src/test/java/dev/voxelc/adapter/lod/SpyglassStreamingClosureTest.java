package dev.voxelc.adapter.lod;

import dev.voxelc.adapter.storage.VclodPyramidDiskStore;
import dev.voxelc.adapter.storage.VclodRegionDiskCache;
import dev.voxelc.core.arena.VmaRegionArena;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.core.lod.QuadtreeCutSetSolver;
import dev.voxelc.core.lod.QuadtreeTileNode;
import dev.voxelc.core.lod.VclodCodec;
import dev.voxelc.core.lod.VclodV5Codec;
import dev.voxelc.core.streaming.FocalZoomConeScheduler;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD contract tests for Track U3.1 Task 5.3 streaming closure:
 * <ol>
 *   <li>{@code VclodAsyncIoWorker} {@code BAND_URGENT} zero-alloc {@code staleCheck} drops queued
 *       Spyglass reads at {@code 120 deg/s} pan ({@code 0} unnecessary disk loads);</li>
 *   <li>Exact {@code tile.residentSlotCount} across odd/even {@code sy} sections (&amp; 0x7L),
 *       {@code tryInstallSuperNodeLeaf}, and {@code reconcileSubtreeLiveness};</li>
 *   <li>Accurate {@code QuadtreeCutSetSolver.countZoomBoostedSubtree} accounting.</li>
 * </ol>
 */
final class SpyglassStreamingClosureTest {

    private static final int[] SAMPLE_QUADS = {
            (2 << 20) | (3 << 16) | (3 << 12),
            1 | (3 << QuadData.POROSITY_AO2_SHIFT)
    };
    private static final int[] WHITE_PAL = {0xFFFFFFFF};

    private static void seedPageWithOddAndEvenSections(Path tempDir, String scopeId, int px, int pz) throws Exception {
        Path pyramidDir = tempDir.resolve(VclodRegionDiskCache.sanitizeScopeId(scopeId)).resolve("pyramid_v5");
        try (VclodPyramidDiskStore store = new VclodPyramidDiskStore(
                pyramidDir, 256L * 1024L, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0L)) {
            List<VclodV5Codec.PageNodeEntry> nodes = new ArrayList<>();
            for (int lz = 0; lz < 16; lz += 4) {
                for (int lx = 0; lx < 16; lx += 4) {
                    int cx = (px << 4) + lx;
                    int cz = (pz << 4) + lz;
                    // Seed BOTH sy=4 (even) and sy=5 (odd) to verify packedPosLod & 0x7L counts every section!
                    nodes.add(new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.fromSection(0, cx, 4, cz),
                            (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                            (short) 64, (short) 79, SAMPLE_QUADS, new int[0], WHITE_PAL));
                    nodes.add(new VclodV5Codec.PageNodeEntry(
                            PackedNodeKey.fromSection(0, cx, 5, cz),
                            (byte) 1, (byte) 0, (byte) 0xF0, SectionVisibilityBuilder.ALL_VISIBLE,
                            (short) 80, (short) 95, SAMPLE_QUADS, new int[0], WHITE_PAL));
                }
            }
            store.seedLod1PageAndRollupParents(px, pz, 0, 0, nodes, VclodCodec.IDENTITY_KEY_LOOKUP);
        }
    }

    private static void waitForAsyncLoads(VclodRegionDiskCache cache) {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (cache.hasPendingAsyncLoads() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    @Test
    void bandUrgentSpyglassStaleCheckPreventsDiskReadsDuring120DegPan(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_spyglass_stale__minecraft:overworld";
        seedPageWithOddAndEvenSections(tempDir, scopeId, 0, -4);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena ignored = new VmaRegionArena(backend, 65_536, 4096)) {
            diskCache.switchWorldScope(scopeId);
            diskCache.updateCameraBounds(0, 0, 12);

            // Fast 120 deg/s pan active -> Spyglass read requests MUST be rejected before queueing (0 disk reads!).
            diskCache.updateSpyglassReadGate(false, true);
            assertFalse(diskCache.requestAsyncSuperNodePageLoadSpyglass(2, 0, -4),
                    "Spyglass super-node read during 120 deg/s pan must not queue");
            assertFalse(diskCache.requestAsyncLod1RegionLoadSpyglass(0, -8),
                    "Spyglass LOD 1 read during 120 deg/s pan must not queue");
            waitForAsyncLoads(diskCache);
            assertFalse(diskCache.isSuperNodePageLoaded(2, 0, -4),
                    "120 deg/s pan must yield 0 loaded Spyglass pages");

            // While steady: Spyglass read succeeds on BAND_URGENT!
            diskCache.updateSpyglassReadGate(true, false);
            assertTrue(diskCache.requestAsyncSuperNodePageLoadSpyglass(2, 0, -4));
            waitForAsyncLoads(diskCache);
            assertTrue(diskCache.isSuperNodePageLoaded(2, 0, -4));
        }
    }

    @Test
    void countsExactResidentSlotsIncludingOddSySectionsAndSubtreeZoomBudget(@TempDir Path tempDir) throws Exception {
        String scopeId = "sp_slot_count__minecraft:overworld";
        seedPageWithOddAndEvenSections(tempDir, scopeId, 0, 0);
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        try (VclodRegionDiskCache diskCache = new VclodRegionDiskCache(tempDir);
             VmaRegionArena arena = new VmaRegionArena(backend, 65_536, 4096)) {
            diskCache.switchWorldScope(scopeId);
            diskCache.updateCameraBounds(0, 0, 12);

            FocalZoomConeScheduler zoom = new FocalZoomConeScheduler();
            double stage1Cos = FocalZoomConeScheduler.targetConeCosForProjM11(14.28148f, 16.0 / 9.0);
            double stage2Cos = FocalZoomConeScheduler.crosshairConeCosForProjM11(14.28148f, 16.0 / 9.0);
            zoom.updateZoomView(0.0, 64.0, -32.0, 0.0f, 0.0f, 1.0f, null,
                    1440, 14.28148f, 10.0f, 32.0, true, true, stage1Cos, stage2Cos);

            RadialHorizonQuadtreeStreamer streamer = new RadialHorizonQuadtreeStreamer();
            float[] radii = {32.0f, 192.0f, 320.0f, 512.0f, 768.0f};

            long frame = 1L;
            for (int i = 0; i < 40; i++) {
                waitForAsyncLoads(diskCache);
                streamer.pump(
                        arena, diskCache, radii, (cx, cz) -> false,
                        0.0, -32.0, 2, 16, 4,
                        frame++, 64, 16L * 1024L * 1024L, zoom);
            }

            QuadtreeTileNode root = streamer.activeRootForTest(0, 0);
            List<QuadtreeTileNode> leaves = new ArrayList<>();
            collectLeaves(root, leaves);
            QuadtreeTileNode lod1Leaf = leaves.stream()
                    .filter(t -> t.state == QuadtreeTileNode.TileState.RESIDENT_LOD1)
                    .findFirst()
                    .orElseThrow();
            // 1 chunk column (step=4) * 2 vertical sections (sy=4 even AND sy=5 odd) = EXACTLY 2 slots!
            assertEquals(2, lod1Leaf.residentSlotCount,
                    "RESIDENT_LOD1 must count BOTH even (sy=4) and odd (sy=5) vertical sections via & 0x7L");
            lod1Leaf.zoomBoosted = true;
            assertEquals(2, QuadtreeCutSetSolver.countZoomBoostedSubtree(lod1Leaf));
        }
    }

    private static void collectLeaves(QuadtreeTileNode node, List<QuadtreeTileNode> out) {
        if (node == null) {
            return;
        }
        if (node.state == QuadtreeTileNode.TileState.SPLIT && node.children != null) {
            for (QuadtreeTileNode c : node.children) {
                collectLeaves(c, out);
            }
        } else {
            out.add(node);
        }
    }
}
