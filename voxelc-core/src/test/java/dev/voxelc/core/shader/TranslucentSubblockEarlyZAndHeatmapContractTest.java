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
 * Contract tests for Phase 3 of {@code cull_scatter_tile_opt_20261130}:
 *
 * <ul>
 *   <li>{@code config.slang} reserves bit 30 ({@code kTileFlagHasMicro = 0x40000000u}) and {@code
 *       kTileCountMask = 0x3FFFFFFFu}
 *   <li>{@code raster_translucent.slang} uses {@code g_QuarterSubblockMinDepth[8]} for 8x4 subblock
 *       Early-Z
 *   <li>{@code blit_voxel.slang}, {@code debug_blit.slang}, and {@code quad_setup_common.slang}
 *       compile cleanly to SPIR-V 1.5
 * </ul>
 */
@Tag("contract")
final class TranslucentSubblockEarlyZAndHeatmapContractTest {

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
    void configExportsBit30MicroFlagAnd30BitCountMask() throws IOException {
        String configSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                configSrc.contains("kTileFlagHasMicro = 0x40000000u"),
                "config.slang must define kTileFlagHasMicro = 0x40000000u");
        assertTrue(
                configSrc.contains("kTileFlagHasCutout = 0x20000000u"),
                "config.slang must define kTileFlagHasCutout = 0x20000000u");
        assertTrue(
                configSrc.contains("kTileCountMask = 0x1FFFFFFFu"),
                "config.slang must define kTileCountMask = 0x1FFFFFFFu");
    }

    @Test
    void rasterTranslucentCompilesWithQuarterSubblockMinDepth() throws IOException {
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
                src.contains("g_QuarterSubblockMinDepth[8]"),
                "raster_translucent.slang must declare groupshared uint g_QuarterSubblockMinDepth[8]");
        assertFalse(
                src.contains("g_HalfSubblockMinDepth"),
                "raster_translucent.slang must replace g_HalfSubblockMinDepth with g_QuarterSubblockMinDepth[8]");
    }

    @Test
    void blitVoxelAndDebugBlitAndQuadSetupCommonUseBit30MicroContract() throws IOException {
        CompiledArtifact blitVoxel =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitVoxel.bytecode());

        CompiledArtifact debugBlit =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/debug_blit",
                                "debugBlitMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(debugBlit.bytecode());

        String tileClassifySrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/tile_classify.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                tileClassifySrc.contains("0x7FFFFFFFu"),
                "tile_classify.slang must preserve (raw & 0x7FFFFFFFu) == 0u empty-tile skip before blit_voxel");

        String debugBlitSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                debugBlitSrc.contains("512.0"),
                "debug_blit.slang TILE_HEATMAP must use 512.0 log ceiling");
        assertTrue(
                debugBlitSrc.contains("hasTileMicroFlag"),
                "debug_blit.slang TILE_HEATMAP must render micro-only tiles using hasTileMicroFlag");

        String commonSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                commonSrc.contains("kTileFlagHasMicro"),
                "micro_quad_raster.slang recordMicroQuadTiles must mark tiles with kTileFlagHasMicro");
    }
}
