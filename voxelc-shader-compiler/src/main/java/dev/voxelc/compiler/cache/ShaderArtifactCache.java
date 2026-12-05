package dev.voxelc.compiler.cache;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/**
 * On-disk double cache for compiled shader artifacts and Vulkan pipeline-cache blobs.
 */
public final class ShaderArtifactCache {

    /** Default cache directory name under the game directory. */
    public static final String DEFAULT_DIRECTORY_NAME = ".voxelc-cache";

    private final Path root;
    private final Path shaderDir;
    private final Path pipelineDir;
    private final AtomicLong hitCount = new AtomicLong();
    private final AtomicLong missCount = new AtomicLong();

    /**
     * Creates a cache rooted at {@code root}, creating the directory layout.
     *
     * @param root cache root directory
     * @throws IOException if the directories cannot be created
     */
    public ShaderArtifactCache(Path root) throws IOException {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.shaderDir = this.root.resolve("shaders");
        this.pipelineDir = this.root.resolve("pipelines");
        Files.createDirectories(shaderDir);
        Files.createDirectories(pipelineDir);
    }

    /**
     * Opens the default cache under {@code gameDirectory}.
     *
     * @param gameDirectory Minecraft game directory
     * @return cache instance
     * @throws IOException if the directory layout cannot be created
     */
    public static ShaderArtifactCache underGameDirectory(Path gameDirectory) throws IOException {
        Objects.requireNonNull(gameDirectory, "gameDirectory");
        return new ShaderArtifactCache(gameDirectory.resolve(DEFAULT_DIRECTORY_NAME));
    }

    /**
     * Returns the cache root directory.
     *
     * @return absolute cache root
     */
    public Path root() {
        return root;
    }

    /**
     * Looks up a compiled shader artifact.
     *
     * @param key cache key
     * @return compiled bytes, or empty on miss / corruption
     */
    public Optional<byte[]> loadShader(ShaderCacheKey key) {
        Objects.requireNonNull(key, "key");
        Path meta = shaderDir.resolve(key.artifactId() + ".meta");
        Path data = shaderDir.resolve(key.artifactId() + ".bin");
        if (!Files.isRegularFile(meta) || !Files.isRegularFile(data)) {
            missCount.incrementAndGet();
            return Optional.empty();
        }
        try {
            Properties recorded = new Properties();
            try (InputStream in = Files.newInputStream(meta)) {
                recorded.load(in);
            }
            String canonical = key.canonicalForm();
            if (!canonical.equals(recorded.getProperty("canonical"))) {
                missCount.incrementAndGet();
                return Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(data);
            String expectedDigest = recorded.getProperty("payloadSha256");
            if (expectedDigest != null && !expectedDigest.equals(Hex.ofBytes(ShaderCacheKey.sha256Bytes(bytes)))) {
                missCount.incrementAndGet();
                return Optional.empty();
            }
            hitCount.incrementAndGet();
            return Optional.of(bytes);
        } catch (IOException | RuntimeException _) {
            missCount.incrementAndGet();
            return Optional.empty();
        }
    }

    /**
     * Stores a compiled shader artifact.
     *
     * @param key         cache key
     * @param bytecode    compiled bytes
     * @param diagnostics non-fatal diagnostics kept for post-mortem inspection
     * @throws IOException if the write fails
     */
    public void storeShader(ShaderCacheKey key, byte[] bytecode, Iterable<String> diagnostics) throws IOException {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(bytecode, "bytecode");
        String id = key.artifactId();
        Properties meta = new Properties();
        meta.setProperty("canonical", key.canonicalForm());
        meta.setProperty("payloadSha256", Hex.ofBytes(ShaderCacheKey.sha256Bytes(bytecode)));
        StringBuilder joined = new StringBuilder();
        if (diagnostics != null) {
            for (String line : diagnostics) {
                if (!joined.isEmpty()) {
                    joined.append('\n');
                }
                joined.append(line);
            }
        }
        meta.setProperty("diagnostics", joined.toString());
        writeAtomically(shaderDir.resolve(id + ".bin"), bytecode);
        Path metaPath = shaderDir.resolve(id + ".meta");
        Path tmpMeta = Files.createTempFile(shaderDir, id + ".meta.", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(tmpMeta)) {
                meta.store(out, "VoxelC shader cache entry");
            }
            moveIntoPlace(tmpMeta, metaPath);
        } finally {
            Files.deleteIfExists(tmpMeta);
        }
    }

    /**
     * Looks up a Vulkan {@code VkPipelineCache} binary.
     *
     * @param pipelineKey stable pipeline cache identity
     * @return blob bytes, or empty on miss
     */
    public Optional<byte[]> loadPipelineCache(String pipelineKey) {
        Path file = pipelineDir.resolve(sanitize(pipelineKey) + ".bin");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(file));
        } catch (IOException _) {
            return Optional.empty();
        }
    }

    /**
     * Stores a Vulkan {@code VkPipelineCache} binary.
     *
     * @param pipelineKey stable pipeline cache identity
     * @param blob        pipeline cache bytes
     * @throws IOException if the write fails
     */
    public void storePipelineCache(String pipelineKey, byte[] blob) throws IOException {
        Objects.requireNonNull(blob, "blob");
        writeAtomically(pipelineDir.resolve(sanitize(pipelineKey) + ".bin"), blob);
    }

    /** @return number of successful shader cache hits since construction. */
    public long hitCount() {
        return hitCount.get();
    }

    /** @return number of shader cache misses since construction. */
    public long missCount() {
        return missCount.get();
    }

    private void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), target.getFileName().toString() + ".", ".tmp");
        try {
            Files.write(tmp, bytes);
            moveIntoPlace(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void moveIntoPlace(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException _) {
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.FileSystemException ex) {
                if (Files.isRegularFile(target)) {
                    Files.deleteIfExists(tmp);
                    return;
                }
                throw ex;
            }
        } catch (java.nio.file.FileSystemException ex) {
            if (Files.isRegularFile(target)) {
                Files.deleteIfExists(tmp);
                return;
            }
            throw ex;
        }
    }

    private static String sanitize(String key) {
        StringBuilder sb = new StringBuilder(key.length());
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            sb.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' ? c : '_');
        }
        return sb.toString();
    }

    private static final class Hex {
        private static final char[] DIGITS = "0123456789abcdef".toCharArray();

        static String ofBytes(byte[] bytes) {
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int v = bytes[i] & 0xFF;
                out[i * 2] = DIGITS[v >>> 4];
                out[i * 2 + 1] = DIGITS[v & 0x0F];
            }
            return new String(out);
        }
    }
}
