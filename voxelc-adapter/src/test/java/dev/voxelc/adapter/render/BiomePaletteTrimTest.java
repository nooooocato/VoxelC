package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.voxelc.adapter.lod.BackgroundSectionPacker;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Tests {@link BackgroundSectionPacker#effectiveBiomePaletteCount(int[])} (FR-3). */
final class BiomePaletteTrimTest {

    @Test
    void skipsUntintedAllDefaultPaletteAndTrimsTrailingDefaultEntries() {
        int[] untinted = new int[256];
        Arrays.fill(untinted, 0xFFFFFFFF);
        assertEquals(
                0,
                BackgroundSectionPacker.effectiveBiomePaletteCount(untinted),
                "Untinted sections (all 0xFFFFFFFF) must skip BiomePalette allocation completely");

        int[] singleCustom = new int[256];
        Arrays.fill(singleCustom, 0xFFFFFFFF);
        singleCustom[0] = 0xFF79C05A;
        assertEquals(1, BackgroundSectionPacker.effectiveBiomePaletteCount(singleCustom));

        int[] threeBiomes = new int[256];
        Arrays.fill(threeBiomes, 0xFFFFFFFF);
        threeBiomes[1] = 0xFF55AA33;
        threeBiomes[2] = 0xFF2288FF;
        assertEquals(3, BackgroundSectionPacker.effectiveBiomePaletteCount(threeBiomes));
    }
}
