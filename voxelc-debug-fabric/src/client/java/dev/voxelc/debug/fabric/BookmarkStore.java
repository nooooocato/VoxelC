package dev.voxelc.debug.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.core.visibility.RenderDebugFilter;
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
     * Detached FreeCam eye pose &amp; speed persisted inside {@link InspectionState}.
     *
     * @param x FreeCam eye X
     * @param y FreeCam eye Y
     * @param z FreeCam eye Z
     * @param yaw FreeCam yaw in degrees
     * @param pitch FreeCam pitch in degrees
     * @param speed FreeCam flight speed in blocks/s
     */
    public record FreeCamPose(double x, double y, double z, float yaw, float pitch, double speed) {
        /** Validates finite coordinates/angles and positive flight speed. */
        public FreeCamPose {
            if (!Double.isFinite(x)
                    || !Double.isFinite(y)
                    || !Double.isFinite(z)
                    || !Float.isFinite(yaw)
                    || !Float.isFinite(pitch)
                    || !Double.isFinite(speed)
                    || speed <= 0.0) {
                throw new IllegalArgumentException(
                        "FreeCamPose coordinates/angles must be finite and speed > 0");
            }
        }
    }

    /**
     * Serializable snapshot of {@link RenderDebugFilter} fields for 1:1 inspection bookmark
     * restore.
     *
     * @param lodMask 5-bit LOD visibility mask ({@code LOD 0..4})
     * @param includeFine1m whether {@code LOD 1} {@code fine1m} sections render
     * @param include2m whether {@code LOD 1} coarse {@code 2m} sections render
     * @param stream0 whether Stream 0 voxel passes execute
     * @param stream1 whether Stream 1 general passes execute
     */
    public record RenderFilterSpec(
            int lodMask,
            boolean includeFine1m,
            boolean include2m,
            boolean stream0,
            boolean stream1) {
        /** Normalizes {@code lodMask} to 5 bits. */
        public RenderFilterSpec {
            lodMask = lodMask & RenderDebugFilter.ALL_LOD_MASK;
        }

        /**
         * Converts a runtime {@link RenderDebugFilter} into a serializable {@link
         * RenderFilterSpec}.
         */
        public static RenderFilterSpec fromFilter(RenderDebugFilter filter) {
            RenderDebugFilter f = filter != null ? filter : RenderDebugFilter.ALL;
            return new RenderFilterSpec(
                    f.lodMask5(),
                    f.allowLod1Fine1m(),
                    f.allowLod1Coarse2m(),
                    f.allowStream0Voxel(),
                    f.allowStream1General());
        }

        /** Converts this spec back into an immutable {@link RenderDebugFilter}. */
        public RenderDebugFilter toFilter() {
            return new RenderDebugFilter(lodMask, includeFine1m, include2m, stream0, stream1);
        }
    }

    /**
     * Optional inspection state capturing player anchor, Streaming Freeze, Detached FreeCam pose,
     * and {@link RenderDebugFilter} for 1:1 WYSIWYG {@code F6} / {@code goto} fidelity.
     *
     * @param playerAnchorPose safe player entity anchor pose (never the detached FreeCam void
     *     coord)
     * @param streamingFrozen whether Streaming Freeze ({@code F7}) was active when saved
     * @param freecamEnabled whether Detached Inspection FreeCam was active when saved
     * @param freecamPose detached FreeCam eye pose &amp; speed (nullable when FreeCam was inactive)
     * @param renderDebugFilter active {@link RenderDebugFilter} flags when saved
     */
    public record InspectionState(
            PoseLockState.PoseSpec playerAnchorPose,
            boolean streamingFrozen,
            boolean freecamEnabled,
            FreeCamPose freecamPose,
            RenderFilterSpec renderDebugFilter) {
        /** Normalizes required anchor pose and default render filter. */
        public InspectionState {
            Objects.requireNonNull(playerAnchorPose, "playerAnchorPose");
            renderDebugFilter =
                    renderDebugFilter != null
                            ? renderDebugFilter
                            : RenderFilterSpec.fromFilter(RenderDebugFilter.ALL);
        }
    }

    /**
     * Named deterministic scene bookmark.
     *
     * @param id unique bookmark identifier
     * @param description human-readable scene note
     * @param pose deterministic camera pose &amp; environment lock spec
     * @param heldItemSpec optional item ID to equip on goto (empty if unchanged)
     * @param inspectionState optional Freeze / FreeCam / RenderFilter state (nullable for legacy
     *     bookmarks)
     */
    public record SceneBookmark(
            String id,
            String description,
            PoseLockState.PoseSpec pose,
            String heldItemSpec,
            InspectionState inspectionState) {
        /** Backwards-compatible 4-arg constructor without {@code inspectionState}. */
        public SceneBookmark(
                String id, String description, PoseLockState.PoseSpec pose, String heldItemSpec) {
            this(id, description, pose, heldItemSpec, null);
        }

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
            bookmarks.put(
                    preset.id(),
                    new SceneBookmark(
                            preset.id(),
                            preset.description(),
                            preset.pose(),
                            preset.heldItemSpec()));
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
            JsonObject root =
                    JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            JsonArray arr =
                    root.has("bookmarks") && root.get("bookmarks").isJsonArray()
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
                Files.move(
                        tmp,
                        file,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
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
        obj.add("pose", poseToJson(bm.pose()));
        InspectionState ins = bm.inspectionState();
        if (ins != null) {
            JsonObject insObj = new JsonObject();
            insObj.add("playerAnchorPose", poseToJson(ins.playerAnchorPose()));
            insObj.addProperty("streamingFrozen", ins.streamingFrozen());
            insObj.addProperty("freecamEnabled", ins.freecamEnabled());
            if (ins.freecamPose() != null) {
                FreeCamPose fc = ins.freecamPose();
                JsonObject fcObj = new JsonObject();
                fcObj.addProperty("x", fc.x());
                fcObj.addProperty("y", fc.y());
                fcObj.addProperty("z", fc.z());
                fcObj.addProperty("yaw", fc.yaw());
                fcObj.addProperty("pitch", fc.pitch());
                fcObj.addProperty("speed", fc.speed());
                insObj.add("freecamPose", fcObj);
            }
            if (ins.renderDebugFilter() != null) {
                RenderFilterSpec rf = ins.renderDebugFilter();
                JsonObject rfObj = new JsonObject();
                rfObj.addProperty("lodMask", rf.lodMask());
                rfObj.addProperty("includeFine1m", rf.includeFine1m());
                rfObj.addProperty("include2m", rf.include2m());
                rfObj.addProperty("stream0", rf.stream0());
                rfObj.addProperty("stream1", rf.stream1());
                insObj.add("renderDebugFilter", rfObj);
            }
            obj.add("inspectionState", insObj);
        }
        return obj;
    }

    private static JsonObject poseToJson(PoseLockState.PoseSpec p) {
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
        if (p.zoomFactor() != null) {
            poseObj.addProperty("zoomFactor", p.zoomFactor());
        }
        if (p.fovModifier() != null) {
            poseObj.addProperty("fovModifier", p.fovModifier());
        }
        return poseObj;
    }

    private static SceneBookmark fromJson(JsonObject obj) {
        String id = obj.get("id").getAsString();
        String desc =
                obj.has("description") && !obj.get("description").isJsonNull()
                        ? obj.get("description").getAsString()
                        : "";
        String held =
                obj.has("heldItemSpec") && !obj.get("heldItemSpec").isJsonNull()
                        ? obj.get("heldItemSpec").getAsString()
                        : "";
        PoseLockState.PoseSpec pose = poseFromJson(obj.getAsJsonObject("pose"));
        InspectionState inspectionState = null;
        if (obj.has("inspectionState") && obj.get("inspectionState").isJsonObject()) {
            inspectionState = inspectionStateFromJson(obj.getAsJsonObject("inspectionState"), pose);
        }
        return new SceneBookmark(id, desc, pose, held, inspectionState);
    }

    private static PoseLockState.PoseSpec poseFromJson(JsonObject p) {
        List<String> effects = new ArrayList<>();
        if (p.has("statusEffects") && p.get("statusEffects").isJsonArray()) {
            for (JsonElement elem : p.getAsJsonArray("statusEffects")) {
                if (elem != null && !elem.isJsonNull()) {
                    effects.add(elem.getAsString());
                }
            }
        }
        return new PoseLockState.PoseSpec(
                p.get("x").getAsDouble(),
                p.get("y").getAsDouble(),
                p.get("z").getAsDouble(),
                p.get("yaw").getAsFloat(),
                p.get("pitch").getAsFloat(),
                p.has("fov") && !p.get("fov").isJsonNull() ? p.get("fov").getAsInt() : null,
                p.has("cameraType") && !p.get("cameraType").isJsonNull()
                        ? p.get("cameraType").getAsString()
                        : null,
                p.has("timeOfDay") && !p.get("timeOfDay").isJsonNull()
                        ? p.get("timeOfDay").getAsLong()
                        : null,
                p.has("weather") && !p.get("weather").isJsonNull()
                        ? p.get("weather").getAsString()
                        : null,
                p.has("tickFreeze") && !p.get("tickFreeze").isJsonNull()
                        ? p.get("tickFreeze").getAsBoolean()
                        : null,
                p.has("frozenElapsedSeconds") && !p.get("frozenElapsedSeconds").isJsonNull()
                        ? p.get("frozenElapsedSeconds").getAsFloat()
                        : null,
                p.has("dimension") && !p.get("dimension").isJsonNull()
                        ? p.get("dimension").getAsString()
                        : null,
                p.has("biome") && !p.get("biome").isJsonNull()
                        ? p.get("biome").getAsString()
                        : null,
                p.has("immersion") && !p.get("immersion").isJsonNull()
                        ? p.get("immersion").getAsString()
                        : null,
                effects,
                p.has("zoomFactor") && !p.get("zoomFactor").isJsonNull()
                        ? p.get("zoomFactor").getAsFloat()
                        : null,
                p.has("fovModifier") && !p.get("fovModifier").isJsonNull()
                        ? p.get("fovModifier").getAsFloat()
                        : null);
    }

    private static InspectionState inspectionStateFromJson(
            JsonObject ins, PoseLockState.PoseSpec fallbackPose) {
        PoseLockState.PoseSpec anchorPose =
                ins.has("playerAnchorPose") && ins.get("playerAnchorPose").isJsonObject()
                        ? poseFromJson(ins.getAsJsonObject("playerAnchorPose"))
                        : fallbackPose;
        boolean frozen =
                ins.has("streamingFrozen")
                        && !ins.get("streamingFrozen").isJsonNull()
                        && ins.get("streamingFrozen").getAsBoolean();
        boolean freecam =
                ins.has("freecamEnabled")
                        && !ins.get("freecamEnabled").isJsonNull()
                        && ins.get("freecamEnabled").getAsBoolean();
        FreeCamPose freecamPose = null;
        if (ins.has("freecamPose") && ins.get("freecamPose").isJsonObject()) {
            JsonObject fc = ins.getAsJsonObject("freecamPose");
            double speed =
                    fc.has("speed") && !fc.get("speed").isJsonNull()
                            ? fc.get("speed").getAsDouble()
                            : 24.0;
            freecamPose =
                    new FreeCamPose(
                            fc.get("x").getAsDouble(),
                            fc.get("y").getAsDouble(),
                            fc.get("z").getAsDouble(),
                            fc.get("yaw").getAsFloat(),
                            fc.get("pitch").getAsFloat(),
                            speed);
        }
        RenderFilterSpec filterSpec = RenderFilterSpec.fromFilter(RenderDebugFilter.ALL);
        if (ins.has("renderDebugFilter") && ins.get("renderDebugFilter").isJsonObject()) {
            JsonObject rf = ins.getAsJsonObject("renderDebugFilter");
            int mask =
                    rf.has("lodMask") && !rf.get("lodMask").isJsonNull()
                            ? rf.get("lodMask").getAsInt()
                            : RenderDebugFilter.ALL_LOD_MASK;
            boolean fine1m =
                    !rf.has("includeFine1m")
                            || rf.get("includeFine1m").isJsonNull()
                            || rf.get("includeFine1m").getAsBoolean();
            boolean coarse2m =
                    !rf.has("include2m")
                            || rf.get("include2m").isJsonNull()
                            || rf.get("include2m").getAsBoolean();
            boolean stream0 =
                    !rf.has("stream0")
                            || rf.get("stream0").isJsonNull()
                            || rf.get("stream0").getAsBoolean();
            boolean stream1 =
                    !rf.has("stream1")
                            || rf.get("stream1").isJsonNull()
                            || rf.get("stream1").getAsBoolean();
            filterSpec = new RenderFilterSpec(mask, fine1m, coarse2m, stream0, stream1);
        }
        return new InspectionState(anchorPose, frozen, freecam, freecamPose, filterSpec);
    }

    /** Returns all bookmark IDs in deterministic order. */
    public synchronized List<String> listIds() {
        List<String> ids = new ArrayList<>(bookmarks.size());
        ids.addAll(bookmarks.keySet());
        return List.copyOf(ids);
    }
}
