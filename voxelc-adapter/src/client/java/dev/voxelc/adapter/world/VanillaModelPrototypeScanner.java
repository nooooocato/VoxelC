package dev.voxelc.adapter.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import dev.voxelc.core.lod.ModelPrototype;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight Gson scanner over active resource packs' {@code assets/* /models/block/*.json}
 * {@code parent} inheritance chains and {@code assets/* /blockstates/*.json} primary model links.
 * Maps blocks to canonical {@link ModelPrototype} categories in O(1) after cache warmup.
 */
public final class VanillaModelPrototypeScanner {

    private static final Logger LOG = LoggerFactory.getLogger(VanillaModelPrototypeScanner.class);

    private static final Map<String, ModelPrototype> TERMINAL_PARENT_PROTOTYPES = Map.ofEntries(
            Map.entry("minecraft:block/leaves", ModelPrototype.CUBE_VOLUMETRIC),
            Map.entry("minecraft:block/cube_all_inner_faces", ModelPrototype.UNKNOWN),
            Map.entry("minecraft:block/cube_bottom_top_inner_faces", ModelPrototype.UNKNOWN),
            Map.entry("minecraft:block/cube_all", ModelPrototype.CUBE_GLASS),
            Map.entry("minecraft:block/cube", ModelPrototype.CUBE_GLASS),
            Map.entry("minecraft:block/cube_column", ModelPrototype.CUBE_GLASS),
            Map.entry("minecraft:block/tinted_cross", ModelPrototype.CROSS),
            Map.entry("minecraft:block/cross", ModelPrototype.CROSS),
            Map.entry("minecraft:block/cross_emissive", ModelPrototype.CROSS),
            Map.entry("minecraft:block/crop", ModelPrototype.CROP_GRID),
            Map.entry("minecraft:block/template_fire_floor", ModelPrototype.FIRE_MULTIPLANE),
            Map.entry("minecraft:block/template_fire_side", ModelPrototype.FIRE_MULTIPLANE),
            Map.entry("minecraft:block/template_fire_up", ModelPrototype.FIRE_MULTIPLANE),
            Map.entry("minecraft:block/template_fire_side_alt", ModelPrototype.FIRE_MULTIPLANE),
            Map.entry("minecraft:block/template_fire_up_alt", ModelPrototype.FIRE_MULTIPLANE),
            Map.entry("minecraft:block/vine", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/ladder", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/template_glass_pane_post", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/template_glass_pane_side", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/template_bars_post", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/template_bars_side", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/pointed_dripstone", ModelPrototype.CROSS),
            Map.entry("minecraft:block/sulfur_spike", ModelPrototype.CROSS),
            Map.entry("minecraft:block/template_chain", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/rail_flat", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/rail_raised_ne", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/rail_raised_sw", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/rail_curved", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/redstone_dust_side", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/redstone_dust_side_alt", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/redstone_dust_up", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/redstone_dust_dot", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/template_single_face", ModelPrototype.FLAT_SHEET),
            Map.entry("minecraft:block/carpet", ModelPrototype.PARTIAL_OVERLAY),
            Map.entry("minecraft:block/snow_height2", ModelPrototype.PARTIAL_OVERLAY),
            Map.entry("minecraft:block/template_leaf_litter_1", ModelPrototype.PARTIAL_OVERLAY),
            Map.entry("minecraft:block/lily_pad", ModelPrototype.PARTIAL_OVERLAY),
            Map.entry("minecraft:block/pink_petals_1", ModelPrototype.PARTIAL_OVERLAY)
    );

    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(Snapshot.EMPTY);
    private final ConcurrentHashMap<BlockState, ModelPrototype> blockStateCache = new ConcurrentHashMap<>();

    private record Snapshot(
            Map<String, String> modelParents,
            Map<String, ModelPrototype> elementPrototypes,
            Map<String, String> blockPrimaryModels
    ) {
        static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of());
    }

    /**
     * Builds an immutable {@link VanillaModelPrototypeScanner} directly from model JSON sources
     * (useful in headless unit tests).
     *
     * @param modelJsonById map of model ID (e.g. {@code "minecraft:block/wheat_stage7"}) to JSON text
     * @return populated scanner instance
     */
    public static VanillaModelPrototypeScanner fromModelJsons(Map<String, String> modelJsonById) {
        VanillaModelPrototypeScanner scanner = new VanillaModelPrototypeScanner();
        scanner.snapshot.set(buildSnapshot(modelJsonById, Map.of()));
        return scanner;
    }

    /**
     * Reloads {@code models/block/*.json} and {@code blockstates/*.json} from the active
     * Minecraft client's resource manager. Safe to invoke in headless tests.
     */
    public void reloadFromClient() {
        ResourceManager rm = null;
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null) {
                rm = mc.getResourceManager();
            }
        } catch (Throwable _) {
            // Headless unit test or early bootstrap.
        }
        reloadFromResourceManager(rm);
    }

    /**
     * Reloads {@code models/block/*.json} and {@code blockstates/*.json} from {@code resourceManager}.
     * Clears the block-state cache even when {@code resourceManager} is {@code null}.
     */
    public void reloadFromResourceManager(ResourceManager resourceManager) {
        blockStateCache.clear();
        if (resourceManager == null) {
            return;
        }
        try {
            Map<String, String> modelJsons = new HashMap<>();
            Map<Identifier, Resource> modelResources = resourceManager.listResources(
                    "models/block", id -> id.getPath().endsWith(".json"));
            for (Map.Entry<Identifier, Resource> entry : modelResources.entrySet()) {
                Identifier id = entry.getKey();
                String rel = id.getPath();
                if (rel.startsWith("models/") && rel.endsWith(".json")) {
                    String modelKey = id.getNamespace() + ":" + rel.substring("models/".length(), rel.length() - 5);
                    try (InputStream in = entry.getValue().open()) {
                        modelJsons.put(modelKey, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        LOG.debug("Skipping unreadable block model {}: {}", id, e.getMessage());
                    }
                }
            }

            Map<String, String> stateJsons = new HashMap<>();
            Map<Identifier, Resource> stateResources = resourceManager.listResources(
                    "blockstates", id -> id.getPath().endsWith(".json"));
            for (Map.Entry<Identifier, Resource> entry : stateResources.entrySet()) {
                Identifier id = entry.getKey();
                String rel = id.getPath();
                if (rel.startsWith("blockstates/") && rel.endsWith(".json")) {
                    String blockKey = id.getNamespace() + ":" + rel.substring("blockstates/".length(), rel.length() - 5);
                    try (InputStream in = entry.getValue().open()) {
                        stateJsons.put(blockKey, new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        LOG.debug("Skipping unreadable blockstate {}: {}", id, e.getMessage());
                    }
                }
            }
            snapshot.set(buildSnapshot(modelJsons, stateJsons));
        } catch (Throwable _) {
            // Headless unit test or early bootstrap.
        }
    }

    /**
     * Resolves and caches the {@link ModelPrototype} for {@code state} in O(1).
     */
    public ModelPrototype resolveBlockState(BlockState state) {
        if (state == null || state.isAir()) {
            return ModelPrototype.UNKNOWN;
        }
        return blockStateCache.computeIfAbsent(state, s -> {
            Block block = s.getBlock();
            String blockId = BuiltInRegistries.BLOCK.getKey(block).toString();
            ModelPrototype proto = resolveBlockPrototype(blockId);
            // Solid/opaque non-cutout cube_all blocks route to Stream 0 already; do not treat
            // opaque stone cubes as CUBE_GLASS even though both inherit block/cube_all.
            if (proto == ModelPrototype.CUBE_GLASS && s.isSolidRender()) {
                return ModelPrototype.UNKNOWN;
            }
            return proto;
        });
    }

    /** Resolves a block ID (e.g. {@code "minecraft:oak_leaves"}) via blockstate link -> model chain. */
    public ModelPrototype resolveBlockPrototype(String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return ModelPrototype.UNKNOWN;
        }
        Snapshot snap = snapshot.get();
        String normBlock = normalizeResourceId(blockId);
        String mappedModel = snap.blockPrimaryModels().get(normBlock);
        if (mappedModel != null) {
            ModelPrototype fromState = resolveModelPrototype(mappedModel);
            if (fromState != ModelPrototype.UNKNOWN) {
                return fromState;
            }
        }
        int colon = normBlock.indexOf(':');
        String ns = normBlock.substring(0, colon);
        String path = normBlock.substring(colon + 1);
        return resolveModelPrototype(ns + ":block/" + path);
    }

    /** Resolves a block model ID (e.g. {@code "minecraft:block/oak_leaves"}) along its {@code parent} chain. */
    public ModelPrototype resolveModelPrototype(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return ModelPrototype.UNKNOWN;
        }
        Snapshot snap = snapshot.get();
        String cursor = normalizeModelId(modelId);
        Set<String> visited = new HashSet<>();
        for (int depth = 0; depth < 32 && cursor != null; depth++) {
            ModelPrototype terminal = TERMINAL_PARENT_PROTOTYPES.get(cursor);
            if (terminal != null) {
                return terminal;
            }
            if (!visited.add(cursor)) {
                return ModelPrototype.UNKNOWN;
            }
            String nextParent = snap.modelParents().get(cursor);
            if (nextParent == null) {
                return snap.elementPrototypes().getOrDefault(cursor, ModelPrototype.UNKNOWN);
            }
            cursor = nextParent;
        }
        return ModelPrototype.UNKNOWN;
    }

    private static Snapshot buildSnapshot(
            Map<String, String> modelJsonById,
            Map<String, String> stateJsonById
    ) {
        Map<String, String> parents = new HashMap<>();
        Map<String, ModelPrototype> elemPrototypes = new HashMap<>();
        if (modelJsonById != null) {
            for (Map.Entry<String, String> entry : modelJsonById.entrySet()) {
                String modelId = normalizeModelId(entry.getKey());
                String parent = extractParentModel(entry.getValue());
                if (parent != null) {
                    parents.put(modelId, normalizeModelId(parent));
                } else {
                    ModelPrototype inferred = inferPrototypeFromElements(entry.getValue());
                    if (inferred != ModelPrototype.UNKNOWN) {
                        elemPrototypes.put(modelId, inferred);
                    }
                }
            }
        }
        Map<String, String> blockPrimary = new HashMap<>();
        if (stateJsonById != null) {
            for (Map.Entry<String, String> entry : stateJsonById.entrySet()) {
                String primaryModel = extractPrimaryModelFromBlockState(entry.getValue());
                if (primaryModel != null) {
                    blockPrimary.put(normalizeResourceId(entry.getKey()), normalizeModelId(primaryModel));
                }
            }
        }
        return new Snapshot(Map.copyOf(parents), Map.copyOf(elemPrototypes), Map.copyOf(blockPrimary));
    }

    private static ModelPrototype inferPrototypeFromElements(String json) {
        if (json == null || json.isBlank()) {
            return ModelPrototype.UNKNOWN;
        }
        try {
            if (!(JsonParser.parseString(json) instanceof JsonObject root)
                    || !(root.get("elements") instanceof JsonArray elements)
                    || elements.isEmpty()) {
                return ModelPrototype.UNKNOWN;
            }
            boolean hasRotatedDiagonal = false;
            boolean allFlatPlanes = true;
            boolean thinCenteredPillar = true;
            for (JsonElement el : elements) {
                if (!(el instanceof JsonObject obj)) {
                    continue;
                }
                if (obj.get("rotation") instanceof JsonObject rot
                        && rot.get("angle") instanceof JsonElement ang
                        && ang.isJsonPrimitive()
                        && Math.abs(Math.abs(ang.getAsFloat()) - 45.0f) < 1.0f) {
                    hasRotatedDiagonal = true;
                }
                float[] from = readVec3(obj.get("from"));
                float[] to = readVec3(obj.get("to"));
                if (from == null || to == null) {
                    continue;
                }
                float dx = Math.abs(to[0] - from[0]);
                float dy = Math.abs(to[1] - from[1]);
                float dz = Math.abs(to[2] - from[2]);
                if (dx > 0.25f && dy > 0.25f && dz > 0.25f) {
                    allFlatPlanes = false;
                }
                if (dx > 4.5f || dz > 4.5f || dy < 12.0f) {
                    thinCenteredPillar = false;
                }
            }
            if (hasRotatedDiagonal) {
                return ModelPrototype.CROSS;
            }
            if (thinCenteredPillar || allFlatPlanes) {
                return ModelPrototype.FLAT_SHEET;
            }
        } catch (JsonSyntaxException _) {
        }
        return ModelPrototype.UNKNOWN;
    }

    private static float[] readVec3(JsonElement el) {
        if (!(el instanceof JsonArray arr) || arr.size() < 3) {
            return null;
        }
        try {
            return new float[] {
                    arr.get(0).getAsFloat(),
                    arr.get(1).getAsFloat(),
                    arr.get(2).getAsFloat()
            };
        } catch (RuntimeException _) {
            return null;
        }
    }

    private static String extractParentModel(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement rootEl = JsonParser.parseString(json);
            if (rootEl instanceof JsonObject obj && obj.get("parent") instanceof JsonElement p
                    && p.isJsonPrimitive() && p.getAsJsonPrimitive().isString()) {
                return p.getAsString().trim();
            }
        } catch (JsonSyntaxException _) {
        }
        return null;
    }

    private static String extractPrimaryModelFromBlockState(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonElement rootEl = JsonParser.parseString(json);
            if (!(rootEl instanceof JsonObject root)) {
                return null;
            }
            if (root.get("variants") instanceof JsonObject variants) {
                for (Map.Entry<String, JsonElement> entry : variants.entrySet()) {
                    String model = extractModelFromVariantValue(entry.getValue());
                    if (model != null) {
                        return model;
                    }
                }
            }
            if (root.get("multipart") instanceof JsonArray multipart) {
                for (JsonElement part : multipart) {
                    if (part instanceof JsonObject partObj && partObj.has("apply")) {
                        String model = extractModelFromVariantValue(partObj.get("apply"));
                        if (model != null) {
                            return model;
                        }
                    }
                }
            }
        } catch (JsonSyntaxException _) {
        }
        return null;
    }

    private static String extractModelFromVariantValue(JsonElement el) {
        if (el instanceof JsonObject obj && obj.get("model") instanceof JsonElement m
                && m.isJsonPrimitive() && m.getAsJsonPrimitive().isString()) {
            return m.getAsString().trim();
        }
        if (el instanceof JsonArray arr && !arr.isEmpty()) {
            return extractModelFromVariantValue(arr.get(0));
        }
        return null;
    }

    private static String normalizeResourceId(String raw) {
        String s = Objects.requireNonNull(raw, "id").trim();
        return s.indexOf(':') >= 0 ? s : "minecraft:" + s;
    }

    private static String normalizeModelId(String raw) {
        String withNs = normalizeResourceId(raw);
        int colon = withNs.indexOf(':');
        String ns = withNs.substring(0, colon);
        String path = withNs.substring(colon + 1);
        return path.startsWith("block/") ? withNs : ns + ":block/" + path;
    }
}
