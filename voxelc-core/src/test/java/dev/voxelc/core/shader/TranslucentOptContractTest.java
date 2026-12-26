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
 * Contract tests for Phase 3 of {@code quad_phase2_translucent_opt_20261130}:
 *
 * <ul>
 *   <li>{@code raster_translucent.slang} uses zero-atomic Wave32 {@code WaveActiveMin} for {@code
 *       g_QuarterSubblockMinDepth} with conservative non-Wave32 fallback
 *   <li>{@code raster_translucent.slang} stores {@code quadIdx} in {@code g_KPrimId}, reuses {@code
 *       uRasterQuads} {@code invH_row0..2} via {@code resolveGeneralQuadCoalesced}, and flushes in
 *       8x4 2D subblocks
 *   <li>{@code tile_prefix_sum.slang} splits Bin-1 active tiles into 16x16 quarter-tile {@code
 *       TileWorkItem}s and {@code raster_translucent.slang} processes one quarter-tile per
 *       workgroup
 * </ul>
 */
@Tag("contract")
final class TranslucentOptContractTest {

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
    void rasterTranslucentUsesZeroAtomicWave32EarlyZ8x4FlushAndInvHReuse() throws IOException {
        String src =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);

        assertTrue(
                src.contains("ActiveSubgroupMath.isWave32()") && src.contains("WaveActiveMin("),
                "raster_translucent.slang must use ActiveSubgroupMath.isWave32() + WaveActiveMin for zero-atomic g_QuarterSubblockMinDepth");
        assertTrue(
                src.contains("g_TransBatchQuadIdx"),
                "raster_translucent.slang must track quadIdx in g_TransBatchQuadIdx for K-buffer invH reuse");
        assertTrue(
                src.contains("resolveGeneralQuadForPrim(") && src.contains("uRasterQuads[quadIdx]"),
                "raster_translucent.slang must reuse uRasterQuads invH via resolveGeneralQuadForPrim");
        assertFalse(
                src.contains("for (uint halfPass = 0u; halfPass < 2u; ++halfPass)"),
                "raster_translucent.slang must process one 16x16 quarter-tile per workgroup via work.flags");
        assertTrue(
                src.contains("(work.flags >> 1u) & 3u"),
                "raster_translucent.slang must decode quarterPass from work.flags bits [2:1]");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_translucent",
                                "rasterTranslucentMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void tilePrefixSumSplitsBin1IntoQuarterTileWorkItems() throws IOException {
        String prefixSumSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_prefix_sum.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                prefixSumSrc.contains("binLayer == 1u ? 4u : 1u")
                        && prefixSumSrc.contains("qp << 1u"),
                "tile_prefix_sum.slang must emit 4 quarter-tile Bin-1 TileWorkItems with flags = qp << 1u");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/tile_prefix_sum",
                                "tilePrefixSumMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }
}
