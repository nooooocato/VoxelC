package dev.voxelc.adapter.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import dev.voxelc.core.layout.LodProfileLayout;
import dev.voxelc.core.lod.CompiledLodTable;
import dev.voxelc.core.lod.LodGlobalTuning;
import dev.voxelc.core.lod.LodRuleCompiler;
import dev.voxelc.core.lod.LodRuleSpec;
import dev.voxelc.core.lod.ModelPrototype;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-tier Gson-backed Micro-LOD V3 configuration loader using Minecraft's bundled
 * {@code com.google.gson}:
 * <ol>
 *   <li>Base rules &amp; {@code globalTuning} from resource packs ({@code assets/voxelc/lod_profiles/*.json}).</li>
 *   <li>Highest-priority user override file ({@code <gameDir>/config/voxelc_micro_lod.json}).</li>
 * </ol>
 */
public final class MicroLodGsonLoader {

    private static final Logger LOG = LoggerFactory.getLogger(MicroLodGsonLoader.class);

    /** Classpath fallback resource path for default V3 Micro-LOD configuration. */
    public static final String DEFAULT_RESOURCE_PATH = "assets/voxelc/lod_profiles/default.json";
    /** Default user override config path relative to the game directory. */
    public static final String USER_CONFIG_RELATIVE_PATH = "config/voxelc_micro_lod.json";

    private static final MicroLodGsonLoader SHARED = createDefaultInstance();

    private final AtomicReference<CompiledLodTable> activeTable;

    /** Result of reloading two-tier Micro-LOD configuration layers. */
    public record ReloadResult(CompiledLodTable table, boolean requiresRemesh) {
    }

    /** Creates an isolated loader initialized from the classpath {@code default.json}. */
    public MicroLodGsonLoader() {
        this.activeTable = new AtomicReference<>(compileDefaultTable());
    }

    private static MicroLodGsonLoader createDefaultInstance() {
        return new MicroLodGsonLoader();
    }

    /** Returns the process-wide shared Micro-LOD V3 configuration loader. */
    public static MicroLodGsonLoader shared() {
        return SHARED;
    }

    /** Returns the currently active compiled {@link CompiledLodTable}. */
    public CompiledLodTable activeTable() {
        return activeTable.get();
    }

    /** Returns the compiled 16-entry GPU profile table for the active configuration. */
    public LodProfileLayout.LodProfileGpu[] activeGpuTable() {
        return activeTable.get().gpuProfiles();
    }

    /** Reads the bundled classpath {@code assets/voxelc/lod_profiles/default.json} text. */
    public static String readClasspathDefaultJson() {
        try (InputStream in = MicroLodGsonLoader.class.getClassLoader()
                .getResourceAsStream(DEFAULT_RESOURCE_PATH)) {
            return in != null ? new String(in.readAllBytes(), StandardCharsets.UTF_8) : "";
        } catch (IOException e) {
            LOG.warn("Failed to read classpath {}: {}", DEFAULT_RESOURCE_PATH, e.getMessage());
            return "";
        }
    }

    /**
     * Reloads configuration from ordered resource-pack JSON overlays followed by optional user config.
     * Falls back to classpath {@code default.json} first if {@code resourcePackOverlays} omits rules.
     */
    public ReloadResult reload(List<String> resourcePackOverlays, Path userConfigPath) {
        OverlayState state = new OverlayState();
        String defaultJson = readClasspathDefaultJson();
        if (resourcePackOverlays == null || resourcePackOverlays.isEmpty()) {
            applyJsonOverlay(state, defaultJson, DEFAULT_RESOURCE_PATH);
        } else {
            for (String json : resourcePackOverlays) {
                applyJsonOverlay(state, json, "resource-pack overlay");
            }
        }
        if (userConfigPath != null && Files.isRegularFile(userConfigPath)) {
            try {
                applyJsonOverlay(
                        state,
                        Files.readString(userConfigPath, StandardCharsets.UTF_8),
                        userConfigPath.toString());
            } catch (IOException e) {
                LOG.warn("Failed to read Micro-LOD user config {}: {}", userConfigPath, e.getMessage());
            }
        }
        CompiledLodTable compiled = LodRuleCompiler.compile(
                state.tuning,
                state.disabledBlocks,
                state.blockOverrides,
                new ArrayList<>(state.rulesByName.values()));
        CompiledLodTable previous = activeTable.getAndSet(compiled);
        boolean requiresRemesh = previous != null && previous.requiresRemeshComparedTo(compiled);
        return new ReloadResult(compiled, requiresRemesh);
    }

    /**
     * Reloads Micro-LOD configuration from the live Minecraft client's resource packs and user file.
     * Safe to invoke in headless unit tests.
     */
    public ReloadResult reloadFromClient() {
        net.minecraft.server.packs.resources.ResourceManager rm = null;
        Path userConfigPath = null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                if (mc.gameDirectory != null) {
                    userConfigPath = mc.gameDirectory.toPath().resolve(USER_CONFIG_RELATIVE_PATH);
                }
                rm = mc.getResourceManager();
            }
        } catch (Throwable _) {
            // Headless unit test or early bootstrap.
        }
        return reloadFromResourceManager(rm, userConfigPath);
    }

    /** Reloads Micro-LOD configuration from the given {@link net.minecraft.server.packs.resources.ResourceManager}. */
    public ReloadResult reloadFromResourceManager(
            net.minecraft.server.packs.resources.ResourceManager resourceManager,
            Path userConfigOverride) {
        List<String> overlays = new ArrayList<>();
        if (resourceManager != null) {
            try {
                Map<Identifier, Resource> resources = resourceManager.listResources(
                        "lod_profiles",
                        id -> "voxelc".equals(id.getNamespace()) && id.getPath().endsWith(".json"));
                resources.entrySet().stream()
                        .sorted(Comparator.comparing(e -> e.getKey().getPath()))
                        .forEach(entry -> {
                            try (InputStream in = entry.getValue().open()) {
                                overlays.add(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                            } catch (IOException e) {
                                LOG.warn("Failed to read Micro-LOD resource {}: {}",
                                        entry.getKey(), e.getMessage());
                            }
                        });
            } catch (Throwable _) {
                // Ignore resource enumeration failures in headless/partial test environments.
            }
        }
        Path resolvedUserConfig = userConfigOverride;
        if (resolvedUserConfig == null) {
            try {
                Minecraft mc = Minecraft.getInstance();
                if (mc != null && mc.gameDirectory != null) {
                    resolvedUserConfig = mc.gameDirectory.toPath().resolve(USER_CONFIG_RELATIVE_PATH);
                }
            } catch (Throwable _) {
            }
        }
        return reload(overlays, resolvedUserConfig);
    }

    private static CompiledLodTable compileDefaultTable() {
        OverlayState state = new OverlayState();
        applyJsonOverlay(state, readClasspathDefaultJson(), DEFAULT_RESOURCE_PATH);
        return LodRuleCompiler.compile(
                state.tuning, state.disabledBlocks, state.blockOverrides,
                new ArrayList<>(state.rulesByName.values()));
    }

    private static final class OverlayState {
        LodGlobalTuning tuning = LodGlobalTuning.DEFAULTS;
        final Set<String> disabledBlocks = new LinkedHashSet<>();
        final Map<String, String> blockOverrides = new LinkedHashMap<>();
        final Map<String, LodRuleSpec> rulesByName = new LinkedHashMap<>();
    }

    private static void applyJsonOverlay(OverlayState state, String json, String sourceLabel) {
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            JsonElement rootEl = JsonParser.parseString(json);
            if (!rootEl.isJsonObject()) {
                throw new IllegalArgumentException("Micro-LOD config root must be a JSON object");
            }
            JsonObject root = rootEl.getAsJsonObject();
            if (root.get("globalTuning") instanceof JsonObject gtObj) {
                state.tuning = state.tuning.applyPatch(parseGlobalTuningPatch(gtObj));
            }
            state.disabledBlocks.addAll(readStringSet(root.get("disabledBlocks")));
            state.blockOverrides.putAll(readStringMap(root.get("blockOverrides")));

            if (root.get("rules") instanceof JsonArray rulesArr) {
                for (JsonElement el : rulesArr) {
                    if (el instanceof JsonObject obj) {
                        String name = optString(obj, "name");
                        if (name != null && !name.isBlank()) {
                            applyRulePatch(state, name, parseRulePatch(obj));
                        }
                    }
                }
            }
            if (root.get("profiles") instanceof JsonObject profObj) {
                for (Map.Entry<String, JsonElement> entry : profObj.entrySet()) {
                    if (entry.getValue() instanceof JsonObject obj) {
                        applyRulePatch(state, entry.getKey(), parseRulePatch(obj));
                    }
                }
            }
        } catch (JsonSyntaxException | IllegalArgumentException e) {
            LOG.warn("Ignoring invalid Micro-LOD JSON from {}: {}", sourceLabel, e.getMessage());
        }
    }

    private static void applyRulePatch(OverlayState state, String name, LodRuleSpec.Patch patch) {
        LodRuleSpec existing = state.rulesByName.get(name);
        state.rulesByName.put(name, existing != null
                ? existing.applyPatch(patch)
                : LodRuleSpec.fromPatch(name, patch));
    }

    private static LodGlobalTuning.Patch parseGlobalTuningPatch(JsonObject obj) {
        return new LodGlobalTuning.Patch(
                optFloat(obj, "elevGainMin"),
                optFloat(obj, "elevGainMax"),
                optFloat(obj, "elevSlope"),
                optFloat(obj, "octaveRatio"),
                optInt(obj, "ditherHalfBand"),
                optFloat(obj, "solidifyFogWeight"),
                optFloat(obj, "solidifyAlphaBoost"),
                optFloat(obj, "foliageHoleBlurNearDist"),
                optFloat(obj, "foliageHoleBlurFarDist")
        );
    }

    private static LodRuleSpec.Patch parseRulePatch(JsonObject obj) {
        LodRuleSpec.MatchCriteria match = obj.get("match") instanceof JsonObject mObj
                ? parseMatchCriteria(mObj)
                : null;
        return LodRuleSpec.Patch.of(
                optBool(obj, "enabled"),
                match,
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
                optBool(obj, "solidifyPreblend"),
                readStringSet(obj.get("excludeBlocks"))
        );
    }

    private static LodRuleSpec.MatchCriteria parseMatchCriteria(JsonObject mObj) {
        Set<ModelPrototype> prototypes = new LinkedHashSet<>();
        if (mObj.get("modelPrototypes") instanceof JsonArray arr) {
            for (JsonElement item : arr) {
                if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                    try {
                        prototypes.add(ModelPrototype.valueOf(
                                item.getAsString().trim().toUpperCase(Locale.ROOT)));
                    } catch (IllegalArgumentException e) {
                        LOG.warn("Ignoring unknown ModelPrototype '{}'", item.getAsString());
                    }
                }
            }
        }
        return new LodRuleSpec.MatchCriteria(
                readStringSet(mObj.get("blocks")),
                readStringSet(mObj.get("tags")),
                prototypes,
                readStringSet(mObj.get("renderLayers")),
                optBool(mObj, "emissive"),
                optBool(mObj, "chain1d"),
                optInt(mObj, "minShellDepth"),
                optInt(mObj, "maxShellDepth")
        );
    }

    private static Integer optActionFlags(JsonElement raw) {
        if (!(raw instanceof JsonArray arr)) {
            return null;
        }
        int flags = 0;
        for (JsonElement item : arr) {
            if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString()) {
                flags |= switch (item.getAsString()) {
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

    private static Integer optPlaneCollapseMode(JsonElement raw) {
        if (raw == null || !raw.isJsonPrimitive()) {
            return null;
        }
        if (raw.getAsJsonPrimitive().isNumber()) {
            return raw.getAsInt();
        }
        if (raw.getAsJsonPrimitive().isString()) {
            return switch (raw.getAsString()) {
                case "cross" -> LodProfileLayout.PLANE_COLLAPSE_CROSS;
                case "crop_grid" -> LodProfileLayout.PLANE_COLLAPSE_CROP_GRID;
                case "multiplane" -> LodProfileLayout.PLANE_COLLAPSE_MULTIPLANE;
                default -> LodProfileLayout.PLANE_COLLAPSE_NONE;
            };
        }
        return null;
    }

    private static String optString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()
                ? el.getAsString().trim()
                : null;
    }

    private static Integer optInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsInt() : null;
    }

    private static Float optFloat(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber() ? el.getAsFloat() : null;
    }

    private static Boolean optBool(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isBoolean() ? el.getAsBoolean() : null;
    }

    private static Set<String> readStringSet(JsonElement raw) {
        if (!(raw instanceof JsonArray arr)) {
            return Set.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (JsonElement el : arr) {
            if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                String s = el.getAsString().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return Set.copyOf(out);
    }

    private static Map<String, String> readStringMap(JsonElement raw) {
        if (!(raw instanceof JsonObject obj)) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            JsonElement val = entry.getValue();
            if (val.isJsonPrimitive() && val.getAsJsonPrimitive().isString()) {
                out.put(entry.getKey().trim(), val.getAsString().trim());
            }
        }
        return Map.copyOf(out);
    }
}
