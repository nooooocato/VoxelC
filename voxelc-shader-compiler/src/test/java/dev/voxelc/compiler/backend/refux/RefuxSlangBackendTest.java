package dev.voxelc.compiler.backend.refux;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("contract")
class RefuxSlangBackendTest {

    @Test
    void compilesInlineShaderWithVirtualOverlayAndReusesSessionPool(@TempDir Path tempDir) throws Exception {
        VirtualShaderOverlay overlayA = VirtualShaderOverlay.of(Map.of(
                "virtual_const.slang",
                """
                module virtual_const;
                public static const uint VALUE = 11u;
                """));
        VirtualShaderOverlay overlayB = VirtualShaderOverlay.of(Map.of(
                "virtual_const.slang",
                """
                module virtual_const;
                public static const uint VALUE = 22u;
                """));

        String shader = """
                import virtual_const;
                RWStructuredBuffer<uint> g_Out;
                [shader("compute")]
                [numthreads(1, 1, 1)]
                void computeMain(uint3 tid : SV_DispatchThreadID) {
                    g_Out[tid.x] = VALUE;
                }
                """;

        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            CompiledArtifact a = backend.compile(CompileRequest.inline(
                    "test_virtual_a", shader, "computeMain", ShaderStage.COMPUTE,
                    ShaderCompileOptions.spirv15(Map.of(), overlayA)));
            CompiledArtifact b = backend.compile(CompileRequest.inline(
                    "test_virtual_b", shader, "computeMain", ShaderStage.COMPUTE,
                    ShaderCompileOptions.spirv15(Map.of(), overlayB)));

            assertEquals(ShaderTarget.SPIRV, a.target());
            assertTrue(a.bytecode().length > 16);
            assertTrue(b.bytecode().length > 16);
            assertNotEquals(java.util.Arrays.hashCode(a.bytecode()), java.util.Arrays.hashCode(b.bytecode()));
        }
    }

    @Test
    void sessionPoolSeparatesBucketsByOverlayDigest() {
        VirtualShaderOverlay overlayA = VirtualShaderOverlay.of(Map.of("a.slang", "static const int X = 1;"));
        VirtualShaderOverlay overlayB = VirtualShaderOverlay.of(Map.of("a.slang", "static const int X = 2;"));
        ShaderCompileOptions optsA = ShaderCompileOptions.spirv15(Map.of(), overlayA);
        ShaderCompileOptions optsB = ShaderCompileOptions.spirv15(Map.of(), overlayB);

        assertNotEquals(SlangSessionPool.canonical(optsA), SlangSessionPool.canonical(optsB));
    }

    @Test
    void classpathFileSystemResolvesOverlayBeforeDisk() throws Exception {
        VirtualShaderOverlay overlay = VirtualShaderOverlay.of(Map.of(
                "common/backend_config.slang", "// virtual"));
        ClasspathSlangFileSystem fs = new ClasspathSlangFileSystem(
                RefuxSlangBackendTest.class.getClassLoader(),
                ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                overlay,
                null);
        byte[] bytes = fs.loadFile("common/backend_config.slang");
        assertArrayEquals("// virtual".getBytes(java.nio.charset.StandardCharsets.UTF_8), bytes);
    }

    @Test
    void compilesInlineComputeShaderToPtxOrReportsMissingNvrtc() {
        String shader = """
                RWStructuredBuffer<uint> g_Out;
                [shader("compute")]
                [numthreads(8, 1, 1)]
                void computeMain(uint3 tid : SV_DispatchThreadID) {
                    g_Out[tid.x] = tid.x * 2u + 1u;
                }
                """;
        try (RefuxSlangBackend backend = new RefuxSlangBackend()) {
            try {
                CompiledArtifact ptx = backend.compile(CompileRequest.inline(
                        "test_ptx", shader, "computeMain", ShaderStage.COMPUTE,
                        ShaderCompileOptions.ptx(Map.of(), VirtualShaderOverlay.empty())));
                assertEquals(ShaderTarget.PTX, ptx.target());
                String text = ptx.asUtf8Text();
                assertTrue(text.contains(".version") || text.contains(".entry"),
                        "Expected PTX assembly text, got:\n" + text);
            } catch (ShaderCompilationException ex) {
                assertTrue(ex.getMessage().contains("nvrtc"),
                        "Unexpected PTX compilation failure: " + ex.getMessage());
            }
        }
    }
}
