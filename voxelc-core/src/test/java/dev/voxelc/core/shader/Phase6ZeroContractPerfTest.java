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
    void tilePrefixSumZeroesPhase2IndirectOnZeroOcclusionAndCompiles() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("occCount == 0u && occQuads == 0u"),
                "tile_prefix_sum.slang must explicitly zero Phase-2 indirect on 0 occlusion");

        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/tile_prefix_sum", "tilePrefixSumMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void resolveDiscardsSkyPixelsAndCompilesToGlsl460() throws IOException {
        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/resolve.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("discard;"), "resolve.slang must discard sky pixels");

        String glsl = compiler.compile(CompileRequest.classpath(
                "resolve", "fragmentMain", ShaderCompileOptions.glsl460(Map.of("VOXELC_WRITE_DEPTH", "1"))))
                .asUtf8Text();
        assertTrue(glsl.contains("discard;"), "compiled resolve GLSL must retain sky discard");
    }

    @Test
    void blitVoxelCompilesCleanlyWithEmptyTileAndSkyEarlyReturn() throws IOException {
        String blitSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        int tileCheck = blitSrc.indexOf("(g_TileTotal & 0x7FFFFFFFu) == 0u");
        int skyCheck = blitSrc.indexOf("isSkyVis(packed)");
        int firstStore = blitSrc.indexOf("uOutColor[tid.xy]");
        assertTrue(tileCheck >= 0 && skyCheck > tileCheck && firstStore > skyCheck,
                "blit_voxel.slang must return early on empty tiles and sky pixels before any uOutColor/uOutDepth store");

        String syncSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanSync2.java"),
                StandardCharsets.UTF_8);
        assertTrue(syncSrc.contains("vkCmdClearColorImage")
                        && syncSrc.contains("VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL"),
                "VulkanSync2 must issue hardware vkCmdClearColorImage fast clear with proper layout transitions");

        String execSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameExecutor.java"),
                StandardCharsets.UTF_8);
        assertTrue(execSrc.contains("mode.isShaded()"),
                "VulkanFrameExecutor must enable Fast Clear for shaded modes");

        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                "passes/blit_voxel", "blitVoxelMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }
}
