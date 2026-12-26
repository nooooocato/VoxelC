package dev.voxelc.agent.inspector;

import static dev.voxelc.agent.inspector.automation.AutomationHttpRouter.sendJson;

import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP handler for {@code GET/POST /api/agent/hot-reload} backed by {@link ClassHotReloader}.
 *
 * <p>Enforces a route-scoped 256 KiB JSON payload cap, strict {@code application/json} media type,
 * and returns explicit HTTP {@code 409}/{@code 503} {@code needsRestart:true} contracts whenever
 * live redefinition cannot safely proceed.
 */
final class HotReloadHttpHandler {

    /** Route-scoped POST body cap for hot-reload requests (256 KiB). */
    static final int MAX_HOT_RELOAD_BODY_BYTES = 262_144;

    private HotReloadHttpHandler() {}

    static void handle(HttpExchange ex, String method, ClassHotReloader hotReloader)
            throws IOException {
        if ("GET".equals(method)) {
            handleGet(ex, hotReloader);
            return;
        }
        if (!"POST".equals(method)) {
            sendJson(ex, 405, errorJson("method_not_allowed", "Expected GET or POST"));
            return;
        }
        handlePost(ex, hotReloader);
    }

    private static void handleGet(HttpExchange ex, ClassHotReloader hotReloader)
            throws IOException {
        ClassHotReloader.CapabilityStatus st =
                hotReloader != null
                        ? hotReloader.capabilityStatus()
                        : new ClassHotReloader.CapabilityStatus(
                                false,
                                false,
                                ClassHotReloader.detectEnhancedRedefinitionFlag(),
                                0L);
        String json =
                "{\"ok\":true"
                        + ",\"agentAttached\":"
                        + st.agentAttached()
                        + ",\"redefineSupported\":"
                        + st.redefineSupported()
                        + ",\"enhancedRedefinitionFlag\":"
                        + st.enhancedRedefinitionFlag()
                        + ",\"reloadCount\":"
                        + st.reloadCount()
                        + "}";
        sendJson(ex, 200, json);
    }

    private static void handlePost(HttpExchange ex, ClassHotReloader hotReloader)
            throws IOException {
        String ct = ex.getRequestHeaders().getFirst("Content-Type");
        if (ct == null || !ct.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            sendJson(
                    ex,
                    415,
                    errorJson("unsupported_media_type", "Content-Type must be application/json"));
            return;
        }
        byte[] rawBytes = ex.getRequestBody().readNBytes(MAX_HOT_RELOAD_BODY_BYTES + 1);
        if (rawBytes.length > MAX_HOT_RELOAD_BODY_BYTES) {
            sendJson(
                    ex,
                    413,
                    errorJson(
                            "payload_too_large",
                            "Body exceeds " + MAX_HOT_RELOAD_BODY_BYTES + " bytes"));
            return;
        }

        if (hotReloader == null || !hotReloader.capabilityStatus().redefineSupported()) {
            boolean flag =
                    hotReloader != null
                            ? hotReloader.capabilityStatus().enhancedRedefinitionFlag()
                            : ClassHotReloader.detectEnhancedRedefinitionFlag();
            ClassHotReloader.ReloadResult unavailable =
                    new ClassHotReloader.ReloadResult(
                            false,
                            true,
                            0,
                            List.of(),
                            List.of(),
                            List.of("redefine_not_supported"),
                            "Class redefinition is not available on this JVM",
                            0L,
                            flag);
            sendJson(ex, 503, serializeResult(unavailable));
            return;
        }

        String body = new String(rawBytes, StandardCharsets.UTF_8);
        List<ClassHotReloader.RedefineEntry> entries;
        try {
            entries = parseEntries(body);
        } catch (IllegalArgumentException exParse) {
            sendJson(ex, 400, errorJson("bad_request", exParse.getMessage()));
            return;
        }

        ClassHotReloader.ReloadResult result;
        try {
            result = hotReloader.redefine(entries);
        } catch (IllegalArgumentException exVal) {
            sendJson(ex, 400, errorJson("bad_request", exVal.getMessage()));
            return;
        }

        int status = result.ok() ? 200 : (result.needsRestart() ? 409 : 500);
        sendJson(ex, status, serializeResult(result));
    }

    @SuppressWarnings("unchecked")
    private static List<ClassHotReloader.RedefineEntry> parseEntries(String json) {
        Object parsed = StrictJsonParser.parse(json);
        if (!(parsed instanceof Map<?, ?> root)) {
            throw new IllegalArgumentException("Expected JSON object body");
        }
        Object rawClasses = root.get("classes");
        if (!(rawClasses instanceof List<?> list)) {
            throw new IllegalArgumentException("Missing or non-array 'classes' field");
        }
        List<ClassHotReloader.RedefineEntry> entries = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> objRaw)) {
                throw new IllegalArgumentException("classes[" + i + "] must be a JSON object");
            }
            Map<String, Object> obj = (Map<String, Object>) objRaw;
            String className = requireString(obj, "className", "classes[" + i + "].className");
            Object b64Obj = obj.get("bytecodeBase64");
            Object fileObj = obj.get("classFile");
            if (b64Obj != null && fileObj != null) {
                throw new IllegalArgumentException(
                        "classes[" + i + "] must not set both bytecodeBase64 and classFile");
            }
            if (b64Obj != null) {
                if (!(b64Obj instanceof String b64) || b64.isBlank()) {
                    throw new IllegalArgumentException(
                            "classes[" + i + "].bytecodeBase64 must be a non-blank string");
                }
                byte[] decoded;
                try {
                    decoded = Base64.getDecoder().decode(b64);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException(
                            "Invalid base64 in classes[" + i + "]: " + ex.getMessage(), ex);
                }
                entries.add(ClassHotReloader.RedefineEntry.fromBytes(className, decoded));
            } else if (fileObj != null) {
                if (!(fileObj instanceof String filePath) || filePath.isBlank()) {
                    throw new IllegalArgumentException(
                            "classes[" + i + "].classFile must be a non-blank string");
                }
                Path path;
                try {
                    path = Path.of(filePath);
                } catch (InvalidPathException ex) {
                    throw new IllegalArgumentException(
                            "Invalid classFile path in classes[" + i + "]: " + ex.getMessage(), ex);
                }
                entries.add(ClassHotReloader.RedefineEntry.fromFile(className, path));
            } else {
                throw new IllegalArgumentException(
                        "classes[" + i + "] must provide bytecodeBase64 or classFile");
            }
        }
        return entries;
    }

    private static String requireString(Map<String, Object> obj, String key, String label) {
        Object val = obj.get(key);
        if (!(val instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Missing or invalid string field: " + label);
        }
        return s;
    }

    private static String serializeResult(ClassHotReloader.ReloadResult r) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"ok\":")
                .append(r.ok())
                .append(",\"needsRestart\":")
                .append(r.needsRestart())
                .append(",\"redefinedCount\":")
                .append(r.redefinedCount())
                .append(",\"redefined\":");
        appendStringArray(sb, r.redefined());
        sb.append(",\"notLoaded\":");
        appendStringArray(sb, r.notLoaded());
        sb.append(",\"restartReasons\":");
        appendStringArray(sb, r.restartReasons());
        sb.append(",\"durationMs\":")
                .append(r.durationMs())
                .append(",\"enhancedRedefinitionFlag\":")
                .append(r.enhancedRedefinitionFlag());
        if (r.error() != null) {
            sb.append(",\"error\":\"")
                    .append(MetricsJsonSerializer.escapeJson(r.error()))
                    .append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendStringArray(StringBuilder sb, List<String> items) {
        sb.append('[');
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(MetricsJsonSerializer.escapeJson(items.get(i))).append('"');
        }
        sb.append(']');
    }

    private static String errorJson(String code, String message) {
        return "{\"ok\":false,\"error\":\""
                + MetricsJsonSerializer.escapeJson(code)
                + "\",\"message\":\""
                + MetricsJsonSerializer.escapeJson(message == null ? "" : message)
                + "\"}";
    }

    /**
     * Minimal zero-dependency RFC 8259 JSON parser for hot-reload payloads inside {@code
     * voxelc-agent}.
     */
    private static final class StrictJsonParser {
        private static final int MAX_DEPTH = 32;
        private final String src;
        private int pos;
        private int depth;

        private StrictJsonParser(String src) {
            this.src = src;
        }

        static Object parse(String text) {
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("Empty JSON body");
            }
            StrictJsonParser p = new StrictJsonParser(text);
            Object val = p.parseValue();
            p.skipWs();
            if (p.pos != p.src.length()) {
                throw new IllegalArgumentException(
                        "Unexpected trailing JSON content at index " + p.pos);
            }
            return val;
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
                case 't' -> consumeLiteral("true", Boolean.TRUE);
                case 'f' -> consumeLiteral("false", Boolean.FALSE);
                case 'n' -> consumeLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++;
                skipWs();
                Map<String, Object> map = new LinkedHashMap<>();
                if (peek('}')) {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWs();
                    if (!peek('"')) {
                        throw new IllegalArgumentException(
                                "Expected object key string at index " + pos);
                    }
                    String key = parseString();
                    if (map.containsKey(key)) {
                        throw new IllegalArgumentException("Duplicate JSON key: " + key);
                    }
                    skipWs();
                    expect(':');
                    map.put(key, parseValue());
                    skipWs();
                    if (peek(',')) {
                        pos++;
                    } else if (peek('}')) {
                        pos++;
                        return map;
                    } else {
                        throw new IllegalArgumentException("Expected ',' or '}' at index " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        private List<Object> parseArray() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++;
                skipWs();
                List<Object> list = new ArrayList<>();
                if (peek(']')) {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWs();
                    if (peek(',')) {
                        pos++;
                    } else if (peek(']')) {
                        pos++;
                        return list;
                    } else {
                        throw new IllegalArgumentException("Expected ',' or ']' at index " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control char in JSON string");
                }
                if (c == '\\') {
                    sb.append(parseEscape());
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private char parseEscape() {
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Truncated escape sequence");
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
                default -> throw new IllegalArgumentException("Invalid JSON escape: \\" + esc);
            };
        }

        private char parseUnicodeEscape() {
            if (pos + 4 > src.length()) {
                throw new IllegalArgumentException("Truncated unicode escape");
            }
            int code = 0;
            for (int i = 0; i < 4; i++) {
                int d = Character.digit(src.charAt(pos++), 16);
                if (d < 0) {
                    throw new IllegalArgumentException("Invalid hex digit in unicode escape");
                }
                code = (code << 4) | d;
            }
            return (char) code;
        }

        private Number parseNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            if (pos >= src.length()) {
                throw new IllegalArgumentException("Invalid JSON number at index " + start);
            }
            if (src.charAt(pos) == '0') {
                pos++;
            } else if (src.charAt(pos) >= '1' && src.charAt(pos) <= '9') {
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            } else {
                throw new IllegalArgumentException("Invalid JSON token at index " + start);
            }
            boolean fracOrExp = false;
            if (peek('.')) {
                fracOrExp = true;
                pos++;
                int fracStart = pos;
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == fracStart) {
                    throw new IllegalArgumentException("Missing fraction digits in JSON number");
                }
            }
            if (peek('e') || peek('E')) {
                fracOrExp = true;
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                int expStart = pos;
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
                if (pos == expStart) {
                    throw new IllegalArgumentException("Missing exponent digits in JSON number");
                }
            }
            String token = src.substring(start, pos);
            if (!fracOrExp) {
                try {
                    return Long.parseLong(token);
                } catch (NumberFormatException _) {
                    // Fall through to double
                }
            }
            double val = Double.parseDouble(token);
            if (!Double.isFinite(val)) {
                throw new IllegalArgumentException("Non-finite JSON number: " + token);
            }
            return val;
        }

        private Object consumeLiteral(String lit, Object value) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Unexpected JSON literal at index " + pos);
            }
            pos += lit.length();
            return value;
        }

        private void expect(char c) {
            if (pos >= src.length() || src.charAt(pos) != c) {
                throw new IllegalArgumentException("Expected '" + c + "' at index " + pos);
            }
            pos++;
        }

        private boolean peek(char c) {
            return pos < src.length() && src.charAt(pos) == c;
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
