package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract test verifying {@code passes/blit_voxel.slang} computes screen-space texture derivatives
 * ({@code dtiledDx}/{@code dtiledDy}) in physical world-meter units using {@code t} (not {@code t *
 * invLodScale}), preventing {@code -L} mip-level jumps across {@code LOD 0 <-> LOD 1..5} Clipmap
 * seams.
 */
@Tag("contract")
final class BlitVoxelMipContinuityContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void blitVoxelDerivativesUseWorldMeterDepthWithoutDividingByLodScale() throws IOException {
        String src;
        try (InputStream in =
                BlitVoxelMipContinuityContractTest.class
                        .getClassLoader()
                        .getResourceAsStream("assets/voxelc/shaders/passes/blit_voxel.slang")) {
            assertNotNull(in, "Missing blit_voxel.slang resource");
            src = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        assertFalse(
                src.contains("tInvLod"),
                "blit_voxel.slang must not scale dtiledDx/dtiledDy by tInvLod (causes -L mip sharpening seam)");
        assertTrue(
                src.contains("twoInvW * t") && src.contains("twoInvH * t"),
                "blit_voxel.slang must scale dtiledDx/dtiledDy by world-meter t for LOD 0..5 mip continuity");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }
}
