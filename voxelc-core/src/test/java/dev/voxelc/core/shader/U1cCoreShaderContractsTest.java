package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * L1 shader &amp; ABI contracts for Track {@code U1c} Task 2: dormant {@code fadePhase8/fadeIn}
 * stripping, Phase-2 Per-Quad Hi-Z ({@code hiZMode == 2u, false}), clamped physical-meter {@code
 * blit_voxel} UVs, {@code cellShift} topDrop4, and branchless unbaked {@code MAT_CLASS_WATER} +
 * {@code MAT_CLASS_GLASS}.
 */
@Tag("contract")
final class U1cCoreShaderContractsTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @Test
    void fadePhase8RemovedAndMaterialClassesMatchJavaConstants() throws IOException {
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                v2Types.contains("getSectionFadePhase8"),
                "Dormant getSectionFadePhase8 must be removed from v2_types.slang");
        assertFalse(
                v2Types.contains("isSectionFadeIn"),
                "Dormant isSectionFadeIn must be removed from v2_types.slang");
        assertTrue(
                v2Types.contains("MAT_CLASS_GLASS = 2u"),
                "v2_types.slang must define MAT_CLASS_GLASS = 2u");
        assertTrue(
                v2Types.contains("2.0 * lodScale"),
                "v2_types.slang evalQuadFloorSkirtMeters must extend 2.0 * lodScale");
        assertEquals(2, MaterialEntryLayout.MAT_CLASS_GLASS);
    }

    @Test
    void quadSetupShadersGatePerQuadHiZStrictlyToPhase2WithRecordOccludedFalse()
            throws IOException {
        String quadSetup =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetup.contains("evalQuadTopDropMeters(q, lodScale)"),
                "quad_setup.slang must pass cellScale instead of hardcoded 1u");
        assertTrue(
                quadSetup.contains("hiZMode == 2u, false"),
                "quad_setup.slang must gate tryCullQuadByHiZ strictly to (hiZMode == 2u, false)");

        String quadSetupGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                quadSetupGeneral.contains("hiZMode == 2u, false"),
                "quad_setup_general.slang must gate tryCullQuadByHiZ strictly to (hiZMode == 2u, false)");
    }

    @Test
    void blitVoxelUsesClampedRelMetersBranchlessWaterAndNoFadePhase8() throws IOException {
        String blitVoxel =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_voxel.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                blitVoxel.contains("fadePhase8"),
                "Dormant fadePhase8/IGN fade branch must be removed from blit_voxel.slang");
        assertFalse(
                blitVoxel.contains("invLodScale"),
                "blit_voxel.slang must eliminate rcp(lodScale) invLodScale in favor of physical-meter relMeters");
        assertTrue(
                blitVoxel.contains("meterCell"),
                "blit_voxel.slang must compute clamped physical-meter meterCell");
        assertTrue(
                blitVoxel.contains("select(isMacroWater, 3.0"),
                "blit_voxel.slang must clamp water porAo branchlessly via select(isMacroWater, 3.0, ...)");
        assertTrue(
                blitVoxel.contains("- int3(0, int(floorSkirtMeters), 0)"),
                "blit_voxel.slang must subtract floorSkirtMeters from localMeter.y on skirted macro side faces");

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_voxel",
                                "blitVoxelMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
    }
}
