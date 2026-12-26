package dev.voxelc.adapter.atlas;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L4 ArchUnit 1.4.1 intra-module package cycle radar exporter.
 *
 * <p>Writes discovered package cycle status across all 10 VoxelC modules to {@code
 * build/reports/atlas/arch-cycles.md} (hard enforcement runs in L1 {@link
 * IntraModulePackageCycleGuardTest}).
 */
@Tag("atlas")
final class IntraModuleCycleRadarTest {

    @Test
    void exportIntraModulePackageCycleRadar() throws IOException {
        Path repoRoot = IntraModuleCycleScanner.findRepoRoot();
        Path outFile = repoRoot.resolve("build/reports/atlas/arch-cycles.md");
        Files.createDirectories(outFile.getParent());

        List<IntraModuleCycleScanner.ModuleCycleReport> results =
                IntraModuleCycleScanner.scanAllModules(repoRoot);
        StringBuilder md = new StringBuilder();
        md.append("# Intra-Module Package Cycle Radar (ArchUnit 1.4.1)\n\n");
        md.append("> Topology report across all ")
                .append(results.size())
                .append(
                        " modules (hard CI zero-cycle gate enforced in `IntraModulePackageCycleGuardTest`).\n\n");
        md.append("| Module | Slice Pattern | Classes Scanned | Cycle Violations |\n");
        md.append("| :--- | :--- | :---: | :---: |\n");

        List<String> detailsSections = new ArrayList<>();
        int totalViolations = 0;
        for (IntraModuleCycleScanner.ModuleCycleReport r : results) {
            totalViolations += r.violations().size();
            md.append("| `")
                    .append(r.module())
                    .append("` | `")
                    .append(r.pattern())
                    .append("` | ")
                    .append(r.classCount())
                    .append(" | ")
                    .append(r.violations().size())
                    .append(" |\n");
            if (!r.violations().isEmpty()) {
                StringBuilder sec = new StringBuilder();
                sec.append("## `")
                        .append(r.module())
                        .append("` (")
                        .append(r.violations().size())
                        .append(" cycle findings)\n\n");
                for (String d : r.violations()) {
                    sec.append("- ").append(d.replace("\r", "").replace("\n", "\n  ")).append('\n');
                }
                sec.append('\n');
                detailsSections.add(sec.toString());
            }
        }

        md.append("\n**Total intra-module cycle findings**: ")
                .append(totalViolations)
                .append("\n\n");
        for (String sec : detailsSections) {
            md.append(sec);
        }

        Files.writeString(outFile, md.toString(), StandardCharsets.UTF_8);
    }
}
