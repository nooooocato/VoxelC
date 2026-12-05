import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class RepoAtlasIndex {
    private static final List<String> MODULES = List.of(
            "voxelc-api", "voxelc-texture", "voxelc-shader-compiler",
            "voxelc-core", "voxelc-adapter", "voxelc-agent");
    private static final Pattern NUM = Pattern.compile("(\\d+)");

    record PmdFinding(long score, String rule, String file, String line, String method) {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Path atlasDir = Path.of(args.length > 1 ? args[1] : "build/reports/atlas").toAbsolutePath().normalize();
        Files.createDirectories(atlasDir);

        List<PmdFinding> pmd = collectPmd(root);
        Map<String, Integer> hotspots = new HashMap<>(), coChanges = new HashMap<>();
        collectGitStats(root, hotspots, coChanges);

        StringBuilder md = new StringBuilder();
        md.append("# VoxelC Dynamic Repo Atlas\n\nGenerated: `").append(LocalDateTime.now()).append("`\n\n## Quick Links\n\n");
        for (String sub : List.of("rendergraph.md", "gpu-contracts.md", "slang-imports.md", "arch-cycles.md", "large-files.md")) {
            String status = Files.exists(atlasDir.resolve(sub)) ? "ready" : "missing";
            md.append("- [").append(sub).append("](./").append(sub).append(") (`").append(status).append("`)\n");
        }
        md.append('\n').append(summarizeHeadlines(root, atlasDir)).append(summarizeJscpd(root));

        md.append("\n## Top 15 Method Complexity Hotspots (PMD 7 — ").append(pmd.size()).append(" total)\n\n");
        md.append("| Score | Rule | File | Line | Method |\n| :---: | :--- | :--- | :---: | :--- |\n");
        pmd.stream().sorted(Comparator.comparingLong(PmdFinding::score).reversed()).limit(15).forEach(f ->
                md.append("| ").append(f.score()).append(" | `").append(f.rule()).append("` | `")
                        .append(f.file()).append("` | ").append(f.line()).append(" | `").append(f.method()).append("` |\n"));

        md.append("\n## Top 12 Git Churn Hotspots (Last 200 Non-Merge Commits)\n\n| Touches | File |\n| :---: | :--- |\n");
        hotspots.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(12)
                .forEach(e -> md.append("| ").append(e.getValue()).append(" | `").append(e.getKey()).append("` |\n"));

        md.append("\n## Top 10 Co-Change Coupling Pairs (2–15 File Commits)\n\n| Co-Changes | File A | File B |\n| :---: | :--- | :--- |\n");
        coChanges.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(10)
                .forEach(e -> {
                    String[] p = e.getKey().split("\\|\\|");
                    md.append("| ").append(e.getValue()).append(" | `").append(p[0]).append("` | `").append(p[1]).append("` |\n");
                });

        Files.writeString(atlasDir.resolve("index.md"), md.toString(), StandardCharsets.UTF_8);
    }

    private static List<PmdFinding> collectPmd(Path root) throws Exception {
        List<PmdFinding> out = new ArrayList<>();
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        for (String mod : MODULES) {
            for (String reportName : List.of("main.xml", "client.xml")) {
                Path xml = root.resolve(mod).resolve("build/reports/pmd").resolve(reportName);
                if (!Files.isRegularFile(xml)) continue;
                var doc = dbf.newDocumentBuilder().parse(xml.toFile());
                NodeList files = doc.getElementsByTagName("file");
                for (int i = 0; i < files.getLength(); i++) {
                    Element fEl = (Element) files.item(i);
                    String rel = root.relativize(Path.of(fEl.getAttribute("name"))).toString().replace('\\', '/');
                    NodeList vs = fEl.getElementsByTagName("violation");
                    for (int j = 0; j < vs.getLength(); j++) {
                        Element v = (Element) vs.item(j);
                        Matcher m = NUM.matcher(v.getTextContent().trim());
                        long score = m.find() ? Long.parseLong(m.group(1)) : 0L;
                        out.add(new PmdFinding(score, v.getAttribute("rule"), rel,
                                v.getAttribute("beginline"), v.getAttribute("method")));
                    }
                }
            }
        }
        return out;
    }

    private static void collectGitStats(Path root, Map<String, Integer> hotspots, Map<String, Integer> pairs) throws Exception {
        Process p = new ProcessBuilder("git", "-C", root.toString(), "log", "-n", "200",
                "--no-merges", "--name-only", "--pretty=format:===").redirectErrorStream(true).start();
        List<String> cur = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.equals("===")) {
                    recordCommit(cur, hotspots, pairs);
                    cur.clear();
                } else if (!line.isBlank() && (line.endsWith(".java") || line.endsWith(".slang"))
                        && !line.contains("/src/test/") && !line.contains("/src/testFixtures/")) {
                    cur.add(line.trim());
                }
            }
            recordCommit(cur, hotspots, pairs);
        }
        p.waitFor();
    }

    private static void recordCommit(List<String> files, Map<String, Integer> hotspots, Map<String, Integer> pairs) {
        Set<String> uniq = new LinkedHashSet<>(files);
        for (String f : uniq) hotspots.merge(f, 1, Integer::sum);
        if (uniq.size() < 2 || uniq.size() > 15) return;
        List<String> sorted = uniq.stream().sorted().toList();
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) pairs.merge(sorted.get(i) + "||" + sorted.get(j), 1, Integer::sum);
        }
    }

    private static String summarizeHeadlines(Path root, Path atlasDir) throws Exception {
        StringBuilder sb = new StringBuilder("## Architecture & Contract Radar\n\n");
        appendFirstMatch(sb, atlasDir.resolve("arch-cycles.md"), "Total intra-module cycle findings", "Package cycles");
        appendFirstMatch(sb, atlasDir.resolve("large-files.md"), "Review Required", "Files >= 800 lines");
        appendFirstMatch(sb, atlasDir.resolve("large-files.md"), "Watchlist", "Files 600-799 lines");
        appendFirstMatch(sb, atlasDir.resolve("rendergraph.md"), "World Live Passes", "RenderGraph");
        appendFirstMatch(sb, atlasDir.resolve("gpu-contracts.md"), "Total reflected", "GPU Struct ABI");
        appendFirstMatch(sb, atlasDir.resolve("slang-imports.md"), "Total `.slang`", "Slang modules");
        appendFirstMatch(sb, root.resolve("voxelc-core/build/reports/gpu-smoke-report.md"), "VVL", "Last GPU Smoke");
        return sb.toString();
    }

    private static void appendFirstMatch(StringBuilder sb, Path file, String needle, String label) throws Exception {
        if (!Files.isRegularFile(file)) return;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.contains(needle)) {
                sb.append("- **").append(label).append("**: ").append(line.replaceFirst("^-\\s*", "")).append('\n');
                return;
            }
        }
    }

    private static String summarizeJscpd(Path root) throws Exception {
        Path report = root.resolve("build/reports/jscpd/jscpd-report.json");
        if (!Files.isRegularFile(report)) {
            return "- **Duplication (`jscpd`)**: Run `npx jscpd ... --reporters console,json --output build/reports/jscpd` to populate.\n";
        }
        String json = Files.readString(report, StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"percentage\"\\s*:\\s*([0-9.]+)").matcher(json);
        String pct = m.find() ? m.group(1) + "%" : "unknown";
        return "- **Duplication (`jscpd`)**: `" + pct + "` across 6 modules (`build/reports/jscpd/jscpd-report.json`)\n";
    }
}
