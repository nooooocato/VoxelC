package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.streaming.VoxelSectionSnapshot;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-2} {@code 2.5 KB} ({@code 256}-column) bottom-up {@link
 * SubmergedColumnCarrier} propagating deep-ocean seabed and submerged kelp/seagrass/coral across
 * stacked {@code 16 m} sections into Stream-0 water ({@code +0} Stream-1 quads, {@code +0} VGPR).
 */
final class SubmergedColumnCarryTest {

    private static final int SAND = 1;
    private static final int WATER = 2;
    private static final int KELP = 3;

    private static BlockStateDescriptorTable buildOceanDescriptors() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(8);
        b.set(
                SAND,
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask(),
                0,
                0,
                1.0f,
                10,
                0,
                0xFFDCD3A0,
                0f,
                0f);
        b.set(
                WATER,
                BlockStateFlagBit.FLUID.mask()
                        | BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BIOME_TINTED.mask(),
                0,
                0,
                0.74f,
                11,
                0,
                0xCC3F76E4,
                0f,
                0f);
        b.set(
                KELP,
                BlockStateFlagBit.SUBMERGED_FLORA.mask() | BlockStateFlagBit.CUTOUT.mask(),
                0,
                1,
                0.40f,
                12,
                0,
                0xFF3E8E2E,
                0f,
                0f);
        return b.build();
    }

    @Test
    void footprintIsExactlyTwoPointFiveKilobytesAndCarriesDeepSeabedAndKelpAcrossStackedSections() {
        BlockStateDescriptorTable desc = buildOceanDescriptors();
        SubmergedColumnCarrier carrier = new SubmergedColumnCarrier();
        assertEquals(
                2560,
                carrier.byteFootprint(),
                "SubmergedColumnCarrier footprint must be exactly 2,560 B (2.5 KB) for 256 columns");

        // Lower ocean section (sectionY = 2 -> world Y = 32..47): sandy floor at ly=0 (worldY=32),
        // water above, and a lush kelp column growing up to ly=14 (worldY=46) in the left half (x <
        // 8).
        int[] lowerBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        byte[] light = new byte[VoxelSectionSnapshot.HALO_VOLUME];
        int[] biomes = new int[VoxelSectionSnapshot.HALO_VOLUME];
        Arrays.fill(light, (byte) 0xF0);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                lowerBlocks[VoxelSectionSnapshot.index(x, 0, z)] = SAND;
                for (int y = 1; y < 16; y++) {
                    lowerBlocks[VoxelSectionSnapshot.index(x, y, z)] =
                            (x < 8 && y <= 14) ? KELP : WATER;
                }
            }
        }
        VoxelSectionSnapshot lowerOcean =
                new VoxelSectionSnapshot(0, 2, 0, 1L, 1L, false, lowerBlocks, light, biomes);

        // Upper ocean section (sectionY = 3 -> world Y = 48..63): pure water up to ly=14
        // (worldY=62), air at ly=15.
        int[] upperBlocks = new int[VoxelSectionSnapshot.HALO_VOLUME];
        for (int y = 0; y <= 14; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    upperBlocks[VoxelSectionSnapshot.index(x, y, z)] = WATER;
                }
            }
        }
        VoxelSectionSnapshot upperOcean =
                new VoxelSectionSnapshot(0, 3, 0, 1L, 1L, false, upperBlocks, light, biomes);

        // Bottom-up scan: lower section first, then upper section.
        carrier.scanSectionBottomUp(lowerOcean, 2, desc);
        assertEquals(32, carrier.seabedY(2, 2));
        assertEquals(46, carrier.kelpTopY(2, 2));
        assertEquals(SubmergedColumnCarrier.UNKNOWN_Y, carrier.kelpTopY(12, 2));

        carrier.scanSectionBottomUp(upperOcean, 3, desc);
        assertEquals(
                32,
                carrier.seabedY(2, 2),
                "Pure-water upper section must preserve carried seabedY");
        assertEquals(
                46,
                carrier.kelpTopY(2, 2),
                "Pure-water upper section must preserve carried kelpTopY");

        // Compare optical water encoding on upper surface: kelp half vs open-sand half.
        long kelpCol = carrier.resolveWaterCell(0, 0, 2, 62);
        long sandCol = carrier.resolveWaterCell(10, 0, 2, 62);
        int kelpEffDepth = (int) (kelpCol >>> 32);
        int sandEffDepth = (int) (sandCol >>> 32);
        int kelpBedRgb = (int) kelpCol;
        int sandBedRgb = (int) sandCol;

        assertTrue(
                kelpEffDepth < sandEffDepth,
                "Carried kelp canopy (depth="
                        + kelpEffDepth
                        + ") must appear shallower than deep bare sand ("
                        + sandEffDepth
                        + ")");
        assertNotEquals(
                kelpBedRgb,
                sandBedRgb,
                "Carried kelp must tint optical seabed differently from bare sand");

        // Downsample upper pure-water section at LOD 1 using the carrier: must emit Stream-0 water
        // with +0 Stream-1 quads!
        MacroVoxelDownsampler.DownsampledSection out =
                MacroVoxelDownsampler.downsampleSectionSnapshot(
                        upperOcean,
                        1,
                        desc,
                        0xFF79C05A,
                        0xFF59AE30,
                        MacroVoxelDownsampler.DEFAULT_WATER_TINT_ARGB,
                        null,
                        carrier,
                        3);
        assertTrue(out.quadCount() > 0, "Upper ocean surface must emit Stream-0 macro water quads");
        assertEquals(
                0,
                out.generalQuads().size(),
                "Submerged kelp/seabed carry must emit +0 Stream-1 quads");
        assertTrue(
                out.biomePaletteCount() >= 2,
                "Upper ocean section must distinguish kelp-backed vs sand-backed Stream-0 water entries in BiomePalette");
    }
}
