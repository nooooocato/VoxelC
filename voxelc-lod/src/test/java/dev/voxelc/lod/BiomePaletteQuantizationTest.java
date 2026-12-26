package dev.voxelc.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * L0 tests for Track {@code U3} {@code FR-2} quantized {@link BiomePaletteInterner}: verifies 5-5-5
 * terrain + 4-4-4/depth4/luma3 water quantization deduplication and nearest-ARGB L1 overflow
 * fallback (guaranteeing multi-biome {@code 256 m³} nodes never clobber slot {@code 255}).
 */
final class BiomePaletteQuantizationTest {

    @Test
    void quantizesNearIdenticalTerrainAndWaterEntriesWithoutWastingSlots() {
        BiomePaletteInterner interner = new BiomePaletteInterner();
        assertEquals(1, interner.count());
        assertEquals(0xFFFFFFFF, interner.colorAt(0));

        // 5-5-5 RGB + 4-bit alpha merges LSB jitter within the same quantization bucket.
        int t1 = interner.intern(0xFF80C040, false);
        int t2 = interner.intern(0xFF83C241, false);
        assertEquals(
                t1,
                t2,
                "Near-identical terrain colors within 5-5-5 RGB bucket must share one slot");
        assertEquals(2, interner.count());

        // Distinct flora-splat alpha bucket allocates a separate slot.
        int t3 = interner.intern(0x7F80C040, false);
        assertNotEquals(t1, t3, "Distinct quantized flora alpha must allocate a separate slot");

        // Water domain stays isolated from terrain domain even with matching RGB, and merges 4-4-4
        // jitter.
        int w1 = interner.intern(0x843070E0, true);
        int w2 = interner.intern(0x843472E3, true);
        assertEquals(
                w1,
                w2,
                "Near-identical water colors in same depth4/luma3/4-4-4 bucket must share one slot");
        assertNotEquals(t1, w1);
    }

    @Test
    void multiBiomeOverflowFallsBackToNearestL1EntryWithoutClobberingSlot255() {
        BiomePaletteInterner interner = new BiomePaletteInterner();
        // Fill all 255 remaining slots with well-separated distinct terrain colors (plus a few
        // water colors).
        int redIdx = interner.intern(0xFFFF1010, false);
        int greenIdx = interner.intern(0xFF10FF10, false);
        int blueIdx = interner.intern(0xFF1010FF, false);
        int deepWaterIdx = interner.intern(0xE22040B0, true);

        int filled = 0;
        for (int r = 0; r < 32 && interner.count() < BiomePaletteInterner.MAX_ENTRIES; r += 3) {
            for (int g = 0; g < 32 && interner.count() < BiomePaletteInterner.MAX_ENTRIES; g += 3) {
                for (int b = 0;
                        b < 32 && interner.count() < BiomePaletteInterner.MAX_ENTRIES;
                        b += 4) {
                    int argb = 0xFF000000 | ((r << 3) << 16) | ((g << 3) << 8) | (b << 3);
                    interner.intern(argb, false);
                    filled++;
                }
            }
        }
        assertTrue(filled > 240);
        assertEquals(BiomePaletteInterner.MAX_ENTRIES, interner.count());
        int slot255Before = interner.colorAt(255);

        // Overflow queries for near-red, near-green, near-blue, and near-water MUST resolve to
        // their nearest
        // existing slots (not clobbering slot 255) and prefer the matching terrain/water domain!
        int nearRed = interner.intern(0xFFFF1818, false);
        int nearGreen = interner.intern(0xFF18FF18, false);
        int nearBlue = interner.intern(0xFF1818FF, false);
        int nearWater = interner.intern(0xE22444B8, true);

        assertEquals(slot255Before, interner.colorAt(255), "Overflow must never clobber slot 255");
        assertEquals(BiomePaletteInterner.MAX_ENTRIES, interner.count());
        assertEquals(
                redIdx, nearRed, "Near-red overflow must match nearest red slot via L1 distance");
        assertEquals(
                greenIdx,
                nearGreen,
                "Near-green overflow must match nearest green slot via L1 distance");
        assertEquals(
                blueIdx,
                nearBlue,
                "Near-blue overflow must match nearest blue slot via L1 distance");
        assertEquals(
                deepWaterIdx, nearWater, "Overflow water query must prefer matching water domain");
    }
}
