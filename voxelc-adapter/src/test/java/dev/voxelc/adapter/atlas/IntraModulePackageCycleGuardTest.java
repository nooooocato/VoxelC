package dev.voxelc.adapter.atlas;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.EvaluationResult;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L1 hard CI gate enforcing zero intra-module package cycles across all 10 VoxelC modules
 * ({@code voxelc-api}, {@code voxelc-schema}, {@code voxelc-lod}, {@code voxelc-texture},
 * {@code voxelc-shader-compiler}, {@code voxelc-core}, {@code voxelc-adapter}, {@code voxelc-agent},
 * {@code voxelc-debug-core}, {@code voxelc-debug-fabric}).
 */
@Tag("contract")
final class IntraModulePackageCycleGuardTest {

    @Test
    void enforceZeroIntraModulePackageCyclesAcrossAllTenModules() {
        Path repoRoot = IntraModuleCycleScanner.findRepoRoot();
        List<IntraModuleCycleScanner.ModuleCycleReport> results = IntraModuleCycleScanner.scanAllModules(repoRoot);

        List<String> missingModules = new ArrayList<>();
        List<String> cycleViolations = new ArrayList<>();
        for (IntraModuleCycleScanner.ModuleCycleReport report : results) {
            if (report.classCount() <= 0) {
                missingModules.add(report.module());
            }
            for (String detail : report.violations()) {
                cycleViolations.add("[" + report.module() + "] " + detail);
            }
        }

        assertTrue(missingModules.isEmpty(),
                "Compiled classes missing for modules during cycle scan: " + missingModules);
        assertTrue(cycleViolations.isEmpty(),
                "Intra-module package cycle violations detected (" + cycleViolations.size() + "):\n"
                        + String.join("\n", cycleViolations));
    }

    @Test
    void enforceCoreWorldAcyclicDagAndAdapterLayering() {
        Path repoRoot = IntraModuleCycleScanner.findRepoRoot();
        JavaClasses coreClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPath(repoRoot.resolve("voxelc-core/build/classes/java/main"));

        JavaClasses schemaClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPath(repoRoot.resolve("voxelc-schema/build/classes/java/main"));

        EvaluationResult worldDag = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.schema.world..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.voxelc.core..",
                        "dev.voxelc.lod..",
                        "dev.voxelc.schema.streaming..",
                        "dev.voxelc.schema.visibility..")
                .evaluate(schemaClasses);
        assertFalse(worldDag.hasViolation(),
                "schema.world must import zero core/lod/streaming/visibility packages:\n"
                        + worldDag.getFailureReport());

        JavaClasses lodClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPath(repoRoot.resolve("voxelc-lod/build/classes/java/main"));

        assertTrue(lodClasses.contain("dev.voxelc.lod.PyramidPageRecord"),
                "Pure-Java PyramidPageRecord must reside in dev.voxelc.lod");
        assertTrue(lodClasses.contain("dev.voxelc.lod.QuadtreeTileNode"),
                "Pure-Java QuadtreeTileNode must reside in dev.voxelc.lod");
        assertTrue(lodClasses.contain("dev.voxelc.lod.QuadtreeCutSetSolver"),
                "Pure-Java QuadtreeCutSetSolver must reside in dev.voxelc.lod");
        assertTrue(lodClasses.contain("dev.voxelc.lod.storage.BlockCompressor"),
                "Pure-Java BlockCompressor SPI must reside in dev.voxelc.lod.storage");
        assertTrue(lodClasses.contain("dev.voxelc.lod.control.HorizonArenaPort"),
                "Pure-Java C-0 HorizonArenaPort must reside in dev.voxelc.lod.control");
        assertTrue(lodClasses.contain("dev.voxelc.lod.baker.HeadlessMcaBakerMain"),
                "Pure-Java HeadlessMcaBakerMain must reside in dev.voxelc.lod.baker");
        assertFalse(coreClasses.contain("dev.voxelc.core.streaming.NodeKey"),
                "Duplicate NodeKey must be retired in favor of PackedNodeKey");

        EvaluationResult lodControlDag = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.lod.control..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.voxelc.lod.storage..",
                        "dev.voxelc.lod.baker..")
                .evaluate(lodClasses);
        assertFalse(lodControlDag.hasViolation(),
                "dev.voxelc.lod.control must not depend on lod.storage or lod.baker:\n"
                        + lodControlDag.getFailureReport());

        EvaluationResult lodCoreDag = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.lod")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.voxelc.lod.storage..",
                        "dev.voxelc.lod.baker..")
                .evaluate(lodClasses);
        assertFalse(lodCoreDag.hasViolation(),
                "dev.voxelc.lod core package must not depend on lod.storage or lod.baker:\n"
                        + lodCoreDag.getFailureReport());

        EvaluationResult lodStorageDag = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.lod.storage..")
                .should().dependOnClassesThat().resideInAPackage("dev.voxelc.lod.baker..")
                .evaluate(lodClasses);
        assertFalse(lodStorageDag.hasViolation(),
                "dev.voxelc.lod.storage must not depend on lod.baker:\n"
                        + lodStorageDag.getFailureReport());

        JavaClasses adapterClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPaths(List.of(
                        repoRoot.resolve("voxelc-adapter/build/classes/java/main"),
                        repoRoot.resolve("voxelc-adapter/build/classes/java/client")));

        EvaluationResult storageRule = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.adapter.storage..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "dev.voxelc.adapter.world..",
                        "dev.voxelc.adapter.lod..")
                .evaluate(adapterClasses);
        assertFalse(storageRule.hasViolation(),
                "adapter.storage must not depend on adapter.world or adapter.lod:\n"
                        + storageRule.getFailureReport());

        EvaluationResult lodRule = ArchRuleDefinition.noClasses()
                .that().resideInAPackage("dev.voxelc.adapter.lod..")
                .should().dependOnClassesThat().resideInAPackage("dev.voxelc.adapter.world..")
                .evaluate(adapterClasses);
        assertFalse(lodRule.hasViolation(),
                "adapter.lod must not depend on adapter.world:\n" + lodRule.getFailureReport());
    }
}
