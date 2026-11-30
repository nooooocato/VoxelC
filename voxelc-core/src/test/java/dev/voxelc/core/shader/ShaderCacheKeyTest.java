package dev.voxelc.core.shader;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ShaderCacheKey} (Spec FR-1 disk double cache).
 *
 * <p>The key is the only thing standing between "reuse yesterday's SPIR-V" and "load a binary the
 * driver did not produce for this source", so every input that can change the output is checked
 * individually here.
 */
final class ShaderCacheKeyTest {

    private static ShaderCacheKey key(Map<String, String> defines) {
        return ShaderCacheKey.of("1.0.0-build", "SPIRV", "spirv_1_5", defines, "abc123", "vendor=0x10de");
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
        assertEquals(key(first).artifactId(), key(reversed).artifactId(),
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

        assertNotEquals(baseline, ShaderCacheKey.of("2.0.0-build", "SPIRV", "spirv_1_5",
                Map.of("A", "1"), "abc123", "vendor=0x10de").artifactId(), "Slang build tag");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "GLSL", "spirv_1_5",
                Map.of("A", "1"), "abc123", "vendor=0x10de").artifactId(), "target");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "SPIRV", "glsl_460",
                Map.of("A", "1"), "abc123", "vendor=0x10de").artifactId(), "profile");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "SPIRV", "spirv_1_5",
                Map.of("A", "2"), "abc123", "vendor=0x10de").artifactId(), "define value");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "SPIRV", "spirv_1_5",
                Map.of("A", "1", "B", "1"), "abc123", "vendor=0x10de").artifactId(), "added define");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "SPIRV", "spirv_1_5",
                Map.of("A", "1"), "def456", "vendor=0x10de").artifactId(), "source digest");
        assertNotEquals(baseline, ShaderCacheKey.of("1.0.0-build", "SPIRV", "spirv_1_5",
                Map.of("A", "1"), "abc123", "vendor=0x1002").artifactId(), "gpu identity");
    }

    @Test
    void artifactIdIsALowercaseHexSha256() {
        String id = key(Map.of("A", "1")).artifactId();
        assertEquals(64, id.length());
        assertTrue(id.matches("[0-9a-f]{64}"), id);
        assertTrue(key(Map.of("A", "1")).canonicalForm().startsWith("schema="),
                "schema version must lead the canonical text so a bump invalidates everything");
    }

    @Test
    void gpuIdentityEncodesVendorDeviceDriverAndPipelineCacheUuid() {
        String identity = ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 0x0005210AL, "deadbeef");

        assertTrue(identity.contains("vendor=0x10de"), identity);
        assertTrue(identity.contains("device=0x1b81"), identity);
        assertTrue(identity.contains("driver=0x0005210a"), identity);
        assertTrue(identity.contains("uuid=deadbeef"), identity);

        assertEquals("vendor=0x10de;device=0x1b81;driver=0x0005210a;uuid=none",
                ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 0x0005210AL, null),
                "a missing pipeline cache UUID must be distinguishable from an empty one");
        assertEquals(ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 5L, ""),
                ShaderCacheKey.gpuIdentity(0x10DE, 0x1B81, 5L, "   "));
    }

    @Test
    void sha256HelpersAgreeAndMatchKnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ShaderCacheKey.sha256Hex("abc"), "SHA-256 of 'abc'");
        assertEquals(32, ShaderCacheKey.sha256Bytes("abc".getBytes()).length);
    }

    @Test
    void blankInputsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ShaderCacheKey.of(" ", "SPIRV", "spirv_1_5", Map.of(), "abc", "gpu"));
        assertThrows(IllegalArgumentException.class,
                () -> ShaderCacheKey.of("v", "", "spirv_1_5", Map.of(), "abc", "gpu"));
        assertThrows(IllegalArgumentException.class,
                () -> ShaderCacheKey.of("v", "SPIRV", "spirv_1_5", Map.of(), "", "gpu"));
        assertThrows(NullPointerException.class,
                () -> ShaderCacheKey.of("v", "SPIRV", "spirv_1_5", null, "abc", "gpu"));
    }
}
