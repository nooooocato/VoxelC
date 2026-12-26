package dev.voxelc.core.simd;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.vulkan.compute.SectionFrustumCuller;
import dev.voxelc.schema.simd.VectorApiSupport;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Verifies that JDK 25 explicit Vector API ({@code jdk.incubator.vector}) is active under test
 * execution and produces bit-exact results matching scalar references across vector-width & tail
 * sizes.
 */
final class VectorSimdKernelsTest {

    @Test
    void vectorApiModuleIsDetectedAndActive() {
        assertTrue(
                VectorApiSupport.isAvailable(),
                "jdk.incubator.vector must be available when Gradle passes --add-modules=jdk.incubator.vector");
    }

    @Test
    void simdBatchFrustumCullerMatchesScalarReferenceAcrossAllBatchLengths() {
        float[] planes =
                new float[] {
                    0.70710678f, 0f, -0.70710678f, 32f,
                    -0.70710678f, 0f, -0.70710678f, 32f,
                    0f, 0.70710678f, -0.70710678f, 32f,
                    0f, -0.70710678f, -0.70710678f, 32f,
                    0f, 0f, -1f, 0f,
                    0f, 0f, 1f, 512f
                };
        double camX = 1_000_008.5;
        double camY = 64.25;
        double camZ = -2_000_004.75;
        int camSecX = Math.floorDiv((int) Math.floor(camX), 16);
        int camSecY = Math.floorDiv((int) Math.floor(camY), 16);
        int camSecZ = Math.floorDiv((int) Math.floor(camZ), 16);

        Random rng = new Random(0x51D_F00DL);
        int[] lengths = {1, 3, 4, 7, 8, 9, 15, 16, 17, 65, 200};
        for (int n : lengths) {
            float[] minX = new float[n];
            float[] minY = new float[n];
            float[] minZ = new float[n];
            int[] slots = new int[n];
            int[] expected = new int[n];
            int expectedCount = 0;

            for (int i = 0; i < n; i++) {
                int sx = camSecX + rng.nextInt(80) - 40;
                int sy = camSecY + rng.nextInt(32) - 16;
                int sz = camSecZ + rng.nextInt(80) - 40;
                minX[i] = (float) ((sx << 4) - camX);
                minY[i] = (float) ((sy << 4) - camY);
                minZ[i] = (float) ((sz << 4) - camZ);
                slots[i] = i + 100;
                if (SectionFrustumCuller.intersectsRelativeBox(planes, minX[i], minY[i], minZ[i])) {
                    expected[expectedCount++] = slots[i];
                }
            }

            int[] actual = new int[n];
            int actualCount =
                    SectionFrustumCuller.filterIntersectingBatch(
                            planes, minX, minY, minZ, slots, n, actual, 0);

            assertEquals(expectedCount, actualCount, "Count mismatch for batch size n=" + n);
            assertArrayEquals(
                    Arrays.copyOf(expected, expectedCount),
                    Arrays.copyOf(actual, actualCount),
                    "Slot ordering mismatch for batch size n=" + n);
        }
    }
}
