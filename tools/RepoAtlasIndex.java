import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class RepoAtlasIndex {
    private static final List<String> MODULES =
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
    private static final Pattern COMPLEXITY_NUM =
            Pattern.compile("complexity of (\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PARAM_NUM =
            Pattern.compile("\\((\\d+)\\s+parameters", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUM = Pattern.compile("(\\d+)");
    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    record PmdFinding(long score, String rule, String file, String line, String method) {}

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        Path atlasDir =
                Path.of(args.length > 1 ? args[1] : "build/reports/atlas")
                        .toAbsolutePath()
                        .normalize();
        Files.createDirectories(atlasDir);

        List<PmdFinding> pmd = collectPmd(root);
        Map<String, Integer> hotspots = new HashMap<>(), coChanges = new HashMap<>();
        collectGitStats(root, hotspots, coChanges);

        StringBuilder md = new StringBuilder();
        md.append("# VoxelC Dynamic Repo Atlas\n\nGenerated: `")
                .append(LocalDateTime.now())
                .append("`\n\n## Quick Links\n\n");
        for (String sub :
                List.of(
                        "rendergraph.md",
                        "gpu-contracts.md",
                        "slang-imports.md",
                        "arch-cycles.md",
                        "large-files.md",
                        "coverage.md")) {
            String status = Files.exists(atlasDir.resolve(sub)) ? "ready" : "missing";
            md.append("- [")
                    .append(sub)
                    .append("](./")
                    .append(sub)
                    .append(") (`")
                    .append(status)
                    .append("`)\n");
        }
        md.append('\n').append(summarizeHeadlines(root, atlasDir)).append(summarizeJscpd(root));

        long cogCount = pmd.stream().filter(f -> "CognitiveComplexity".equals(f.rule())).count();
        long cycCount = pmd.stream().filter(f -> "CyclomaticComplexity".equals(f.rule())).count();
        long npathCount = pmd.stream().filter(f -> "NPathComplexity".equals(f.rule())).count();
        long paramCount =
                pmd.stream().filter(f -> "ExcessiveParameterList".equals(f.rule())).count();
        md.append("\n- **PMD 7 Rule Breakdown (`")
                .append(pmd.size())
                .append("` total)**: Cognitive: `")
                .append(cogCount)
                .append("` | Cyclomatic: `")
                .append(cycCount)
                .append("` | NPath: `")
                .append(npathCount)
                .append("` | ExcessiveParameterList: `")
                .append(paramCount)
                .append("`\n");

        md.append("\n## Top 15 Cognitive & Cyclomatic Complexity Hotspots (PMD 7)\n\n");
        md.append(
                "| Score | Rule | File | Line | Method |\n| :---: | :--- | :--- | :---: | :--- |\n");
        pmd.stream()
                .filter(f ->
                        "CognitiveComplexity".equals(f.rule())
                                || "CyclomaticComplexity".equals(f.rule()))
                .sorted(Comparator.comparingLong(PmdFinding::score).reversed())
                .limit(15)
                .forEach(f ->
                        md.append("| ")
                                .append(f.score())
                                .append(" | `")
                                .append(f.rule())
                                .append("` | `")
                                .append(f.file())
                                .append("` | ")
                                .append(f.line())
                                .append(" | `")
                                .append(f.method())
                                .append("` |\n"));

        md.append("\n## Top 10 NPath Complexity Hotspots (PMD 7)\n\n");
        md.append(
                "| Score | Rule | File | Line | Method |\n| :---: | :--- | :--- | :---: | :--- |\n");
        pmd.stream()
                .filter(f -> "NPathComplexity".equals(f.rule()))
                .sorted(Comparator.comparingLong(PmdFinding::score).reversed())
                .limit(10)
                .forEach(f ->
                        md.append("| ")
                                .append(f.score())
                                .append(" | `")
                                .append(f.rule())
                                .append("` | `")
                                .append(f.file())
                                .append("` | ")
                                .append(f.line())
                                .append(" | `")
                                .append(f.method())
                                .append("` |\n"));

        md.append(
                "\n## Top 12 Git Churn Hotspots (Last 200 Non-Merge Commits)\n\n| Touches | File |\n| :---: | :--- |\n");
        hotspots.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(12)
                .forEach(e ->
                        md.append("| ")
                                .append(e.getValue())
                                .append(" | `")
                                .append(e.getKey())
                                .append("` |\n"));

        md.append(
                "\n## Top 10 Co-Change Coupling Pairs (2–15 File Commits)\n\n| Co-Changes | File A | File B |\n| :---: | :--- | :--- |\n");
        coChanges.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(10)
                .forEach(e -> {
                    String[] p = e.getKey().split("\\|\\|");
                    md.append("| ")
                            .append(e.getValue())
                            .append(" | `")
                            .append(p[0])
                            .append("` | `")
                            .append(p[1])
                            .append("` |\n");
                });

        Files.writeString(atlasDir.resolve("index.md"), md.toString(), StandardCharsets.UTF_8);
    }

    private static List<PmdFinding> collectPmd(Path root) throws Exception {
        List<PmdFinding> out = new ArrayList<>();
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        for (String mod : MODULES) {
            for (String reportName : List.of("main.xml", "client.xml")) {
                Path xml = root.resolve(mod).resolve("build/reports/pmd").resolve(reportName);
                if (!Files.isRegularFile(xml)) {
                    continue;
                }
                var doc = dbf.newDocumentBuilder().parse(xml.toFile());
                NodeList files = doc.getElementsByTagName("file");
                for (int i = 0; i < files.getLength(); i++) {
                    Element fEl = (Element) files.item(i);
                    String rel = normalizeModulePath(root, mod, fEl.getAttribute("name"));
                    NodeList vs = fEl.getElementsByTagName("violation");
                    for (int j = 0; j < vs.getLength(); j++) {
                        Element v = (Element) vs.item(j);
                        String msg = v.getTextContent().trim();
                        long score = extractPmdScore(msg);
                        out.add(
                                new PmdFinding(
                                        score,
                                        v.getAttribute("rule"),
                                        rel,
                                        v.getAttribute("beginline"),
                                        v.getAttribute("method")));
                    }
                }
            }
        }
        return out;
    }

    private static String normalizeModulePath(Path root, String mod, String rawName) {
        String norm = rawName.replace('\\', '/');
        String marker = "/" + mod + "/";
        int idx = norm.lastIndexOf(marker);
        if (idx >= 0) {
            return norm.substring(idx + 1);
        }
        if (norm.startsWith(mod + "/")) {
            return norm;
        }
        Path p = Path.of(rawName).toAbsolutePath().normalize();
        if (Objects.equals(root.getRoot(), p.getRoot())) {
            return root.relativize(p).toString().replace('\\', '/');
        }
        return norm;
    }

    private static void collectGitStats(
            Path root, Map<String, Integer> hotspots, Map<String, Integer> pairs) throws Exception {
        Process p =
                new ProcessBuilder(
                                "git",
                                "-C",
                                root.toString(),
                                "log",
                                "-n",
                                "200",
                                "--no-merges",
                                "--name-only",
                                "--pretty=format:===")
                        .redirectErrorStream(true)
                        .start();
        List<String> cur = new ArrayList<>();
        try (BufferedReader br =
                new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.equals("===")) {
                    recordCommit(cur, hotspots, pairs);
                    cur.clear();
                } else if (!line.isBlank()
                        && (line.endsWith(".java") || line.endsWith(".slang"))
                        && !line.contains("/src/test/")
                        && !line.contains("/src/testFixtures/")) {
                    cur.add(line.trim());
                }
            }
            recordCommit(cur, hotspots, pairs);
        }
        p.waitFor();
    }

    private static void recordCommit(
            List<String> files, Map<String, Integer> hotspots, Map<String, Integer> pairs) {
        Set<String> uniq = new LinkedHashSet<>(files);
        for (String f : uniq) {
            hotspots.merge(f, 1, Integer::sum);
        }
        if (uniq.size() < 2 || uniq.size() > 15) {
            return;
        }
        List<String> sorted = uniq.stream().sorted().toList();
        for (int i = 0; i < sorted.size(); i++) {
            for (int j = i + 1; j < sorted.size(); j++) {
                pairs.merge(sorted.get(i) + "||" + sorted.get(j), 1, Integer::sum);
            }
        }
    }

    private static String summarizeHeadlines(Path root, Path atlasDir) throws Exception {
        StringBuilder sb = new StringBuilder("## Architecture & Contract Radar\n\n");
        appendFirstMatch(
                sb,
                atlasDir.resolve("arch-cycles.md"),
                "Total intra-module cycle findings",
                "Package cycles");
        appendFirstMatch(
                sb, atlasDir.resolve("large-files.md"), "Review Required", "Files >= 800 lines");
        appendFirstMatch(
                sb, atlasDir.resolve("large-files.md"), "Watchlist", "Files 600-799 lines");
        appendFirstMatch(
                sb, atlasDir.resolve("rendergraph.md"), "World Live Passes", "RenderGraph");
        appendFirstMatch(
                sb, atlasDir.resolve("gpu-contracts.md"), "Total reflected", "GPU Struct ABI");
        appendFirstMatch(
                sb, atlasDir.resolve("slang-imports.md"), "Total `.slang`", "Slang modules");
        Path smokeReport = root.resolve("voxelc-core/build/reports/gpu-smoke-report.md");
        appendFirstMatch(
                sb, smokeReport, "VVL", "Last GPU Smoke", formatUpdatedSuffix(smokeReport));
        Path coverageReport = atlasDir.resolve("coverage.md");
        if (Files.isRegularFile(coverageReport)) {
            appendFirstMatch(
                    sb,
                    coverageReport,
                    "Tier-1 Core Logic Coverage",
                    "Coverage Radar",
                    formatUpdatedSuffix(coverageReport));
        } else {
            sb.append(
                    "- **Coverage Radar**: Run `./gradlew coverageReport` (on-demand JaCoCo, isolated from `fastTest`/`integrationTest`) to populate `coverage.md`.\n");
        }
        return sb.toString();
    }

    private static long extractPmdScore(String msg) {
        Matcher cm = COMPLEXITY_NUM.matcher(msg);
        if (cm.find()) {
            return Long.parseLong(cm.group(1));
        }
        Matcher pm = PARAM_NUM.matcher(msg);
        if (pm.find()) {
            return Long.parseLong(pm.group(1));
        }
        Matcher m = NUM.matcher(msg);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private static String formatUpdatedSuffix(Path file) {
        if (!Files.isRegularFile(file)) {
            return "";
        }
        try {
            LocalDateTime ldt =
                    LocalDateTime.ofInstant(
                            Files.getLastModifiedTime(file).toInstant(), ZoneId.systemDefault());
            return " (updated: " + TS_FMT.format(ldt) + ")";
        } catch (Exception _) {
            return "";
        }
    }

    private static void appendFirstMatch(StringBuilder sb, Path file, String needle, String label)
            throws Exception {
        appendFirstMatch(sb, file, needle, label, "");
    }

    private static void appendFirstMatch(
            StringBuilder sb, Path file, String needle, String label, String suffix)
            throws Exception {
        if (!Files.isRegularFile(file)) {
            return;
        }
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.contains(needle)) {
                sb.append("- **")
                        .append(label)
                        .append("**: ")
                        .append(line.replaceFirst("^-\\s*", ""))
                        .append(suffix)
                        .append('\n');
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
        String pctVal = extractJscpdTotalPercentage(json);
        String pct = pctVal != null ? pctVal + "%" : "unknown";
        return "- **Duplication (`jscpd`)**: `"
                + pct
                + "` across "
                + MODULES.size()
                + " modules (`build/reports/jscpd/jscpd-report.json`)"
                + formatUpdatedSuffix(report)
                + "\n";
    }

    static String extractJscpdTotalPercentage(String json) {
        String statistics = extractJsonObjectField(json, "statistics");
        if (statistics == null) {
            return null;
        }
        String total = extractJsonObjectField(statistics, "total");
        if (total == null) {
            return null;
        }
        return extractJsonNumberField(total, "percentage");
    }

    private static String extractJsonObjectField(String objectJson, String targetKey) {
        int valStart = findDirectJsonFieldValueStart(objectJson, targetKey);
        if (valStart < 0 || valStart >= objectJson.length() || objectJson.charAt(valStart) != '{') {
            return null;
        }
        int valEnd = skipJsonValue(objectJson, valStart);
        return valEnd > valStart ? objectJson.substring(valStart, valEnd) : null;
    }

    private static String extractJsonNumberField(String objectJson, String targetKey) {
        int valStart = findDirectJsonFieldValueStart(objectJson, targetKey);
        if (valStart < 0) {
            return null;
        }
        int valEnd = skipJsonValue(objectJson, valStart);
        if (valEnd <= valStart) {
            return null;
        }
        String token = objectJson.substring(valStart, valEnd).trim();
        return token.matches("-?[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?") ? token : null;
    }

    private static int findDirectJsonFieldValueStart(String json, String targetKey) {
        int len = json.length();
        int i = skipWhitespace(json, 0);
        if (i >= len || json.charAt(i) != '{') {
            return -1;
        }
        i++;
        while (i < len) {
            i = skipWhitespace(json, i);
            if (i >= len || json.charAt(i) == '}') {
                return -1;
            }
            if (json.charAt(i) == ',') {
                i++;
                continue;
            }
            if (json.charAt(i) != '"') {
                return -1;
            }
            int keyEnd = findStringEnd(json, i);
            if (keyEnd < 0) {
                return -1;
            }
            String key = json.substring(i + 1, keyEnd);
            i = skipWhitespace(json, keyEnd + 1);
            if (i >= len || json.charAt(i) != ':') {
                return -1;
            }
            int valStart = skipWhitespace(json, i + 1);
            if (targetKey.equals(key)) {
                return valStart;
            }
            int next = skipJsonValue(json, valStart);
            if (next <= valStart) {
                return -1;
            }
            i = next;
        }
        return -1;
    }

    private static int skipJsonValue(String json, int start) {
        int len = json.length();
        if (start < 0 || start >= len) {
            return start;
        }
        char first = json.charAt(start);
        if (first == '"') {
            int end = findStringEnd(json, start);
            return end < 0 ? len : end + 1;
        }
        if (first == '{' || first == '[') {
            return skipCompositeJson(json, start);
        }
        int i = start;
        while (i < len) {
            char c = json.charAt(i);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) {
                break;
            }
            i++;
        }
        return i;
    }

    private static int skipCompositeJson(String json, int start) {
        int len = json.length();
        int depth = 0;
        int i = start;
        while (i < len) {
            char c = json.charAt(i);
            if (c == '"') {
                int end = findStringEnd(json, i);
                if (end < 0) {
                    return len;
                }
                i = end + 1;
                continue;
            }
            if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return len;
    }

    private static int findStringEnd(String json, int quoteStart) {
        int len = json.length();
        for (int i = quoteStart + 1; i < len; i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '"') {
                return i;
            }
        }
        return -1;
    }

    private static int skipWhitespace(String s, int i) {
        int len = s.length();
        while (i < len && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }
}
