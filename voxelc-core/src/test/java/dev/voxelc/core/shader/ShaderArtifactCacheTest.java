package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link ShaderArtifactCache} (Spec FR-1 disk double cache).
 *
 * <p>Covers the properties that make a cache safe to ship: a hit returns the exact bytes, an
 * invalidation input produces a miss, and every corruption mode degrades to "recompile" rather than
 * to an exception or a truncated binary handed to the driver.
 */
@Tag("contract")
final class ShaderArtifactCacheTest {

    private static ShaderCacheKey key(String digest) {
        return ShaderCacheKey.forArtifact(
                "slang-1.0",
                "SPIRV",
                "spirv_1_5",
                Map.of("RASTER_BATCH_SIZE", "12"),
                digest,
                "vendor=0x10de;device=0x1b81",
                "passes/clear",
                "clearMain");
    }

    @Test
    void storeThenLoadReturnsExactBytes(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        byte[] spirv = {0x03, 0x02, 0x23, 0x07, 0x05, 0x00, 0x01, 0x00};

        cache.storeShader(key("src-a"), spirv, List.of("warning: unused variable"));
        var loaded = cache.loadShader(key("src-a"));

        assertTrue(loaded.isPresent());
        assertArrayEquals(spirv, loaded.get());
        assertEquals(1L, cache.hitCount());
        assertEquals(0L, cache.missCount());
    }

    @Test
    void changedSourceDigestMissesEvenThoughTheModuleNameIsIdentical(@TempDir Path dir)
            throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        cache.storeShader(key("src-a"), new byte[] {1, 2, 3}, List.of());

        assertTrue(cache.loadShader(key("src-a")).isPresent());
        assertTrue(
                cache.loadShader(key("src-b")).isEmpty(),
                "a source edit must invalidate the entry");
        assertEquals(1L, cache.hitCount());
        assertEquals(1L, cache.missCount());
    }

    @Test
    void changedDriverIdentityMissesEvenThoughTheSourceIsIdentical(@TempDir Path dir)
            throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        cache.storeShader(key("src-a"), new byte[] {9}, List.of());

        ShaderCacheKey otherGpu =
                ShaderCacheKey.forArtifact(
                        "slang-1.0",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("RASTER_BATCH_SIZE", "12"),
                        "src-a",
                        "vendor=0x1002;device=0x73bf",
                        "passes/clear",
                        "clearMain");
        assertTrue(
                cache.loadShader(otherGpu).isEmpty(),
                "a driver or GPU change must invalidate cached binaries");
    }

    @Test
    void changedCompileMacroMisses(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        cache.storeShader(key("src-a"), new byte[] {7}, List.of());

        ShaderCacheKey otherMacros =
                ShaderCacheKey.forArtifact(
                        "slang-1.0",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("RASTER_BATCH_SIZE", "8"),
                        "src-a",
                        "vendor=0x10de;device=0x1b81",
                        "passes/clear",
                        "clearMain");
        assertTrue(cache.loadShader(otherMacros).isEmpty());
    }

    @Test
    void truncatedPayloadIsTreatedAsAMissNotAnError(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("cache");
        ShaderArtifactCache cache = new ShaderArtifactCache(root);
        cache.storeShader(key("src-a"), new byte[] {1, 2, 3, 4}, List.of());
        assertTrue(
                cache.loadShader(key("src-a")).isPresent(),
                "sanity: the entry loads before corruption");
        assertEquals(1L, cache.hitCount());

        // Simulate a crash that left a short file behind.
        Path bin = root.resolve("shaders").resolve(key("src-a").artifactId() + ".bin");
        Files.write(bin, new byte[] {1, 2});

        assertTrue(
                cache.loadShader(key("src-a")).isEmpty(),
                "a payload whose digest no longer matches must never reach the driver");
    }

    @Test
    void missingFilesMissWithoutThrowing(@TempDir Path dir) {
        ShaderArtifactCache cache;
        try {
            cache = new ShaderArtifactCache(dir.resolve("empty"));
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertTrue(cache.loadShader(key("nope")).isEmpty());
        assertEquals(1L, cache.missCount());
    }

    @Test
    void overwritingTheSameKeyKeepsTheLatestBytes(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        cache.storeShader(key("src-a"), new byte[] {1}, List.of());
        cache.storeShader(key("src-a"), new byte[] {2, 2}, List.of());

        assertArrayEquals(new byte[] {2, 2}, cache.loadShader(key("src-a")).orElseThrow());
    }

    @Test
    void noTempFilesRemainAfterASuccessfulStore(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("cache");
        ShaderArtifactCache cache = new ShaderArtifactCache(root);
        cache.storeShader(key("src-a"), new byte[] {5, 5, 5}, List.of());

        try (var stream = Files.walk(root)) {
            long temps = stream.filter(p -> p.getFileName().toString().endsWith(".tmp")).count();
            assertEquals(0L, temps, "atomic writes must not leave .tmp files behind");
        }
    }

    @Test
    void pipelineCacheBlobRoundTrips(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir.resolve("cache"));
        byte[] blob = "VkPipelineCache-binary".getBytes(StandardCharsets.UTF_8);

        assertTrue(cache.loadPipelineCache("gtx1070_spirv15_v1").isEmpty());
        cache.storePipelineCache("gtx1070/spirv15:v1", blob);
        assertArrayEquals(
                blob,
                cache.loadPipelineCache("gtx1070/spirv15:v1").orElseThrow(),
                "pipeline key separators are normalised but the blob identity is preserved");
    }

    @Test
    void cacheLivesUnderTheGameDirectoryDotVoxelcCache(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = ShaderArtifactCache.underGameDirectory(dir);

        assertEquals(dir.resolve(".voxelc-cache").toAbsolutePath().normalize(), cache.root());
        assertTrue(Files.isDirectory(cache.root().resolve("shaders")));
        assertTrue(Files.isDirectory(cache.root().resolve("pipelines")));
        assertFalse(Files.exists(cache.root().resolve("shaders").resolve("missing.bin")));
    }

    @Test
    void metadataStores64CharSha256InsteadOfRawBytecodeHex(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("cache");
        ShaderArtifactCache cache = new ShaderArtifactCache(root);
        byte[] payload = new byte[512];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) (i * 31 + 7);
        }
        ShaderCacheKey k = key("src-hash-check");
        cache.storeShader(k, payload, List.of());

        Path metaPath = root.resolve("shaders").resolve(k.artifactId() + ".meta");
        Properties props = new Properties();
        try (var in = Files.newInputStream(metaPath)) {
            props.load(in);
        }
        String digest = props.getProperty("payloadSha256");
        assertEquals(64, digest.length(), "payloadSha256 must be a 64-char SHA-256 hex digest");
        assertEquals(HexFormat.of().formatHex(ShaderCacheKey.sha256Bytes(payload)), digest);
        assertArrayEquals(payload, cache.loadShader(k).orElseThrow());
    }

    @Test
    void concurrentStoresAndLoadsOnSameKeyLeaveZeroTempFiles(@TempDir Path dir) throws Exception {
        Path root = dir.resolve("concurrent-cache");
        ShaderArtifactCache cache = new ShaderArtifactCache(root);
        ShaderCacheKey k = key("src-concurrent");
        byte[] payload = {0x03, 0x02, 0x23, 0x07, 0x10, 0x20, 0x30, 0x40};

        int threads = 8;
        var pool = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<?>>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(
                        pool.submit(() -> {
                            start.await();
                            for (int iter = 0; iter < 5; iter++) {
                                cache.storeShader(k, payload, List.of());
                                assertArrayEquals(payload, cache.loadShader(k).orElseThrow());
                            }
                            return null;
                        }));
            }
            start.countDown();
            for (var f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        try (var stream = Files.walk(root)) {
            long temps = stream.filter(p -> p.getFileName().toString().endsWith(".tmp")).count();
            assertEquals(0L, temps, "concurrent atomic writes must not leave .tmp files behind");
        }
    }
}
