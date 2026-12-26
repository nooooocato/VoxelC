package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Phase 2 of {@code compute_opt_tier1_3_20261130}:
 *
 * <ul>
 *   <li>8x4 subblock trivial-accept fast path in {@code quad_setup_common.slang} and {@code
 *       raster_larrabee.slang}
 *   <li>Subgroup-accelerated {@code tile_prefix_sum.slang} using {@code WavePrefixSum} and
 *       wave-aggregated work item allocation
 * </ul>
 */
@Tag("contract")
final class Tier1AlgorithmAndSubgroupContractTest {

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
    void quadSetupCommonAndRasterLarrabeeSupportTrivialAccept8x4() throws IOException {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                "rasterLarrabeeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
        SpirvTestAssertions.assertNoWorkgroupAtomicUMax(compiled.bytecode());

        String commonSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/quad_clip_homography.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                commonSrc.contains("testSubblockEdges8x4WithTrivial"),
                "quad_clip_homography.slang must expose testSubblockEdges8x4WithTrivial");

        String larrabeeSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                larrabeeSrc.contains("g_BatchTrivialMasks"),
                "raster_larrabee.slang must store per-batch trivial-accept masks in g_BatchTrivialMasks");
        assertTrue(
                larrabeeSrc.contains("isTrivial || testFiveEdges("),
                "raster_larrabee.slang rasterizeBatch must skip testFiveEdges when trivial-accept is set");
    }

    @Test
    void tilePrefixSumUsesWavePrefixSumAndWaveAggregatedWorkItems() throws IOException {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);

        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                src.contains("stride < 256u"),
                "tile_prefix_sum.slang must replace 8-round Hillis-Steele loop with WavePrefixSum");
        assertTrue(
                src.contains("WavePrefixSum("),
                "tile_prefix_sum.slang must use WavePrefixSum for subgroup-accelerated scan and work item allocation");
        assertTrue(
                src.contains("WaveGetLaneCount()"),
                "tile_prefix_sum.slang must stay wave-width agnostic via WaveGetLaneCount()");
    }
}
