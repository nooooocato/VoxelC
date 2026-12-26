package dev.voxelc.lod;

import java.util.Arrays;

/**
 * Quantized 256-entry {@code BiomePalette} interner eliminating slot-255 overflow clobbering on
 * large {@code 128 m³..256 m³} multi-biome super-nodes (Track {@code U3} {@code FR-2}):
 *
 * <ul>
 *   <li>Terrain keys: 5-5-5 RGB + 4-bit quantized flora alpha ({@code [19:0]}).
 *   <li>Water keys: 4-4-4 tint RGB + {@code waterDepth4} + {@code seabedLuma3} ({@code [19:0]} |
 *       water bit).
 *   <li>Overflow fallback: nearest-ARGB L1 match across resident entries of matching domain instead
 *       of clobbering slot {@code 255}.
 * </ul>
 */
public final class BiomePaletteInterner {

    /** Maximum GPU {@code BiomePalette} slots per section/super-node (8-bit {@code biomeIdx}). */
    public static final int MAX_ENTRIES = 256;

    private static final int KEY_WATER_TAG = 1 << 30;

    private final int[] palette = new int[MAX_ENTRIES];
    private final int[] quantKeys = new int[MAX_ENTRIES];
    private final boolean[] isWaterEntry = new boolean[MAX_ENTRIES];
    private int count;

    public BiomePaletteInterner() {
        reset();
    }

    /** Resets the interner with slot {@code 0 = 0xFFFFFFFF} sentinel (zero heap allocation). */
    public void reset() {
        Arrays.fill(palette, 0xFFFFFFFF);
        Arrays.fill(quantKeys, 0);
        Arrays.fill(isWaterEntry, false);
        quantKeys[0] = terrainQuantKey(0xFFFFFFFF);
        count = 1;
    }

    /**
     * Computes 5-5-5 RGB + 4-bit flora-alpha quantization key for terrain / flora-splat entries.
     */
    public static int terrainQuantKey(int argb) {
        int a4 = (argb >>> 28) & 0xF;
        int r5 = (argb >>> 19) & 0x1F;
        int g5 = (argb >>> 11) & 0x1F;
        int b5 = (argb >>> 3) & 0x1F;
        return (a4 << 15) | (r5 << 10) | (g5 << 5) | b5;
    }

    /**
     * Computes 4-4-4 tint RGB + {@code waterDepth4} + {@code seabedLuma3} quantization key for
     * Stream-0 water.
     */
    public static int waterQuantKey(int encodedWaterArgb) {
        int a = (encodedWaterArgb >>> 24) & 0xFF;
        int depth4 = (a >>> 4) & 0xF;
        int luma3 = (a >>> 1) & 0x7;
        int r4 = (encodedWaterArgb >>> 20) & 0xF;
        int g4 = (encodedWaterArgb >>> 12) & 0xF;
        int b4 = (encodedWaterArgb >>> 4) & 0xF;
        return KEY_WATER_TAG | (depth4 << 15) | (luma3 << 12) | (r4 << 8) | (g4 << 4) | b4;
    }

    /** Interns a terrain or water ARGB entry, returning a palette index in {@code [0..255]}. */
    public int intern(int argb, boolean isWater) {
        int qKey = isWater ? waterQuantKey(argb) : terrainQuantKey(argb);
        int n = count;
        for (int i = 0; i < n; i++) {
            if (quantKeys[i] == qKey) {
                return i;
            }
        }
        if (n < MAX_ENTRIES) {
            palette[n] = argb;
            quantKeys[n] = qKey;
            isWaterEntry[n] = isWater;
            count = n + 1;
            return n;
        }
        return findNearestL1(argb, isWater);
    }

    /**
     * Finds the nearest resident palette entry by L1 ARGB distance (preferring matching
     * terrain/water domain).
     */
    private int findNearestL1(int argb, boolean isWater) {
        int ta = (argb >>> 24) & 0xFF;
        int tr = (argb >>> 16) & 0xFF;
        int tg = (argb >>> 8) & 0xFF;
        int tb = argb & 0xFF;
        int bestSame = -1;
        int bestSameDist = Integer.MAX_VALUE;
        int bestAny = 0;
        int bestAnyDist = Integer.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int p = palette[i];
            int dist =
                    Math.abs(ta - ((p >>> 24) & 0xFF))
                            + Math.abs(tr - ((p >>> 16) & 0xFF))
                            + Math.abs(tg - ((p >>> 8) & 0xFF))
                            + Math.abs(tb - (p & 0xFF));
            if (dist < bestAnyDist) {
                bestAnyDist = dist;
                bestAny = i;
            }
            if (isWaterEntry[i] == isWater && dist < bestSameDist) {
                bestSameDist = dist;
                bestSame = i;
            }
        }
        return bestSame >= 0 ? bestSame : bestAny;
    }

    /** Returns the number of populated palette entries in {@code [1..256]}. */
    public int count() {
        return count;
    }

    /** Returns the ARGB entry stored at {@code index}. */
    public int colorAt(int index) {
        return palette[index];
    }

    /**
     * Returns a fresh 256-entry palette array copy matching {@link
     * MacroVoxelDownsampler.DownsampledSection}.
     */
    public int[] copyFullPalette() {
        return Arrays.copyOf(palette, MAX_ENTRIES);
    }
}
