package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-first TDD regression tests for L1..L4 exterior waterfall/cascade continuity and
 * anti-truncation against adjacent cliff rock, while preserving buried-aquifer and flat-shoreline
 * solid stability.
 */
final class FluidWaterfallContinuityRegressionTest {

    private static final int STONE = 1;
    private static final int WATER = 2;
    private static final int DIRT = 3;

    private static final int MAT_STONE = 10;
    private static final int MAT_WATER = 11;
    private static final int MAT_DIRT = 12;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        long solid =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.SOIL_SUPPORT.mask();
        b.set(
                STONE,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE},
                0,
                0,
                0xFF808080,
                0f,
                0f,
                -1L);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.74f,
                new int[] {MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER},
                0x3F,
                0,
                0xB5B8B8B8,
                0f,
                0f,
                -1L);
        b.set(
                DIRT,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_DIRT, MAT_DIRT, MAT_DIRT, MAT_DIRT, MAT_DIRT, MAT_DIRT},
                0,
                0,
                0xFF866043,
                0f,
                0f,
                -1L);
        return b.build();
    }

    private static int countWaterQuadsOnDir(
            int[] packedQuads, int quadCount, QuadDirection targetDir) {
        int count = 0;
        for (int i = 0; i < quadCount; i++) {
            QuadData q = QuadData.unpack(packedQuads[i * 2], packedQuads[i * 2 + 1]);
            if (q.materialId() == MAT_WATER && q.direction() == targetDir) {
                count++;
            }
        }
        return count;
    }

    @Test
    void verticalCliffWaterfallHuggingStoneSurvivesLod1WithAboveHasFluid() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);

        // Cell (mx=3, my=3, mz=3) covers x=6..7, y=6..7, z=6..7:
        // x=0..6 is vertical cliff stone; x=7, z=6 is a 1-block-wide falling water column
        // (y=0..16),
        // with open AIR at x=8..15 -> water has stone right behind it (4 stone vs 2 water in cell)
        // AND aboveHasFluid=true.
        for (int y = -1; y <= 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x <= 6; x++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
            haloStates[VoxelSectionSnapshot.index(7, y, 6)] = WATER;
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloStates,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int cellIdx = grid.index(3, 3, 3);
        assertTrue(
                grid.isFluid(cellIdx),
                "1-block vertical cliff waterfall exposed to exterior air must win over behind-wall cliff stone even when aboveHasFluid=true");

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        assertTrue(
                countWaterQuadsOnDir(lod1.packedVoxelQuads(), lod1.quadCount(), QuadDirection.EAST)
                        > 0,
                "LOD 1 cliff waterfall must emit +X exterior water quad facing open air");
    }

    @Test
    void cascadingWaterfallLipEmergingFromTallerCliffSurvivesAtWaterElevation() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);

        // Cell (mx=3, my=3, mz=3) covers x=6..7, y=6..7, z=6..7:
        // x=0..6 is cliff stone up to y=10 (maxSolidY=1 inside cell);
        // x=7, y=6, z=6..7 is water emerging from the cliff face (fluid.maxY=0) with air at y=7 and
        // air at x=8.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x <= 6; x++) {
                for (int y = 0; y <= 10; y++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
        }
        haloStates[VoxelSectionSnapshot.index(7, 6, 6)] = WATER;
        haloStates[VoxelSectionSnapshot.index(7, 6, 7)] = WATER;

        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloStates,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int cellIdx = grid.index(3, 3, 3);
        assertTrue(
                grid.isFluid(cellIdx),
                "Exterior waterfall lip emerging from cliff must survive instead of shrinking inside rock");
        assertEquals(
                QuadData.packScaledTopDrop4(1, 2),
                grid.topDrop4(cellIdx),
                "Cascading waterfall lip at ly=0 must preserve its real water topDrop4 (not inflate to cliff maxSolidY=1)");
    }

    @Test
    void cliffWaterfallSurvivesEndToEndRollupFromLod1ToLod2AndLod3() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);

        // Realistic amplified mountain cliff: x=0..6 stone, x=7 vertical waterfall (z=6..7,
        // y=-1..16), x=8..15 open air.
        for (int y = -1; y <= 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x <= 6; x++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = STONE;
                }
            }
            haloStates[VoxelSectionSnapshot.index(7, y, 6)] = WATER;
            haloStates[VoxelSectionSnapshot.index(7, y, 7)] = WATER;
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloStates,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        assertTrue(
                countWaterQuadsOnDir(lod1.packedVoxelQuads(), lod1.quadCount(), QuadDirection.EAST)
                        > 0,
                "LOD 1 must emit +X waterfall quads");

        VclodV5Codec.PageNodeEntry l1Entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        lod1.uniformLight(),
                        lod1.visibilityMask(),
                        (short) 64,
                        (short) 79,
                        lod1.packedVoxelQuads(),
                        lod1.macroCards16(),
                        Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount()),
                        lod1.volumetricSidecar(),
                        false);

        List<VclodV5Codec.PageNodeEntry> l2List = VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
        assertEquals(1, l2List.size());
        VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
        assertTrue(
                countWaterQuadsOnDir(
                                l2.packedVoxelQuads(),
                                l2.packedVoxelQuads().length / 2,
                                QuadDirection.EAST)
                        > 0,
                "LOD 2 rollup must preserve exterior +X cliff waterfall instead of truncating into stone");

        List<VclodV5Codec.PageNodeEntry> l3List = VclodV5Codec.rollupLodLevel(l2List, 3);
        assertEquals(1, l3List.size());
        VclodV5Codec.PageNodeEntry l3 = l3List.getFirst();
        assertTrue(
                countWaterQuadsOnDir(
                                l3.packedVoxelQuads(),
                                l3.packedVoxelQuads().length / 2,
                                QuadDirection.EAST)
                        > 0,
                "LOD 3 rollup must preserve exterior +X cliff waterfall instead of truncating into stone");
    }

    @Test
    void buriedUndergroundAquiferAndFlatShorelineBankRemainSolid() {
        BlockStateDescriptorTable desc = descriptors();

        // 1. Buried underground aquifer inside solid stone: zero horizontal air exposure -> MUST
        // stay SOLID.
        int[] buriedHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(buriedHalo, STONE);
        buriedHalo[VoxelSectionSnapshot.index(7, 6, 6)] = WATER;
        buriedHalo[VoxelSectionSnapshot.index(7, 7, 6)] = WATER;
        VoxelSectionSnapshot buriedSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        1,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        buriedHalo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroCellAggregator.MacroCellGridSoa buriedGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        buriedSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 1, false);
        assertFalse(
                buriedGrid.isFluid(buriedGrid.index(3, 3, 3)),
                "Buried underground water pocket enclosed by stone must remain SOLID");

        // 2. Flat shoreline bank: x=0..6 dirt y=0..7, x=7..15 water y=0..6 (no air horizontally
        // adjacent to water!)
        int[] shoreHalo = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = -1; z <= 16; z++) {
            for (int x = -1; x <= 16; x++) {
                if (x <= 6) {
                    for (int y = -1; y <= 7; y++) {
                        shoreHalo[VoxelSectionSnapshot.index(x, y, z)] = DIRT;
                    }
                } else {
                    for (int y = -1; y <= 6; y++) {
                        shoreHalo[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                    }
                }
            }
        }
        VoxelSectionSnapshot shoreSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        shoreHalo,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroCellAggregator.MacroCellGridSoa shoreGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        shoreSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 3, false);
        // Cell (mx=3, my=3, mz=3) has dirt at x=6 (y=6..7) and water at x=7 (y=6) surrounded by
        // water at x=8 -> stays SOLID dirt bank!
        assertFalse(
                shoreGrid.isFluid(shoreGrid.index(3, 3, 3)),
                "Flat shoreline bank (dirt rising above water with no air-exposed waterfall face) must stay SOLID dirt");
    }
}
