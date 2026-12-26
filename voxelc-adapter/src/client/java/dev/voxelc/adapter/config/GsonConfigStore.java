package dev.voxelc.adapter.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSyntaxException;
import dev.voxelc.api.ConfigKey;
import dev.voxelc.api.ConfigTable;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.lod.CompiledLodPolicyTable;
import dev.voxelc.lod.LodPolicyCompiler;
import dev.voxelc.lod.Stream1LodConfig;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Edge-layer {@code Gson} config store for stacked {@code assets/voxelc/lod.json}, sparse nested
 * {@code defaults.json}/{@code client.json} (with {@code .bak} corruption guard), one-time {@code
 * VoxelCoptions.txt} migration, and {@code -Dvoxelc.*} JVM overrides.
 */
public final class GsonConfigStore {

    public static final String DEFAULTS_RELATIVE_PATH = "config/voxelc/defaults.json";
    public static final String CLIENT_RELATIVE_PATH = "config/voxelc/client.json";
    public static final String POLICY_RELATIVE_PATH = "config/voxelc/lod_policy.json";
    public static final String LEGACY_OPTIONS_FILE = "VoxelCoptions.txt";
    public static final Identifier PACK_LOD_JSON_ID =
            Identifier.fromNamespaceAndPath("voxelc", "lod.json");

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().create();

    private GsonConfigStore() {}

    /** Recursively merges {@code overlay} into a deep copy of {@code base}. */
    public static JsonObject deepMerge(JsonObject base, JsonObject overlay) {
        JsonObject out = base != null ? base.deepCopy() : new JsonObject();
        if (overlay == null) {
            return out;
        }
        for (Map.Entry<String, JsonElement> e : overlay.entrySet()) {
            JsonElement v = e.getValue();
            if (v != null
                    && v.isJsonObject()
                    && out.has(e.getKey())
                    && out.get(e.getKey()).isJsonObject()) {
                out.add(
                        e.getKey(),
                        deepMerge(out.getAsJsonObject(e.getKey()), v.getAsJsonObject()));
            } else if (v != null && !v.isJsonNull()) {
                out.add(e.getKey(), v.deepCopy());
            }
        }
        return out;
    }

    public static ConfigTable loadPackLodLayer(ResourceManager rm) {
        if (rm == null) {
            return ConfigTable.emptyLayer();
        }
        List<String> texts = new ArrayList<>();
        try {
            for (Resource res : rm.getResourceStack(PACK_LOD_JSON_ID)) {
                try (InputStream in = res.open()) {
                    texts.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                } catch (IOException ex) {
                    LOGGER.warn("Failed reading voxelc:lod.json: {}", ex.getMessage());
                }
            }
        } catch (RuntimeException ex) {
            LOGGER.warn("Failed querying voxelc:lod.json stack: {}", ex.getMessage());
        }
        return loadPackLodLayer(texts);
    }

    public static ConfigTable loadPackLodLayer(List<String> jsonTexts) {
        JsonObject merged = new JsonObject();
        if (jsonTexts != null) {
            for (String raw : jsonTexts) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                try {
                    JsonElement el = JsonParser.parseString(raw);
                    if (el.isJsonObject()) {
                        merged = deepMerge(merged, el.getAsJsonObject());
                    }
                } catch (JsonSyntaxException ex) {
                    LOGGER.warn("Ignoring malformed lod.json: {}", ex.getMessage());
                }
            }
        }
        return parseObjectIntoLayer(merged, ConfigKey.LAYER_PACK);
    }

    public static ConfigTable loadFileLayer(Path path, int layer) {
        if (path == null || !Files.isRegularFile(path)) {
            return ConfigTable.emptyLayer();
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return ConfigTable.emptyLayer();
            }
            JsonElement el = JsonParser.parseString(raw);
            if (!el.isJsonObject()) {
                backupCorruptFile(path, "root is not a JSON object");
                return ConfigTable.emptyLayer();
            }
            return parseObjectIntoLayer(el.getAsJsonObject(), layer);
        } catch (JsonSyntaxException ex) {
            backupCorruptFile(path, ex.getMessage());
            return ConfigTable.emptyLayer();
        } catch (IOException ex) {
            LOGGER.warn("Failed reading {}: {}", path, ex.getMessage());
            return ConfigTable.emptyLayer();
        }
    }

    public static void saveUserLayer(Path path, ConfigTable userLayer) {
        if (path == null || userLayer == null) {
            return;
        }
        JsonObject root = new JsonObject();
        for (ConfigKey k : ConfigKey.values()) {
            if (!k.isPersistable() || !userLayer.isPresent(k)) {
                continue;
            }
            JsonPrimitive prim =
                    switch (k.kind()) {
                        case INT, ENUM -> new JsonPrimitive(userLayer.rawBits(k));
                        case FLOAT -> new JsonPrimitive(userLayer.getFloat(k));
                        case BOOL -> new JsonPrimitive(userLayer.getBool(k));
                    };
            JsonObject cur = root;
            String[] segs = k.jsonPath().split("\\.");
            for (int i = 0; i < segs.length - 1; i++) {
                JsonObject child =
                        cur.has(segs[i]) && cur.get(segs[i]).isJsonObject()
                                ? cur.getAsJsonObject(segs[i])
                                : new JsonObject();
                cur.add(segs[i], child);
                cur = child;
            }
            cur.add(segs[segs.length - 1], prim);
        }
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, PRETTY_GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("Failed writing {}: {}", path, ex.getMessage());
        }
    }

    public static boolean migrateLegacyVoxelCOptionsIfPresent(Path gameDir, Path clientJsonPath) {
        if (gameDir == null || clientJsonPath == null || Files.isRegularFile(clientJsonPath)) {
            return false;
        }
        Path legacy = gameDir.resolve(LEGACY_OPTIONS_FILE);
        if (!Files.isRegularFile(legacy)) {
            return false;
        }
        ConfigTable migrated = ConfigTable.emptyLayer();
        try {
            for (String raw : Files.readAllLines(legacy, StandardCharsets.UTF_8)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int c = line.indexOf(':'), e = line.indexOf('=');
                int sep = (c < 0) ? e : (e < 0 ? c : Math.min(c, e));
                if (sep <= 0 || sep >= line.length() - 1) {
                    continue;
                }
                ConfigKey k = ConfigKey.byApiKey(line.substring(0, sep).trim());
                if (k != null && k.isAllowedInLayer(ConfigKey.LAYER_USER)) {
                    applyStringValue(
                            migrated, k, line.substring(sep + 1).trim(), ConfigKey.LAYER_USER);
                }
            }
        } catch (IOException ex) {
            LOGGER.warn("Failed reading {}: {}", legacy, ex.getMessage());
            return false;
        }
        if (migrated.presentMask() == 0L) {
            return false;
        }
        saveUserLayer(clientJsonPath, migrated);
        return true;
    }

    public static ConfigTable loadJvmLayer() {
        return loadJvmLayer(System::getProperty);
    }

    public static ConfigTable loadJvmLayer(Function<String, String> prop) {
        ConfigTable layer = ConfigTable.emptyLayer();
        if (prop == null) {
            return layer;
        }
        applyStringValue(
                layer,
                ConfigKey.MESHER_THREADS,
                prop.apply("voxelc.mesher.threads"),
                ConfigKey.LAYER_JVM);
        applyStringValue(
                layer,
                ConfigKey.TEXTURE_ENCODE_THREADS,
                prop.apply("voxelc.texture.encode.threads"),
                ConfigKey.LAYER_JVM);
        applyStringValue(
                layer,
                ConfigKey.ENABLE_STREAMING_TEXTURE_COMPILE,
                prop.apply("voxelc.texture.streaming"),
                ConfigKey.LAYER_JVM);
        for (ConfigKey k : ConfigKey.values()) {
            if (k.isAllowedInLayer(ConfigKey.LAYER_JVM)) {
                applyStringValue(
                        layer, k, prop.apply("voxelc.config." + k.apiKey()), ConfigKey.LAYER_JVM);
            }
        }
        return layer;
    }

    /**
     * Cold-loads and validates {@code config/voxelc/lod_policy.json} via {@link LodPolicyCompiler}.
     */
    public static LodPolicyCompiler.CompileResult loadLodPolicy(
            Path path, int vanillaRdChunks, boolean isCeilingDimension) {
        if (path == null || !Files.isRegularFile(path)) {
            return LodPolicyCompiler.compile(null, vanillaRdChunks, isCeilingDimension);
        }
        try {
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return LodPolicyCompiler.compile(null, vanillaRdChunks, isCeilingDimension);
            }
            return loadLodPolicyJson(raw, vanillaRdChunks, isCeilingDimension);
        } catch (JsonSyntaxException ex) {
            backupCorruptFile(path, ex.getMessage());
            return LodPolicyCompiler.compile(null, vanillaRdChunks, isCeilingDimension);
        } catch (IOException ex) {
            LOGGER.warn("Failed reading {}: {}", path, ex.getMessage());
            return LodPolicyCompiler.compile(null, vanillaRdChunks, isCeilingDimension);
        }
    }

    /**
     * Parses a JSON string into {@link LodPolicyCompiler.PolicySpec} and compiles with hard
     * invariant guards.
     */
    public static LodPolicyCompiler.CompileResult loadLodPolicyJson(
            String json, int vanillaRdChunks, boolean isCeilingDimension) {
        if (json == null || json.isBlank()) {
            return LodPolicyCompiler.compile(null, vanillaRdChunks, isCeilingDimension);
        }
        JsonElement el = JsonParser.parseString(json);
        if (!el.isJsonObject()) {
            throw new JsonSyntaxException("lod_policy.json root is not a JSON object");
        }
        JsonObject root = el.getAsJsonObject();
        float solidifyDist =
                readFloat(
                        root,
                        "solidifyDistMeters",
                        CompiledLodPolicyTable.DEFAULT_SOLIDIFY_DIST_METERS);
        float innerCullDist =
                readFloat(
                        root,
                        "innerCullDistMeters",
                        CompiledLodPolicyTable.DEFAULT_INNER_CULL_DIST_METERS);
        float holeFillStart =
                readFloat(
                        root,
                        "holeFillStartFraction",
                        CompiledLodPolicyTable.DEFAULT_HOLE_FILL_START_FRACTION);
        float holeFillEnd =
                readFloat(
                        root,
                        "holeFillEndFraction",
                        CompiledLodPolicyTable.DEFAULT_HOLE_FILL_END_FRACTION);
        float shell1Cull =
                readFloat(
                        root,
                        "shell1CullFraction",
                        CompiledLodPolicyTable.DEFAULT_SHELL1_CULL_FRACTION);
        float solidifyFar =
                readFloat(
                        root,
                        "solidifyFarMeters",
                        CompiledLodPolicyTable.DEFAULT_SOLIDIFY_FAR_METERS);
        Stream1LodConfig.VineRetractionMode vineMode =
                Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING;
        if (root.has("vineMode") && root.get("vineMode").isJsonPrimitive()) {
            String rawMode = root.get("vineMode").getAsString().trim().toUpperCase(Locale.ROOT);
            if ("V2".equals(rawMode)
                    || "V2_WHOLE_STRAND".equals(rawMode)
                    || "WHOLE_STRAND".equals(rawMode)) {
                vineMode = Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND;
            } else if ("V1".equals(rawMode)
                    || "V1_ANCHOR_RETRACT".equals(rawMode)
                    || "ANCHOR_RETRACT".equals(rawMode)) {
                vineMode = Stream1LodConfig.VineRetractionMode.V1_ANCHOR_RETRACT;
            }
        }
        int liveMaxRd =
                readInt(
                        root,
                        "liveLod0MaxRadiusChunks",
                        CompiledLodPolicyTable.DEFAULT_LIVE_LOD0_MAX_RADIUS_CHUNKS);
        boolean allowNetherHf = readBool(root, "allowNetherHeightfield", false);
        boolean disableWatertight = readBool(root, "disableWatertight", false);
        boolean disableAtomicSwap = readBool(root, "disableAtomicSwap", false);

        List<LodPolicyCompiler.TierOverride> overrides = new ArrayList<>();
        if (root.has("tiers") && root.get("tiers").isJsonArray()) {
            for (JsonElement elem : root.getAsJsonArray("tiers")) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                JsonObject obj = elem.getAsJsonObject();
                int lod = readInt(obj, "lod", -1);
                boolean active = readBool(obj, "activeInRuntime", false);
                int cellShift = readInt(obj, "cellShift", Math.min(5, Math.max(0, lod)));
                int nodeShift = readInt(obj, "nodeShift", 0);
                float maxR =
                        readFloat(obj, "maxRadiusBlocks", 256.0f * (1 << Math.clamp(lod, 0, 5)));
                String reprStr =
                        obj.has("representation") && obj.get("representation").isJsonPrimitive()
                                ? obj.get("representation").getAsString().trim()
                                : CompiledLodPolicyTable.Representation.INACTIVE.name();
                CompiledLodPolicyTable.Representation repr;
                try {
                    repr =
                            CompiledLodPolicyTable.Representation.valueOf(
                                    reprStr.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ex) {
                    repr = CompiledLodPolicyTable.Representation.INACTIVE;
                }
                overrides.add(
                        new LodPolicyCompiler.TierOverride(
                                lod, active, cellShift, nodeShift, maxR, repr));
            }
        }
        LodPolicyCompiler.PolicySpec spec =
                new LodPolicyCompiler.PolicySpec(
                        solidifyDist,
                        innerCullDist,
                        liveMaxRd,
                        allowNetherHf,
                        disableWatertight,
                        disableAtomicSwap,
                        overrides,
                        holeFillStart,
                        holeFillEnd,
                        shell1Cull,
                        solidifyFar,
                        vineMode);
        LodPolicyCompiler.CompileResult result =
                LodPolicyCompiler.compile(spec, vanillaRdChunks, isCeilingDimension);
        for (String w : result.warnings()) {
            LOGGER.warn("[lod_policy.json] {}", w);
        }
        return result;
    }

    private static float readFloat(JsonObject obj, String key, float fallback) {
        return obj.has(key) && obj.get(key).isJsonPrimitive()
                ? obj.get(key).getAsFloat()
                : fallback;
    }

    private static int readInt(JsonObject obj, String key, int fallback) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsInt() : fallback;
    }

    private static boolean readBool(JsonObject obj, String key, boolean fallback) {
        return obj.has(key) && obj.get(key).isJsonPrimitive()
                ? obj.get(key).getAsBoolean()
                : fallback;
    }

    public static void loadBootLayers(Path gameDir, ConfigTable[] layers) {
        if (gameDir != null) {
            Path clientPath = gameDir.resolve(CLIENT_RELATIVE_PATH);
            migrateLegacyVoxelCOptionsIfPresent(gameDir, clientPath);
            layers[ConfigKey.LAYER_CURATOR] =
                    loadFileLayer(gameDir.resolve(DEFAULTS_RELATIVE_PATH), ConfigKey.LAYER_CURATOR);
            layers[ConfigKey.LAYER_USER] = loadFileLayer(clientPath, ConfigKey.LAYER_USER);
        }
        layers[ConfigKey.LAYER_JVM] = loadJvmLayer();
    }

    private static ConfigTable parseObjectIntoLayer(JsonObject root, int layer) {
        ConfigTable out = ConfigTable.emptyLayer();
        for (ConfigKey k : ConfigKey.values()) {
            if (!k.isPersistable() || !k.isAllowedInLayer(layer)) {
                continue;
            }
            JsonElement cur = root;
            for (String seg : k.jsonPath().split("\\.")) {
                cur = (cur != null && cur.isJsonObject()) ? cur.getAsJsonObject().get(seg) : null;
            }
            if (!(cur instanceof JsonPrimitive p)) {
                continue;
            }
            try {
                int bits =
                        switch (k.kind()) {
                            case INT ->
                                    p.isNumber()
                                            ? Math.toIntExact(p.getAsLong())
                                            : Integer.parseInt(p.getAsString().trim());
                            case FLOAT ->
                                    Float.floatToRawIntBits(
                                            p.isNumber()
                                                    ? p.getAsFloat()
                                                    : Float.parseFloat(p.getAsString().trim()));
                            case BOOL ->
                                    p.isBoolean()
                                            ? (p.getAsBoolean() ? 1 : 0)
                                            : parseStrictBool(p.getAsString().trim());
                            case ENUM -> k.defaultBits();
                        };
                out.setRawBits(k, bits, layer);
            } catch (RuntimeException ex) {
                LOGGER.warn("Ignoring invalid {}: {}", k.jsonPath(), ex.getMessage());
            }
        }
        return out;
    }

    private static void applyStringValue(ConfigTable dst, ConfigKey k, String raw, int layer) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String s = raw.trim();
        try {
            int bits =
                    switch (k.kind()) {
                        case INT -> Integer.parseInt(s);
                        case FLOAT -> Float.floatToRawIntBits(Float.parseFloat(s));
                        case BOOL -> parseStrictBool(s);
                        case ENUM -> k.defaultBits();
                    };
            dst.setRawBits(k, bits, layer);
        } catch (RuntimeException ex) {
            LOGGER.warn("Ignoring invalid '{}' for {}: {}", s, k.apiKey(), ex.getMessage());
        }
    }

    private static int parseStrictBool(String s) {
        if ("true".equalsIgnoreCase(s)) {
            return 1;
        }
        if ("false".equalsIgnoreCase(s)) {
            return 0;
        }
        throw new IllegalArgumentException("Expected boolean, got '" + s + "'");
    }

    private static void backupCorruptFile(Path path, String reason) {
        try {
            Files.copy(
                    path,
                    path.resolveSibling(path.getFileName() + ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);
            LOGGER.warn(
                    "Malformed config {} ({}); backed up to .bak without wiping.", path, reason);
        } catch (IOException ex) {
            LOGGER.warn("Malformed config {} ({}); .bak failed: {}", path, reason, ex.getMessage());
        }
    }
}
