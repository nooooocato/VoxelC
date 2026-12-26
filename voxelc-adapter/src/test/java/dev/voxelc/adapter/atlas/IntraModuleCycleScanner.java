package dev.voxelc.adapter.atlas;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared ArchUnit 1.4.1 intra-module package cycle scanner used by both the L1 hard CI gate ({@link
 * IntraModulePackageCycleGuardTest}) and the L4 Repo Atlas exporter ({@link
 * IntraModuleCycleRadarTest}).
 */
final class IntraModuleCycleScanner {

    static final Map<String, String> MODULE_SLICE_PATTERNS = createModulePatterns();

    record ModuleCycleReport(
            String module, String pattern, int classCount, List<String> violations) {}

    private IntraModuleCycleScanner() {}

    private static Map<String, String> createModulePatterns() {
        Map<String, String> patterns = new LinkedHashMap<>();
        patterns.put("voxelc-api", "dev.voxelc.(**)");
        patterns.put("voxelc-schema", "dev.voxelc.(**)");
        patterns.put("voxelc-lod", "dev.voxelc.(**)");
        patterns.put("voxelc-texture", "dev.voxelc.(**)");
        patterns.put("voxelc-shader-compiler", "dev.voxelc.(**)");
        patterns.put("voxelc-core", "dev.voxelc.(**)");
        patterns.put("voxelc-adapter", "dev.voxelc.(**)");
        patterns.put("voxelc-agent", "dev.voxelc.(**)");
        patterns.put("voxelc-debug-core", "dev.voxelc.(**)");
        patterns.put("voxelc-debug-fabric", "dev.voxelc.(**)");
        return Map.copyOf(patterns);
    }

    static List<ModuleCycleReport> scanAllModules(Path repoRoot) {
        List<Map.Entry<String, String>> entries = List.copyOf(MODULE_SLICE_PATTERNS.entrySet());
        return entries.parallelStream()
                .map(entry -> scanModule(repoRoot, entry.getKey(), entry.getValue()))
                .toList();
    }

    private static ModuleCycleReport scanModule(Path repoRoot, String module, String pattern) {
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
            return new ModuleCycleReport(module, pattern, 0, List.of());
        }

        JavaClasses classes =
                new ClassFileImporter()
                        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                        .importPaths(classDirs);

        EvaluationResult result =
                SlicesRuleDefinition.slices()
                        .matching(pattern)
                        .should()
                        .beFreeOfCycles()
                        .allowEmptyShould(true)
                        .evaluate(classes);

        List<String> violations =
                result.hasViolation() ? result.getFailureReport().getDetails() : List.of();
        return new ModuleCycleReport(module, pattern, classes.size(), violations);
    }

    static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not locate repository root");
    }
}
