package dev.voxelc.schema;

import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.voxelc.testutil.AllocationAssertions;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link AllocationAssertions#assertZeroAllocations} catches both per-iteration and
 * periodic allocations while passing genuinely zero-allocation hot paths.
 */
final class AllocationAssertionsTest {

    private static volatile Object blackhole;

    @Test
    void zeroAllocHotPathPassesAndRealAllocationsStillFail() {
        int[] sink = {0};
        AllocationAssertions.assertZeroAllocations(
                500, 500, () -> sink[0] = (sink[0] + 1) & 0xFF, "purePrimitiveIncrement");

        assertThrows(
                AssertionError.class,
                () ->
                        AllocationAssertions.assertZeroAllocations(
                                200, 100, () -> blackhole = new byte[24], "perIterationAlloc"));

        int[] counter = {0};
        assertThrows(
                AssertionError.class,
                () ->
                        AllocationAssertions.assertZeroAllocations(
                                200,
                                200,
                                () -> {
                                    if ((++counter[0] % 100) == 0) {
                                        blackhole = new byte[32];
                                    }
                                },
                                "periodicAllocEvery100"));
    }
}
