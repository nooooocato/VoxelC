package dev.voxelc.adapter.atlas;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * L1 hard CI gate enforcing zero intra-module package cycles across all 6 VoxelC modules
 * ({@code voxelc-api}, {@code voxelc-texture}, {@code voxelc-shader-compiler},
 * {@code voxelc-core}, {@code voxelc-adapter}, {@code voxelc-agent}).
 */
@Tag("contract")
final class IntraModulePackageCycleGuardTest {

    @Test
    void enforceZeroIntraModulePackageCyclesAcrossAllSixModules() {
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
}
