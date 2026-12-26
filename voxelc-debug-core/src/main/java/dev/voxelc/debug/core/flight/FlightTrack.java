package dev.voxelc.debug.core.flight;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-JDK JSON model and serializer for 20 Hz camera flight tracks stored under {@code
 * voxelc-adapter/run/voxelc-automation/flights/<name>.json}.
 */
public record FlightTrack(
        String name,
        String worldName,
        String preset,
        int sampleIntervalMs,
        List<Keyframe> keyframes) {

    public static final int DEFAULT_SAMPLE_INTERVAL_MS = 50;
    public static final int MAX_KEYFRAMES = 1200;
    private static final Pattern KF_OBJ = Pattern.compile("\\{([^}]*)}");
    private static final Pattern NUM_FIELD =
            Pattern.compile(
                    "\"([a-zA-Z0-9_]+)\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)");

    public record Keyframe(long tMs, double x, double y, double z, float yaw, float pitch) {}

    public FlightTrack {
        name = sanitizeName(name);
        worldName = Objects.requireNonNullElse(worldName, "");
        preset = Objects.requireNonNullElse(preset, "terrain");
        sampleIntervalMs = sampleIntervalMs > 0 ? sampleIntervalMs : DEFAULT_SAMPLE_INTERVAL_MS;
        List<Keyframe> src = keyframes == null ? List.of() : keyframes;
        keyframes =
                src.size() > MAX_KEYFRAMES
                        ? List.copyOf(src.subList(src.size() - MAX_KEYFRAMES, src.size()))
                        : List.copyOf(src);
    }

    public static String sanitizeName(String raw) {
        if (raw == null
                || raw.isBlank()
                || raw.contains("..")
                || raw.contains("/")
                || raw.contains("\\")) {
            throw new IllegalArgumentException("Invalid flight track name: " + raw);
        }
        String s = raw.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        if (s.isEmpty() || ".".equals(s)) {
            throw new IllegalArgumentException("Invalid flight track name: " + raw);
        }
        return s;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(keyframes.size() * 64 + 128);
        sb.append("{\"name\":")
                .append(quote(name))
                .append(",\"worldName\":")
                .append(quote(worldName))
                .append(",\"preset\":")
                .append(quote(preset))
                .append(",\"sampleIntervalMs\":")
                .append(sampleIntervalMs)
                .append(",\"keyframes\":[");
        for (int i = 0; i < keyframes.size(); i++) {
            Keyframe kf = keyframes.get(i);
            if (i > 0) sb.append(',');
            sb.append(
                    String.format(
                            Locale.ROOT,
                            "{\"tMs\":%d,\"x\":%.4f,\"y\":%.4f,\"z\":%.4f,\"yaw\":%.3f,\"pitch\":%.3f}",
                            kf.tMs(),
                            kf.x(),
                            kf.y(),
                            kf.z(),
                            kf.yaw(),
                            kf.pitch()));
        }
        return sb.append("]}").toString();
    }

    public static FlightTrack fromJson(String json) {
        if (json == null || json.isBlank())
            throw new IllegalArgumentException("FlightTrack JSON must not be blank");
        String name = extractStr(json, "name", "flight");
        String worldName = extractStr(json, "worldName", "");
        String preset = extractStr(json, "preset", "terrain");
        int interval = (int) extractNum(json, "sampleIntervalMs", DEFAULT_SAMPLE_INTERVAL_MS);
        List<Keyframe> list = new ArrayList<>();
        int arrStart = json.indexOf("\"keyframes\"");
        int open = arrStart >= 0 ? json.indexOf('[', arrStart) : -1;
        int close = open >= 0 ? json.indexOf(']', open) : -1;
        if (open >= 0 && close > open) {
            Matcher objM = KF_OBJ.matcher(json.substring(open + 1, close));
            while (objM.find()) {
                String body = objM.group(1);
                list.add(
                        new Keyframe(
                                (long) extractNum(body, "tMs", 0),
                                extractNum(body, "x", 0),
                                extractNum(body, "y", 64),
                                extractNum(body, "z", 0),
                                (float) extractNum(body, "yaw", 0),
                                (float) extractNum(body, "pitch", 0)));
            }
        }
        return new FlightTrack(name, worldName, preset, interval, list);
    }

    public Path save(Path flightsDir) throws IOException {
        Files.createDirectories(flightsDir);
        Path out = flightsDir.resolve(name + ".json");
        Files.writeString(out, toJson() + "\n", StandardCharsets.UTF_8);
        return out;
    }

    public static FlightTrack load(Path file) throws IOException {
        return fromJson(Files.readString(file, StandardCharsets.UTF_8));
    }

    public static List<String> listNames(Path flightsDir) throws IOException {
        if (flightsDir == null || !Files.isDirectory(flightsDir)) return List.of();
        try (Stream<Path> s = Files.list(flightsDir)) {
            return s.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".json"))
                    .map(n -> n.substring(0, n.length() - 5))
                    .sorted(Comparator.naturalOrder())
                    .toList();
        }
    }

    private static String extractStr(String src, String key, String def) {
        Matcher m =
                Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                        .matcher(src);
        return m.find() ? m.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : def;
    }

    private static double extractNum(String src, String key, double def) {
        Matcher m = NUM_FIELD.matcher(src);
        while (m.find()) {
            if (key.equals(m.group(1))) return Double.parseDouble(m.group(2));
        }
        return def;
    }

    private static String quote(String s) {
        return "\""
                + s.replace("\\", "\\\\")
                        .replace("\"", "\\\"")
                        .replace("\n", "\\n")
                        .replace("\r", "\\r")
                        .replace("\t", "\\t")
                + "\"";
    }
}
