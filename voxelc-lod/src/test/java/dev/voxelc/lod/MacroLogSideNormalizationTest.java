package dev.voxelc.lod;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red-first TDD regression tests ensuring horizontal rotated logs ({@code axis=x} / {@code axis=z})
 * normalize {@code *_log_top} end-cap side faces to bark at macro scale ({@code cellDim >= 2})
 * while preserving {@code fine1m} architectural beams, vertical logs, and directional blocks.
 */
final class MacroLogSideNormalizationTest {

    private static final int OAK_LOG_X = 1;
    private static final int OAK_LOG_Z = 2;
    private static final int OAK_LOG_Y = 3;
    private static final int FURNACE_NORTH = 4;

    private static final int MAT_OAK_BARK = 20;
    private static final int MAT_OAK_LOG_TOP = 21;
    private static final int MAT_FURNACE_TOP = 22;
    private static final int MAT_FURNACE_SIDE = 23;
    private static final int MAT_FURNACE_FRONT = 24;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        long solid = BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BLOCKS_MOTION.mask()
                | BlockStateFlagBit.SOIL_SUPPORT.mask();
        // Direction order: [0=+X(E), 1=-X(W), 2=+Y(U), 3=-Y(D), 4=+Z(S), 5=-Z(N)]
        b.set(OAK_LOG_X, solid, 0, 0, 1.0f,
                new int[]{MAT_OAK_LOG_TOP, MAT_OAK_LOG_TOP, MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_BARK},
                0, 0, 0xFF6B5132, 0f, 0f, -1L);
        b.set(OAK_LOG_Z, solid, 0, 0, 1.0f,
                new int[]{MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_LOG_TOP, MAT_OAK_LOG_TOP},
                0, 0, 0xFF6B5132, 0f, 0f, -1L);
        b.set(OAK_LOG_Y, solid | BlockStateFlagBit.VERTICAL_LOG.mask(), 0, 0, 1.0f,
                new int[]{MAT_OAK_BARK, MAT_OAK_BARK, MAT_OAK_LOG_TOP, MAT_OAK_LOG_TOP, MAT_OAK_BARK, MAT_OAK_BARK},
                0, 0, 0xFF6B5132, 0f, 0f, -1L);
        b.set(FURNACE_NORTH, solid | BlockStateFlagBit.STRUCTURE.mask(), 0, 0, 1.0f,
                new int[]{MAT_FURNACE_SIDE, MAT_FURNACE_SIDE, MAT_FURNACE_TOP, MAT_FURNACE_TOP, MAT_FURNACE_SIDE, MAT_FURNACE_FRONT},
                0, 0, 0xFF707070, 0f, 0f, -1L);
        return b.build();
    }

    private static VoxelSectionSnapshot singleBlockBlock2x2x2(int stateId, boolean uniform2x2x2) {
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        // Place at cell (mx=3, my=3, mz=3) => x=6..7, y=6..7, z=6..7 surrounded by open AIR.
        for (int y = 6; y <= (uniform2x2x2 ? 7 : 6); y++) {
            for (int z = 6; z <= 7; z++) {
                for (int x = 6; x <= 7; x++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = stateId;
                }
            }
        }
        return VoxelSectionSnapshot.withNeighborOctants(
                0, 4, 0, 1L, 1L, false, 0x3F, true, haloStates, haloLight,
                new int[VoxelSectionSnapshot.HALO_VOLUME], new int[6]);
    }

    private static int countSideQuadsWithMat(int[] quads, int quadCount, int targetMat) {
        int count = 0;
        for (int i = 0; i < quadCount; i++) {
            QuadData q = QuadData.unpack(quads[i * 2], quads[i * 2 + 1]);
            boolean horizontalSide = q.direction() != QuadDirection.UP && q.direction() != QuadDirection.DOWN;
            if (horizontalSide && q.materialId() == targetMat) {
                count++;
            }
        }
        return count;
    }

    @Test
    void horizontalRotatedLogNormalizesEndCapSideFacesToBarkAtLod1AndLod2() {
        BlockStateDescriptorTable desc = descriptors();
        for (int logState : new int[]{OAK_LOG_X, OAK_LOG_Z}) {
            for (boolean uniform : new boolean[]{false, true}) {
                VoxelSectionSnapshot snap = singleBlockBlock2x2x2(logState, uniform);
                MacroVoxelDownsampler.DownsampledSection lod1 = MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);

                assertEquals(0, countSideQuadsWithMat(lod1.packedVoxelQuads(), lod1.quadCount(), MAT_OAK_LOG_TOP),
                        "Horizontal log (state=" + logState + ", uniform=" + uniform
                                + ") must NOT emit *_log_top cross-section on L1 2m horizontal side faces");
                assertTrue(countSideQuadsWithMat(lod1.packedVoxelQuads(), lod1.quadCount(), MAT_OAK_BARK) > 0,
                        "Horizontal log must emit bark material on L1 horizontal side faces");

                VclodV5Codec.PageNodeEntry l1Entry = new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0), (byte) 1, (byte) 0, lod1.uniformLight(),
                        lod1.visibilityMask(), (short) 64, (short) 79,
                        lod1.packedVoxelQuads(), lod1.macroCards16(),
                        Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount()),
                        lod1.volumetricSidecar(), false);
                List<VclodV5Codec.PageNodeEntry> l2List = VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
                assertEquals(1, l2List.size());
                VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
                assertEquals(0,
                        countSideQuadsWithMat(l2.packedVoxelQuads(), l2.packedVoxelQuads().length / 2, MAT_OAK_LOG_TOP),
                        "LOD 2 rollup of horizontal log must emit zero *_log_top horizontal side quads");
            }
        }
    }

    @Test
    void fine1mPreservesHorizontalLogEndCapsWhileFoldTo2mNormalizesThem() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot snap = singleBlockBlock2x2x2(OAK_LOG_X, true);

        MacroVoxelDownsampler.DownsampledSection fine1m = MacroVoxelDownsampler.downsampleLod1ForArchive(
                snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, true);
        assertTrue(countSideQuadsWithMat(fine1m.packedVoxelQuads(), fine1m.quadCount(), MAT_OAK_LOG_TOP) > 0,
                "fine1m (1m) must preserve authentic horizontal log end-caps for close architectural beams");

        VclodV5Codec.PageNodeEntry fine1mEntry = new VclodV5Codec.PageNodeEntry(
                PackedNodeKey.fromSection(0, 0, 4, 0), (byte) 1, (byte) 0, fine1m.uniformLight(),
                fine1m.visibilityMask(), (short) 64, (short) 79,
                fine1m.packedVoxelQuads(), fine1m.macroCards16(),
                Arrays.copyOf(fine1m.biomePalette(), fine1m.biomePaletteCount()),
                fine1m.volumetricSidecar(), true);
        VclodV5Codec.PageNodeEntry folded2m = VclodOctantHydrator.foldSingleFine1mPageNodeTo2m(fine1mEntry);
        assertEquals(0,
                countSideQuadsWithMat(folded2m.packedVoxelQuads(), folded2m.packedVoxelQuads().length / 2, MAT_OAK_LOG_TOP),
                "Folding fine1m -> 2m must normalize horizontal log end-cap side faces to bark");
    }

    @Test
    void verticalLogAndDirectionalFurnaceKeepAuthenticFaceMaterialsUntouched() {
        BlockStateDescriptorTable desc = descriptors();

        VoxelSectionSnapshot vertSnap = singleBlockBlock2x2x2(OAK_LOG_Y, true);
        MacroCellAggregator.MacroCellGridSoa vertGrid = MacroCellAggregator.buildGridSoaIntoScratch(
                vertSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int vi = vertGrid.index(3, 3, 3);
        assertEquals(MAT_OAK_LOG_TOP, vertGrid.faceMat(vi, QuadDirection.UP.dir()),
                "Vertical log UP face must remain *_log_top");
        assertEquals(MAT_OAK_BARK, vertGrid.faceMat(vi, QuadDirection.EAST.dir()),
                "Vertical log side face must remain bark");

        VoxelSectionSnapshot furnaceSnap = singleBlockBlock2x2x2(FURNACE_NORTH, true);
        MacroCellAggregator.MacroCellGridSoa furnGrid = MacroCellAggregator.buildGridSoaIntoScratch(
                furnaceSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int fi = furnGrid.index(3, 3, 3);
        assertEquals(MAT_FURNACE_FRONT, furnGrid.faceMat(fi, QuadDirection.NORTH.dir()),
                "Directional furnace front face must NOT be misclassified as a horizontal rotated log");
        assertEquals(MAT_FURNACE_SIDE, furnGrid.faceMat(fi, QuadDirection.EAST.dir()));
    }
}
