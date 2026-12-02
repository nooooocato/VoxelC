package dev.voxelc.agent.inspector;

import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Flat-JSON parser, validator, and metadata schema for {@code /api/config} and {@code /api/actions}
 * matching Spec Section 3.6.
 */
public final class RuntimeConfigSchema {

    /** Validation error mapped to HTTP {@code 400 Bad Request}. */
    public static final class ValidationException extends RuntimeException {
        /** @param message validation failure description. */
        public ValidationException(String message) {
            super(message);
        }
    }

    /** Mutable runtime configuration keys accepted by {@code POST /api/config}. */
    public static final Set<String> MUTABLE_KEYS = Set.of(
            "viewMode",
            "twoPhaseHiZEnabled",
            "suppressVanillaFullBlocks",
            "detailedF3Mode",
            "maxFrustumDistance",
            "outOfFrustumRetentionDistance",
            "maxUploadsPerFrame",
            "maxSetupQuads",
            "nearEpsilon",
            "bobMargin",
            ControlHostBridge.KEY_CUTOUT_LOD_ENABLED,
            ControlHostBridge.KEY_CUTOUT_LOD_SHELL1_MAX_DIST,
            ControlHostBridge.KEY_CUTOUT_LOD_SHELL2_MAX_DIST,
            ControlHostBridge.KEY_CUTOUT_LOD_SHELL3_MAX_DIST,
            ControlHostBridge.KEY_CUTOUT_LOD_CLUTTER_MAX_DIST,
            ControlHostBridge.KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS,
            ControlHostBridge.KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS
    );

    /** Startup-only keys excluded from {@code resetDefaults} and runtime mutation. */
    public static final Set<String> STARTUP_ONLY_KEYS = Set.of(
            "quadArenaCapacitySlots",
            "maxResidentSections"
    );

    /** Supported action names for {@code POST /api/actions}. */
    public static final Set<String> VALID_ACTIONS = Set.of(
            "reloadShaders",
            "rebuildSections",
            "resetDefaults"
    );

    private static final int MAX_SETUP_QUADS = 4_194_304;
    private static final int MAX_RESIDENT_SECTIONS = 16_384;

    private RuntimeConfigSchema() {
    }

    /** @return immutable default values map per Spec Section 3.6. */
    public static Map<String, Object> defaultValues() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("viewMode", DebugViewMode.SHADED.name());
        map.put("twoPhaseHiZEnabled", true);
        map.put("suppressVanillaFullBlocks", false);
        map.put("detailedF3Mode", false);
        map.put("maxFrustumDistance", 32);
        map.put("outOfFrustumRetentionDistance", 16);
        map.put("maxUploadsPerFrame", 16);
        map.put("maxSetupQuads", 2_097_152);
        map.put("nearEpsilon", 0.05f);
        map.put("bobMargin", 0.15f);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_ENABLED, ControlHostBridge.DEFAULT_CUTOUT_LOD_ENABLED);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_SHELL1_MAX_DIST, ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL1_MAX_DIST);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_SHELL2_MAX_DIST, ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL2_MAX_DIST);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_SHELL3_MAX_DIST, ControlHostBridge.DEFAULT_CUTOUT_LOD_SHELL3_MAX_DIST);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_CLUTTER_MAX_DIST, ControlHostBridge.DEFAULT_CUTOUT_LOD_CLUTTER_MAX_DIST);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS,
                ControlHostBridge.DEFAULT_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS);
        map.put(ControlHostBridge.KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS,
                ControlHostBridge.DEFAULT_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS);
        map.put("quadArenaCapacitySlots", 4_194_304);
        map.put("maxResidentSections", MAX_RESIDENT_SECTIONS);
        return Map.copyOf(map);
    }

    /**
     * Parses and atomically validates a flat JSON config patch for {@code POST /api/config}.
     *
     * @param json raw UTF-8 JSON body
     * @return validated key-value patch
     * @throws ValidationException on malformed, nested, null, duplicate, unknown, or out-of-bounds input
     */
    public static Map<String, Object> validateConfigPatch(String json) {
        Map<String, Object> raw = parseFlatJsonObject(json);
        Map<String, Object> validated = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (STARTUP_ONLY_KEYS.contains(key)) {
                throw new ValidationException("Key '" + key + "' is startup-only");
            }
            if (!MUTABLE_KEYS.contains(key)) {
                throw new ValidationException("Unknown config key: '" + key + "'");
            }
            validated.put(key, validateValue(key, val));
        }
        return validated;
    }

    /**
     * Parses and validates a {@code POST /api/actions} request body.
     *
     * @param json raw UTF-8 JSON body
     * @return validated action name
     * @throws ValidationException if malformed or unknown action
     */
    public static String validateActionRequest(String json) {
        Map<String, Object> raw = parseFlatJsonObject(json);
        if (raw.size() != 1 || !raw.containsKey("action")) {
            throw new ValidationException("Expected flat JSON object with single 'action' key");
        }
        if (!(raw.get("action") instanceof String action) || !VALID_ACTIONS.contains(action)) {
            throw new ValidationException("Unsupported action: " + raw.get("action"));
        }
        return action;
    }

    private static Object validateValue(String key, Object val) {
        return switch (key) {
            case "viewMode" -> {
                if (!(val instanceof String s)) {
                    throw new ValidationException("viewMode must be a string");
                }
                yield DebugViewMode.fromNameIgnoreCase(s)
                        .orElseThrow(() -> new ValidationException("Invalid viewMode: " + s));
            }
            case "twoPhaseHiZEnabled", "suppressVanillaFullBlocks", "detailedF3Mode",
                    ControlHostBridge.KEY_CUTOUT_LOD_ENABLED -> {
                if (!(val instanceof Boolean b)) {
                    throw new ValidationException(key + " must be a boolean");
                }
                yield b;
            }
            case ControlHostBridge.KEY_CUTOUT_LOD_SHELL1_MAX_DIST,
                    ControlHostBridge.KEY_CUTOUT_LOD_SHELL2_MAX_DIST,
                    ControlHostBridge.KEY_CUTOUT_LOD_SHELL3_MAX_DIST,
                    ControlHostBridge.KEY_CUTOUT_LOD_CLUTTER_MAX_DIST,
                    ControlHostBridge.KEY_CUTOUT_LOD_OPAQUE_PROMO_MAX_PIXELS,
                    ControlHostBridge.KEY_CUTOUT_LOD_OVERLAY_CULL_MAX_PIXELS ->
                    requireIntRange(key, val, 0, ControlHostBridge.CUTOUT_LOD_PARAM_MAX);
            case "maxFrustumDistance" -> requireIntRange(key, val, 2, 256);
            case "outOfFrustumRetentionDistance" -> requireIntRange(key, val, 0, 256);
            case "maxUploadsPerFrame" -> requireIntRange(key, val, 1, 256);
            case "maxSetupQuads" -> requireIntRange(key, val, 1, MAX_SETUP_QUADS);
            case "nearEpsilon" -> {
                float f = requireFloat(key, val);
                if (f <= 0.001f || f > 1.0f) {
                    throw new ValidationException("nearEpsilon must be in (0.001, 1.0], got " + f);
                }
                yield f;
            }
            case "bobMargin" -> {
                float f = requireFloat(key, val);
                if (f < 0.0f || f > 1.0f) {
                    throw new ValidationException("bobMargin must be in [0.0, 1.0], got " + f);
                }
                yield f;
            }
            default -> throw new ValidationException("Unknown config key: " + key);
        };
    }

    private static int requireIntRange(String key, Object val, int min, int max) {
        if (!(val instanceof Number n) || val instanceof Double) {
            throw new ValidationException(key + " must be an integer");
        }
        long l = n.longValue();
        if (l < min || l > max) {
            throw new ValidationException(key + " must be in [" + min + ", " + max + "], got " + l);
        }
        return (int) l;
    }

    private static float requireFloat(String key, Object val) {
        if (!(val instanceof Number n)) {
            throw new ValidationException(key + " must be a number");
        }
        float f = n.floatValue();
        if (!Float.isFinite(f)) {
            throw new ValidationException(key + " must be finite");
        }
        return f;
    }

    /**
     * Serializes the {@code GET /api/config} response containing values, defaults, bounds, and viewModes.
     *
     * @param bridge control host bridge
     * @return JSON response string
     */
    public static String serializeConfigResponse(ControlHostBridge bridge) {
        Map<String, Object> values = bridge.configValues();
        Map<String, Object> defaults = bridge.configDefaults().isEmpty() ? defaultValues() : bridge.configDefaults();
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\"values\":");
        appendFlatMap(sb, values);
        sb.append(",\"defaults\":");
        appendFlatMap(sb, defaults);
        sb.append(",\"bounds\":{")
                .append("\"maxFrustumDistance\":{\"min\":2,\"max\":256},")
                .append("\"outOfFrustumRetentionDistance\":{\"min\":0,\"max\":256},")
                .append("\"maxUploadsPerFrame\":{\"min\":1,\"max\":256},")
                .append("\"maxSetupQuads\":{\"min\":1,\"max\":4194304},")
                .append("\"nearEpsilon\":{\"minExclusive\":0.001,\"max\":1.0},")
                .append("\"bobMargin\":{\"min\":0.0,\"max\":1.0},")
                .append("\"cutoutLodShell1MaxDist\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"cutoutLodShell2MaxDist\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"cutoutLodShell3MaxDist\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"cutoutLodClutterMaxDist\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"cutoutLodOpaquePromoMaxPixels\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"cutoutLodOverlayCullMaxPixels\":{\"min\":0,\"max\":")
                .append(ControlHostBridge.CUTOUT_LOD_PARAM_MAX).append("},")
                .append("\"quadArenaCapacitySlots\":{\"min\":1,\"startupOnly\":true},")
                .append("\"maxResidentSections\":{\"min\":1,\"max\":16384,\"startupOnly\":true}")
                .append("},\"viewModes\":[");
        DebugViewMode[] modes = DebugViewMode.values();
        for (int i = 0; i < modes.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(modes[i].name()).append('"');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static void appendFlatMap(StringBuilder sb, Map<String, Object> map) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append('"').append(MetricsJsonSerializer.escapeJson(e.getKey())).append("\":");
            Object v = e.getValue();
            if (v instanceof String s) {
                sb.append('"').append(MetricsJsonSerializer.escapeJson(s)).append('"');
            } else if (v instanceof DebugViewMode m) {
                sb.append('"').append(m.name()).append('"');
            } else if (v instanceof Boolean b) {
                sb.append(b);
            } else if (v instanceof Integer || v instanceof Long) {
                sb.append(v);
            } else if (v instanceof Number n) {
                sb.append(MetricsJsonSerializer.formatFloat(n.doubleValue()));
            } else {
                sb.append("null");
            }
        }
        sb.append('}');
    }

    /**
     * Strict flat JSON object parser rejecting nested objects, arrays, nulls, and duplicate keys.
     *
     * @param json raw JSON text
     * @return parsed key-primitive map
     */
    static Map<String, Object> parseFlatJsonObject(String json) {
        if (json == null) {
            throw new ValidationException("JSON body must not be null");
        }
        FlatJsonParser parser = new FlatJsonParser(json);
        return parser.parseObject();
    }

    private static final class FlatJsonParser {
        private final String s;
        private int pos;

        FlatJsonParser(String s) {
            this.s = s;
        }

        Map<String, Object> parseObject() {
            skipWs();
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                skipWs();
                ensureEof();
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                if (map.containsKey(key)) {
                    throw new ValidationException("Duplicate JSON key: '" + key + "'");
                }
                skipWs();
                expect(':');
                skipWs();
                Object value = parsePrimitive();
                map.put(key, value);
                skipWs();
                if (peek('}')) {
                    pos++;
                    break;
                }
                expect(',');
            }
            skipWs();
            ensureEof();
            return map;
        }

        private Object parsePrimitive() {
            if (pos >= s.length()) {
                throw new ValidationException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{' || c == '[') {
                throw new ValidationException("Nested objects and arrays are forbidden");
            }
            if (c == '"') {
                return parseString();
            }
            if (s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (s.startsWith("null", pos)) {
                throw new ValidationException("Null JSON values are forbidden");
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            throw new ValidationException("Unexpected token at index " + pos);
        }

        private String parseString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new ValidationException("Unterminated escape sequence");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        default -> throw new ValidationException("Unsupported escape: \\" + esc);
                    }
                } else if (c < 0x20) {
                    throw new ValidationException("Control character in JSON string");
                } else {
                    out.append(c);
                }
            }
            throw new ValidationException("Unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            boolean isFloat = false;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            String token = s.substring(start, pos);
            try {
                if (isFloat) {
                    return Double.valueOf(Double.parseDouble(token));
                }
                return Long.valueOf(Long.parseLong(token));
            } catch (NumberFormatException ex) {
                throw new ValidationException("Invalid JSON number: " + token);
            }
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char expected) {
            return pos < s.length() && s.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new ValidationException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }

        private void ensureEof() {
            if (pos != s.length()) {
                throw new ValidationException("Trailing content at index " + pos);
            }
        }
    }
}
