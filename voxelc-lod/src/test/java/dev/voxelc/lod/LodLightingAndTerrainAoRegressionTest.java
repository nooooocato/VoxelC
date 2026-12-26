package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * L0 regression tests for Epoch-8 LOD lighting fidelity and zero-cost macro terrain crease AO:
 *
 * <ol>
 *   <li>Dark underground and bedrock nodes rolled {@code LOD 1 -> 2 -> 3 -> 4} never fabricate
 *       phantom {@code blk4 = 4} glow from {@link VolumetricSidecar#extractFromParentGridSummary}.
 *   <li>Lava above solid bedrock at {@code y = -64} never bleeds {@code blk4 > 0} out the dark
 *       outer {@code DOWN} face across {@code LOD 1 -> 2 -> 3 -> 4}.
 *   <li>{@link MacroCard16#expandCardToGeneralQuadBuffer} packs {@code (blk4 & 0xF) | ((sky4 & 0xF)
 *       << 8)} matching {@link GeneralQuadLayout} without an extra {@code << 4} fullbright clamp.
 *   <li>Surface shadow gradients average exposed directional {@code sky4} across octants instead of
 *       max-washing to flat {@code sky = 15}.
 *   <li>Macro terrain crease AO shades concave terrain corners in {@code porosityAo2} ({@code
 *       3/2/1}) while preserving fluid {@code seabedHue2}, glass, and emissive blocks untouched.
 * </ol>
 */
final class LodLightingAndTerrainAoRegressionTest {

    private static final int BEDROCK = 1;
    private static final int STONE = 2;
    private static final int LAVA = 3;
    private static final int WATER = 4;
    private static final int SAND = 5;
    private static final int GLASS = 6;
    private static final int GLOWSTONE = 7;
    private static final int SPRUCE_LEAVES = 8;
    private static final int SNOW_LAYER = 9;

    private static final int MAT_BEDROCK = 21;
    private static final int MAT_STONE = 22;
    private static final int MAT_LAVA = 23;
    private static final int MAT_WATER = 24;
    private static final int MAT_SAND = 25;
    private static final int MAT_GLASS = 26;
    private static final int MAT_GLOWSTONE = 27;
    private static final int MAT_LEAVES = 28;
    private static final int MAT_SNOW = 29;

    private static final int GRASS_TINT = 0xFF79C05A;
    private static final int FOLIAGE_TINT = 0xFF59AE30;
    private static final int WATER_TINT = 0xFF3F76E4;

    private static BlockStateDescriptorTable buildDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        long solid = BlockStateFlagBit.FULL_OPAQUE_CUBE.mask();
        b.set(BEDROCK, solid, 0, 0, 1.0f, uniformMats(MAT_BEDROCK), 0, 0, 0xFF555555, 0f, 0f, -1L);
        b.set(STONE, solid, 0, 0, 1.0f, uniformMats(MAT_STONE), 0, 0, 0xFF7F7F7F, 0f, 0f, -1L);
        b.set(
                LAVA,
                BlockStateFlagBit.FLUID.mask() | BlockStateFlagBit.EMISSIVE_RENDERING.mask(),
                15,
                0,
                1.0f,
                uniformMats(MAT_LAVA),
                0,
                0,
                0xFFFF6400,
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
                uniformMats(MAT_WATER),
                0x3F,
                0,
                0xFFB8B8B8,
                0f,
                0f,
                -1L);
        b.set(SAND, solid, 0, 0, 1.0f, uniformMats(MAT_SAND), 0, 0, 0xFFE3D5A3, 0f, 0f, -1L);
        b.set(
                GLASS,
                BlockStateFlagBit.TRANSLUCENT.mask() | BlockStateFlagBit.GLASS_SHELL.mask(),
                0,
                0,
                0.25f,
                uniformMats(MAT_GLASS),
                0,
                0,
                0xFFDCEEFF,
                0f,
                0f,
                -1L);
        b.set(
                GLOWSTONE,
                solid | BlockStateFlagBit.EMISSIVE_RENDERING.mask(),
                15,
                0,
                1.0f,
                uniformMats(MAT_GLOWSTONE),
                0,
                0,
                0xFFFFD87A,
                0f,
                0f,
                -1L);
        b.set(
                SPRUCE_LEAVES,
                BlockStateFlagBit.FOLIAGE_CANOPY.mask()
                        | BlockStateFlagBit.NATURAL_LEAVES.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.72f,
                uniformMats(MAT_LEAVES),
                0x3F,
                0,
                0xFF6A8A62,
                0f,
                0f,
                -1L);
        b.set(
                SNOW_LAYER,
                BlockStateFlagBit.THIN_OVERLAY.mask(),
                0,
                0,
                0.125f,
                uniformMats(MAT_SNOW),
                0,
                0,
                0xFFF4F8FA,
                0f,
                0f,
                -1L);
        return b.build();
    }

    private static int[] uniformMats(int mat) {
        return new int[] {mat, mat, mat, mat, mat, mat};
    }

    @Test
    void darkUndergroundAndBedrockStayBlkZeroThroughLod4() {
        long[] solid8 = new long[8];
        Arrays.fill(solid8, 0, 6, ~0L);
        byte[] sidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));

        int[] darkQuads = {
            QuadData.packWord0Raw(0, 0, 0, 8, 8, QuadDirection.DOWN.dir(), 0x00, false),
            QuadData.packWord1Raw(MAT_BEDROCK, false, false, 0, 3, 0),
            QuadData.packWord0Raw(0, 5, 0, 8, 8, QuadDirection.UP.dir(), 0x00, false),
            QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0)
        };
        VclodV5Codec.PageNodeEntry l1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0x00,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) -64,
                        (short) -49,
                        darkQuads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        sidecar,
                        false);

        List<VclodV5Codec.PageNodeEntry> cur = List.of(l1);
        for (int lod = 2; lod <= 4; lod++) {
            cur = VclodV5Codec.rollupLodLevel(cur, lod);
            assertEquals(1, cur.size(), "Expected single rolled node at LOD " + lod);
            int[] vq = cur.getFirst().packedVoxelQuads();
            assertTrue(vq.length >= 2, "Expected surviving quads at LOD " + lod);
            for (int q = 0; q + 1 < vq.length; q += 2) {
                assertEquals(
                        0,
                        QuadData.unpackMacroBlk4(vq[q]),
                        "Dark underground node at LOD "
                                + lod
                                + " must never fabricate blk4 > 0: "
                                + QuadData.unpack(vq[q], vq[q + 1]));
                assertEquals(
                        0,
                        QuadData.unpackMacroSky4(vq[q]),
                        "Dark underground node at LOD " + lod + " must stay sky4 == 0");
            }
        }
    }

    @Test
    void lavaAboveBedrockDoesNotBleedThroughDownFaceAcrossLod1ToLod4() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];

        // World bottom section sy=-4 (Y=-64..-49):
        // y=0..1: solid dark bedrock (blk=0, sky=0) with dark void below (y=-1: air, light=0x00).
        // y=2..3: glowing lava pool (blk=15, sky=0); y=4..15: cave air illuminated by lava
        // (blk=15..6, sky=0).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, 0, z)] = BEDROCK;
                states[VoxelSectionSnapshot.index(x, 1, z)] = BEDROCK;
                states[VoxelSectionSnapshot.index(x, 2, z)] = LAVA;
                states[VoxelSectionSnapshot.index(x, 3, z)] = LAVA;
                light[VoxelSectionSnapshot.index(x, -1, z)] = 0x00;
                light[VoxelSectionSnapshot.index(x, 0, z)] = 0x00;
                light[VoxelSectionSnapshot.index(x, 1, z)] = 0x00;
                light[VoxelSectionSnapshot.index(x, 2, z)] = 0x0F;
                light[VoxelSectionSnapshot.index(x, 3, z)] = 0x0F;
                for (int y = 4; y < 16; y++) {
                    light[VoxelSectionSnapshot.index(x, y, z)] = (byte) Math.max(0, 15 - (y - 3));
                }
            }
        }
        VoxelSectionSnapshot snap =
                VoxelSectionSnapshot.withNeighborOctants(
                        0,
                        -4,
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

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        assertDownFaceDarkAndLavaUpBright(lod1.packedVoxelQuads(), "LOD 1");

        VclodV5Codec.PageNodeEntry l1Node =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, -4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        lod1.uniformLight(),
                        lod1.visibilityMask(),
                        (short) -64,
                        (short) -49,
                        lod1.packedVoxelQuads(),
                        lod1.macroCards16(),
                        Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount()),
                        lod1.volumetricSidecar(),
                        false);

        List<VclodV5Codec.PageNodeEntry> cur = List.of(l1Node);
        for (int lod = 2; lod <= 4; lod++) {
            cur = VclodV5Codec.rollupLodLevel(cur, lod);
            assertEquals(1, cur.size());
            assertDownFaceDarkAndLavaUpBright(cur.getFirst().packedVoxelQuads(), "LOD " + lod);
        }
    }

    private static void assertDownFaceDarkAndLavaUpBright(int[] vq, String label) {
        boolean sawDown = false;
        boolean sawUpLava = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            int blk = QuadData.unpackMacroBlk4(vq[q]);
            if (qd.direction() == QuadDirection.DOWN) {
                sawDown = true;
                assertEquals(
                        0, blk, label + ": dark bedrock DOWN face must not bleed lava blk4: " + qd);
            } else if (qd.direction() == QuadDirection.UP && qd.materialId() == MAT_LAVA) {
                sawUpLava = true;
                assertEquals(15, blk, label + ": exposed lava UP face must stay blk4 == 15: " + qd);
            }
        }
        assertTrue(sawDown, label + ": expected surviving bedrock DOWN face");
        assertTrue(sawUpLava, label + ": expected surviving lava UP face");
    }

    @Test
    void macroCard16ExpansionPacksBlockAndSkyLightWithoutExtraLeftShift() {
        int[][] cases = {
            {0, 0},
            {3, 7},
            {1, 15},
            {15, 0},
            {12, 9}
        };
        ByteBuffer dst =
                ByteBuffer.allocate(GeneralQuadLayout.BYTE_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        for (int[] c : cases) {
            int blk4 = c[0];
            int sky4 = c[1];
            int w0 = MacroCard16.packW0(4, 8, 12, 4, MacroCard16.BIAS_NONE);
            int w1 = MacroCard16.packW1(8, 8, 42, GeneralQuadLayout.LAYER_CUTOUT, true, false);
            int w2 = MacroCard16.packW2(0xFFFFFF, 0);
            int w3 =
                    MacroCard16.packW3(
                            sky4,
                            blk4,
                            0,
                            0,
                            0,
                            MacroCard16.PRIO_P1_FENCE_GRATE,
                            0,
                            false,
                            false,
                            GeneralQuadLayout.ALPHA_CUTOFF_0_5);
            dst.clear();
            MacroCard16.expandCardToGeneralQuadBuffer(w0, w1, w2, w3, 42, dst);
            dst.flip();
            GeneralQuadLayout.GeneralQuad gq = GeneralQuadLayout.readFrom(dst, 0);
            int packedLight = gq.packedLight();
            assertEquals(
                    blk4,
                    packedLight & 0xFF,
                    "GeneralQuad packedLight[7:0] must store raw blk4 in [0..15] without << 4");
            assertEquals(
                    sky4,
                    (packedLight >>> 8) & 0xFF,
                    "GeneralQuad packedLight[15:8] must store raw sky4 in [0..15] without << 4");
        }
    }

    @Test
    void surfaceShadowGradientAveragesSkyLightInsteadOfMaxWashingToFullbright() {
        long[] solid8 = new long[8];
        Arrays.fill(solid8, 0, 2, ~0L);
        byte[] sidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, new long[8], new int[0], false));

        // 8x8 ground plane at y=1 split into alternating 1-cell shadow strips (sky=4) and sunlit
        // strips (sky=14).
        // Each 2x2x2 parent cell sees 2 shadow UP cells (sky=4) + 2 sunlit UP cells (sky=14) ->
        // mean = 9.
        int[] quads = new int[8 * 2];
        for (int x = 0; x < 8; x++) {
            int sky = (x & 1) == 0 ? 4 : 14;
            quads[x * 2] =
                    QuadData.packWord0Raw(x, 1, 0, 1, 8, QuadDirection.UP.dir(), sky << 4, false);
            quads[x * 2 + 1] = QuadData.packWord1Raw(MAT_STONE, false, false, 0, 3, 0);
        }
        VclodV5Codec.PageNodeEntry l1 =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 4, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xE0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 64,
                        (short) 79,
                        quads,
                        new int[0],
                        new int[] {0xFFFFFFFF},
                        sidecar,
                        false);

        List<VclodV5Codec.PageNodeEntry> l2 = VclodV5Codec.rollupLodLevel(List.of(l1), 2);
        assertEquals(1, l2.size());
        assertAveragedUpSky(l2.getFirst().packedVoxelQuads(), "LOD 2");

        List<VclodV5Codec.PageNodeEntry> l3 = VclodV5Codec.rollupLodLevel(l2, 3);
        assertEquals(1, l3.size());
        assertAveragedUpSky(l3.getFirst().packedVoxelQuads(), "LOD 3");
    }

    private static void assertAveragedUpSky(int[] vq, String label) {
        boolean sawUp = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP) {
                sawUp = true;
                int sky = QuadData.unpackMacroSky4(vq[q]);
                assertTrue(
                        sky >= 8 && sky <= 10,
                        label
                                + ": half-shadowed (4) / half-sunlit (14) UP face must average near 9, got sky="
                                + sky);
            }
        }
        assertTrue(sawUp, label + ": expected surviving UP quad");
    }

    @Test
    void macroTerrainCreaseAoShadesConcaveCornersWhilePreservingFluidHueGlassAndEmissive() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        // Floor across entire section at y=0..1 (macro row cy=0):
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
                states[VoxelSectionSnapshot.index(x, 1, z)] = STONE;
            }
        }
        // Build raised walls at y=2..3 (macro row cy=1):
        // 1. Open plateau at macro cell (cx=1, cy=0, cz=1) -> 0 cardinal raised walls -> porAo2 ==
        // 3.
        // 2. Concave pit at macro cell (cx=5, cy=0, cz=5) surrounded by 4 solid stone walls at
        //    (4,1,5), (6,1,5), (5,1,4), (5,1,6) -> 4 raised walls -> porAo2 == 1.
        //    Adjacent ledge at (cx=3, cy=0, cz=5) borders wall (4,1,5) -> 1 raised wall -> porAo2
        // == 2.
        int[][] pitWalls = {{4, 5}, {6, 5}, {5, 4}, {5, 6}};
        for (int[] w : pitWalls) {
            fillMacroCell(states, w[0], 1, w[1], STONE);
        }
        // 3. Glowstone embedded in a 4-wall concave pit at (cx=2, cy=0, cz=5) -> must stay porAo2
        // == 3!
        fillMacroCell(states, 2, 0, 5, GLOWSTONE);
        int[][] glowWalls = {{1, 5}, {3, 5}, {2, 4}, {2, 6}};
        for (int[] w : glowWalls) {
            fillMacroCell(states, w[0], 1, w[1], STONE);
        }
        // 4. Water pool over warm sand at (cx=1, cy=1, cz=6) -> porAo2 must encode seabedHue2 == 0
        // (warm sand), NOT 3!
        fillMacroCell(states, 1, 0, 6, SAND);
        fillMacroCell(states, 1, 1, 6, WATER);
        // 5. Glass cell directly in Stream-0 grid (e.g., LOD 3 handoff) inside a 4-wall stone pit
        // -> must stay porAo2 == 3!
        MacroCellAggregator.MacroCellGridSoa glassPitGrid =
                new MacroCellAggregator.MacroCellGridSoa(512);
        glassPitGrid.reset(3, 8, 2);
        int solidFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
        int glassFlags = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_GLASS;
        int glassIdx = glassPitGrid.index(3, 1, 3);
        glassPitGrid.setUniformMats(glassIdx, MAT_GLASS, MAT_GLASS, 0);
        glassPitGrid.setCellMetrics(
                glassIdx,
                glassFlags,
                0xFFFFFFFF,
                0xFFFFFFFF,
                0xFFDCEEFF,
                3,
                0,
                0,
                0,
                0,
                0,
                0.35f,
                1.0f,
                0f,
                0f,
                1.0f,
                1.0f,
                1.0f,
                1.0f,
                0.0f);
        int[][] directWalls = {{2, 3}, {4, 3}, {3, 2}, {3, 4}};
        for (int[] w : directWalls) {
            int wi = glassPitGrid.index(w[0], 2, w[1]);
            glassPitGrid.setUniformMats(wi, MAT_STONE, MAT_STONE, 0);
            glassPitGrid.setCellMetrics(
                    wi,
                    solidFlags,
                    0xFFFFFFFF,
                    0xFFFFFFFF,
                    0xFF7F7F7F,
                    3,
                    0,
                    0,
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
        MacroVoxelDownsampler.DownsampledSection glassLod3 =
                MacroSectionMesher.emitMacroSectionSoa(
                        3, glassPitGrid, null, desc, null, GRASS_TINT, FOLIAGE_TINT, false);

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
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);

        Integer openAo = findUpPorosityAo(lod1.packedVoxelQuads(), 1, 0, 1, MAT_STONE);
        Integer ledgeAo = findUpPorosityAo(lod1.packedVoxelQuads(), 3, 0, 4, MAT_STONE);
        Integer pitAo = findUpPorosityAo(lod1.packedVoxelQuads(), 5, 0, 5, MAT_STONE);
        Integer glowAo = findUpPorosityAo(lod1.packedVoxelQuads(), 2, 0, 5, MAT_GLOWSTONE);
        Integer glassAo = findUpPorosityAo(glassLod3.packedVoxelQuads(), 3, 1, 3, MAT_GLASS);
        Integer waterHue = findUpPorosityAo(lod1.packedVoxelQuads(), 1, 1, 6, MAT_WATER);

        assertEquals(
                3, openAo, "Open flat stone plateau must stay full brightness porosityAo2 == 3");
        assertEquals(
                2,
                ledgeAo,
                "Stone next to raised cliff wall must receive crease AO porosityAo2 == 2");
        assertEquals(
                1,
                pitAo,
                "Stone inside 4-wall concave pit must receive deep crease AO porosityAo2 == 1");
        assertEquals(3, glowAo, "Emissive glowstone inside pit must stay porosityAo2 == 3");
        assertEquals(3, glassAo, "Glass block inside pit must stay porosityAo2 == 3");
        assertEquals(
                0, waterHue, "Water over warm sand must preserve seabedHue2 == 0 in porosityAo2");
    }

    @Test
    void waterUnderOverhangDoesNotBleedHighSkyAndDeepWaterAlphaClampsBelow255() {
        int deepBrightWater = MacroCellAggregator.encodeMacroWaterArgb(WATER_TINT, 0xFFFFFFFF, 15);
        assertEquals(
                0xFE,
                (deepBrightWater >>> 24) & 0xFF,
                "Deep bright macro water alpha must clamp <= 0xFE so VclodV5Codec never treats it as 0xFF terrain");

        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        // Water at y=2 (1-block drop -> drop4=8 inside LOD1 cy=1), shaded air y=3 (sky=2), solid
        // roof y=4, sunlit y=5+ (sky=15).
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                states[VoxelSectionSnapshot.index(x, 0, z)] = SAND;
                states[VoxelSectionSnapshot.index(x, 1, z)] = SAND;
                states[VoxelSectionSnapshot.index(x, 2, z)] = WATER;
                states[VoxelSectionSnapshot.index(x, 4, z)] = STONE;
                light[VoxelSectionSnapshot.index(x, 2, z)] = 0x20;
                light[VoxelSectionSnapshot.index(x, 3, z)] = 0x20;
                light[VoxelSectionSnapshot.index(x, 4, z)] = 0x00;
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
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        boolean sawWater = false;
        int[] vq = lod1.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP && qd.materialId() == MAT_WATER) {
                sawWater = true;
                assertEquals(
                        2,
                        QuadData.unpackMacroSky4(vq[q]),
                        "Shaded water (drop4=8) under overhang roof must stay sky4==2 without y0+1 bleed");
            }
        }
        assertTrue(sawWater, "Expected surviving UP water quad under overhang");
    }

    @Test
    void gentleOneBlockSlopeIsTranslationInvariantWithoutParityDarkRows() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int aoA = sampleGentleSlopeLowerStepAo(desc, 0);
        int aoB = sampleGentleSlopeLowerStepAo(desc, 1);
        assertEquals(3, aoA, "1-block step inside macro cell must stay open ao=3");
        assertEquals(
                aoA,
                aoB,
                "Identical 1-block step crossing even cell boundary must match ao without dark parity row");
    }

    private static int sampleGentleSlopeLowerStepAo(BlockStateDescriptorTable desc, int baseY) {
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int topY = x < 8 ? baseY : (baseY + 1);
                for (int y = 0; y <= topY; y++) {
                    states[VoxelSectionSnapshot.index(x, y, z)] = STONE;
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
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        Integer ao = findUpPorosityAo(lod1.packedVoxelQuads(), 3, baseY >>> 1, 4, MAT_STONE);
        assertTrue(ao != null, "Expected lower step UP quad");
        return ao;
    }

    @Test
    void offloadedP0IceCardPreservesBrightSkyLightAndIceMatIntoLod3() {
        long[] solid8 = new long[8];
        long[] opt8 = new long[8];
        solid8[3] = ~0L;
        opt8[3] = ~0L;
        int[] optWords = new int[64];
        Arrays.fill(
                optWords,
                VolumetricSidecar.packCellOpticalWord4B(
                        10, 10, 10, 10, 0, 0, VolumetricSidecar.ROLE_GLASS));
        byte[] sidecar =
                VolumetricSidecar.encode(
                        new VolumetricSidecar.SectionSidecar(
                                solid8, new long[0], 0L, 0L, opt8, optWords, false));
        int[] p0IceCard = {
            MacroCard16.packW0(0, 32, 0, QuadDirection.UP.dir(), MacroCard16.BIAS_NONE),
            MacroCard16.packW1(
                    64, 64, MAT_GLASS, GeneralQuadLayout.LAYER_TRANSLUCENT, false, false),
            MacroCard16.packW2(0xFFFFFF, 0),
            MacroCard16.packW3(
                    15,
                    0,
                    0,
                    0,
                    0,
                    MacroCard16.PRIO_P0_GLASS_PORTAL,
                    0,
                    false,
                    false,
                    GeneralQuadLayout.ALPHA_CUTOFF_0_5)
        };
        VclodV5Codec.PageNodeEntry l1Ice =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0x00,
                        (byte) 0xF0,
                        SectionVisibilityBuilder.ALL_VISIBLE,
                        (short) 48,
                        (short) 63,
                        new int[0],
                        p0IceCard,
                        new int[] {0xFFFFFFFF},
                        sidecar,
                        false);
        List<VclodV5Codec.PageNodeEntry> l2 = VclodV5Codec.rollupLodLevel(List.of(l1Ice), 2);
        List<VclodV5Codec.PageNodeEntry> l3 = VclodV5Codec.rollupLodLevel(l2, 3);
        assertEquals(1, l3.size());
        assertEquals(0, l3.getFirst().macroCards16().length, "LOD 3 strips Stream-1 MacroCard16");
        int[] vq = l3.getFirst().packedVoxelQuads();
        boolean sawBrightIce = false;
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP && qd.materialId() == MAT_GLASS) {
                sawBrightIce = true;
                assertEquals(
                        15,
                        QuadData.unpackMacroSky4(vq[q]),
                        "LOD 3 ice surface after P0 strip must retain sky4==15 instead of black sky4==0");
            }
        }
        assertTrue(sawBrightIce, "Expected surviving bright MAT_GLASS UP quad at LOD 3");
    }

    @Test
    void snowLayerAtopSpruceCanopyPromotesUntintedSnowTopWhileKeepingGreenSides() {
        BlockStateDescriptorTable desc = buildDescriptors();
        int[] states = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 4; z < 8; z++) {
            for (int x = 4; x < 8; x++) {
                states[VoxelSectionSnapshot.index(x, 4, z)] = SPRUCE_LEAVES;
                states[VoxelSectionSnapshot.index(x, 5, z)] = SPRUCE_LEAVES;
                states[VoxelSectionSnapshot.index(x, 6, z)] = SNOW_LAYER;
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
                        states,
                        light,
                        new int[VoxelSectionSnapshot.HALO_VOLUME],
                        new int[6]);
        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        snap, 1, desc, GRASS_TINT, FOLIAGE_TINT, WATER_TINT);
        boolean sawUntintedSnowTop = false;
        boolean sawTintedLeafSide = false;
        int[] vq = lod1.packedVoxelQuads();
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP
                    && qd.materialId() == MAT_SNOW
                    && !qd.biomeTint()) {
                sawUntintedSnowTop = true;
            } else if (qd.direction() != QuadDirection.UP
                    && qd.direction() != QuadDirection.DOWN
                    && qd.materialId() == MAT_LEAVES
                    && qd.biomeTint()) {
                sawTintedLeafSide = true;
            }
        }
        assertTrue(sawUntintedSnowTop, "Snow-topped spruce canopy must emit untinted snow UP face");
        assertTrue(
                sawTintedLeafSide, "Snow-topped spruce canopy must keep tinted green leaf sides");
    }

    @Test
    void nightLavaAdjacentMacroBlockLightSurvivesLod2RollupWhileDarkCaveStaysZero() {
        int solid = MacroCellAggregator.FLAG_SOLID | MacroCellAggregator.FLAG_TERRAIN_SOLID;
        MacroCellAggregator.MacroCellGridSoa src = new MacroCellAggregator.MacroCellGridSoa(512);
        src.reset(1, 8, 2);
        // Octant (0,0,0) = 2x2x2 cells at (0..1, 0..1, 0..1): 1 cell adjacent to lava has blk4=14,
        // 7 rock cells blk4=0.
        for (int cy = 0; cy < 2; cy++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int cx = 0; cx < 2; cx++) {
                    int idx = src.index(cx, cy, cz);
                    int blk = (cx == 0 && cy == 1 && cz == 0) ? 14 : 0;
                    src.setUniformMats(idx, MAT_STONE, MAT_STONE, 0);
                    src.setCellMetrics(
                            idx,
                            solid,
                            0xFFFFFFFF,
                            0xFFFFFFFF,
                            0xFF7F7F7F,
                            3,
                            0,
                            blk,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            0f,
                            0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            0.0f);
                    src.recordFaceBlk4(idx, QuadDirection.UP.dir(), blk);
                }
            }
        }
        // Dark cave octant at (4..5, 0..1, 4..5): all 8 cells blk4=0 -> must remain strictly 0.
        for (int cy = 0; cy < 2; cy++) {
            for (int cz = 4; cz < 6; cz++) {
                for (int cx = 4; cx < 6; cx++) {
                    int idx = src.index(cx, cy, cz);
                    src.setUniformMats(idx, MAT_STONE, MAT_STONE, 0);
                    src.setCellMetrics(
                            idx,
                            solid,
                            0xFFFFFFFF,
                            0xFFFFFFFF,
                            0xFF7F7F7F,
                            3,
                            0,
                            0,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            0f,
                            0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            0.0f);
                    src.recordFaceBlk4(idx, QuadDirection.UP.dir(), 0);
                }
            }
        }
        MacroCellAggregator.MacroCellGridSoa dst = PorterDuffPyramidRollup.rollup2x2x2(src, 2);
        int nearLavaBlk = dst.faceBlk4(dst.index(0, 0, 0), QuadDirection.UP.dir());
        int darkCaveBlk = dst.faceBlk4(dst.index(2, 0, 2), QuadDirection.UP.dir());
        assertTrue(
                nearLavaBlk >= 10,
                "Macro rock next to lava (blk4=14 in 1/8 sub-cells) must retain warm glow >= 10 after LOD 2 rollup, got "
                        + nearLavaBlk);
        assertEquals(0, darkCaveBlk, "Dark unlit cave octant must stay blk4 == 0");
    }

    @Test
    void rollupDirectionalSky4PartialMaskUniform15Uniform0AndMixedMatchExactSemantics() {
        MacroCellAggregator.MacroCellGridSoa src =
                new MacroCellAggregator.MacroCellGridSoa(8 * 8 * 8);
        src.reset(1, 8, 2);
        int solid = MacroCellAggregator.FLAG_SOLID;

        // Octant (0,0,0): sunlit surface cells with ONLY UP face stamped to sky=15 (partial mask
        // 0x04, not 0x3F).
        for (int cy = 0; cy < 2; cy++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int cx = 0; cx < 2; cx++) {
                    int idx = src.index(cx, cy, cz);
                    src.setUniformMats(idx, MAT_STONE, MAT_STONE, 0);
                    src.setCellMetrics(
                            idx,
                            solid,
                            0xFFFFFFFF,
                            0xFFFFFFFF,
                            0xFF7F7F7F,
                            3,
                            15,
                            0,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            0f,
                            0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f);
                    src.recordFaceSky4(idx, QuadDirection.UP.dir(), 15);
                }
            }
        }
        // Octant (1,0,0): buried cave cells with ONLY UP + NORTH faces stamped to sky=0.
        for (int cy = 0; cy < 2; cy++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int cx = 2; cx < 4; cx++) {
                    int idx = src.index(cx, cy, cz);
                    src.setUniformMats(idx, MAT_STONE, MAT_STONE, 0);
                    src.setCellMetrics(
                            idx,
                            solid,
                            0xFFFFFFFF,
                            0xFFFFFFFF,
                            0xFF7F7F7F,
                            3,
                            0,
                            0,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            0f,
                            0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            0.0f);
                    src.recordFaceSky4(idx, QuadDirection.UP.dir(), 0);
                    src.recordFaceSky4(idx, QuadDirection.NORTH.dir(), 0);
                }
            }
        }
        // Octant (2,0,0): mixed UP=15 and DOWN=0 must bypass uniform fast path and preserve
        // directional contrast.
        for (int cy = 0; cy < 2; cy++) {
            for (int cz = 0; cz < 2; cz++) {
                for (int cx = 4; cx < 6; cx++) {
                    int idx = src.index(cx, cy, cz);
                    src.setUniformMats(idx, MAT_STONE, MAT_STONE, 0);
                    src.setCellMetrics(
                            idx,
                            solid,
                            0xFFFFFFFF,
                            0xFFFFFFFF,
                            0xFF7F7F7F,
                            3,
                            cy == 1 ? 15 : 0,
                            0,
                            0,
                            0,
                            0,
                            1.0f,
                            0.0f,
                            0f,
                            0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            1.0f,
                            cy == 1 ? 1.0f : 0.0f);
                    if (cy == 1) {
                        src.recordFaceSky4(idx, QuadDirection.UP.dir(), 15);
                    } else {
                        src.recordFaceSky4(idx, QuadDirection.DOWN.dir(), 0);
                    }
                }
            }
        }
        // Octant (3,0,0) left completely empty -> must remain empty after empty-octant fast path.
        MacroCellAggregator.MacroCellGridSoa dst = PorterDuffPyramidRollup.rollup2x2x2(src, 2);
        int sunlitIdx = dst.index(0, 0, 0);
        int caveIdx = dst.index(1, 0, 0);
        int mixedIdx = dst.index(2, 0, 0);
        int emptyIdx = dst.index(3, 0, 0);
        for (int d = 0; d < 6; d++) {
            assertEquals(
                    15,
                    dst.faceSky4(sunlitIdx, d),
                    "Partial-mask sunlit octant must fold all faces to sky=15");
            assertEquals(
                    0,
                    dst.faceSky4(caveIdx, d),
                    "Partial-mask cave octant must fold all faces to sky=0");
        }
        assertEquals(
                15,
                dst.faceSky4(mixedIdx, QuadDirection.UP.dir()),
                "Mixed octant UP must retain sky=15");
        assertEquals(
                0,
                dst.faceSky4(mixedIdx, QuadDirection.DOWN.dir()),
                "Mixed octant DOWN must retain sky=0");
        assertTrue(!dst.isSolid(emptyIdx), "Empty octant fast path must leave destination empty");
    }

    private static void fillMacroCell(int[] states, int cx, int cy, int cz, int stateId) {
        for (int dy = 0; dy < 2; dy++) {
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    states[VoxelSectionSnapshot.index(cx * 2 + dx, cy * 2 + dy, cz * 2 + dz)] =
                            stateId;
                }
            }
        }
    }

    private static Integer findUpPorosityAo(int[] vq, int cellX, int cellY, int cellZ, int matId) {
        for (int q = 0; q + 1 < vq.length; q += 2) {
            QuadData qd = QuadData.unpack(vq[q], vq[q + 1]);
            if (qd.direction() == QuadDirection.UP
                    && qd.materialId() == matId
                    && qd.y() == cellY
                    && cellX >= qd.x()
                    && cellX < qd.x() + qd.width()
                    && cellZ >= qd.z()
                    && cellZ < qd.z() + qd.height()) {
                return QuadData.unpackMacroPorosityAo2(vq[q + 1]);
            }
        }
        return null;
    }
}
