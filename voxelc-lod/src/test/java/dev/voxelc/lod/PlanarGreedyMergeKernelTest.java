package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.meshing.PlanarGreedyMergeKernel;
import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L0 &amp; L2 contract tests for {@link PlanarGreedyMergeKernel}, {@link Stream1SoaBuilder}, {@link
 * MacroSectionMesher} {@code drop4 > 0} side-face {@code h = 1} guard, and zero Stream-1 quads at
 * {@code LOD >= 1}.
 */
final class PlanarGreedyMergeKernelTest {

    @Test
    void greedyMergeKernelProducesBitExactRectanglesAndRespectsNoVerticalMergeMask() {
        long[] grid = new long[16 * 16];
        // Row 0..1, Col 0..2 -> full 3x2 rect (no-vertical bit clear)
        long normalKey = 0x0000_0001_0000_0005L;
        for (int v = 0; v < 2; v++) {
            for (int u = 0; u < 3; u++) {
                grid[v * 16 + u] = normalKey;
            }
        }
        // Row 4..5, Col 0..2 -> drop4 = 2 in bits [31:28], must emit two h=1 rows (3x1, 3x1)!
        long dropMask = 0xFL << 28;
        long droppedKey = normalKey | (2L << 28);
        for (int v = 4; v < 6; v++) {
            for (int u = 0; u < 3; u++) {
                grid[v * 16 + u] = droppedKey;
            }
        }

        int[] rects = new int[16];
        int[] count = {0};
        PlanarGreedyMergeKernel.mergeLongGrid(
                grid,
                16,
                dropMask,
                (u, v, w, h, key) -> {
                    int i = count[0]++ * 4;
                    rects[i] = u;
                    rects[i + 1] = v;
                    rects[i + 2] = w;
                    rects[i + 3] = h;
                });

        assertEquals(3, count[0], "Dropped rows must never merge vertically");
        assertEquals(3, rects[2]);
        assertEquals(2, rects[3]);
        assertEquals(3, rects[6]);
        assertEquals(1, rects[7]);
        assertEquals(3, rects[10]);
        assertEquals(1, rects[11]);
    }

    @Test
    void macroSectionMesherEnforcesH1OnSideFacesWithDrop4AndZeroStream1AtLod1() {
        MacroVoxelDownsampler.MacroCell[] grid = new MacroVoxelDownsampler.MacroCell[4096];
        // Two stacked glass/water-like dropped cells along Y=0 and Y=1 at (4, 0..1, 4) -> drop4 = 4
        // on side faces!
        MacroVoxelDownsampler.MacroCell dropped =
                new MacroVoxelDownsampler.MacroCell(
                        true,
                        7,
                        7,
                        0xFF3366AA,
                        0xFF3366AA,
                        false,
                        false,
                        false,
                        3,
                        0,
                        1.0f,
                        1.0f,
                        0,
                        false,
                        false,
                        4,
                        true);
        grid[(0 << 8) | (4 << 4) | 4] = dropped;
        grid[(1 << 8) | (4 << 4) | 4] = dropped;

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.emitMacroQuads(1, grid);
        assertEquals(0, lod1.generalQuads().size(), "LOD >= 1 must emit 0 Stream-1 quads");

        int[] words = lod1.packedVoxelQuads();
        int sideCountWithHeightGt1 = 0;
        for (int i = 0; i < lod1.quadCount(); i++) {
            int w0 = words[i * 2];
            int w1 = words[i * 2 + 1];
            int dir = QuadData.unpackDirectionDir(w0);
            int drop = (w1 >>> QuadData.TOP_DROP4_SHIFT) & QuadData.TOP_DROP4_MASK;
            int h = ((w0 >>> 16) & 0xF) + 1;
            if ((dir == 0 || dir == 1 || dir == 4 || dir == 5) && drop > 0 && h > 1) {
                sideCountWithHeightGt1++;
            }
        }
        assertEquals(
                0,
                sideCountWithHeightGt1,
                "Macro side faces with drop4 > 0 must enforce strict h = 1 (no vertical merge)");
    }

    @Test
    void lod1OuterFluidBorderSuppressesHorizontalCurtainsWhilePreservingTopSurface() {
        MacroVoxelDownsampler.MacroCell[] grid = new MacroVoxelDownsampler.MacroCell[4096];
        MacroVoxelDownsampler.MacroCell water =
                new MacroVoxelDownsampler.MacroCell(
                        true,
                        9,
                        9,
                        0xFF2F55B0,
                        0xFF2F55B0,
                        true,
                        true,
                        false,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0,
                        true,
                        true,
                        0,
                        false);
        // Fill entire horizontal slice at y = 0 (16x16 macro water sheet spanning all outer chunk
        // borders).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                grid[(z << 4) | x] = water;
            }
        }
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.emitMacroQuads(1, grid);
        int horizontalSideQuads = 0;
        int topSurfaceQuads = 0;
        int[] words = lod1.packedVoxelQuads();
        for (int i = 0; i < lod1.quadCount(); i++) {
            int dir = QuadData.unpackDirectionDir(words[i * 2]);
            if (dir == 0 || dir == 1 || dir == 4 || dir == 5) {
                horizontalSideQuads++;
            } else if (dir == 2) {
                topSurfaceQuads++;
            }
        }
        assertEquals(
                0,
                horizontalSideQuads,
                "Unloaded outer horizontal water edges must not emit opaque underwater chunk-boundary curtains");
        assertTrue(topSurfaceQuads > 0, "Top water surface must remain intact");
    }

    @Test
    void stream1SoaBuilderStores20IntsPerQuadInExactStd430Order() {
        Stream1SoaBuilder soa = new Stream1SoaBuilder(8);
        soa.addQuad(
                1.0f,
                2.0f,
                3.0f,
                0x1234_5678,
                1.0f,
                0.0f,
                0.0f,
                0xAABB_CCDD,
                0.0f,
                0.0f,
                1.0f,
                0x0000_0F0E,
                0.25f,
                0.5f,
                0.1f,
                0.0f,
                0.0f,
                0.1f,
                11,
                22);
        assertEquals(1, soa.size());
        assertEquals(20, soa.quadWords().length / Math.max(1, soa.capacity()));
        assertEquals(Float.floatToRawIntBits(1.0f), soa.quadWords()[0]);
        assertEquals(0x1234_5678, soa.quadWords()[3]);
        assertEquals(11, soa.quadWords()[Stream1SoaBuilder.W_BAKED_SHADE]);
        assertEquals(22, soa.quadWords()[Stream1SoaBuilder.W_AUX_FLAGS]);
    }

    @Test
    @Tag("integration")
    void mergeLongGridAndSoaBuilderAllocateZeroBytesInSteadyState() {
        long[] grid = new long[16 * 16];
        PlanarGreedyMergeKernel.LongRectConsumer nop = (_, _, _, _, _) -> {};
        Stream1SoaBuilder soa = new Stream1SoaBuilder(64);
        AllocationAssertions.assertZeroAllocations(
                2_000,
                1_000,
                () -> {
                    for (int i = 0; i < 64; i++) {
                        grid[i] = 1L;
                    }
                    PlanarGreedyMergeKernel.mergeLongGrid(grid, 16, 0L, nop);
                    soa.clear();
                    soa.addQuad(
                            0f, 1f, 0f, 1, 1f, 0f, 0f, -1, 0f, 0f, 1f, 0xF00, 0f, 0f, 1f, 0f, 0f,
                            1f, 0, 0);
                },
                "PlanarGreedyMergeKernel+Stream1SoaBuilder");
        assertTrue(soa.size() == 1);
    }
}
