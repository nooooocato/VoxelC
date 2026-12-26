package dev.voxelc.compiler.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("contract")
class CacheAndPostProcessorTest {

    @Test
    void cacheKeyDistinguishesVirtualOverlayAndCapabilities() {
        VirtualShaderOverlay overlayA =
                VirtualShaderOverlay.of(
                        Map.of(
                                "common/backend_config.slang",
                                "typealias ActiveVisBuffer = VisBufferSsbo;"));
        VirtualShaderOverlay overlayB =
                VirtualShaderOverlay.of(
                        Map.of(
                                "common/backend_config.slang",
                                "typealias ActiveVisBuffer = VisBufferImageR64;"));

        ShaderCacheKey keyA =
                ShaderCacheKey.forArtifact(
                        "slang-1",
                        "SPIRV",
                        "spirv_1_5",
                        List.of("spvInt64Atomics"),
                        Map.of("A", "1"),
                        "srcDigest",
                        overlayA.contentDigest(),
                        "gpu-1",
                        "passes/clear",
                        "computeMain");
        ShaderCacheKey keyB =
                ShaderCacheKey.forArtifact(
                        "slang-1",
                        "SPIRV",
                        "spirv_1_5",
                        List.of("spvInt64Atomics"),
                        Map.of("A", "1"),
                        "srcDigest",
                        overlayB.contentDigest(),
                        "gpu-1",
                        "passes/clear",
                        "computeMain");
        ShaderCacheKey keyCapDiff =
                ShaderCacheKey.forArtifact(
                        "slang-1",
                        "SPIRV",
                        "spirv_1_5",
                        List.of("spvInt64Atomics", "spvGroupNonUniformBallot"),
                        Map.of("A", "1"),
                        "srcDigest",
                        overlayA.contentDigest(),
                        "gpu-1",
                        "passes/clear",
                        "computeMain");

        assertNotEquals(keyA.artifactId(), keyB.artifactId());
        assertNotEquals(keyA.artifactId(), keyCapDiff.artifactId());
        assertEquals(4, ShaderCacheKey.SCHEMA_VERSION);
    }

    @Test
    void artifactCacheStoresAndLoadsRoundTrip(@TempDir Path tempDir) throws Exception {
        ShaderArtifactCache cache = new ShaderArtifactCache(tempDir);
        ShaderCacheKey key =
                ShaderCacheKey.forArtifact(
                        "slang-1",
                        "SPIRV",
                        "spirv_1_5",
                        List.of(),
                        Map.of(),
                        "src",
                        VirtualShaderOverlay.empty().contentDigest(),
                        "gpu",
                        "passes/clear",
                        "main");

        assertTrue(cache.loadShader(key).isEmpty());
        assertEquals(1L, cache.missCount());

        byte[] spirv = new byte[] {0x03, 0x02, 0x23, 0x07};
        cache.storeShader(key, spirv, List.of("ok"));

        var loaded = cache.loadShader(key);
        assertTrue(loaded.isPresent());
        assertArrayEquals(spirv, loaded.get());
        assertEquals(1L, cache.hitCount());
    }

    @Test
    void missingPayloadSha256InMetaReturnsCacheMiss(@TempDir Path tempDir) throws Exception {
        ShaderArtifactCache cache = new ShaderArtifactCache(tempDir);
        ShaderCacheKey key =
                ShaderCacheKey.forArtifact(
                        "slang-1",
                        "SPIRV",
                        "spirv_1_5",
                        List.of(),
                        Map.of(),
                        "src",
                        VirtualShaderOverlay.empty().contentDigest(),
                        "gpu",
                        "passes/clear",
                        "main");
        byte[] spirv = new byte[] {0x03, 0x02, 0x23, 0x07};
        cache.storeShader(key, spirv, List.of());

        Path metaFile = tempDir.resolve("shaders").resolve(key.artifactId() + ".meta");
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(metaFile)) {
            props.load(in);
        }
        props.remove("payloadSha256");
        try (OutputStream out = Files.newOutputStream(metaFile)) {
            props.store(out, "stripped digest");
        }

        assertTrue(
                cache.loadShader(key).isEmpty(),
                "Meta file missing payloadSha256 must be treated as a cache miss");
        assertEquals(0L, cache.hitCount());
        assertEquals(1L, cache.missCount());
    }

    @Test
    void glslPostProcessorStripsResolveSamplerSuffixes() {
        String raw =
                "uniform sampler2D InColorSampler_0; uniform sampler2D InDepthSampler_0; uniform sampler2D VanillaColorSampler_0;";
        String stripped = GlslPostProcessor.stripResolveSamplerSuffixes(raw);
        assertEquals(
                "uniform sampler2D InColorSampler; uniform sampler2D InDepthSampler; uniform sampler2D VanillaColorSampler;",
                stripped);

        ShaderCompilerBackend stub =
                new ShaderCompilerBackend() {
                    @Override
                    public String backendId() {
                        return "stub";
                    }

                    @Override
                    public String compilerVersionTag() {
                        return "1.0";
                    }

                    @Override
                    public CompiledArtifact compile(CompileRequest request) {
                        return new CompiledArtifact(
                                request.moduleName(),
                                request.entryPoint(),
                                ShaderTarget.GLSL,
                                raw.getBytes(StandardCharsets.UTF_8),
                                List.of(),
                                ShaderReflection.empty());
                    }

                    @Override
                    public void close() {}
                };

        String compiled =
                GlslPostProcessor.compileResolveGlsl460(
                        stub, "fragmentMain", ShaderStage.FRAGMENT, true);
        assertEquals(stripped, compiled);
    }
}
