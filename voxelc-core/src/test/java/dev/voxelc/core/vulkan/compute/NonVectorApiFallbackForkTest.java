package dev.voxelc.core.vulkan.compute;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.simd.VectorApiSupport;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Spawns a clean forked JVM explicitly WITHOUT {@code --add-modules=jdk.incubator.vector} to prove
 * {@link VectorApiSupport}, {@link SectionVisibilityBuilder}, and {@link SectionFrustumCuller}
 * execute scalar fallbacks identically with zero {@code NoClassDefFoundError}.
 */
final class NonVectorApiFallbackForkTest {

    @Test
    void forkedJvmWithoutVectorModuleExecutesFrustumAndVisibilityScalarFallbacksCleanly()
            throws Exception {
        String javaExe = resolveJavaExecutable();
        String schemaClasses =
                Path.of(
                                VectorApiSupport.class
                                        .getProtectionDomain()
                                        .getCodeSource()
                                        .getLocation()
                                        .toURI())
                        .toString();
        String coreClasses =
                Path.of(
                                SectionFrustumCuller.class
                                        .getProtectionDomain()
                                        .getCodeSource()
                                        .getLocation()
                                        .toURI())
                        .toString();
        String testClasses =
                Path.of(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                        .toString();
        String classpath = String.join(File.pathSeparator, schemaClasses, coreClasses, testClasses);

        ProcessBuilder pb =
                new ProcessBuilder(javaExe, "-Xmx128m", "-cp", classpath, Probe.class.getName());
        Process process = pb.start();
        String stdout;
        String stderr;
        try (var out = process.getInputStream();
                var err = process.getErrorStream()) {
            stdout = new String(out.readAllBytes(), StandardCharsets.UTF_8);
            stderr = new String(err.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Forked core fallback probe timed out");
        assertEquals(
                0,
                process.exitValue(),
                "Forked probe failed. stdout=" + stdout + " stderr=" + stderr);
        assertEquals(
                "", stderr.trim(), "Expected zero warnings/exceptions on stderr, got: " + stderr);
        assertTrue(
                stdout.contains("OK:core-scalar-fallback"), "Unexpected probe output: " + stdout);
    }

    private static String resolveJavaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path win = bin.resolve("java.exe");
        if (Files.isExecutable(win)) {
            return win.toString();
        }
        return bin.resolve("java").toString();
    }

    /** Standalone probe entry point running without JUnit or incubator vector modules. */
    public static final class Probe {
        public static void main(String[] args) {
            if (ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent()) {
                throw new AssertionError("jdk.incubator.vector must NOT be present in forked JVM");
            }
            if (VectorApiSupport.isAvailable()) {
                throw new AssertionError(
                        "VectorApiSupport.isAvailable() must be false without incubator module");
            }

            float[] planes =
                    new float[] {
                        1f, 0f, 0f, 32f, // x >= -32
                        -1f, 0f, 0f, 32f, // x <= 32
                        0f, 1f, 0f, 32f, // y >= -32
                        0f, -1f, 0f, 32f, // y <= 32
                        0f, 0f, -1f, -2f, // z <= -2
                        0f, 0f, 1f, 64f // z >= -64
                    };

            if (!SectionFrustumCuller.intersectsSection(planes, 0, 0, -2, 0.0, 0.0, 0.0)) {
                throw new AssertionError("Expected section (0,0,-2) inside frustum");
            }
            if (SectionFrustumCuller.intersectsSection(planes, -4, 0, -2, 0.0, 0.0, 0.0)) {
                throw new AssertionError("Expected section (-4,0,-2) outside frustum");
            }
            long lod2Key = PackedNodeKey.fromSection(2, 0, 0, -4);
            if (!SectionFrustumCuller.intersectsNode(planes, lod2Key, 0.0, -36.0, 0.0)) {
                throw new AssertionError("Expected LOD 2 skirted node to intersect upper frustum");
            }
            if (!SectionFrustumCuller.intersectsSectionForLod(
                    planes, 0, 0, -2, 2, false, 0.0, -36.0, 0.0)) {
                throw new AssertionError(
                        "Expected intersectsSectionForLod to match LOD 2 skirted bounds");
            }

            // Exercise batch culling across >16 sections (exceeding any SIMD lane width) and check
            // exact parity.
            int count = 35;
            float[] minX = new float[count];
            float[] minY = new float[count];
            float[] minZ = new float[count];
            int[] candidateSlots = new int[count];
            int[] expectedSlots = new int[count];
            int expectedCount = 0;
            for (int i = 0; i < count; i++) {
                float x = ((i % 7) - 3) * 16.0f;
                float y = (((i / 7) % 5) - 2) * 16.0f;
                float z = (i % 2 == 0) ? -32.0f : 16.0f;
                minX[i] = x;
                minY[i] = y;
                minZ[i] = z;
                candidateSlots[i] = 100 + i;
                if (SectionFrustumCuller.intersectsRelativeBox(planes, x, y, z)) {
                    expectedSlots[expectedCount++] = 100 + i;
                }
            }

            int[] outSlots = new int[count];
            int outCount =
                    SectionFrustumCuller.filterIntersectingBatch(
                            planes, minX, minY, minZ, candidateSlots, count, outSlots, 0);
            if (outCount != expectedCount) {
                throw new AssertionError(
                        "Expected outCount=" + expectedCount + ", got " + outCount);
            }
            for (int i = 0; i < outCount; i++) {
                if (outSlots[i] != expectedSlots[i]) {
                    throw new AssertionError(
                            "Slot mismatch at "
                                    + i
                                    + ": expected "
                                    + expectedSlots[i]
                                    + ", got "
                                    + outSlots[i]);
                }
            }

            boolean[] divider = new boolean[VoxelCoords.PADDED_VOLUME];
            int solid = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    divider[VoxelCoords.paddedIndex(8, y, z)] = true;
                    solid++;
                }
            }
            short vis = SectionVisibilityBuilder.build(divider, solid);
            if (SectionVisibilityBuilder.canSeeThrough(
                    vis, QuadDirection.EAST.dir(), QuadDirection.WEST.dir())) {
                throw new AssertionError("Expected EAST-WEST occluded in scalar fallback");
            }

            System.out.println("OK:core-scalar-fallback");
        }
    }
}
