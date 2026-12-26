package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * Red-first TDD regression tests for:
 *
 * <ol>
 *   <li>Coarse-LOD {@code grass_block[snowy=true]} vertical white/brown zebra striping on snowy
 *       hillsides ({@code cellDim >= 2}), while preserving {@code fine1m} detail.
 *   <li>Real grounded hillsides ({@code podzol}/{@code mycelium} over occluded {@code dirt})
 *       rolling up from {@code L1 -> L2} via {@link VclodV5Codec#rollupLodLevel} without copying
 *       rimmed side textures onto missing {@code DOWN} faces.
 * </ol>
 */
final class SnowyGrassAndGroundedRollupStripingTest {

    private static final int DIRT = 1;
    private static final int GRASS_SNOWY = 2;
    private static final int SNOW_LAYER = 3;
    private static final int PODZOL = 4;

    private static final int MAT_DIRT = 30;
    private static final int MAT_GRASS_TOP = 31;
    private static final int MAT_GRASS_SIDE_SNOWED = 32;
    private static final int MAT_SNOW = 33;
    private static final int MAT_PODZOL_TOP = 34;
    private static final int MAT_PODZOL_SIDE = 35;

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
        // grass_block[snowy=true]: BIOME_TINTED on UP only, NO GRASS_SIDE_OVERLAY, untinted
        // grass_block_side_snowed!
        b.set(
                GRASS_SNOWY,
                solid | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_GRASS_SIDE_SNOWED,
                    MAT_GRASS_SIDE_SNOWED,
                    MAT_GRASS_TOP,
                    MAT_DIRT,
                    MAT_GRASS_SIDE_SNOWED,
                    MAT_GRASS_SIDE_SNOWED
                },
                1 << QuadDirection.UP.dir(),
                0,
                0xFF909090,
                0f,
                0f,
                -1L);
        b.set(
                SNOW_LAYER,
                BlockStateFlagBit.THIN_OVERLAY.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                0.0f,
                new int[] {MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW, MAT_SNOW},
                0,
                0,
                0xFFF9FEFE,
                1.0f,
                0.125f,
                0x0000_0000_0000_FFFFL);
        b.set(
                PODZOL,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_PODZOL_SIDE,
                    MAT_PODZOL_SIDE,
                    MAT_PODZOL_TOP,
                    MAT_DIRT,
                    MAT_PODZOL_SIDE,
                    MAT_PODZOL_SIDE
                },
                0,
                0,
                0xFF7B5733,
                0f,
                0f,
                -1L);
        return b.build();
    }

    private static int countHorizontalQuadsWithMat(int[] quads, int quadCount, int targetMat) {
        int count = 0;
        for (int i = 0; i < quadCount; i++) {
            QuadData q = QuadData.unpack(quads[i * 2], quads[i * 2 + 1]);
            if (q.direction() != QuadDirection.UP
                    && q.direction() != QuadDirection.DOWN
                    && q.materialId() == targetMat) {
                count++;
            }
        }
        return count;
    }

    @Test
    void snowyGrassBlockOnSteepHillsideEmitsDirtSidesNotSnowedZebraAtLod1AndLod2() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);

        // Grounded snowy hillside (x=0..7 solid, x=8..15 air):
        // y=-1..11 DIRT (occluding DOWN!), y=12..13 GRASS_SNOWY terrace step, y=14 SNOW_LAYER
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                for (int y = -1; y <= 11; y++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = DIRT;
                }
                haloStates[VoxelSectionSnapshot.index(x, 12, z)] = GRASS_SNOWY;
                haloStates[VoxelSectionSnapshot.index(x, 13, z)] = GRASS_SNOWY;
                haloStates[VoxelSectionSnapshot.index(x, 14, z)] = SNOW_LAYER;
            }
        }
        int[] haloCheckOctants = new int[] {-1, -1, -1, -1, -1, -1};
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        5,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        haloStates,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        haloCheckOctants);

        // L1 (2m): must NOT emit zebra-striped MAT_GRASS_SIDE_SNOWED on 2m+ vertical faces; use
        // MAT_DIRT!
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, false);
        assertEquals(
                0,
                countHorizontalQuadsWithMat(
                        lod1.packedVoxelQuads(), lod1.quadCount(), MAT_GRASS_SIDE_SNOWED),
                "L1 (2m) snowy grass hillside must emit MAT_DIRT on vertical walls, not zebra-striped grass_block_side_snowed");
        assertTrue(
                countHorizontalQuadsWithMat(lod1.packedVoxelQuads(), lod1.quadCount(), MAT_DIRT)
                        > 0);

        // fine1m (1m): preserves authentic 1m grass_block_side_snowed
        MacroVoxelDownsampler.DownsampledSection fine1m =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, true);
        assertTrue(
                countHorizontalQuadsWithMat(
                                fine1m.packedVoxelQuads(),
                                fine1m.quadCount(),
                                MAT_GRASS_SIDE_SNOWED)
                        > 0,
                "fine1m (1m) must still preserve authentic 1m grass_block_side_snowed");

        // L1 -> L2 rollup via VclodV5Codec must emit 0 MAT_GRASS_SIDE_SNOWED!
        VclodV5Codec.PageNodeEntry l1Entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 5, 0),
                        (byte) 1,
                        (byte) 0,
                        lod1.uniformLight(),
                        lod1.visibilityMask(),
                        (short) 80,
                        (short) 95,
                        lod1.packedVoxelQuads(),
                        lod1.macroCards16(),
                        Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount()),
                        lod1.volumetricSidecar(),
                        false);
        List<VclodV5Codec.PageNodeEntry> l2List = VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
        assertEquals(1, l2List.size());
        VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
        assertEquals(
                0,
                countHorizontalQuadsWithMat(
                        l2.packedVoxelQuads(),
                        l2.packedVoxelQuads().length / 2,
                        MAT_GRASS_SIDE_SNOWED),
                "L2 rollup of snowy hillside must emit zero grass_block_side_snowed zebra quads");
    }

    @Test
    void groundedPodzolCapAcrossSectionBoundaryReplacesPodzolSideWithDirtOnDiskRollupToLod2() {
        BlockStateDescriptorTable desc = descriptors();
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);

        // Section sy=4: grounded DIRT hillside (x=0..7 solid, x=8..15 air, y=-1..15 DIRT, y=16
        // PODZOL halo)
        int[] sy4States = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                for (int y = -1; y <= 15; y++) {
                    sy4States[VoxelSectionSnapshot.index(x, y, z)] = DIRT;
                }
                sy4States[VoxelSectionSnapshot.index(x, 16, z)] = PODZOL;
            }
        }
        int[] haloCheckOctants = new int[] {-1, -1, -1, -1, -1, -1};
        VoxelSectionSnapshot snap4 =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        sy4States,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        haloCheckOctants);

        // Section sy=5: PODZOL cap sitting directly on sy=4 DIRT (y=-1 DIRT occludes DOWN; y=0..1
        // PODZOL; y=2..15 AIR).
        // Because sy=5 contains ZERO DIRT quads and ZERO DOWN quads, L1->L2 rollup must NOT poison
        // DOWN with PODZOL_SIDE!
        int[] sy5States = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 8; x++) {
                sy5States[VoxelSectionSnapshot.index(x, -1, z)] = DIRT;
                sy5States[VoxelSectionSnapshot.index(x, 0, z)] = PODZOL;
                sy5States[VoxelSectionSnapshot.index(x, 1, z)] = PODZOL;
            }
        }
        VoxelSectionSnapshot snap5 =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        5,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        sy5States,
                        haloLight,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        haloCheckOctants);

        MacroVoxelDownsampler.DownsampledSection lod1Sy4 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap4, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        MacroVoxelDownsampler.DownsampledSection lod1Sy5 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap5, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, false);
        assertTrue(
                countHorizontalQuadsWithMat(
                                lod1Sy5.packedVoxelQuads(), lod1Sy5.quadCount(), MAT_PODZOL_SIDE)
                        > 0,
                "Sanity: L1 sy=5 podzol cap must emit MAT_PODZOL_SIDE");

        VclodV5Codec.PageNodeEntry l1Entry4 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        lod1Sy4.uniformLight(),
                        lod1Sy4.visibilityMask(),
                        (short) 64,
                        (short) 79,
                        lod1Sy4.packedVoxelQuads(),
                        lod1Sy4.macroCards16(),
                        Arrays.copyOf(lod1Sy4.biomePalette(), lod1Sy4.biomePaletteCount()),
                        lod1Sy4.volumetricSidecar(),
                        false);
        VclodV5Codec.PageNodeEntry l1Entry5 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 5, 0),
                        (byte) 1,
                        (byte) 0,
                        lod1Sy5.uniformLight(),
                        lod1Sy5.visibilityMask(),
                        (short) 80,
                        (short) 95,
                        lod1Sy5.packedVoxelQuads(),
                        lod1Sy5.macroCards16(),
                        Arrays.copyOf(lod1Sy5.biomePalette(), lod1Sy5.biomePaletteCount()),
                        lod1Sy5.volumetricSidecar(),
                        false);

        List<VclodV5Codec.PageNodeEntry> l2List =
                VclodV5Codec.rollupLodLevel(List.of(l1Entry4, l1Entry5), 2);
        assertEquals(1, l2List.size());
        VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
        boolean sawPodzolTop = false;
        for (int i = 0; i < l2.packedVoxelQuads().length / 2; i++) {
            QuadData q =
                    QuadData.unpack(l2.packedVoxelQuads()[i * 2], l2.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.UP && q.materialId() == MAT_PODZOL_TOP) {
                sawPodzolTop = true;
            }
        }
        assertTrue(sawPodzolTop, "Sanity: L2 rollup must preserve MAT_PODZOL_TOP cap at sy=5");
        assertEquals(
                0,
                countHorizontalQuadsWithMat(
                        l2.packedVoxelQuads(), l2.packedVoxelQuads().length / 2, MAT_PODZOL_SIDE),
                "Grounded podzol cap crossing section boundary rolled L1->L2 must use MAT_DIRT substrate, not MAT_PODZOL_SIDE");
        assertTrue(
                countHorizontalQuadsWithMat(
                                l2.packedVoxelQuads(), l2.packedVoxelQuads().length / 2, MAT_DIRT)
                        > 0,
                "Expected clean MAT_DIRT horizontal cliff walls at L2");
    }

    @Test
    void isSnowyRimmedSoilStateRejectsAnisotropicMultiFaceTintedBlocks() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        long flags =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BIOME_TINTED.mask();
        b.set(
                1,
                flags,
                0,
                0,
                1.0f,
                new int[] {101, 102, 103, 104, 105, 106},
                (1 << 0) | (1 << 2) | (1 << 4),
                0,
                0xFF88AA66,
                0f,
                0f,
                -1L);
        BlockStateDescriptorTable table = b.build();
        assertEquals(
                false,
                MacroCellAggregator.isSnowyRimmedSoilState(table, 1, flags),
                "Anisotropic 6-face tinted block must never be classified as snowy rimmed soil");
    }
}
