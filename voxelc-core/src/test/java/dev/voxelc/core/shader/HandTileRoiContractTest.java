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
 * Contract tests for Stage 1 Phase 2 Task 3:
 *
 * <ul>
 *   <li>{@code hand_fast_setup.slang} and {@code hand_fast_raster.slang} are retired.
 *   <li>{@code clear.slang}, {@code quad_setup_dynamic.slang}, {@code blit_general.slang}, {@code
 *       debug_blit.slang}, and {@code raster_translucent.slang} all enforce {@code
 *       decodeFrameTileRoi} so Prev-slot {@code visBufferRing} never leaks Frame N-1 world pixels
 *       under any F8 debug mode or translucent hand pass.
 * </ul>
 */
@Tag("contract")
final class HandTileRoiContractTest {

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
    void handFastShadersAreRetiredAndAllHandPassesEnforceDecodeFrameTileRoi() throws IOException {
        assertFalse(
                Files.exists(SHADERS_ROOT.resolve("passes/hand_fast_setup.slang")),
                "hand_fast_setup.slang must be retired");
        assertFalse(
                Files.exists(SHADERS_ROOT.resolve("passes/hand_fast_raster.slang")),
                "hand_fast_raster.slang must be retired");

        String v2Types =
                Files.readString(
                        SHADERS_ROOT.resolve("common/v2_types.slang"), StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("FRAME_FLAG_TILE_ROI_ACTIVE")
                        && v2Types.contains("decodeFrameTileRoi("),
                "v2_types.slang must define FRAME_FLAG_TILE_ROI_ACTIVE and decodeFrameTileRoi");

        for (String pass :
                new String[] {
                    "passes/clear.slang",
                    "passes/quad_setup_dynamic.slang",
                    "passes/blit_general.slang",
                    "passes/debug_blit.slang",
                    "passes/raster_translucent.slang"
                }) {
            String src = Files.readString(SHADERS_ROOT.resolve(pass), StandardCharsets.UTF_8);
            assertTrue(
                    src.contains("decodeFrameTileRoi("),
                    pass + " must decode HandTileRoi via decodeFrameTileRoi");
        }

        String debugBlit =
                Files.readString(
                        SHADERS_ROOT.resolve("passes/debug_blit.slang"), StandardCharsets.UTF_8);
        assertFalse(
                debugBlit.contains("uOutColor[tid.xy]")
                        || debugBlit.contains("readVisPixel(uVisBuffer, tid.xy"),
                "debug_blit.slang must index pixels via ROI-offset pixelCoord, never raw tid.xy");
    }

    @ParameterizedTest
    @CsvSource({
        "passes/clear, clearMain",
        "passes/quad_setup_dynamic, quadSetupDynamicMain",
        "passes/blit_general, blitGeneralMain",
        "passes/debug_blit, debugBlitMain",
        "passes/raster_translucent, rasterTranslucentMain"
    })
    void roiGuardedPassesCompileToValidSpirv(String moduleName, String entryPoint) {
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
