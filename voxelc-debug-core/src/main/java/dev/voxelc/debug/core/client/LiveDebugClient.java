package dev.voxelc.debug.core.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Lightweight zero-dependency JDK 25 HTTP client for the dev-only VoxelC Web Inspector ({@code
 * /api/automation/*}, {@code /api/config}, {@code /api/inspect/*}, {@code /api/capture/*}, {@code
 * /api/shader-isa}).
 *
 * <p>Designed for direct strongly-typed consumption by JUnit 5 {@code @Tag("liveGpu")} TDD suites
 * across modules without reflection or {@code tools/*.java} sprawl. Lives strictly inside dev-only
 * {@code voxelc-debug-core} ({@code 0 B} in release {@code voxelc.jar}).
 */
public final class LiveDebugClient implements AutoCloseable {

    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(60);

    private final HttpClient http;
    private final int port;

    private LiveDebugClient(int port) {
        if (port <= 0 || port > 65_535) {
            throw new IllegalArgumentException("Invalid Web Inspector port: " + port);
        }
        this.port = port;
        this.http = HttpClient.newBuilder().connectTimeout(DEFAULT_CONNECT_TIMEOUT).build();
    }

    /** Connects directly to a VoxelC Web Inspector listening on {@code 127.0.0.1:<port>}. */
    public static LiveDebugClient connect(int port) {
        return new LiveDebugClient(port);
    }

    /** Discovers the live port from an automation {@code instance.json} file. */
    public static LiveDebugClient discover(Path instanceFile) throws IOException {
        Objects.requireNonNull(instanceFile, "instanceFile");
        if (!Files.isRegularFile(instanceFile)) {
            throw new IOException("Automation instance file not found: " + instanceFile);
        }
        String raw = Files.readString(instanceFile, StandardCharsets.UTF_8);
        Object parsed;
        try {
            parsed = MiniJson.parse(raw);
        } catch (IllegalArgumentException ex) {
            throw new IOException(
                    "Malformed instance file " + instanceFile + ": " + ex.getMessage(), ex);
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IOException("Expected JSON object in instance file: " + instanceFile);
        }
        int port = parseExactPort(map.get("port"));
        if (port <= 0) {
            throw new IOException("Invalid or missing 'port' in instance file: " + instanceFile);
        }
        return new LiveDebugClient(port);
    }

    private static int parseExactPort(Object raw) {
        if (!(raw instanceof Number n)) {
            return -1;
        }
        double d = n.doubleValue();
        long p = n.longValue();
        if (!Double.isFinite(d) || d != (double) p || p <= 0L || p > 65_535L) {
            return -1;
        }
        return (int) p;
    }

    /**
     * @return bound localhost Web Inspector TCP port.
     */
    public int port() {
        return port;
    }

    /**
     * Thrown when the Web Inspector returns a non-2xx HTTP status or a JSON payload with {@code
     * "ok": false}.
     */
    public static final class DebugClientException extends RuntimeException {
        private final int statusCode;
        private final String responseBody;

        public DebugClientException(String message, int statusCode, String responseBody) {
            super(message);
            this.statusCode = statusCode;
            this.responseBody = responseBody == null ? "" : responseBody;
        }

        public int statusCode() {
            return statusCode;
        }

        public String responseBody() {
            return responseBody;
        }
    }

    /**
     * Deterministic camera pose &amp; optional optical zoom request for {@code POST
     * /api/automation/pose}.
     */
    public record PoseRequest(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            Integer fov,
            Float zoomFactor,
            Boolean tickFreeze,
            Long timeOfDay,
            String weather) {
        public PoseRequest {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                throw new IllegalArgumentException("Pose coordinates must be finite");
            }
            if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) {
                throw new IllegalArgumentException("Pose yaw/pitch must be finite");
            }
            if (fov != null && (fov <= 0 || fov >= 180)) {
                throw new IllegalArgumentException("Pose fov must be in 1..179 (got " + fov + ")");
            }
            if (zoomFactor != null && (!Float.isFinite(zoomFactor) || zoomFactor <= 0.0f)) {
                throw new IllegalArgumentException(
                        "Pose zoomFactor must be finite and > 0 (got " + zoomFactor + ")");
            }
        }

        public static PoseRequest of(double x, double y, double z, float yaw, float pitch) {
            return new PoseRequest(x, y, z, yaw, pitch, 70, null, true, 6_000L, "clear");
        }

        public PoseRequest withZoom(float zoomFactor) {
            return new PoseRequest(
                    x, y, z, yaw, pitch, fov, zoomFactor, tickFreeze, timeOfDay, weather);
        }

        public PoseRequest withFov(int fov) {
            return new PoseRequest(
                    x, y, z, yaw, pitch, fov, zoomFactor, tickFreeze, timeOfDay, weather);
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("x", x);
            m.put("y", y);
            m.put("z", z);
            m.put("yaw", (double) yaw);
            m.put("pitch", (double) pitch);
            if (fov != null) {
                m.put("fov", fov);
            }
            if (zoomFactor != null) {
                m.put("zoomFactor", (double) zoomFactor);
            }
            if (tickFreeze != null) {
                m.put("tickFreeze", tickFreeze);
            }
            if (timeOfDay != null) {
                m.put("timeOfDay", timeOfDay);
            }
            if (weather != null) {
                m.put("weather", weather);
            }
            return m;
        }
    }

    public Map<String, Object> status() throws IOException, InterruptedException {
        return getJsonObject("/api/automation/status");
    }

    public Map<String, Object> getConfig() throws IOException, InterruptedException {
        return getJsonObject("/api/config");
    }

    public Map<String, Object> postConfig(Map<String, Object> patch)
            throws IOException, InterruptedException {
        Objects.requireNonNull(patch, "patch");
        return postJsonObject("/api/config", patch);
    }

    public Map<String, Object> setPose(PoseRequest pose) throws IOException, InterruptedException {
        Objects.requireNonNull(pose, "pose");
        return postJsonObject("/api/automation/pose", pose.toJsonMap());
    }

    public Map<String, Object> gotoBookmark(String id) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", "goto");
        body.put("id", Objects.requireNonNull(id, "id"));
        return postJsonObject("/api/automation/bookmarks", body);
    }

    public Map<String, Object> runCommand(String command) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("command", Objects.requireNonNull(command, "command"));
        return postJsonObject("/api/automation/command", body);
    }

    public Map<String, Object> awaitSteady(int minSteadyFrames)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("minSteadyFrames", Math.max(1, minSteadyFrames));
        return postJsonObject("/api/automation/await-steady", body);
    }

    public Map<String, Object> frameAudit(String label, boolean strict360)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", label == null || label.isBlank() ? "frame_audit" : label);
        body.put("strict360", strict360);
        return postJsonObject("/api/inspect/frame-audit", body);
    }

    public Map<String, Object> xrayPixel(
            int x, int y, int viewportW, int viewportH, boolean gpuOnly)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("x", x);
        body.put("y", y);
        body.put("viewportWidth", viewportW);
        body.put("viewportHeight", viewportH);
        body.put("gpuOnly", gpuOnly);
        body.put("exportPatch", false);
        return postJsonObject("/api/inspect/pixel", body);
    }

    public List<Map<String, Object>> xrayBatch(
            List<int[]> pixels, int viewportW, int viewportH, boolean gpuOnly)
            throws IOException, InterruptedException {
        Objects.requireNonNull(pixels, "pixels");
        List<List<Integer>> coords = new ArrayList<>(pixels.size());
        for (int[] p : pixels) {
            if (p == null || p.length < 2) {
                throw new IllegalArgumentException("Each pixel entry must have [x, y]");
            }
            coords.add(List.of(p[0], p[1]));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pixels", coords);
        body.put("viewportWidth", viewportW);
        body.put("viewportHeight", viewportH);
        body.put("gpuOnly", gpuOnly);
        body.put("exportPatch", false);
        Map<String, Object> resp = postJsonObject("/api/inspect/pixel", body);
        Object rawResults = resp.get("results");
        if (!(rawResults instanceof List<?> list)) {
            throw new DebugClientException(
                    "Batch xray response missing 'results' array", 200, MiniJson.stringify(resp));
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) {
                throw new DebugClientException(
                        "Batch xray 'results' entry is not a JSON object",
                        200,
                        MiniJson.stringify(resp));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) m;
            out.add(cast);
        }
        return List.copyOf(out);
    }

    public Map<String, Object> captureViews(String viewSpec, String label, boolean ruler)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "views");
        body.put("view", Objects.requireNonNull(viewSpec, "viewSpec"));
        body.put("label", label == null || label.isBlank() ? "views" : label);
        body.put("ruler", ruler);
        body.put("includeHand", false);
        return postJsonObject("/api/capture/run", body);
    }

    public Object shaderIsa() throws IOException, InterruptedException {
        HttpResponse<String> res = sendGet("/api/shader-isa");
        Object parsed = parseAndCheckStatus("/api/shader-isa", res);
        if (parsed instanceof Map<?, ?> m && Boolean.FALSE.equals(m.get("ok"))) {
            throw new DebugClientException(
                    "GET /api/shader-isa returned ok=false", res.statusCode(), res.body());
        }
        return parsed;
    }

    public Map<String, Object> exportRepro(String label, String mode)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", label == null || label.isBlank() ? "repro" : label);
        body.put("mode", mode == null || mode.isBlank() ? "SCRUBBED_CI" : mode);
        body.put("hiZMode", "SINGLE_FRAME_HIZ0");
        body.put("maxSections", 16);
        return postJsonObject("/api/capture/repro", body);
    }

    public Map<String, Object> rollback() throws IOException, InterruptedException {
        return postJsonObject("/api/automation/rollback", Map.of());
    }

    /** Single class hot-reload descriptor for {@code POST /api/agent/hot-reload}. */
    public record ClassReloadEntry(String className, Path classFile, byte[] bytecode) {
        public ClassReloadEntry {
            if (className == null || className.isBlank()) {
                throw new IllegalArgumentException("className must not be null or blank");
            }
            if (classFile == null && bytecode == null) {
                throw new IllegalArgumentException("Either classFile or bytecode must be provided");
            }
            if (classFile != null && bytecode != null) {
                throw new IllegalArgumentException(
                        "Provide either classFile or bytecode, not both");
            }
            bytecode = bytecode == null ? null : bytecode.clone();
        }

        public static ClassReloadEntry fromFile(String className, Path classFile) {
            return new ClassReloadEntry(
                    className, Objects.requireNonNull(classFile, "classFile"), null);
        }

        public static ClassReloadEntry fromBytes(String className, byte[] bytecode) {
            return new ClassReloadEntry(
                    className, null, Objects.requireNonNull(bytecode, "bytecode"));
        }

        @Override
        public byte[] bytecode() {
            return bytecode == null ? null : bytecode.clone();
        }
    }

    /** Queries JBR hot-reload capability status via {@code GET /api/agent/hot-reload}. */
    public Map<String, Object> hotReloadStatus() throws IOException, InterruptedException {
        return getJsonObject("/api/agent/hot-reload");
    }

    /**
     * Requests runtime class redefinition via {@code POST /api/agent/hot-reload}.
     *
     * <p>Returns the parsed response map on both HTTP {@code 200} (success) and HTTP {@code 409}
     * ({@code needsRestart: true}) so callers can inspect {@code restartReasons} without treating
     * restart advisories as transport errors; throws {@link DebugClientException} on {@code 400},
     * {@code 500}, {@code 503}, or malformed JSON.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> hotReloadClasses(List<ClassReloadEntry> entries)
            throws IOException, InterruptedException {
        Objects.requireNonNull(entries, "entries");
        List<Map<String, Object>> classes = new ArrayList<>(entries.size());
        for (ClassReloadEntry entry : entries) {
            Objects.requireNonNull(entry, "entry");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", entry.className());
            if (entry.classFile() != null) {
                item.put("classFile", entry.classFile().toAbsolutePath().toString());
            } else {
                item.put("bytecodeBase64", Base64.getEncoder().encodeToString(entry.bytecode()));
            }
            classes.add(item);
        }
        String payload = MiniJson.stringify(Map.of("classes", classes));
        HttpRequest req =
                HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/api/agent/hot-reload"))
                        .timeout(DEFAULT_REQUEST_TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
        HttpResponse<String> res =
                http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String body = res.body() == null ? "" : res.body();
        int code = res.statusCode();
        if (code != 200 && code != 409) {
            throw new DebugClientException(
                    "POST /api/agent/hot-reload failed with HTTP " + code, code, body);
        }
        Object parsed;
        try {
            parsed = MiniJson.parse(body);
        } catch (IllegalArgumentException ex) {
            throw new DebugClientException(
                    "POST /api/agent/hot-reload returned invalid JSON: " + ex.getMessage(),
                    code,
                    body);
        }
        if (!(parsed instanceof Map<?, ?> raw)) {
            throw new DebugClientException(
                    "POST /api/agent/hot-reload did not return a JSON object", code, body);
        }
        return (Map<String, Object>) raw;
    }

    @Override
    public void close() {
        http.close();
    }

    // --- Typed extractors ---

    public static String str(Map<String, Object> map, String key, String def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v instanceof String s ? s : def;
    }

    public static boolean bool(Map<String, Object> map, String key, boolean def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v instanceof Boolean b ? b : def;
    }

    public static int intVal(Map<String, Object> map, String key, int def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v instanceof Number n ? n.intValue() : def;
    }

    public static long longVal(Map<String, Object> map, String key, long def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v instanceof Number n ? n.longValue() : def;
    }

    public static double doubleVal(Map<String, Object> map, String key, double def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v instanceof Number n ? n.doubleValue() : def;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Map<String, Object> map, String key) {
        if (map == null) {
            return Map.of();
        }
        Object v = map.get(key);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    // --- HTTP transport ---

    private Map<String, Object> getJsonObject(String path)
            throws IOException, InterruptedException {
        HttpResponse<String> res = sendGet(path);
        return requireOkObject("GET " + path, res);
    }

    private Map<String, Object> postJsonObject(String path, Map<String, Object> body)
            throws IOException, InterruptedException {
        String payload = MiniJson.stringify(body);
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(DEFAULT_REQUEST_TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();
        HttpResponse<String> res =
                http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return requireOkObject("POST " + path, res);
    }

    private HttpResponse<String> sendGet(String path) throws IOException, InterruptedException {
        HttpRequest req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(DEFAULT_REQUEST_TIMEOUT)
                        .GET()
                        .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Object parseAndCheckStatus(String op, HttpResponse<String> res) {
        String body = res.body() == null ? "" : res.body();
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new DebugClientException(
                    op + " failed with HTTP " + res.statusCode(), res.statusCode(), body);
        }
        try {
            return MiniJson.parse(body);
        } catch (IllegalArgumentException ex) {
            throw new DebugClientException(
                    op + " returned invalid JSON: " + ex.getMessage(), res.statusCode(), body);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireOkObject(String op, HttpResponse<String> res) {
        Object parsed = parseAndCheckStatus(op, res);
        if (!(parsed instanceof Map<?, ?> raw)) {
            throw new DebugClientException(
                    op + " did not return a JSON object", res.statusCode(), res.body());
        }
        Map<String, Object> map = (Map<String, Object>) raw;
        if (Boolean.FALSE.equals(map.get("ok"))) {
            throw new DebugClientException(op + " reported ok=false", res.statusCode(), res.body());
        }
        return map;
    }

    /**
     * Minimal strict RFC 8259 JSON codec keeping {@code voxelc-debug-core} free of external JSON
     * deps.
     */
    private static final class MiniJson {
        private final String src;
        private int pos;

        private MiniJson(String src) {
            this.src = src;
        }

        static Object parse(String text) {
            if (text == null) {
                throw new IllegalArgumentException("JSON input must not be null");
            }
            MiniJson p = new MiniJson(text);
            Object val = p.parseValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException("Trailing JSON content at offset " + p.pos);
            }
            return val;
        }

        static String stringify(Object val) {
            if (val == null) {
                return "null";
            }
            if (val instanceof String s) {
                return quote(s);
            }
            if (val instanceof Boolean b) {
                return b.toString();
            }
            if (val instanceof Double d) {
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException("Non-finite JSON number: " + d);
                }
                return d.toString();
            }
            if (val instanceof Float f) {
                if (!Float.isFinite(f)) {
                    throw new IllegalArgumentException("Non-finite JSON number: " + f);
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
                    sb.append(quote(String.valueOf(e.getKey())))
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
            return quote(String.valueOf(val));
        }

        private static String quote(String s) {
            StringBuilder sb = new StringBuilder(s.length() + 2);
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\b' -> sb.append("\\b");
                    case '\f' -> sb.append("\\f");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            return sb.append('"').toString();
        }

        private Object parseValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            return switch (src.charAt(pos)) {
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
            pos++;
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
                    throw new IllegalArgumentException("Unterminated object");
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
            throw new IllegalArgumentException("Unterminated object");
        }

        private List<Object> parseArray() {
            pos++;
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
                    throw new IllegalArgumentException("Unterminated array");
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
            throw new IllegalArgumentException("Unterminated array");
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
                                    + " at offset "
                                    + (pos - 1));
                }
                if (c == '\\') {
                    sb.append(parseEscape());
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private char parseEscape() {
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Incomplete escape");
            }
            char esc = src.charAt(pos++);
            return switch (esc) {
                case '"', '\\', '/' -> esc;
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> parseUnicodeEscape();
                default -> throw new IllegalArgumentException("Invalid escape \\" + esc);
            };
        }

        private char parseUnicodeEscape() {
            if (pos + 4 > src.length()) {
                throw new IllegalArgumentException("Incomplete unicode escape at offset " + pos);
            }
            String hex = src.substring(pos, pos + 4);
            for (int i = 0; i < 4; i++) {
                if (Character.digit(hex.charAt(i), 16) < 0) {
                    throw new IllegalArgumentException("Invalid hex digit in \\u" + hex);
                }
            }
            pos += 4;
            return (char) Integer.parseInt(hex, 16);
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

            boolean isFloat = parseFraction() | parseExponent();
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
                double d = Double.parseDouble(tok);
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(
                            "JSON number out of finite double range: " + tok);
                }
                return d;
            }
        }

        private boolean parseFraction() {
            if (pos >= src.length() || src.charAt(pos) != '.') {
                return false;
            }
            pos++;
            int fracStart = pos;
            while (pos < src.length() && isDigit(src.charAt(pos))) {
                pos++;
            }
            if (pos == fracStart) {
                throw new IllegalArgumentException(
                        "Expected fractional digits after '.' at offset " + fracStart);
            }
            return true;
        }

        private boolean parseExponent() {
            if (pos >= src.length() || (src.charAt(pos) != 'e' && src.charAt(pos) != 'E')) {
                return false;
            }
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
            return true;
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
}
