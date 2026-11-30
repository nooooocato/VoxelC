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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 1 of {@code compute_opt_tier1_3_20261130}:
 * <ul>
 *   <li>Subblock-major shared memory layout in {@code raster_larrabee.slang} and {@code raster_translucent.slang}</li>
 *   <li>No-return 64-bit {@code InterlockedMax} ({@code writeVisMaxPrecheckedNoReturn})</li>
 *   <li>Wave-aggregated micro-quad diagnostics in {@code quad_setup_dynamic.slang}</li>
 *   <li>Cached {@code g_Meta} offset reuse in {@code quad_setup.slang} and row-increment micro-quad loop</li>
 *   <li>No redundant compute barrier between {@code QUAD_SETUP} and {@code QUAD_SETUP_DYNAMIC}</li>
 * </ul>
 */
final class Tier1MicroArchContractTest {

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
    void visibilityExposesNoReturnWriteVisMaxPrechecked() throws IOException {
        String visSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/visibility.slang"),
                StandardCharsets.UTF_8);
        assertTrue(visSrc.contains("writeVisMaxPrecheckedNoReturn"),
                "visibility.slang must expose writeVisMaxPrecheckedNoReturn for RED.E.MAX.64");
    }

    @Test
    void rasterLarrabeeUsesSubblockMajorLayoutDirtyMaskAndCompiles() throws IOException {
        CompiledShader compiled = compiler.compileModule(
                "passes/raster_larrabee",
                "rasterLarrabeeMain",
                Stage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of(
                        "USE_SHARED_INT64_ATOMICS", "0",
                        "RASTER_BATCH_SIZE", "8",
                        "HEAVY_TILE_CHUNK_QUADS", "256"
                ))
        );
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
        SpirvTestAssertions.assertNoWorkgroupAtomicUMax(compiled.bytecode());

        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("sb * 32u + laneId"),
                "raster_larrabee.slang must use subblock-major indexing (sb * 32u + laneId)");
        assertTrue(src.contains("dirtySbMask"),
                "raster_larrabee.slang must track dirtySbMask to skip clean subblock writeout");
        assertTrue(src.contains("writeVisMaxPrecheckedNoReturn("),
                "raster_larrabee.slang split writeout must use writeVisMaxPrecheckedNoReturn");
    }

    @Test
    void rasterTranslucentUsesSubblockMajorLayoutAndCompiles() throws IOException {
        CompiledShader compiled = compiler.compileModule(
                "passes/raster_translucent",
                "rasterTranslucentMain",
                Stage.COMPUTE,
                ShaderCompileOptions.spirv15()
        );
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);

        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("sb * 32u + laneId"),
                "raster_translucent.slang must use subblock-major indexing (sb * 32u + laneId)");
    }

    @Test
    void quadSetupAndDynamicOptimizeMetaOffsetWaveAggAndRowIncrement() throws IOException {
        CompiledShader setup = compiler.compileModule(
                "passes/quad_setup", "quadSetupMain", Stage.COMPUTE, ShaderCompileOptions.spirv15());
        SpirvTestAssertions.assertValidSpirv(setup.bytecode());

        CompiledShader setupDyn = compiler.compileModule(
                "passes/quad_setup_dynamic", "quadSetupDynamicMain", Stage.COMPUTE, ShaderCompileOptions.spirv15());
        SpirvTestAssertions.assertValidSpirv(setupDyn.bytecode());

        String setupSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        assertFalse(setupSrc.contains("uSectionMetas[slot].voxelQuadOffset"),
                "quad_setup.slang must reuse cached g_Meta.voxelQuadOffset instead of re-reading uSectionMetas[slot]");
        assertFalse(setupSrc.contains("uSectionMetas[slot].generalQuadOffset"),
                "quad_setup.slang must reuse cached g_Meta.generalQuadOffset instead of re-reading uSectionMetas[slot]");

        String dynSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_dynamic.slang"),
                StandardCharsets.UTF_8);
        assertTrue(dynSrc.contains("addMicroQuadDiagWave(uDiagCounters)"),
                "quad_setup_dynamic.slang must wave-aggregate DIAG_MICRO_RASTERIZED_QUADS via addMicroQuadDiagWave");

        String commonSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(commonSrc.contains("WaveActiveCountBits(true)"),
                "quad_setup_common.slang addMicroQuadDiagWave must use WaveActiveCountBits(true)");
        assertTrue(commonSrc.contains("rowIdx += width"),
                "quad_setup_common.slang micro-quad loop must hoist row base and increment by width");
    }

    @Test
    void vulkanFrameExecutorOmitsBarrierBetweenQuadSetupAndDynamic() throws IOException {
        String execSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameExecutor.java"),
                StandardCharsets.UTF_8);
        int setupCall = execSrc.indexOf("recordQuadSetup(cmd,");
        int dynCall = execSrc.indexOf("recordQuadSetupDynamic(");
        assertTrue(setupCall > 0 && dynCall > setupCall,
                "Expected recordQuadSetup followed by recordQuadSetupDynamic");
        String between = execSrc.substring(setupCall, dynCall);
        assertFalse(between.contains("emitComputeBarrier(cmd)"),
                "Redundant emitComputeBarrier(cmd) between QUAD_SETUP and QUAD_SETUP_DYNAMIC must be removed");
    }
}
