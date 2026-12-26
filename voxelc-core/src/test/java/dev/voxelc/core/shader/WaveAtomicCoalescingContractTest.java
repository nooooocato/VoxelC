package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Contract tests for Phase 3 Task 2: Portable Vulkan 1.2 wave atomic coalescing in {@code
 * quad_setup_common.slang} ({@code recordTileBins}, {@code commitMicroQuadPixel}, {@code
 * recordMicroQuadTiles}) and {@code tile_scatter.slang}, forbidding {@code WaveMatch} and unbounded
 * {@code while} loops.
 */
@Tag("contract")
final class WaveAtomicCoalescingContractTest {

    private static final Path SHADERS_ROOT = Path.of("src/main/resources/assets/voxelc/shaders");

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
    void binningAndMicroScatterUsePortableWaveCoalescingWithoutWaveMatchOrUnboundedLoops()
            throws IOException {
        String setupCommon =
                Files.readString(
                        SHADERS_ROOT.resolve("common/quad_setup_common.slang"),
                        StandardCharsets.UTF_8);
        String microRaster =
                Files.readString(
                        SHADERS_ROOT.resolve("common/micro_quad_raster.slang"),
                        StandardCharsets.UTF_8);
        String tileScatter =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/tile_scatter.slang"), StandardCharsets.UTF_8);

        for (String src : new String[] {setupCommon, microRaster, tileScatter}) {
            assertFalse(
                    src.contains("WaveMatch"),
                    "Portable Vulkan 1.2 wave coalescing must not use WaveMatch");
            assertFalse(
                    src.contains("while ("), "Wave coalescing must not use unbounded while loops");
            assertFalse(
                    src.contains("while("), "Wave coalescing must not use unbounded while loops");
        }

        int recordBinsStart = setupCommon.indexOf("uint recordTileBins(");
        int recordBinsEnd = setupCommon.indexOf("void flushBinWaveCounters(", recordBinsStart);
        String recordBinsBody = setupCommon.substring(recordBinsStart, recordBinsEnd);
        assertTrue(
                recordBinsBody.contains("WaveActiveAllTrue("),
                "recordTileBins must gate single-tile coalescing via WaveActiveAllTrue");
        assertTrue(
                recordBinsBody.contains("WaveActiveAllEqual("),
                "recordTileBins must verify matching bin+tile key via WaveActiveAllEqual");
        assertTrue(
                recordBinsBody.contains("WaveActiveCountBits("),
                "recordTileBins must coalesce InterlockedAdd count via WaveActiveCountBits");
        assertTrue(
                recordBinsBody.contains("WaveActiveBitOr("),
                "recordTileBins must coalesce tileFlags via WaveActiveBitOr");
        assertTrue(
                recordBinsBody.contains("WaveIsFirstLane()"),
                "recordTileBins must emit single atomic on WaveIsFirstLane()");

        int commitStart = microRaster.indexOf("bool commitMicroQuadPixel(");
        int commitEnd = microRaster.indexOf("void recordMicroQuadTiles(", commitStart);
        String commitBody = microRaster.substring(commitStart, commitEnd);
        assertTrue(
                commitBody.contains("WaveActiveAllEqual("),
                "commitMicroQuadPixel must detect uniform pixel coordinates via WaveActiveAllEqual");
        assertTrue(
                commitBody.contains("WaveActiveMax("),
                "commitMicroQuadPixel must reduce winning payload via portable 32-bit WaveActiveMax");
        assertTrue(
                commitBody.contains("WaveIsFirstLane()"),
                "commitMicroQuadPixel must commit uniform pixel on WaveIsFirstLane()");

        int microTilesStart = commitEnd;
        int microTilesEnd =
                microRaster.indexOf(
                        "public bool rasterizeMicroQuadOpaqueHomography(", microTilesStart);
        String microTilesBody = microRaster.substring(microTilesStart, microTilesEnd);
        assertTrue(
                microTilesBody.contains("WaveActiveAllEqual("),
                "recordMicroQuadTiles must coalesce single-tile micro flags via WaveActiveAllEqual");
        assertTrue(
                microTilesBody.contains("WaveActiveBitOr("),
                "recordMicroQuadTiles must combine tile flags via WaveActiveBitOr");

        assertTrue(
                tileScatter.contains("WaveActiveAllTrue("),
                "tile_scatter.slang must gate single-tile scatter coalescing via WaveActiveAllTrue");
        assertTrue(
                tileScatter.contains("WaveActiveAllEqual("),
                "tile_scatter.slang must check matching tile cursor key via WaveActiveAllEqual");
        assertTrue(
                tileScatter.contains("WaveReadLaneFirst("),
                "tile_scatter.slang must broadcast base slot via WaveReadLaneFirst");
        assertTrue(
                tileScatter.contains("WavePrefixCountBits("),
                "tile_scatter.slang must distribute slots via WavePrefixCountBits");
        assertTrue(
                tileScatter.contains("kCoopBinTileThreshold")
                        && tileScatter.contains("WaveActiveMin(")
                        && tileScatter.contains("WavePrefixCountBits(")
                        && tileScatter.contains("wrapStep"),
                "tile_scatter.slang must perform bounded wave-cooperative scattering without inner-loop division");
    }

    @ParameterizedTest
    @CsvSource({
        "passes/tile_scatter, tileScatterMain",
        "passes/quad_setup, quadSetupMain",
        "passes/quad_setup_general, quadSetupGeneralMain",
        "passes/quad_setup_dynamic, quadSetupDynamicMain"
    })
    void waveCoalescedPassesCompileToValidSpirv(String moduleName, String entryPoint) {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                moduleName,
                                entryPoint,
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(),
                                        BackendConfigGenerator.generateOverlay(
                                                BackendProfile.IMR_SSBO_MINMAX))));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }
}
