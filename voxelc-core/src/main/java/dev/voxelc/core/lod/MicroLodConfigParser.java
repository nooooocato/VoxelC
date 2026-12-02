package dev.voxelc.core.lod;

import dev.voxelc.core.layout.LodProfileLayout;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Zero-dependency JSON parser for two-tier Micro-LOD configuration overlays
 * ({@code assets/voxelc/lod_profiles/*.json} and {@code config/voxelc_micro_lod.json}).
 */
public final class MicroLodConfigParser {

    private MicroLodConfigParser() {
    }

    /**
     * Parses a JSON object string into a sparse {@link MicroLodConfig.Overlay}.
     *
     * @param json JSON text
     * @return parsed overlay
     * @throws IllegalArgumentException if JSON syntax or root type is invalid
     */
    public static MicroLodConfig.Overlay parseOverlay(String json) {
        if (json == null || json.isBlank()) {
            return MicroLodConfig.Overlay.EMPTY;
        }
        Object root = new Cursor(json).parseRoot();
        if (!(root instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Micro-LOD config root must be a JSON object");
        }
        Set<String> disabled = parseStringSet(map.get("disabledBlocks"));
        Map<String, String> overrides = parseStringMap(map.get("blockOverrides"));
        Map<String, MicroLodProfile.Patch> patches = new LinkedHashMap<>();
        if (map.get("profiles") instanceof Map<?, ?> profMap) {
            for (Map.Entry<?, ?> entry : profMap.entrySet()) {
                if (entry.getKey() instanceof String name && entry.getValue() instanceof Map<?, ?> obj) {
                    patches.put(name, parseProfilePatch(obj));
                }
            }
        }
        return new MicroLodConfig.Overlay(patches, disabled, overrides);
    }

    private static MicroLodProfile.Patch parseProfilePatch(Map<?, ?> obj) {
        return new MicroLodProfile.Patch(
                optInt(obj, "id"),
                optBool(obj, "enabled"),
                optActionFlags(obj.get("actions")),
                optInt(obj, "stage1Dist"),
                optInt(obj, "stage2Dist"),
                optInt(obj, "stage3Dist"),
                optInt(obj, "farCullDist"),
                optInt(obj, "solidifyDist"),
                optInt(obj, "subpixelMaxPx"),
                optInt(obj, "ditherHalfBand"),
                optInt(obj, "chainLod1Dist"),
                optInt(obj, "chainLod2Dist"),
                optInt(obj, "chainFarDist"),
                optPlaneCollapseMode(obj.get("planeCollapseMode")),
                parseStringSet(obj.get("excludeBlocks"))
        );
    }

    private static Integer optActionFlags(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        int flags = 0;
        for (Object item : list) {
            if (item instanceof String s) {
                flags |= switch (s) {
                    case "shell_cull" -> LodProfileLayout.ACTION_SHELL_CULL;
                    case "plane_collapse" -> LodProfileLayout.ACTION_PLANE_COLLAPSE;
                    case "chain_stretch" -> LodProfileLayout.ACTION_CHAIN_STRETCH;
                    case "solidify_opaque" -> LodProfileLayout.ACTION_SOLIDIFY_OPAQUE;
                    case "hole_rgb_fallback" -> LodProfileLayout.ACTION_HOLE_RGB_FALLBACK;
                    case "far_cull" -> LodProfileLayout.ACTION_FAR_CULL;
                    case "subpixel_cull" -> LodProfileLayout.ACTION_SUBPIXEL_CULL;
                    case "translucent_to_opaque" -> LodProfileLayout.ACTION_TRANSLUCENT_TO_OPAQUE;
                    default -> 0;
                };
            }
        }
        return flags;
    }

    private static Integer optPlaneCollapseMode(Object raw) {
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof String s) {
            return switch (s) {
                case "cross" -> LodProfileLayout.PLANE_COLLAPSE_CROSS;
                case "crop_grid" -> LodProfileLayout.PLANE_COLLAPSE_CROP_GRID;
                case "multiplane" -> LodProfileLayout.PLANE_COLLAPSE_MULTIPLANE;
                default -> LodProfileLayout.PLANE_COLLAPSE_NONE;
            };
        }
        return null;
    }

    private static Integer optInt(Map<?, ?> map, String key) {
        return map.get(key) instanceof Number n ? n.intValue() : null;
    }

    private static Boolean optBool(Map<?, ?> map, String key) {
        return map.get(key) instanceof Boolean b ? b : null;
    }

    private static Set<String> parseStringSet(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return Set.copyOf(out);
    }

    private static Map<String, String> parseStringMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() instanceof String k && entry.getValue() instanceof String v) {
                out.put(k.trim(), v.trim());
            }
        }
        return Map.copyOf(out);
    }

    private static final class Cursor {
        private final String src;
        private int pos;

        Cursor(String src) {
            this.src = src;
        }

        Object parseRoot() {
            Object val = parseValue();
            skipWs();
            if (pos != src.length()) {
                throw new IllegalArgumentException("Unexpected trailing JSON content at index " + pos);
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
            pos++;
            Map<String, Object> out = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return out;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                out.put(key, parseValue());
                skipWs();
                if (pos < src.length() && src.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                expect('}');
                return out;
            }
        }

        private List<Object> parseArray() {
            pos++;
            List<Object> out = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return out;
            }
            while (true) {
                out.add(parseValue());
                skipWs();
                if (pos < src.length() && src.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                expect(']');
                return out;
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
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("Unterminated escape in JSON string");
                    }
                    char esc = src.charAt(pos++);
                    sb.append(switch (esc) {
                        case '"', '\\', '/' -> esc;
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        default -> esc;
                    });
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                    pos++;
                } else {
                    break;
                }
            }
            String token = src.substring(start, pos);
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Expected JSON value at index " + pos);
            }
            return token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0
                    ? Double.parseDouble(token)
                    : Long.parseLong(token);
        }

        private Object consumeLiteral(String literal, Object value) {
            if (!src.startsWith(literal, pos)) {
                throw new IllegalArgumentException("Expected '" + literal + "' at index " + pos);
            }
            pos += literal.length();
            return value;
        }

        private void expect(char expected) {
            if (pos >= src.length() || src.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }
    }
}
