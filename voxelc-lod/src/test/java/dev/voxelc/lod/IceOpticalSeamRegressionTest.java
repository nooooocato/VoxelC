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
 * Regression tests for Stream-0 translucent solid ({@code ICE}) optical matching across the {@code
 * L0 <-> L1..L4} boundary.
 */
final class IceOpticalSeamRegressionTest {

    private static final int AIR = 0;
    private static final int WATER = 1;
    private static final int ICE = 2;
    private static final int GRAVEL = 3;
    private static final int SAND = 4;
    private static final int PACKED_ICE = 5;
    private static final int SNOW_LAYER = 6;

    private static final int MAT_WATER = 10;
    private static final int MAT_ICE = 11;
    private static final int MAT_GRAVEL = 12;
    private static final int MAT_SAND = 13;
    private static final int MAT_PACKED_ICE = 14;
    private static final int MAT_SNOW = 15;

    private static final int FROZEN_OCEAN_WATER_TINT = 0xFF3938C9;
    private static final int DEFAULT_GRASS_TINT = 0xFF79C05A;
    private static final int DEFAULT_FOLIAGE_TINT = 0xFF59AE30;
    private static final int VANILLA_ICE_PROXY_ARGB = 0xBE92B8FE; // alpha=190, RGB=(146,184,254)

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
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
                ICE,
                BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.SOIL_SUPPORT.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                0,
                0,
                1.0f,
                new int[] {MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE, MAT_ICE},
                0,
                0,
                VANILLA_ICE_PROXY_ARGB,
                0f,
                0f,
                -1L);
        long solid =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BLOCKS_MOTION.mask();
        b.set(
                GRAVEL,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL, MAT_GRAVEL},
                0,
                0,
                0xFF837F7E,
                0f,
                0f,
                -1L);
        b.set(
                SAND,
                solid,
                0,
                0,
                1.0f,
                new int[] {MAT_SAND, MAT_SAND, MAT_SAND, MAT_SAND, MAT_SAND, MAT_SAND},
                0,
                0,
                0xFFDBD3A0,
                0f,
                0f,
                -1L);
        b.set(
                PACKED_ICE,
                solid,
                0,
                0,
                1.0f,
                new int[] {
                    MAT_PACKED_ICE,
                    MAT_PACKED_ICE,
                    MAT_PACKED_ICE,
                    MAT_PACKED_ICE,
                    MAT_PACKED_ICE,
                    MAT_PACKED_ICE
                },
                0,
                0,
                0xFF8DB4FA,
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
        return b.build();
    }

    private static VoxelSectionSnapshot buildSection(
            int sy, int[] layerStates16, int belowState, int aboveState) {
        int[] haloStates = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] haloLight = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(haloLight, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                haloStates[VoxelSectionSnapshot.index(x, -1, z)] = belowState;
                haloStates[VoxelSectionSnapshot.index(x, 16, z)] = aboveState;
                for (int y = 0; y < 16; y++) {
                    haloStates[VoxelSectionSnapshot.index(x, y, z)] = layerStates16[y];
                }
            }
        }
        return VoxelSectionSnapshot.withNeighborOctants(
                0,
                sy,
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

    private static int findFirstUpQuadTintArgb(
            int[] quads, int quadCount, int[] palette, int targetMatId) {
        for (int i = 0; i < quadCount; i++) {
            int w0 = quads[i * 2];
            int w1 = quads[i * 2 + 1];
            QuadData q = QuadData.unpack(w0, w1);
            if (q.direction() == QuadDirection.UP && q.materialId() == targetMatId) {
                if (!q.biomeTint()) {
                    return 0xFFFFFFFF;
                }
                return palette[q.biomeColorIdx()];
            }
        }
        return 0;
    }

    @Test
    void stream0IceOverDeepFrozenOceanWaterEmitsOpticalMatchingTintAcrossLod1AndLod2() {
        BlockStateDescriptorTable desc = descriptors();

        int[] lowerLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            lowerLayers[y] = y <= 3 ? GRAVEL : WATER; // seabed at worldY=35
        }
        VoxelSectionSnapshot lowerSnap = buildSection(2, lowerLayers, GRAVEL, WATER);

        int[] upperLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            upperLayers[y] = y < 14 ? WATER : (y == 14 ? ICE : AIR); // ICE at worldY=62
        }
        VoxelSectionSnapshot upperSnap = buildSection(3, upperLayers, WATER, AIR);

        CanonicalColumnSectionCarrier.ColumnOpticalState optical =
                new CanonicalColumnSectionCarrier.ColumnOpticalState();
        optical.advanceSectionBottomUp(lowerSnap, 2, desc);
        optical.advanceSectionBottomUp(upperSnap, 3, desc);

        // Translucent ICE at worldY=62 must NOT overwrite the real ocean floor at worldY=35.
        assertEquals(
                35,
                optical.submergedCarrier().seabedY(8, 8),
                "Translucent ICE surface must NOT overwrite SubmergedColumnCarrier seabedY");

        MacroVoxelDownsampler.DownsampledSection lod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        upperSnap,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        optical.submergedCarrier(),
                        3,
                        false);

        int lod1Tint =
                findFirstUpQuadTintArgb(
                        lod1.packedVoxelQuads(), lod1.quadCount(), lod1.biomePalette(), MAT_ICE);
        assertTrue(lod1Tint != 0, "Expected at least one LOD 1 UP quad for MAT_ICE");
        assertTrue(
                lod1Tint != 0xFFFFFFFF,
                "ICE over deep frozen ocean must emit a non-white optical tint matching L0 water show-through, got 0x"
                        + Integer.toHexString(lod1Tint));
        assertEquals(
                0xFF, (lod1Tint >>> 24) & 0xFF, "Stream-0 ice tint must remain opaque alpha 0xFF");

        // Multiplied albedo (iceRgb * tint / 255) should match L0 ~ (117, 145, 219) within ±8/255.
        int r =
                Math.round(
                        ((VANILLA_ICE_PROXY_ARGB >>> 16) & 0xFF)
                                * (((lod1Tint >>> 16) & 0xFF) / 255.0f));
        int g =
                Math.round(
                        ((VANILLA_ICE_PROXY_ARGB >>> 8) & 0xFF)
                                * (((lod1Tint >>> 8) & 0xFF) / 255.0f));
        int b = Math.round((VANILLA_ICE_PROXY_ARGB & 0xFF) * ((lod1Tint & 0xFF) / 255.0f));
        assertTrue(Math.abs(r - 117) <= 8, "Expected rendered L1 ice R ~117, got " + r);
        assertTrue(Math.abs(g - 145) <= 8, "Expected rendered L1 ice G ~145, got " + g);
        assertTrue(Math.abs(b - 219) <= 8, "Expected rendered L1 ice B ~219, got " + b);

        // Full L1 -> L2 rollup via VclodV5Codec must preserve the tinted ice color across LOD 2..4.
        VclodV5Codec.PageNodeEntry l1Entry =
                new VclodV5Codec.PageNodeEntry(
                        PackedNodeKey.fromSection(0, 0, 3, 0),
                        (byte) 1,
                        (byte) 0,
                        lod1.uniformLight(),
                        lod1.visibilityMask(),
                        (short) 48,
                        (short) 63,
                        lod1.packedVoxelQuads(),
                        lod1.macroCards16(),
                        Arrays.copyOf(lod1.biomePalette(), lod1.biomePaletteCount()),
                        lod1.volumetricSidecar(),
                        false);
        List<VclodV5Codec.PageNodeEntry> l2List = VclodV5Codec.rollupLodLevel(List.of(l1Entry), 2);
        assertEquals(1, l2List.size());
        VclodV5Codec.PageNodeEntry l2 = l2List.getFirst();
        int lod2Tint =
                findFirstUpQuadTintArgb(
                        l2.packedVoxelQuads(),
                        l2.packedVoxelQuads().length / 2,
                        l2.localBiomePalette(),
                        MAT_ICE);
        assertEquals(
                lod1Tint,
                lod2Tint,
                "L2 rollup must preserve L1 ice substrate tint across LOD hierarchy");
    }

    @Test
    void stream0IceOverShallowSandWaterIsBrighterAndWarmerThanDeepOceanIce() {
        BlockStateDescriptorTable desc = descriptors();

        int[] deepLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            deepLayers[y] = y < 14 ? WATER : (y == 14 ? ICE : AIR);
        }
        VoxelSectionSnapshot deepSnap = buildSection(3, deepLayers, WATER, AIR);
        MacroVoxelDownsampler.DownsampledSection deepLod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        deepSnap,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        null,
                        3,
                        false);

        int[] shallowLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            shallowLayers[y] = y <= 12 ? SAND : (y == 13 ? WATER : (y == 14 ? ICE : AIR));
        }
        VoxelSectionSnapshot shallowSnap = buildSection(3, shallowLayers, SAND, AIR);
        MacroVoxelDownsampler.DownsampledSection shallowLod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        shallowSnap,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        null,
                        3,
                        false);

        int deepTint =
                findFirstUpQuadTintArgb(
                        deepLod1.packedVoxelQuads(),
                        deepLod1.quadCount(),
                        deepLod1.biomePalette(),
                        MAT_ICE);
        int shallowTint =
                findFirstUpQuadTintArgb(
                        shallowLod1.packedVoxelQuads(),
                        shallowLod1.quadCount(),
                        shallowLod1.biomePalette(),
                        MAT_ICE);
        assertTrue(deepTint != 0 && shallowTint != 0);
        int deepR = (deepTint >>> 16) & 0xFF;
        int shallowR = (shallowTint >>> 16) & 0xFF;
        int deepG = (deepTint >>> 8) & 0xFF;
        int shallowG = (shallowTint >>> 8) & 0xFF;
        assertTrue(
                shallowR > deepR + 8 && shallowG > deepG + 6,
                "Shallow sand ice tint (R="
                        + shallowR
                        + ",G="
                        + shallowG
                        + ") must be brighter/warmer than deep ocean ice tint (R="
                        + deepR
                        + ",G="
                        + deepG
                        + ")");
    }

    @Test
    void stream0IceOverPackedIceOrFloatingOverAirStaysUntintedWhite() {
        BlockStateDescriptorTable desc = descriptors();

        int[] overPackedLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            overPackedLayers[y] = y < 14 ? PACKED_ICE : (y == 14 ? ICE : AIR);
        }
        VoxelSectionSnapshot overPackedSnap = buildSection(3, overPackedLayers, PACKED_ICE, AIR);
        MacroVoxelDownsampler.DownsampledSection overPackedLod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        overPackedSnap,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        null,
                        3,
                        false);
        assertEquals(
                0xFFFFFFFF,
                findFirstUpQuadTintArgb(
                        overPackedLod1.packedVoxelQuads(),
                        overPackedLod1.quadCount(),
                        overPackedLod1.biomePalette(),
                        MAT_ICE),
                "ICE over bright PACKED_ICE should stay untinted white");

        int[] floatingLayers = new int[16];
        floatingLayers[14] = ICE;
        VoxelSectionSnapshot floatingSnap = buildSection(3, floatingLayers, AIR, AIR);
        MacroVoxelDownsampler.DownsampledSection floatingLod1 =
                MacroVoxelDownsampler.downsampleLod1ForArchive(
                        floatingSnap,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        null,
                        3,
                        false);
        assertEquals(
                0xFFFFFFFF,
                findFirstUpQuadTintArgb(
                        floatingLod1.packedVoxelQuads(),
                        floatingLod1.quadCount(),
                        floatingLod1.biomePalette(),
                        MAT_ICE),
                "Floating ICE over air must stay untinted white");
    }

    @Test
    void snowOverlayOnTopOfIceKeepsSnowTopCrispWhiteWhileIceSidesRetainTint() {
        BlockStateDescriptorTable desc = descriptors();

        int[] snowyIceLayers = new int[16];
        for (int y = 0; y < 16; y++) {
            snowyIceLayers[y] = y < 14 ? WATER : (y == 14 ? ICE : SNOW_LAYER);
        }
        VoxelSectionSnapshot snap = buildSection(3, snowyIceLayers, WATER, AIR);
        MacroCellAggregator.MacroCellGridSoa grid =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        DEFAULT_GRASS_TINT,
                        DEFAULT_FOLIAGE_TINT,
                        FROZEN_OCEAN_WATER_TINT,
                        null,
                        3,
                        false);

        int idx = grid.index(4, 7, 4);
        assertEquals(
                MAT_SNOW,
                grid.faceMat(idx, QuadDirection.UP.dir()),
                "Snow thin overlay should promote onto top face");
        assertFalse(
                grid.isFaceTinted(idx, QuadDirection.UP.dir()),
                "Promoted white snow top on ice must NOT be tinted blue");
        assertEquals(
                0xFFFFFFFF,
                grid.topArgb[idx],
                "Promoted snow top color must stay crisp white 0xFFFFFFFF");
        assertTrue(
                grid.isFaceTinted(idx, QuadDirection.EAST.dir())
                        && grid.sideArgb[idx] != 0xFFFFFFFF,
                "Exposed ICE side face should still carry substrate optical tint");
    }
}
