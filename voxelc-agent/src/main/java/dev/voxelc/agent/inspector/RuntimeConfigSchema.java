package dev.voxelc.agent.inspector;

import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.api.ControlHostBridge;
import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.LodPreset;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * ConfigKey-driven flat-JSON parser, validator, and serializer for {@code /api/config} and {@code
 * /api/actions}. All keys, defaults, bounds, and startup-only flags derive directly from {@link
 * ConfigKey#values()}; {@code POST /api/config} patches target strictly {@link
 * ConfigKey#LAYER_SESSION}.
 */
public final class RuntimeConfigSchema {

    /** Validation error mapped to HTTP {@code 400 Bad Request}. */
    public static final class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    /**
     * Mutable runtime configuration keys accepted by {@code POST /api/config} ({@code SESSION}
     * layer).
     */
    public static final Set<String> MUTABLE_KEYS = keysMatching(true);

    /**
     * Startup-only keys excluded from {@code resetDefaults} and runtime {@code SESSION} mutation.
     */
    public static final Set<String> STARTUP_ONLY_KEYS = keysMatching(false);

    /** Supported action names for {@code POST /api/actions}. */
    public static final Set<String> VALID_ACTIONS =
            Set.of("reloadShaders", "rebuildSections", "resetDefaults");

    private RuntimeConfigSchema() {}

    private static Set<String> keysMatching(boolean mutable) {
        Set<String> out = new LinkedHashSet<>();
        for (ConfigKey k : ConfigKey.values()) {
            if (k.isSessionMutable() == mutable) {
                out.add(k.apiKey());
            }
        }
        return Set.copyOf(out);
    }

    /**
     * Parses and atomically validates a flat JSON config patch into a sparse {@code SESSION} {@link
     * ConfigTable}.
     */
    public static ConfigTable validateConfigPatch(String json) {
        if (json == null) {
            throw new ValidationException("JSON body must not be null");
        }
        ConfigTable patch = ConfigTable.emptyLayer();
        new FlatJsonScanner(json)
                .parseObject((name, tokenKind, strVal, numVal, boolVal) -> {
                    ConfigKey key = ConfigKey.byApiKey(name);
                    if (key == null) {
                        throw new ValidationException("Unknown config key: '" + name + "'");
                    }
                    if (key.isStartupOnly()) {
                        throw new ValidationException("Key '" + name + "' is startup-only");
                    }
                    int bits = parseKeyBits(key, tokenKind, strVal, numVal, boolVal);
                    try {
                        patch.setRawBits(key, bits, ConfigKey.LAYER_SESSION);
                    } catch (IllegalArgumentException ex) {
                        throw new ValidationException(ex.getMessage());
                    }
                });
        return patch;
    }

    /** Parses and validates a {@code POST /api/actions} request body. */
    public static String validateActionRequest(String json) {
        if (json == null) {
            throw new ValidationException("JSON body must not be null");
        }
        String[] found = new String[1];
        int[] count = new int[1];
        new FlatJsonScanner(json)
                .parseObject((name, tokenKind, strVal, _, _) -> {
                    count[0]++;
                    if (!"action".equals(name)
                            || tokenKind != 0
                            || !VALID_ACTIONS.contains(strVal)) {
                        throw new ValidationException("Unsupported action: " + strVal);
                    }
                    found[0] = strVal;
                });
        if (count[0] != 1 || found[0] == null) {
            throw new ValidationException("Expected flat JSON object with single 'action' key");
        }
        return found[0];
    }

    /** Serializes the {@code GET /api/config} response directly from {@link ConfigKey#values()}. */
    public static String serializeConfigResponse(ControlHostBridge bridge) {
        int[] values = bridge.configRawBits();
        int[] defaults = bridge.configDefaultBits();
        long clampedMask = bridge.configClampedMask();
        boolean hasValues = values != null && values.length >= ConfigKey.COUNT;
        boolean hasDefaults = defaults != null && defaults.length >= ConfigKey.COUNT;

        StringBuilder sb = new StringBuilder(1536);
        sb.append("{\"values\":{");
        if (hasValues) {
            appendRawTable(sb, values);
        }
        sb.append("},\"defaults\":{");
        if (hasDefaults) {
            appendRawTable(sb, defaults);
        } else {
            appendDefaultTable(sb);
        }
        sb.append("},\"bounds\":{");
        boolean firstBound = true;
        for (ConfigKey key : ConfigKey.values()) {
            if (key.kind() == ConfigKey.Kind.INT || key.kind() == ConfigKey.Kind.FLOAT) {
                if (!firstBound) {
                    sb.append(',');
                }
                firstBound = false;
                sb.append('"').append(key.apiKey()).append("\":{");
                if (key.kind() == ConfigKey.Kind.INT) {
                    sb.append("\"min\":")
                            .append(key.minBits())
                            .append(",\"max\":")
                            .append(key.maxBits());
                } else {
                    sb.append(key.minExclusive() ? "\"minExclusive\":" : "\"min\":")
                            .append(
                                    MetricsJsonSerializer.formatFloat(
                                            Float.intBitsToFloat(key.minBits())))
                            .append(",\"max\":")
                            .append(
                                    MetricsJsonSerializer.formatFloat(
                                            Float.intBitsToFloat(key.maxBits())));
                }
                if (key.isStartupOnly()) {
                    sb.append(",\"startupOnly\":true");
                }
                sb.append('}');
            }
        }
        sb.append("},\"clampedMask\":").append(clampedMask).append(",\"lodPresets\":[");
        LodPreset[] presets = LodPreset.values();
        for (int i = 0; i < presets.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(presets[i].name()).append('"');
        }
        sb.append("],\"viewModes\":[");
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

    private static void appendRawTable(StringBuilder sb, int[] bits) {
        ConfigKey[] keys = ConfigKey.values();
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendKeyVal(sb, keys[i], bits[i]);
        }
    }

    private static void appendDefaultTable(StringBuilder sb) {
        ConfigKey[] keys = ConfigKey.values();
        for (int i = 0; i < keys.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendKeyVal(sb, keys[i], keys[i].defaultBits());
        }
    }

    private static void appendKeyVal(StringBuilder sb, ConfigKey key, int rawBits) {
        sb.append('"').append(key.apiKey()).append("\":");
        switch (key.kind()) {
            case INT -> sb.append(rawBits);
            case FLOAT ->
                    sb.append(MetricsJsonSerializer.formatFloat(Float.intBitsToFloat(rawBits)));
            case BOOL -> sb.append(rawBits != 0);
            case ENUM -> {
                DebugViewMode[] modes = DebugViewMode.values();
                int idx = Math.clamp(rawBits, 0, modes.length - 1);
                sb.append('"').append(modes[idx].name()).append('"');
            }
        }
    }

    private static int parseKeyBits(
            ConfigKey key, int tokenKind, String strVal, Number numVal, boolean boolVal) {
        return switch (key.kind()) {
            case ENUM -> {
                if (tokenKind != 0) {
                    throw new ValidationException(key.apiKey() + " must be a string");
                }
                yield DebugViewMode.fromNameIgnoreCase(strVal)
                        .orElseThrow(() -> new ValidationException("Invalid viewMode: " + strVal))
                        .ordinal();
            }
            case BOOL -> {
                if (tokenKind != 3) {
                    throw new ValidationException(key.apiKey() + " must be a boolean");
                }
                yield boolVal ? 1 : 0;
            }
            case INT -> {
                if (tokenKind != 1) {
                    throw new ValidationException(key.apiKey() + " must be an integer");
                }
                long v = numVal.longValue();
                if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                    throw new ValidationException(key.apiKey() + " out of 32-bit int range: " + v);
                }
                yield (int) v;
            }
            case FLOAT -> {
                if (tokenKind != 1 && tokenKind != 2) {
                    throw new ValidationException(key.apiKey() + " must be a number");
                }
                float f = numVal.floatValue();
                if (!Float.isFinite(f)) {
                    throw new ValidationException(key.apiKey() + " must be finite");
                }
                yield Float.floatToRawIntBits(f);
            }
        };
    }

    @FunctionalInterface
    private interface EntryConsumer {
        /** tokenKind: 0=STRING, 1=INT, 2=FLOAT, 3=BOOL. */
        void accept(String key, int tokenKind, String strVal, Number numVal, boolean boolVal);
    }

    private static final class FlatJsonScanner {
        private final String s;
        private int pos;

        FlatJsonScanner(String s) {
            this.s = s;
        }

        void parseObject(EntryConsumer consumer) {
            skipWs();
            expect('{');
            Set<String> seen = new LinkedHashSet<>();
            skipWs();
            if (peek('}')) {
                pos++;
                skipWs();
                ensureEof();
                return;
            }
            while (true) {
                skipWs();
                String key = readString();
                if (!seen.add(key)) {
                    throw new ValidationException("Duplicate JSON key: '" + key + "'");
                }
                skipWs();
                expect(':');
                skipWs();
                readPrimitive(key, consumer);
                skipWs();
                if (peek('}')) {
                    pos++;
                    break;
                }
                expect(',');
            }
            skipWs();
            ensureEof();
        }

        private void readPrimitive(String key, EntryConsumer consumer) {
            if (pos >= s.length()) {
                throw new ValidationException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            if (c == '{' || c == '[') {
                throw new ValidationException("Nested objects and arrays are forbidden");
            }
            if (c == '"') {
                consumer.accept(key, 0, readString(), null, false);
                return;
            }
            if (s.startsWith("true", pos)) {
                pos += 4;
                consumer.accept(key, 3, null, null, true);
                return;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                consumer.accept(key, 3, null, null, false);
                return;
            }
            if (s.startsWith("null", pos)) {
                throw new ValidationException("Null JSON values are forbidden");
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                int start = pos;
                boolean flt = false;
                if (s.charAt(pos) == '-') {
                    pos++;
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
                if (pos < s.length() && s.charAt(pos) == '.') {
                    flt = true;
                    pos++;
                    while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                        pos++;
                    }
                }
                if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                    flt = true;
                    pos++;
                    if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                        pos++;
                    }
                    while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                        pos++;
                    }
                }
                String tok = s.substring(start, pos);
                try {
                    if (flt) {
                        consumer.accept(key, 2, null, Double.valueOf(tok), false);
                    } else {
                        consumer.accept(key, 1, null, Long.valueOf(tok), false);
                    }
                } catch (NumberFormatException _) {
                    throw new ValidationException("Invalid JSON number: " + tok);
                }
                return;
            }
            throw new ValidationException("Unexpected token at index " + pos);
        }

        private String readString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new ValidationException("Unterminated escape");
                    }
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"', '\\', '/' -> out.append(e);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        default -> throw new ValidationException("Unsupported escape: \\" + e);
                    }
                } else if (c < 0x20) {
                    throw new ValidationException("Control character in JSON string");
                } else {
                    out.append(c);
                }
            }
            throw new ValidationException("Unterminated JSON string");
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
