package dev.voxelc.debug.core.probe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L0 unit tests compiling and exercising {@code tools/CoverageAtlasReport.java} (layered Tier-1 vs
 * Tier-2 classification, DTD-safe JaCoCo XML parsing, and changed-file branch-gap reporting).
 */
final class CoverageAtlasReportTest {

    @TempDir static Path compiledDir;

    private static URLClassLoader toolLoader;
    private static Class<?> reportClass;

    @BeforeAll
    static void compileTool() throws Exception {
        Path repoRoot = Path.of("").toAbsolutePath();
        while (repoRoot != null && !Files.exists(repoRoot.resolve("settings.gradle"))) {
            repoRoot = repoRoot.getParent();
        }
        assertTrue(repoRoot != null, "Could not locate repository root");
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        int rc =
                compiler.run(
                        null,
                        null,
                        null,
                        "-d",
                        compiledDir.toString(),
                        repoRoot.resolve("tools/CoverageAtlasReport.java").toString());
        assertEquals(0, rc, "tools/CoverageAtlasReport.java must compile cleanly");

        toolLoader =
                new URLClassLoader(
                        new URL[] {compiledDir.toUri().toURL()},
                        CoverageAtlasReportTest.class.getClassLoader());
        reportClass = Class.forName("CoverageAtlasReport", true, toolLoader);
    }

    @AfterAll
    static void closeToolLoader() throws Exception {
        if (toolLoader != null) {
            toolLoader.close();
        }
    }

    @Test
    void classifiesPureLogicAsTier1AndVulkanMixinDebugAsTier2() throws Exception {
        Method classify = reportClass.getMethod("classifyTier", String.class, String.class);
        assertEquals(
                "TIER1_CORE", classify.invoke(null, "voxelc-api", "dev/voxelc/api").toString());
        assertEquals(
                "TIER1_CORE",
                classify.invoke(null, "voxelc-core", "dev/voxelc/core/arena").toString());
        assertEquals(
                "TIER1_CORE",
                classify.invoke(null, "voxelc-adapter", "dev/voxelc/adapter/world").toString());

        assertEquals(
                "TIER2_GLUE_OR_DEBUG",
                classify.invoke(null, "voxelc-core", "dev/voxelc/core/vulkan/runtime").toString());
        assertEquals(
                "TIER2_GLUE_OR_DEBUG",
                classify.invoke(null, "voxelc-adapter", "dev/voxelc/adapter/mixin").toString());
        assertEquals(
                "TIER2_GLUE_OR_DEBUG",
                classify.invoke(null, "voxelc-adapter", "dev/voxelc/adapter/backend/vulkan")
                        .toString());
        assertEquals(
                "TIER2_GLUE_OR_DEBUG",
                classify.invoke(null, "voxelc-debug-core", "dev/voxelc/debug/core").toString());
        assertEquals(
                "TIER2_GLUE_OR_DEBUG",
                classify.invoke(null, "voxelc-debug-fabric", "dev/voxelc/debug/fabric").toString());
    }

    @Test
    void parsesJacocoXmlWithExternalDoctypeAndExtractsMissedBranches(@TempDir Path fakeRepo)
            throws Exception {
        Path coreXml = fakeRepo.resolve("voxelc-core/build/reports/jacoco/coverage/jacoco.xml");
        Files.createDirectories(coreXml.getParent());
        Files.writeString(
                coreXml,
                """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
                <report name="voxelc-core">
                  <package name="dev/voxelc/core/arena">
                    <sourcefile name="SmallGap.java">
                      <line nr="5" mi="0" ci="1" mb="1" cb="1"/>
                      <counter type="LINE" missed="0" covered="2"/>
                      <counter type="BRANCH" missed="1" covered="1"/>
                    </sourcefile>
                    <sourcefile name="ArenaResidentTracker.java">
                      <line nr="10" mi="0" ci="3" mb="0" cb="0"/>
                      <line nr="24" mi="0" ci="2" mb="1" cb="1"/>
                      <line nr="42" mi="4" ci="0" mb="2" cb="0"/>
                      <counter type="LINE" missed="1" covered="7"/>
                      <counter type="BRANCH" missed="3" covered="5"/>
                    </sourcefile>
                  </package>
                  <package name="dev/voxelc/core/vulkan/runtime">
                    <sourcefile name="VmaVulkanRuntime.java">
                      <line nr="15" mi="5" ci="0" mb="2" cb="0"/>
                      <counter type="LINE" missed="8" covered="2"/>
                      <counter type="BRANCH" missed="2" covered="0"/>
                    </sourcefile>
                  </package>
                </report>
                """,
                StandardCharsets.UTF_8);

        Method parse = reportClass.getMethod("parseJacocoXml", String.class, Path.class);
        List<?> entries = (List<?>) parse.invoke(null, "voxelc-core", coreXml);
        assertEquals(3, entries.size());

        Method generate = reportClass.getMethod("generateReport", Path.class, String.class);
        String md = (String) generate.invoke(null, fakeRepo, "");
        assertTrue(
                md.contains(
                        "Tier-1 Core Logic Coverage**: Line `90.0%` (`9/10`) | Branch `60.0%` (`6/10`)"),
                md);
        assertTrue(md.contains("Tier-2 Glue/Debug (Observational): Line `20.0%` (`2/10`)"), md);
        assertTrue(md.contains("ArenaResidentTracker.java") && md.contains("L24, L42"), md);
        assertTrue(
                md.indexOf("ArenaResidentTracker.java") < md.indexOf("SmallGap.java"),
                "Top branch-gap hotspots must sort descending by missed branches");

        Method toKey = reportClass.getMethod("toSourceKey", String.class);
        assertEquals(
                "voxelc-core:dev/voxelc/core/arena/ArenaResidentTracker.java",
                toKey.invoke(
                        null,
                        "voxelc-core/src/main/java/dev/voxelc/core/arena/ArenaResidentTracker.java"));
        assertEquals(
                "voxelc-adapter:dev/voxelc/adapter/storage/VclodRegionDiskCache.java",
                toKey.invoke(
                        null,
                        "voxelc-adapter/src/client/java/dev/voxelc/adapter/storage/VclodRegionDiskCache.java"));
        assertNull(toKey.invoke(null, "voxelc-core/src/test/java/dev/voxelc/core/FooTest.java"));
    }
}
