package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.AdaptiveParameterSolver;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.testutil.HardwareProbeFixtures;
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
 * Contract tests for Phase 5 of {@code compute_opt_tier1_3_20261130}:
 *
 * <ul>
 *   <li>{@code fast_half} hardware profile selection in {@link AdaptiveParameterSolver}
 *   <li>{@code config.slang} {@code USE_FAST_HALF} macro switching between {@code float} and {@code
 *       half}
 *   <li>Shading passes compiling cleanly under both {@code USE_FAST_HALF=0} and {@code 1}
 * </ul>
 */
@Tag("contract")
final class Tier3FastHalfProfileContractTest {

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
    void adaptiveParameterSolverDisablesFastHalfOnPascalAndEnablesOnFp16ModernGpus() {
        assertFalse(
                AdaptiveParameterSolver.supportsFastHalf(HardwareProbeFixtures.pascal1070(), true),
                "Pascal SM 6.x must map fast_half to float even if driver reports shaderFloat16");
        assertFalse(
                AdaptiveParameterSolver.supportsFastHalf(
                        HardwareProbeFixtures.pascal1070(), false));
        assertTrue(
                AdaptiveParameterSolver.supportsFastHalf(HardwareProbeFixtures.rtx4090(), true),
                "Turing+ / Ada with shaderFloat16 must enable fast_half");
        assertFalse(
                AdaptiveParameterSolver.supportsFastHalf(HardwareProbeFixtures.rtx4090(), false));
        assertTrue(
                AdaptiveParameterSolver.supportsFastHalf(HardwareProbeFixtures.armMaliTbdr(), true),
                "Mobile TBDR with shaderFloat16 must enable fast_half");
    }

    @ParameterizedTest
    @CsvSource({
        "passes/blit_voxel, blitVoxelMain, 0",
        "passes/blit_voxel, blitVoxelMain, 1",
        "passes/blit_general, blitGeneralMain, 0",
        "passes/blit_general, blitGeneralMain, 1",
        "passes/raster_translucent, rasterTranslucentMain, 0",
        "passes/raster_translucent, rasterTranslucentMain, 1"
    })
    void shadingPassesCompileUnderBothFastHalfModes(
            String moduleName, String entryPoint, String useFastHalf) {
        BackendProfile profile =
                "1".equals(useFastHalf)
                        ? BackendProfile.IMR_SSBO_MODERN_FP16
                        : BackendProfile.BASELINE_SSBO;
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.classpath(
                                moduleName,
                                entryPoint,
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(),
                                        BackendConfigGenerator.generateOverlay(profile))));
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void configAndShadingCommonUseFastHalfTypeAliases() throws IOException {
        String configSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                configSrc.contains("typealias fast_half"),
                "config.slang must define fast_half typealias");
        assertTrue(
                configSrc.contains("ActivePrecision.Scalar"),
                "config.slang must bind fast_half through ActivePrecision.Scalar");

        String lightingFogSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/lighting_fog.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                lightingFogSrc.contains("fast_half"),
                "lighting_fog.slang must use fast_half for safe color/AO/fog paths");
    }
}
