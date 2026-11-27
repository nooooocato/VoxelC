package dev.voxelc.core.shader;

import io.github.refux.slang.SlangFileSystem;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;

/**
 * {@link SlangFileSystem} implementation that resolves shader modules from a classpath root
 * (defaulting to {@code assets/voxelc/shaders/}) with an optional in-memory source overlay.
 */
final class ClasspathSlangFileSystem implements SlangFileSystem {

    /** Default classpath root for VoxelC Slang shader assets. */
    static final String DEFAULT_SHADER_ROOT = "assets/voxelc/shaders/";

    private final ClassLoader classLoader;
    private final String resourceRoot;
    private final Map<String, String> overlaySources;

    ClasspathSlangFileSystem(
            ClassLoader classLoader,
            String resourceRoot,
            Map<String, String> overlaySources) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = normalizeRoot(Objects.requireNonNull(resourceRoot, "resourceRoot"));
        this.overlaySources = Map.copyOf(Objects.requireNonNull(overlaySources, "overlaySources"));
    }

    @Override
    public byte[] loadFile(String path) throws IOException {
        String normalized = normalizePath(path);

        String overlay = overlaySources.get(normalized);
        if (overlay != null) {
            return overlay.getBytes(StandardCharsets.UTF_8);
        }

        String resourcePath = resourceRoot + normalized;
        try (InputStream stream = classLoader.getResourceAsStream(resourcePath)) {
            if (stream != null) {
                return stream.readAllBytes();
            }
        }

        if (!normalized.endsWith(".slang")) {
            String withExt = normalized + ".slang";
            String overlayWithExt = overlaySources.get(withExt);
            if (overlayWithExt != null) {
                return overlayWithExt.getBytes(StandardCharsets.UTF_8);
            }
            try (InputStream stream = classLoader.getResourceAsStream(resourceRoot + withExt)) {
                if (stream != null) {
                    return stream.readAllBytes();
                }
            }
        }

        throw new FileNotFoundException("Slang shader resource not found: " + resourcePath);
    }

    private static String normalizeRoot(String root) {
        String cleaned = root.replace('\\', '/');
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        if (!cleaned.isEmpty() && !cleaned.endsWith("/")) {
            cleaned = cleaned + "/";
        }
        return cleaned;
    }

    private static String normalizePath(String rawPath) {
        String cleaned = rawPath.replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned;
    }
}
