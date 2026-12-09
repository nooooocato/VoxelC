import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * L3 live GPU telemetry &amp; pipeline ISA verification script against {@code voxelc-agent}'s Web Inspector.
 *
 * <p>Uses a dependency-free recursive-descent JSON parser ({@link MiniJson}), dynamically consumes
 * the server-served {@code passCatalog} from {@code /api/metrics} &amp; {@code /api/shader-isa},
 * trusts server-side {@code analysis} when present (NVIDIA/AMD/Intel/UNMODELED) and applies
 * cross-vendor fallbacks otherwise, and fails non-zero if a live server reports 0 pipelines unless
 * {@code --allow-empty-isa} is specified.
 */
public final class LiveGpuCheck {

    /** Stage 1+ enforces strict 0 B local/scratch memory repo-wide across all compute passes. */
    private static final Set<String> KNOWN_DYNAMIC_LOCAL_ARRAY_PASSES = Set.of();

    private static final Map<String, Long> PASCAL_SM61_LOCAL_MEMORY = Map.of();

    public static void main(String[] args) throws Exception {
        int code = run(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * Executes the live GPU check against {@code voxelc-agent} Web Inspector and returns a process
     * exit code ({@code 0} = pass, {@code 2} = ISA/SGPR violation,
     * {@code 3} = live server reported 0 pipelines, {@code 4} = Web Inspector unreachable).
     */
    public static int run(String[] args) throws Exception {
        int port = 26_300;
        Path outFile = Path.of("build/reports/live-gpu-check.md");
        boolean allowEmptyIsa = false;

        List<String> positional = new ArrayList<>();
        for (String arg : args) {
            if ("--allow-empty-isa".equals(arg)) {
                allowEmptyIsa = true;
            } else {
                positional.add(arg);
            }
        }
        if (!positional.isEmpty()) {
            port = Integer.parseInt(positional.get(0));
        }
        if (positional.size() > 1) {
            outFile = Path.of(positional.get(1));
        }
        if (outFile.getParent() != null) {
            Files.createDirectories(outFile.getParent());
        }

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        String metricsJson;
        String isaJson;
        try {
            metricsJson = getRequired(client, "http://127.0.0.1:" + port + "/api/metrics");
            isaJson = getRequired(client, "http://127.0.0.1:" + port + "/api/shader-isa");
        } catch (ConnectException ex) {
            String msg = "# Live GPU Check\n\nERROR: No running VoxelC Web Inspector found at `http://127.0.0.1:"
                    + port + "`.\nStart `./gradlew :voxelc-adapter:runClientWithAgent` or `runClientVvl` first.\n";
            Files.writeString(outFile, msg, StandardCharsets.UTF_8);
            System.err.println(msg);
            return 4;
        }
        String profileJson = getOptional(client, "http://127.0.0.1:" + port + "/api/gpu-profile");

        Map<String, Object> metricsRoot = asObject(MiniJson.parse(metricsJson), "/api/metrics");
        Map<String, Object> isaRoot = asObject(MiniJson.parse(isaJson), "/api/shader-isa");
        Map<String, Object> latest = optObject(metricsRoot.get("latest"));
        Map<String, Object> hardware = optObject(metricsRoot.get("hardware"));
        Map<String, Object> compileConfig = optObject(isaRoot.get("compileConfig"));
        List<Object> reports = optArray(isaRoot.get("reports"));
        List<Object> servedCatalog = optArray(metricsRoot.get("passCatalog"));
        if (servedCatalog == null) {
            servedCatalog = optArray(isaRoot.get("passCatalog"));
        }
        Map<Integer, String> ordinalPassNames = parseOrderedPassNames(servedCatalog);
        Set<String> catalogShaderPassNames = parseKnownShaderPassNames(servedCatalog);

        StringBuilder md = new StringBuilder(2048);
        md.append("# Live GPU Check (`127.0.0.1:").append(port).append("`)\n\n");
        md.append("## Telemetry Snapshot (`/api/metrics`)\n\n");
        String backendProfile = strVal(compileConfig, "backendProfile", "UNKNOWN");
        String samplerMinmax = numOrStr(hardware, "samplerFilterMinmax", "false");
        String hasPackedDp4a = numOrStr(hardware, "hasPackedDp4a", "false");
        Map<String, Object> compileMacros = optObject(compileConfig != null ? compileConfig.get("compileMacros") : null);
        Map<String, Object> specConstants = optObject(compileConfig != null ? compileConfig.get("specConstants") : null);
        md.append("- **gpuName**: `").append(strVal(hardware, "gpuName", "unknown")).append("` (`")
                .append(strVal(isaRoot, "archProfile", "auto"))
                .append("`, BackendProfile: `").append(backendProfile).append("`)\n");
        md.append("- **Effective Compile Config**: `BackendProfile=").append(backendProfile)
                .append("`, `samplerFilterMinmax=").append(samplerMinmax)
                .append("`, `hasPackedDp4a=").append(hasPackedDp4a)
                .append("`, `compileMacros=").append(formatSortedMap(compileMacros))
                .append("`, `specConstants=").append(formatSortedMap(specConstants)).append("`\n");
        md.append("- **viewMode**: `").append(strVal(latest, "viewMode", "null")).append("`\n");
        md.append("- **FPS**: `").append(formatFps(latest)).append("`\n");
        md.append("- **viewport**: `").append(numOrStr(latest, "viewportWidth", "?"))
                .append('x').append(numOrStr(latest, "viewportHeight", "?")).append("`\n");
        md.append("- **cpuTotalMs**: `").append(numOrStr(latest, "cpuTotalMs", "null")).append("`\n");
        md.append("- **gpuTotalMs**: `").append(numOrStr(latest, "gpuTotalMs", "null")).append("`\n");
        md.append("- **gpuSpanMs**: `").append(numOrStr(latest, "gpuSpanMs", "null")).append("`\n");
        md.append("- **unattributedGpuMs**: `").append(numOrStr(latest, "unattributedGpuMs", "null")).append("`\n");
        md.append("- **dynamicQuadCount**: `").append(numOrStr(latest, "dynamicQuadCount", "0"))
                .append("` | **handQuadCount**: `").append(numOrStr(latest, "handQuadCount", "0")).append("`\n");
        md.append("- **bottleneck**: `").append(strVal(latest, "bottleneck", "null")).append("`\n\n");

        appendPerPassTimings(md, latest, ordinalPassNames);

        md.append("## Pipeline ISA & Register Audit (`/api/shader-isa`)\n\n");
        if (reports == null || reports.isEmpty()) {
            md.append("> **WARNING**: Web Inspector is reachable on port `").append(port)
                    .append("`, but `/api/shader-isa` returned **0 pipeline reports**.\n\n");
            md.append("| Pass | WG | Subg | VGPR/Regs | SGPR | LDS (B) | LocalMem/Spill (B) | Occ % (Blk/SM, Limiter) | Status |\n");
            md.append("| :--- | ---: | :---: | ---: | ---: | ---: | ---: | :--- | :--- |\n");
            md.append("| *(none)* | - | - | - | - | - | - | - | EMPTY_REPORTS |\n\n");
            Files.writeString(outFile, md.toString(), StandardCharsets.UTF_8);
            System.out.println(md);
            if (!allowEmptyIsa) {
                System.err.println("ERROR: /api/shader-isa returned 0 pipeline reports on live server (pass --allow-empty-isa to override).");
                return 3;
            }
            return 0;
        }

        md.append("| Pass | WG | Subg | VGPR/Regs | SGPR | LDS (B) | LocalMem/Spill (B) | Occ % (Blk/SM, Limiter) | Status |\n");
        md.append("| :--- | ---: | :---: | ---: | ---: | ---: | ---: | :--- | :--- |\n");

        List<String> violations = new ArrayList<>();
        String archProfile = strVal(isaRoot, "archProfile", "unmodeled");
        for (Object item : reports) {
            Map<String, Object> r = asObject(item, "report");
            String passName = strVal(r, "passName", "UNKNOWN");
            long subgroup = asLong(r.get("subgroupSize"), 32L);
            Map<String, Object> analysis = optObject(r.get("analysis"));

            long wg = analysis != null ? asLong(analysis.get("workgroupThreads"), 0L) : 0L;
            long vgpr = analysis != null ? asLong(analysis.get("vgprs"), 0L) : 0L;
            long sgpr = analysis != null ? asLong(analysis.get("sgprs"), 0L) : 0L;
            long lds = analysis != null ? asLong(analysis.get("sharedMemoryBytes"), 0L) : 0L;
            long spill = 0L;
            long spillCount = 0L;
            long localMem = 0L;
            boolean hi32 = false;

            List<Object> stats = optArray(r.get("statistics"));
            if (stats != null) {
                for (Object sObj : stats) {
                    Map<String, Object> s = asObject(sObj, "statistic");
                    String sName = strVal(s, "name", "").toLowerCase(Locale.ROOT);
                    long rawVal = parseUnsignedLongOrZero(strVal(s, "value", "0"));
                    if (analysis == null) {
                        if (sName.contains("workgroup thread")) {
                            wg = rawVal;
                        } else if ((sName.contains("dispatch width") || sName.contains("simd width")) && subgroup <= 0) {
                            subgroup = rawVal;
                        } else if (sName.contains("sgpr")) {
                            sgpr = rawVal;
                        } else if (sName.contains("vgpr") || sName.contains("register count") || sName.contains("grf")) {
                            vgpr = rawVal;
                        } else if (sName.contains("shared memory") || sName.contains("lds") || sName.contains("slm")) {
                            lds = Math.max(lds, rawVal);
                        }
                    }
                    if ((sName.contains("spill") || sName.contains("fill")) && sName.contains("count")) {
                        spillCount += Math.max(0L, rawVal);
                    } else if (sName.contains("spill") || sName.contains("scratch")) {
                        spill += rawVal;
                    } else if (sName.contains("local memory")) {
                        localMem += (rawVal & 0xFFFFFFFFL);
                        hi32 |= (rawVal >>> 32) != 0L;
                    }
                }
            }

            long allowedScratch;
            boolean spillFail;
            boolean lmemFail;
            boolean sgprFail;
            boolean sgprWarn;
            if (analysis != null) {
                spill = Math.max(spill, asLong(analysis.get("explicitSpillBytes"), 0L));
                spillCount = Math.max(spillCount, asLong(analysis.get("spillInstructionCount"), 0L));
                localMem = Math.max(localMem, asLong(analysis.get("localMemoryBytes"), 0L));
                hi32 |= Boolean.TRUE.equals(analysis.get("localMemoryFlaggedHigh32"));
                allowedScratch = asLong(analysis.get("localMemoryBaselineBytes"), 0L);
                spillFail = Boolean.TRUE.equals(analysis.get("spillViolation"));
                lmemFail = Boolean.TRUE.equals(analysis.get("localMemoryRegression"));
                sgprFail = Boolean.TRUE.equals(analysis.get("sgprViolation"));
                sgprWarn = Boolean.TRUE.equals(analysis.get("sgprWarning"));
            } else {
                allowedScratch = baselineFor(passName, archProfile);
                long cap = sgprCapFor(archProfile);
                long soft = sgprSoftFor(archProfile);
                spillFail = spillCount > 0L
                        || ("sm_61".equalsIgnoreCase(archProfile) && spill > 0L)
                        || ((spill + localMem) > allowedScratch);
                lmemFail = localMem > allowedScratch;
                sgprFail = cap > 0L && sgpr > cap;
                sgprWarn = soft > 0L && sgpr > soft;
            }

            if (spillFail || lmemFail) {
                violations.add(passName + " spill/scratch=" + (localMem + spill)
                        + " B (instr=" + spillCount + ") > baseline " + allowedScratch + " B");
            }
            if (sgprFail) {
                violations.add(passName + " SGPR=" + sgpr + " > arch cap for " + archProfile);
            }
            if (!catalogShaderPassNames.isEmpty() && !catalogShaderPassNames.contains(passName)) {
                violations.add(passName + " is not registered in served GpuPassId passCatalog");
            }

            String occStr = "N/A (unmodeled)";
            if (analysis != null && Boolean.TRUE.equals(analysis.get("modeled"))
                    && analysis.get("occupancyPct") instanceof Number pctNum) {
                long blk = asLong(analysis.get("activeBlocksPerCu"), 0L);
                String lim = strVal(analysis, "limiter", "-");
                occStr = String.format(Locale.ROOT, "%.1f%% (%db, %s)", pctNum.doubleValue(), blk, lim);
            } else if (analysis == null) {
                occStr = "-";
            }
            String status = spillCount > 0L ? "SPILL(" + spillCount + "i)"
                    : (spillFail ? "SPILL_FAIL"
                    : (lmemFail ? "LMEM_REGRESSION"
                    : (sgprFail ? "SGPR_CAP_FAIL"
                    : (sgprWarn ? "SGPR_WARN(" + sgpr + ")"
                    : ((localMem + spill) > 0L ? "scratch<=" + allowedScratch + "B" + (hi32 ? " (NV hi32)" : "") : "OK")))));

            md.append("| `").append(passName).append("` | ")
                    .append(wg > 0L ? wg : "-").append(" | ")
                    .append(subgroup).append(" | ")
                    .append(vgpr).append(" | ")
                    .append(sgpr > 0L ? sgpr : "-").append(" | ")
                    .append(lds).append(" | ")
                    .append(localMem).append(" / ").append(spill).append(" | ")
                    .append(occStr).append(" | ")
                    .append(status).append(" |\n");
        }
        md.append('\n');

        if (profileJson != null) {
            appendPmuTriageSummary(md, profileJson);
        }

        if (!violations.isEmpty()) {
            md.append("## Guardrail Violations\n\n");
            violations.forEach(v -> md.append("- `").append(v).append("`\n"));
        }

        Files.writeString(outFile, md.toString(), StandardCharsets.UTF_8);
        System.out.println(md);
        if (!violations.isEmpty()) {
            System.err.println("ERROR: GPU pipeline ISA violations detected: " + violations);
            return 2;
        }
        return 0;
    }

    private static long baselineFor(String passName, String archProfile) {
        String upper = passName.toUpperCase(Locale.ROOT);
        if (!KNOWN_DYNAMIC_LOCAL_ARRAY_PASSES.contains(upper)) {
            return 0L;
        }
        if ("sm_61".equalsIgnoreCase(archProfile)) {
            return PASCAL_SM61_LOCAL_MEMORY.getOrDefault(upper, 256L);
        }
        return 256L;
    }

    private static long sgprCapFor(String archProfile) {
        return switch (archProfile.toLowerCase(Locale.ROOT)) {
            case "gfx900" -> 102L;
            case "gfx1030", "gfx1100", "gfx1200" -> 106L;
            default -> 0L;
        };
    }

    private static long sgprSoftFor(String archProfile) {
        return switch (archProfile.toLowerCase(Locale.ROOT)) {
            case "gfx900" -> 80L;
            case "gfx1030", "gfx1100", "gfx1200" -> 96L;
            default -> 0L;
        };
    }

    private static void appendPmuTriageSummary(StringBuilder md, String profileJson) {
        Map<String, Object> prof = optObject(MiniJson.parse(profileJson));
        if (prof == null) {
            return;
        }
        md.append("## Dynamic PMU Triage Summary (`/api/gpu-profile`)\n\n");
        md.append("- **Recommended Capture Tool**: ").append(strVal(prof, "recommendedTool", "-")).append('\n');
        List<Object> signals = optArray(prof.get("signals"));
        if (signals != null) {
            for (Object sObj : signals) {
                Map<String, Object> s = optObject(sObj);
                if (s != null) {
                    md.append("- [`").append(strVal(s, "severity", "OK")).append("`] **")
                            .append(strVal(s, "category", "")).append("**: ")
                            .append(strVal(s, "measuredValue", "")).append(" (`")
                            .append(strVal(s, "targetPass", "")).append("`)\n");
                }
            }
        }
        md.append('\n');
    }

    private static Map<Integer, String> parseOrderedPassNames(List<Object> catalog) {
        Map<Integer, String> out = new TreeMap<>();
        if (catalog == null) {
            return out;
        }
        for (int i = 0; i < catalog.size(); i++) {
            Map<String, Object> entry = optObject(catalog.get(i));
            if (entry == null) {
                continue;
            }
            int ordinal = (int) asLong(entry.get("ordinal"), i);
            String name = strVal(entry, "name", "PASS_" + ordinal);
            out.put(ordinal, name);
        }
        return out;
    }

    private static Set<String> parseKnownShaderPassNames(List<Object> catalog) {
        Set<String> known = new HashSet<>();
        if (catalog == null) {
            return known;
        }
        for (Object item : catalog) {
            Map<String, Object> entry = optObject(item);
            if (entry == null) {
                continue;
            }
            String name = strVal(entry, "name", "");
            if (!name.isEmpty()) {
                known.add(name);
            }
            List<Object> shaderNames = optArray(entry.get("shaderPassNames"));
            if (shaderNames != null) {
                for (Object sn : shaderNames) {
                    if (sn != null && !sn.toString().isEmpty()) {
                        known.add(sn.toString());
                    }
                }
            }
        }
        return known;
    }

    private static void appendPerPassTimings(
            StringBuilder md,
            Map<String, Object> latest,
            Map<Integer, String> ordinalPassNames) {
        md.append("## Per-Pass GPU Timings\n\n");
        List<Object> passTimings = latest != null ? optArray(latest.get("passTimingsMs")) : null;
        if (passTimings == null || passTimings.isEmpty()) {
            md.append("*(no measured GPU passes)*\n\n");
            return;
        }
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < passTimings.size(); i++) {
            Object val = passTimings.get(i);
            if (val instanceof Number n) {
                String label = ordinalPassNames.getOrDefault(i, "PASS_" + i);
                rows.append("| ").append(i).append(" | `").append(label).append("` | ")
                        .append(String.format(Locale.ROOT, "%.4f", n.doubleValue())).append(" |\n");
            }
        }
        if (rows.isEmpty()) {
            md.append("*(no measured GPU passes)*\n\n");
            return;
        }
        md.append("| Ordinal | Pass | GPU Time (ms) |\n");
        md.append("| ---: | :--- | ---: |\n");
        md.append(rows).append('\n');
    }

    private static String formatFps(Map<String, Object> latest) {
        if (latest == null) {
            return "n/a";
        }
        Object raw = latest.get("frameIntervalMs");
        if (raw instanceof Number n) {
            double ms = n.doubleValue();
            if (Double.isFinite(ms) && ms > 0.0) {
                return String.format(Locale.ROOT, "%.1f fps (%.2f ms)", 1000.0 / ms, ms);
            }
        }
        return "n/a";
    }

    private static String formatSortedMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }
        return new TreeMap<>(map).toString();
    }

    private static String getRequired(HttpClient client, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " from " + url);
        }
        return resp.body();
    }

    private static String getOptional(HttpClient client, String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return resp.statusCode() == 200 ? resp.body() : null;
        } catch (Exception _) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object val, String label) {
        if (val instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IllegalStateException("Expected JSON object for " + label);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> optObject(Object val) {
        return val instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> optArray(Object val) {
        return val instanceof List<?> list ? (List<Object>) list : null;
    }

    private static String strVal(Map<String, Object> obj, String key, String fallback) {
        if (obj == null) {
            return fallback;
        }
        Object v = obj.get(key);
        return v == null ? fallback : v.toString();
    }

    private static String numOrStr(Map<String, Object> obj, String key, String fallback) {
        if (obj == null) {
            return fallback;
        }
        Object v = obj.get(key);
        return v == null ? fallback : v.toString();
    }

    private static long asLong(Object v, long fallback) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        return v == null ? fallback : parseUnsignedLongOrZero(v.toString());
    }

    private static long parseUnsignedLongOrZero(String raw) {
        if (raw == null) {
            return 0L;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return 0L;
        }
        try {
            if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
                return Long.parseUnsignedLong(trimmed.substring(2), 16);
            }
            return Long.parseUnsignedLong(trimmed);
        } catch (NumberFormatException _) {
            try {
                return (long) Double.parseDouble(trimmed);
            } catch (NumberFormatException _) {
                return 0L;
            }
        }
    }

    /**
     * Minimal zero-dependency recursive-descent RFC 8259 JSON parser.
     */
    private static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src;
        }

        static Object parse(String json) {
            if (json == null) {
                throw new IllegalArgumentException("Null JSON input");
            }
            MiniJson p = new MiniJson(json);
            Object val = p.readValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalStateException("Trailing JSON content at offset " + p.pos);
            }
            return val;
        }

        private Object readValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalStateException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> readObject();
                case '[' -> readArray();
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> readNumber();
            };
        }

        private Map<String, Object> readObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                Object val = readValue();
                map.put(key, val);
                skipWs();
                if (peek(',')) {
                    pos++;
                } else {
                    expect('}');
                    return map;
                }
            }
        }

        private List<Object> readArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                if (peek(',')) {
                    pos++;
                } else {
                    expect(']');
                    return list;
                }
            }
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalStateException("Unterminated escape");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > src.length()) {
                                throw new IllegalStateException("Incomplete unicode escape");
                            }
                            sb.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalStateException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalStateException("Unterminated string literal");
        }

        private Object readLiteral(String lit, Object val) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalStateException("Expected '" + lit + "' at " + pos);
            }
            pos += lit.length();
            return val;
        }

        private Number readNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            boolean isFloat = false;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c >= '0' && c <= '9') {
                    pos++;
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if (pos == start && (c == '+' || c == '.')) {
                        break;
                    }
                    if (c == '.' || c == 'e' || c == 'E') {
                        isFloat = true;
                    }
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.valueOf(token);
            }
            return Long.valueOf(token);
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char c) {
            return pos < src.length() && src.charAt(pos) == c;
        }

        private void expect(char c) {
            if (pos >= src.length() || src.charAt(pos) != c) {
                throw new IllegalStateException("Expected '" + c + "' at offset " + pos);
            }
            pos++;
        }
    }
}
