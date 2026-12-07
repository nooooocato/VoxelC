package dev.voxelc.debug.fabric;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Records and loads deterministic tick-level player/pose/hand/world-event traces persisted as
 * JSON Lines under {@code <gameDir>/voxelc-automation/traces/<name>.jsonl}.
 */
public final class TickTraceRecorder {

    /** Subdirectory name for trace JSONL files under {@code voxelc-automation/}. */
    public static final String TRACES_DIR_NAME = "traces";

    /** Trace file header capturing pre-recording world &amp; starting pose metadata. */
    public record TraceHeader(
            String traceName,
            String worldName,
            long recordedAtEpochMs,
            PoseLockState.PoseSpec startPose
    ) {
    }

    /** Single tick sample inside a trace recording. */
    public record TickFrame(
            int tickIndex,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            String heldItem,
            List<String> worldEvents
    ) {
        /** Normalizes nullable fields. */
        public TickFrame {
            heldItem = Objects.requireNonNullElse(heldItem, "minecraft:air");
            worldEvents = worldEvents != null ? List.copyOf(worldEvents) : List.of();
        }
    }

    /** Complete deserialized trace recording. */
    public record TraceRecording(TraceHeader header, List<TickFrame> frames) {
        /** Defensive copy of frame list. */
        public TraceRecording {
            Objects.requireNonNull(header, "header");
            frames = frames != null ? List.copyOf(frames) : List.of();
        }
    }

    private final Path gameDir;
    private boolean recording;
    private TraceHeader activeHeader;
    private final List<TickFrame> activeFrames = new ArrayList<>();

    /**
     * Creates a tick-trace recorder storing files under {@code gameDir}.
     *
     * @param gameDir Minecraft game directory
     */
    public TickTraceRecorder(Path gameDir) {
        this.gameDir = Objects.requireNonNull(gameDir, "gameDir");
    }

    /** Resolves {@code <gameDir>/voxelc-automation/traces/<safeName>.jsonl}. */
    public static Path traceFilePath(Path gameDir, String traceName) {
        String safe = sanitizeTraceName(traceName);
        return Objects.requireNonNull(gameDir, "gameDir")
                .resolve(InstanceDiscoveryManager.AUTOMATION_DIR_NAME)
                .resolve(TRACES_DIR_NAME)
                .resolve(safe + ".jsonl");
    }

    /** Lists all saved trace names (without {@code .jsonl} suffix). */
    public static List<String> listTraceNames(Path gameDir) {
        Path dir = Objects.requireNonNull(gameDir, "gameDir")
                .resolve(InstanceDiscoveryManager.AUTOMATION_DIR_NAME)
                .resolve(TRACES_DIR_NAME);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".jsonl"))
                    .map(n -> n.substring(0, n.length() - ".jsonl".length()))
                    .sorted()
                    .toList();
        } catch (IOException _) {
            return List.of();
        }
    }

    /** @return {@code true} while actively recording ticks. */
    public synchronized boolean isRecording() {
        return recording;
    }

    /** @return active trace name while recording, or empty string. */
    public synchronized String activeTraceName() {
        return recording && activeHeader != null ? activeHeader.traceName() : "";
    }

    /** Begins recording a new tick trace. */
    public synchronized void startRecording(
            String traceName,
            PoseLockState.PoseSpec startPose,
            String worldName) {
        String safe = sanitizeTraceName(traceName);
        this.activeHeader = new TraceHeader(
                safe,
                Objects.requireNonNullElse(worldName, ""),
                System.currentTimeMillis(),
                Objects.requireNonNull(startPose, "startPose"));
        this.activeFrames.clear();
        this.recording = true;
    }

    /** Appends one tick sample if recording is currently active. */
    public synchronized void recordTick(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            String heldItem,
            List<String> worldEvents) {
        if (!recording) {
            return;
        }
        activeFrames.add(new TickFrame(
                activeFrames.size(), x, y, z, yaw, pitch, heldItem, worldEvents));
    }

    /** Stops recording, writes the JSONL file to disk, and returns the saved file path. */
    public synchronized Path stopRecording() throws IOException {
        if (!recording || activeHeader == null) {
            throw new IllegalStateException("No tick trace recording is currently active");
        }
        Path file = traceFilePath(gameDir, activeHeader.traceName());
        Files.createDirectories(file.getParent());

        List<String> lines = new ArrayList<>(activeFrames.size() + 1);
        lines.add(serializeHeader(activeHeader).toString());
        for (TickFrame frame : activeFrames) {
            lines.add(serializeFrame(frame).toString());
        }
        Files.write(file, lines, StandardCharsets.UTF_8);

        recording = false;
        activeHeader = null;
        activeFrames.clear();
        return file;
    }

    /** Loads a previously recorded JSONL trace from disk. */
    public static TraceRecording loadTrace(Path traceFile) throws IOException {
        List<String> lines = Files.readAllLines(traceFile, StandardCharsets.UTF_8);
        TraceHeader header = null;
        List<TickFrame> frames = new ArrayList<>();
        for (int lineNum = 0; lineNum < lines.size(); lineNum++) {
            String line = lines.get(lineNum);
            if (line.isBlank()) {
                continue;
            }
            try {
                JsonElement parsed = JsonParser.parseString(line);
                if (!parsed.isJsonObject()) {
                    throw new IOException("Expected JSON object on line " + (lineNum + 1) + " of " + traceFile);
                }
                JsonObject obj = parsed.getAsJsonObject();
                String type = obj.has("type") && !obj.get("type").isJsonNull() ? obj.get("type").getAsString() : "";
                if ("header".equals(type)) {
                    header = parseHeader(obj);
                } else if ("tick".equals(type)) {
                    frames.add(parseFrame(obj));
                }
            } catch (IOException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new IOException("Malformed trace JSON on line " + (lineNum + 1) + " of " + traceFile, ex);
            }
        }
        if (header == null) {
            throw new IOException("Trace file missing header record: " + traceFile);
        }
        return new TraceRecording(header, frames);
    }

    private static JsonObject serializeHeader(TraceHeader h) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "header");
        obj.addProperty("traceName", h.traceName());
        obj.addProperty("worldName", h.worldName());
        obj.addProperty("recordedAtEpochMs", h.recordedAtEpochMs());
        JsonObject sp = new JsonObject();
        sp.addProperty("x", h.startPose().x());
        sp.addProperty("y", h.startPose().y());
        sp.addProperty("z", h.startPose().z());
        sp.addProperty("yaw", h.startPose().yaw());
        sp.addProperty("pitch", h.startPose().pitch());
        obj.add("startPose", sp);
        return obj;
    }

    private static TraceHeader parseHeader(JsonObject obj) {
        JsonObject sp = obj.getAsJsonObject("startPose");
        PoseLockState.PoseSpec pose = PoseLockState.PoseSpec.simple(
                sp.get("x").getAsDouble(),
                sp.get("y").getAsDouble(),
                sp.get("z").getAsDouble(),
                sp.get("yaw").getAsFloat(),
                sp.get("pitch").getAsFloat());
        return new TraceHeader(
                obj.get("traceName").getAsString(),
                obj.has("worldName") ? obj.get("worldName").getAsString() : "",
                obj.has("recordedAtEpochMs") ? obj.get("recordedAtEpochMs").getAsLong() : 0L,
                pose);
    }

    private static JsonObject serializeFrame(TickFrame f) {
        JsonObject obj = new JsonObject();
        obj.addProperty("type", "tick");
        obj.addProperty("tickIndex", f.tickIndex());
        obj.addProperty("x", f.x());
        obj.addProperty("y", f.y());
        obj.addProperty("z", f.z());
        obj.addProperty("yaw", f.yaw());
        obj.addProperty("pitch", f.pitch());
        obj.addProperty("heldItem", f.heldItem());
        JsonArray events = new JsonArray();
        for (String ev : f.worldEvents()) {
            events.add(ev);
        }
        obj.add("worldEvents", events);
        return obj;
    }

    private static TickFrame parseFrame(JsonObject obj) {
        List<String> events = new ArrayList<>();
        if (obj.has("worldEvents") && obj.get("worldEvents").isJsonArray()) {
            for (JsonElement elem : obj.getAsJsonArray("worldEvents")) {
                events.add(elem.getAsString());
            }
        }
        return new TickFrame(
                obj.get("tickIndex").getAsInt(),
                obj.get("x").getAsDouble(),
                obj.get("y").getAsDouble(),
                obj.get("z").getAsDouble(),
                obj.get("yaw").getAsFloat(),
                obj.get("pitch").getAsFloat(),
                obj.has("heldItem") ? obj.get("heldItem").getAsString() : "minecraft:air",
                events);
    }

    private static String sanitizeTraceName(String raw) {
        String trimmed = Objects.requireNonNullElse(raw, "").trim();
        String safe = trimmed.replaceAll("[^A-Za-z0-9_.-]", "_");
        return safe.isEmpty() ? "trace_" + System.currentTimeMillis() : safe;
    }
}
