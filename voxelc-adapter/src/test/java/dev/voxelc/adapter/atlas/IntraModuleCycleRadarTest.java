package dev.voxelc.adapter.atlas;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L4 ArchUnit 1.4.1 intra-module package cycle radar.
 *
 * <p>Purely observational ({@link EvaluationResult} without failing CI): writes discovered
 * strongly connected package cycles across all 6 VoxelC modules to
 * {@code build/reports/atlas/arch-cycles.md}.
 */
@Tag("atlas")
final class IntraModuleCycleRadarTest {

    private static final Map<String, String> MODULE_SLICE_PATTERNS = new LinkedHashMap<>();

    static {
        MODULE_SLICE_PATTERNS.put("voxelc-api", "dev.voxelc.(**)");
        MODULE_SLICE_PATTERNS.put("voxelc-texture", "dev.voxelc.(**)");
        MODULE_SLICE_PATTERNS.put("voxelc-shader-compiler", "dev.voxelc.(**)");
        MODULE_SLICE_PATTERNS.put("voxelc-core", "dev.voxelc.(**)");
        MODULE_SLICE_PATTERNS.put("voxelc-adapter", "dev.voxelc.(**)");
        MODULE_SLICE_PATTERNS.put("voxelc-agent", "dev.voxelc.(**)");
    }

    @Test
    void exportIntraModulePackageCycleRadar() throws IOException {
        Path repoRoot = findRepoRoot();
        Path outFile = repoRoot.resolve("build/reports/atlas/arch-cycles.md");
        Files.createDirectories(outFile.getParent());

        StringBuilder md = new StringBuilder();
        md.append("# Intra-Module Package Cycle Radar (ArchUnit 1.4.1)\n\n");
        md.append("> Observational topology report (`EvaluationResult`, non-blocking).\n\n");
        md.append("| Module | Slice Pattern | Classes Scanned | Cycle Violations |\n");
        md.append("| :--- | :--- | :---: | :---: |\n");

        record ModuleRadarResult(String module, String pattern, int classCount, List<String> details) {}

        List<ModuleRadarResult> results = MODULE_SLICE_PATTERNS.entrySet().stream()
                .parallel()
                .map(entry -> {
                    String module = entry.getKey();
                    String pattern = entry.getValue();
                    List<Path> classDirs = new ArrayList<>();
                    Path mainClasses = repoRoot.resolve(module).resolve("build/classes/java/main");
                    Path clientClasses = repoRoot.resolve(module).resolve("build/classes/java/client");
                    if (Files.isDirectory(mainClasses)) {
                        classDirs.add(mainClasses);
                    }
                    if (Files.isDirectory(clientClasses)) {
                        classDirs.add(clientClasses);
                    }
                    if (classDirs.isEmpty()) {
                        return new ModuleRadarResult(module, pattern, 0, List.of());
                    }

                    JavaClasses classes = new ClassFileImporter()
                            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                            .importPaths(classDirs);

                    EvaluationResult result = SlicesRuleDefinition.slices()
                            .matching(pattern)
                            .should().beFreeOfCycles()
                            .allowEmptyShould(true)
                            .evaluate(classes);

                    List<String> details = result.hasViolation()
                            ? result.getFailureReport().getDetails()
                            : List.of();
                    return new ModuleRadarResult(module, pattern, classes.size(), details);
                })
                .toList();

        List<String> detailsSections = new ArrayList<>();
        int totalViolations = 0;
        for (ModuleRadarResult r : results) {
            totalViolations += r.details().size();
            md.append("| `").append(r.module()).append("` | `").append(r.pattern()).append("` | ")
                    .append(r.classCount()).append(" | ").append(r.details().size()).append(" |\n");
            if (!r.details().isEmpty()) {
                StringBuilder sec = new StringBuilder();
                sec.append("## `").append(r.module()).append("` (").append(r.details().size()).append(" cycle findings)\n\n");
                for (String d : r.details()) {
                    sec.append("- ").append(d.replace("\r", "").replace("\n", "\n  ")).append('\n');
                }
                sec.append('\n');
                detailsSections.add(sec.toString());
            }
        }

        md.append("\n**Total intra-module cycle findings**: ").append(totalViolations).append("\n\n");
        for (String sec : detailsSections) {
            md.append(sec);
        }

        Files.writeString(outFile, md.toString(), StandardCharsets.UTF_8);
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
