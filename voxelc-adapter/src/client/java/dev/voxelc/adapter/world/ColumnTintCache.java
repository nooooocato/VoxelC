package dev.voxelc.adapter.world;

import java.util.Arrays;
import java.util.function.IntSupplier;

/**
 * Compact L1-resident 2D {@code (x, z)} column biome tint cache for a single 16×16×16 section
 * (FR-5.2).
 *
 * <p>Eliminates redundant {@code BlockTintCache -> BiomeManager.getBiome} queries across vertical
 * foliage/ocean columns (e.g. 16-high jungle canopies or water columns) while preserving exact
 * per-{@code BlockState} and per-{@code tintIndex} semantics.
 */
final class ColumnTintCache {

    private static final int COLUMNS = 256;
    private static final int UNSET_WATER = -1;

    private final int[] waterRgb = new int[COLUMNS];
    private final Object[] blockStateKey = new Object[COLUMNS];
    private final int[] blockTag = new int[COLUMNS];
    private final int[] blockRgb = new int[COLUMNS];

    ColumnTintCache() {
        Arrays.fill(waterRgb, UNSET_WATER);
    }

    void reset() {
        Arrays.fill(waterRgb, UNSET_WATER);
        Arrays.fill(blockStateKey, null);
    }

    int lookupWater(int lx, int lz) {
        return ((lx | lz) >= 0 && lx < 16 && lz < 16) ? waterRgb[(lz << 4) | lx] : UNSET_WATER;
    }

    void putWater(int lx, int lz, int rgb) {
        if ((lx | lz) >= 0 && lx < 16 && lz < 16) {
            waterRgb[(lz << 4) | lx] = rgb & 0xFFFFFF;
        }
    }

    int lookupBlockTint(int lx, int lz, Object stateIdentity, int tintIndex, boolean foliageTint) {
        if ((lx | lz) < 0 || lx >= 16 || lz >= 16) {
            return Integer.MIN_VALUE;
        }
        int col = (lz << 4) | lx;
        int tag = ((tintIndex + 1) << 1) | (foliageTint ? 1 : 0) | 0x10000;
        return (blockStateKey[col] == stateIdentity && blockTag[col] == tag)
                ? blockRgb[col]
                : Integer.MIN_VALUE;
    }

    void putBlockTint(
            int lx, int lz, Object stateIdentity, int tintIndex, boolean foliageTint, int rgb) {
        if ((lx | lz) >= 0 && lx < 16 && lz < 16) {
            int col = (lz << 4) | lx;
            blockStateKey[col] = stateIdentity;
            blockTag[col] = ((tintIndex + 1) << 1) | (foliageTint ? 1 : 0) | 0x10000;
            blockRgb[col] = rgb;
        }
    }

    int getOrComputeWater(int lx, int lz, IntSupplier supplier) {
        if ((lx | lz) < 0 || lx >= 16 || lz >= 16) {
            return supplier.getAsInt();
        }
        int col = (lz << 4) | lx;
        int cached = waterRgb[col];
        if (cached != UNSET_WATER) {
            return cached;
        }
        int rgb = supplier.getAsInt() & 0xFFFFFF;
        waterRgb[col] = rgb;
        return rgb;
    }

    int getOrComputeBlockTint(
            int lx,
            int lz,
            Object stateIdentity,
            int tintIndex,
            boolean foliageTint,
            IntSupplier supplier) {
        if ((lx | lz) < 0 || lx >= 16 || lz >= 16) {
            return supplier.getAsInt();
        }
        int col = (lz << 4) | lx;
        int tag = ((tintIndex + 1) << 1) | (foliageTint ? 1 : 0) | 0x10000;
        if (blockStateKey[col] == stateIdentity && blockTag[col] == tag) {
            return blockRgb[col];
        }
        int rgb = supplier.getAsInt();
        blockStateKey[col] = stateIdentity;
        blockTag[col] = tag;
        blockRgb[col] = rgb;
        return rgb;
    }
}
