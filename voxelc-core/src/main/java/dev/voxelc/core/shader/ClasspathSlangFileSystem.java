package dev.voxelc.core.shader;

import io.github.refux.slang.SlangFileSystem;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * {@link SlangFileSystem} implementation that resolves shader modules from:
 * <ol>
 *   <li>an optional in-memory source overlay (tests),</li>
 *   <li>an optional live workspace source directory ({@code -Dvoxelc.shaderDir} or auto-discovered
 *       {@code voxelc-core/src/main/resources/<resourceRoot>}) so dev shader hot-reload reads
 *       edited {@code .slang} files directly from disk instead of stale JAR resources, and</li>
 *   <li>the classpath root (defaulting to {@code assets/voxelc/shaders/}) for production JARs.</li>
 * </ol>
 */
final class ClasspathSlangFileSystem implements SlangFileSystem {

    /** Default classpath root for VoxelC Slang shader assets. */
    static final String DEFAULT_SHADER_ROOT = "assets/voxelc/shaders/";
    private static final String SHADER_DIR_PROPERTY = "voxelc.shaderDir";

    private final ClassLoader classLoader;
    private final String resourceRoot;
    private final Map<String, String> overlaySources;
    private final Path devShaderDir;

    ClasspathSlangFileSystem(
            ClassLoader classLoader,
            String resourceRoot,
            Map<String, String> overlaySources) {
        this(classLoader, resourceRoot, overlaySources, discoverDevShaderDir(normalizeRoot(resourceRoot)));
    }

    ClasspathSlangFileSystem(
            ClassLoader classLoader,
            String resourceRoot,
            Map<String, String> overlaySources,
            Path devShaderDir) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = normalizeRoot(Objects.requireNonNull(resourceRoot, "resourceRoot"));
        this.overlaySources = Map.copyOf(Objects.requireNonNull(overlaySources, "overlaySources"));
        this.devShaderDir = devShaderDir != null ? devShaderDir.toAbsolutePath().normalize() : null;
    }

    @Override
    public byte[] loadFile(String path) throws IOException {
        String normalized = normalizePath(path);

        byte[] found = tryLoadCandidate(normalized);
        if (found != null) {
            return found;
        }

        if (!normalized.endsWith(".slang")) {
            found = tryLoadCandidate(normalized + ".slang");
            if (found != null) {
                return found;
            }
        }

        throw new FileNotFoundException("Slang shader resource not found: " + resourceRoot + normalized);
    }

    private byte[] tryLoadCandidate(String relativePath) throws IOException {
        String overlay = overlaySources.get(relativePath);
        if (overlay != null) {
            return overlay.getBytes(StandardCharsets.UTF_8);
        }

        if (devShaderDir != null) {
            Path diskFile = devShaderDir.resolve(relativePath).normalize();
            if (diskFile.startsWith(devShaderDir) && Files.isRegularFile(diskFile)) {
                return Files.readAllBytes(diskFile);
            }
        }

        try (InputStream stream = classLoader.getResourceAsStream(resourceRoot + relativePath)) {
            if (stream != null) {
                return stream.readAllBytes();
            }
        }
        return null;
    }

    static Path discoverDevShaderDir(String normalizedRoot) {
        String prop = System.getProperty(SHADER_DIR_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            Path explicit = Path.of(prop).toAbsolutePath().normalize();
            if (Files.isDirectory(explicit)) {
                return explicit;
            }
        }
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int depth = 0; depth < 5 && dir != null; depth++, dir = dir.getParent()) {
            Path candidate = dir.resolve("voxelc-core")
                    .resolve("src")
                    .resolve("main")
                    .resolve("resources")
                    .resolve(normalizedRoot)
                    .normalize();
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return null;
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
