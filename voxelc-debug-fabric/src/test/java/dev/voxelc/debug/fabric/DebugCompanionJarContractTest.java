package dev.voxelc.debug.fabric;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarInputStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test verifying the dev-only {@code voxelc-debug-fabric} companion mod JAR embeds {@code
 * voxelc-debug-core} via Fabric Jar-in-Jar so {@code -Dfabric.addMods} resolves all
 * capture/X-ray/repro classes on Fabric's {@code KnotClassLoader}.
 */
@Tag("contract")
final class DebugCompanionJarContractTest {

    @Test
    void companionJarEmbedsDebugCoreJarInJarAndSpiRegistration() throws IOException {
        Path libsDir = Path.of("build/libs").toAbsolutePath().normalize();
        Path companionJar;
        try (Stream<Path> files = Files.list(libsDir)) {
            companionJar =
                    files.filter(
                                    p -> {
                                        String n = p.getFileName().toString();
                                        return n.startsWith("voxelc-debug-fabric-")
                                                && n.endsWith(".jar")
                                                && !n.endsWith("-sources.jar");
                                    })
                            .findFirst()
                            .orElseThrow(() ->
                                    new AssertionError("Companion JAR not found in " + libsDir));
        }

        try (JarFile jar = new JarFile(companionJar.toFile())) {
            JarEntry modJsonEntry = jar.getJarEntry("fabric.mod.json");
            assertNotNull(modJsonEntry, "fabric.mod.json missing from " + companionJar);
            String modJson =
                    new String(
                            jar.getInputStream(modJsonEntry).readAllBytes(),
                            StandardCharsets.UTF_8);
            assertTrue(
                    modJson.contains("META-INF/jars/voxelc-debug-core-"),
                    "fabric.mod.json must declare embedded voxelc-debug-core JiJ entry: "
                            + modJson);

            assertNotNull(
                    jar.getJarEntry(
                            "META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension"),
                    "ServiceLoader registration missing from " + companionJar);

            JarEntry embeddedCore =
                    jar.stream()
                            .filter(e ->
                                    e.getName().startsWith("META-INF/jars/voxelc-debug-core-")
                                            && e.getName().endsWith(".jar"))
                            .findFirst()
                            .orElseThrow(() ->
                                    new AssertionError(
                                            "Embedded META-INF/jars/voxelc-debug-core-*.jar missing from "
                                                    + companionJar));

            byte[] innerBytes = jar.getInputStream(embeddedCore).readAllBytes();
            boolean hasInnerModJson = false;
            boolean hasCaptureDirMgr = false;
            try (JarInputStream jis = new JarInputStream(new ByteArrayInputStream(innerBytes))) {
                JarEntry entry;
                while ((entry = jis.getNextJarEntry()) != null) {
                    if ("fabric.mod.json".equals(entry.getName())) {
                        hasInnerModJson = true;
                    } else if ("dev/voxelc/debug/core/capture/CaptureDirectoryManager.class"
                            .equals(entry.getName())) {
                        hasCaptureDirMgr = true;
                    }
                }
            }
            assertTrue(
                    hasInnerModJson,
                    "Embedded voxelc-debug-core JAR must have Loom-generated fabric.mod.json");
            assertTrue(
                    hasCaptureDirMgr,
                    "Embedded voxelc-debug-core JAR must contain CaptureDirectoryManager.class");
        }
    }
}
