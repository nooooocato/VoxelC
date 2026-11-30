package dev.voxelc.core.shader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for the FR-1 disk cache as wired into {@link SlangShaderCompiler}.
 *
 * <p>These compile real shaders twice, so they prove the property that actually matters: a second
 * process launch returns the same bytes without invoking Slang, and a changed driver identity
 * forces a genuine recompile rather than serving a stale binary.
 */
final class SlangCompilerDiskCacheTest {

    private static final String GPU_A = "vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=aaaa";
    private static final String GPU_B = "vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=bbbb";

    private static ShaderCompileOptions options() {
        return ShaderCompileOptions.spirv15(Map.of(
                "RASTER_BATCH_SIZE", "8",
                "TRANSLUCENT_BATCH_SIZE", "4",
                "HEAVY_TILE_CHUNK_QUADS", "256",
                "CUTOUT_COMPACT_CAP", "256",
                "ENABLE_CUTOUT_ALPHA_MASK", "1"));
    }

    /**
     * Builds a compiler as a fresh "process launch" would: a new {@link ShaderArtifactCache}
     * instance over the same directory, so hit/miss counters start at zero each time.
     */
    private static SlangShaderCompiler launch(Path cacheRoot, String gpu) {
        ShaderArtifactCache cache;
        try {
            cache = new ShaderArtifactCache(cacheRoot);
        } catch (IOException e) {
            throw new AssertionError("Unable to open the cache at " + cacheRoot, e);
        }
        return new SlangShaderCompiler(
                SlangCompilerDiskCacheTest.class.getClassLoader(),
                "assets/voxelc/shaders/",
                cache,
                gpu);
    }

    @Test
    void secondCompilerServesFromDiskWithoutCompiling(@TempDir Path dir) throws IOException {
        byte[] cold;

        try (var first = launch(dir, GPU_A)) {
            cold = first.compileModule("passes/clear", "clearMain", null, options()).bytecode();
            assertEquals(0L, first.cacheHitCount(), "the first compile must be a miss");
            assertEquals(1L, first.cacheMissCount());
        }

        try (var second = launch(dir, GPU_A)) {
            byte[] warm = second.compileModule("passes/clear", "clearMain", null, options()).bytecode();

            assertArrayEquals(cold, warm, "a cache hit must return the exact compiled bytes");
            assertEquals(1L, second.cacheHitCount());
            assertEquals(0L, second.cacheMissCount(), "a hit must not fall through to Slang");
        }
    }

    @Test
    void differentGpuIdentityDoesNotReuseTheCachedBinary(@TempDir Path dir) throws IOException {
        try (var first = launch(dir, GPU_A)) {
            first.compileModule("passes/clear", "clearMain", null, options());
        }

        try (var second = launch(dir, GPU_B)) {
            byte[] other = second.compileModule("passes/clear", "clearMain", null, options()).bytecode();

            assertEquals(0L, second.cacheHitCount(), "a driver/UUID change must miss");
            assertEquals(1L, second.cacheMissCount());
            assertTrue(other.length > 0);
        }
    }

    @Test
    void perPassMacrosProduceSeparateEntries(@TempDir Path dir) {
        ShaderCompileOptions opaque = ShaderCompileOptions.spirv15(Map.of(
                "RASTER_BATCH_SIZE", "8", "LARRABEE_OPAQUE_ONLY", "1"));
        ShaderCompileOptions cutout = ShaderCompileOptions.spirv15(Map.of(
                "RASTER_BATCH_SIZE", "8", "LARRABEE_OPAQUE_ONLY", "0"));

        try (var compiler = launch(dir, GPU_A)) {
            compiler.compileModule("passes/raster_larrabee", "rasterLarrabeeMain", null, opaque);
            compiler.compileModule("passes/raster_larrabee", "rasterLarrabeeMain", null, cutout);

            assertEquals(0L, compiler.cacheHitCount(),
                    "the two raster variants must not share an entry");
            assertEquals(2L, compiler.cacheMissCount());
        }
    }

    @Test
    void passesSharingMacrosShareOneSessionBucket(@TempDir Path dir) {
        try (var compiler = launch(dir, GPU_A)) {
            compiler.compileModule("passes/clear", "clearMain", null, options());
            compiler.compileModule("passes/tile_scatter", "tileScatterMain", null, options());

            assertEquals(1, compiler.sessionBucketCount(),
                    "identical macros must land in a single bucket");
            assertTrue(compiler.pooledSessionCount() >= 1);
        }
    }

    @Test
    void aPassWithItsOwnMacrosGetsItsOwnBucket(@TempDir Path dir) {
        ShaderCompileOptions shared = options();
        ShaderCompileOptions perPass = ShaderCompileOptions.spirv15(Map.of(
                "RASTER_BATCH_SIZE", "8",
                "LARRABEE_OPAQUE_ONLY", "1"));

        try (var compiler = launch(dir, GPU_A)) {
            compiler.compileModule("passes/clear", "clearMain", null, shared);
            compiler.compileModule("passes/raster_larrabee", "rasterLarrabeeMain", null, perPass);

            assertEquals(2, compiler.sessionBucketCount(),
                    "a pass with extra macros must not share the default bucket");
        }
    }

    @Test
    void anyShaderEditInvalidatesTheEntryBecauseTheDigestCoversAllSources() {
        // No compilation needed: this pins the key-invalidation contract the compiler relies on.
        ShaderCacheKey before = ShaderCacheKey.of("tag", "SPIRV", "spirv_1_5",
                options().defines(), "digest-before-edit", GPU_A);
        ShaderCacheKey after = ShaderCacheKey.of("tag", "SPIRV", "spirv_1_5",
                options().defines(), "digest-after-edit", GPU_A);

        assertNotEquals(before.artifactId(), after.artifactId(),
                "a source edit must produce a different artifact id");
    }
}
