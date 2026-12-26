package dev.voxelc.adapter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test proving the production {@code voxelc-adapter} release module:
 *
 * <ol>
 *   <li>Contains zero dev-only debug/automation classes, zero automation Mixins, zero {@code
 *       META-INF/services} debug registrations, and zero bundled debug JARs;
 *   <li>Bundles all 6 internal VoxelC modules plus standalone {@code lz4-java}, {@code lwjgl-ktx},
 *       and {@code slang-java} classes and target-OS native libraries ({@code voxelc.targetOs}) in
 *       the release JAR;
 *   <li>Assigns strictly unique Fabric mod IDs to every nested {@code META-INF/jars/*.jar} entry so
 *       Fabric Loader never crashes on duplicate mod IDs.
 * </ol>
 */
@Tag("contract")
final class ReleaseJarPurityTest {

    private static final List<String> REQUIRED_INTERNAL_JARS =
            List.of(
                    "voxelc-api-",
                    "voxelc-schema-",
                    "voxelc-lod-",
                    "voxelc-texture-",
                    "voxelc-shader-compiler-",
                    "voxelc-core-");

    @Test
    void productionAdapterOutputContainsZeroDebugHarnessClassesOrMixins() throws IOException {
        Path clientClasses = Path.of("build/classes/java/client").toAbsolutePath().normalize();
        assertTrue(
                Files.isDirectory(clientClasses),
                "Compiled client classes dir must exist: " + clientClasses);

        List<String> forbidden = new ArrayList<>();
        scanCompiledClasses(clientClasses, forbidden);
        Path mainClasses = Path.of("build/classes/java/main").toAbsolutePath().normalize();
        if (Files.isDirectory(mainClasses)) {
            scanCompiledClasses(mainClasses, forbidden);
        }
        assertTrue(
                forbidden.isEmpty(),
                "Production voxelc-adapter compiled classes must contain zero dev debug/automation artifacts: "
                        + forbidden);

        String mixinsJson =
                Files.readString(Path.of("src/client/resources/voxelc.client.mixins.json"));
        assertFalse(
                mixinsJson.contains("AutomationMixin"),
                "Production voxelc.client.mixins.json must not include automation Mixins");
        assertFalse(
                mixinsJson.contains("dev.voxelc.debug"),
                "Production voxelc.client.mixins.json must not reference dev.voxelc.debug");

        assertFalse(
                Files.exists(
                        Path.of(
                                "src/main/resources/META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension")),
                "Production src/main must not register a VoxelCDebugExtension service");
        assertFalse(
                Files.exists(
                        Path.of(
                                "src/client/resources/META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension")),
                "Production src/client must not register a VoxelCDebugExtension service");

        String buildGradle = Files.readString(Path.of("build.gradle"));
        assertFalse(
                buildGradle.contains("include project(':voxelc-debug-"),
                "Production voxelc-adapter/build.gradle must never JiJ-include debug modules");
        assertFalse(
                buildGradle.contains("implementation project(':voxelc-debug-"),
                "Production voxelc-adapter/build.gradle must never depend on debug modules");

        Path libsDir = Path.of("build/libs").toAbsolutePath().normalize();
        assertTrue(Files.isDirectory(libsDir), "Release libs dir must exist: " + libsDir);
        List<Path> releaseJars;
        try (Stream<Path> jars = Files.list(libsDir)) {
            releaseJars =
                    jars.filter(p ->
                                    p.getFileName().toString().startsWith("voxelc-")
                                            && p.getFileName().toString().endsWith(".jar")
                                            && !p.getFileName().toString().endsWith("-sources.jar")
                                            && !p.getFileName().toString().endsWith("-dev.jar"))
                            .toList();
        }
        assertFalse(
                releaseJars.isEmpty(),
                "Expected at least one built release voxelc-*.jar in " + libsDir);
        for (Path jar : releaseJars) {
            verifyJarPurityAndPackaging(jar);
        }
    }

    private static void scanCompiledClasses(Path root, List<String> forbidden) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .filter(rel ->
                            rel.startsWith("dev/voxelc/debug/")
                                    || rel.startsWith("dev/voxelc/adapter/automation/")
                                    || rel.contains("AutomationMixin")
                                    || rel.contains("InspectionFreeCam")
                                    || rel.contains("VclodOfflineAnalyzer")
                                    || rel.contains("VclodPackReader")
                                    || rel.contains("StandaloneInspectorServer"))
                    .forEach(forbidden::add);
        }
    }

    private static void verifyJarPurityAndPackaging(Path jarPath) throws IOException {
        List<String> violations = new ArrayList<>();
        Set<String> nestedJarNames = new LinkedHashSet<>();
        Map<String, String> modIdToJar = new LinkedHashMap<>();
        List<String> duplicateModIds = new ArrayList<>();
        List<String> missingModJsonJars = new ArrayList<>();
        Set<String> outerDeclaredJars = new LinkedHashSet<>();

        boolean hasLz4Class = false;
        boolean hasKtxClass = false;
        boolean hasKtxNative = false;
        boolean hasSlangClass = false;
        boolean hasSlangNative = false;

        String targetOs = resolveTargetOs();
        String expectedKtxNativeSuffix = expectedKtxNativePathSuffix(targetOs);

        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(jarPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (isForbiddenEntry(name)) {
                    violations.add(name);
                }
                if ("net/jpountz/lz4/LZ4Factory.class".equals(name)) {
                    hasLz4Class = true;
                }
                if ("org/lwjgl/util/ktx/KTX.class".equals(name)) {
                    hasKtxClass = true;
                }
                if (matchesNativePath(name, expectedKtxNativeSuffix)) {
                    hasKtxNative = true;
                }
                if ("io/github/refux/slang/GlobalSession.class".equals(name)) {
                    hasSlangClass = true;
                }
                if (matchesSlangNative(name, targetOs)) {
                    hasSlangNative = true;
                }
                if ("fabric.mod.json".equals(name)) {
                    String outerJson = new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                    JsonObject root = JsonParser.parseString(outerJson).getAsJsonObject();
                    if (root.has("jars") && root.get("jars").isJsonArray()) {
                        for (JsonElement elem : root.getAsJsonArray("jars")) {
                            if (elem.isJsonObject() && elem.getAsJsonObject().has("file")) {
                                outerDeclaredJars.add(
                                        elem.getAsJsonObject().get("file").getAsString());
                            }
                        }
                    }
                } else if (!entry.isDirectory()
                        && name.startsWith("META-INF/jars/")
                        && name.endsWith(".jar")) {
                    String fileName = name.substring("META-INF/jars/".length());
                    nestedJarNames.add(fileName);
                    byte[] nestedBytes = zis.readAllBytes();
                    NestedJarScan scan =
                            inspectNestedJar(nestedBytes, expectedKtxNativeSuffix, targetOs);
                    hasLz4Class |= scan.hasLz4Class;
                    hasKtxClass |= scan.hasKtxClass;
                    hasKtxNative |= scan.hasKtxNative;
                    hasSlangClass |= scan.hasSlangClass;
                    hasSlangNative |= scan.hasSlangNative;
                    for (String bad : scan.forbiddenEntries) {
                        violations.add(fileName + "!" + bad);
                    }
                    if (scan.fabricModId == null || scan.fabricModId.isBlank()) {
                        missingModJsonJars.add(fileName);
                    } else {
                        String prev = modIdToJar.putIfAbsent(scan.fabricModId, fileName);
                        if (prev != null) {
                            duplicateModIds.add(
                                    scan.fabricModId + " (" + prev + " vs " + fileName + ")");
                        }
                    }
                }
                zis.closeEntry();
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Release JAR "
                        + jarPath.getFileName()
                        + " must contain zero dev debug harness entries: "
                        + violations);

        for (String requiredPrefix : REQUIRED_INTERNAL_JARS) {
            boolean found = nestedJarNames.stream().anyMatch(n -> n.startsWith(requiredPrefix));
            assertTrue(
                    found,
                    "Release JAR "
                            + jarPath.getFileName()
                            + " missing required internal module JiJ prefix '"
                            + requiredPrefix
                            + "'; found: "
                            + nestedJarNames);
        }

        assertTrue(
                hasLz4Class,
                "Release JAR "
                        + jarPath.getFileName()
                        + " must bundle net/jpountz/lz4/LZ4Factory.class via JiJ (nested jars: "
                        + nestedJarNames
                        + ")");
        assertTrue(
                hasKtxClass,
                "Release JAR "
                        + jarPath.getFileName()
                        + " must bundle org/lwjgl/util/ktx/KTX.class (nested jars: "
                        + nestedJarNames
                        + ")");
        assertTrue(
                hasKtxNative,
                "Release JAR "
                        + jarPath.getFileName()
                        + " must bundle target-OS ("
                        + targetOs
                        + ") LWJGL KTX native '"
                        + expectedKtxNativeSuffix
                        + "' (nested jars: "
                        + nestedJarNames
                        + ")");
        assertTrue(
                hasSlangClass,
                "Release JAR "
                        + jarPath.getFileName()
                        + " must bundle io/github/refux/slang/GlobalSession.class (nested jars: "
                        + nestedJarNames
                        + ")");
        assertTrue(
                hasSlangNative,
                "Release JAR "
                        + jarPath.getFileName()
                        + " must bundle target-OS ("
                        + targetOs
                        + ") Slang compiler native ("
                        + describeExpectedSlangNative(targetOs)
                        + ") (nested jars: "
                        + nestedJarNames
                        + ")");

        assertTrue(
                missingModJsonJars.isEmpty(),
                "Every nested META-INF/jars/*.jar must carry a valid fabric.mod.json with id; missing: "
                        + missingModJsonJars);
        assertTrue(
                duplicateModIds.isEmpty(),
                "Nested META-INF/jars/*.jar must have strictly unique Fabric mod IDs; duplicates: "
                        + duplicateModIds);
        for (String nestedName : nestedJarNames) {
            assertTrue(
                    outerDeclaredJars.contains("META-INF/jars/" + nestedName),
                    "Outer fabric.mod.json 'jars' array must declare META-INF/jars/"
                            + nestedName
                            + "; declared: "
                            + outerDeclaredJars);
        }
    }

    private static boolean isForbiddenEntry(String name) {
        return name.startsWith("dev/voxelc/debug/")
                || name.contains("AutomationMixin")
                || name.contains("InspectionFreeCam")
                || name.contains("VclodOfflineAnalyzer")
                || name.contains("VclodPackReader")
                || name.contains("StandaloneInspectorServer")
                || name.contains("voxelc-debug-")
                || name.endsWith("META-INF/services/dev.voxelc.adapter.debug.VoxelCDebugExtension");
    }

    private record NestedJarScan(
            String fabricModId,
            boolean hasLz4Class,
            boolean hasKtxClass,
            boolean hasKtxNative,
            boolean hasSlangClass,
            boolean hasSlangNative,
            List<String> forbiddenEntries) {}

    private static NestedJarScan inspectNestedJar(
            byte[] nestedBytes, String expectedKtxNativeSuffix, String targetOs)
            throws IOException {
        String modId = null;
        boolean hasLz4Class = false;
        boolean hasKtxClass = false;
        boolean hasKtxNative = false;
        boolean hasSlangClass = false;
        boolean hasSlangNative = false;
        List<String> forbidden = new ArrayList<>();

        try (ZipInputStream inner = new ZipInputStream(new ByteArrayInputStream(nestedBytes))) {
            ZipEntry entry;
            while ((entry = inner.getNextEntry()) != null) {
                String name = entry.getName();
                if (isForbiddenEntry(name)) {
                    forbidden.add(name);
                }
                if ("fabric.mod.json".equals(name)) {
                    String json = new String(inner.readAllBytes(), StandardCharsets.UTF_8);
                    JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                    JsonElement idElem = obj.get("id");
                    assertNotNull(idElem, "Nested fabric.mod.json missing 'id': " + json);
                    modId = idElem.getAsString();
                } else if ("net/jpountz/lz4/LZ4Factory.class".equals(name)) {
                    hasLz4Class = true;
                } else if ("org/lwjgl/util/ktx/KTX.class".equals(name)) {
                    hasKtxClass = true;
                } else if (matchesNativePath(name, expectedKtxNativeSuffix)) {
                    hasKtxNative = true;
                } else if ("io/github/refux/slang/GlobalSession.class".equals(name)) {
                    hasSlangClass = true;
                } else if (matchesSlangNative(name, targetOs)) {
                    hasSlangNative = true;
                }
                inner.closeEntry();
            }
        }
        return new NestedJarScan(
                modId,
                hasLz4Class,
                hasKtxClass,
                hasKtxNative,
                hasSlangClass,
                hasSlangNative,
                forbidden);
    }

    private static String resolveTargetOs() {
        String prop = System.getProperty("voxelc.targetOs", "").trim().toLowerCase(Locale.ROOT);
        if (!prop.isEmpty()) {
            if ("macos-arm64".equals(prop) || "macos-aarch64".equals(prop)) {
                return "macos";
            }
            return prop;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("mac")) {
            return "macos";
        }
        return "linux";
    }

    private static boolean matchesNativePath(String entryName, String expectedSuffix) {
        return entryName.equals(expectedSuffix) || entryName.endsWith("/" + expectedSuffix);
    }

    private static String expectedKtxNativePathSuffix(String targetOs) {
        return switch (targetOs) {
            case "windows" -> "windows/x64/org/lwjgl/ktx/ktx.dll";
            case "macos" -> "macos/arm64/org/lwjgl/ktx/libktx.dylib";
            default -> "linux/x64/org/lwjgl/ktx/libktx.so";
        };
    }

    private static boolean matchesSlangNative(String entryName, String targetOs) {
        String fileName = entryName.substring(entryName.lastIndexOf('/') + 1);
        return switch (targetOs) {
            case "windows" ->
                    entryName.contains("windows/x86_64/lib/")
                            && ("slang-compiler.dll".equals(fileName)
                                    || "slang.dll".equals(fileName));
            case "macos" ->
                    entryName.contains("macos/aarch64/lib/")
                            && ("libslang.dylib".equals(fileName)
                                    || (fileName.startsWith("libslang-compiler.")
                                            && fileName.endsWith(".dylib")));
            default ->
                    entryName.contains("linux/x86_64/lib/")
                            && ("libslang.so".equals(fileName)
                                    || fileName.startsWith("libslang-compiler.so"));
        };
    }

    private static String describeExpectedSlangNative(String targetOs) {
        return switch (targetOs) {
            case "windows" -> "windows/x86_64/lib/slang-compiler.dll";
            case "macos" -> "macos/aarch64/lib/libslang-compiler.*.dylib";
            default -> "linux/x86_64/lib/libslang-compiler.so*";
        };
    }
}
