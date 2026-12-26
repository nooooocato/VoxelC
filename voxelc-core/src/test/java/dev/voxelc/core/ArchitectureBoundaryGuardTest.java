package dev.voxelc.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Automated CI architectural fitness functions enforcing VoxelC's 10-module boundaries, Renderpearl
 * Vulkan package confinement (SpongePowered Mixin aware), and unified {@code VulkanSync2} barrier
 * ownership across all source sets.
 */
@Tag("contract")
class ArchitectureBoundaryGuardTest {

    private static final List<String> ALL_MODULES =
            List.of(
                    "voxelc-api",
                    "voxelc-schema",
                    "voxelc-lod",
                    "voxelc-texture",
                    "voxelc-shader-compiler",
                    "voxelc-core",
                    "voxelc-adapter",
                    "voxelc-agent",
                    "voxelc-debug-core",
                    "voxelc-debug-fabric");

    private static final Map<String, List<String>> FORBIDDEN_PREFIXES_BY_MODULE =
            createModuleRules();

    private static final String RENDERPEARL_VULKAN_PREFIX =
            "com.mojang.renderpearl.backend.vulkan.";
    private static final String REFUX_SLANG_PREFIX = "io.github.refux.slang.";

    /**
     * Explicit temporary allowlist of non-Mixin adapter files referencing {@code
     * com.mojang.renderpearl.backend.vulkan.*}. Converged to zero entries in Track E.
     */
    private static final Set<String> TEMPORARY_RENDERPEARL_ALLOWLIST = Set.of();

    /**
     * Legacy allowlist of staged classes from {@code dual_tier_texture_contract_p0_20261204}.
     * Converged to zero entries: all 5 Tier-A classes are live-wired into {@code voxelc-adapter}.
     */
    private static final Set<String> PAUSED_DUAL_TIER_ALLOWLIST = Set.of();

    private static final Set<String> PAUSED_DUAL_TIER_INTERNAL_HELPERS = Set.of();

    private static final Set<String> ALLOWED_SYNC2_BARRIER_FILES =
            Set.of(
                    "voxelc-core/src/main/java/dev/voxelc/core/vulkan/runtime/VulkanSync2.java",
                    "voxelc-core/src/main/java/dev/voxelc/core/rendergraph/Sync2BarrierEmitter.java");

    private static final Pattern LEGACY_BARRIER_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_$])vkCmdPipelineBarrier(?![A-Za-z0-9_$])");
    private static final Pattern SYNC2_BARRIER_PATTERN =
            Pattern.compile("(?<![A-Za-z0-9_$])vkCmdPipelineBarrier2(?:KHR)?(?![A-Za-z0-9_$])");
    private static final Pattern MIXIN_ANNOTATION_PATTERN =
            Pattern.compile(
                    "@(?:org\\.spongepowered\\.asm\\.mixin\\.)?(?:Mixin|Accessor)(?![A-Za-z0-9_$])");
    private static final Pattern HEAVY_TEST_TIER_TAG_PATTERN =
            Pattern.compile("@Tag\\s*\\(\\s*\"(?:contract|integration|gpu|atlas)\"\\s*\\)");
    private static final List<String> HEAVY_TEST_TOKENS =
            List.of(
                    "RefuxSlangBackend",
                    "createGlobalSession",
                    "vkCreateInstance",
                    "vkCreateDevice");
    private static final Set<String> DIRECT_SLANG_TEST_ALLOWLIST =
            Set.of(
                    "voxelc-core/src/test/java/dev/voxelc/core/shader/SlangCompilerDiskCacheTest.java",
                    "voxelc-core/src/test/java/dev/voxelc/core/ArchitectureBoundaryGuardTest.java");

    private static Map<String, List<String>> createModuleRules() {
        Map<String, List<String>> rules = new LinkedHashMap<>();
        rules.put(
                "voxelc-api",
                List.of(
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "org.lwjgl.",
                        "org.joml.",
                        "org.slf4j.",
                        "net.jpountz.",
                        "dev.voxelc.schema.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.core.",
                        "dev.voxelc.compiler.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-schema",
                List.of(
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "org.lwjgl.",
                        "org.joml.",
                        "org.slf4j.",
                        "net.jpountz.",
                        "dev.voxelc.api.",
                        "dev.voxelc.core.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.compiler.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-lod",
                List.of(
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "org.lwjgl.",
                        "org.joml.",
                        "net.jpountz.",
                        "dev.voxelc.core.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.compiler.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-texture",
                List.of(
                        "org.lwjgl.vulkan.",
                        "org.lwjgl.util.vma.",
                        "org.lwjgl.opencl.",
                        "org.joml.",
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "dev.voxelc.schema.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.core.",
                        "dev.voxelc.compiler.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-shader-compiler",
                List.of(
                        "org.lwjgl.",
                        "org.joml.",
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "dev.voxelc.api.",
                        "dev.voxelc.schema.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.core.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug."));
        rules.put(
                "voxelc-core",
                List.of(
                        "org.lwjgl.opencl.",
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "net.jpountz.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-adapter",
                List.of(
                        "org.lwjgl.opencl.",
                        "dev.voxelc.agent.",
                        "dev.voxelc.debug.",
                        "dev.voxelc.core.vulkan.runtime.FrameResourceTable",
                        "dev.voxelc.core.rendergraph.FramePassActivation",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-agent",
                List.of(
                        "jdk.jfr.",
                        "org.lwjgl.",
                        "org.joml.",
                        "org.slf4j.",
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "dev.voxelc.schema.",
                        "dev.voxelc.lod.",
                        "dev.voxelc.core.",
                        "dev.voxelc.compiler.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.debug.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-debug-core",
                List.of(
                        "org.lwjgl.opencl.",
                        "net.minecraft.",
                        "com.mojang.",
                        "net.fabricmc.",
                        "dev.voxelc.adapter.",
                        "dev.voxelc.texture.",
                        "dev.voxelc.agent.",
                        REFUX_SLANG_PREFIX));
        rules.put(
                "voxelc-debug-fabric",
                List.of(
                        "org.lwjgl.opencl.",
                        RENDERPEARL_VULKAN_PREFIX,
                        "dev.voxelc.agent.",
                        REFUX_SLANG_PREFIX));
        return Map.copyOf(rules);
    }

    @Test
    void stripperEliminatesCommentsStringsAndTextBlocksWithoutHidingCode() {
        String sample =
                """
                package dev.example;
                // import net.minecraft.client.Minecraft;
                /**
                 * Third-party compiler bindings (such as {@code io.github.refux.slang.*})
                 * and legacy VK10.vkCmdPipelineBarrier notes.
                 */
                class Torture {
                    char quote = '"';
                    char slash = '/';
                    String literal = "org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(\\"quoted\\")";
                    String slang = \"\"\"
                            import net.minecraft.world.Level;
                            // embedded "quotes" and \\"escaped\\"
                            vkCmdPipelineBarrier2KHR(cmd, dep);
                            \"\"\";
                    void realCall() {
                        org.lwjgl.vulkan.VK13.vkCmdPipelineBarrier2(null, null);
                        var ref = org.lwjgl.vulkan.VK13::vkCmdPipelineBarrier2;
                    }
                }
                """;

        String stripped = stripCommentsAndLiterals(sample);
        assertFalse(
                containsPackagePrefix(stripped, "net.minecraft."),
                "Line comment / text block must be stripped");
        assertFalse(
                containsPackagePrefix(stripped, REFUX_SLANG_PREFIX), "Javadoc must be stripped");
        assertFalse(
                LEGACY_BARRIER_PATTERN.matcher(stripped).find(),
                "Block comment barrier mention must be stripped");
        assertFalse(
                stripped.contains("vkCmdPipelineBarrier2KHR"),
                "Text block barrier mention must be stripped");
        assertTrue(
                containsPackagePrefix(stripped, "org.lwjgl.vulkan."),
                "Real FQN must remain visible");
        assertTrue(
                SYNC2_BARRIER_PATTERN.matcher(stripped).find(),
                "Real barrier call / method ref must remain visible");
    }

    @Test
    void stripperHandlesCharEscapesAndTrailingLineComment() {
        String sample = "char c = '\\''; String s = \"net.minecraft.A\\\\\"; // com.mojang.B";
        String stripped = stripCommentsAndLiterals(sample);
        assertFalse(containsPackagePrefix(stripped, "net.minecraft."));
        assertFalse(containsPackagePrefix(stripped, "com.mojang."));
        assertTrue(stripped.contains("char c ="));

        // Text block ending with an unescaped quote right before closing """ (JLS 3.10.6)
        String trailingQuoteTextBlock =
                "String t = \"\"\"\nhello \"net.minecraft.X\"\"\"\";\norg.lwjgl.vulkan.VK13.noop();";
        String strippedBlock = stripCommentsAndLiterals(trailingQuoteTextBlock);
        assertFalse(containsPackagePrefix(strippedBlock, "net.minecraft."));
        assertTrue(
                containsPackagePrefix(strippedBlock, "org.lwjgl.vulkan."),
                "Trailing quote inside text block must not desynchronize subsequent code");
    }

    @Test
    void enforceEightModuleImportAndFqnIsolation() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (Map.Entry<String, List<String>> entry : FORBIDDEN_PREFIXES_BY_MODULE.entrySet()) {
            String module = entry.getKey();
            List<String> forbiddenPrefixes = entry.getValue();
            for (Path file : listModuleJavaFiles(repoRoot, module)) {
                String rel = toUnixRelative(repoRoot, file);
                if (rel.endsWith("/ArchitectureBoundaryGuardTest.java")) {
                    continue;
                }
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                for (String prefix : forbiddenPrefixes) {
                    if (containsPackagePrefix(stripped, prefix)) {
                        violations.add(rel + " -> forbidden '" + prefix + "*'");
                    }
                }
                if (module.equals("voxelc-shader-compiler")
                        && !rel.contains("/dev/voxelc/compiler/backend/refux/")
                        && containsPackagePrefix(stripped, REFUX_SLANG_PREFIX)) {
                    violations.add(
                            rel
                                    + " -> '"
                                    + REFUX_SLANG_PREFIX
                                    + "*' must stay inside dev.voxelc.compiler.backend.refux");
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Module isolation boundary violations detected:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceRenderpearlVulkanPackageConfinement() throws IOException {
        assertTrue(
                TEMPORARY_RENDERPEARL_ALLOWLIST.isEmpty(),
                "TEMPORARY_RENDERPEARL_ALLOWLIST must remain empty after Track C/E convergence");
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (Path file : listModuleJavaFiles(repoRoot, "voxelc-adapter")) {
            String rel = toUnixRelative(repoRoot, file);
            String stripped = stripCommentsAndLiterals(Files.readString(file));
            if (!containsPackagePrefix(stripped, RENDERPEARL_VULKAN_PREFIX)) {
                continue;
            }
            if (rel.contains("/dev/voxelc/adapter/backend/vulkan/")) {
                continue;
            }
            if (rel.contains("/dev/voxelc/adapter/mixin/")
                    && MIXIN_ANNOTATION_PATTERN.matcher(stripped).find()) {
                continue;
            }
            violations.add(rel);
        }

        assertTrue(
                violations.isEmpty(),
                "Forbidden com.mojang.renderpearl.backend.vulkan.* usage outside dev.voxelc.adapter.backend.vulkan "
                        + "and @Mixin/@Accessor types in dev.voxelc.adapter.mixin:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceCoreHasNoDebugCapturePackage() {
        Path repoRoot = findRepoRoot();
        Path legacyCaptureDir =
                repoRoot.resolve("voxelc-core/src/main/java/dev/voxelc/core/capture");
        assertFalse(
                Files.exists(legacyCaptureDir),
                "Cold-path capture/decoder/diff classes must live in dev-only voxelc-debug-core, not voxelc-core");
        assertTrue(
                Files.isDirectory(
                        repoRoot.resolve(
                                "voxelc-debug-core/src/main/java/dev/voxelc/debug/core/capture")),
                "voxelc-debug-core must house dev.voxelc.debug.core.capture");
    }

    @Test
    void enforceBlockingMethodLevelPmdGateWiredIntoCheck() throws IOException {
        Path repoRoot = findRepoRoot();
        Path ruleset = repoRoot.resolve("config/pmd/ci-blocking-ruleset.xml");
        assertTrue(
                Files.isRegularFile(ruleset),
                "Blocking PMD ruleset config/pmd/ci-blocking-ruleset.xml must exist");
        String rulesetXml = Files.readString(ruleset);
        assertTrue(
                rulesetXml.contains("category/java/design.xml/CyclomaticComplexity"),
                "ci-blocking-ruleset.xml must enforce CyclomaticComplexity");
        assertTrue(
                rulesetXml.contains("name=\"methodReportLevel\" value=\"80\""),
                "ci-blocking-ruleset.xml must set methodReportLevel=80");
        assertTrue(
                rulesetXml.contains("name=\"classReportLevel\" value=\"999999\""),
                "ci-blocking-ruleset.xml must set classReportLevel=999999 to avoid forced class splits");

        String rootBuild = Files.readString(repoRoot.resolve("build.gradle"));
        assertTrue(
                rootBuild.contains("config/pmd/ci-blocking-ruleset.xml"),
                "Root build.gradle must reference config/pmd/ci-blocking-ruleset.xml");
        assertTrue(
                rootBuild.contains("pmdBlockingMain") && rootBuild.contains("pmdBlockingClient"),
                "Root build.gradle must register pmdBlockingMain and pmdBlockingClient tasks");
        assertTrue(
                rootBuild.contains("ignoreFailures = false"),
                "Blocking PMD tasks must enforce ignoreFailures = false");
    }

    @Test
    void enforceAdapterReleaseModExcludesDebugAutomationAndMixins() throws IOException {
        Path repoRoot = findRepoRoot();
        assertFalse(
                Files.exists(
                        repoRoot.resolve(
                                "voxelc-adapter/src/client/java/dev/voxelc/adapter/automation")),
                "Automation suite must live in dev-only voxelc-debug-fabric, not production voxelc-adapter");
        assertTrue(
                Files.isDirectory(
                        repoRoot.resolve(
                                "voxelc-debug-fabric/src/client/java/dev/voxelc/debug/fabric")),
                "voxelc-debug-fabric must house dev.voxelc.debug.fabric");
        String adapterMixins =
                Files.readString(
                        repoRoot.resolve(
                                "voxelc-adapter/src/client/resources/voxelc.client.mixins.json"));
        assertFalse(
                adapterMixins.contains("AutomationMixin"),
                "Production voxelc.client.mixins.json must not register dev-only AutomationMixins");
        String adapterGradle = Files.readString(repoRoot.resolve("voxelc-adapter/build.gradle"));
        assertFalse(
                adapterGradle.contains("implementation project(':voxelc-debug-"),
                "Production voxelc-adapter must not compile-depend on voxelc-debug-*");
        assertFalse(
                adapterGradle.contains("include project(':voxelc-debug-"),
                "Production voxelc-adapter release JAR must never include voxelc-debug-*");
        assertFalse(
                adapterGradle.contains("-Xbootclasspath/a:")
                        && adapterGradle.contains("voxelc-schema")
                        && adapterGradle
                                .lines()
                                .anyMatch(l ->
                                        l.contains("-Xbootclasspath/a:")
                                                && l.contains("voxelc-schema")),
                "voxelc-schema must NEVER be placed on -Xbootclasspath/a (only voxelc-api belongs on bootclasspath)");
    }

    @Test
    void enforceZeroDeprecatedForRemovalInProduction() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();
        for (String module : ALL_MODULES) {
            for (Path file : listProductionJavaFiles(repoRoot, module)) {
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                if (stripped.contains("@Deprecated")) {
                    violations.add(toUnixRelative(repoRoot, file));
                }
            }
        }
        assertTrue(
                violations.isEmpty(),
                "Zero @Deprecated(forRemoval = true) / @Deprecated shims may remain in src/main or src/client:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceReBarDynamicQuadRingActiveIntegration() throws IOException {
        Path repoRoot = findRepoRoot();
        String syncSrc =
                stripCommentsAndLiterals(
                        Files.readString(
                                repoRoot.resolve(
                                        "voxelc-adapter/src/client/java/dev/voxelc/adapter/render/VoxelCRegistrySync.java")));
        assertTrue(
                syncSrc.contains("active.mapSlot(")
                        && syncSrc.contains("active.beginFrame(")
                        && syncSrc.contains("dynamicQuadRing.rebindBackend()"),
                "VoxelCRegistrySync must forward mapSlot/beginFrame and call dynamicQuadRing.rebindBackend()");
    }

    @Test
    void enforceZeroUnwiredProductionClassesInCore() throws IOException {
        assertTrue(
                PAUSED_DUAL_TIER_ALLOWLIST.isEmpty(),
                "PAUSED_DUAL_TIER_ALLOWLIST must remain empty after dual-tier live wiring");
        assertTrue(
                PAUSED_DUAL_TIER_INTERNAL_HELPERS.isEmpty(),
                "PAUSED_DUAL_TIER_INTERNAL_HELPERS must remain empty after dual-tier live wiring");
        Path repoRoot = findRepoRoot();
        Map<String, String> coreSources = new LinkedHashMap<>();
        for (Path file : listProductionJavaFiles(repoRoot, "voxelc-core")) {
            String name = file.getFileName().toString().replace(".java", "");
            coreSources.put(name, stripCommentsAndLiterals(Files.readString(file)));
        }

        Set<String> reachable = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        for (Path adapterFile : listProductionJavaFiles(repoRoot, "voxelc-adapter")) {
            String stripped = stripCommentsAndLiterals(Files.readString(adapterFile));
            for (String coreType : coreSources.keySet()) {
                if (containsWholeWord(stripped, coreType) && reachable.add(coreType)) {
                    queue.add(coreType);
                }
            }
        }
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            String src = coreSources.get(cur);
            for (String coreType : coreSources.keySet()) {
                if (containsWholeWord(src, coreType) && reachable.add(coreType)) {
                    queue.add(coreType);
                }
            }
        }

        List<String> unexpectedOrphans = new ArrayList<>();
        for (String coreType : coreSources.keySet()) {
            if (!reachable.contains(coreType)) {
                unexpectedOrphans.add(coreType);
            }
        }
        assertTrue(
                unexpectedOrphans.isEmpty(),
                "Unexpected un-wired production classes in voxelc-core: " + unexpectedOrphans);
    }

    @Test
    void enforceDataPlaneClosureAndZeroCeremonialBonsai() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        // 1. Deleted unwired bonsai must remain physically absent ([DEC-20261207-01],
        // [DEC-20261208-03]).
        for (String retiredRel :
                List.of(
                        "voxelc-core/src/main/java/dev/voxelc/core/vulkan/runtime/AsyncTransferUploadDispatcher.java",
                        "voxelc-core/src/main/java/dev/voxelc/core/lod/ClipmapVolume3DManager.java",
                        "voxelc-lod/src/main/java/dev/voxelc/lod/ClipmapVolume3DManager.java")) {
            if (Files.exists(repoRoot.resolve(retiredRel))) {
                violations.add(
                        retiredRel
                                + " is a retired ceremonial bonsai and must stay physically deleted");
            }
        }

        // 2. Method-level data-plane reachability guard: every production AutoCloseable type in
        // voxelc-core
        //    must have at least one non-lifecycle public data-plane method called in production
        // code
        //    (catches new()/close()/reset()/fence()-only ceremonial mounts).
        Map<String, String> allProdSources = new LinkedHashMap<>();
        for (String module :
                List.of("voxelc-schema", "voxelc-lod", "voxelc-core", "voxelc-adapter")) {
            for (Path file : listProductionJavaFiles(repoRoot, module)) {
                allProdSources.put(
                        toUnixRelative(repoRoot, file),
                        stripCommentsAndLiterals(Files.readString(file)));
            }
        }
        Pattern publicMethodPattern =
                Pattern.compile(
                        "(?m)^\\s+public\\s+(?:synchronized\\s+)?(?:final\\s+)?(?!static\\b)(?!class\\b)(?!interface\\b)"
                                + "(?!record\\b)(?!enum\\b)(?:<[^>]+>\\s+)?[A-Za-z0-9_$.<>\\[\\]]+\\s+([a-z][A-Za-z0-9_]*)\\s*\\(");
        Set<String> lifecycleOrPureQueryPrefixes =
                Set.of(
                        "close",
                        "reset",
                        "destroy",
                        "shutdown",
                        "fence",
                        "drainExpired",
                        "toString",
                        "hashCode",
                        "equals");

        for (Path coreFile : listProductionJavaFiles(repoRoot, "voxelc-core")) {
            String rel = toUnixRelative(repoRoot, coreFile);
            String stripped = allProdSources.get(rel);
            if (!stripped.contains("implements AutoCloseable")
                    && !stripped.contains(", AutoCloseable")) {
                continue;
            }
            if (stripped.contains("interface ") && !stripped.contains("class ")) {
                continue;
            }
            Set<String> dataPlaneMethods = new LinkedHashSet<>();
            Matcher m = publicMethodPattern.matcher(stripped);
            while (m.find()) {
                String method = m.group(1);
                boolean ceremonial = false;
                for (String prefix : lifecycleOrPureQueryPrefixes) {
                    if (method.equals(prefix) || method.startsWith(prefix)) {
                        ceremonial = true;
                        break;
                    }
                }
                if (!ceremonial) {
                    dataPlaneMethods.add(method);
                }
            }
            if (dataPlaneMethods.isEmpty()) {
                continue;
            }
            boolean hasExternalDataPlaneCaller = false;
            for (Map.Entry<String, String> caller : allProdSources.entrySet()) {
                if (caller.getKey().equals(rel)) {
                    continue;
                }
                String callerSrc = caller.getValue();
                for (String method : dataPlaneMethods) {
                    if (callerSrc.contains("." + method + "(")
                            || callerSrc.contains("::" + method)) {
                        hasExternalDataPlaneCaller = true;
                        break;
                    }
                }
                if (hasExternalDataPlaneCaller) {
                    break;
                }
            }
            if (!hasExternalDataPlaneCaller) {
                violations.add(
                        rel
                                + " has 0 external production callers on its data-plane methods "
                                + dataPlaneMethods
                                + " (ceremonial lifecycle-only mount)");
            }
        }

        // 3. When 0 shaders sample uClipmapVolume3D / uClipmapVolume3DMax, Set 0 [18..19] must stay
        //    gated on a 1x1x1 dummy (zero 24 MiB allocation, zero per-frame uploads, zero 16 KB
        // volTexels).
        Path shadersRoot = repoRoot.resolve("voxelc-core/src/main/resources/assets/voxelc/shaders");
        boolean hasClipmapVolumeReader = false;
        Pattern volReadPattern =
                Pattern.compile("uClipmapVolume3D(?:Max)?\\s*\\.\\s*(?:Sample|Load)");
        try (Stream<Path> walk = Files.walk(shadersRoot)) {
            for (Path slang :
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().endsWith(".slang"))
                            .toList()) {
                String stripped = stripCommentsAndLiterals(Files.readString(slang));
                if (volReadPattern.matcher(stripped).find()) {
                    hasClipmapVolumeReader = true;
                    break;
                }
            }
        }
        if (!hasClipmapVolumeReader) {
            String runtimeSrc =
                    allProdSources.get(
                            "voxelc-core/src/main/java/dev/voxelc/core/vulkan/runtime/VmaVulkanRuntime.java");
            if (runtimeSrc.contains("allocateFullClipmapVolume3D")
                    || runtimeSrc.contains("recordClipmapVolume3DUpload")) {
                violations.add(
                        "VmaVulkanRuntime must bind 1x1x1 dummy for Set 0 [18..19] with 0 full-volume uploads while uClipmapVolume3D has 0 shader readers");
            }
            if (!runtimeSrc.contains("createClipmapImage3D(1, 1, 1)")) {
                violations.add(
                        "VmaVulkanRuntime.clipmapVolume3D() must bind a 1x1x1 dummy image for Set 0 [18..19]");
            }
            String mesherSrc =
                    allProdSources.get(
                            "voxelc-lod/src/main/java/dev/voxelc/lod/MacroSectionMesher.java");
            if (mesherSrc.contains("volTexels") || mesherSrc.contains("toVolume3DTexelRgba8")) {
                violations.add(
                        "MacroSectionMesher must not allocate dead 16 KB volTexels while uClipmapVolume3D has 0 shader readers");
            }
            String downsamplerSrc =
                    allProdSources.get(
                            "voxelc-lod/src/main/java/dev/voxelc/lod/MacroVoxelDownsampler.java");
            if (downsamplerSrc.contains("volume3DTexels")
                    || downsamplerSrc.contains("toVolume3DTexelRgba8")) {
                violations.add(
                        "MacroVoxelDownsampler must not retain dead volume3DTexels / toVolume3DTexelRgba8");
            }
            if (downsamplerSrc.contains("public MacroCell(")
                    || downsamplerSrc.contains("public DownsampledSection(")) {
                violations.add(
                        "MacroVoxelDownsampler must not retain telescoping backward-compat record constructors");
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Data-plane closure / zero-bonsai violations detected:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceUnifiedVulkanSync2BarrierOwnership() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (String module : ALL_MODULES) {
            for (Path file : listModuleJavaFiles(repoRoot, module)) {
                String rel = toUnixRelative(repoRoot, file);
                if (rel.endsWith("/ArchitectureBoundaryGuardTest.java")) {
                    continue;
                }
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                if (LEGACY_BARRIER_PATTERN.matcher(stripped).find()) {
                    violations.add(rel + " -> forbidden legacy vkCmdPipelineBarrier");
                }
                if (!ALLOWED_SYNC2_BARRIER_FILES.contains(rel)
                        && SYNC2_BARRIER_PATTERN.matcher(stripped).find()) {
                    violations.add(
                            rel
                                    + " -> direct vkCmdPipelineBarrier2* outside VulkanSync2/Sync2BarrierEmitter");
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Vulkan pipeline barrier guardrail violations detected:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceHeavyTestsCarryExplicitTierTag() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (String module : ALL_MODULES) {
            Path testDir = repoRoot.resolve(module).resolve("src/test/java");
            if (!Files.isDirectory(testDir)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> walk = Files.walk(testDir)) {
                files =
                        walk.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith("Test.java"))
                                .toList();
            }
            for (Path file : files) {
                String rel = toUnixRelative(repoRoot, file);
                if (rel.endsWith("/ArchitectureBoundaryGuardTest.java")) {
                    continue;
                }
                String raw = Files.readString(file);
                String stripped = stripCommentsAndLiterals(raw);
                for (String token : HEAVY_TEST_TOKENS) {
                    if (containsWholeWord(stripped, token)
                            && !HEAVY_TEST_TIER_TAG_PATTERN.matcher(raw).find()) {
                        violations.add(
                                rel
                                        + " uses '"
                                        + token
                                        + "' without @Tag(\"contract\"|\"integration\"|\"gpu\"|\"atlas\")");
                        break;
                    }
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Heavy shader-compiling / Vulkan-device tests must carry an explicit non-L0 @Tag:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceTestsUseSharedShaderCompilerCache() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (String module : ALL_MODULES) {
            if ("voxelc-shader-compiler".equals(module)) {
                continue;
            }
            Path testDir = repoRoot.resolve(module).resolve("src/test/java");
            if (!Files.isDirectory(testDir)) {
                continue;
            }
            List<Path> files;
            try (Stream<Path> walk = Files.walk(testDir)) {
                files =
                        walk.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith("Test.java"))
                                .toList();
            }
            for (Path file : files) {
                String rel = toUnixRelative(repoRoot, file);
                if (DIRECT_SLANG_TEST_ALLOWLIST.contains(rel)) {
                    continue;
                }
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                if (containsWholeWord(stripped, "RefuxSlangBackend")) {
                    violations.add(
                            rel
                                    + " references RefuxSlangBackend directly; use SharedTestShaderCompiler.backend() "
                                    + "(or StubShaderCompilerBackend for pure Java tests)");
                }
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Tests outside voxelc-shader-compiler must not bypass SharedTestShaderCompiler:\n  "
                        + String.join("\n  ", violations));
    }

    @Test
    void enforceAutomationSpiPureJavaBaseAndCompactBridge() throws IOException {
        Path repoRoot = findRepoRoot();
        Path hostBridge =
                repoRoot.resolve(
                        "voxelc-api/src/main/java/dev/voxelc/api/automation/AutomationHostBridge.java");
        Path foreignBridge =
                repoRoot.resolve(
                        "voxelc-api/src/main/java/dev/voxelc/api/automation/ForeignAutomationHostBridge.java");
        assertTrue(
                Files.isRegularFile(hostBridge),
                "AutomationHostBridge.java must exist in dev.voxelc.api.automation");
        assertTrue(
                Files.isRegularFile(foreignBridge),
                "ForeignAutomationHostBridge.java must exist in dev.voxelc.api.automation");

        long foreignLines = Files.readAllLines(foreignBridge).size();
        assertTrue(
                foreignLines < 100,
                "ForeignAutomationHostBridge.java must remain < 100 lines, got " + foreignLines);

        for (Path file : List.of(hostBridge, foreignBridge)) {
            String stripped = stripCommentsAndLiterals(Files.readString(file));
            assertFalse(
                    containsPackagePrefix(stripped, "java.sql.")
                            || containsPackagePrefix(stripped, "java.desktop.")
                            || containsPackagePrefix(stripped, "javax.")
                            || containsPackagePrefix(stripped, "com.sun."),
                    toUnixRelative(repoRoot, file) + " must depend exclusively on java.base types");
        }
    }

    @Test
    void enforceExhaustiveFrameTableAndPassActivationBoundaries() throws IOException {
        Path repoRoot = findRepoRoot();
        List<String> violations = new ArrayList<>();

        for (Path file : listModuleJavaFiles(repoRoot, "voxelc-adapter")) {
            String stripped = stripCommentsAndLiterals(Files.readString(file));
            for (String forbiddenType :
                    List.of(
                            "FrameResourceTable",
                            "FrameResourceTableFiller",
                            "FramePassActivation")) {
                if (containsWholeWord(stripped, forbiddenType)) {
                    violations.add(
                            toUnixRelative(repoRoot, file)
                                    + " must not reference core-internal "
                                    + forbiddenType);
                }
            }
        }

        Pattern defaultArmPattern = Pattern.compile("(?<![A-Za-z0-9_$])default\\s*(?:->|:)");
        for (String switchRelPath :
                List.of(
                        "voxelc-core/src/main/java/dev/voxelc/core/vulkan/runtime/FrameResourceTableFiller.java",
                        "voxelc-core/src/main/java/dev/voxelc/core/rendergraph/FramePassActivation.java")) {
            Path switchFile = repoRoot.resolve(switchRelPath);
            assertTrue(
                    Files.isRegularFile(switchFile),
                    "Missing exhaustive switch source: " + switchRelPath);
            String stripped = stripCommentsAndLiterals(Files.readString(switchFile));
            if (defaultArmPattern.matcher(stripped).find()) {
                violations.add(
                        switchRelPath + " must remain a default-free exhaustive enum switch");
            }
        }

        assertTrue(
                violations.isEmpty(),
                "Exhaustive table boundary violations:\n  " + String.join("\n  ", violations));
    }

    @Test
    void enforceUnifiedConfigSpineInvariantsAndLegacyDeletions() throws IOException {
        Path repoRoot = findRepoRoot();
        assertFalse(
                Files.exists(
                        repoRoot.resolve(
                                "voxelc-core/src/main/java/dev/voxelc/core/config/TerrainConfig.java")),
                "Legacy TerrainConfig.java must stay physically deleted");
        assertFalse(
                Files.exists(
                        repoRoot.resolve(
                                "voxelc-adapter/src/client/java/dev/voxelc/adapter/config/VoxelCOptions.java")),
                "Legacy VoxelCOptions.java must stay physically deleted");
        assertFalse(
                Files.exists(
                        repoRoot.resolve(
                                "voxelc-texture/src/main/java/dev/voxelc/texture/rule/MiniJsonParser.java")),
                "Legacy MiniJsonParser.java must stay physically deleted");

        Path coreConfigDir = repoRoot.resolve("voxelc-core/src/main/java/dev/voxelc/core/config");
        assertTrue(Files.isDirectory(coreConfigDir), "voxelc-core config package must exist");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(coreConfigDir)) {
            for (Path file :
                    walk.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".java"))
                            .toList()) {
                String name = file.getFileName().toString();
                if (name.startsWith("ShaderPack") || name.equals("ClampedField.java")) {
                    violations.add(
                            toUnixRelative(repoRoot, file)
                                    + " is a forbidden premature Stage-3/bonsai class");
                }
                String stripped = stripCommentsAndLiterals(Files.readString(file));
                if (containsPackagePrefix(stripped, "java.nio.file.")) {
                    violations.add(
                            toUnixRelative(repoRoot, file)
                                    + " must not perform java.nio.file disk I/O in voxelc-core");
                }
            }
        }
        assertTrue(
                violations.isEmpty(),
                "Unified Config Spine boundary violations:\n  " + String.join("\n  ", violations));
    }

    @Test
    void enforcePackShadersNeverImportCommonDirectly() throws IOException {
        Path repoRoot = findRepoRoot();
        Pattern commonImportPattern = Pattern.compile("(?<![A-Za-z0-9_$])import\\s+common\\.");
        List<String> violations = new ArrayList<>();
        int checkedPackFiles = 0;

        for (String module : ALL_MODULES) {
            for (String resRoot :
                    List.of("src/main/resources", "src/client/resources", "src/test/resources")) {
                Path packsDir =
                        repoRoot.resolve(module)
                                .resolve(resRoot)
                                .resolve("assets/voxelc/shaders/packs");
                if (!Files.isDirectory(packsDir)) {
                    continue;
                }
                try (Stream<Path> walk = Files.walk(packsDir)) {
                    for (Path file :
                            walk.filter(Files::isRegularFile)
                                    .filter(p -> p.getFileName().toString().endsWith(".slang"))
                                    .toList()) {
                        checkedPackFiles++;
                        String stripped = stripCommentsAndLiterals(Files.readString(file));
                        if (commonImportPattern.matcher(stripped).find()) {
                            violations.add(
                                    toUnixRelative(repoRoot, file)
                                            + " must import api.voxelc_api only (forbidden direct 'import common.*')");
                        }
                    }
                }
            }
        }

        // Enforce transitive __exported import firewall on voxelc_api.slang ([DEC-20261207-04],
        // [DEC-20261208-04]).
        Path shadersRoot = repoRoot.resolve("voxelc-core/src/main/resources/assets/voxelc/shaders");
        Set<String> forbiddenExportedModules =
                Set.of(
                        "common.shading_common",
                        "common.material_eval",
                        "common.general_shading",
                        "common.general_quad_resolve",
                        "common.bindless_bindings",
                        "common.lod_profile_table",
                        "common.cutout_lod",
                        "common.chain_lod");
        Set<String> exportedModules =
                collectTransitiveExportedSlangModules(shadersRoot, "api.voxelc_api");
        for (String mod : exportedModules) {
            if (forbiddenExportedModules.contains(mod)) {
                violations.add(
                        "voxelc_api.slang transitively __exported imports forbidden internal module: "
                                + mod);
            }
            Path modFile = shadersRoot.resolve(mod.replace('.', '/') + ".slang");
            if (Files.isRegularFile(modFile)) {
                String strippedMod = stripCommentsAndLiterals(Files.readString(modFile));
                if (containsPackagePrefix(strippedMod, "StaticGeneralLodSidecar")) {
                    violations.add(
                            "voxelc_api.slang transitively exports forbidden V3 symbol StaticGeneralLodSidecar via "
                                    + mod);
                }
            }
        }

        assertTrue(
                checkedPackFiles > 0,
                "Expected at least one pack .slang fixture under assets/voxelc/shaders/packs/");
        assertTrue(
                violations.isEmpty(),
                "Shader pack import boundary violations:\n  " + String.join("\n  ", violations));
    }

    private static final Pattern EXPORTED_SLANG_IMPORT_PATTERN =
            Pattern.compile(
                    "(?<![A-Za-z0-9_])__exported\\s+import\\s+([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*)\\s*;");

    private static Set<String> collectTransitiveExportedSlangModules(
            Path shadersRoot, String rootModule) throws IOException {
        Set<String> visited = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add(rootModule);
        while (!queue.isEmpty()) {
            String mod = queue.poll();
            Path modFile = shadersRoot.resolve(mod.replace('.', '/') + ".slang");
            if (!Files.isRegularFile(modFile)) {
                continue;
            }
            String stripped = stripCommentsAndLiterals(Files.readString(modFile));
            Matcher matcher = EXPORTED_SLANG_IMPORT_PATTERN.matcher(stripped);
            while (matcher.find()) {
                String imported = matcher.group(1);
                if (visited.add(imported)) {
                    queue.add(imported);
                }
            }
        }
        return visited;
    }

    static boolean containsPackagePrefix(String strippedSource, String packagePrefix) {
        int idx = strippedSource.indexOf(packagePrefix);
        while (idx >= 0) {
            if (idx == 0 || !isJavaIdentPart(strippedSource.charAt(idx - 1))) {
                return true;
            }
            idx = strippedSource.indexOf(packagePrefix, idx + 1);
        }
        return false;
    }

    private static boolean isJavaIdentPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    /**
     * Strips Java line comments, block/Javadoc comments, character literals, string literals, and
     * {@code """..."""} text blocks while preserving line structure and surrounding code tokens.
     */
    static String stripCommentsAndLiterals(String src) {
        int len = src.length();
        StringBuilder out = new StringBuilder(len);
        int i = 0;
        while (i < len) {
            char c = src.charAt(i);
            char next = (i + 1 < len) ? src.charAt(i + 1) : '\0';

            if (c == '/' && next == '/') {
                i += 2;
                while (i < len && src.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '*') {
                out.append(' ');
                i += 2;
                while (i < len) {
                    if (src.charAt(i) == '*' && i + 1 < len && src.charAt(i + 1) == '/') {
                        i += 2;
                        break;
                    }
                    if (src.charAt(i) == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                continue;
            }
            if (c == '"' && i + 2 < len && src.charAt(i + 1) == '"' && src.charAt(i + 2) == '"') {
                out.append("\"\"");
                i += 3;
                while (i < len) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == '"'
                            && i + 2 < len
                            && src.charAt(i + 1) == '"'
                            && src.charAt(i + 2) == '"') {
                        while (i < len && src.charAt(i) == '"') {
                            i++;
                        }
                        break;
                    }
                    if (ch == '\n') {
                        out.append('\n');
                    }
                    i++;
                }
                continue;
            }
            if (c == '"') {
                out.append("\"\"");
                i++;
                while (i < len) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (ch == '"' || ch == '\n') {
                        break;
                    }
                }
                continue;
            }
            if (c == '\'') {
                out.append("''");
                i++;
                while (i < len) {
                    char ch = src.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    i++;
                    if (ch == '\'' || ch == '\n') {
                        break;
                    }
                }
                continue;
            }

            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean containsWholeWord(String text, String word) {
        int idx = text.indexOf(word);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !isJavaIdentPart(text.charAt(idx - 1));
            int end = idx + word.length();
            boolean rightOk = end == text.length() || !isJavaIdentPart(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = text.indexOf(word, idx + 1);
        }
        return false;
    }

    private static List<Path> listProductionJavaFiles(Path repoRoot, String module)
            throws IOException {
        List<Path> out = new ArrayList<>();
        for (String sourceSet : List.of("main", "client")) {
            Path dir = repoRoot.resolve(module).resolve("src").resolve(sourceSet).resolve("java");
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .forEach(out::add);
            }
        }
        return out;
    }

    private static List<Path> listModuleJavaFiles(Path repoRoot, String module) throws IOException {
        Path srcDir = repoRoot.resolve(module).resolve("src");
        if (!Files.isDirectory(srcDir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(srcDir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .toList();
        }
    }

    private static String toUnixRelative(Path repoRoot, Path file) {
        return repoRoot.relativize(file).toString().replace('\\', '/');
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
