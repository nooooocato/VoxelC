import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared dependency-free JDK 25 helpers (strict RFC 8259 {@link MiniJson}, telemetry polling,
 * process launch, git/hashing, and JSON field extractors) used across all {@code tools/*.java}
 * verification CLIs so zero parsing or lifecycle scaffolding is copy-pasted across commands.
 */
public final class CliSupport {

    private static final Pattern METRIC_SAMPLE_PATTERN =
            Pattern.compile(
                    "\"frameIndex\":(\\d+).*?\"frameIntervalMs\":(null|[0-9.]+).*?\"cpuTotalMs\":([0-9.]+)");
    private static final Pattern LOCAL_MEM_PATTERN =
            Pattern.compile("\"(?:explicitSpillBytes|localMemoryBytes)\"\\s*:\\s*(\\d+)");

    private CliSupport() {}

    public static String extractStr(String json, String key, String def) {
        if (json == null) {
            return def;
        }
        Matcher m =
                Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"")
                        .matcher(json);
        return m.find() ? m.group(1) : def;
    }

    public static boolean extractBool(String json, String key, boolean def) {
        if (json == null) {
            return def;
        }
        Matcher m =
                Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)")
                        .matcher(json);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }

    public static double extractDouble(String json, String key, double def) {
        if (json == null) {
            return def;
        }
        Matcher m =
                Pattern.compile(
                                "\""
                                        + Pattern.quote(key)
                                        + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)")
                        .matcher(json);
        return m.find() ? Double.parseDouble(m.group(1)) : def;
    }

    public static long maxLocalMem(String isaJson) {
        if (isaJson == null) {
            return 0L;
        }
        long max = 0L;
        Matcher m = LOCAL_MEM_PATTERN.matcher(isaJson);
        while (m.find()) {
            max = Math.max(max, Long.parseLong(m.group(1)) & 0xFFFFFFFFL);
        }
        return max;
    }

    public static String quoteStringList(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(VoxelCDebugCli.quote(items.get(i)));
        }
        return sb.append(']').toString();
    }

    public static long queryLatestMetricFrame(HttpClient http, int port) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (res.statusCode() != 200 || res.body() == null) {
                return -1L;
            }
            long maxFi = -1L;
            Matcher m = METRIC_SAMPLE_PATTERN.matcher(res.body());
            while (m.find()) {
                maxFi = Math.max(maxFi, Long.parseLong(m.group(1)));
            }
            return maxFi;
        } catch (Exception _) {
            return -1L;
        }
    }

    public static void pollMetricsInto(
            HttpClient http, int port, Map<Long, double[]> out, long skipUpToFrame) {
        try {
            HttpResponse<String> res = VoxelCDebugCli.get(http, port, "/api/metrics", 10);
            if (res.statusCode() != 200 || res.body() == null) {
                return;
            }
            Matcher m = METRIC_SAMPLE_PATTERN.matcher(res.body());
            while (m.find()) {
                long fi = Long.parseLong(m.group(1));
                if (fi <= skipUpToFrame) {
                    continue;
                }
                String rawInterval = m.group(2);
                double intervalMs =
                        "null".equals(rawInterval) ? 0.0 : Double.parseDouble(rawInterval);
                double cpuMs = Double.parseDouble(m.group(3));
                out.putIfAbsent(fi, new double[] {intervalMs, cpuMs});
            }
        } catch (Exception _) {
            // Transient poll hiccup ignored so moving-world sampling continues.
        }
    }

    public static void awaitPoseDrain(HttpClient http, int port, long maxWaitMs)
            throws InterruptedException {
        if (maxWaitMs <= 0L) {
            return;
        }
        long start = System.currentTimeMillis();
        Thread.sleep(Math.min(200L, maxWaitMs));
        while (System.currentTimeMillis() - start < maxWaitMs) {
            try {
                HttpResponse<String> res =
                        VoxelCDebugCli.get(http, port, "/api/automation/status", 10);
                String st = res.body();
                if (res.statusCode() == 200
                        && st != null
                        && !st.contains("\"arenaPaused\":true")
                        && !st.contains("\"horizonNearPending\":true")
                        && VoxelCDebugCli.extractInt(st, "horizonHoleCount", 1) == 0
                        && VoxelCDebugCli.extractInt(st, "terrainPendingCount", 1) == 0
                        && VoxelCDebugCli.extractInt(st, "terrainPendingUploadCount", 0) == 0
                        && VoxelCDebugCli.extractInt(st, "steadyFrames", 0) >= 2) {
                    return;
                }
            } catch (Exception _) {
                // Keep waiting up to maxWaitMs cap.
            }
            long rem = maxWaitMs - (System.currentTimeMillis() - start);
            if (rem <= 0L) {
                return;
            }
            Thread.sleep(Math.min(120L, rem));
        }
    }

    public static void waitForInstanceFile(Path file, long timeoutMs) throws InterruptedException {
        for (long end = System.currentTimeMillis() + timeoutMs;
                System.currentTimeMillis() < end; ) {
            if (VoxelCDebugCli.readInstanceInfo(file) != null) {
                return;
            }
            Thread.sleep(400L);
        }
    }

    public static Process spawnClient(
            Path repoRoot,
            String gradleTask,
            String nonce,
            String size,
            int rd,
            Boolean perfCompat,
            int ttlSec,
            int maxWorkers)
            throws IOException {
        return spawnClient(
                repoRoot, gradleTask, nonce, size, rd, perfCompat, ttlSec, maxWorkers, false);
    }

    public static Process spawnClient(
            Path repoRoot,
            String gradleTask,
            String nonce,
            String size,
            int rd,
            Boolean perfCompat,
            int ttlSec,
            int maxWorkers,
            boolean uncapFps)
            throws IOException {
        boolean win = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String gradle = win ? repoRoot.resolve("gradlew.bat").toString() : "./gradlew";
        List<String> cmd = new ArrayList<>();
        cmd.add(gradle);
        cmd.add(gradleTask);
        cmd.add("-Dvoxelc.automation=true");
        if (uncapFps) {
            cmd.add("-Dvoxelc.automation.uncapFps=true");
        }
        if (size != null && !size.isBlank()) {
            cmd.add("-Dvoxelc.automationSize=" + size);
        }
        if (rd > 0) {
            cmd.add("-Dvoxelc.automation.renderDistance=" + rd);
        }
        if (perfCompat != null) {
            cmd.add("-Dvoxelc.perfCompat=" + perfCompat);
        }
        if (nonce != null && !nonce.isBlank()) {
            cmd.add("-Dvoxelc.e2a.nonce=" + nonce);
        }
        if (ttlSec > 0) {
            cmd.add("-Dvoxelc.e2a.ttlSeconds=" + ttlSec);
        }
        cmd.add("-Dvoxelc.e2a.parentPid=" + ProcessHandle.current().pid());
        cmd.add("--max-workers=" + Math.max(1, maxWorkers));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(repoRoot.toFile());
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        pb.redirectError(ProcessBuilder.Redirect.DISCARD);
        return pb.start();
    }

    public record GitResult(int exitCode, String stdout) {}

    public static GitResult runGitWithExit(Path repoRoot, String... args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(args.length + 2);
        cmd.add("git");
        cmd.add("--no-optional-locks");
        cmd.addAll(List.of(args));
        Process p =
                new ProcessBuilder(cmd)
                        .directory(repoRoot.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = p.waitFor();
        return new GitResult(code, out);
    }

    public static String runGit(Path repoRoot, String... args)
            throws IOException, InterruptedException {
        return runGitWithExit(repoRoot, args).stdout();
    }

    public static String sha256Hex(String input) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception _) {
            return "";
        }
    }

    /** Strict zero-dependency RFC 8259 recursive-descent JSON parser and serializer. */
    public static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src;
        }

        public static Object parse(String text) {
            if (text == null) {
                throw new IllegalArgumentException("JSON input must not be null");
            }
            MiniJson p = new MiniJson(text);
            Object val = p.parseValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException(
                        "Unexpected trailing JSON content at offset " + p.pos);
            }
            return val;
        }

        public static String stringify(Object val) {
            if (val == null) {
                return "null";
            }
            if (val instanceof String s) {
                return VoxelCDebugCli.quote(s);
            }
            if (val instanceof Boolean b) {
                return b.toString();
            }
            if (val instanceof Double d) {
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(
                            "Cannot serialize non-finite JSON number: " + d);
                }
                return d.toString();
            }
            if (val instanceof Float f) {
                if (!Float.isFinite(f)) {
                    throw new IllegalArgumentException(
                            "Cannot serialize non-finite JSON number: " + f);
                }
                return f.toString();
            }
            if (val instanceof Number n) {
                return n.toString();
            }
            if (val instanceof Map<?, ?> m) {
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    sb.append(VoxelCDebugCli.quote(String.valueOf(e.getKey())))
                            .append(':')
                            .append(stringify(e.getValue()));
                }
                return sb.append('}').toString();
            }
            if (val instanceof List<?> l) {
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < l.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(stringify(l.get(i)));
                }
                return sb.append(']').toString();
            }
            return VoxelCDebugCli.quote(String.valueOf(val));
        }

        private Object parseValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = src.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> expectLiteral("true", Boolean.TRUE);
                case 'f' -> expectLiteral("false", Boolean.FALSE);
                case 'n' -> expectLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < src.length()) {
                skipWs();
                String key = parseString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos++) != ':') {
                    throw new IllegalArgumentException("Expected ':' at offset " + pos);
                }
                map.put(key, parseValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated JSON object");
                }
                char sep = src.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException(
                            "Expected ',' or '}' at offset " + (pos - 1));
                }
            }
            throw new IllegalArgumentException("Unterminated JSON object");
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < src.length()) {
                list.add(parseValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("Unterminated JSON array");
                }
                char sep = src.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException(
                            "Expected ',' or ']' at offset " + (pos - 1));
                }
            }
            throw new IllegalArgumentException("Unterminated JSON array");
        }

        private String parseString() {
            if (pos >= src.length() || src.charAt(pos++) != '"') {
                throw new IllegalArgumentException("Expected '\"' at offset " + pos);
            }
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException(
                            "Unescaped control char 0x"
                                    + Integer.toHexString(c)
                                    + " in JSON string at offset "
                                    + (pos - 1));
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Incomplete escape sequence");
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
                                throw new IllegalArgumentException(
                                        "Incomplete unicode escape at offset " + pos);
                            }
                            String hex = src.substring(pos, pos + 4);
                            for (int i = 0; i < 4; i++) {
                                if (Character.digit(hex.charAt(i), 16) < 0) {
                                    throw new IllegalArgumentException(
                                            "Invalid hex digit in \\u" + hex);
                                }
                            }
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < src.length() && src.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Invalid JSON number at offset " + start);
            }
            char first = src.charAt(pos);
            if (first == '0') {
                pos++;
                if (pos < src.length() && isDigit(src.charAt(pos))) {
                    throw new IllegalArgumentException(
                            "Leading zeros not allowed in JSON number at offset " + start);
                }
            } else if (first >= '1' && first <= '9') {
                pos++;
                while (pos < src.length() && isDigit(src.charAt(pos))) {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException("Expected JSON value at offset " + start);
            }

            boolean isFloat = false;
            if (pos < src.length() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < src.length() && isDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException(
                            "Expected fractional digits after '.' at offset " + fracStart);
                }
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < src.length() && isDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException(
                            "Expected exponent digits at offset " + expStart);
                }
            }
            String tok = src.substring(start, pos);
            if (isFloat) {
                double d = Double.parseDouble(tok);
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(
                            "JSON number out of finite double range: " + tok);
                }
                return d;
            }
            try {
                return Long.parseLong(tok);
            } catch (NumberFormatException _) {
                return Double.parseDouble(tok);
            }
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }

        private Object expectLiteral(String lit, Object val) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Expected '" + lit + "' at offset " + pos);
            }
            pos += lit.length();
            return val;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }

    /** Safely parses a JSON object into a map, returning an empty map when blank or malformed. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonObject(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            Object parsed = MiniJson.parse(raw);
            return parsed instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        } catch (RuntimeException _) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> jsonObj(Map<String, Object> m, String key) {
        if (m == null) {
            return Map.of();
        }
        Object v = m.get(key);
        return v instanceof Map<?, ?> nested ? (Map<String, Object>) nested : Map.of();
    }

    @SuppressWarnings("unchecked")
    public static List<Object> jsonList(Map<String, Object> m, String key) {
        if (m == null) {
            return List.of();
        }
        Object v = m.get(key);
        return v instanceof List<?> list ? (List<Object>) list : List.of();
    }

    public static int jsonInt(Map<String, Object> m, String key, int def) {
        if (m == null) {
            return def;
        }
        Object v = m.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    public static long jsonLong(Map<String, Object> m, String key, long def) {
        if (m == null) {
            return def;
        }
        Object v = m.get(key);
        return v instanceof Number n ? n.longValue() : def;
    }

    public static double jsonDouble(Map<String, Object> m, String key, double def) {
        if (m == null) {
            return def;
        }
        Object v = m.get(key);
        return v instanceof Number n && Double.isFinite(n.doubleValue()) ? n.doubleValue() : def;
    }

    public static String jsonStr(Map<String, Object> m, String key, String def) {
        if (m == null) {
            return def;
        }
        Object v = m.get(key);
        return v instanceof String s ? s : def;
    }

    /**
     * Captures 4-layer pixel X-Ray ({@code lodContext} + SKY ray DDA) and failing column profile
     * into {@code err}.
     */
    @SuppressWarnings("unchecked")
    public static void captureFourLayerForensics(
            HttpClient http, int port, String tag, String auditJson, PrintStream err) {
        if (http == null || port <= 0 || err == null) {
            return;
        }
        try {
            Map<String, Object> auditObj = parseJsonObject(auditJson);
            List<Object> clusters = jsonList(auditObj, "holeClusters");
            int holeX = -1;
            int holeY = -1;
            if (!clusters.isEmpty() && clusters.getFirst() instanceof Map<?, ?> rawCluster) {
                Map<String, Object> firstCluster = (Map<String, Object>) rawCluster;
                holeX = jsonInt(firstCluster, "centerX", jsonInt(firstCluster, "centroidX", -1));
                holeY = jsonInt(firstCluster, "centerY", jsonInt(firstCluster, "centroidY", -1));
            }
            String pixelReq =
                    (holeX >= 0 && holeY >= 0)
                            ? String.format(Locale.ROOT, "{\"x\":%d,\"y\":%d}", holeX, holeY)
                            : "{\"center\":true}";
            String pixelJson =
                    VoxelCDebugCli.post(http, port, "/api/inspect/pixel", pixelReq, 25).body();
            Map<String, Object> pixelObj = parseJsonObject(pixelJson);
            Map<String, Object> lodCtx = jsonObj(pixelObj, "lodContext");
            Map<String, Object> skyDiagObj = jsonObj(lodCtx, "skyRayDiagnosis");

            int pxCx = jsonInt(lodCtx, "cx", jsonInt(pixelObj, "cx", 0));
            int pxCz = jsonInt(lodCtx, "cz", jsonInt(pixelObj, "cz", 0));
            int defectCx = pxCx;
            int defectCz = pxCz;
            if (holeX < 0) {
                List<Object> defects = jsonList(jsonObj(auditObj, "transitionBand"), "defects");
                if (defects.isEmpty()) {
                    defects = jsonList(auditObj, "defects");
                }
                if (!defects.isEmpty() && defects.getFirst() instanceof Map<?, ?> rawDef) {
                    Map<String, Object> firstDef = (Map<String, Object>) rawDef;
                    defectCx = jsonInt(firstDef, "cx", pxCx);
                    defectCz = jsonInt(firstDef, "cz", pxCz);
                }
            }
            int failCx = (holeX >= 0) ? jsonInt(skyDiagObj, "firstFailingCx", pxCx) : defectCx;
            int failCz = (holeY >= 0) ? jsonInt(skyDiagObj, "firstFailingCz", pxCz) : defectCz;
            String colJson =
                    VoxelCDebugCli.get(
                                    http,
                                    port,
                                    "/api/inspect/column?cx=" + failCx + "&cz=" + failCz,
                                    20)
                            .body();
            Map<String, Object> colObj = parseJsonObject(colJson);
            String diag = jsonStr(skyDiagObj, "diagnosis", jsonStr(pixelObj, "diagnosis", "n/a"));
            String layer =
                    jsonStr(skyDiagObj, "failingLayer", jsonStr(pixelObj, "failingLayer", "NONE"));
            String leaf = jsonStr(colObj, "leafTileState", "n/a");
            int desired = jsonInt(colObj, "desiredLod", -1);
            int actual = jsonInt(colObj, "actualLod", -1);
            err.printf(
                    Locale.ROOT,
                    "[4L_FORENSICS] tag=%s px=(%d,%d) col=(%d,%d) desired=L%d actual=L%d tile=%s skyDiag=%s layer=%s%n",
                    tag,
                    holeX,
                    holeY,
                    failCx,
                    failCz,
                    desired,
                    actual,
                    leaf,
                    diag,
                    layer);
        } catch (Exception ex) {
            err.printf(Locale.ROOT, "[4L_FORENSICS_WARN] tag=%s %s%n", tag, ex.getMessage());
        }
    }

    /** Result of resolving the live Web Inspector port and waiting for client readiness. */
    public record LiveReadyResult(int livePort, int exitCode) {}

    /**
     * Resolves the active instance port from {@code instanceFile} and waits up to 180s for the
     * client automation endpoint to report ready.
     */
    public static LiveReadyResult waitForLiveReady(
            HttpClient http, Path instanceFile, int fallbackPort, String logTag, PrintStream err)
            throws Exception {
        VoxelCDebugCli.InstanceInfo liveInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
        int livePort = liveInst != null && liveInst.port() > 0 ? liveInst.port() : fallbackPort;
        ByteArrayOutputStream sinkOut = new ByteArrayOutputStream();
        int readyCode =
                VoxelCDebugCli.handleWaitReady(
                        http,
                        instanceFile,
                        livePort,
                        List.of("--timeout", "180"),
                        null,
                        null,
                        new PrintStream(sinkOut, true, StandardCharsets.UTF_8),
                        err);
        if (readyCode != 0) {
            err.println("[" + logTag + "] wait-ready failed with exit " + readyCode);
        }
        return new LiveReadyResult(livePort, readyCode);
    }

    /**
     * Issues a graceful CLI shutdown against the active instance and forcibly destroys any
     * remaining launched process tree if it survives teardown.
     */
    public static boolean shutdownAndDestroy(
            HttpClient http,
            int livePort,
            VoxelCDebugCli.InstanceInfo fallbackInst,
            Path instanceFile,
            Process launched,
            String warnTag,
            PrintStream err) {
        VoxelCDebugCli.InstanceInfo tearInst = VoxelCDebugCli.readInstanceInfo(instanceFile);
        if (tearInst == null) {
            tearInst = fallbackInst;
        }
        try {
            ByteArrayOutputStream sdOut = new ByteArrayOutputStream();
            int sdCode =
                    VoxelCDebugCli.handleShutdown(
                            http,
                            livePort,
                            tearInst,
                            instanceFile,
                            new PrintStream(sdOut, true, StandardCharsets.UTF_8),
                            err);
            return sdCode == 0
                    && sdOut.toString(StandardCharsets.UTF_8).contains("\"teardownVerified\":true");
        } catch (Exception ex) {
            if (warnTag != null && err != null) {
                err.println("[" + warnTag + "] Graceful shutdown failed: " + ex.getMessage());
            }
            return false;
        } finally {
            if (launched != null && launched.isAlive()) {
                launched.descendants().forEach(ProcessHandle::destroyForcibly);
                launched.destroyForcibly();
            }
        }
    }
}
