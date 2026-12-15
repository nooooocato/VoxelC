package dev.voxelc.adapter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract test proving the production {@code voxelc-adapter} release module contains zero
 * dev-only debug/automation classes, zero automation Mixins, zero {@code META-INF/services}
 * debug registrations, and zero bundled debug JARs in {@code build/libs}.
 */
@Tag("contract")
final class ReleaseJarPurityTest {

    @Test
    void productionAdapterOutputContainsZeroDebugHarnessClassesOrMixins() throws IOException {
        Path clientClasses = Path.of("build/classes/java/client").toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(clientClasses), "Compiled client classes dir must exist: " + clientClasses);

        List<String> forbidden = new ArrayList<>();
        scanCompiledClasses(clientClasses, forbidden);
        Path mainClasses = Path.of("build/classes/java/main").toAbsolutePath().normalize();
        if (Files.isDirectory(mainClasses)) {
            scanCompiledClasses(mainClasses, forbidden);
        }
        assertTrue(forbidden.isEmpty(),
                "Production voxelc-adapter compiled classes must contain zero dev debug/automation artifacts: "
                        + forbidden);

        String mixinsJson = Files.readString(Path.of("src/client/resources/voxelc.client.mixins.json"));
        assertFalse(mixinsJson.contains("AutomationMixin"),
                "Production voxelc.client.mixins.json must not include automation Mixins");
        assertFalse(mixinsJson.contains("dev.voxelc.debug"),
                "Production voxelc.client.mixins.json must not reference dev.voxelc.debug");

        assertFalse(Files.exists(Path.of("src/main/resources/META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension")),
                "Production src/main must not register a VoxelCDebugExtension service");
        assertFalse(Files.exists(Path.of("src/client/resources/META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension")),
                "Production src/client must not register a VoxelCDebugExtension service");

        String buildGradle = Files.readString(Path.of("build.gradle"));
        assertFalse(buildGradle.contains("include project(':voxelc-debug-"),
                "Production voxelc-adapter/build.gradle must never JiJ-include debug modules");
        assertFalse(buildGradle.contains("implementation project(':voxelc-debug-"),
                "Production voxelc-adapter/build.gradle must never depend on debug modules");

        Path libsDir = Path.of("build/libs").toAbsolutePath().normalize();
        if (Files.isDirectory(libsDir)) {
            try (Stream<Path> jars = Files.list(libsDir)) {
                List<Path> releaseJars = jars
                        .filter(p -> p.getFileName().toString().startsWith("voxelc-")
                                && p.getFileName().toString().endsWith(".jar")
                                && !p.getFileName().toString().endsWith("-sources.jar"))
                        .toList();
                for (Path jar : releaseJars) {
                    verifyJarPurity(jar);
                }
            }
        }
    }

    private static void scanCompiledClasses(Path root, List<String> forbidden) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(rel -> rel.startsWith("dev/voxelc/debug/")
                            || rel.startsWith("dev/voxelc/adapter/automation/")
                            || rel.contains("AutomationMixin")
                            || rel.contains("InspectionFreeCam")
                            || rel.contains("VclodOfflineAnalyzer")
                            || rel.contains("VclodPackReader")
                            || rel.contains("StandaloneInspectorServer"))
                    .forEach(forbidden::add);
        }
    }

    private static void verifyJarPurity(Path jarPath) throws IOException {
        List<String> violations = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(jarPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.startsWith("dev/voxelc/debug/")
                        || name.contains("AutomationMixin")
                        || name.contains("InspectionFreeCam")
                        || name.contains("VclodOfflineAnalyzer")
                        || name.contains("VclodPackReader")
                        || name.contains("StandaloneInspectorServer")
                        || name.contains("voxelc-debug-")
                        || name.endsWith("META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension")) {
                    violations.add(name);
                }
                zis.closeEntry();
            }
        }
        assertTrue(violations.isEmpty(), "Release JAR " + jarPath.getFileName()
                + " must contain zero dev debug harness entries: " + violations);
    }
}
