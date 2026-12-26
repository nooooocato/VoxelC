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
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for Phase 1 of {@code compute_opt_tier1_3_20261130}:
 *
 * <ul>
 *   <li>Subblock-major shared memory layout in {@code raster_larrabee.slang} and {@code
 *       raster_translucent.slang}
 *   <li>No-return 64-bit {@code InterlockedMax} ({@code writeVisMaxPrecheckedNoReturn})
 *   <li>Wave-aggregated micro-quad diagnostics in {@code quad_setup_dynamic.slang}
 *   <li>Cached {@code g_Meta} offset reuse in {@code quad_setup.slang} and row-increment micro-quad
 *       loop
 *   <li>No redundant compute barrier between {@code QUAD_SETUP} and {@code QUAD_SETUP_DYNAMIC}
 * </ul>
 */
@Tag("contract")
final class Tier1MicroArchContractTest {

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
    void visibilityExposesNoReturnWriteVisMaxPrechecked() throws IOException {
        String visSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/visibility.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                visSrc.contains("writeVisMaxPrecheckedNoReturn"),
                "visibility.slang must expose writeVisMaxPrecheckedNoReturn for RED.E.MAX.64");
    }

    @Test
    void rasterLarrabeeUsesSubblockMajorLayoutDirtyMaskAndCompiles() throws IOException {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                "rasterLarrabeeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(
                                                "USE_SHARED_INT64_ATOMICS", "0",
                                                "RASTER_BATCH_SIZE", "8",
                                                "HEAVY_TILE_CHUNK_QUADS", "256"))));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
        SpirvTestAssertions.assertNoWorkgroupAtomicUMax(compiled.bytecode());

        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                src.contains("sb * 32u + laneId"),
                "raster_larrabee.slang must use subblock-major indexing (sb * 32u + laneId)");
        assertTrue(
                src.contains("dirtySbMask"),
                "raster_larrabee.slang must track dirtySbMask to skip clean subblock writeout");
        assertTrue(
                src.contains("writeVisMaxPrecheckedNoReturn("),
                "raster_larrabee.slang split writeout must use writeVisMaxPrecheckedNoReturn");
    }

    @Test
    void rasterTranslucentUsesSubblockMajorLayoutAndCompiles() throws IOException {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);

        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                src.contains("sb * 32u + laneId"),
                "raster_translucent.slang must use subblock-major indexing (sb * 32u + laneId)");
    }

    @Test
    void quadSetupAndDynamicOptimizeMetaOffsetWaveAggAndRowIncrement() throws IOException {
        CompiledArtifact setup =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setup.bytecode());

        CompiledArtifact setupGeneral =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_general",
                                "quadSetupGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupGeneral.bytecode());

        CompiledArtifact setupDyn =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_dynamic",
                                "quadSetupDynamicMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupDyn.bytecode());

        String setupSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                setupSrc.contains("uSectionMetas[slot].voxelQuadOffset"),
                "quad_setup.slang must reuse cached g_Meta.voxelQuadOffset instead of re-reading uSectionMetas[slot]");

        String setupGeneralSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                setupGeneralSrc.contains("uSectionMetas[slot].generalQuadOffset"),
                "quad_setup_general.slang must reuse cached g_Meta.generalQuadOffset instead of re-reading uSectionMetas[slot]");

        String dynSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_dynamic.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                dynSrc.contains("addMicroQuadDiagWave(uDiagCounters)"),
                "quad_setup_dynamic.slang must wave-aggregate DIAG_MICRO_RASTERIZED_QUADS via addMicroQuadDiagWave");

        String microSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                microSrc.contains("WaveActiveCountBits(true)"),
                "micro_quad_raster.slang addMicroQuadDiagWave must use WaveActiveCountBits(true)");
        assertTrue(
                microSrc.contains("commitMicroQuadPixel("),
                "micro_quad_raster.slang micro-quad loop must commit pixels through commitMicroQuadPixel");
    }

    @Test
    void vulkanFrameExecutorOmitsBarrierBetweenQuadSetupStreamsAndDynamic() {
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
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, false, false, false),
                        false,
                        target),
                sink);

        List<String> passes = sink.executedPasses();
        int setupIdx = passes.indexOf("phase1_quad_setup");
        int setupGenIdx = passes.indexOf("phase1_quad_setup_general");
        int setupDynIdx = passes.indexOf("phase1_quad_setup_dynamic");
        assertTrue(
                setupIdx >= 0 && setupGenIdx == setupIdx + 1 && setupDynIdx == setupGenIdx + 1,
                "Expected phase1_quad_setup -> phase1_quad_setup_general -> phase1_quad_setup_dynamic");
        assertEquals(
                0,
                sink.barrierCountBefore("phase1_quad_setup_general"),
                "Redundant barrier before phase1_quad_setup_general must be omitted");
        assertEquals(
                0,
                sink.barrierCountBefore("phase1_quad_setup_dynamic"),
                "Redundant barrier before phase1_quad_setup_dynamic must be omitted");
    }
}
