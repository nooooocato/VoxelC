package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for Phase 1 shading &amp; LightGrid optimizations: {@code sampleLightGridRow3X},
 * {@code kTileFlagHasGeneral} / {@code unpackTileQuadCount}, {@code blit_general} early-out, {@code
 * debug_blit} count masking, and removal of the redundant compute barrier between {@code BlitVoxel}
 * and {@code BlitGeneral}.
 */
@Tag("contract")
final class ShadingAndLightGridContractTest {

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
    void lightSamplingExportsSampleLightGridRow3X() {
        String probeSource =
                """
                module test_light_row3x_probe;
                import common.light_sampling;

                [[vk::binding(0, 0)]] StructuredBuffer<uint> uLightGrid;
                [[vk::binding(1, 0)]] RWStructuredBuffer<float2> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    float2 row[3];
                    sampleLightGridRow3X(uLightGrid, 0u, int(tid.x), 4, 5, row);
                    uOut[0] = row[0] + row[1] + row[2];
                }
                """;

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.inline(
                                "test_light_row3x_probe",
                                probeSource,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void configExportsTileGeneralFlagAndCountUnpackHelpers() {
        String probeSource =
                """
                module test_tile_flag_probe;
                import common.config;

                [[vk::binding(0, 0)]] StructuredBuffer<uint> uCounts;
                [[vk::binding(1, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let raw = uCounts[tid.x] | kTileFlagHasGeneral;
                    uOut[0] = hasTileGeneralFlag(raw) ? unpackTileQuadCount(raw) : (raw & kTileCountMask);
                }
                """;

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.inline(
                                "test_tile_flag_probe",
                                probeSource,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void blitGeneralChecksTileGeneralFlagBeforeReadingVisBuffer() throws IOException {
        Path path = Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_general.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        int flagCheckIdx = src.indexOf("hasTileGeneralFlag(");
        int visReadIdx = src.indexOf("readVisPixel(uVisBuffer");
        if (visReadIdx < 0) {
            visReadIdx = src.indexOf("uVisBuffer[");
        }
        assertTrue(flagCheckIdx >= 0, "blit_general.slang must check hasTileGeneralFlag(...)");
        assertTrue(
                visReadIdx > flagCheckIdx,
                "blit_general.slang must check hasTileGeneralFlag(...) before reading uVisBuffer");
    }

    @Test
    void debugBlitMasksTileCountsWithUnpackTileQuadCount() throws IOException {
        Path path = Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        assertTrue(
                src.contains("unpackTileQuadCount(") || src.contains("0x7FFFFFFFu"),
                "debug_blit.slang must mask bit 31 when reading uTileTotalCounts for TILE_HEATMAP");
    }

    @Test
    void vulkanFrameExecutorOmitsRedundantBarrierBetweenBlitVoxelAndBlitGeneral() {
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

        List<String> passes = sink.executedPasses();
        int blitVoxelIdx = passes.indexOf("blit_voxel");
        int blitGeneralIdx = passes.indexOf("blit_general");
        assertTrue(
                blitVoxelIdx >= 0 && blitGeneralIdx == blitVoxelIdx + 1,
                "Expected blit_voxel immediately followed by blit_general");
        assertEquals(
                0,
                sink.barrierCountBefore("blit_general"),
                "RenderGraphExecutor must not emit a redundant compute barrier between blit_voxel and blit_general");
    }

    @Test
    void blitGeneralEliminatesShadeGeneralQuadPixelDoubleInlining() {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_general",
                                "blitGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        var bindings = SpirvTestAssertions.extractDescriptorBindings(spirv);
        assertTrue(
                bindings.contains("0:16"),
                "blit_general must preserve Set 0 uBlockAtlas binding 0:16");
        assertTrue(
                bindings.contains("1:0"),
                "blit_general must preserve bindless g_Textures binding 1:0");

        int instCount = SpirvTestAssertions.countInstructions(spirv);
        // Baseline with double-inlining was 11,329 instructions; >= 40% reduction requires <=
        // 6,797.
        assertTrue(
                instCount <= 6797,
                "Expected BLIT_GENERAL SPIR-V instruction count <= 6797 (>=40% below 11329), got "
                        + instCount);
    }

    @Test
    void lightSamplingMasksOccludedDiagonalsEvenInDarkBranch() throws IOException {
        Path path = Path.of("src/main/resources/assets/voxelc/shaders/common/light_sampling.slang");
        String src = Files.readString(path, StandardCharsets.UTF_8);
        int rowAccumIdx = src.indexOf("evalBSpline3x3RowAccum(");
        int darkIdx = src.indexOf("if (isDark)", rowAccumIdx);
        assertTrue(rowAccumIdx >= 0 && darkIdx > rowAccumIdx);
        String beforeDark = src.substring(rowAccumIdx, darkIdx);
        assertTrue(
                beforeDark.contains("(bU0 && bV)"),
                "evalBSpline3x3RowAccum must mask (bU0 && bV) diagonals before dark-cave early return so 0xFF emissive solids cannot leak through solid corners");
        assertTrue(
                beforeDark.contains("(bU1 && bV)"),
                "evalBSpline3x3RowAccum must mask (bU1 && bV) diagonals before dark-cave early return");
    }
}
