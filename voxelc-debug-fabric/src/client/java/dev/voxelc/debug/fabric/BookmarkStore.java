package dev.voxelc.debug.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Persistent scene bookmark store backed by {@code <gameDir>/voxelc-automation/bookmarks.json},
 * shared across {@code /voxelc bookmark}, {@code F6} quick-save, and HTTP/CLI surfaces.
 */
public final class BookmarkStore {

    /** File name under {@code <gameDir>/voxelc-automation/}. */
    public static final String BOOKMARKS_FILE_NAME = "bookmarks.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /**
     * Named deterministic scene bookmark.
     *
     * @param id           unique bookmark identifier
     * @param description  human-readable scene note
     * @param pose         deterministic camera pose &amp; environment lock spec
     * @param heldItemSpec optional item ID to equip on goto (empty if unchanged)
     */
    public record SceneBookmark(
            String id,
            String description,
            PoseLockState.PoseSpec pose,
            String heldItemSpec
    ) {
        /** Validates and normalizes components. */
        public SceneBookmark {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("Bookmark id must not be blank");
            }
            id = id.trim();
            description = Objects.requireNonNullElse(description, "");
            Objects.requireNonNull(pose, "pose");
            heldItemSpec = Objects.requireNonNullElse(heldItemSpec, "");
        }
    }

    private final Path gameDir;
    private final Map<String, SceneBookmark> bookmarks = new LinkedHashMap<>();

    /**
     * Opens (and loads if present) the bookmark store under {@code gameDir}.
     *
     * @param gameDir Minecraft game directory (nullable for in-memory only tests)
     */
    public BookmarkStore(Path gameDir) {
        this.gameDir = gameDir;
        loadFromDisk();
    }

    /**
     * Resolves {@code <gameDir>/voxelc-automation/bookmarks.json}.
     *
     * @param gameDir Minecraft game directory
     * @return bookmark JSON path
     */
    public static Path bookmarksFilePath(Path gameDir) {
        return Objects.requireNonNull(gameDir, "gameDir")
                .resolve(InstanceDiscoveryManager.AUTOMATION_DIR_NAME)
                .resolve(BOOKMARKS_FILE_NAME);
    }

    /** Saves or overwrites {@code bookmark} and persists to disk. */
    public synchronized void put(SceneBookmark bookmark) {
        Objects.requireNonNull(bookmark, "bookmark");
        bookmarks.put(bookmark.id(), bookmark);
        saveToDisk();
    }

    /** Registers all testbench preset bookmarks and persists to disk. */
    public synchronized void registerPresets(List<RenderTestbenchBuilder.PresetBookmark> presets) {
        if (presets == null || presets.isEmpty()) {
            return;
        }
        for (RenderTestbenchBuilder.PresetBookmark preset : presets) {
            bookmarks.put(preset.id(), new SceneBookmark(
                    preset.id(), preset.description(), preset.pose(), preset.heldItemSpec()));
        }
        saveToDisk();
    }

    /** Seeds any missing default bookmarks without overwriting existing user entries. */
    public synchronized void seedMissing(List<SceneBookmark> defaults) {
        if (defaults == null || defaults.isEmpty()) {
            return;
        }
        boolean changed = false;
        for (SceneBookmark bm : defaults) {
            if (!bookmarks.containsKey(bm.id())) {
                bookmarks.put(bm.id(), bm);
                changed = true;
            }
        }
        if (changed) {
            saveToDisk();
        }
    }

    /** Looks up a bookmark by {@code id}. */
    public synchronized Optional<SceneBookmark> get(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(bookmarks.get(id.trim()));
    }

    /** Returns an immutable snapshot of all stored bookmarks in insertion order. */
    public synchronized List<SceneBookmark> listAll() {
        return List.copyOf(bookmarks.values());
    }

    /** Deletes a bookmark by {@code id}; returns {@code true} if it existed. */
    public synchronized boolean delete(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        boolean removed = bookmarks.remove(id.trim()) != null;
        if (removed) {
            saveToDisk();
        }
        return removed;
    }

    private void loadFromDisk() {
        if (gameDir == null) {
            return;
        }
        Path file = bookmarksFilePath(gameDir);
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                    .getAsJsonObject();
            JsonArray arr = root.has("bookmarks") && root.get("bookmarks").isJsonArray()
                    ? root.getAsJsonArray("bookmarks")
                    : new JsonArray();
            for (JsonElement elem : arr) {
                if (!elem.isJsonObject()) {
                    continue;
                }
                SceneBookmark bm = fromJson(elem.getAsJsonObject());
                bookmarks.put(bm.id(), bm);
            }
        } catch (IOException | RuntimeException _) {
            // Keep empty store if file is unreadable
        }
    }

    private void saveToDisk() {
        if (gameDir == null) {
            return;
        }
        Path file = bookmarksFilePath(gameDir);
        try {
            Files.createDirectories(file.getParent());
            JsonObject root = new JsonObject();
            JsonArray arr = new JsonArray();
            for (SceneBookmark bm : bookmarks.values()) {
                arr.add(toJson(bm));
            }
            root.add("bookmarks", arr);
            Path tmp = file.resolveSibling(BOOKMARKS_FILE_NAME + ".tmp");
            Files.writeString(tmp, GSON.toJson(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException _) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException _) {
            // Non-fatal in read-only environments
        }
    }

    /** Serializes a single bookmark to JSON. */
    public static JsonObject toJson(SceneBookmark bm) {
        JsonObject obj = new JsonObject();
        obj.addProperty("id", bm.id());
        obj.addProperty("description", bm.description());
        obj.addProperty("heldItemSpec", bm.heldItemSpec());
        PoseLockState.PoseSpec p = bm.pose();
        JsonObject poseObj = new JsonObject();
        poseObj.addProperty("x", p.x());
        poseObj.addProperty("y", p.y());
        poseObj.addProperty("z", p.z());
        poseObj.addProperty("yaw", p.yaw());
        poseObj.addProperty("pitch", p.pitch());
        if (p.fov() != null) {
            poseObj.addProperty("fov", p.fov());
        }
        if (p.cameraType() != null) {
            poseObj.addProperty("cameraType", p.cameraType());
        }
        if (p.timeOfDay() != null) {
            poseObj.addProperty("timeOfDay", p.timeOfDay());
        }
        if (p.weather() != null) {
            poseObj.addProperty("weather", p.weather());
        }
        if (p.tickFreeze() != null) {
            poseObj.addProperty("tickFreeze", p.tickFreeze());
        }
        if (p.frozenElapsedSeconds() != null) {
            poseObj.addProperty("frozenElapsedSeconds", p.frozenElapsedSeconds());
        }
        if (p.dimension() != null) {
            poseObj.addProperty("dimension", p.dimension());
        }
        if (p.biome() != null) {
            poseObj.addProperty("biome", p.biome());
        }
        if (p.immersion() != null) {
            poseObj.addProperty("immersion", p.immersion());
        }
        if (!p.statusEffects().isEmpty()) {
            JsonArray effects = new JsonArray();
            for (String effect : p.statusEffects()) {
                effects.add(effect);
            }
            poseObj.add("statusEffects", effects);
        }
        obj.add("pose", poseObj);
        return obj;
    }

    private static SceneBookmark fromJson(JsonObject obj) {
        String id = obj.get("id").getAsString();
        String desc = obj.has("description") && !obj.get("description").isJsonNull()
                ? obj.get("description").getAsString() : "";
        String held = obj.has("heldItemSpec") && !obj.get("heldItemSpec").isJsonNull()
                ? obj.get("heldItemSpec").getAsString() : "";
        JsonObject p = obj.getAsJsonObject("pose");
        List<String> effects = new ArrayList<>();
        if (p.has("statusEffects") && p.get("statusEffects").isJsonArray()) {
            for (JsonElement elem : p.getAsJsonArray("statusEffects")) {
                if (elem != null && !elem.isJsonNull()) {
                    effects.add(elem.getAsString());
                }
            }
        }
        PoseLockState.PoseSpec pose = new PoseLockState.PoseSpec(
                p.get("x").getAsDouble(),
                p.get("y").getAsDouble(),
                p.get("z").getAsDouble(),
                p.get("yaw").getAsFloat(),
                p.get("pitch").getAsFloat(),
                p.has("fov") && !p.get("fov").isJsonNull() ? p.get("fov").getAsInt() : null,
                p.has("cameraType") && !p.get("cameraType").isJsonNull() ? p.get("cameraType").getAsString() : null,
                p.has("timeOfDay") && !p.get("timeOfDay").isJsonNull() ? p.get("timeOfDay").getAsLong() : null,
                p.has("weather") && !p.get("weather").isJsonNull() ? p.get("weather").getAsString() : null,
                p.has("tickFreeze") && !p.get("tickFreeze").isJsonNull() ? p.get("tickFreeze").getAsBoolean() : null,
                p.has("frozenElapsedSeconds") && !p.get("frozenElapsedSeconds").isJsonNull()
                        ? p.get("frozenElapsedSeconds").getAsFloat() : null,
                p.has("dimension") && !p.get("dimension").isJsonNull() ? p.get("dimension").getAsString() : null,
                p.has("biome") && !p.get("biome").isJsonNull() ? p.get("biome").getAsString() : null,
                p.has("immersion") && !p.get("immersion").isJsonNull() ? p.get("immersion").getAsString() : null,
                effects);
        return new SceneBookmark(id, desc, pose, held);
    }

    /** Returns all bookmark IDs in deterministic order. */
    public synchronized List<String> listIds() {
        List<String> ids = new ArrayList<>(bookmarks.size());
        ids.addAll(bookmarks.keySet());
        return List.copyOf(ids);
    }
}
