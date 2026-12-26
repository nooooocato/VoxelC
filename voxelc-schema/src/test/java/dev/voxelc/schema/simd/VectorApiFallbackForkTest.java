package dev.voxelc.schema.simd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.meshing.VoxelCoords;
import dev.voxelc.schema.visibility.SectionVisibilityBuilder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Spawns a clean forked JVM explicitly WITHOUT {@code --add-modules=jdk.incubator.vector} (matching
 * non-dev launchers such as PCL2/HMCL/Prism) to verify {@link VectorApiSupport} and {@link
 * SectionVisibilityBuilder} fall back to scalar/SWAR execution with zero errors or warnings.
 */
final class VectorApiFallbackForkTest {

    @Test
    void forkedJvmWithoutVectorModuleFallsBackCleanlyInSchema() throws Exception {
        String javaExe = resolveJavaExecutable();
        String mainClasses =
                Path.of(
                                VectorApiSupport.class
                                        .getProtectionDomain()
                                        .getCodeSource()
                                        .getLocation()
                                        .toURI())
                        .toString();
        String testClasses =
                Path.of(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                        .toString();
        String classpath = mainClasses + File.pathSeparator + testClasses;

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
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Forked schema fallback probe timed out");
        assertEquals(
                0,
                process.exitValue(),
                "Forked probe failed. stdout=" + stdout + " stderr=" + stderr);
        assertEquals(
                "", stderr.trim(), "Expected zero warnings/exceptions on stderr, got: " + stderr);
        assertTrue(
                stdout.contains("OK:schema-scalar-fallback"), "Unexpected probe output: " + stdout);
    }

    private static String resolveJavaExecutable() {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path win = bin.resolve("java.exe");
        if (Files.isExecutable(win)) {
            return win.toString();
        }
        return bin.resolve("java").toString();
    }

    /** Standalone probe entry point running with zero external test framework dependencies. */
    public static final class Probe {
        public static void main(String[] args) {
            if (ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent()) {
                throw new AssertionError(
                        "jdk.incubator.vector must NOT be present in forked launcher JVM");
            }
            if (VectorApiSupport.isAvailable()) {
                throw new AssertionError(
                        "VectorApiSupport.isAvailable() must return false without incubator module");
            }

            boolean[] empty = new boolean[VoxelCoords.PADDED_VOLUME];
            if (SectionVisibilityBuilder.build(empty, 0) != SectionVisibilityBuilder.ALL_VISIBLE) {
                throw new AssertionError("Empty section visibility mismatch");
            }

            boolean[] wall = new boolean[VoxelCoords.PADDED_VOLUME];
            int wallSolid = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    wall[VoxelCoords.paddedIndex(8, y, z)] = true;
                    wallSolid++;
                }
            }
            short wallMask = SectionVisibilityBuilder.build(wall, wallSolid);
            if (SectionVisibilityBuilder.canSeeThrough(
                    wallMask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir())) {
                throw new AssertionError(
                        "Solid divider wall must disconnect EAST and WEST in SWAR fallback");
            }
            if (!SectionVisibilityBuilder.canSeeThrough(
                    wallMask, QuadDirection.EAST.dir(), QuadDirection.UP.dir())) {
                throw new AssertionError("EAST and UP must stay connected in SWAR fallback");
            }

            wall[VoxelCoords.paddedIndex(8, 7, 7)] = false;
            short tunnelMask = SectionVisibilityBuilder.build(wall, wallSolid - 1);
            if (tunnelMask != SectionVisibilityBuilder.ALL_VISIBLE) {
                throw new AssertionError(
                        "1-voxel tunnel must reconnect all 6 faces in SWAR fallback");
            }

            boolean[] cellOpaque = new boolean[8 * 8 * 8];
            for (int my = 0; my < 8; my++) {
                for (int mz = 0; mz < 8; mz++) {
                    cellOpaque[(my * 8 + mz) * 8 + 4] = true;
                }
            }
            short coarseMask = SectionVisibilityBuilder.buildFromCellOpaque(8, cellOpaque);
            if (SectionVisibilityBuilder.canSeeThrough(
                    coarseMask, QuadDirection.EAST.dir(), QuadDirection.WEST.dir())) {
                throw new AssertionError("Coarse 8x8x8 divider wall must disconnect EAST and WEST");
            }

            System.out.println("OK:schema-scalar-fallback");
        }
    }
}
