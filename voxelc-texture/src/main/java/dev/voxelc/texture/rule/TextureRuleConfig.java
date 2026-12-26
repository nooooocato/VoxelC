package dev.voxelc.texture.rule;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import dev.voxelc.api.SpriteCompressionProfile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Immutable 3-tier layered semantic JSON configuration for VoxelC's texture pipeline.
 *
 * <p>Precedence order during resolution:
 *
 * <ol>
 *   <li>{@link Defaults} resolution thresholds and cutout defaults
 *   <li>Wildcard {@code overrides} (entries containing {@code '*'} or {@code '?'})
 *   <li>Exact single-sprite overrides (exact entries in {@code overrides} or {@code
 *       exactOverrides})
 * </ol>
 *
 * @param defaultSettings Tier 1 resolution-threshold and macro-block defaults
 * @param wildcardOverrides Tier 2 wildcard glob overrides evaluated in declaration order
 * @param exactOverrides Tier 3 exact single-sprite key overrides
 */
public record TextureRuleConfig(
        Defaults defaultSettings,
        List<RuleOverride> wildcardOverrides,
        Map<String, RuleOverride> exactOverrides) {

    private static final Logger LOGGER = LoggerFactory.getLogger(TextureRuleConfig.class);

    private static final TextureRuleConfig DEFAULT_CONFIG =
            new TextureRuleConfig(Defaults.STANDARD, List.of(), Map.of());

    public TextureRuleConfig {
        Objects.requireNonNull(defaultSettings, "defaultSettings");
        wildcardOverrides =
                List.copyOf(Objects.requireNonNull(wildcardOverrides, "wildcardOverrides"));
        exactOverrides = Map.copyOf(Objects.requireNonNull(exactOverrides, "exactOverrides"));
    }

    /**
     * Tier 1 global defaults governing resolution thresholds and macro-block cutout baking.
     *
     * @param losslessMaxRes maximum sprite dimension ({@code max(w, h)}) kept {@link
     *     SpriteCompressionProfile#LOSSLESS}
     * @param highResColorProfile default color compression profile for sprites exceeding {@code
     *     losslessMaxRes}
     * @param cutoutAlphaProfile default standalone alpha profile for high-res cutout sprites
     * @param macroBlockEnabled whether macro-block baking is enabled globally for cutouts
     * @param macroBlockEnabledMinRes minimum sprite dimension ({@code max(w, h)}) required to
     *     enable macro-block masks
     * @param macroBlockCellSize default macro-block cell edge length in texels ({@code >= 1})
     * @param macroBlockMaxMipThreshold default maximum analytic mip level for macro-block culling
     * @param alphaCutoff default cutout alpha threshold in {@code (0, 1]}
     */
    public record Defaults(
            int losslessMaxRes,
            SpriteCompressionProfile highResColorProfile,
            SpriteCompressionProfile cutoutAlphaProfile,
            boolean macroBlockEnabled,
            int macroBlockEnabledMinRes,
            int macroBlockCellSize,
            int macroBlockMaxMipThreshold,
            float alphaCutoff) {
        /**
         * Built-in default rule set: {@code <= 32} lossless, {@code > 32} UASTC, {@code 8x8}
         * macro-blocks.
         */
        public static final Defaults STANDARD =
                new Defaults(
                        32,
                        SpriteCompressionProfile.UASTC,
                        SpriteCompressionProfile.UASTC,
                        true,
                        16,
                        8,
                        1,
                        0.5f);

        public Defaults {
            if (losslessMaxRes < 0) {
                throw new IllegalArgumentException(
                        "losslessMaxRes must be >= 0, got " + losslessMaxRes);
            }
            Objects.requireNonNull(highResColorProfile, "highResColorProfile");
            Objects.requireNonNull(cutoutAlphaProfile, "cutoutAlphaProfile");
            if (macroBlockEnabledMinRes < 1) {
                throw new IllegalArgumentException(
                        "macroBlockEnabledMinRes must be >= 1, got " + macroBlockEnabledMinRes);
            }
            if (macroBlockCellSize < 1) {
                throw new IllegalArgumentException(
                        "macroBlockCellSize must be >= 1, got " + macroBlockCellSize);
            }
            if (macroBlockMaxMipThreshold < 0) {
                throw new IllegalArgumentException(
                        "macroBlockMaxMipThreshold must be >= 0, got " + macroBlockMaxMipThreshold);
            }
            if (!Float.isFinite(alphaCutoff) || alphaCutoff <= 0.0f || alphaCutoff > 1.0f) {
                throw new IllegalArgumentException(
                        "alphaCutoff must be in (0, 1], got " + alphaCutoff);
            }
        }
    }

    /**
     * Partial override applied at Tier 2 (wildcard glob) or Tier 3 (exact single-sprite match).
     * {@code null} fields inherit from lower-precedence tiers.
     *
     * @param match glob pattern or exact sprite key
     * @param colorProfile optional color compression profile override
     * @param alphaProfile optional cutout alpha compression profile override
     * @param macroBlockEnabled optional macro-block enable toggle
     * @param macroBlockCellSize optional macro-block cell size override ({@code >= 1})
     * @param macroBlockMaxMipThreshold optional macro-block max mip threshold override ({@code >=
     *     0})
     * @param alphaCutoff optional alpha cutoff override in {@code (0, 1]}
     * @param debugTargetOverride optional hardware target override for diagnostics
     */
    public record RuleOverride(
            String match,
            SpriteCompressionProfile colorProfile,
            SpriteCompressionProfile alphaProfile,
            Boolean macroBlockEnabled,
            Integer macroBlockCellSize,
            Integer macroBlockMaxMipThreshold,
            Float alphaCutoff,
            String debugTargetOverride) {
        public RuleOverride {
            Objects.requireNonNull(match, "match");
            if (match.isBlank()) {
                throw new IllegalArgumentException("Override match pattern must not be blank");
            }
            if (macroBlockCellSize != null && macroBlockCellSize < 1) {
                throw new IllegalArgumentException(
                        "macroBlockCellSize must be >= 1, got " + macroBlockCellSize);
            }
            if (macroBlockMaxMipThreshold != null && macroBlockMaxMipThreshold < 0) {
                throw new IllegalArgumentException(
                        "macroBlockMaxMipThreshold must be >= 0, got " + macroBlockMaxMipThreshold);
            }
            if (alphaCutoff != null
                    && (!Float.isFinite(alphaCutoff)
                            || alphaCutoff <= 0.0f
                            || alphaCutoff > 1.0f)) {
                throw new IllegalArgumentException(
                        "alphaCutoff must be in (0, 1], got " + alphaCutoff);
            }
            if (debugTargetOverride != null && debugTargetOverride.isBlank()) {
                debugTargetOverride = null;
            }
        }

        /**
         * Returns {@code true} if {@link #match()} contains wildcard characters ({@code '*'} or
         * {@code '?'}).
         */
        public boolean isWildcard() {
            return match.indexOf('*') >= 0 || match.indexOf('?') >= 0;
        }
    }

    /** Returns the built-in default configuration. */
    public static TextureRuleConfig defaults() {
        return DEFAULT_CONFIG;
    }

    /**
     * Parses and strictly validates a JSON rule configuration string.
     *
     * @param json raw JSON text
     * @return validated {@link TextureRuleConfig}
     * @throws IllegalArgumentException if syntax, types, enum names, or numeric bounds are invalid
     */
    public static TextureRuleConfig parseJson(String json) {
        if (json == null) {
            throw new IllegalArgumentException("JSON input must not be null");
        }
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (JsonSyntaxException ex) {
            throw new IllegalArgumentException("Invalid JSON syntax: " + ex.getMessage(), ex);
        }
        JsonObject root = requireObject(parsed, "root");
        Defaults defaults = parseDefaults(root.get("defaults"));

        List<RuleOverride> wildcards = new ArrayList<>();
        Map<String, RuleOverride> exacts = new LinkedHashMap<>();

        JsonElement overridesRaw = root.get("overrides");
        if (overridesRaw != null && !overridesRaw.isJsonNull()) {
            JsonArray list = requireArray(overridesRaw, "overrides");
            for (int i = 0; i < list.size(); i++) {
                JsonObject obj = requireObject(list.get(i), "overrides[" + i + "]");
                String match = requireString(obj.get("match"), "overrides[" + i + "].match");
                RuleOverride override = parseOverrideFields(match, obj, "overrides[" + i + "]");
                if (override.isWildcard()) {
                    wildcards.add(override);
                } else {
                    exacts.put(match, override);
                }
            }
        }

        JsonElement exactsRaw = root.get("exactOverrides");
        if (exactsRaw != null && !exactsRaw.isJsonNull()) {
            JsonObject exactMap = requireObject(exactsRaw, "exactOverrides");
            for (Map.Entry<String, JsonElement> entry : exactMap.entrySet()) {
                String spriteKey = entry.getKey();
                JsonObject obj = requireObject(entry.getValue(), "exactOverrides." + spriteKey);
                RuleOverride override =
                        parseOverrideFields(spriteKey, obj, "exactOverrides." + spriteKey);
                exacts.put(spriteKey, override);
            }
        }

        return new TextureRuleConfig(defaults, wildcards, exacts);
    }

    /**
     * Parses a JSON rule configuration, logging a warning and returning {@link #defaults()} when
     * the input is blank, malformed, or violates validation constraints.
     *
     * @param json raw JSON text (nullable)
     * @return parsed configuration or {@link #defaults()} on invalid input
     */
    public static TextureRuleConfig parseJsonOrDefault(String json) {
        if (json == null || json.isBlank()) {
            return DEFAULT_CONFIG;
        }
        try {
            return parseJson(json);
        } catch (IllegalArgumentException e) {
            LOGGER.warn("Invalid texture rule JSON; falling back to defaults: {}", e.getMessage());
            return DEFAULT_CONFIG;
        }
    }

    private static Defaults parseDefaults(JsonElement raw) {
        if (raw == null || raw.isJsonNull()) {
            return Defaults.STANDARD;
        }
        JsonObject obj = requireObject(raw, "defaults");
        Defaults base = Defaults.STANDARD;

        int losslessMaxRes = optionalInt(obj, "losslessMaxRes", base.losslessMaxRes(), "defaults");
        SpriteCompressionProfile highRes =
                optionalProfile(obj, "highResColorProfile", base.highResColorProfile(), "defaults");
        SpriteCompressionProfile cutoutAlpha =
                optionalProfile(obj, "cutoutAlphaProfile", base.cutoutAlphaProfile(), "defaults");
        float alphaCutoff = optionalFloat(obj, "alphaCutoff", base.alphaCutoff(), "defaults");

        boolean macroEnabled =
                optionalBool(obj, "macroBlockEnabled", base.macroBlockEnabled(), "defaults");
        int macroMinRes =
                optionalInt(
                        obj, "macroBlockEnabledMinRes", base.macroBlockEnabledMinRes(), "defaults");
        int macroCellSize =
                optionalInt(obj, "macroBlockCellSize", base.macroBlockCellSize(), "defaults");
        int macroMaxMip =
                optionalInt(
                        obj,
                        "macroBlockMaxMipThreshold",
                        base.macroBlockMaxMipThreshold(),
                        "defaults");

        JsonElement macroRaw = obj.get("macroBlock");
        if (macroRaw != null && !macroRaw.isJsonNull()) {
            JsonObject macroObj = requireObject(macroRaw, "defaults.macroBlock");
            macroEnabled = optionalBool(macroObj, "enabled", macroEnabled, "defaults.macroBlock");
            macroMinRes =
                    optionalInt(macroObj, "enabledMinRes", macroMinRes, "defaults.macroBlock");
            macroCellSize = optionalInt(macroObj, "cellSize", macroCellSize, "defaults.macroBlock");
            macroMaxMip =
                    optionalInt(macroObj, "maxMipThreshold", macroMaxMip, "defaults.macroBlock");
        }

        return new Defaults(
                losslessMaxRes,
                highRes,
                cutoutAlpha,
                macroEnabled,
                macroMinRes,
                macroCellSize,
                macroMaxMip,
                alphaCutoff);
    }

    private static RuleOverride parseOverrideFields(String match, JsonObject obj, String path) {
        SpriteCompressionProfile color = optionalProfile(obj, "colorProfile", null, path);
        SpriteCompressionProfile alpha = optionalProfile(obj, "alphaProfile", null, path);
        Boolean macroEnabled = optionalNullableBool(obj, "macroBlockEnabled", path);
        Integer macroCell = optionalNullableInt(obj, "macroBlockCellSize", path);
        Integer macroMaxMip = optionalNullableInt(obj, "macroBlockMaxMipThreshold", path);
        Float alphaCutoff = optionalNullableFloat(obj, "alphaCutoff", path);
        String debugTarget = optionalNullableString(obj, "debugTargetOverride", path);

        JsonElement macroRaw = obj.get("macroBlock");
        if (macroRaw != null && !macroRaw.isJsonNull()) {
            JsonObject macroObj = requireObject(macroRaw, path + ".macroBlock");
            Boolean nestedEnabled = optionalNullableBool(macroObj, "enabled", path + ".macroBlock");
            Integer nestedCell = optionalNullableInt(macroObj, "cellSize", path + ".macroBlock");
            Integer nestedMaxMip =
                    optionalNullableInt(macroObj, "maxMipThreshold", path + ".macroBlock");
            if (nestedEnabled != null) {
                macroEnabled = nestedEnabled;
            }
            if (nestedCell != null) {
                macroCell = nestedCell;
            }
            if (nestedMaxMip != null) {
                macroMaxMip = nestedMaxMip;
            }
        }

        return new RuleOverride(
                match,
                color,
                alpha,
                macroEnabled,
                macroCell,
                macroMaxMip,
                alphaCutoff,
                debugTarget);
    }

    private static JsonObject requireObject(JsonElement raw, String path) {
        if (raw != null && raw.isJsonObject()) {
            return raw.getAsJsonObject();
        }
        throw new IllegalArgumentException(path + " must be a JSON object");
    }

    private static JsonArray requireArray(JsonElement raw, String path) {
        if (raw != null && raw.isJsonArray()) {
            return raw.getAsJsonArray();
        }
        throw new IllegalArgumentException(path + " must be a JSON array");
    }

    private static String requireString(JsonElement raw, String path) {
        if (raw instanceof JsonPrimitive p && p.isString() && !p.getAsString().isBlank()) {
            return p.getAsString();
        }
        throw new IllegalArgumentException(path + " must be a non-blank string");
    }

    private static String optionalNullableString(JsonObject obj, String key, String path) {
        JsonElement raw = obj.get(key);
        if (raw == null || raw.isJsonNull()) {
            return null;
        }
        if (raw instanceof JsonPrimitive p && p.isString()) {
            return p.getAsString();
        }
        throw new IllegalArgumentException(path + "." + key + " must be a string");
    }

    private static SpriteCompressionProfile optionalProfile(
            JsonObject obj, String key, SpriteCompressionProfile fallback, String path) {
        JsonElement raw = obj.get(key);
        if (raw == null || raw.isJsonNull()) {
            return fallback;
        }
        if (!(raw instanceof JsonPrimitive p && p.isString())) {
            throw new IllegalArgumentException(path + "." + key + " must be a profile string");
        }
        String s = p.getAsString();
        try {
            return SpriteCompressionProfile.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Invalid compression profile '"
                            + s
                            + "' at "
                            + path
                            + "."
                            + key
                            + " (expected LOSSLESS, UASTC, or ETC1S)",
                    e);
        }
    }

    private static boolean optionalBool(JsonObject obj, String key, boolean fallback, String path) {
        Boolean parsed = optionalNullableBool(obj, key, path);
        return parsed != null ? parsed : fallback;
    }

    private static Boolean optionalNullableBool(JsonObject obj, String key, String path) {
        JsonElement raw = obj.get(key);
        if (raw == null || raw.isJsonNull()) {
            return null;
        }
        if (raw instanceof JsonPrimitive p && p.isBoolean()) {
            return p.getAsBoolean();
        }
        throw new IllegalArgumentException(path + "." + key + " must be a boolean");
    }

    private static int optionalInt(JsonObject obj, String key, int fallback, String path) {
        Integer parsed = optionalNullableInt(obj, key, path);
        return parsed != null ? parsed : fallback;
    }

    private static Integer optionalNullableInt(JsonObject obj, String key, String path) {
        JsonElement raw = obj.get(key);
        if (raw == null || raw.isJsonNull()) {
            return null;
        }
        if (raw instanceof JsonPrimitive p && p.isNumber()) {
            String text = p.getAsString();
            if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
                try {
                    return Math.toIntExact(Long.parseLong(text));
                } catch (NumberFormatException | ArithmeticException _) {
                    // Fall through to throw
                }
            }
        }
        throw new IllegalArgumentException(path + "." + key + " must be an integer");
    }

    private static float optionalFloat(JsonObject obj, String key, float fallback, String path) {
        Float parsed = optionalNullableFloat(obj, key, path);
        return parsed != null ? parsed : fallback;
    }

    private static Float optionalNullableFloat(JsonObject obj, String key, String path) {
        JsonElement raw = obj.get(key);
        if (raw == null || raw.isJsonNull()) {
            return null;
        }
        if (raw instanceof JsonPrimitive p && p.isNumber()) {
            return p.getAsFloat();
        }
        throw new IllegalArgumentException(path + "." + key + " must be a number");
    }
}
