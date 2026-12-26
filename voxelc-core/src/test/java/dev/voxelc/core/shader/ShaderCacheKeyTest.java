package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ShaderCacheKey} (Spec FR-1 disk double cache).
 *
 * <p>The key is the only thing standing between "reuse yesterday's SPIR-V" and "load a stage the
 * driver never produced", so every input that can change the output is checked individually here.
 */
@Tag("contract")
final class ShaderCacheKeyTest {

    private static ShaderCacheKey key(Map<String, String> defines) {
        return ShaderCacheKey.forArtifact(
                "1.0.0-build",
                "SPIRV",
                "spirv_1_5",
                defines,
                "abc123",
                "vendor=0x10de",
                "passes/clear",
                "clearMain");
    }

    @Test
    void canonicalFormIsStableRegardlessOfDefineInsertionOrder() {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("RASTER_BATCH_SIZE", "12");
        first.put("HEAVY_TILE_CHUNK_QUADS", "256");
        first.put("USE_SHARED_INT64_ATOMICS", "1");

        Map<String, String> reversed = new LinkedHashMap<>();
        reversed.put("USE_SHARED_INT64_ATOMICS", "1");
        reversed.put("HEAVY_TILE_CHUNK_QUADS", "256");
        reversed.put("RASTER_BATCH_SIZE", "12");

        assertEquals(key(first).canonicalForm(), key(reversed).canonicalForm());
        assertEquals(
                key(first).artifactId(),
                key(reversed).artifactId(),
                "same inputs in a different order must be the same cache entry");
    }

    @Test
    void definesAreRenderedInSortedOrder() {
        Map<String, String> defines = new HashMap<>();
        defines.put("ZULU", "1");
        defines.put("ALPHA", "2");
        String canonical = key(defines).canonicalForm();
        assertTrue(canonical.endsWith("defines=ALPHA=2,ZULU=1"), canonical);
    }

    @Test
    void everyInputThatCanChangeOutputChangesTheArtifactId() {
        String baseline = key(Map.of("A", "1")).artifactId();

        assertNotEquals(
                baseline,
                variant(
                        "2.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "Slang build tag");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "GLSL",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "target");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "glsl_460",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "profile");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "2"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "define value");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1", "B", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "added define");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "def456",
                        "vendor=0x10de",
                        "passes/clear",
                        "clearMain"),
                "source digest");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x1002",
                        "passes/clear",
                        "clearMain"),
                "gpu identity");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/clear",
                        "otherMain"),
                "entry point");
        assertNotEquals(
                baseline,
                variant(
                        "1.0.0-build",
                        "SPIRV",
                        "spirv_1_5",
                        Map.of("A", "1"),
                        "abc123",
                        "vendor=0x10de",
                        "passes/other",
                        "clearMain"),
                "module name");
        assertNotEquals(
                baseline,
                ShaderCacheKey.forArtifact(
                                "1.0.0-build",
                                "SPIRV",
                                "spirv_1_5",
                                List.of(),
                                Map.of("A", "1"),
                                "abc123",
                                VirtualShaderOverlay.empty().contentDigest(),
                                "vendor=0x10de",
                                "passes/clear",
                                "clearMain",
                                "MAXIMAL",
                                "COLUMN_MAJOR")
                        .artifactId(),
                "optimization level");
        assertNotEquals(
                baseline,
                ShaderCacheKey.forArtifact(
                                "1.0.0-build",
                                "SPIRV",
                                "spirv_1_5",
                                List.of(),
                                Map.of("A", "1"),
                                "abc123",
                                VirtualShaderOverlay.empty().contentDigest(),
                                "vendor=0x10de",
                                "passes/clear",
                                "clearMain",
                                "DEFAULT",
                                "ROW_MAJOR")
                        .artifactId(),
                "matrix layout");
    }

    /**
     * The 2026-12-01 crash: two entry points of one module produced the same artifact id, so a warm
     * cache replayed vertex GLSL into the fragment pipeline and the driver lost the device.
     */
    @Test
    void stagesOfOneModuleNeverShareAnArtifactId() {
        ShaderCacheKey vertex =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "GLSL",
                        "glsl_460",
                        Map.of(),
                        "digest",
                        "gpu",
                        "resolve",
                        "vertexMain");
        ShaderCacheKey fragment =
                ShaderCacheKey.forArtifact(
                        "tag",
                        "GLSL",
                        "glsl_460",
                        Map.of(),
                        "digest",
                        "gpu",
                        "resolve",
                        "fragmentMain");

        assertNotEquals(vertex.artifactId(), fragment.artifactId());
        assertTrue(
                vertex.canonicalForm().contains("|module=resolve|entry=vertexMain"),
                "the module and entry point must be visible in the canonical text: "
                        + vertex.canonicalForm());
    }

    @Test
    void artifactIdIsALowercaseHexSha256() {
        String id = key(Map.of("A", "1")).artifactId();
        assertEquals(64, id.length());
        assertTrue(id.matches("[0-9a-f]{64}"), id);
        assertTrue(
                key(Map.of("A", "1")).canonicalForm().startsWith("schema="),
                "schema version must lead the canonical text so a bump invalidates everything");
    }

    @Test
    void schemaVersionIsAtLeastFourForOptimizationLevelAndMatrixLayout() {
        assertEquals(4, ShaderCacheKey.SCHEMA_VERSION);
    }

    @Test
    void gpuIdentityEncodesVendorDeviceDriverAndPipelineCacheUuid() {
        String identity = ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 0x0005210AL, "deadbeef");

        assertTrue(identity.contains("vendor=0x10de"), identity);
        assertTrue(identity.contains("device=0x1b81"), identity);
        assertTrue(identity.contains("driver=0x0005210a"), identity);
        assertTrue(identity.contains("uuid=deadbeef"), identity);

        assertEquals(
                "vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=none",
                ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 0x0005210AL, null),
                "a missing pipeline cache UUID must be distinguishable from an empty one");
        assertEquals(
                ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 5L, ""),
                ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 5L, "   "));
    }

    @Test
    void sha256HelpersAgreeAndMatchKnownVector() {
        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ShaderCacheKey.sha256Hex("abc"),
                "SHA-256 of 'abc'");
        assertEquals(32, ShaderCacheKey.sha256Bytes("abc".getBytes()).length);
    }

    @Test
    void blankInputsAreRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                " ", "SPIRV", "spirv_1_5", Map.of(), "abc", "gpu", "m", "e"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                "v", "", "spirv_1_5", Map.of(), "abc", "gpu", "m", "e"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                "v", "SPIRV", "spirv_1_5", Map.of(), "", "gpu", "m", "e"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                "v", "SPIRV", "spirv_1_5", Map.of(), "abc", "gpu", "", "e"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                "v", "SPIRV", "spirv_1_5", Map.of(), "abc", "gpu", "m", ""));
        assertThrows(
                NullPointerException.class,
                () ->
                        ShaderCacheKey.forArtifact(
                                "v", "SPIRV", "spirv_1_5", null, "abc", "gpu", "m", "e"));
    }

    private static String variant(
            String slang,
            String target,
            String profile,
            Map<String, String> defines,
            String digest,
            String gpu,
            String module,
            String entry) {
        return ShaderCacheKey.forArtifact(
                        slang, target, profile, defines, digest, gpu, module, entry)
                .artifactId();
    }
}
