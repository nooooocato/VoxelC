package dev.voxelc.compiler.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("contract")
class CompilerApiContractTest {

    @Test
    void enumsExposeExpectedConstants() {
        assertEquals(ShaderStage.COMPUTE, ShaderStage.valueOf("COMPUTE"));
        assertEquals(ShaderStage.VERTEX, ShaderStage.valueOf("VERTEX"));
        assertEquals(ShaderStage.FRAGMENT, ShaderStage.valueOf("FRAGMENT"));

        assertEquals(ShaderTarget.SPIRV, ShaderTarget.valueOf("SPIRV"));
        assertEquals(ShaderTarget.GLSL, ShaderTarget.valueOf("GLSL"));

        assertEquals(ShaderMatrixLayout.COLUMN_MAJOR, ShaderMatrixLayout.valueOf("COLUMN_MAJOR"));
        assertEquals(ShaderMatrixLayout.ROW_MAJOR, ShaderMatrixLayout.valueOf("ROW_MAJOR"));

        assertEquals(ShaderOptLevel.NONE, ShaderOptLevel.valueOf("NONE"));
        assertEquals(ShaderOptLevel.HIGH, ShaderOptLevel.valueOf("HIGH"));
    }

    @Test
    void virtualShaderOverlayNormalizesPathsAndIsImmutable() {
        VirtualShaderOverlay overlay =
                VirtualShaderOverlay.of(
                        Map.of(
                                "common\\backend_config.slang", "module backend_config;",
                                "/passes/clear.slang", "[shader(\"compute\")] void main() {}"));

        assertEquals(2, overlay.files().size());
        assertEquals("module backend_config;", overlay.files().get("common/backend_config.slang"));
        assertEquals(
                "[shader(\"compute\")] void main() {}", overlay.files().get("passes/clear.slang"));
        assertThrows(
                UnsupportedOperationException.class, () -> overlay.files().put("x.slang", "bad"));

        VirtualShaderOverlay empty = VirtualShaderOverlay.empty();
        assertTrue(empty.isEmpty());
        assertNotEquals(empty.contentDigest(), overlay.contentDigest());
    }

    @Test
    void compileOptionsFactoryMethodsProvideStandardDefaults() {
        ShaderCompileOptions spirv = ShaderCompileOptions.spirv15(Map.of("FOO", "1"));
        assertEquals(ShaderTarget.SPIRV, spirv.target());
        assertEquals(ShaderCompileOptions.PROFILE_SPIRV_1_5, spirv.profile());
        assertEquals(ShaderMatrixLayout.COLUMN_MAJOR, spirv.matrixLayout());
        assertEquals(ShaderOptLevel.HIGH, spirv.optimizationLevel());
        assertEquals("1", spirv.defines().get("FOO"));
        assertTrue(spirv.overlay().isEmpty());

        ShaderCompileOptions glsl = ShaderCompileOptions.glsl460(Map.of());
        assertEquals(ShaderTarget.GLSL, glsl.target());
        assertEquals(ShaderCompileOptions.PROFILE_GLSL_460, glsl.profile());

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ShaderCompileOptions(
                                ShaderTarget.SPIRV,
                                "   ",
                                List.of(),
                                Map.of(),
                                ShaderMatrixLayout.COLUMN_MAJOR,
                                ShaderOptLevel.HIGH,
                                VirtualShaderOverlay.empty()));
    }

    @Test
    void compileRequestAndArtifactEnforceValidationAndDefensiveCopies() {
        ShaderCompileOptions options = ShaderCompileOptions.spirv15();
        CompileRequest classpathReq =
                CompileRequest.classpath("passes/clear", "computeMain", options);
        assertEquals("passes/clear", classpathReq.moduleName());
        assertEquals("computeMain", classpathReq.entryPoint());
        assertNull(classpathReq.stage());
        assertNull(classpathReq.inlineSource());

        CompileRequest sourceReq =
                CompileRequest.inline(
                        "test_mod", "void main() {}", "main", ShaderStage.COMPUTE, options);
        assertEquals(ShaderStage.COMPUTE, sourceReq.stage());
        assertEquals("void main() {}", sourceReq.inlineSource());

        byte[] raw = "hello".getBytes(StandardCharsets.UTF_8);
        CompiledArtifact artifact =
                new CompiledArtifact(
                        "test_mod",
                        "main",
                        ShaderTarget.GLSL,
                        raw,
                        List.of("warn"),
                        ShaderReflection.empty());
        assertTrue(ShaderReflection.empty().structs().isEmpty());
        ShaderReflection.StructLayout sampleLayout =
                new ShaderReflection.StructLayout(
                        "Sample", 32, 20, List.of(new ShaderReflection.StructField(0, "a", 0, 20)));
        assertEquals(12, sampleLayout.paddingBytes());
        assertEquals(12.0 / 32.0, sampleLayout.paddingWasteRatio(), 1e-6);
        ShaderReflection fourArg = new ShaderReflection(List.of(), List.of(), List.of(8, 8, 1), 0);
        assertTrue(fourArg.structs().isEmpty());
        raw[0] = 'X';

        assertEquals("hello", artifact.asUtf8Text());
        byte[] copy = artifact.bytecode();
        copy[0] = 'Y';
        assertArrayEquals("hello".getBytes(StandardCharsets.UTF_8), artifact.bytecode());
        assertEquals(List.of("warn"), artifact.diagnostics());
    }

    @Test
    void exceptionAndBackendSpiContractWorkWithoutThirdPartyTypes() {
        ShaderCompilationException ex =
                new ShaderCompilationException("passes/clear", "link failed", "error X001");
        assertEquals("passes/clear", ex.moduleName());
        assertEquals("error X001", ex.diagnostics());
        assertTrue(ex.getMessage().contains("passes/clear"));
        assertTrue(ex.getMessage().contains("error X001"));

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
                                request.options().target(),
                                new byte[] {1, 2, 3, 4},
                                List.of(),
                                ShaderReflection.empty());
                    }

                    @Override
                    public void close() {}
                };

        List<CompiledArtifact> batch =
                stub.compileBatch(
                        List.of(
                                CompileRequest.classpath(
                                        "a", "main", ShaderCompileOptions.spirv15())));
        assertEquals(1, batch.size());
        assertEquals("stub", stub.backendId());
        assertEquals(0L, stub.cacheHitCount());
        assertEquals(0L, stub.cacheMissCount());
    }
}
