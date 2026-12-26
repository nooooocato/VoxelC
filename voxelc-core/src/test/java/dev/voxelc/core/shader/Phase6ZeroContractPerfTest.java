package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for FR-6:
 *
 * <ul>
 *   <li>{@code tile_prefix_sum.slang} 0-occlusion Phase-2 indirect zeroing
 *   <li>{@code resolve.slang} sky-pixel {@code discard}
 *   <li>{@code blit_voxel.slang} empty-tile shared load
 * </ul>
 */
@Tag("contract")
final class Phase6ZeroContractPerfTest {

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
    void tilePrefixSumZeroesPhase2IndirectOnZeroOcclusionAndCompiles() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                src.contains("occCount == 0u && occQuads == 0u"),
                "tile_prefix_sum.slang must explicitly zero Phase-2 indirect on 0 occlusion");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void resolveDiscardsSkyPixelsAndCompilesToGlsl460() throws IOException {
        String src =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/resolve.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(src.contains("discard;"), "resolve.slang must discard sky pixels");

        String glsl =
                compiler.compile(
                                CompileRequest.classpath(
                                        "resolve",
                                        "fragmentMain",
                                        ShaderCompileOptions.glsl460(
                                                Map.of("VOXELC_WRITE_DEPTH", "1"))))
                        .asUtf8Text();
        assertTrue(glsl.contains("discard;"), "compiled resolve GLSL must retain sky discard");
    }

    @Test
    void blitVoxelCompilesCleanlyWithEmptyTileAndSkyEarlyReturn() throws IOException {
        String classifySrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_classify.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                classifySrc.contains("(uTileTotalCounts[tile32Idx] & 0x7FFFFFFFu) == 0u"),
                "tile_classify.slang must return early on empty 32x32 tiles before VisBuffer reads");
        String blitSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        int skyCheck = blitSrc.indexOf("isSkyVis(packed)");
        int firstStore = blitSrc.indexOf("uOutColor[pixelCoord]");
        assertTrue(
                skyCheck >= 0 && firstStore > skyCheck,
                "blit_voxel.slang must return early on sky pixels before any uOutColor/uOutDepth store");

        String sinkSrc =
                Files.readString(
                        Path.of(
                                "src/main/java/dev/voxelc/core/vulkan/runtime/VulkanRenderGraphCommandSink.java"),
                        StandardCharsets.UTF_8);
        assertTrue(
                sinkSrc.contains("vkCmdClearColorImage")
                        && sinkSrc.contains("VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL"),
                "VulkanRenderGraphCommandSink must issue hardware vkCmdClearColorImage fast clear");

        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        VulkanFrameExecutor.executeWorldWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 0, false, false, false),
                        false,
                        target),
                sink);
        assertTrue(
                sink.fastClearedOutput(),
                "RenderGraphExecutor must enable Fast Clear for shaded modes");
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                sink.imageOldLayoutBefore("blit_voxel", EngineGraphResource.OUT_COLOR));
        assertEquals(
                VK10.VK_IMAGE_LAYOUT_GENERAL,
                sink.imageNewLayoutBefore("blit_voxel", EngineGraphResource.OUT_COLOR));

        sink.reset();
        VulkanFrameExecutor.executeWorldWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.TILE_HEATMAP,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.TILE_HEATMAP, true, 0, false, false, false),
                        true,
                        target),
                sink);
        assertFalse(
                sink.fastClearedOutput(),
                "RenderGraphExecutor must skip Fast Clear for non-shaded debug views");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(Map.of())));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }
}
