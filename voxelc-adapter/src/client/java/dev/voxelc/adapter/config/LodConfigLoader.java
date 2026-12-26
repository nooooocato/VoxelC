package dev.voxelc.adapter.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.lod.CompiledLodPolicyTable;
import dev.voxelc.lod.LodPolicyCompiler;
import dev.voxelc.lod.Stream1LodConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-tier data-driven LOD configuration loader ({@code [DEC-20261212-01]} FR-4):
 *
 * <ul>
 *   <li>Tier 1: Resource-pack {@code assets/<ns>/voxelc/stream1_lod.json} + {@code #voxelc:*} tags.
 *   <li>Tier 2: User/curator cold-reload {@code config/voxelc/lod_policy.json} validated through
 *       {@link LodPolicyCompiler} (enforcing {@code K3b} frontier ordering).
 * </ul>
 */
public final class LodConfigLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-LodConfig");

    /** Resource-pack path suffix under {@code assets/<ns>/}. */
    public static final String STREAM1_LOD_RESOURCE_PATH = "voxelc/stream1_lod.json";

    private LodConfigLoader() {}

    /**
     * Loads and merges all Tier-1 {@code assets/<ns>/voxelc/stream1_lod.json} overlays from {@code
     * resourceManager}, then applies Tier-2 {@link CompiledLodPolicyTable} invariants.
     */
    public static Stream1LodConfig loadStream1Config(
            ResourceManager resourceManager, CompiledLodPolicyTable policyTable) {
        Stream1LodConfig.Builder builder = Stream1LodConfig.builder();
        if (resourceManager != null) {
            try {
                Map<Identifier, Resource> resources =
                        resourceManager.listResources(
                                "voxelc",
                                id -> id != null && id.getPath().equals(STREAM1_LOD_RESOURCE_PATH));
                for (Map.Entry<Identifier, Resource> entry : resources.entrySet()) {
                    try (var reader =
                            new InputStreamReader(
                                    entry.getValue().open(), StandardCharsets.UTF_8)) {
                        JsonElement el = JsonParser.parseReader(reader);
                        if (el != null && el.isJsonObject()) {
                            applyStream1JsonObject(el.getAsJsonObject(), builder);
                        }
                    } catch (Exception ex) {
                        LOGGER.warn(
                                "VoxelC ignored invalid Stream-1 LOD config {}: {}",
                                entry.getKey(),
                                ex.getMessage());
                    }
                }
            } catch (Exception ex) {
                LOGGER.warn(
                        "VoxelC failed to enumerate resource-pack stream1_lod.json files: {}",
                        ex.getMessage());
            }
        }
        applyPolicyTableOverrides(policyTable, builder);
        return builder.build();
    }

    /**
     * Parses a Tier-1 {@code stream1_lod.json} document and fuses it with an optional Tier-2 {@link
     * CompiledLodPolicyTable} (pure headless entry point for tests and offline tools).
     */
    public static Stream1LodConfig parseStream1Json(
            String rawJson, CompiledLodPolicyTable policyTable) {
        Stream1LodConfig.Builder builder = Stream1LodConfig.builder();
        if (rawJson != null && !rawJson.isBlank()) {
            try {
                JsonElement el = JsonParser.parseString(rawJson);
                if (el != null && el.isJsonObject()) {
                    applyStream1JsonObject(el.getAsJsonObject(), builder);
                }
            } catch (Exception ex) {
                LOGGER.warn("VoxelC ignored malformed stream1_lod.json: {}", ex.getMessage());
            }
        }
        applyPolicyTableOverrides(policyTable, builder);
        return builder.build();
    }

    /**
     * Loads Tier-2 {@code config/voxelc/lod_policy.json} via {@link GsonConfigStore} and {@link
     * LodPolicyCompiler}.
     */
    public static LodPolicyCompiler.CompileResult loadPolicyFile(
            Path policyPath, int vanillaRdChunks, boolean isCeilingDimension) {
        return GsonConfigStore.loadLodPolicy(policyPath, vanillaRdChunks, isCeilingDimension);
    }

    private static void applyPolicyTableOverrides(
            CompiledLodPolicyTable policyTable, Stream1LodConfig.Builder builder) {
        if (policyTable == null) {
            return;
        }
        builder.solidifyFarMeters(policyTable.solidifyFarMeters());
        builder.vineRetractionMode(policyTable.vineRetractionMode());
        builder.frontierFractions(
                policyTable.holeFillStartFraction(),
                policyTable.holeFillEndFraction(),
                policyTable.shell1CullFraction());
    }

    private static void applyStream1JsonObject(JsonObject root, Stream1LodConfig.Builder builder) {
        if (root.has("vineMode") && root.get("vineMode").isJsonPrimitive()) {
            String rawMode = root.get("vineMode").getAsString().trim().toUpperCase(Locale.ROOT);
            if ("V2".equals(rawMode)
                    || "V2_WHOLE_STRAND".equals(rawMode)
                    || "WHOLE_STRAND".equals(rawMode)) {
                builder.vineRetractionMode(Stream1LodConfig.VineRetractionMode.V2_WHOLE_STRAND);
            } else if ("V1".equals(rawMode)
                    || "V1_ANCHOR_RETRACT".equals(rawMode)
                    || "ANCHOR_RETRACT".equals(rawMode)) {
                builder.vineRetractionMode(Stream1LodConfig.VineRetractionMode.V1_ANCHOR_RETRACT);
            } else if ("MERGE".equals(rawMode)
                    || "MERGE_TILING".equals(rawMode)
                    || "PHASE4C_MERGE_TILING".equals(rawMode)) {
                builder.vineRetractionMode(
                        Stream1LodConfig.VineRetractionMode.PHASE4C_MERGE_TILING);
            }
        }
        readOptionalFloat(root, "vineChainMeters", builder::vineChainMeters);
        readOptionalFloat(root, "crossSecondaryMeters", builder::crossSecondaryMeters);
        if (root.has("cropPrimaryMeters") || root.has("cropSecondaryMeters")) {
            float p =
                    readFloatOr(
                            root,
                            "cropPrimaryMeters",
                            Stream1LodConfig.DEFAULTS.cropPrimaryMeters());
            float s =
                    readFloatOr(
                            root,
                            "cropSecondaryMeters",
                            Stream1LodConfig.DEFAULTS.cropSecondaryMeters());
            builder.cropMeters(p, s);
        }
        readOptionalFloat(root, "fireOuterMeters", builder::fireOuterMeters);
        readOptionalFloat(root, "distinctGlassInnerMeters", builder::distinctGlassInnerMeters);
        readOptionalFloat(root, "shell1BackplateMeters", builder::shell1BackplateMeters);
        readOptionalFloat(root, "solidifyFarMeters", builder::solidifyFarMeters);

        if (root.has("disabledBlocks") && root.get("disabledBlocks").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("disabledBlocks");
            for (JsonElement el : arr) {
                if (el != null && el.isJsonPrimitive()) {
                    builder.addDisabledBlock(el.getAsString());
                }
            }
        }
        if (root.has("disabledTags") && root.get("disabledTags").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("disabledTags");
            for (JsonElement el : arr) {
                if (el != null && el.isJsonPrimitive()) {
                    builder.addDisabledTag(el.getAsString());
                }
            }
        }
        if (root.has("disableVolumetricTags") && root.get("disableVolumetricTags").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("disableVolumetricTags");
            for (JsonElement el : arr) {
                if (el != null && el.isJsonPrimitive()) {
                    builder.addDisableVolumetricTag(el.getAsString());
                }
            }
        }
        if (root.has("blockSurvivalMeters") && root.get("blockSurvivalMeters").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e :
                    root.getAsJsonObject("blockSurvivalMeters").entrySet()) {
                if (e.getValue() != null
                        && e.getValue().isJsonPrimitive()
                        && e.getValue().getAsJsonPrimitive().isNumber()) {
                    builder.putBlockSurvivalOverride(e.getKey(), e.getValue().getAsFloat());
                }
            }
        }
        if (root.has("tagSurvivalMeters") && root.get("tagSurvivalMeters").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e :
                    root.getAsJsonObject("tagSurvivalMeters").entrySet()) {
                if (e.getValue() != null
                        && e.getValue().isJsonPrimitive()
                        && e.getValue().getAsJsonPrimitive().isNumber()) {
                    builder.putTagSurvivalOverride(e.getKey(), e.getValue().getAsFloat());
                }
            }
        }
    }

    @FunctionalInterface
    private interface FloatConsumer {
        void accept(float value);
    }

    private static void readOptionalFloat(JsonObject root, String key, FloatConsumer sink) {
        if (root.has(key)
                && root.get(key).isJsonPrimitive()
                && root.get(key).getAsJsonPrimitive().isNumber()) {
            sink.accept(root.get(key).getAsFloat());
        }
    }

    private static float readFloatOr(JsonObject root, String key, float fallback) {
        if (root.has(key)
                && root.get(key).isJsonPrimitive()
                && root.get(key).getAsJsonPrimitive().isNumber()) {
            return root.get(key).getAsFloat();
        }
        return fallback;
    }
}
