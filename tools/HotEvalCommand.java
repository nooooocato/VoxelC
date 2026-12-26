import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-command ~3s warm-client shader evaluation loop ({@code hot-eval}) for {@link
 * VoxelCDebugCli}.
 *
 * <p>Chains optional {@code reload} ({@code POST /api/automation/reload}), optional {@code bookmark
 * goto} + {@code await-steady}, zero-copy {@code profile-passes}, live driver {@code
 * /api/shader-isa}, and VVL/spill guard checks into one compact JSON verdict plus optional TSV row
 * append for single-variable hillclimbing ({@code .agents/skills/voxelc-hillclimb/SKILL.md}).
 */
public final class HotEvalCommand {

    private static final String TSV_HEADER =
            String.join(
                    "\t",
                    "timestamp",
                    "label",
                    "pass",
                    "ok",
                    "passMedianMs",
                    "passP90Ms",
                    "worldTotalMedianMs",
                    "sharePct",
                    "vgprs",
                    "sgprs",
                    "spillInstrs",
                    "localMemBytes",
                    "newVvlCount",
                    "elapsedMs");

    private HotEvalCommand() {}

    private record Options(
            boolean reload,
            boolean includeHand,
            int samples,
            String passFilter,
            String isaPassFilter,
            String bookmark,
            String label,
            String tsvPath) {}

    private static Options parseOptions(List<String> args) {
        boolean reload = true;
        boolean includeHand = true;
        int samples = 3;
        String passFilter = "";
        String isaPassFilter = "";
        String bookmark = "";
        String label = "eval";
        String tsvPath = "";

        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            switch (a) {
                case "--no-reload" -> reload = false;
                case "--no-hand" -> includeHand = false;
                case "--samples" ->
                        samples = Math.clamp(Integer.parseInt(requireValue(args, ++i, a)), 1, 16);
                case "--pass" -> passFilter = requireValue(args, ++i, a).trim();
                case "--isa-pass" -> isaPassFilter = requireValue(args, ++i, a).trim();
                case "--bookmark" -> bookmark = requireValue(args, ++i, a).trim();
                case "--label" -> label = requireValue(args, ++i, a).trim();
                case "--append-tsv" -> tsvPath = requireValue(args, ++i, a).trim();
                default -> throw new IllegalArgumentException("Unknown option for hot-eval: " + a);
            }
        }
        return new Options(
                reload, includeHand, samples, passFilter, isaPassFilter, bookmark, label, tsvPath);
    }

    private static String requireValue(List<String> args, int idx, String flag) {
        if (idx >= args.size()) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args.get(idx);
    }

    /** Executes {@code hot-eval} against a warm running VoxelC client. */
    static int handleHotEval(
            HttpClient http, int port, List<String> args, PrintStream out, PrintStream err)
            throws Exception {
        long t0 = System.nanoTime();
        Options opt = parseOptions(args);

        int vvlErrors = 0;
        if (opt.reload()) {
            HttpResponse<String> reloadRes =
                    VoxelCDebugCli.post(http, port, "/api/automation/reload", "{}", 50);
            String reloadBody = safeBody(reloadRes);
            if (!isHttpOk(reloadRes) || reloadBody.contains("\"ok\":false")) {
                err.println(
                        "[HOT_EVAL_RELOAD_FAILED] HTTP "
                                + reloadRes.statusCode()
                                + ": "
                                + reloadBody);
                return 1;
            }
            vvlErrors += countNewVvlErrors(reloadBody);
        }

        if (!opt.bookmark().isEmpty()) {
            String body =
                    "{\"action\":\"goto\",\"id\":" + VoxelCDebugCli.quote(opt.bookmark()) + "}";
            HttpResponse<String> gotoRes =
                    VoxelCDebugCli.post(http, port, "/api/automation/bookmarks", body, 45);
            String gotoBody = safeBody(gotoRes);
            if (!isHttpOk(gotoRes) || gotoBody.contains("\"ok\":false")) {
                err.println(
                        "[HOT_EVAL_BOOKMARK_FAILED] HTTP "
                                + gotoRes.statusCode()
                                + ": "
                                + gotoBody);
                return 1;
            }
            vvlErrors += countNewVvlErrors(gotoBody);
            HttpResponse<String> steadyRes =
                    VoxelCDebugCli.post(
                            http,
                            port,
                            "/api/automation/await-steady",
                            "{\"minSteadyFrames\":2}",
                            30);
            String steadyBody = safeBody(steadyRes);
            if (isHttpOk(steadyRes)) {
                vvlErrors += countNewVvlErrors(steadyBody);
            }
        }

        String profileReq =
                "{\"mode\":\"profile-passes\",\"includeHand\":"
                        + opt.includeHand()
                        + ",\"samples\":"
                        + opt.samples()
                        + "}";
        HttpResponse<String> profRes =
                VoxelCDebugCli.post(http, port, "/api/capture/run", profileReq, 60);
        String profBody = safeBody(profRes);
        if (!isHttpOk(profRes) || profBody.contains("\"ok\":false")) {
            err.println("[HOT_EVAL_PROFILE_FAILED] HTTP " + profRes.statusCode() + ": " + profBody);
            return 1;
        }
        vvlErrors += countNewVvlErrors(profBody);

        HttpResponse<String> isaRes = VoxelCDebugCli.get(http, port, "/api/shader-isa", 15);
        String isaBody = safeBody(isaRes);
        if (!isHttpOk(isaRes)) {
            err.println("[HOT_EVAL_ISA_FAILED] HTTP " + isaRes.statusCode() + ": " + isaBody);
            return 1;
        }

        double worldTotalMedianMs =
                CliSupport.extractDouble(
                        profBody,
                        "worldTotalMedianMs",
                        CliSupport.extractDouble(profBody, "worldTotalMs", -1.0));
        double worldTotalP90Ms = CliSupport.extractDouble(profBody, "worldTotalP90Ms", -1.0);
        PassTiming timing =
                extractPassTiming(profBody, opt.passFilter(), worldTotalMedianMs, worldTotalP90Ms);
        String effectiveIsaFilter =
                !opt.isaPassFilter().isEmpty() ? opt.isaPassFilter() : opt.passFilter();
        IsaSummary isa = extractIsaSummary(isaBody, effectiveIsaFilter);

        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        boolean timingMissing = !opt.passFilter().isEmpty() && timing.matchedCount() == 0;
        boolean isaMissing = !effectiveIsaFilter.isEmpty() && isa.matchedPassCount() == 0;
        if (timingMissing || isaMissing) {
            err.println(
                    "[HOT_EVAL_PASS_MISMATCH] filter="
                            + opt.passFilter()
                            + " isaFilter="
                            + effectiveIsaFilter
                            + " timingMatched="
                            + timing.matchedCount()
                            + " isaMatched="
                            + isa.matchedPassCount()
                            + " (use --isa-pass <name> if RenderGraph and ISA pass names differ)");
            out.println(
                    buildResultJson(
                            false,
                            opt.label(),
                            opt.passFilter(),
                            opt.reload(),
                            opt.bookmark(),
                            opt.samples(),
                            timing,
                            worldTotalMedianMs,
                            worldTotalP90Ms,
                            isa,
                            vvlErrors,
                            false,
                            elapsedMs));
            return 2;
        }

        boolean spillOrLmemFail =
                isa.spillViolation()
                        || isa.localMemoryRegression()
                        || isa.spillInstructionCount() > 0L
                        || isa.explicitSpillBytes() > 0L;
        boolean ok = vvlErrors == 0 && !spillOrLmemFail;

        String resolvedPass =
                !timing.matchedName().isEmpty()
                        ? timing.matchedName()
                        : (!isa.matchedName().isEmpty() ? isa.matchedName() : "ALL");

        String json =
                buildResultJson(
                        ok,
                        opt.label(),
                        resolvedPass,
                        opt.reload(),
                        opt.bookmark(),
                        opt.samples(),
                        timing,
                        worldTotalMedianMs,
                        worldTotalP90Ms,
                        isa,
                        vvlErrors,
                        spillOrLmemFail,
                        elapsedMs);
        out.println(json);

        if (!opt.tsvPath().isEmpty()) {
            appendTsvRow(
                    Path.of(opt.tsvPath()),
                    opt.label(),
                    resolvedPass,
                    ok,
                    timing,
                    worldTotalMedianMs,
                    isa,
                    vvlErrors,
                    elapsedMs);
        }

        if (vvlErrors > 0 || spillOrLmemFail) {
            err.println(
                    "[HOT_EVAL_GUARD_FAILED] vvlErrors="
                            + vvlErrors
                            + " spillInstrs="
                            + isa.spillInstructionCount()
                            + " explicitSpillBytes="
                            + isa.explicitSpillBytes()
                            + " localMemBytes="
                            + isa.localMemoryBytes()
                            + " spillViolation="
                            + isa.spillViolation()
                            + " localMemoryRegression="
                            + isa.localMemoryRegression());
            return 3;
        }
        return 0;
    }

    record PassTiming(
            String matchedName,
            int matchedCount,
            double minMs,
            double medianMs,
            double p90Ms,
            double sharePct) {}

    record IsaSummary(
            String matchedName,
            int matchedPassCount,
            int vgprs,
            int sgprs,
            long spillInstructionCount,
            long explicitSpillBytes,
            long localMemoryBytes,
            boolean spillViolation,
            boolean localMemoryRegression) {}

    /** Normalizes RenderGraph pass IDs and ComputePassId names onto a shared stem for matching. */
    static String normalizePassStem(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        for (String prefix : List.of("phase1_", "phase2_", "world_", "hand_")) {
            if (s.startsWith(prefix)) {
                s = s.substring(prefix.length());
            }
        }
        return s.replace("_pass_", "_");
    }

    static PassTiming extractPassTiming(
            String profileJson,
            String passFilter,
            double worldTotalMedianMs,
            double worldTotalP90Ms) {
        if (passFilter == null || passFilter.isBlank()) {
            return new PassTiming("ALL", 1, -1.0, worldTotalMedianMs, worldTotalP90Ms, 100.0);
        }
        String rawNeedle = passFilter.toLowerCase(Locale.ROOT);
        String stemNeedle = normalizePassStem(passFilter);
        List<PassTiming> exactMatches = new ArrayList<>();
        List<PassTiming> stemMatches = new ArrayList<>();
        List<PassTiming> substrMatches = new ArrayList<>();

        for (String sectionKey : List.of("worldSubPassStats", "handSubPassStats")) {
            String block = extractObjectBlock(profileJson, sectionKey);
            if (!block.isEmpty()) {
                collectMatchingPasses(
                        block, rawNeedle, stemNeedle, exactMatches, stemMatches, substrMatches);
            }
        }
        List<PassTiming> chosen =
                !exactMatches.isEmpty()
                        ? exactMatches
                        : (!stemMatches.isEmpty() ? stemMatches : substrMatches);
        if (chosen.isEmpty()) {
            return new PassTiming("", 0, -1.0, -1.0, -1.0, -1.0);
        }
        if (chosen.size() == 1) {
            return chosen.getFirst();
        }
        double minSum = 0.0;
        double medSum = 0.0;
        double p90Sum = 0.0;
        double shareSum = 0.0;
        for (PassTiming p : chosen) {
            minSum += Math.max(0.0, p.minMs());
            medSum += Math.max(0.0, p.medianMs());
            p90Sum += Math.max(0.0, p.p90Ms());
            shareSum += Math.max(0.0, p.sharePct());
        }
        return new PassTiming(
                chosen.getFirst().matchedName() + "+" + (chosen.size() - 1),
                chosen.size(),
                minSum,
                medSum,
                p90Sum,
                shareSum);
    }

    private static void collectMatchingPasses(
            String block,
            String rawNeedle,
            String stemNeedle,
            List<PassTiming> exactMatches,
            List<PassTiming> stemMatches,
            List<PassTiming> substrMatches) {
        int i = 1;
        int len = block.length();
        while (i < len) {
            int keyStart = block.indexOf('"', i);
            if (keyStart < 0) {
                break;
            }
            int keyEnd = block.indexOf('"', keyStart + 1);
            if (keyEnd < 0) {
                break;
            }
            String key = block.substring(keyStart + 1, keyEnd);
            int braceStart = block.indexOf('{', keyEnd + 1);
            if (braceStart < 0) {
                break;
            }
            int braceEnd = findBalancedEnd(block, braceStart, '{', '}');
            if (braceEnd < 0) {
                break;
            }
            String entryJson = block.substring(braceStart, braceEnd + 1);
            String keyLower = key.toLowerCase(Locale.ROOT);
            String keyStem = normalizePassStem(key);
            PassTiming entry =
                    new PassTiming(
                            key,
                            1,
                            CliSupport.extractDouble(entryJson, "minMs", -1.0),
                            CliSupport.extractDouble(entryJson, "medianMs", -1.0),
                            CliSupport.extractDouble(entryJson, "p90Ms", -1.0),
                            CliSupport.extractDouble(entryJson, "sharePct", -1.0));
            if (keyLower.equals(rawNeedle)) {
                exactMatches.add(entry);
            } else if (!stemNeedle.isEmpty() && keyStem.equals(stemNeedle)) {
                stemMatches.add(entry);
            } else if (keyLower.contains(rawNeedle)
                    || (!stemNeedle.isEmpty() && keyStem.contains(stemNeedle))) {
                substrMatches.add(entry);
            }
            i = braceEnd + 1;
        }
    }

    static IsaSummary extractIsaSummary(String isaJson, String passFilter) {
        String rawFilter = passFilter == null ? "" : passFilter.toLowerCase(Locale.ROOT);
        String stemFilter = normalizePassStem(passFilter);

        List<String> exactObjs = new ArrayList<>();
        List<String> exactNames = new ArrayList<>();
        List<String> stemObjs = new ArrayList<>();
        List<String> stemNames = new ArrayList<>();
        List<String> subObjs = new ArrayList<>();
        List<String> subNames = new ArrayList<>();

        for (String obj : extractTopLevelObjects(isaJson)) {
            String pName = extractString(obj, "passName");
            if (pName.isEmpty()) {
                continue;
            }
            if (rawFilter.isEmpty()) {
                exactObjs.add(obj);
                exactNames.add(pName);
                continue;
            }
            String pLower = pName.toLowerCase(Locale.ROOT);
            String pStem = normalizePassStem(pName);
            if (pLower.equals(rawFilter)) {
                exactObjs.add(obj);
                exactNames.add(pName);
            } else if (!stemFilter.isEmpty() && pStem.equals(stemFilter)) {
                stemObjs.add(obj);
                stemNames.add(pName);
            } else if (pLower.contains(rawFilter)
                    || (!stemFilter.isEmpty() && pStem.contains(stemFilter))) {
                subObjs.add(obj);
                subNames.add(pName);
            }
        }

        List<String> matchedObjects =
                !exactObjs.isEmpty() ? exactObjs : (!stemObjs.isEmpty() ? stemObjs : subObjs);
        List<String> matchedNames =
                !exactObjs.isEmpty() ? exactNames : (!stemObjs.isEmpty() ? stemNames : subNames);

        int maxVgpr = 0;
        int maxSgpr = 0;
        long totalSpillInstr = 0L;
        long totalSpillBytes = 0L;
        long maxLocalMem = 0L;
        boolean spillViolation = false;
        boolean lmemRegression = false;
        for (String obj : matchedObjects) {
            String analysis = extractObjectBlock(obj, "analysis");
            String scope = analysis.isEmpty() ? obj : analysis;
            maxVgpr = Math.max(maxVgpr, VoxelCDebugCli.extractInt(scope, "vgprs", 0));
            maxSgpr = Math.max(maxSgpr, VoxelCDebugCli.extractInt(scope, "sgprs", 0));
            totalSpillInstr +=
                    Math.max(0L, VoxelCDebugCli.extractLong(scope, "spillInstructionCount", 0L));
            totalSpillBytes +=
                    Math.max(0L, VoxelCDebugCli.extractLong(scope, "explicitSpillBytes", 0L));
            maxLocalMem =
                    Math.max(
                            maxLocalMem, VoxelCDebugCli.extractLong(scope, "localMemoryBytes", 0L));
            spillViolation |= scope.contains("\"spillViolation\":true");
            lmemRegression |= scope.contains("\"localMemoryRegression\":true");
        }
        String matchedName =
                matchedNames.size() == 1
                        ? matchedNames.getFirst()
                        : (matchedNames.isEmpty() ? "" : "ALL(" + matchedNames.size() + ")");
        return new IsaSummary(
                matchedName,
                matchedObjects.size(),
                maxVgpr,
                maxSgpr,
                totalSpillInstr,
                totalSpillBytes,
                maxLocalMem,
                spillViolation,
                lmemRegression);
    }

    private static List<String> extractTopLevelObjects(String json) {
        List<String> result = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return result;
        }
        int start = 0;
        String trimmed = json.trim();
        if (trimmed.startsWith("[")) {
            start = json.indexOf('[') + 1;
        } else {
            int arrIdx = json.indexOf("\"passes\"");
            if (arrIdx >= 0) {
                int lb = json.indexOf('[', arrIdx);
                if (lb >= 0) {
                    start = lb + 1;
                }
            }
        }
        int i = start;
        while (i < json.length()) {
            int brace = json.indexOf('{', i);
            if (brace < 0) {
                break;
            }
            int end = findBalancedEnd(json, brace, '{', '}');
            if (end < 0) {
                break;
            }
            result.add(json.substring(brace, end + 1));
            i = end + 1;
        }
        return result;
    }

    private static String extractString(String json, String key) {
        Matcher m =
                Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : "";
    }

    private static String buildResultJson(
            boolean ok,
            String label,
            String resolvedPass,
            boolean reloaded,
            String bookmark,
            int samples,
            PassTiming timing,
            double worldTotalMedianMs,
            double worldTotalP90Ms,
            IsaSummary isa,
            int vvlErrors,
            boolean spillOrLmemFail,
            long elapsedMs) {
        return String.format(
                Locale.ROOT,
                "{\"ok\":%s,\"label\":%s,\"pass\":%s,\"reloaded\":%s,\"bookmark\":%s,\"samples\":%d,"
                        + "\"timingMatchedPasses\":%d,\"passMinMs\":%.4f,\"passMedianMs\":%.4f,\"passP90Ms\":%.4f,\"sharePct\":%.2f,"
                        + "\"worldTotalMedianMs\":%.4f,\"worldTotalP90Ms\":%.4f,"
                        + "\"isaMatchedPasses\":%d,\"isaPass\":%s,\"vgprs\":%d,\"sgprs\":%d,"
                        + "\"spillInstructionCount\":%d,\"explicitSpillBytes\":%d,\"localMemoryBytes\":%d,"
                        + "\"spillOrLmemFail\":%s,\"newVvlErrors\":%d,\"elapsedMs\":%d}",
                ok,
                VoxelCDebugCli.quote(label),
                VoxelCDebugCli.quote(resolvedPass),
                reloaded,
                VoxelCDebugCli.quote(bookmark),
                samples,
                timing.matchedCount(),
                timing.minMs(),
                timing.medianMs(),
                timing.p90Ms(),
                timing.sharePct(),
                worldTotalMedianMs,
                worldTotalP90Ms,
                isa.matchedPassCount(),
                VoxelCDebugCli.quote(isa.matchedName()),
                isa.vgprs(),
                isa.sgprs(),
                isa.spillInstructionCount(),
                isa.explicitSpillBytes(),
                isa.localMemoryBytes(),
                spillOrLmemFail,
                vvlErrors,
                elapsedMs);
    }

    private static void appendTsvRow(
            Path tsvPath,
            String label,
            String pass,
            boolean ok,
            PassTiming timing,
            double worldTotalMedianMs,
            IsaSummary isa,
            int vvlErrors,
            long elapsedMs)
            throws IOException {
        Path normalized = tsvPath.toAbsolutePath().normalize();
        if (normalized.getParent() != null) {
            Files.createDirectories(normalized.getParent());
        }
        boolean writeHeader = !Files.exists(normalized) || Files.size(normalized) == 0L;
        StringBuilder sb = new StringBuilder();
        if (writeHeader) {
            sb.append(TSV_HEADER).append('\n');
        }
        sb.append(Instant.now())
                .append('\t')
                .append(sanitizeTsv(label))
                .append('\t')
                .append(sanitizeTsv(pass))
                .append('\t')
                .append(ok)
                .append('\t')
                .append(String.format(Locale.ROOT, "%.4f", timing.medianMs()))
                .append('\t')
                .append(String.format(Locale.ROOT, "%.4f", timing.p90Ms()))
                .append('\t')
                .append(String.format(Locale.ROOT, "%.4f", worldTotalMedianMs))
                .append('\t')
                .append(String.format(Locale.ROOT, "%.2f", timing.sharePct()))
                .append('\t')
                .append(isa.vgprs())
                .append('\t')
                .append(isa.sgprs())
                .append('\t')
                .append(isa.spillInstructionCount())
                .append('\t')
                .append(isa.localMemoryBytes())
                .append('\t')
                .append(vvlErrors)
                .append('\t')
                .append(elapsedMs)
                .append('\n');
        Files.writeString(
                normalized,
                sb.toString(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
    }

    private static String sanitizeTsv(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }

    private static boolean isHttpOk(HttpResponse<String> res) {
        return res.statusCode() >= 200 && res.statusCode() < 300;
    }

    private static String safeBody(HttpResponse<String> res) {
        return res.body() == null ? "" : res.body();
    }

    /**
     * Counts string elements inside {@code "newVvlErrors":[...]} safely even when VVL strings
     * contain {@code [...]}.
     */
    static int countNewVvlErrors(String json) {
        if (json == null || json.isEmpty()) {
            return 0;
        }
        int keyIdx = json.indexOf("\"newVvlErrors\"");
        if (keyIdx < 0) {
            return 0;
        }
        int arrStart = json.indexOf('[', keyIdx + "\"newVvlErrors\"".length());
        if (arrStart < 0) {
            return 0;
        }
        int arrEnd = findBalancedEnd(json, arrStart, '[', ']');
        if (arrEnd <= arrStart) {
            return 0;
        }
        String inside = json.substring(arrStart + 1, arrEnd).trim();
        if (inside.isEmpty()) {
            return 0;
        }
        int count = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\' && inStr) {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                if (inStr) {
                    count++;
                }
            }
        }
        return Math.max(1, count);
    }

    private static String extractObjectBlock(String json, String key) {
        String marker = "\"" + key + "\"";
        int idx = json.indexOf(marker);
        if (idx < 0) {
            return "";
        }
        int braceStart = json.indexOf('{', idx + marker.length());
        if (braceStart < 0) {
            return "";
        }
        int braceEnd = findBalancedEnd(json, braceStart, '{', '}');
        return braceEnd > braceStart ? json.substring(braceStart, braceEnd + 1) : "";
    }

    private static int findBalancedEnd(String text, int startIdx, char open, char close) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = startIdx; i < text.length(); i++) {
            char c = text.charAt(i);
            if (esc) {
                esc = false;
                continue;
            }
            if (c == '\\' && inStr) {
                esc = true;
                continue;
            }
            if (c == '"') {
                inStr = !inStr;
                continue;
            }
            if (!inStr) {
                if (c == open) {
                    depth++;
                } else if (c == close && --depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }
}
