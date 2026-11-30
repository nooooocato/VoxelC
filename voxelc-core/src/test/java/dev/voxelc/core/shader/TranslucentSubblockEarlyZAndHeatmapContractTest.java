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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 3 of {@code cull_scatter_tile_opt_20261130}:
 * <ul>
 *   <li>{@code config.slang} reserves bit 30 ({@code kTileFlagHasMicro = 0x40000000u}) and {@code kTileCountMask = 0x3FFFFFFFu}</li>
 *   <li>{@code raster_translucent.slang} uses {@code g_HalfSubblockMinDepth[16]} for 8x4 subblock Early-Z</li>
 *   <li>{@code blit_voxel.slang}, {@code debug_blit.slang}, and {@code quad_setup_common.slang} compile cleanly to SPIR-V 1.5</li>
 * </ul>
 */
final class TranslucentSubblockEarlyZAndHeatmapContractTest {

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
    void configExportsBit30MicroFlagAnd30BitCountMask() throws IOException {
        String configSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                StandardCharsets.UTF_8);
        assertTrue(configSrc.contains("kTileFlagHasMicro = 0x40000000u"),
                "config.slang must define kTileFlagHasMicro = 0x40000000u");
        assertTrue(configSrc.contains("kTileFlagHasCutout = 0x20000000u"),
                "config.slang must define kTileFlagHasCutout = 0x20000000u");
        assertTrue(configSrc.contains("kTileCountMask = 0x1FFFFFFFu"),
                "config.slang must define kTileCountMask = 0x1FFFFFFFu");
    }

    @Test
    void rasterTranslucentCompilesWith16SubblockMinDepth() throws IOException {
        CompiledShader compiled = compiler.compileModule(
                "passes/raster_translucent", "rasterTranslucentMain", Stage.COMPUTE, ShaderCompileOptions.spirv15());
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);

        String src = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("g_HalfSubblockMinDepth[16]"),
                "raster_translucent.slang must declare groupshared uint g_HalfSubblockMinDepth[16]");
        assertFalse(src.contains("g_HalfTileMinDepth"),
                "raster_translucent.slang must replace g_HalfTileMinDepth with per-subblock g_HalfSubblockMinDepth");
    }

    @Test
    void blitVoxelAndDebugBlitAndQuadSetupCommonUseBit30MicroContract() throws IOException {
        CompiledShader blitVoxel = compiler.compileModule(
                "passes/blit_voxel", "blitVoxelMain", Stage.COMPUTE, ShaderCompileOptions.spirv15());
        SpirvTestAssertions.assertValidSpirv(blitVoxel.bytecode());

        CompiledShader debugBlit = compiler.compileModule(
                "passes/debug_blit", "debugBlitMain", Stage.COMPUTE, ShaderCompileOptions.spirv15());
        SpirvTestAssertions.assertValidSpirv(debugBlit.bytecode());

        String blitVoxelSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitVoxelSrc.contains("0x7FFFFFFFu"),
                "blit_voxel.slang must preserve (raw & 0x7FFFFFFFu) == 0u empty-tile skip");

        String debugBlitSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                StandardCharsets.UTF_8);
        assertTrue(debugBlitSrc.contains("512.0"),
                "debug_blit.slang TILE_HEATMAP must use 512.0 log ceiling");
        assertTrue(debugBlitSrc.contains("hasTileMicroFlag"),
                "debug_blit.slang TILE_HEATMAP must render micro-only tiles using hasTileMicroFlag");

        String commonSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(commonSrc.contains("kTileFlagHasMicro"),
                "quad_setup_common.slang recordMicroQuadTiles must mark tiles with kTileFlagHasMicro");
    }
}
