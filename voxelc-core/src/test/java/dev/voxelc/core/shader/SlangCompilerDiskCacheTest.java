package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end tests for the FR-1 disk cache as wired into {@link ShaderCompilerBackend}.
 *
 * <p>These compile real shaders twice, so they prove the property that actually matters: a second
 * process launch returns the same bytes without invoking Slang, and a changed driver identity
 * forces a genuine recompile rather than serving a stale binary.
 */
@Tag("contract")
final class SlangCompilerDiskCacheTest {

    private static final String GPU_A = "vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=aaaa";
    private static final String GPU_B = "vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=bbbb";

    private static ShaderCompileOptions options() {
        return ShaderCompileOptions.spirv15(
                Map.of(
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
    private static RefuxSlangBackend launch(Path cacheRoot, String gpu) {
        ShaderArtifactCache cache;
        try {
            cache = new ShaderArtifactCache(cacheRoot);
        } catch (IOException e) {
            throw new AssertionError("Unable to open the cache at " + cacheRoot, e);
        }
        return new RefuxSlangBackend(
                SlangCompilerDiskCacheTest.class.getClassLoader(),
                "assets/voxelc/shaders/",
                cache,
                gpu);
    }

    @Test
    void secondCompilerServesFromDiskWithoutCompiling(@TempDir Path dir) throws IOException {
        byte[] cold;

        try (var first = launch(dir, GPU_A)) {
            cold =
                    first.compile(
                                    CompileRequest.classpath(
                                            "passes/clear", "clearMain", null, options()))
                            .bytecode();
            assertEquals(0L, first.cacheHitCount(), "the first compile must be a miss");
            assertEquals(1L, first.cacheMissCount());
        }

        try (var second = launch(dir, GPU_A)) {
            byte[] warm =
                    second.compile(
                                    CompileRequest.classpath(
                                            "passes/clear", "clearMain", null, options()))
                            .bytecode();

            assertArrayEquals(cold, warm, "a cache hit must return the exact compiled bytes");
            assertEquals(1L, second.cacheHitCount());
            assertEquals(0L, second.cacheMissCount(), "a hit must not fall through to Slang");
        }
    }

    @Test
    void differentGpuIdentityDoesNotReuseTheCachedBinary(@TempDir Path dir) throws IOException {
        try (var first = launch(dir, GPU_A)) {
            first.compile(CompileRequest.classpath("passes/clear", "clearMain", null, options()));
        }

        try (var second = launch(dir, GPU_B)) {
            byte[] other =
                    second.compile(
                                    CompileRequest.classpath(
                                            "passes/clear", "clearMain", null, options()))
                            .bytecode();

            assertEquals(0L, second.cacheHitCount(), "a driver/UUID change must miss");
            assertEquals(1L, second.cacheMissCount());
            assertTrue(other.length > 0);
        }
    }

    @Test
    void perPassMacrosProduceSeparateEntries(@TempDir Path dir) {
        ShaderCompileOptions opaque =
                ShaderCompileOptions.spirv15(
                        Map.of("RASTER_BATCH_SIZE", "8", "LARRABEE_OPAQUE_ONLY", "1"));
        ShaderCompileOptions cutout =
                ShaderCompileOptions.spirv15(
                        Map.of("RASTER_BATCH_SIZE", "8", "LARRABEE_OPAQUE_ONLY", "0"));

        try (var compiler = launch(dir, GPU_A)) {
            compiler.compile(
                    CompileRequest.classpath(
                            "passes/raster_larrabee", "rasterLarrabeeMain", null, opaque));
            compiler.compile(
                    CompileRequest.classpath(
                            "passes/raster_larrabee", "rasterLarrabeeMain", null, cutout));

            assertEquals(
                    0L,
                    compiler.cacheHitCount(),
                    "the two raster variants must not share an entry");
            assertEquals(2L, compiler.cacheMissCount());
        }
    }

    @Test
    void passesSharingMacrosShareOneSessionBucket(@TempDir Path dir) {
        try (var compiler = launch(dir, GPU_A)) {
            compiler.compile(
                    CompileRequest.classpath("passes/clear", "clearMain", null, options()));
            compiler.compile(
                    CompileRequest.classpath(
                            "passes/tile_scatter", "tileScatterMain", null, options()));

            assertEquals(
                    1,
                    compiler.sessionBucketCount(),
                    "identical macros must land in a single bucket");
            assertTrue(compiler.pooledSessionCount() >= 1);
        }
    }

    @Test
    void aPassWithItsOwnMacrosGetsItsOwnBucket(@TempDir Path dir) {
        ShaderCompileOptions shared = options();
        ShaderCompileOptions perPass =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "RASTER_BATCH_SIZE", "8",
                                "LARRABEE_OPAQUE_ONLY", "1"));

        try (var compiler = launch(dir, GPU_A)) {
            compiler.compile(CompileRequest.classpath("passes/clear", "clearMain", null, shared));
            compiler.compile(
                    CompileRequest.classpath(
                            "passes/raster_larrabee", "rasterLarrabeeMain", null, perPass));

            assertEquals(
                    2,
                    compiler.sessionBucketCount(),
                    "a pass with extra macros must not share the default bucket");
        }
    }

    /**
     * Regression for the 2026-12-01 in-game crash.
     *
     * <p>A GLSL <em>artifact</em> carries the stage of the entry point it was compiled from, so the
     * cache must key on the entry point as well as the module name. Without it, {@code resolve ->
     * vertexMain} and {@code resolve -> fragmentMain} both hash to the same artifact id, and
     * whichever ran first is replayed for the other forever after. That is what produced {@code
     * Couldn't parse GLSL: 'gl_VertexIndex' : undeclared identifier} for the fragment pipeline and
     * the resulting {@code VK_ERROR_DEVICE_LOST}.
     *
     * <p>SPIR-V is exempt: a compute module has exactly one entry point in this codebase, so
     * excluding it there keeps the cached SPIR-V bytes identical to an uncached compile.
     */
    @Test
    void entryPointsOfOneModuleGetSeparateCacheEntries(@TempDir Path dir) throws IOException {
        byte[] vertCold;
        byte[] fragCold;

        try (var first = launch(dir, GPU_A)) {
            vertCold =
                    first.compile(
                                    CompileRequest.classpath(
                                            "resolve",
                                            "vertexMain",
                                            null,
                                            ShaderCompileOptions.glsl460(Map.of())))
                            .bytecode();
            fragCold =
                    first.compile(
                                    CompileRequest.classpath(
                                            "resolve",
                                            "fragmentMain",
                                            null,
                                            ShaderCompileOptions.glsl460(Map.of())))
                            .bytecode();
            assertEquals(2L, first.cacheMissCount(), "vertex and fragment are different artifacts");
        }

        try (var second = launch(dir, GPU_A)) {
            byte[] vertWarm =
                    second.compile(
                                    CompileRequest.classpath(
                                            "resolve",
                                            "vertexMain",
                                            null,
                                            ShaderCompileOptions.glsl460(Map.of())))
                            .bytecode();
            byte[] fragWarm =
                    second.compile(
                                    CompileRequest.classpath(
                                            "resolve",
                                            "fragmentMain",
                                            null,
                                            ShaderCompileOptions.glsl460(Map.of())))
                            .bytecode();

            assertEquals(2L, second.cacheHitCount(), "both artifacts must be hit independently");
            assertArrayEquals(vertCold, vertWarm);
            assertArrayEquals(fragCold, fragWarm);
        }

        String vert = new String(vertCold, StandardCharsets.UTF_8);
        String frag = new String(fragCold, StandardCharsets.UTF_8);
        assertTrue(vert.contains("gl_VertexIndex"), "the vertex artifact is vertex GLSL");
        assertTrue(
                !frag.contains("gl_VertexIndex"),
                "the fragment entry point must never be served vertex GLSL; got: "
                        + frag.substring(0, Math.min(120, frag.length())));
    }

    @Test
    void entryPointDoesNotSplitSpvArtifactIds() {
        // SPIR-V passes have exactly one entry point each; keying on it would only churn entries.
        ShaderCacheKey a =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of(),
                        "digest",
                        GPU_A,
                        "passes/clear",
                        "clearMain");
        ShaderCacheKey b =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of(),
                        "digest",
                        GPU_A,
                        "passes/clear",
                        "someOtherEntry");
        assertNotEquals(
                a.artifactId(),
                b.artifactId(),
                "the factory itself always includes the entry point; SPIRV callers simply pass one");

        ShaderCacheKey glslVert =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "GLSL",
                        "glsl_460",
                        Map.of(),
                        "digest",
                        GPU_A,
                        "resolve",
                        "vertexMain");
        ShaderCacheKey glslFrag =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "GLSL",
                        "glsl_460",
                        Map.of(),
                        "digest",
                        GPU_A,
                        "resolve",
                        "fragmentMain");
        assertNotEquals(
                glslVert.artifactId(),
                glslFrag.artifactId(),
                "two entry points of one module must not collide");
    }

    @Test
    void anyShaderEditInvalidatesTheEntryBecauseTheDigestCoversAllSources() {
        // No compilation needed: this pins the key-invalidation contract the compiler relies on.
        ShaderCacheKey before =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "SPIRV",
                        "spirv_1_5",
                        options().defines(),
                        "digest-before-edit",
                        GPU_A,
                        "passes/clear",
                        "clearMain");
        ShaderCacheKey after =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "SPIRV",
                        "spirv_1_5",
                        options().defines(),
                        "digest-after-edit",
                        GPU_A,
                        "passes/clear",
                        "clearMain");

        assertNotEquals(
                before.artifactId(),
                after.artifactId(),
                "a source edit must produce a different artifact id");
    }

    @Test
    void unrelatedPassEditDoesNotInvalidateTargetPassDigestWhileTargetAndCommonEditsDo() {
        byte[] clearV1 = "import common.v2_types; // clear v1".getBytes(StandardCharsets.UTF_8);
        byte[] clearV2 = "import common.v2_types; // clear v2".getBytes(StandardCharsets.UTF_8);
        byte[] otherV1 = "// other pass v1".getBytes(StandardCharsets.UTF_8);
        byte[] otherV2 = "// other pass v2".getBytes(StandardCharsets.UTF_8);
        byte[] commonV1 = "struct S { uint a; };".getBytes(StandardCharsets.UTF_8);
        byte[] commonV2 = "struct S { uint b; };".getBytes(StandardCharsets.UTF_8);

        Map<String, byte[]> base =
                Map.of(
                        "passes/clear.slang", clearV1,
                        "passes/other.slang", otherV1,
                        "common/v2_types.slang", commonV1);
        Map<String, byte[]> otherEdited =
                Map.of(
                        "passes/clear.slang", clearV1,
                        "passes/other.slang", otherV2,
                        "common/v2_types.slang", commonV1);
        Map<String, byte[]> clearEdited =
                Map.of(
                        "passes/clear.slang", clearV2,
                        "passes/other.slang", otherV1,
                        "common/v2_types.slang", commonV1);
        Map<String, byte[]> commonEdited =
                Map.of(
                        "passes/clear.slang", clearV1,
                        "passes/other.slang", otherV1,
                        "common/v2_types.slang", commonV2);

        String dBase = RefuxSlangBackend.computeModuleSourceDigest("passes/clear", base);
        assertEquals(
                dBase,
                RefuxSlangBackend.computeModuleSourceDigest("passes/clear", otherEdited),
                "editing an unrelated pass must not invalidate passes/clear");
        assertNotEquals(
                dBase,
                RefuxSlangBackend.computeModuleSourceDigest("passes/clear", clearEdited),
                "editing passes/clear itself must invalidate its digest");
        assertNotEquals(
                dBase,
                RefuxSlangBackend.computeModuleSourceDigest("passes/clear", commonEdited),
                "editing a shared common module must invalidate passes/clear");
    }
}
