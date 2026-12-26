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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Red-first TDD regression tests for the 4 empirically verified LOD playtest bugs:
 *
 * <ol>
 *   <li>LOD 2 P0 double-emission Z-fighting, LOD 1 mixed-cell overlapping P0 Z-fighting, and P0
 *       exterior face lighting (vs dark interior corner sampling).
 *   <li>Exposed water losing {@code FLAG_FLUID_INSET} next to a boundary shore block at the same Y,
 *       and water under a full-footprint solid/ice ceiling falsely marking {@code
 *       FLAG_FLUID_INSET}.
 *   <li>Floating island overhang / tapering cliff / canopy leaves emitting single-sided hanging
 *       paper flaps or {@code FLAG_FLOOR_SKIRT_DOWN} curtains into open air.
 *   <li>Geometry Epoch bump {@code 9 -> 10} hard-dropping dirty Epoch-9 disk pages.
 * </ol>
 */
final class LodPlaytestVisualAndLightFixesTest {

    private static final int STONE = 1;
    private static final int WATER = 2;
    private static final int GLASS = 3;
    private static final int PORTAL = 4;
    private static final int ICE_STREAM0 = 5;
    private static final int LEAVES = 6;
    private static final int FLOWER = 7;

    private static final int MAT_STONE = 10;
    private static final int MAT_WATER = 11;
    private static final int MAT_GLASS = 12;
    private static final int MAT_PORTAL = 13;
    private static final int MAT_ICE = 14;
    private static final int MAT_LEAVES = 15;
    private static final int MAT_FLOWER = 16;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        long solid =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.SOIL_SUPPORT.mask();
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
        b.set(
                GLASS,
                BlockStateFlagBit.GLASS_SHELL.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask(),
                0,
                0,
                0.65f,
                new int[] {MAT_GLASS, MAT_GLASS, MAT_GLASS, MAT_GLASS, MAT_GLASS, MAT_GLASS},
                0,
                0,
                0xAA99CCFF,
                0f,
                0f,
                -1L);
        b.set(
                PORTAL,
                BlockStateFlagBit.PORTAL_EMISSIVE.mask() | BlockStateFlagBit.TRANSLUCENT.mask(),
                11,
                0,
                0.90f,
                new int[] {MAT_PORTAL, MAT_PORTAL, MAT_PORTAL, MAT_PORTAL, MAT_PORTAL, MAT_PORTAL},
                0,
                0,
                0xCC9933FF,
                0f,
                0f,
                -1L);
        // Unified Stream-0 ice: TRANSLUCENT + BLOCKS_MOTION + SOIL_SUPPORT, opaqueRatio >= 0.45f,
        // NO GLASS_SHELL.
        b.set(
                ICE_STREAM0,
                BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.SOIL_SUPPORT.mask(),
                0,
                0,
                0.65f,
                new int[] {MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE},
                0,
                0,
                0xFF91B7FD,
                0f,
                0f,
                -1L);
        b.set(
                LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.CUTOUT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.70f,
                new int[] {MAT_LEAVES, MAT_LEAVES, MAT_LEAVES, MAT_LEAVES, MAT_LEAVES, MAT_LEAVES},
                0x3F,
                0,
                0xFF59AE30,
                0f,
                0f,
                -1L);
        b.set(
                FLOWER,
                BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                0,
                0.15f,
                new int[] {MAT_FLOWER, MAT_FLOWER, MAT_FLOWER, MAT_FLOWER, MAT_FLOWER, MAT_FLOWER},
                0,
                0,
                0xFFFF3333,
                0.5f,
                0.4f,
                0L);
        return b.build();
    }

    // -------------------------------------------------------------------------
    // Fix 1A: LOD 2 P0 double-emission Z-fighting & fine1m -> 2m fold P0 offload
    // -------------------------------------------------------------------------

    @Test
    void lod2RollupWithP0CardsSuppressesDuplicateStream0GlassAndHandsOffAtLod3() {
        BlockStateDescriptorTable desc = descriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Glass sheet at y=14 over water y=0..13 (mirrors frozen ocean / glass roof over water).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 14; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
                states[VoxelSectionSnapshot.index(x, 14, z)] = GLASS;
            }
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection l1Sec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        assertTrue(countP0Cards(l1Sec.macroCards16()) > 0, "L1 must emit P0 glass cards");
        assertEquals(
                0,
                countStream0QuadsWithMat(l1Sec.packedVoxelQuads(), MAT_GLASS),
                "L1 must not emit duplicate Stream-0 MAT_GLASS quads when P0 offloads glass");

        VclodV5Codec.PageNodeEntry l1Entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        l1Sec.uniformLight(),
                        l1Sec.visibilityMask(),
                        (short) 48,
                        (short) 63,
                        l1Sec.packedVoxelQuads(),
                        l1Sec.macroCards16(),
                        Arrays.copyOf(l1Sec.biomePalette(), l1Sec.biomePaletteCount()),
                        l1Sec.volumetricSidecar(),
                        false);

        // Also verify fine1m -> 2m folding preserves P0 offload without emitting duplicate Stream-0
        // MAT_GLASS.
        MacroVoxelDownsampler.DownsampledSection fine1mSec =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        snap, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT, null, 3, true);
        VclodV5Codec.PageNodeEntry fine1mEntry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        fine1mSec.uniformLight(),
                        fine1mSec.visibilityMask(),
                        (short) 48,
                        (short) 63,
                        fine1mSec.packedVoxelQuads(),
                        fine1mSec.macroCards16(),
                        Arrays.copyOf(fine1mSec.biomePalette(), fine1mSec.biomePaletteCount()),
                        fine1mSec.volumetricSidecar(),
                        true);
        VclodV5Codec.PageNodeEntry folded2m =
                VclodOctantHydrator.foldSingleFine1mPageNodeTo2m(fine1mEntry);
        assertTrue(
                countP0Cards(folded2m.macroCards16()) > 0,
                "Folded 2m node must retain P0 glass cards");
        assertEquals(
                0,
                countStream0QuadsWithMat(folded2m.packedVoxelQuads(), MAT_GLASS),
                "Folded fine1m -> 2m node with active P0 glass cards must emit 0 duplicate Stream-0 MAT_GLASS quads");

        List<VclodV5Codec.PageNodeEntry> l2List = VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
        assertEquals(1, l2List.size());
        VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
        assertTrue(
                countP0Cards(l2.macroCards16()) > 0, "LOD 2 must retain rolled-up P0 glass cards");
        assertEquals(
                0,
                countStream0QuadsWithMat(l2.packedVoxelQuads(), MAT_GLASS),
                "LOD 2 must NOT emit duplicate Stream-0 MAT_GLASS quads while P0 cards are active (prevents Z-fighting)");

        List<VclodV5Codec.PageNodeEntry> l3List = VclodV5Codec.rollupLodLevel(l2List, 3);
        assertEquals(1, l3List.size());
        VclodV5Codec.PageNodeEntry l3 = l3List.getFirst();
        assertEquals(0, l3.macroCards16().length, "LOD 3 must hand off all P0 cards to Stream 0");
        assertTrue(
                countStream0QuadsWithMat(l3.packedVoxelQuads(), MAT_GLASS) > 0,
                "LOD 3 must restore MAT_GLASS into Stream 0 after P0 handoff");
        for (int i = 0; i + 1 < l3.packedVoxelQuads().length; i += 2) {
            int w0 = l3.packedVoxelQuads()[i];
            int w1 = l3.packedVoxelQuads()[i + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.materialId() == MAT_GLASS && q.direction() == QuadDirection.UP) {
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(w0),
                        "LOD 3 hydrated glass UP face must preserve sky4 == 15");
            }
        }
    }

    // -------------------------------------------------------------------------
    // Fix 1B: LOD 1 mixed-cell Z-fighting & sill-top glass preservation
    // -------------------------------------------------------------------------

    @Test
    void lod1MixedCellWithGlassAndSolidSkipsOverlappingP0CardWhilePreservingSillTopGlass() {
        BlockStateDescriptorTable desc = descriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Cell A (mx=1, my=1, mz=1 -> x=2..3, y=2..3, z=2..3): mixed horizontal stone + glass at
        // SAME y=2
        // -> Stream 0 claims this cell as solid stone up to y=3 (hullTopY=3 > minY=2): P0 MUST NOT
        // overlap!
        states[VoxelSectionSnapshot.index(2, 2, 2)] = STONE;
        states[VoxelSectionSnapshot.index(2, 2, 3)] = STONE;
        states[VoxelSectionSnapshot.index(3, 2, 2)] = GLASS;
        states[VoxelSectionSnapshot.index(3, 2, 3)] = GLASS;

        // Cell B (mx=5, my=1, mz=1 -> x=10..11, y=2..3, z=2..3): stone sill at y=2 (hullTopY=3),
        // glass ONLY at y=3 (minY=3)
        // -> No vertical overlap (hullTopY == minY): P0 window card at y=3 MUST survive!
        for (int dz = 0; dz < 2; dz++) {
            for (int dx = 0; dx < 2; dx++) {
                states[VoxelSectionSnapshot.index(10 + dx, 2, 2 + dz)] = STONE;
                states[VoxelSectionSnapshot.index(10 + dx, 3, 2 + dz)] = GLASS;
            }
        }

        // Cell C (mx=3, my=1, mz=5 -> x=6..7, y=2..3, z=10..11): stone + PORTAL at same y=2 ->
        // portals remain exempt!
        states[VoxelSectionSnapshot.index(6, 2, 10)] = STONE;
        states[VoxelSectionSnapshot.index(6, 2, 11)] = STONE;
        states[VoxelSectionSnapshot.index(7, 2, 10)] = PORTAL;
        states[VoxelSectionSnapshot.index(7, 2, 11)] = PORTAL;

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
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        int[] cards = sec.macroCards16();
        boolean sawCellACoplanarHorizontal = false;
        boolean sawCellAVerticalOutset = false;
        boolean sawCellBHorizontalUp = false;
        boolean sawCellCPortal = false;
        for (int i = 0; i + 3 < cards.length; i += MacroCard16.INT_STRIDE) {
            int w0 = cards[i];
            int w1 = cards[i + 1];
            int w3 = cards[i + 3];
            int mat = MacroCard16.unpackRuntimeMatId16(w1, w3);
            int orient = MacroCard16.unpackOrient3(w0);
            int bias = MacroCard16.unpackBiasMode2(w0);
            int oxM = MacroCard16.unpackOxQ(w0) / MacroCard16.UNITS_PER_METER;
            int oyM = MacroCard16.unpackOyQ(w0) / MacroCard16.UNITS_PER_METER;
            int ozM = MacroCard16.unpackOzQ(w0) / MacroCard16.UNITS_PER_METER;
            if (oxM >= 2
                    && oxM <= 4
                    && oyM >= 2
                    && oyM <= 4
                    && ozM >= 2
                    && ozM <= 4
                    && mat == MAT_GLASS) {
                if (orient == QuadDirection.UP.dir() || orient == QuadDirection.DOWN.dir()) {
                    sawCellACoplanarHorizontal = true;
                } else if (bias == MacroCard16.BIAS_HULL_OUTSET) {
                    sawCellAVerticalOutset = true;
                }
            }
            if (oxM >= 10
                    && oxM <= 12
                    && oyM >= 3
                    && oyM <= 4
                    && ozM >= 2
                    && ozM <= 4
                    && mat == MAT_GLASS
                    && orient == QuadDirection.UP.dir()) {
                sawCellBHorizontalUp = true;
            }
            if (mat == MAT_PORTAL) {
                sawCellCPortal = true;
            }
        }
        assertFalse(
                sawCellACoplanarHorizontal,
                "Mixed-cell horizontal glass overlapping Stream-0 stone must emit 0 coplanar UP/DOWN P0 cards");
        assertTrue(
                sawCellAVerticalOutset,
                "Mixed-cell vertical window facade must still emit +1/16m BIAS_HULL_OUTSET P0 card");
        assertTrue(
                sawCellBHorizontalUp,
                "Glass sitting strictly above a 1m stone sill (minY >= hullTopY) must keep its UP P0 card");
        assertTrue(
                sawCellCPortal, "Portal P0 cards must remain exempt from mixed-cell suppression");
    }

    // -------------------------------------------------------------------------
    // Fix 1C: P0 exterior face lighting
    // -------------------------------------------------------------------------

    @Test
    void p0GlassCardsSampleDirectionalExteriorFaceLightInsteadOfDarkInteriorCorner() {
        BlockStateDescriptorTable desc = descriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // 2x2 glass pane at x=4..5, y=4, z=4..5.
        // Interior glass voxels carry dark/attenuated corner light (sky=0 at (4,4,4), sky=14
        // elsewhere).
        // Open sky above (y=5) has sky=15, blk=0. Interior room below (y=3) has sky=4, blk=12.
        for (int z = 4; z <= 5; z++) {
            for (int x = 4; x <= 5; x++) {
                states[VoxelSectionSnapshot.index(x, 4, z)] = GLASS;
                light[VoxelSectionSnapshot.index(x, 4, z)] = (byte) 0xE0;
                light[VoxelSectionSnapshot.index(x, 5, z)] = (byte) 0xF0;
                light[VoxelSectionSnapshot.index(x, 3, z)] = (byte) ((4 << 4) | 12);
            }
        }
        light[VoxelSectionSnapshot.index(4, 4, 4)] = 0x00; // Worst-case dark interior corner!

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
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection sec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        int[] cards = sec.macroCards16();
        boolean sawUp = false;
        boolean sawDown = false;
        for (int i = 0; i + 3 < cards.length; i += MacroCard16.INT_STRIDE) {
            int orient = MacroCard16.unpackOrient3(cards[i]);
            int w3 = cards[i + 3];
            int sky = MacroCard16.unpackSky4(w3);
            int blk = MacroCard16.unpackBlk4(w3);
            if (orient == QuadDirection.UP.dir()) {
                sawUp = true;
                assertEquals(
                        15,
                        sky,
                        "P0 glass +Y card must sample exterior sky=15 above (not dark corner 0)");
            } else if (orient == QuadDirection.DOWN.dir()) {
                sawDown = true;
                assertEquals(4, sky, "P0 glass -Y card must sample exterior room sky=4 below");
                assertEquals(12, blk, "P0 glass -Y card must sample exterior room blk=12 below");
            }
        }
        assertTrue(sawUp && sawDown, "Expected both UP and DOWN P0 glass cards");
    }

    // -------------------------------------------------------------------------
    // Fix 2: Water boundary shore inset + water under ice/solid ceiling seal
    // -------------------------------------------------------------------------

    @Test
    void exposedWaterNextToBoundaryShoreKeepsFluidInsetAndWaterUnderSolidCeilingIsSealed() {
        BlockStateDescriptorTable desc = descriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Open ocean at y=0..14 across the section, with ONE boundary shore STONE block at (x=15,
        // y=14, z=6)
        // matching the exact Image 4 cell [4926..4928, 4198..4200] geometry (3 water + 1 shore
        // stone at y=14).
        for (int y = 0; y <= 14; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
            }
        }
        states[VoxelSectionSnapshot.index(15, 14, 6)] = STONE;

        // Also place Stream-0 ICE sheet at y=14 covering cell (mx=2, mz=2 -> x=4..5, z=4..5)
        // so the water directly beneath it in cell (mx=2, my=6, mz=2 -> y=12..13) has 100% ice
        // ceiling above!
        for (int z = 4; z <= 5; z++) {
            for (int x = 4; x <= 5; x++) {
                states[VoxelSectionSnapshot.index(x, 14, z)] = ICE_STREAM0;
            }
        }

        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        3,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        // 1. Boundary shore-adjacent water cell (mx=7, my=7, mz=3): must stay fluid AND keep
        // FLAG_FLUID_INSET!
        int shoreWaterIdx = grid.index(7, 7, 3);
        assertTrue(
                grid.isFluid(shoreWaterIdx),
                "Boundary cell with 3/4 water + 1 shore stone at y=14 must stay fluid");
        assertTrue(
                grid.isFluidInset(shoreWaterIdx),
                "Exposed water cell touching a boundary shore block at the same Y must KEEP FLAG_FLUID_INSET (no +0.112m raised tile)");
        assertEquals(
                8,
                grid.topDrop4(shoreWaterIdx),
                "Water at y=14 inside 2m cell y=14..15 must keep drop4=8");

        // 2. Water cell (mx=2, my=6, mz=2 -> y=12..13) directly beneath 100% Stream-0 ice ceiling
        // at y=14:
        //    must NOT mark FLAG_EXPOSED_WATER_TOP or FLAG_FLUID_INSET (seals flush up to Y=62.000,
        // zero 0.112m undercut slit).
        int underIceWaterIdx = grid.index(2, 6, 2);
        assertTrue(grid.isFluid(underIceWaterIdx));
        assertEquals(
                0,
                grid.flags[underIceWaterIdx] & MacroCellAggregator.FLAG_EXPOSED_WATER_TOP,
                "Water completely covered by an ice ceiling at y=14 must NOT set FLAG_EXPOSED_WATER_TOP");
        assertFalse(
                grid.isFluidInset(underIceWaterIdx),
                "Water completely covered by an ice ceiling at y=14 must NOT set FLAG_FLUID_INSET");

        // 3. Defense-in-depth mesher guard: adjacent fluid cells with mismatched fluidInset (false
        // vs true)
        //    must NOT cull the side face between them so waterfall-to-surface transitions never
        // open a 0.112m slit.
        MacroCellAggregator.MacroCellGridSoa pair = new MacroCellAggregator.MacroCellGridSoa(512);
        pair.reset(1, 8, 2);
        int fallIdx = pair.index(3, 3, 3);
        int surfIdx = pair.index(4, 3, 3);
        int baseFluid =
                MacroCellAggregator.FLAG_SOLID
                        | MacroCellAggregator.FLAG_FLUID
                        | MacroCellAggregator.FLAG_TRANSLUCENT_FLUID;
        pair.setUniformMats(fallIdx, MAT_WATER, MAT_WATER, 0x3F);
        pair.setCellMetrics(
                fallIdx,
                baseFluid,
                WATER_TINT,
                WATER_TINT,
                WATER_TINT,
                0,
                0,
                0,
                0,
                0,
                15,
                0.8f,
                1.0f,
                0.7f,
                0.7f,
                1f,
                1f,
                1f,
                1f,
                0f);
        pair.setUniformMats(surfIdx, MAT_WATER, MAT_WATER, 0x3F);
        pair.setCellMetrics(
                surfIdx,
                baseFluid
                        | MacroCellAggregator.FLAG_EXPOSED_WATER_TOP
                        | MacroCellAggregator.FLAG_FLUID_INSET,
                WATER_TINT,
                WATER_TINT,
                WATER_TINT,
                0,
                0,
                0,
                0,
                0,
                15,
                0.8f,
                1.0f,
                0.7f,
                0.7f,
                1f,
                1f,
                1f,
                1f,
                0f);
        MacroVoxelDownsampler.DownsampledSection pairSec =
                MacroSectionMesher.emitMacroSectionSoa(
                        1, pair, null, desc, null, GRASS_TINT, FOLIAGE_TINT, false);
        boolean sawEastStepSide = false;
        for (int i = 0; i < pairSec.quadCount(); i++) {
            QuadData q =
                    QuadData.unpack(
                            pairSec.packedVoxelQuads()[i * 2],
                            pairSec.packedVoxelQuads()[i * 2 + 1]);
            if (q.direction() == QuadDirection.EAST && q.x() == 3 && q.y() == 3 && q.z() == 3) {
                sawEastStepSide = true;
            }
        }
        assertTrue(
                sawEastStepSide,
                "Non-inset fluid cell adjacent to inset fluid cell must emit EAST side face to close the 0.112m step");
    }

    // -------------------------------------------------------------------------
    // Fix 3: Floating island overhang & canopy anti-flap skirts
    // -------------------------------------------------------------------------

    @Test
    void floatingIslandOverhangAndCanopyEmitZeroHangingPaperFlapsWhileGroundedCliffsSeal() {
        BlockStateDescriptorTable desc = descriptors();
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Case A: Floating 1-block-thick dirt/stone lip at y=2 (my=1, selfDrop=1 > 0) on EAST
        // boundary (x=14..15),
        // with OPEN AIR below (y=0..1) and OPEN AIR behind (x=12..13, y=0..1).
        // Must emit ZERO hanging synthetic side quads at y=0!
        int[] floatingLip = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 4; z < 12; z++) {
            floatingLip[VoxelSectionSnapshot.index(14, 2, z)] = STONE;
            floatingLip[VoxelSectionSnapshot.index(15, 2, z)] = STONE;
        }
        VoxelSectionSnapshot lipSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        12,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        floatingLip,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection lipSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        lipSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        for (int i = 0; i < lipSec.quadCount(); i++) {
            int w0 = lipSec.packedVoxelQuads()[i * 2];
            int w1 = lipSec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.EAST) {
                assertTrue(
                        q.y() >= 1,
                        "Floating 1m overhang lip (selfDrop>0, air below & behind) must NOT hang a paper-thin quad at y=0 (saw y="
                                + q.y()
                                + ")");
                assertEquals(
                        0,
                        w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                        "Floating 1m overhang lip must emit 0 FLAG_FLOOR_SKIRT_DOWN curtains");
            }
        }

        // Case B: Tapering floating island bottom at v=0 (y=0..1, x=14..15), where y=-1 below has
        //   (i) stone ONLY on the inward side (lx=14) while the outer EAST cliff face (lx=15) sits
        // over AIR, AND
        //   (ii) a stray FLOWER in y=-1 at lx=15!
        // Must emit ZERO FLAG_FLOOR_SKIRT_DOWN curtains on EAST!
        int[] taperingOverhang = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 4; z < 12; z++) {
            taperingOverhang[VoxelSectionSnapshot.index(14, 0, z)] = STONE;
            taperingOverhang[VoxelSectionSnapshot.index(15, 0, z)] = STONE;
            taperingOverhang[VoxelSectionSnapshot.index(14, 1, z)] = STONE;
            taperingOverhang[VoxelSectionSnapshot.index(15, 1, z)] = STONE;
            taperingOverhang[VoxelSectionSnapshot.index(14, -1, z)] = STONE; // inward rock only
            taperingOverhang[VoxelSectionSnapshot.index(15, -1, z)] =
                    FLOWER; // non-solid flora at outer edge!
        }
        VoxelSectionSnapshot taperSnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        12,
                        0,
                        1L,
                        1L,
                        false,
                        0x3F,
                        true,
                        taperingOverhang,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection taperSec =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        taperSnap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        for (int i = 0; i < taperSec.quadCount(); i++) {
            int w0 = taperSec.packedVoxelQuads()[i * 2];
            int w1 = taperSec.packedVoxelQuads()[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.EAST && q.y() == 0) {
                assertEquals(
                        0,
                        w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                        "Tapering overhang with no solid terrain beneath outer EAST face must emit 0 FLAG_FLOOR_SKIRT_DOWN");
            }
        }

        // Case C: Tree canopy leaves at v=0 on EAST boundary above solid stone at y=-1 (with
        // boundary stone neighbor):
        // Canopy cells must NEVER stamp FLAG_FLOOR_SKIRT_DOWN!
        int[] borderLeaves = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 4; z < 8; z++) {
            for (int x = 14; x < 16; x++) {
                borderLeaves[VoxelSectionSnapshot.index(x, 0, z)] = LEAVES;
                borderLeaves[VoxelSectionSnapshot.index(x, 1, z)] = LEAVES;
                borderLeaves[VoxelSectionSnapshot.index(x, -1, z)] = STONE;
            }
        }
        // Single boundary solid voxel in the cell to give hasBoundarySolidAnchor while leaves still
        // win as canopy?
        // Actually leaves win when canopy.samples > solidTotal and !hasBoundarySolid; test direct
        // grid with FLAG_CANOPY + FLAG_BOUNDARY_SOLID_ANCHOR.
        MacroCellAggregator.MacroCellGridSoa canopyGrid =
                new MacroCellAggregator.MacroCellGridSoa(512);
        canopyGrid.reset(1, 8, 2);
        int cIdx = canopyGrid.index(7, 0, 2);
        canopyGrid.setUniformMats(cIdx, MAT_LEAVES, MAT_LEAVES, 0x3F);
        canopyGrid.setCellMetrics(
                cIdx,
                MacroCellAggregator.FLAG_SOLID
                        | MacroCellAggregator.FLAG_CANOPY
                        | MacroCellAggregator.FLAG_BOUNDARY_SOLID_ANCHOR,
                FOLIAGE_TINT,
                FOLIAGE_TINT,
                FOLIAGE_TINT,
                3,
                0,
                0,
                0,
                0,
                0,
                0.8f,
                1.0f,
                0f,
                0f,
                1f,
                1f,
                1f,
                1f,
                1f);
        VoxelSectionSnapshot canopySnap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        12,
                        0,
                        1L,
                        1L,
                        false,
                        0,
                        true,
                        borderLeaves,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection canopySec =
                MacroSectionMesher.emitMacroSectionSoa(
                        1, canopyGrid, canopySnap, desc, null, GRASS_TINT, FOLIAGE_TINT, false);
        for (int i = 0; i < canopySec.quadCount(); i++) {
            int w1 = canopySec.packedVoxelQuads()[i * 2 + 1];
            assertEquals(
                    0,
                    w1 & QuadData.FLAG_FLOOR_SKIRT_DOWN,
                    "Canopy leaf cells must NEVER emit FLAG_FLOOR_SKIRT_DOWN skirts");
        }
    }

    // -------------------------------------------------------------------------
    // Fix 4D: Geometry Epoch 10 hard-drop of dirty Epoch-9 disk pages
    // -------------------------------------------------------------------------

    @Test
    void geometryEpochBumpedToTenHardDropsEpochNinePages() {
        assertEquals(
                13,
                VclodV5Codec.CURRENT_GEOMETRY_EPOCH,
                "CURRENT_GEOMETRY_EPOCH must bump to 13 so stale Epoch-12 log_top caches hard-drop cleanly");
        ByteBuffer hdr =
                ByteBuffer.allocate(VclodV5Codec.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        VclodV5Codec.writeHeader(hdr, 0, 9, 0x1234L, 1, 64, 0x5678);
        VclodV5Codec.PageHeader parsed =
                VclodV5Codec.parseAndValidateHeader(
                        hdr, 0, VclodV5Codec.CURRENT_GEOMETRY_EPOCH, 0x1234L);
        assertEquals(VclodV5Codec.HeaderStatus.HARD_DROP_GEOMETRY_EPOCH, parsed.status());
    }

    private static int countP0Cards(int[] cards) {
        int count = 0;
        for (int i = 0; i + 3 < cards.length; i += MacroCard16.INT_STRIDE) {
            if (MacroCard16.unpackPrio2(cards[i + 3]) == MacroCard16.PRIO_P0_GLASS_PORTAL) {
                count++;
            }
        }
        return count;
    }

    private static int countStream0QuadsWithMat(int[] vq, int matId) {
        int count = 0;
        for (int i = 0; i + 1 < vq.length; i += 2) {
            if (QuadData.unpack(vq[i], vq[i + 1]).materialId() == matId) {
                count++;
            }
        }
        return count;
    }
}
