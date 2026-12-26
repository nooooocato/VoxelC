package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ColumnTintCache} verifying 2D {@code (x, z)} column caching for water and
 * block-state-keyed biome tints across vertical Y layers (FR-5.2).
 */
final class ColumnTintCacheTest {

    @Test
    void cachesWaterTintPerXzColumnAcrossAllYLevels() {
        ColumnTintCache cache = new ColumnTintCache();
        AtomicInteger lookups = new AtomicInteger();

        for (int y = 0; y < 16; y++) {
            int rgb =
                    cache.getOrComputeWater(
                            3,
                            7,
                            () -> {
                                lookups.incrementAndGet();
                                return 0x3F76E4;
                            });
            assertEquals(0x3F76E4, rgb);
        }
        assertEquals(
                1,
                lookups.get(),
                "Water tint must be queried once per (x, z) column across all 16 Y levels");

        int other =
                cache.getOrComputeWater(
                        4,
                        7,
                        () -> {
                            lookups.incrementAndGet();
                            return 0x2255AA;
                        });
        assertEquals(0x2255AA, other);
        assertEquals(2, lookups.get());
    }

    @Test
    void cachesBlockTintPerXzColumnForSameStateAndSeparatesDifferentStatesOrTintIndices() {
        ColumnTintCache cache = new ColumnTintCache();
        Object jungleLeaves = new Object();
        Object grassBlock = new Object();
        AtomicInteger lookups = new AtomicInteger();

        // 12 vertical jungle leaf blocks in the same (x, z) column -> only 1 lookup.
        for (int y = 4; y < 16; y++) {
            int rgb =
                    cache.getOrComputeBlockTint(
                            5,
                            9,
                            jungleLeaves,
                            0,
                            true,
                            () -> {
                                lookups.incrementAndGet();
                                return 0x30BB0B;
                            });
            assertEquals(0x30BB0B, rgb);
        }
        assertEquals(
                1,
                lookups.get(),
                "Identical state/tag in same (x, z) column must reuse cached tint");

        // Different tintIndex on same column must recompute.
        int tint1 =
                cache.getOrComputeBlockTint(
                        5,
                        9,
                        jungleLeaves,
                        1,
                        true,
                        () -> {
                            lookups.incrementAndGet();
                            return 0x44CC22;
                        });
        assertEquals(0x44CC22, tint1);
        assertEquals(2, lookups.get());

        // Different BlockState in same column (e.g. grass block below leaves) must not reuse leaf
        // tint.
        int grassRgb =
                cache.getOrComputeBlockTint(
                        5,
                        9,
                        grassBlock,
                        0,
                        false,
                        () -> {
                            lookups.incrementAndGet();
                            return 0x59C93C;
                        });
        assertEquals(0x59C93C, grassRgb);
        assertEquals(3, lookups.get());
    }

    @Test
    void bypassesCacheForOutOfSectionBorderCoordinates() {
        ColumnTintCache cache = new ColumnTintCache();
        Object leaves = new Object();
        AtomicInteger lookups = new AtomicInteger();

        int a =
                cache.getOrComputeWater(
                        -1,
                        0,
                        () -> {
                            lookups.incrementAndGet();
                            return 0x112233;
                        });
        int b =
                cache.getOrComputeBlockTint(
                        16,
                        0,
                        leaves,
                        0,
                        true,
                        () -> {
                            lookups.incrementAndGet();
                            return 0x445566;
                        });
        assertEquals(0x112233, a);
        assertEquals(0x445566, b);
        assertEquals(2, lookups.get());
    }
}
