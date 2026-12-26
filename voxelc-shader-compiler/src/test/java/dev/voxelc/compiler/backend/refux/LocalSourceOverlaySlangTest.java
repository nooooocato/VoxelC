package dev.voxelc.compiler.backend.refux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("contract")
class LocalSourceOverlaySlangTest {

    private static final String SHADER_DIR_PROP = "voxelc.shaderDir";
    private String previousShaderDir;

    @BeforeEach
    void captureProperty() {
        previousShaderDir = System.getProperty(SHADER_DIR_PROP);
    }

    @AfterEach
    void restoreProperty() {
        if (previousShaderDir == null) {
            System.clearProperty(SHADER_DIR_PROP);
        } else {
            System.setProperty(SHADER_DIR_PROP, previousShaderDir);
        }
    }

    @Test
    void reusedBackendRecompilesEditedDiskSlangAfterInvalidateSourceCaches(@TempDir Path tempDir)
            throws Exception {
        Path liveShaders = tempDir.resolve("shaders");
        Path commonDir = liveShaders.resolve("common");
        Path passesDir = liveShaders.resolve("passes");
        Files.createDirectories(commonDir);
        Files.createDirectories(passesDir);

        Path constFile = commonDir.resolve("hot_const.slang");
        Path passFile = passesDir.resolve("hot_pass.slang");
        Files.writeString(
                constFile,
                """
                module hot_const;
                public static const uint kHotMagic = 0x11223344u;
                """);
        Files.writeString(
                passFile,
                """
                import common.hot_const;
                [[vk::binding(0, 1)]] RWStructuredBuffer<uint> g_Out;
                [shader("compute")]
                [numthreads(1, 1, 1)]
                void computeMain(uint3 tid : SV_DispatchThreadID) {
                    g_Out[tid.x] = kHotMagic;
                }
                """);

        System.setProperty(SHADER_DIR_PROP, liveShaders.toAbsolutePath().toString());
        ShaderArtifactCache diskCache = new ShaderArtifactCache(tempDir.resolve("cache"));

        try (RefuxSlangBackend backend =
                new RefuxSlangBackend(
                        LocalSourceOverlaySlangTest.class.getClassLoader(),
                        ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                        diskCache,
                        "test-gpu")) {

            CompileRequest req =
                    CompileRequest.classpath(
                            "passes/hot_pass",
                            "computeMain",
                            ShaderCompileOptions.spirv15(Map.of()));
            String digestBefore = backend.baseSourceDigest();
            assertNotNull(digestBefore);

            CompiledArtifact first = backend.compile(req);
            CompiledArtifact cached = backend.compile(req);
            assertArrayEquals(first.bytecode(), cached.bytecode());
            assertEquals(1L, backend.cacheHitCount());

            // Edit imported .slang module on disk under -Dvoxelc.shaderDir
            Files.writeString(
                    constFile,
                    """
                    module hot_const;
                    public static const uint kHotMagic = 0x55667788u;
                    """);

            backend.invalidateSourceCaches();
            assertEquals(
                    0, backend.pooledSessionCount(), "Idle pooled Slang sessions must be evicted");

            String digestAfter = backend.baseSourceDigest();
            assertNotEquals(
                    digestBefore, digestAfter, "Base source digest must refresh after disk edit");

            CompiledArtifact reloaded = backend.compile(req);
            assertFalse(
                    Arrays.equals(first.bytecode(), reloaded.bytecode()),
                    "Recompiled SPIR-V must reflect the edited disk .slang constant instead of stale cache/session");
        }
    }
}
