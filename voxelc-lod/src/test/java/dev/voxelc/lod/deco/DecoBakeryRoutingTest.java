package dev.voxelc.lod.deco;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.MacroCellAggregator;
import dev.voxelc.lod.MacroStream1ProxyExtractor;
import dev.voxelc.lod.MacroVoxelDownsampler;
import dev.voxelc.schema.layout.QuadData;
import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Red-first L0 tests for {@code D0..D7} budget-safe decoration bakery routing (Track {@code L-2}
 * {@code FR-3}):
 *
 * <ul>
 *   <li>{@code crops, carpets, snow layers, moss} route strictly to Stream-0 ({@code 0} Stream-1
 *       cards);
 *   <li>Open-sky {@code rails} and {@code redstone dust} merge along 1D axes ({@code maxSpan = 16})
 *       as {@code P1} cards strictly on {@code G1} ({@code <= 24/chunk}, {@code 0} on {@code
 *       G2..G5});
 *   <li>{@code D3..D7} micro-decorations emit {@code 0} extra Stream-1 geometry.
 * </ul>
 */
final class DecoBakeryRoutingTest {

    private static final int STONE = 1;
    private static final int CROP_WHEAT = 2;
    private static final int CARPET = 3;
    private static final int SNOW_LAYER = 4;
    private static final int MOSS_CARPET = 5;
    private static final int RAIL_EW = 6;
    private static final int REDSTONE_NS = 7;
    private static final int MICRO_CLUTTER = 8;

    private static BlockStateDescriptorTable descriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(16);
        b.set(
                STONE,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.SOIL_SUPPORT.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFF808080,
                1.0f,
                0.0f);
        b.set(
                CROP_WHEAT,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                        DecoArchetype.SURFACE_COVER),
                0,
                0,
                0.45f,
                20,
                0,
                0xFFE6C83A,
                0.85f,
                0.8f);
        b.set(
                CARPET,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.THIN_OVERLAY.mask(), DecoArchetype.SURFACE_COVER),
                0,
                0,
                0.90f,
                21,
                0,
                0xFFCC3333,
                0.125f,
                0.7f);
        b.set(
                SNOW_LAYER,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.THIN_OVERLAY.mask(), DecoArchetype.SURFACE_COVER),
                0,
                0,
                0.90f,
                22,
                0,
                0xFFF8FCFF,
                0.125f,
                0.7f);
        b.set(
                MOSS_CARPET,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.THIN_OVERLAY.mask(), DecoArchetype.SURFACE_COVER),
                0,
                0,
                0.90f,
                23,
                0,
                0xFF5A7A32,
                0.125f,
                0.7f);
        b.set(
                RAIL_EW,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.CUTOUT.mask() | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                        DecoArchetype.LINEAR_INFRASTRUCTURE),
                0,
                0,
                0.35f,
                30,
                0,
                0xFF705840,
                0.125f,
                0.5f);
        b.setConnectionMask(RAIL_EW, DecoArchetype.extractHorizontalConnMask("shape", "east_west"));
        b.set(
                REDSTONE_NS,
                DecoArchetype.packLinearRedstone(
                        DecoArchetype.packIntoFlags(
                                BlockStateFlagBit.CUTOUT.mask()
                                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask(),
                                DecoArchetype.LINEAR_INFRASTRUCTURE),
                        true),
                0,
                0,
                0.25f,
                31,
                0,
                0xFFCC1010,
                0.125f,
                0.5f);
        b.setConnectionMask(
                REDSTONE_NS,
                DecoArchetype.extractHorizontalConnMask("north", "side")
                        | DecoArchetype.extractHorizontalConnMask("south", "side"));
        b.set(
                MICRO_CLUTTER,
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.SURFACE_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                        DecoArchetype.MICRO_ABSORB),
                0,
                0,
                0.20f,
                40,
                0,
                0xFF99AA66,
                0.2f,
                0.5f);
        return b.build();
    }

    private static VoxelSectionSnapshot snapshotFrom(int[] haloBlocks, byte[] haloLight) {
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(biomes, 1);
        return new VoxelSectionSnapshot(
                0, 4, 0, 1L, 1L, false, 0x3F, true, haloBlocks, haloLight, biomes);
    }

    @Test
    void cropsCarpetsSnowAndMossRouteStrictlyToStream0WithZeroStream1Cards() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
                int cover =
                        switch ((x >> 2) & 3) {
                            case 0 -> CROP_WHEAT;
                            case 1 -> CARPET;
                            case 2 -> SNOW_LAYER;
                            default -> MOSS_CARPET;
                        };
                blocks[VoxelSectionSnapshot.index(x, 1, z)] = cover;
                // Plus D3..D7 micro clutter at y=2
                if ((x & 1) == 0 && (z & 1) == 0) {
                    blocks[VoxelSectionSnapshot.index(x, 2, z)] = MICRO_CLUTTER;
                }
            }
        }
        VoxelSectionSnapshot snap = snapshotFrom(blocks, light);
        for (int lod : new int[] {1, 2, 3}) {
            MacroVoxelDownsampler.DownsampledSection sec =
                    MacroVoxelDownsampler.downsampleSectionSnapshot(
                            snap,
                            lod,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            assertEquals(
                    0,
                    sec.macroCards16().length,
                    "crops/carpets/snow/moss/D3..D7 must emit 0 Stream-1 MacroCard16 cards at LOD "
                            + lod);
            assertEquals(
                    0,
                    sec.generalQuads().size(),
                    "crops/carpets/snow/moss/D3..D7 must emit 0 B in STATIC_GENERAL_QUAD at LOD "
                            + lod);
            assertTrue(
                    sec.quadCount() > 0,
                    "Stream-0 surface quads must still represent terrain + cover at LOD " + lod);
            boolean anyFloraSplatted = false;
            for (int i = 0; i < sec.quadCount(); i++) {
                if ((sec.packedVoxelQuads()[i * 2 + 1] & QuadData.FLAG_FLORA_SPLAT) != 0) {
                    anyFloraSplatted = true;
                    break;
                }
            }
            assertTrue(
                    anyFloraSplatted,
                    "Stream-0 quads must carry surface cover optical representation at LOD " + lod);
        }
    }

    @Test
    void openSkyRailsAndRedstoneMerge1dMaxSpan16OnG1CappedAt24AndZeroOnG2ToG5() {
        BlockStateDescriptorTable desc = descriptors();
        int[] blocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                blocks[VoxelSectionSnapshot.index(x, 0, z)] = STONE;
            }
        }
        // 16-block open-sky East-West rail run at z=2, x=0..15 -> merges into 1 P1 card!
        for (int x = 0; x < 16; x++) {
            blocks[VoxelSectionSnapshot.index(x, 1, 2)] = RAIL_EW;
        }
        // 10-block open-sky North-South redstone run at x=4, z=5..14 -> merges into 1 P1 card!
        for (int z = 5; z <= 14; z++) {
            blocks[VoxelSectionSnapshot.index(4, 1, z)] = REDSTONE_NS;
        }
        // Underground dark rail at y=4, z=10, x=0..15 with skyLight == 0 -> must NOT emit!
        for (int x = 0; x < 16; x++) {
            blocks[VoxelSectionSnapshot.index(x, 4, 10)] = RAIL_EW;
            light[VoxelSectionSnapshot.index(x, 4, 10)] = 0x05; // sky=0, blk=5
        }

        VoxelSectionSnapshot snap = snapshotFrom(blocks, light);
        MacroCellAggregator.MacroCellGridSoa g1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        snap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult r1 =
                MacroStream1ProxyExtractor.extract(1, snap, g1, desc, 0xFF79C05A, 0xFF59AE30);

        assertEquals(
                2,
                r1.p1Count(),
                "16m E-W rail + 10m N-S redstone must 1D-merge into 2 P1 cards on G1 (cave skipped)");
        assertEquals(2, r1.cardCount());

        boolean saw16mRail = false;
        boolean saw10mRedstone = false;
        for (int i = 0; i < r1.cardCount(); i++) {
            int b = i * MacroCard16.INT_STRIDE;
            int w1 = r1.cards4()[b + 1];
            int w3 = r1.cards4()[b + 3];
            assertEquals(MacroCard16.PRIO_P1_FENCE_GRATE, MacroCard16.unpackPrio2(w3));
            int mat = MacroCard16.unpackRegionMatIdx12(w1);
            int spanU = MacroCard16.unpackSpanUQ(w1);
            int spanV = MacroCard16.unpackSpanVQ(w1);
            if (mat == 30
                    && spanU == 16 * MacroCard16.UNITS_PER_METER
                    && spanV == MacroCard16.UNITS_PER_METER) {
                saw16mRail = true;
            } else if (mat == 31
                    && spanU == MacroCard16.UNITS_PER_METER
                    && spanV == 10 * MacroCard16.UNITS_PER_METER) {
                saw10mRedstone = true;
            }
        }
        assertTrue(saw16mRail, "16-block open-sky rail must merge into 16x1 P1 card");
        assertTrue(saw10mRedstone, "10-block open-sky redstone must merge into 1x10 P1 card");

        // Strictly 0 cards on G2..G5!
        for (int lod : new int[] {2, 3, 4}) {
            MacroCellAggregator.MacroCellGridSoa gN =
                    MacroCellAggregator.buildGridSoaIntoScratch(
                            snap,
                            lod,
                            desc,
                            0xFF79C05A,
                            0xFF59AE30,
                            MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
            MacroStream1ProxyExtractor.ExtractionResult rN =
                    MacroStream1ProxyExtractor.extract(lod, snap, gN, desc, 0xFF79C05A, 0xFF59AE30);
            assertEquals(
                    0, rN.cardCount(), "Rails & redstone must emit 0 Stream-1 cards on G" + lod);
        }

        // Verify <= 24 cards/chunk hard cap under dense non-contiguous rail grid (> 40 isolated
        // segments).
        int[] denseBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int z = 0; z < 16; z += 2) {
            for (int x = 0; x < 16; x += 2) {
                denseBlocks[VoxelSectionSnapshot.index(x, 1, z)] = RAIL_EW;
            }
        }
        VoxelSectionSnapshot denseSnap = snapshotFrom(denseBlocks, light);
        MacroCellAggregator.MacroCellGridSoa denseG1 =
                MacroCellAggregator.buildGridSoaIntoScratch(
                        denseSnap,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB);
        MacroStream1ProxyExtractor.ExtractionResult denseR1 =
                MacroStream1ProxyExtractor.extract(
                        1, denseSnap, denseG1, desc, 0xFF79C05A, 0xFF59AE30);
        assertEquals(
                24,
                denseR1.cardCount(),
                "Open-sky linear rail/redstone cards must enforce <= 24 cards/chunk hard cap on G1");
    }
}
