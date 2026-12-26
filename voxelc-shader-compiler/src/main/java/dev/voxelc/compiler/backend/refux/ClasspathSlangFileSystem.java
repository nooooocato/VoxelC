package dev.voxelc.compiler.backend.refux;

import dev.voxelc.compiler.api.VirtualShaderOverlay;
import io.github.refux.slang.SlangFileSystem;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * {@link SlangFileSystem} implementation that resolves shader modules from:
 *
 * <ol>
 *   <li>an optional {@link VirtualShaderOverlay} (generated config modules or inline tests),
 *   <li>an optional live workspace source directory ({@code -Dvoxelc.shaderDir} or auto-discovered
 *       {@code voxelc-core/src/main/resources/<resourceRoot>}), and
 *   <li>the classpath root (defaulting to {@code assets/voxelc/shaders/}) for production JARs.
 * </ol>
 */
public final class ClasspathSlangFileSystem implements SlangFileSystem {

    /** Default classpath root for VoxelC Slang shader assets. */
    public static final String DEFAULT_SHADER_ROOT = "assets/voxelc/shaders/";

    private static final String SHADER_DIR_PROPERTY = "voxelc.shaderDir";

    private final ClassLoader classLoader;
    private final String resourceRoot;
    private final VirtualShaderOverlay overlay;
    private final Path devShaderDir;

    /**
     * Creates a filesystem with an optional virtual overlay and auto-discovered dev shader
     * directory.
     *
     * @param classLoader class loader resolving packaged shader resources
     * @param resourceRoot classpath prefix such as {@code "assets/voxelc/shaders/"}
     * @param overlay virtual shader file overlay
     */
    public ClasspathSlangFileSystem(
            ClassLoader classLoader, String resourceRoot, VirtualShaderOverlay overlay) {
        this(classLoader, resourceRoot, overlay, discoverDevShaderDir(normalizeRoot(resourceRoot)));
    }

    /**
     * Creates a filesystem with no virtual overlay.
     *
     * @param classLoader class loader resolving packaged shader resources
     * @param resourceRoot classpath prefix such as {@code "assets/voxelc/shaders/"}
     */
    public ClasspathSlangFileSystem(ClassLoader classLoader, String resourceRoot) {
        this(classLoader, resourceRoot, VirtualShaderOverlay.empty());
    }

    /**
     * Creates a filesystem with explicit overlay and dev shader directory.
     *
     * @param classLoader class loader resolving packaged shader resources
     * @param resourceRoot classpath prefix
     * @param overlay virtual shader file overlay
     * @param devShaderDir optional live workspace shader directory (nullable)
     */
    public ClasspathSlangFileSystem(
            ClassLoader classLoader,
            String resourceRoot,
            VirtualShaderOverlay overlay,
            Path devShaderDir) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = normalizeRoot(Objects.requireNonNull(resourceRoot, "resourceRoot"));
        this.overlay = overlay == null ? VirtualShaderOverlay.empty() : overlay;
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

        throw new FileNotFoundException(
                "Slang shader resource not found: " + resourceRoot + normalized);
    }

    private byte[] tryLoadCandidate(String relativePath) throws IOException {
        String overlayContent = overlay.files().get(relativePath);
        if (overlayContent != null) {
            return overlayContent.getBytes(StandardCharsets.UTF_8);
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
            Path candidate =
                    dir.resolve("voxelc-core")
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

    /**
     * Returns every base {@code .slang} source reachable from disk or classpath, keyed by
     * classpath-relative path. Virtual overlay entries are NOT included here because they are
     * hashed separately via {@link VirtualShaderOverlay#contentDigest()}.
     *
     * @return sorted map of relative path to source bytes
     * @throws IOException if the shader resource tree cannot be enumerated
     */
    public Map<String, byte[]> listBaseShaderSources() throws IOException {
        Map<String, byte[]> sources = new TreeMap<>();
        if (devShaderDir != null && Files.isDirectory(devShaderDir)) {
            try (Stream<Path> walk = Files.walk(devShaderDir)) {
                for (Path file :
                        walk.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith(".slang"))
                                .toList()) {
                    String relative = devShaderDir.relativize(file).toString().replace('\\', '/');
                    sources.put(relative, Files.readAllBytes(file));
                }
            }
        } else {
            collectClasspathSources(sources);
        }
        return new TreeMap<>(sources);
    }

    private void collectClasspathSources(Map<String, byte[]> into) throws IOException {
        URL root = classLoader.getResource(resourceRoot);
        if (root == null) {
            return;
        }
        if ("file".equals(root.getProtocol())) {
            Path dir = Path.of(URI.create(root.toString()));
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path file :
                        walk.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().endsWith(".slang"))
                                .toList()) {
                    into.put(
                            dir.relativize(file).toString().replace('\\', '/'),
                            Files.readAllBytes(file));
                }
            }
            return;
        }
        if ("jar".equals(root.getProtocol())) {
            String spec = root.toString();
            int separator = spec.indexOf("!/");
            if (separator < 0) {
                return;
            }
            String jarPath = spec.substring("jar:".length(), separator);
            try (JarFile jar = new JarFile(Path.of(URI.create(jarPath)).toFile())) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory()
                            || !name.startsWith(resourceRoot)
                            || !name.endsWith(".slang")) {
                        continue;
                    }
                    try (InputStream stream = jar.getInputStream(entry)) {
                        into.put(name.substring(resourceRoot.length()), stream.readAllBytes());
                    }
                }
            }
        }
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
