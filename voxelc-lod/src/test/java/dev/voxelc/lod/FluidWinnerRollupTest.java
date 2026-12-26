package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for fluid-winner tie-break and surface elevation parity across {@code L1 -> L2 ->
 * L3 -> L4} ({@code waterElevationStep == 0}, {@code <= 0.15 m}).
 */
final class FluidWinnerRollupTest {

    @Test
    void fluidWinnerRollupPreservesExposedWaterElevationWithin015mAcrossLod1ToLod4() {
        int grassGreen = 0xFF79C05A;
        int deepWaterArgb = 0xF43F76E4;

        // L1 grid (8x8x8, cellDim=2m): at cy=6 place 4 submerged riverbed solids;
        // at cy=7 place 1 exposed surface water cell (ox=0,oz=0) so submerged solid count (4) >
        // water (1).
        // Fluid-winner surface tie-break must promote exposed surface water above submerged
        // riverbed solids.
        MacroCellAggregator.MacroCellGridSoa l1Grid = new MacroCellAggregator.MacroCellGridSoa(512);
        l1Grid.reset(1, 8, 2);
        int l1WaterDrop4 =
                QuadData.packScaledTopDrop4(1, 2); // 0.112m drop from section top 64.0m => 63.888m
        double l1ExpectedWaterTop =
                64.0 - QuadData.macroTopDropMeters(1, false, l1WaterDrop4, true);

        for (int oz = 0; oz < 2; oz++) {
            for (int ox = 0; ox < 2; ox++) {
                int bedIdx = l1Grid.index(ox, 6, oz);
                l1Grid.setUniformMats(bedIdx, 12, 12, 0);
                l1Grid.setCellMetrics(
                        bedIdx,
                        MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID,
                        grassGreen,
                        grassGreen,
                        grassGreen,
                        3,
                        0,
                        0,
                        0,
                        1.0f,
                        1.0f,
                        0f,
                        0f,
                        1f,
                        1f,
                        1f,
                        1f,
                        0f);
                if (ox == 0 && oz == 0) {
                    int waterIdx = l1Grid.index(ox, 7, oz);
                    l1Grid.setUniformMats(waterIdx, 40, 40, 0x3F);
                    l1Grid.setCellMetrics(
                            waterIdx,
                            MacroCellAggregator.FLAG_SOLID
                                    | MacroCellAggregator.FLAG_FLUID
                                    | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID
                                    | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                                    | MacroCellAggregator.FLAG_FLUID_INSET,
                            deepWaterArgb,
                            deepWaterArgb,
                            deepWaterArgb,
                            1,
                            0,
                            l1WaterDrop4,
                            15,
                            1.0f,
                            1.0f,
                            0.74f,
                            0.72f,
                            1f,
                            1f,
                            1f,
                            1f,
                            0f);
                }
            }
        }

        MacroCellAggregator.MacroCellGridSoa l2Grid = new MacroCellAggregator.MacroCellGridSoa(512);
        l2Grid.reset(2, 8, 4);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                l1Grid, 2, l2Grid, 0, 0, 0, new boolean[512]);
        int l2Idx = l2Grid.index(0, 3, 0);
        assertTrue(
                l2Grid.isFluid(l2Idx),
                "Exposed surface water over submerged riverbed must win L1->L2 fluid tie-break");
        double l2Top = 64.0 - QuadData.macroTopDropMeters(2, false, l2Grid.topDrop4(l2Idx), true);
        assertTrue(
                Math.abs(l2Top - l1ExpectedWaterTop) <= 0.15,
                "L1->L2 water elevation delta must be <= 0.15m, got "
                        + Math.abs(l2Top - l1ExpectedWaterTop));

        MacroCellAggregator.MacroCellGridSoa l3Grid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        l3Grid.reset(3, 16, 8);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                l2Grid, 3, l3Grid, 0, 0, 0, new boolean[4096]);
        assertTrue(l3Grid.isFluid(l3Grid.index(0, 1, 0)), "L2->L3 water must stay fluid");

        MacroCellAggregator.MacroCellGridSoa l4Grid =
                new MacroCellAggregator.MacroCellGridSoa(4096);
        l4Grid.reset(4, 16, 16);
        PorterDuffPyramidRollup.rollupIntoParentSubGrid(
                l3Grid, 4, l4Grid, 0, 0, 0, new boolean[4096]);
        assertTrue(l4Grid.isFluid(l4Grid.index(0, 0, 0)), "L3->L4 water must stay fluid");

        // End-to-end VclodV5Codec.rollupLodLevel L1 -> L2 -> L3 -> L4 water elevation stability.
        int[] pal = {0xFFFFFFFF, deepWaterArgb};
        QuadData waterTop =
                new QuadData(
                        0,
                        7,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        1,
                        1,
                        1,
                        1,
                        true,
                        40,
                        true,
                        1,
                        false,
                        l1WaterDrop4);
        byte[] sidecar = VolumetricSidecar.extractFromLod1Grid(l1Grid, true, false);
        VclodV5Codec.PageNodeEntry l1Node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[] {waterTop.packWord0(), waterTop.packWord1()},
                        new int[0],
                        pal,
                        sidecar);

        VclodV5Codec.PageNodeEntry curr = l1Node;
        for (int lod = 2; lod <= 4; lod++) {
            List<VclodV5Codec.PageNodeEntry> next = VclodV5Codec.rollupLodLevel(List.of(curr), lod);
            assertEquals(1, next.size());
            curr = next.getFirst();
            double tierWaterTop = findMaxWaterUpY(curr, lod);
            assertTrue(
                    Math.abs(tierWaterTop - l1ExpectedWaterTop) <= 0.15,
                    "LOD "
                            + lod
                            + " water top ("
                            + tierWaterTop
                            + ") drifted > 0.15m from L1 ("
                            + l1ExpectedWaterTop
                            + ")");
        }
    }

    private static double findMaxWaterUpY(VclodV5Codec.PageNodeEntry entry, int lod) {
        double maxY = Double.NEGATIVE_INFINITY;
        int cellDim = 1 << lod;
        int originY = PackedNodeKey.originSectionY(entry.nodeKey()) * 16;
        int[] vq = entry.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.UP && q.centerOccluded()) {
                int yMaxCell = q.y();
                double cellTop =
                        originY
                                + (yMaxCell + 1) * (double) cellDim
                                - QuadData.macroTopDropMeters(
                                        lod, entry.fine1m(), q.topDrop4(), true);
                if (cellTop > maxY) {
                    maxY = cellTop;
                }
            }
        }
        return maxY;
    }
}
