package dev.voxelc.compiler.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Immutable map of virtual shader files (e.g., generated {@code common/backend_config.slang})
 * injected into the compiler's filesystem overlay.
 *
 * @param files normalized relative shader paths mapped to UTF-8 source text
 */
public record VirtualShaderOverlay(Map<String, String> files) {

    private static final VirtualShaderOverlay EMPTY = new VirtualShaderOverlay(Map.of());

    public VirtualShaderOverlay {
        Objects.requireNonNull(files, "files");
        TreeMap<String, String> normalized = new TreeMap<>();
        for (Map.Entry<String, String> entry : files.entrySet()) {
            String key = normalizePath(Objects.requireNonNull(entry.getKey(), "overlay path"));
            String value = Objects.requireNonNull(entry.getValue(), "overlay content");
            normalized.put(key, value);
        }
        files = Map.copyOf(normalized);
    }

    /**
     * Returns an empty overlay with no virtual files.
     *
     * @return empty overlay
     */
    public static VirtualShaderOverlay empty() {
        return EMPTY;
    }

    /**
     * Creates an overlay from the given path-to-source map.
     *
     * @param files relative paths mapped to UTF-8 shader source
     * @return immutable normalized overlay
     */
    public static VirtualShaderOverlay of(Map<String, String> files) {
        return files.isEmpty() ? EMPTY : new VirtualShaderOverlay(files);
    }

    /**
     * Returns {@code true} when no virtual files are present.
     *
     * @return whether the overlay is empty
     */
    public boolean isEmpty() {
        return files.isEmpty();
    }

    /**
     * Returns a new overlay containing all existing files plus {@code path -> content}.
     *
     * @param path relative shader path
     * @param content UTF-8 shader source
     * @return merged overlay
     */
    public VirtualShaderOverlay withFile(String path, String content) {
        TreeMap<String, String> merged = new TreeMap<>(files);
        merged.put(
                normalizePath(Objects.requireNonNull(path, "path")),
                Objects.requireNonNull(content, "content"));
        return new VirtualShaderOverlay(merged);
    }

    /**
     * Returns a new overlay containing all files from this overlay and {@code other}. Entries in
     * {@code other} override entries with the same normalized path.
     *
     * @param other overlay to merge on top
     * @return merged overlay
     */
    public VirtualShaderOverlay merge(VirtualShaderOverlay other) {
        Objects.requireNonNull(other, "other");
        if (other.isEmpty()) {
            return this;
        }
        if (this.isEmpty()) {
            return other;
        }
        TreeMap<String, String> merged = new TreeMap<>(files);
        merged.putAll(other.files);
        return new VirtualShaderOverlay(merged);
    }

    /**
     * Computes a deterministic SHA-256 hex digest over all virtual file paths and contents.
     *
     * @return lowercase 64-character SHA-256 hex digest
     */
    public String contentDigest() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            TreeMap<String, String> sorted = new TreeMap<>(files);
            for (Map.Entry<String, String> entry : sorted.entrySet()) {
                digest.update(entry.getKey().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(entry.getValue().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Normalizes slashes and strips leading slashes from a virtual shader path.
     *
     * @param path raw path
     * @return normalized relative path
     */
    public static String normalizePath(String path) {
        String normalized = path.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Overlay path must not be empty");
        }
        return normalized;
    }
}
