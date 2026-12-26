package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 regression tests for zero-GPU-cost LOD visual polish fixes:
 *
 * <ol>
 *   <li>Fig 4: Prevent bleached {@code 0xFFFFFFFF} white grass/foliage tints across {@link
 *       PorterDuffPyramidRollup} and {@link VclodV5Codec} hydration.
 *   <li>Fig 3: Eliminate {@code L2+} grass/mycelium/podzol/nylium side-face zebra stripes by
 *       mapping top-rimmed soil sides to their bottom substrate while preserving {@code L1}, logs,
 *       and structures.
 *   <li>Fig 1 (Mesher half): Eliminate glowing vertical ocean water side walls and water skirts
 *       across {@code L1..L4} while preserving loaded-air waterfall/aqueduct walls.
 * </ol>
 */
final class LodVisualPolishFixesRegressionTest {

    private static final int STONE = 1;
    private static final int DIRT = 2;
    private static final int GRASS_BLOCK = 3;
    private static final int MYCELIUM = 4;
    private static final int PODZOL = 5;
    private static final int CRIMSON_NYLIUM = 6;
    private static final int OAK_LOG = 7;
    private static final int CARVED_STRUCTURE = 8;
    private static final int WATER = 9;

    private static final int MAT_STONE = 10;
    private static final int MAT_DIRT = 11;
    private static final int MAT_GRASS_TOP = 12;
    private static final int MAT_GRASS_SIDE = 13;
    private static final int MAT_MYCELIUM_TOP = 14;
    private static final int MAT_MYCELIUM_SIDE = 15;
    private static final int MAT_PODZOL_TOP = 16;
    private static final int MAT_PODZOL_SIDE = 17;
    private static final int MAT_NYLIUM_TOP = 18;
    private static final int MAT_NYLIUM_SIDE = 19;
    private static final int MAT_NETHERRACK = 20;
    private static final int MAT_LOG_TOP = 21;
    private static final int MAT_LOG_BARK = 22;
    private static final int MAT_STRUCT_TOP = 23;
    private static final int MAT_STRUCT_SIDE = 24;
    private static final int MAT_STRUCT_BOTTOM = 25;
    private static final int MAT_WATER = 26;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable buildDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        long solid = BlockStateFlagBit.FULL_OPAQUE_CUBE.mask();
        b.set(
                STONE,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE, MAT_STONE},
                0,
                0,
                0xFF7F7F7F,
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
        b.set(
                GRASS_BLOCK,
                solid
                        | BlockStateFlagBit.BIOME_TINTED.mask()
                        | BlockStateFlagBit.GRASS_SIDE_OVERLAY.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_GRASS_SIDE,
                    MAT_GRASS_SIDE,
                    MAT_GRASS_TOP,
                    MAT_DIRT,
                    MAT_GRASS_SIDE,
                    MAT_GRASS_SIDE
                },
                1 << QuadDirection.UP.dir(),
                0,
                0xFF909090,
                0f,
                0f,
                -1L);
        b.set(
                MYCELIUM,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_MYCELIUM_SIDE,
                    MAT_MYCELIUM_SIDE,
                    MAT_MYCELIUM_TOP,
                    MAT_DIRT,
                    MAT_MYCELIUM_SIDE,
                    MAT_MYCELIUM_SIDE
                },
                0,
                0,
                0xFF6F6265,
                0f,
                0f,
                -1L);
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
                0xFF5B3F18,
                0f,
                0f,
                -1L);
        b.set(
                CRIMSON_NYLIUM,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_NYLIUM_SIDE,
                    MAT_NYLIUM_SIDE,
                    MAT_NYLIUM_TOP,
                    MAT_NETHERRACK,
                    MAT_NYLIUM_SIDE,
                    MAT_NYLIUM_SIDE
                },
                0,
                0,
                0xFF831F1F,
                0f,
                0f,
                -1L);
        b.set(
                OAK_LOG,
                solid | BlockStateFlagBit.VERTICAL_LOG.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_LOG_BARK, MAT_LOG_BARK, MAT_LOG_TOP, MAT_LOG_TOP, MAT_LOG_BARK, MAT_LOG_BARK
                },
                0,
                0,
                0xFF6B4F2E,
                0f,
                0f,
                -1L);
        b.set(
                CARVED_STRUCTURE,
                solid | BlockStateFlagBit.STRUCTURE.mask(),
                0,
                0,
                1.0f,
                new int[] {
                    MAT_STRUCT_SIDE,
                    MAT_STRUCT_SIDE,
                    MAT_STRUCT_TOP,
                    MAT_STRUCT_BOTTOM,
                    MAT_STRUCT_SIDE,
                    MAT_STRUCT_SIDE
                },
                0,
                0,
                0xFFD9CFA2,
                0f,
                0f,
                -1L);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                new int[] {MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER, MAT_WATER},
                0x3F,
                0,
                0xFFB8B8B8,
                0f,
                0f,
                -1L);
        return b.build();
    }

    // -------------------------------------------------------------------------
    // 1. Fig 4: Bleached white grass / foliage tints in rollup & hydration
    // -------------------------------------------------------------------------

    @Test
    void fig4RollupElectingTintedGrassTopOrSideNeverInheritsWhiteFromUntintedWinner() {
        // 2x2x2 child grid: lower 4 octants are untinted stone (0xFFFFFFFF -> wins majority vote as
        // winnerIdx),
        // upper 2 octants are tinted grass (0xFF79C05A on UP and tinted side).
        MacroCellAggregator.MacroCellGridSoa child = new MacroCellAggregator.MacroCellGridSoa(8);
        child.reset(2, 2, 4);
        int solidFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
        for (int oz = 0; oz < 2; oz++) {
            for (int ox = 0; ox < 2; ox++) {
                int stoneIdx = child.index(ox, 0, oz);
                child.setUniformMats(stoneIdx, MAT_STONE, MAT_STONE, 0);
                child.setCellMetrics(
                        stoneIdx,
                        solidFlags,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        0xFF7F7F7F,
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
            }
        }
        for (int ox = 0; ox < 2; ox++) {
            int grassIdx = child.index(ox, 1, 0);
            child.setFaceMat(grassIdx, QuadDirection.UP.dir(), MAT_GRASS_TOP);
            child.setFaceMat(grassIdx, QuadDirection.DOWN.dir(), MAT_DIRT);
            child.setFaceMat(grassIdx, QuadDirection.EAST.dir(), MAT_GRASS_SIDE);
            child.setFaceMat(grassIdx, QuadDirection.WEST.dir(), MAT_GRASS_SIDE);
            child.setFaceMat(grassIdx, QuadDirection.SOUTH.dir(), MAT_GRASS_SIDE);
            child.setFaceMat(grassIdx, QuadDirection.NORTH.dir(), MAT_GRASS_SIDE);
            child.setFaceTintMask(grassIdx, 1 << QuadDirection.UP.dir());
            child.setCellMetrics(
                    grassIdx,
                    solidFlags,
                    GRASS_TINT,
                    GRASS_TINT,
                    GRASS_TINT,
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
        }

        MacroCellAggregator.MacroCellGridSoa rolled = PorterDuffPyramidRollup.rollup2x2x2(child, 3);
        assertEquals(
                MAT_GRASS_TOP,
                rolled.faceMat(0, QuadDirection.UP.dir()),
                "Upper grass octant must win outer UP material");
        assertTrue(
                rolled.isFaceTinted(0, QuadDirection.UP.dir()),
                "Rolled UP grass face must remain biome-tinted");
        assertEquals(
                GRASS_TINT,
                rolled.topArgb[0],
                "Rolled UP grass face must adopt elected child's topArgb (0xFF79C05A), never winnerIdx white (0xFFFFFFFF)");

        // Also test horizontal side face tint propagation: majority untinted stone on WEST (ox=0),
        // tinted foliage canopy on EAST (ox=1) so EAST elects a tinted side child while stone wins
        // winnerIdx!
        MacroCellAggregator.MacroCellGridSoa sideChild =
                new MacroCellAggregator.MacroCellGridSoa(8);
        sideChild.reset(2, 2, 4);
        for (int oy = 0; oy < 2; oy++) {
            for (int oz = 0; oz < 2; oz++) {
                int stoneIdx = sideChild.index(0, oy, oz);
                sideChild.setUniformMats(stoneIdx, MAT_STONE, MAT_STONE, 0);
                sideChild.setCellMetrics(
                        stoneIdx,
                        solidFlags,
                        0xFFFFFFFF,
                        0xFFFFFFFF,
                        0xFF7F7F7F,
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
            }
        }
        int leafIdx = sideChild.index(1, 0, 0);
        sideChild.setUniformMats(leafIdx, 40, 40, 0x3F);
        sideChild.setCellMetrics(
                leafIdx,
                MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_CANOPY,
                FOLIAGE_TINT,
                FOLIAGE_TINT,
                FOLIAGE_TINT,
                2,
                0,
                0,
                0,
                0.8f,
                0.5f,
                0f,
                0f,
                0.8f,
                0.8f,
                0.8f,
                0.8f,
                1.0f);

        MacroCellAggregator.MacroCellGridSoa rolledSide =
                PorterDuffPyramidRollup.rollup2x2x2(sideChild, 3);
        assertEquals(40, rolledSide.faceMat(0, QuadDirection.EAST.dir()));
        assertTrue(rolledSide.isFaceTinted(0, QuadDirection.EAST.dir()));
        assertEquals(
                FOLIAGE_TINT,
                rolledSide.sideArgb[0],
                "Rolled tinted EAST side face must carry elected child's sideArgb, never untinted winner white");
    }

    @Test
    void fig4HydrationDoesNotClobberTintedSideArgbWithSubsequentUntintedSideQuad() {
        // One L1 cell on the outer +X face (x=1, z=0) has BOTH a tinted EAST leaf quad (palette
        // slot 1 = FOLIAGE_TINT)
        // AND an untinted NORTH stone quad (palette slot 0 = 0xFFFFFFFF) emitted after it.
        int[] pal = new int[] {0xFFFFFFFF, FOLIAGE_TINT};
        QuadData tintedEast =
                new QuadData(
                        1,
                        0,
                        0,
                        2,
                        2,
                        QuadDirection.EAST,
                        3,
                        3,
                        3,
                        3,
                        true,
                        40,
                        false,
                        1,
                        false,
                        0);
        QuadData untintedNorth =
                new QuadData(
                        0,
                        0,
                        0,
                        2,
                        2,
                        QuadDirection.NORTH,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_STONE,
                        false,
                        0,
                        false,
                        0);
        VclodV5Codec.PageNodeEntry l1Node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        new int[] {
                            tintedEast.packWord0(), tintedEast.packWord1(),
                            untintedNorth.packWord0(), untintedNorth.packWord1()
                        },
                        new int[0],
                        pal);

        List<VclodV5Codec.PageNodeEntry> l2Nodes = VclodV5Codec.rollupLodLevel(List.of(l1Node), 2);
        assertEquals(1, l2Nodes.size());
        VclodV5Codec.PageNodeEntry l2 = l2Nodes.getFirst();
        boolean sawTintedEast = false;
        int[] vq = l2.packedVoxelQuads();
        for (int i = 0; i + 1 < vq.length; i += 2) {
            QuadData q = QuadData.unpack(vq[i], vq[i + 1]);
            if (q.direction() == QuadDirection.EAST && q.materialId() == 40) {
                sawTintedEast = true;
                assertTrue(
                        q.biomeTint(),
                        "Tinted EAST face must stay biome-tinted after L1->L2 rollup");
                int argb = l2.localBiomePalette()[q.biomeColorIdx()];
                assertEquals(
                        FOLIAGE_TINT,
                        argb,
                        "Untinted NORTH quad on same cell must not bleach EAST sideArgb to 0xFFFFFFFF");
            }
        }
        assertTrue(sawTintedEast, "Expected tinted EAST quad to survive L1->L2 rollup");
    }

    // -------------------------------------------------------------------------
    // 2. Fig 3: L2+ top-rimmed soil side zebra stripes vs L1 / logs / structures
    // -------------------------------------------------------------------------

    @Test
    void
            fig3Lod2PlusReplacesTopRimmedSoilSidesWithBottomSubstrateWhilePreservingLod1LogsAndStructures() {
        BlockStateDescriptorTable desc = buildDescriptors();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        // Helper: 4x4x4 block cube centered in the section so UP and all 4 N/S/E/W sides are
        // exposed.
        assertSoilSidesBehavior(
                desc, skyLit, GRASS_BLOCK, MAT_GRASS_TOP, MAT_GRASS_SIDE, MAT_DIRT, true);
        assertSoilSidesBehavior(
                desc, skyLit, MYCELIUM, MAT_MYCELIUM_TOP, MAT_MYCELIUM_SIDE, MAT_DIRT, false);
        assertSoilSidesBehavior(
                desc, skyLit, PODZOL, MAT_PODZOL_TOP, MAT_PODZOL_SIDE, MAT_DIRT, false);
        assertSoilSidesBehavior(
                desc,
                skyLit,
                CRIMSON_NYLIUM,
                MAT_NYLIUM_TOP,
                MAT_NYLIUM_SIDE,
                MAT_NETHERRACK,
                false);

        // Verify OAK_LOG sitting on DIRT preserves bark on L2 horizontal sides (never replaced by
        // dirt!).
        int[] logBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 4; z < 8; z++) {
            for (int x = 4; x < 8; x++) {
                logBlocks[VoxelSectionSnapshot.index(x, 4, z)] = DIRT;
                for (int y = 5; y < 8; y++) {
                    logBlocks[VoxelSectionSnapshot.index(x, y, z)] = OAK_LOG;
                }
            }
        }
        VoxelSectionSnapshot logSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        logBlocks,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection logLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        logSnap, 2, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        boolean sawLogBarkSide = false;
        for (int i = 0; i < logLod2.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            logLod2.packedVoxelQuads()[i * 2],
                            logLod2.packedVoxelQuads()[i * 2 + 1]);
            if (isHorizontal(q.direction())) {
                assertEquals(
                        MAT_LOG_BARK,
                        q.materialId(),
                        "Vertical log sitting on dirt must keep bark on L2 horizontal sides");
                sawLogBarkSide = true;
            }
        }
        assertTrue(sawLogBarkSide, "Expected L2 horizontal bark side quad for OAK_LOG");

        // Verify STRUCTURE block with distinct top/side/bottom preserves MAT_STRUCT_SIDE at L2!
        int[] structBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 4; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                for (int x = 4; x < 8; x++) {
                    structBlocks[VoxelSectionSnapshot.index(x, y, z)] = CARVED_STRUCTURE;
                }
            }
        }
        VoxelSectionSnapshot structSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        4,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        structBlocks,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection structLod2 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        structSnap, 2, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        boolean sawStructSide = false;
        for (int i = 0; i < structLod2.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            structLod2.packedVoxelQuads()[i * 2],
                            structLod2.packedVoxelQuads()[i * 2 + 1]);
            if (isHorizontal(q.direction())) {
                assertEquals(
                        MAT_STRUCT_SIDE,
                        q.materialId(),
                        "STRUCTURE block must preserve its side material at L2");
                sawStructSide = true;
            }
        }
        assertTrue(sawStructSide, "Expected L2 horizontal side quad for CARVED_STRUCTURE");
    }

    private static void assertSoilSidesBehavior(
            BlockStateDescriptorTable desc,
            byte[] skyLit,
            int blockId,
            int expectedTopMat,
            int expectedLod1SideMat,
            int expectedLod2SideMat,
            boolean topTinted) {
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 4; y < 8; y++) {
            for (int z = 4; z < 8; z++) {
                for (int x = 4; x < 8; x++) {
                    blocks[VoxelSectionSnapshot.index(x, y, z)] = blockId;
                }
            }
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
                        blocks,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        // L1 MUST preserve normal side textures (grass_side / mycelium_side / etc.).
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        boolean sawL1Top = false;
        boolean sawL1Side = false;
        for (int i = 0; i < lod1.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            lod1.packedVoxelQuads()[i * 2], lod1.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.UP) {
                assertEquals(expectedTopMat, q.materialId());
                sawL1Top = true;
            } else if (isHorizontal(q.direction())) {
                assertEquals(
                        expectedLod1SideMat,
                        q.materialId(),
                        "L1 must preserve normal side texture for blockId=" + blockId);
                sawL1Side = true;
            }
        }
        assertTrue(sawL1Top && sawL1Side);

        // Direct L2 MUST keep top texture on UP and use clean bottom substrate (untinted!) on
        // N/S/E/W sides.
        MacroVoxelDownsampler.DownsampledSection lod2Direct =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 2, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        assertLod2SoilQuads(
                lod2Direct,
                expectedTopMat,
                expectedLod2SideMat,
                topTinted,
                "direct L2 blockId=" + blockId);

        // Rolled-up L1 -> L2 via PorterDuffPyramidRollup MUST also keep top on UP and use clean
        // bottom substrate on sides!
        MacroCellAggregator.MacroCellGridSoa l1Grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        MacroCellAggregator.MacroCellGridSoa l2RolledGrid =
                PorterDuffPyramidRollup.rollup2x2x2(l1Grid, 2);
        MacroVoxelDownsampler.DownsampledSection lod2Rolled =
                MacroSectionMesher.emitMacroSectionSoa(
                        2, l2RolledGrid, null, desc, null, GRASS_TINT, FOLIAGE_TINT);
        assertLod2SoilQuads(
                lod2Rolled,
                expectedTopMat,
                expectedLod2SideMat,
                topTinted,
                "rolled L2 blockId=" + blockId);
    }

    private static void assertLod2SoilQuads(
            MacroVoxelDownsampler.DownsampledSection sec,
            int expectedTopMat,
            int expectedSideMat,
            boolean topTinted,
            String label) {
        boolean sawUp = false;
        int sideCount = 0;
        for (int i = 0; i < sec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[i * 2], sec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.UP) {
                assertEquals(expectedTopMat, q.materialId(), label + " UP must keep top material");
                assertEquals(topTinted, q.biomeTint(), label + " UP tint mismatch");
                sawUp = true;
            } else if (isHorizontal(q.direction())) {
                assertEquals(
                        expectedSideMat,
                        q.materialId(),
                        label
                                + " horizontal side must use bottom substrate instead of striped rim texture");
                assertFalse(
                        q.biomeTint(),
                        label
                                + " substrate side (dirt/netherrack) must NOT carry grass biome tint");
                sideCount++;
            }
        }
        assertTrue(sawUp, label + " expected UP quad");
        assertTrue(sideCount >= 4, label + " expected all 4 horizontal side quads");
    }

    // -------------------------------------------------------------------------
    // 3. Fig 1 (Mesher Half): Zero glowing vertical water walls on L1..L4 oceans
    // -------------------------------------------------------------------------

    @Test
    void
            fig1Lod1OceanCullsUnloadedNeighborEdgeWhileKeepingLoadedAirWaterfallAndEmittingZeroWaterSkirts() {
        BlockStateDescriptorTable desc = buildDescriptors();
        byte[] skyLit = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(skyLit, (byte) 0xF0);

        // Ocean filling y=0..14 (air at y=15), with:
        // - EAST (+X, dir=0): UNLOADED (residentCardinalMask bit 0 = 0, halo = 0) -> MUST emit 0
        // EAST water quads!
        // - WEST (-X, dir=1): LOADED AIR (residentCardinalMask bit 1 = 1, halo = 0) -> MUST emit
        // WEST waterfall quads!
        // - NORTH/SOUTH: LOADED WATER (halo = WATER) -> MUST emit 0 N/S water quads!
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y <= 14; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
            }
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, y, -1)] = WATER;
                states[VoxelSectionSnapshot.index(x, y, 16)] = WATER;
            }
        }
        int residentMask = 0x3F & ~(1 << QuadDirection.EAST.dir());
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        residentMask,
                        true,
                        states,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);

        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        int eastFluidQuads = 0;
        int westFluidQuads = 0;
        for (int i = 0; i < sec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            sec.packedVoxelQuads()[i * 2], sec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.EAST) {
                eastFluidQuads++;
            } else if (q.direction() == QuadDirection.WEST) {
                westFluidQuads++;
            }
        }
        assertEquals(
                0,
                eastFluidQuads,
                "L1 ocean section must emit 0 vertical fluid side quads on unloaded EAST neighbor boundary");
        assertTrue(
                westFluidQuads > 0,
                "L1 water next to loaded WEST air (waterfall/aqueduct edge) must still emit vertical side quads");

        // Shoreline fluid cell at y=0..1 with 1 boundary dirt block at y=0
        // (hasBoundarySolidAnchor=true, fluid wins)
        // facing loaded EAST air and unloaded DOWN: MUST NOT stamp FLAG_FLOOR_SKIRT_DOWN on fluid!
        int[] shore = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z++) {
            for (int x = 14; x < 16; x++) {
                shore[VoxelSectionSnapshot.index(x, 0, z)] = WATER;
                shore[VoxelSectionSnapshot.index(x, 1, z)] = WATER;
            }
            shore[VoxelSectionSnapshot.index(15, 0, z)] =
                    DIRT; // 2/8 dirt + 6/8 water -> fluid wins with boundarySolidAnchor!
        }
        VoxelSectionSnapshot shoreSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F & ~(1 << QuadDirection.DOWN.dir()),
                        true,
                        shore,
                        skyLit,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection shoreSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        shoreSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        for (int i = 0; i < shoreSec.quadCount(); i++) {
            int w0 = shoreSec.packedVoxelQuads()[i * 2];
            int w1 = shoreSec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.materialId() == MAT_WATER && isHorizontal(q.direction())) {
                assertEquals(
                        0,
                        w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                        "Shoreline fluid cell with boundary solid anchor must NEVER emit downward water skirt curtains");
            }
        }
    }

    @Test
    void fig1Lod2ToLod3DeepOceanSuperNodeBoundaryEmitsZeroSubmergedVerticalWaterWalls() {
        // Build two adjacent 4x4-section ocean columns (sx=0..3 and sx=4..7, sz=0..3) with:
        // - sy=2 (Y=32..47): seabed floor at cy=0..2, submerged water at cy=3..7
        // - sy=3 (Y=48..63): submerged water at cy=0..6, exposed ocean surface at cy=7 (drop4=8)
        // Roll up L1 -> L2 -> L3 via VclodV5Codec.rollupLodLevel and verify ZERO vertical water
        // walls
        // on the shared +X / -X ocean boundary at BOTH L2 and L3!
        long[] lowerSolid = new long[8];
        long[] lowerFluid = new long[8];
        long[] lowerOptMask = new long[8];
        int[] lowerOptWords = new int[512];
        int lowerOptIdx = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    long bit = 1L << ((cz << 3) | cx);
                    lowerSolid[cy] |= bit;
                    if (cy >= 3) {
                        lowerFluid[cy] |= bit;
                        lowerOptMask[cy] |= bit;
                        lowerOptWords[lowerOptIdx++] =
                                VolumetricSidecar.packCellOpticalWord4B(
                                        14, 14, 14, 14, 0, 0, VolumetricSidecar.ROLE_FLUID);
                    }
                }
            }
        }
        byte[] lowerSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                lowerSolid,
                                lowerFluid,
                                ~0L,
                                ~0L,
                                lowerOptMask,
                                Arrays.copyOf(lowerOptWords, lowerOptIdx),
                                false));

        long[] upperSolid = new long[8];
        long[] upperFluid = new long[8];
        long[] upperOptMask = new long[8];
        int[] upperOptWords = new int[512];
        int upperOptIdx = 0;
        for (int cy = 0; cy < 8; cy++) {
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    long bit = 1L << ((cz << 3) | cx);
                    upperSolid[cy] |= bit;
                    upperFluid[cy] |= bit;
                    upperOptMask[cy] |= bit;
                    upperOptWords[upperOptIdx++] =
                            VolumetricSidecar.packCellOpticalWord4B(
                                    14, 14, 14, 14, 0, 0, VolumetricSidecar.ROLE_FLUID);
                }
            }
        }
        byte[] upperSidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                upperSolid,
                                upperFluid,
                                ~0L,
                                0L,
                                upperOptMask,
                                Arrays.copyOf(upperOptWords, upperOptIdx),
                                false));

        QuadData seabedTop =
                new QuadData(
                        0,
                        2,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        false,
                        MAT_DIRT,
                        false,
                        0,
                        false,
                        0);
        QuadData waterTop =
                new QuadData(
                        0,
                        7,
                        0,
                        8,
                        8,
                        QuadDirection.UP,
                        3,
                        3,
                        3,
                        3,
                        true,
                        MAT_WATER,
                        true,
                        1,
                        false,
                        8);
        int[] pal = new int[] {0xFFFFFFFF, WATER_TINT};

        List<VclodV5Codec.PageNodeEntry> lod1 = new ArrayList<>();
        // Span sx=0..15 (two L3 super-nodes along X: nx=0 covers sx=0..7, nx=1 covers sx=8..15),
        // sz=0..7.
        for (int sz = 0; sz < 8; sz++) {
            for (int sx = 0; sx < 16; sx++) {
                lod1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 2, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 32,
                                (short) 47,
                                new int[] {seabedTop.packWord0(), seabedTop.packWord1()},
                                new int[0],
                                pal,
                                lowerSidecar));
                lod1.add(
                        new VclodV5Codec.PageNodeEntry(
                                PackedNodeKey.fromSection(0, sx, 3, sz),
                                (byte) 1,
                                (byte) 0,
                                (byte) 0xF0,
                                SectionVisibilityBuilder.ALL_VISIBLE,
                                (short) 48,
                                (short) 63,
                                new int[] {waterTop.packWord0(), waterTop.packWord1()},
                                new int[0],
                                pal,
                                upperSidecar));
            }
        }

        List<VclodV5Codec.PageNodeEntry> lod2 = VclodV5Codec.rollupLodLevel(lod1, 2);
        List<VclodV5Codec.PageNodeEntry> lod3 = VclodV5Codec.rollupLodLevel(lod2, 3);
        assertEquals(2, lod3.size(), "Expected 2 adjacent L3 ocean super-nodes along X");

        long westL3Key = PackedNodeKey.fromSection(3, 0, 0, 0);
        long eastL3Key = PackedNodeKey.fromSection(3, 8, 0, 0);
        VclodV5Codec.PageNodeEntry westL3 =
                lod3.stream().filter(n -> n.nodeKey() == westL3Key).findFirst().orElseThrow();
        VclodV5Codec.PageNodeEntry eastL3 =
                lod3.stream().filter(n -> n.nodeKey() == eastL3Key).findFirst().orElseThrow();

        int spuriousEastWaterWalls = 0;
        for (int i = 0; i + 1 < westL3.packedVoxelQuads().length; i += 2) {
            QuadData q =
                    QuadData.unpack(westL3.packedVoxelQuads()[i], westL3.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.EAST && q.x() == 15 && q.materialId() == MAT_WATER) {
                spuriousEastWaterWalls++;
            }
        }
        int spuriousWestWaterWalls = 0;
        for (int i = 0; i + 1 < eastL3.packedVoxelQuads().length; i += 2) {
            QuadData q =
                    QuadData.unpack(eastL3.packedVoxelQuads()[i], eastL3.packedVoxelQuads()[i + 1]);
            if (q.direction() == QuadDirection.WEST && q.x() == 0 && q.materialId() == MAT_WATER) {
                spuriousWestWaterWalls++;
            }
        }
        assertEquals(
                0,
                spuriousEastWaterWalls,
                "L3 west ocean super-node must emit 0 vertical water walls along shared +X ocean border");
        assertEquals(
                0,
                spuriousWestWaterWalls,
                "L3 east ocean super-node must emit 0 vertical water walls along shared -X ocean border");
    }

    private static boolean isHorizontal(QuadDirection dir) {
        return dir == QuadDirection.EAST
                || dir == QuadDirection.WEST
                || dir == QuadDirection.SOUTH
                || dir == QuadDirection.NORTH;
    }
}
