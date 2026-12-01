package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;

import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 2 {@code raster_translucent.slang} shared-memory slimming,
 * on-demand {@code g_SceneColor} reads, uniform-warp homography coalescing, and
 * {@code TRANSLUCENT_BATCH_SIZE} specialization.
 */
final class TranslucentShaderContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = new RefuxSlangBackend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void rasterTranslucentRemovesTileColorGroupsharedAndUsesUniformWarpHomography() throws IOException {
        Path path = Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        assertFalse(src.contains("g_TileColor"),
                "raster_translucent.slang must not allocate groupshared g_TileColor[512]");
        assertTrue(src.contains("resolveGeneralQuadCoalesced("),
                "raster_translucent.slang must use WaveActiveAllEqual uniform-warp GeneralQuad coalescing");
        assertTrue(src.contains("sampleGeneralQuadAlpha("),
                "raster_translucent.slang must prune zero-alpha pixels before K-buffer insertion");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "8"})
    void compilesRasterTranslucentAcrossTranslucentBatchSizes(String batchSize) {
        ShaderCompileOptions options = ShaderCompileOptions.spirv15(Map.of(
                "TRANSLUCENT_BATCH_SIZE", batchSize
        ));
        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/raster_translucent", "rasterTranslucentMain", ShaderStage.COMPUTE, options
        ));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }
}
