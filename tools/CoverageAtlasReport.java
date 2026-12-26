import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Dependency-free JDK 25 observational JaCoCo coverage &amp; changed-file branch-gap radar.
 *
 * <p>Reads per-module {@code build/reports/jacoco/coverage/jacoco.xml} files, splits production
 * code into <b>Tier 1 (Pure Logic Core — &gt;80% target radar)</b> vs <b>Tier 2 (Vulkan FFI / Mixin
 * Glue &amp; Dev-Only Harness — observational, verified via L3 4-lane GPU runs)</b>, and emits
 * {@code build/reports/atlas/coverage.md} including exact missed-branch line numbers for recently
 * modified files.
 */
public final class CoverageAtlasReport {

    static final List<String> MODULES =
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

    private static final double TIER1_TARGET_PCT = 80.0;

    public enum Tier {
        TIER1_CORE("Tier 1 (Core Logic)"),
        TIER2_GLUE_OR_DEBUG("Tier 2 (Vulkan/Mixin/Debug)");

        final String label;

        Tier(String label) {
            this.label = label;
        }
    }

    public record FileCoverage(
            String module,
            String pkg,
            String fileName,
            Tier tier,
            int linesCovered,
            int linesMissed,
            int branchesCovered,
            int branchesMissed,
            List<Integer> missedBranchLines,
            List<Integer> uncoveredLines) {
        public String key() {
            return module + ":" + (pkg.isEmpty() ? fileName : pkg + "/" + fileName);
        }

        public String displayPath() {
            return displayPathIn(null);
        }

        public String displayPathIn(Path repoRoot) {
            String rel = pkg.isEmpty() ? fileName : pkg + "/" + fileName;
            if (repoRoot != null) {
                Path clientPath = repoRoot.resolve(module).resolve("src/client/java").resolve(rel);
                if (Files.isRegularFile(clientPath)) {
                    return module + "/src/client/java/" + rel;
                }
                Path mainPath = repoRoot.resolve(module).resolve("src/main/java").resolve(rel);
                if (Files.isRegularFile(mainPath)) {
                    return module + "/src/main/java/" + rel;
                }
            }
            String srcRoot =
                    ("voxelc-adapter".equals(module) || "voxelc-debug-fabric".equals(module))
                            ? "src/client/java/"
                            : "src/main/java/";
            return module + "/" + srcRoot + rel;
        }

        public int totalLines() {
            return linesCovered + linesMissed;
        }

        public int totalBranches() {
            return branchesCovered + branchesMissed;
        }
    }

    private static final class Totals {
        int linesCovered;
        int linesMissed;
        int branchesCovered;
        int branchesMissed;

        void add(FileCoverage f) {
            linesCovered += f.linesCovered();
            linesMissed += f.linesMissed();
            branchesCovered += f.branchesCovered();
            branchesMissed += f.branchesMissed();
        }

        int totalLines() {
            return linesCovered + linesMissed;
        }

        int totalBranches() {
            return branchesCovered + branchesMissed;
        }
    }

    private CoverageAtlasReport() {}

    public static void main(String[] args) throws Exception {
        Path repoRoot = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Path atlasDir =
                Path.of(args.length > 1 ? args[1] : "build/reports/atlas")
                        .toAbsolutePath()
                        .normalize();
        String baseRef = "";
        for (int i = 2; i < args.length; i++) {
            if ("--base".equals(args[i]) && i + 1 < args.length) {
                baseRef = args[++i].trim();
            }
        }
        Files.createDirectories(atlasDir);
        String md = generateReport(repoRoot, baseRef);
        Path outFile = atlasDir.resolve("coverage.md");
        Files.writeString(outFile, md, StandardCharsets.UTF_8);
        System.out.println("Wrote layered JaCoCo coverage radar: " + outFile);
    }

    /**
     * Classifies a module + slash-delimited package into Tier 1 (Core Logic) or Tier 2
     * (Glue/Debug).
     */
    public static Tier classifyTier(String module, String slashPackage) {
        String pkg = slashPackage == null ? "" : slashPackage.replace('.', '/');
        if ("voxelc-debug-core".equals(module) || "voxelc-debug-fabric".equals(module)) {
            return Tier.TIER2_GLUE_OR_DEBUG;
        }
        if ("voxelc-core".equals(module)
                && (pkg.equals("dev/voxelc/core/vulkan")
                        || pkg.startsWith("dev/voxelc/core/vulkan/"))) {
            return Tier.TIER2_GLUE_OR_DEBUG;
        }
        if ("voxelc-adapter".equals(module)
                && (pkg.equals("dev/voxelc/adapter/mixin")
                        || pkg.startsWith("dev/voxelc/adapter/mixin/")
                        || pkg.equals("dev/voxelc/adapter/backend/vulkan")
                        || pkg.startsWith("dev/voxelc/adapter/backend/vulkan/"))) {
            return Tier.TIER2_GLUE_OR_DEBUG;
        }
        return Tier.TIER1_CORE;
    }

    /** Parses a single JaCoCo XML report file into per-source-file coverage records. */
    public static List<FileCoverage> parseJacocoXml(String module, Path xmlFile) throws Exception {
        if (!Files.isRegularFile(xmlFile)) {
            return List.of();
        }
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(false);
        dbf.setValidating(false);
        dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
        dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);

        var doc = dbf.newDocumentBuilder().parse(xmlFile.toFile());
        List<FileCoverage> results = new ArrayList<>();
        NodeList pkgs = doc.getElementsByTagName("package");
        for (int i = 0; i < pkgs.getLength(); i++) {
            Element pkgEl = (Element) pkgs.item(i);
            String pkgName = pkgEl.getAttribute("name");
            Tier tier = classifyTier(module, pkgName);
            NodeList children = pkgEl.getChildNodes();
            for (int j = 0; j < children.getLength(); j++) {
                Node child = children.item(j);
                if (!(child instanceof Element sfEl) || !"sourcefile".equals(sfEl.getTagName())) {
                    continue;
                }
                String fileName = sfEl.getAttribute("name");
                int lc = 0, lm = 0, bc = 0, bm = 0;
                List<Integer> missedBranches = new ArrayList<>();
                List<Integer> uncoveredLines = new ArrayList<>();
                NodeList sfChildren = sfEl.getChildNodes();
                for (int k = 0; k < sfChildren.getLength(); k++) {
                    Node sc = sfChildren.item(k);
                    if (!(sc instanceof Element el)) {
                        continue;
                    }
                    String tag = el.getTagName();
                    if ("counter".equals(tag)) {
                        String type = el.getAttribute("type");
                        int missed = parseIntSafe(el.getAttribute("missed"));
                        int covered = parseIntSafe(el.getAttribute("covered"));
                        if ("LINE".equals(type)) {
                            lm = missed;
                            lc = covered;
                        } else if ("BRANCH".equals(type)) {
                            bm = missed;
                            bc = covered;
                        }
                    } else if ("line".equals(tag)) {
                        int nr = parseIntSafe(el.getAttribute("nr"));
                        int mi = parseIntSafe(el.getAttribute("mi"));
                        int ci = parseIntSafe(el.getAttribute("ci"));
                        int mb = parseIntSafe(el.getAttribute("mb"));
                        if (mb > 0) {
                            missedBranches.add(nr);
                        }
                        if (mi > 0 && ci == 0) {
                            uncoveredLines.add(nr);
                        }
                    }
                }
                results.add(
                        new FileCoverage(
                                module,
                                pkgName,
                                fileName,
                                tier,
                                lc,
                                lm,
                                bc,
                                bm,
                                List.copyOf(missedBranches),
                                List.copyOf(uncoveredLines)));
            }
        }
        return results;
    }

    public static String generateReport(Path repoRoot, String baseRef) throws Exception {
        List<FileCoverage> allFiles = new ArrayList<>();
        Map<String, Totals> tier1ByMod = new LinkedHashMap<>();
        Map<String, Totals> tier2ByMod = new LinkedHashMap<>();
        List<String> missingModules = new ArrayList<>();

        for (String mod : MODULES) {
            Path xml = repoRoot.resolve(mod).resolve("build/reports/jacoco/coverage/jacoco.xml");
            if (!Files.isRegularFile(xml)) {
                missingModules.add(mod);
                continue;
            }
            List<FileCoverage> parsed = parseJacocoXml(mod, xml);
            allFiles.addAll(parsed);
            Totals t1 = new Totals();
            Totals t2 = new Totals();
            for (FileCoverage fc : parsed) {
                if (fc.tier() == Tier.TIER1_CORE) {
                    t1.add(fc);
                } else {
                    t2.add(fc);
                }
            }
            if (t1.totalLines() > 0) {
                tier1ByMod.put(mod, t1);
            }
            if (t2.totalLines() > 0) {
                tier2ByMod.put(mod, t2);
            }
        }

        Totals grandT1 = new Totals();
        Totals grandT2 = new Totals();
        for (FileCoverage fc : allFiles) {
            if (fc.tier() == Tier.TIER1_CORE) {
                grandT1.add(fc);
            } else {
                grandT2.add(fc);
            }
        }

        StringBuilder md = new StringBuilder();
        md.append("# VoxelC Layered Coverage & Branch-Gap Radar (JaCoCo)\n\n");
        md.append("Generated: `").append(LocalDateTime.now()).append("`  \n");
        md.append(
                "Scope: On-demand `coverageTest` (JaCoCo OFF during daily `fastTest`/`integrationTest` to protect `0 B` allocation audits).  \n");
        md.append(
                "Target Guidance: **Tier 1 (Core Pure Logic)** aims for **`>= 80%`** line/branch coverage as a missing-branch radar; ");
        md.append(
                "**Tier 2 (Vulkan FFI / Mixin Glue & Dev-Debug)** is observational only (verified via L3 4-lane GPU runs — do not pad with brittle mocks).\n\n");

        md.append("- **Tier-1 Core Logic Coverage**: Line `")
                .append(fmtPct(grandT1.linesCovered, grandT1.totalLines()))
                .append("` (`")
                .append(grandT1.linesCovered)
                .append('/')
                .append(grandT1.totalLines())
                .append("`) | Branch `")
                .append(fmtPct(grandT1.branchesCovered, grandT1.totalBranches()))
                .append("` (`")
                .append(grandT1.branchesCovered)
                .append('/')
                .append(grandT1.totalBranches())
                .append("`) | Tier-2 Glue/Debug (Observational): Line `")
                .append(fmtPct(grandT2.linesCovered, grandT2.totalLines()))
                .append("` (`")
                .append(grandT2.linesCovered)
                .append('/')
                .append(grandT2.totalLines())
                .append("`)\n");
        if (!missingModules.isEmpty()) {
            md.append("- **Modules without `jacoco.xml` in this run**: `")
                    .append(String.join("`, `", missingModules))
                    .append("`\n");
        }

        md.append("\n## Tier 1 — Core Pure-Logic Modules (Target Radar `>= 80%`)\n\n");
        md.append(
                "| Module | Line % | Lines (Cov/Tot) | Branch % | Branches (Cov/Tot) | Status |\n");
        md.append("| :--- | :---: | :---: | :---: | :---: | :---: |\n");
        for (var e : tier1ByMod.entrySet()) {
            Totals t = e.getValue();
            double linePct = pct(t.linesCovered, t.totalLines());
            String status = linePct >= TIER1_TARGET_PCT ? "OK" : "Watch";
            md.append("| `")
                    .append(e.getKey())
                    .append("` | `")
                    .append(fmtPct(t.linesCovered, t.totalLines()))
                    .append("` | ")
                    .append(t.linesCovered)
                    .append('/')
                    .append(t.totalLines())
                    .append(" | `")
                    .append(fmtPct(t.branchesCovered, t.totalBranches()))
                    .append("` | ")
                    .append(t.branchesCovered)
                    .append('/')
                    .append(t.totalBranches())
                    .append(" | ")
                    .append(status)
                    .append(" |\n");
        }

        md.append("\n## Tier 2 — Vulkan FFI / Mixin Glue & Dev-Only Harness (Observational)\n\n");
        md.append(
                "| Module (Excluded Glue / Dev Harness) | Line % | Lines (Cov/Tot) | Branch % | Branches (Cov/Tot) |\n");
        md.append("| :--- | :---: | :---: | :---: | :---: |\n");
        for (var e : tier2ByMod.entrySet()) {
            Totals t = e.getValue();
            md.append("| `")
                    .append(e.getKey())
                    .append("` | `")
                    .append(fmtPct(t.linesCovered, t.totalLines()))
                    .append("` | ")
                    .append(t.linesCovered)
                    .append('/')
                    .append(t.totalLines())
                    .append(" | `")
                    .append(fmtPct(t.branchesCovered, t.totalBranches()))
                    .append("` | ")
                    .append(t.branchesCovered)
                    .append('/')
                    .append(t.totalBranches())
                    .append(" |\n");
        }

        appendChangedFilesSection(md, repoRoot, baseRef, allFiles);

        md.append(
                "\n## Top 15 Tier-1 Branch-Gap Hotspots (Uncovered Fallback / Edge Branches)\n\n");
        md.append("| Missed Branches | Branch % | Line % | File | Sample Missed-Branch Lines |\n");
        md.append("| :---: | :---: | :---: | :--- | :--- |\n");
        allFiles.stream()
                .filter(f -> f.tier() == Tier.TIER1_CORE && f.branchesMissed() > 0)
                .sorted(
                        Comparator.comparingInt(FileCoverage::branchesMissed)
                                .thenComparingInt(FileCoverage::linesMissed)
                                .reversed()
                                .thenComparing(FileCoverage::displayPath))
                .limit(15)
                .forEach(f ->
                        md.append("| ")
                                .append(f.branchesMissed())
                                .append(" | `")
                                .append(fmtPct(f.branchesCovered(), f.totalBranches()))
                                .append("` | `")
                                .append(fmtPct(f.linesCovered(), f.totalLines()))
                                .append("` | `")
                                .append(f.displayPathIn(repoRoot))
                                .append("` | ")
                                .append(formatLineSamples(f.missedBranchLines(), 8))
                                .append(" |\n"));

        return md.toString();
    }

    private static void appendChangedFilesSection(
            StringBuilder md, Path repoRoot, String baseRef, List<FileCoverage> allFiles) {
        String effectiveScope;
        Set<String> changedPaths = new LinkedHashSet<>();
        if (baseRef != null && !baseRef.isBlank()) {
            effectiveScope = baseRef + "..worktree";
            changedPaths.addAll(runGitLines(repoRoot, "diff", "--name-only", baseRef));
            changedPaths.addAll(untrackedJavaPaths(repoRoot));
        } else {
            changedPaths.addAll(runGitLines(repoRoot, "diff", "--name-only", "HEAD"));
            changedPaths.addAll(untrackedJavaPaths(repoRoot));
            if (changedPaths.stream().noneMatch(CoverageAtlasReport::isProductionJava)) {
                effectiveScope = "HEAD~1..HEAD";
                changedPaths.clear();
                changedPaths.addAll(runGitLines(repoRoot, "diff", "--name-only", "HEAD~1", "HEAD"));
            } else {
                effectiveScope = "HEAD..worktree";
            }
        }

        Map<String, FileCoverage> byKey = new LinkedHashMap<>();
        for (FileCoverage fc : allFiles) {
            byKey.put(fc.key(), fc);
        }

        List<FileCoverage> matched = new ArrayList<>();
        for (String rel : changedPaths) {
            String key = toSourceKey(rel);
            if (key != null && byKey.containsKey(key)) {
                matched.add(byKey.get(key));
            }
        }

        md.append("\n## Changed Production Files Coverage (`")
                .append(effectiveScope)
                .append("`)\n\n");
        if (matched.isEmpty()) {
            md.append("_No changed production Java files matched parsed JaCoCo reports in scope `")
                    .append(effectiveScope)
                    .append(
                            "` (pass `-PcoverageBase=<sha>` to diff against an earlier commit)._\n");
            return;
        }
        md.append("| Tier | Line % | Branch % | Missed Branches | File | Missed-Branch Lines |\n");
        md.append("| :--- | :---: | :---: | :---: | :--- | :--- |\n");
        matched.stream()
                .sorted(
                        Comparator.comparingInt(FileCoverage::branchesMissed)
                                .thenComparingInt(FileCoverage::linesMissed)
                                .reversed()
                                .thenComparing(FileCoverage::displayPath))
                .forEach(f ->
                        md.append("| ")
                                .append(f.tier() == Tier.TIER1_CORE ? "Tier 1" : "Tier 2")
                                .append(" | `")
                                .append(fmtPct(f.linesCovered(), f.totalLines()))
                                .append("` | `")
                                .append(fmtPct(f.branchesCovered(), f.totalBranches()))
                                .append("` | ")
                                .append(f.branchesMissed())
                                .append(" | `")
                                .append(f.displayPathIn(repoRoot))
                                .append("` | ")
                                .append(formatLineSamples(f.missedBranchLines(), 12))
                                .append(" |\n"));
    }

    /**
     * Maps a repo-relative Java source path to {@code module:pkg/File.java}, or null if
     * non-production.
     */
    public static String toSourceKey(String repoRelPath) {
        if (repoRelPath == null) {
            return null;
        }
        String norm = repoRelPath.replace('\\', '/').trim();
        if (!norm.endsWith(".java")) {
            return null;
        }
        for (String marker : List.of("/src/main/java/", "/src/client/java/")) {
            int idx = norm.indexOf(marker);
            if (idx > 0) {
                String mod = norm.substring(0, idx);
                String rest = norm.substring(idx + marker.length());
                return mod + ":" + rest;
            }
        }
        return null;
    }

    private static boolean isProductionJava(String path) {
        return toSourceKey(path) != null;
    }

    private static List<String> untrackedJavaPaths(Path repoRoot) {
        List<String> out = new ArrayList<>();
        for (String line :
                runGitLines(
                        repoRoot,
                        "-c",
                        "core.quotepath=false",
                        "status",
                        "--porcelain",
                        "--untracked-files=all")) {
            if (line.startsWith("?? ") && line.endsWith(".java")) {
                out.add(line.substring(3).trim());
            }
        }
        return out;
    }

    private static List<String> runGitLines(Path repoRoot, String... gitArgs) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(repoRoot.toString());
        cmd.addAll(List.of(gitArgs));
        List<String> lines = new ArrayList<>();
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try (BufferedReader br =
                    new BufferedReader(
                            new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.isBlank()) {
                        lines.add(line);
                    }
                }
            }
            if (p.waitFor() != 0) {
                return List.of();
            }
        } catch (Exception _) {
            return List.of();
        }
        return lines;
    }

    private static String formatLineSamples(List<Integer> lines, int limit) {
        if (lines.isEmpty()) {
            return "—";
        }
        String head =
                lines.stream().limit(limit).map(n -> "L" + n).collect(Collectors.joining(", "));
        return lines.size() > limit ? head + " (+" + (lines.size() - limit) + " more)" : head;
    }

    private static int parseIntSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException _) {
            return 0;
        }
    }

    private static double pct(int covered, int total) {
        return total <= 0 ? 100.0 : (covered * 100.0) / total;
    }

    private static String fmtPct(int covered, int total) {
        return total <= 0 ? "n/a" : String.format(Locale.ROOT, "%.1f%%", (covered * 100.0) / total);
    }
}
