package dev.voxelc.core.shader;

import dev.voxelc.testutil.SpirvTestAssertions;
import io.github.refux.slang.Stage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for FR-6:
 * <ul>
 *   <li>{@code tile_prefix_sum.slang} 0-occlusion Phase-2 indirect zeroing</li>
 *   <li>{@code resolve.slang} sky-pixel {@code discard}</li>
 *   <li>{@code blit_voxel.slang} empty-tile shared load</li>
 * </ul>
 */
final class Phase6ZeroContractPerfTest {

    private static SlangShaderCompiler compiler;

    @BeforeAll
    static void setUp() {
        compiler = new SlangShaderCompiler();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void tilePrefixSumZeroesPhase2IndirectOnZeroOcclusionAndCompiles() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("occCount == 0u && occQuads == 0u"),
                "tile_prefix_sum.slang must explicitly zero Phase-2 indirect on 0 occlusion");

        CompiledShader compiled = compiler.compileModule(
                "passes/tile_prefix_sum",
                "tilePrefixSumMain",
                Stage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void resolveDiscardsSkyPixelsAndCompilesToGlsl460() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/resolve.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("discard;"), "resolve.slang must discard sky pixels");

        String glsl = compiler.compileModule(
                "resolve",
                "fragmentMain",
                ShaderCompileOptions.glsl460(Map.of("VOXELC_WRITE_DEPTH", "1")))
                .asUtf8Text();
        assertTrue(glsl.contains("discard;"), "compiled resolve GLSL must retain sky discard");
    }

    @Test
    void blitVoxelCompilesCleanlyWithEmptyTileFastPath() {
        CompiledShader compiled = compiler.compileModule(
                "passes/blit_voxel",
                "blitVoxelMain",
                Stage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }
}
