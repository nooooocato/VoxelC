package dev.voxelc.debug.fabric;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.voxelc.debug.core.capture.CaptureDirectoryManager;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;
import javax.imageio.ImageIO;

/**
 * Persistent storage for named VoxelC golden baseline captures under {@code
 * <gameDir>/voxelc-automation/goldens/<name>/} (never pruned by scratch ring retention).
 */
public final class GoldenBaselineStore {

    /** Loaded named golden baseline (color PNG + optional {@code R32_SFLOAT} depth buffer). */
    public record GoldenBaseline(
            String name,
            BufferedImage color,
            float[] depth,
            int width,
            int height,
            String savedAtIso) {}

    private final Path goldensRoot;

    public GoldenBaselineStore(Path goldensRoot) {
        this.goldensRoot = Objects.requireNonNull(goldensRoot, "goldensRoot");
    }

    public Path goldensRoot() {
        return goldensRoot;
    }

    /**
     * Saves a named golden baseline (color PNG, optional float32 depth binary, metadata, and keep
     * marker).
     */
    public Path save(String name, BufferedImage color, float[] depthOrNull) throws IOException {
        String safeName = sanitizeName(name);
        Objects.requireNonNull(color, "color");
        Path dir = goldensRoot.resolve(safeName);
        Files.createDirectories(dir);
        Files.writeString(
                dir.resolve(CaptureDirectoryManager.GOLDEN_KEEP_MARKER),
                "golden\n",
                StandardCharsets.UTF_8);

        ImageIO.write(color, "png", dir.resolve("color.png").toFile());
        boolean hasDepth =
                depthOrNull != null && depthOrNull.length == color.getWidth() * color.getHeight();
        if (hasDepth) {
            byte[] bytes = new byte[depthOrNull.length * Float.BYTES];
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < depthOrNull.length; i++) {
                bb.putFloat(i * Float.BYTES, depthOrNull[i]);
            }
            Files.write(dir.resolve("depth.bin"), bytes);
        } else {
            Files.deleteIfExists(dir.resolve("depth.bin"));
        }

        JsonObject meta = new JsonObject();
        meta.addProperty("name", safeName);
        meta.addProperty("width", color.getWidth());
        meta.addProperty("height", color.getHeight());
        meta.addProperty("hasDepth", hasDepth);
        meta.addProperty("savedAt", Instant.now().toString());
        Files.writeString(dir.resolve("meta.json"), meta.toString() + "\n", StandardCharsets.UTF_8);
        return dir;
    }

    /** Loads a named golden baseline, or returns {@code null} if absent. */
    public GoldenBaseline load(String name) throws IOException {
        String safeName = sanitizeName(name);
        Path dir = goldensRoot.resolve(safeName);
        Path colorPath = dir.resolve("color.png");
        if (!Files.isRegularFile(colorPath)) {
            return null;
        }
        BufferedImage color = ImageIO.read(colorPath.toFile());
        if (color == null) {
            return null;
        }
        int expectedPixels = color.getWidth() * color.getHeight();
        float[] depth = null;
        Path depthPath = dir.resolve("depth.bin");
        if (Files.isRegularFile(depthPath)) {
            byte[] raw = Files.readAllBytes(depthPath);
            if (raw.length == expectedPixels * Float.BYTES) {
                depth = new float[expectedPixels];
                ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < expectedPixels; i++) {
                    depth[i] = bb.getFloat(i * Float.BYTES);
                }
            }
        }
        String savedAt = "";
        Path metaPath = dir.resolve("meta.json");
        if (Files.isRegularFile(metaPath)) {
            JsonObject meta =
                    JsonParser.parseString(Files.readString(metaPath, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            if (meta.has("savedAt")) {
                savedAt = meta.get("savedAt").getAsString();
            }
        }
        return new GoldenBaseline(
                safeName, color, depth, color.getWidth(), color.getHeight(), savedAt);
    }

    /** Lists all saved golden baseline names sorted alphabetically. */
    public List<String> listNames() throws IOException {
        if (!Files.isDirectory(goldensRoot)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        try (Stream<Path> entries = Files.list(goldensRoot)) {
            entries.filter(Files::isDirectory)
                    .filter(dir -> Files.isRegularFile(dir.resolve("color.png")))
                    .map(dir -> dir.getFileName().toString())
                    .forEach(names::add);
        }
        Collections.sort(names);
        return List.copyOf(names);
    }

    private static String sanitizeName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Golden baseline name must not be blank");
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-'
                    || c == '_') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.toString();
    }
}
