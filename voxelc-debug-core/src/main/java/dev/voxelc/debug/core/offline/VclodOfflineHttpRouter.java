package dev.voxelc.debug.core.offline;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.voxelc.lod.VclodV5SegmentFormat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Shared JSON request dispatcher for {@code /api/offline/*} routes used identically by both the
 * standalone offline Web Inspector server ({@code FR-5}) and the live attached Minecraft debug
 * host.
 */
public final class VclodOfflineHttpRouter {

    private VclodOfflineHttpRouter() {}

    /**
     * Executes an offline {@code summary|audit|column|page|map|caches} operation and returns JSON.
     */
    public static String handleOfflineRequest(String op, JsonObject req, Path defaultCacheRoot) {
        String safeOp = op == null ? "" : op.trim().toLowerCase(Locale.ROOT);
        JsonObject safeReq = req != null ? req : new JsonObject();
        try {
            if ("caches".equals(safeOp)) {
                return listCachesJson(defaultCacheRoot);
            }
            Path cacheDir = resolveRequestedCacheDir(safeReq, defaultCacheRoot);
            VclodPackReader.PackIndex index = VclodPackReader.readDirectory(cacheDir);
            return switch (safeOp) {
                case "summary" -> VclodOfflineAnalyzer.summarize(index).toJson();
                case "audit" -> {
                    long policyHash = parseLongOr(safeReq, "policyHash", 0L);
                    yield VclodOfflineAnalyzer.audit(index, policyHash).toJson();
                }
                case "column" -> {
                    int cx = parseIntOr(safeReq, "cx", 0);
                    int cz = parseIntOr(safeReq, "cz", 0);
                    yield VclodOfflineAnalyzer.inspectColumnJson(index, cx, cz);
                }
                case "page" -> {
                    int lod = parseIntOr(safeReq, "lod", 1);
                    int px = parseIntOr(safeReq, "px", 0);
                    int pz = parseIntOr(safeReq, "pz", 0);
                    yield VclodOfflineAnalyzer.inspectPageJson(index, lod, px, pz);
                }
                case "map" -> {
                    String outRaw = parseStringOr(safeReq, "out", "");
                    Path pngOut = outRaw.isEmpty() ? null : Path.of(outRaw);
                    yield VclodOfflineAnalyzer.exportMapJsonAndPng(index, pngOut);
                }
                case "delta-histogram", "delta_histogram" ->
                        VclodOfflineAnalyzer.analyzeDeltaHistogram(index).toJson();
                default ->
                        errorJson(
                                "UNSUPPORTED_OFFLINE_OP", "Unknown offline inspect op: " + safeOp);
            };
        } catch (IllegalArgumentException ex) {
            return errorJson("INVALID_OFFLINE_REQUEST", ex.getMessage());
        } catch (IOException ex) {
            return errorJson("OFFLINE_IO_ERROR", ex.getMessage());
        }
    }

    /** Lists candidate {@code .vclod5} cache directories below {@code defaultCacheRoot}. */
    public static List<Path> discoverCacheDirectories(Path root) throws IOException {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        List<Path> found = new ArrayList<>();
        if (containsVclod5Packs(root)) {
            found.add(root.toAbsolutePath().normalize());
        }
        Path directPy = root.resolve("pyramid_v5");
        if (Files.isDirectory(directPy) && containsVclod5Packs(directPy)) {
            found.add(directPy.toAbsolutePath().normalize());
        }
        try (var stream = Files.list(root)) {
            for (Path sub : stream.filter(Files::isDirectory).sorted().toList()) {
                Path py = sub.resolve("pyramid_v5");
                if (Files.isDirectory(py) && containsVclod5Packs(py)) {
                    found.add(py.toAbsolutePath().normalize());
                } else if (containsVclod5Packs(sub)) {
                    found.add(sub.toAbsolutePath().normalize());
                }
            }
        }
        return found;
    }

    private static String listCachesJson(Path defaultCacheRoot) throws IOException {
        List<Path> dirs = discoverCacheDirectories(defaultCacheRoot);
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        if (defaultCacheRoot != null) {
            out.addProperty(
                    "defaultRoot", defaultCacheRoot.toAbsolutePath().normalize().toString());
        }
        JsonArray arr = new JsonArray();
        for (Path d : dirs) {
            arr.add(d.toString());
        }
        out.add("caches", arr);
        return out.toString();
    }

    private static Path resolveRequestedCacheDir(JsonObject req, Path defaultCacheRoot)
            throws IOException {
        String explicit = parseStringOr(req, "cacheDir", "");
        if (!explicit.isEmpty()) {
            return Path.of(explicit);
        }
        if (defaultCacheRoot != null && containsVclod5Packs(defaultCacheRoot)) {
            return defaultCacheRoot;
        }
        List<Path> found = discoverCacheDirectories(defaultCacheRoot);
        if (!found.isEmpty()) {
            return found.getFirst();
        }
        if (defaultCacheRoot != null && Files.isDirectory(defaultCacheRoot)) {
            return defaultCacheRoot;
        }
        throw new IllegalArgumentException(
                "No 'cacheDir' specified and no default .vclod5 cache found");
    }

    private static boolean containsVclod5Packs(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (var s = Files.list(dir)) {
            return s.anyMatch(p ->
                    Files.isRegularFile(p)
                            && VclodV5SegmentFormat.isPackFileName(p.getFileName().toString()));
        }
    }

    private static String parseStringOr(JsonObject req, String key, String fallback) {
        if (!req.has(key) || req.get(key).isJsonNull()) {
            return fallback;
        }
        return req.get(key).getAsString().trim();
    }

    private static int parseIntOr(JsonObject req, String key, int fallback) {
        if (!req.has(key) || req.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = req.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            return el.getAsInt();
        }
        String raw = el.getAsString().trim();
        return raw.isEmpty() ? fallback : Integer.parseInt(raw);
    }

    private static long parseLongOr(JsonObject req, String key, long fallback) {
        if (!req.has(key) || req.get(key).isJsonNull()) {
            return fallback;
        }
        JsonElement el = req.get(key);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isNumber()) {
            return el.getAsLong();
        }
        String raw = el.getAsString().trim();
        return raw.isEmpty() ? fallback : Long.parseLong(raw);
    }

    private static String errorJson(String code, String msg) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", false);
        out.addProperty("errorCode", code);
        out.addProperty("error", Objects.requireNonNullElse(msg, ""));
        return out.toString();
    }
}
