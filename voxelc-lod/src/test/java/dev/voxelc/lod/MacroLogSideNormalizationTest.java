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
 * Red-first TDD regression tests ensuring horizontal rotated logs ({@code axis=x} / {@code axis=z})
 * normalize {@code *_log_top} end-cap side faces to bark at macro scale ({@code cellDim >= 2})
 * while preserving {@code fine1m} architectural beams, vertical logs, and directional blocks.
 */
final class MacroLogSideNormalizationTest {

    private static final int OAK_LOG_X = 1;
    private static final int OAK_LOG_Z = 2;
    private static final int OAK_LOG_Y = 3;
    private static final int FURNACE_NORTH = 4;
    private static final int OAK_LEAVES = 5;
    private static final int DIRT = 6;

    private static final int MAT_OAK_BARK = 20;
    private static final int MAT_OAK_LOG_TOP = 21;
    private static final int MAT_FURNACE_TOP = 22;
    private static final int MAT_FURNACE_SIDE = 23;
    private static final int MAT_FURNACE_FRONT = 24;
    private static final int MAT_OAK_LEAVES = 25;
    private static final int MAT_DIRT = 26;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        long solid =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.SOIL_SUPPORT.mask();
        // Direction order: [0=+X(E), 1=-X(W), 2=+Y(U), 3=-Y(D), 4=+Z(S), 5=-Z(N)]
        b.set(
                OAK_LOG_X,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_OAK_LOG_TOP,
                    MAT_OAK_LOG_TOP,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK
                },
                0,
                0,
                0xFF6B5132,
                0f,
                0f,
                -1L);
        b.set(
                OAK_LOG_Z,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_LOG_TOP,
                    MAT_OAK_LOG_TOP
                },
                0,
                0,
                0xFF6B5132,
                0f,
                0f,
                -1L);
        b.set(
                OAK_LOG_Y,
                solid | BlockStateFlagBit.VERTICAL_LOG.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_OAK_BARK,
                    MAT_OAK_BARK,
                    MAT_OAK_LOG_TOP,
                    MAT_OAK_LOG_TOP,
                    MAT_OAK_BARK,
                    MAT_OAK_BARK
                },
                0,
                0,
                0xFF6B5132,
                0f,
                0f,
                -1L);
        b.set(
                FURNACE_NORTH,
                solid | BlockStateFlagBit.STRUCTURE.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_FURNACE_SIDE,
                    MAT_FURNACE_SIDE,
                    MAT_FURNACE_TOP,
                    MAT_FURNACE_TOP,
                    MAT_FURNACE_SIDE,
                    MAT_FURNACE_FRONT
                },
                0,
                0,
                0xFF707070,
                0f,
                0f,
                -1L);
        long leavesFlags =
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask();
        b.set(
                OAK_LEAVES,
                leavesFlags,
                0,
                0,
                0.72f,
                new int[] {
                    MAT_OAK_LEAVES,
                    MAT_OAK_LEAVES,
                    MAT_OAK_LEAVES,
                    MAT_OAK_LEAVES,
                    MAT_OAK_LEAVES,
                    MAT_OAK_LEAVES
                },
                0x3F,
                0,
                0xFF888888,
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
    }

    private static int countSideQuadsWithMat(int[] quads, int quadCount, int targetMat) {
        int count = 0;
        for (int i = 0; i < quadCount; i++) {
            QuadData q = QuadData.unpack(quads[i * 2], quads[i * 2 + 1]);
            boolean horizontalSide =
                    q.direction() != QuadDirection.UP && q.direction() != QuadDirection.DOWN;
            if (horizontalSide && q.materialId() == targetMat) {
                count++;
            }
        }
        return count;
    }

    private static int countAllQuadsWithMat(int[] quads, int quadCount, int targetMat) {
        int count = 0;
        for (int i = 0; i < quadCount; i++) {
            QuadData q = QuadData.unpack(quads[i * 2], quads[i * 2 + 1]);
            if (q.materialId() == targetMat) {
                count++;
            }
        }
        return count;
    }

    private static VclodV5Codec.PageNodeEntry toLod1Entry(
            MacroVoxelDownsampler.DownsampledSection lod1, boolean fine1m) {
        return new VclodV5Codec.PageNodeEntry(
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
                fine1m);
    }

    @Test
    void horizontalRotatedLogNormalizesEndCapSideFacesToBarkAtLod1AndLod2() {
        BlockStateDescriptorTable desc = descriptors();
        for (int logState : new int[] {OAK_LOG_X, OAK_LOG_Z}) {
            for (boolean uniform : new boolean[] {false, true}) {
                VoxelSectionSnapshot snap = singleBlockBlock2x2x2(logState, uniform);
                MacroVoxelDownsampler.DownsampledSection lod1 =
                        MacroVoxelDownsampler.downsampleLod1ForArchive(
                                snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);

                assertEquals(
                        0,
                        countSideQuadsWithMat(
                                lod1.packedVoxelQuads(), lod1.quadCount(), MAT_OAK_LOG_TOP),
                        "Horizontal log (state="
                                + logState
                                + ", uniform="
                                + uniform
                                + ") must NOT emit *_log_top cross-section on L1 2m horizontal side faces");
                assertTrue(
                        countSideQuadsWithMat(
                                        lod1.packedVoxelQuads(), lod1.quadCount(), MAT_OAK_BARK)
                                > 0,
                        "Horizontal log must emit bark material on L1 horizontal side faces");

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
                List<VclodV5Codec.PageNodeEntry> l2List =
                        VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
                assertEquals(1, l2List.size());
                VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
                assertEquals(
                        0,
                        countSideQuadsWithMat(
                                l2.packedVoxelQuads(),
                                l2.packedVoxelQuads().length / 2,
                                MAT_OAK_LOG_TOP),
                        "LOD 2 rollup of horizontal log must emit zero *_log_top horizontal side quads");
            }
        }
    }

    @Test
    void fine1mPreservesHorizontalLogEndCapsWhileFoldTo2mNormalizesThem() {
        BlockStateDescriptorTable desc = descriptors();
        VoxelSectionSnapshot snap = singleBlockBlock2x2x2(OAK_LOG_X, true);

        MacroVoxelDownsampler.DownsampledSection fine1m =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, true);
        assertTrue(
                countSideQuadsWithMat(
                                fine1m.packedVoxelQuads(), fine1m.quadCount(), MAT_OAK_LOG_TOP)
                        > 0,
                "fine1m (1m) must preserve authentic horizontal log end-caps for close architectural beams");

        VclodV5Codec.PageNodeEntry fine1mEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        fine1m.uniformLight(),
                        fine1m.visibilityMask(),
                        (short) 64,
                        (short) 79,
                        fine1m.packedVoxelQuads(),
                        fine1m.macroCards16(),
                        Arrays.copyOf(fine1m.biomePalette(), fine1m.biomePaletteCount()),
                        fine1m.volumetricSidecar(),
                        true);
        VclodV5Codec.PageNodeEntry folded2m =
                VclodOctantHydrator.foldSingleFine1mPageNodeTo2m(fine1mEntry);
        assertEquals(
                0,
                countSideQuadsWithMat(
                        folded2m.packedVoxelQuads(),
                        folded2m.packedVoxelQuads().length / 2,
                        MAT_OAK_LOG_TOP),
                "Folding fine1m -> 2m must normalize horizontal log end-cap side faces to bark");
    }

    @Test
    void verticalLogAndDirectionalFurnaceKeepAuthenticFaceMaterialsUntouched() {
        BlockStateDescriptorTable desc = descriptors();

        VoxelSectionSnapshot vertSnap = singleBlockBlock2x2x2(OAK_LOG_Y, true);
        MacroCellAggregator.MacroCellGridSoa vertGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        vertSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int vi = vertGrid.index(3, 3, 3);
        assertEquals(
                MAT_OAK_LOG_TOP,
                vertGrid.faceMat(vi, QuadDirection.UP.dir()),
                "Vertical log UP face must remain *_log_top");
        assertEquals(
                MAT_OAK_BARK,
                vertGrid.faceMat(vi, QuadDirection.EAST.dir()),
                "Vertical log side face must remain bark");

        VoxelSectionSnapshot furnaceSnap = singleBlockBlock2x2x2(FURNACE_NORTH, true);
        MacroCellAggregator.MacroCellGridSoa furnGrid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        furnaceSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 4, false);
        int fi = furnGrid.index(3, 3, 3);
        assertEquals(
                MAT_FURNACE_FRONT,
                furnGrid.faceMat(fi, QuadDirection.NORTH.dir()),
                "Directional furnace front face must NOT be misclassified as a horizontal rotated log");
        assertEquals(MAT_FURNACE_SIDE, furnGrid.faceMat(fi, QuadDirection.EAST.dir()));
    }

    @Test
    void upperForestCanopySectionNeverPromotesVerticalLogTopToFallbackOrL2L4Cube() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        // Realistic upper forest section (sy=5): NO dirt/stone, only 2x2 spruce/dark-oak vertical
        // trunk
        // (y=2..9) topped & surrounded by tinted OAK_LEAVES canopy (y=7..13). Trunk bottom (y=2)
        // and
        // trunk top (y=9 under non-opaque leaves) both emit UP/DOWN quads in fine1m.
        for (int y = 2; y <= 9; y++) {
            for (int z = 6; z <= 7; z++) {
                for (int x = 6; x <= 7; x++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = OAK_LOG_Y;
                }
            }
        }
        for (int y = 7; y <= 13; y++) {
            for (int z = 3; z <= 10; z++) {
                for (int x = 3; x <= 10; x++) {
                    int hi = VoxelSectionSnapshot.index(x, y, z);
                    if (haloStates[hi] == 0) {
                        haloStates[hi] = OAK_LEAVES;
                    }
                }
            }
        }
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
                        new int[6]);

        for (boolean fine1m : new boolean[] {false, true}) {
            MacroVoxelDownsampler.DownsampledSection lod1 =
                    MacroVoxelDownsampler.downsampleLod1ForArchive(
                            snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, fine1m);
            VclodV5Codec.PageNodeEntry l1Entry = toLod1Entry(lod1, fine1m);
            List<VclodV5Codec.PageNodeEntry> l2List =
                    VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
            List<VclodV5Codec.PageNodeEntry> l3List = VclodV5Codec.rollupLodLevel(l2List, 3);
            List<VclodV5Codec.PageNodeEntry> l4List = VclodV5Codec.rollupLodLevel(l3List, 4);

            for (int level = 2; level <= 4; level++) {
                VclodV5Codec.PageNodeEntry node =
                        (level == 2 ? l2List : (level == 3 ? l3List : l4List)).getFirst();
                int qCount = node.packedVoxelQuads().length / 2;
                assertTrue(
                        qCount > 0,
                        "Expected non-empty forest geometry at LOD "
                                + level
                                + " (fine1m="
                                + fine1m
                                + ")");
                assertEquals(
                        0,
                        countAllQuadsWithMat(node.packedVoxelQuads(), qCount, MAT_OAK_LOG_TOP),
                        "LOD "
                                + level
                                + " (fine1m="
                                + fine1m
                                + ") forest canopy rollup must emit ZERO *_log_top quads on ANY face");
            }
            VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
            assertTrue(
                    countSideQuadsWithMat(
                                    l2.packedVoxelQuads(),
                                    l2.packedVoxelQuads().length / 2,
                                    MAT_OAK_BARK)
                            > 0,
                    "LOD 2 (fine1m="
                            + fine1m
                            + ") tree trunk must retain bark on horizontal sides");
        }
    }

    @Test
    void verticalTreeTrunkUnderLeavesPreservesBarkSidesAcrossHydratedL1ToL2L4Rollup() {
        BlockStateDescriptorTable desc = descriptors();
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        // 4x4 trunk at y=4..7 capped by OAK_LEAVES at y=8..11 (overhanging air at y=3 so DOWN is
        // exposed!).
        for (int z = 4; z < 8; z++) {
            for (int x = 4; x < 8; x++) {
                for (int y = 4; y < 8; y++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = OAK_LOG_Y;
                }
                for (int y = 8; y < 12; y++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = OAK_LEAVES;
                }
            }
        }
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
                        new int[6]);

        for (boolean fine1m : new boolean[] {false, true}) {
            MacroVoxelDownsampler.DownsampledSection lod1 =
                    MacroVoxelDownsampler.downsampleLod1ForArchive(
                            snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, fine1m);
            VclodV5Codec.PageNodeEntry l2 =
                    VclodV5Codec.rollupLodLevel(List.of(toLod1Entry(lod1, fine1m)), 2).getFirst();
            VclodV5Codec.PageNodeEntry l3 = VclodV5Codec.rollupLodLevel(List.of(l2), 3).getFirst();
            VclodV5Codec.PageNodeEntry l4 = VclodV5Codec.rollupLodLevel(List.of(l3), 4).getFirst();

            for (VclodV5Codec.PageNodeEntry node : List.of(l2, l3, l4)) {
                int qCount = node.packedVoxelQuads().length / 2;
                assertEquals(
                        0,
                        countAllQuadsWithMat(node.packedVoxelQuads(), qCount, MAT_OAK_LOG_TOP),
                        "Tree trunk under leaves (fine1m="
                                + fine1m
                                + ", lod="
                                + node.lodLevel()
                                + ") must NEVER smear *_log_top onto sides or top/bottom");
            }
            assertTrue(
                    countSideQuadsWithMat(
                                    l2.packedVoxelQuads(),
                                    l2.packedVoxelQuads().length / 2,
                                    MAT_OAK_BARK)
                            > 0,
                    "Tree trunk under leaves (fine1m="
                            + fine1m
                            + ") must preserve bark sides at LOD 2");
        }
    }

    @Test
    void horizontalLogMixedWithLeavesAndDirtInFine1mNormalizesEndCapsAcrossFold2mAndL2L4() {
        BlockStateDescriptorTable desc = descriptors();
        for (int logState : new int[] {OAK_LOG_X, OAK_LOG_Z}) {
            int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
            byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
            Arrays.fill(haloLight, (byte) 0xF0);
            // Asymmetric 2x2x2 mix at (6..7, 6..7, 6..7): horizontal log in one half, leaves/dirt
            // on neighbor sides
            // so east != west and up != down after aggregation.
            haloStates[VoxelSectionSnapshot.index(6, 6, 6)] = DIRT;
            haloStates[VoxelSectionSnapshot.index(7, 6, 6)] = logState;
            haloStates[VoxelSectionSnapshot.index(6, 6, 7)] = logState;
            haloStates[VoxelSectionSnapshot.index(7, 6, 7)] = logState;
            haloStates[VoxelSectionSnapshot.index(6, 7, 6)] = OAK_LEAVES;
            haloStates[VoxelSectionSnapshot.index(7, 7, 6)] = logState;
            haloStates[VoxelSectionSnapshot.index(6, 7, 7)] = OAK_LEAVES;
            haloStates[VoxelSectionSnapshot.index(7, 7, 7)] = logState;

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
                            new int[6]);
            MacroVoxelDownsampler.DownsampledSection fine1m =
                    MacroVoxelDownsampler.downsampleLod1ForArchive(
                            snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 5, true);
            VclodV5Codec.PageNodeEntry fine1mEntry = toLod1Entry(fine1m, true);

            VclodV5Codec.PageNodeEntry folded2m =
                    VclodOctantHydrator.foldSingleFine1mPageNodeTo2m(fine1mEntry);
            assertEquals(
                    0,
                    countSideQuadsWithMat(
                            folded2m.packedVoxelQuads(),
                            folded2m.packedVoxelQuads().length / 2,
                            MAT_OAK_LOG_TOP),
                    "Asymmetric fine1m->2m fold of horizontal log ("
                            + logState
                            + ") must emit zero *_log_top sides");

            VclodV5Codec.PageNodeEntry l2 =
                    VclodV5Codec.rollupLodLevel(List.of(fine1mEntry), 2).getFirst();
            VclodV5Codec.PageNodeEntry l3 = VclodV5Codec.rollupLodLevel(List.of(l2), 3).getFirst();
            assertEquals(
                    0,
                    countAllQuadsWithMat(
                            l2.packedVoxelQuads(),
                            l2.packedVoxelQuads().length / 2,
                            MAT_OAK_LOG_TOP),
                    "Asymmetric fine1m->L2 rollup of horizontal log ("
                            + logState
                            + ") must emit zero *_log_top quads");
            assertEquals(
                    0,
                    countAllQuadsWithMat(
                            l3.packedVoxelQuads(),
                            l3.packedVoxelQuads().length / 2,
                            MAT_OAK_LOG_TOP),
                    "Asymmetric fine1m->L3 rollup of horizontal log ("
                            + logState
                            + ") must emit zero *_log_top quads");
        }
    }

    @Test
    void legacySidecarlessVerticalLogNodeStillNormalizesLogTopAtL2AndNeverPoisonsFallbackMat() {
        // Simulates a sidecar-free L1 node (only a vertical tree trunk with UP/DOWN = log_top and
        // sides = bark,
        // plus tinted oak leaves — zero stone/dirt).
        int[] pal = new int[] {0xFFFFFFFF, FOLIAGE_TINT};
        QuadData downCap =
                new QuadData(
                        3,
                        2,
                        3,
                        1,
                        1,
                        QuadDirection.DOWN,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_LOG_TOP,
                        false,
                        0,
                        false,
                        0);
        QuadData upCap =
                new QuadData(
                        3,
                        3,
                        3,
                        1,
                        1,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_LOG_TOP,
                        false,
                        0,
                        false,
                        0);
        QuadData eastBark =
                new QuadData(
                        3,
                        2,
                        3,
                        1,
                        2,
                        QuadDirection.EAST,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_BARK,
                        false,
                        0,
                        false,
                        0);
        QuadData westBark =
                new QuadData(
                        3,
                        2,
                        3,
                        1,
                        2,
                        QuadDirection.WEST,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_BARK,
                        false,
                        0,
                        false,
                        0);
        QuadData southBark =
                new QuadData(
                        3,
                        2,
                        3,
                        1,
                        2,
                        QuadDirection.SOUTH,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_BARK,
                        false,
                        0,
                        false,
                        0);
        QuadData northBark =
                new QuadData(
                        3,
                        2,
                        3,
                        1,
                        2,
                        QuadDirection.NORTH,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_OAK_BARK,
                        false,
                        0,
                        false,
                        0);
        QuadData topLeaf =
                new QuadData(
                        2,
                        4,
                        2,
                        3,
                        3,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        MAT_OAK_LEAVES,
                        false,
                        1,
                        false,
                        0);
        int[] vq =
                new int[] {
                    downCap.packWord0(), downCap.packWord1(),
                    upCap.packWord0(), upCap.packWord1(),
                    eastBark.packWord0(), eastBark.packWord1(),
                    westBark.packWord0(), westBark.packWord1(),
                    southBark.packWord0(), southBark.packWord1(),
                    northBark.packWord0(), northBark.packWord1(),
                    topLeaf.packWord0(), topLeaf.packWord1()
                };
        VclodV5Codec.PageNodeEntry l1Legacy =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 5, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        (short) 0x3F,
                        (short) 80,
                        (short) 95,
                        vq,
                        new int[0],
                        pal);

        VclodV5Codec.PageNodeEntry l2 =
                VclodV5Codec.rollupLodLevel(List.of(l1Legacy), 2).getFirst();
        VclodV5Codec.PageNodeEntry l3 = VclodV5Codec.rollupLodLevel(List.of(l2), 3).getFirst();
        assertEquals(
                0,
                countAllQuadsWithMat(
                        l2.packedVoxelQuads(), l2.packedVoxelQuads().length / 2, MAT_OAK_LOG_TOP),
                "Legacy sidecarless L1->L2 rollup must emit ZERO *_log_top quads");
        assertEquals(
                0,
                countAllQuadsWithMat(
                        l3.packedVoxelQuads(), l3.packedVoxelQuads().length / 2, MAT_OAK_LOG_TOP),
                "Legacy sidecarless L2->L3 rollup must emit ZERO *_log_top quads");
        assertTrue(
                countSideQuadsWithMat(
                                l2.packedVoxelQuads(),
                                l2.packedVoxelQuads().length / 2,
                                MAT_OAK_BARK)
                        > 0,
                "Legacy sidecarless L1->L2 rollup must preserve bark on horizontal trunk sides");
    }

    @Test
    void volumetricSidecarRoundTripsVerticalLogRoleAndPreservesHigherPriorityRoles() {
        MacroCellAggregator.MacroCellGridSoa grid = new MacroCellAggregator.MacroCellGridSoa(512);
        grid.reset(1, 8, 2);
        int logIdx = grid.index(2, 3, 4);
        grid.setUniformMats(logIdx, MAT_OAK_LOG_TOP, MAT_OAK_BARK, 0);
        grid.setCellMetrics(
                logIdx,
                MacroCellAggregator.FLAG_SOLID
                        | MacroCellAggregator.FLAG_TERRAIN_SOLID
                        | MacroCellAggregator.FLAG_VERTICAL_LOG,
                0xFFFFFFFF,
                0xFFFFFFFF,
                0xFF6B5132,
                3,
                0,
                0,
                0,
                1.0f,
                1.0f,
                0f,
                0f,
                1.0f,
                1.0f,
                1.0f,
                1.0f,
                0.0f);
        byte[] encoded = VolumetricSidecar.extractFromLod1Grid(grid, true, false);
        assertTrue(encoded.length > 0);
        VclodOctantHydrator.RollupScratch scratch = VclodOctantHydrator.rollupScratch();
        assertTrue(
                VolumetricSidecar.decodeInto(
                        encoded,
                        scratch.scSolid,
                        scratch.scFluid,
                        scratch.scOptMask,
                        scratch.scOptWords));
        assertEquals(
                VolumetricSidecar.ROLE_VERTICAL_LOG,
                VclodOctantHydrator.sidecarRoleAt(scratch, 2, 3, 4));
        assertTrue(
                VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_EMISSIVE)
                        > VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_VERTICAL_LOG));
        assertTrue(
                VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_CANOPY)
                        > VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_VERTICAL_LOG));
        assertTrue(
                VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_VERTICAL_LOG)
                        > VolumetricSidecar.rolePriority(VolumetricSidecar.ROLE_SOLID));
    }
}
