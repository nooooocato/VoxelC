package dev.voxelc.adapter.render;

import dev.voxelc.adapter.world.BackgroundSectionPacker;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests {@link BackgroundSectionPacker#effectiveBiomePaletteCount(int[])} (FR-3).
 */
final class BiomePaletteTrimTest {

    @Test
    void trimsTrailingDefaultEntriesAndRetainsAtLeastOneSlot() {
        int[] single = new int[256];
        Arrays.fill(single, 0xFFFFFFFF);
        assertEquals(1, BackgroundSectionPacker.effectiveBiomePaletteCount(single));

        int[] threeBiomes = new int[256];
        Arrays.fill(threeBiomes, 0xFFFFFFFF);
        threeBiomes[1] = 0xFF55AA33;
        threeBiomes[2] = 0xFF2288FF;
        assertEquals(3, BackgroundSectionPacker.effectiveBiomePaletteCount(threeBiomes));
    }
}
