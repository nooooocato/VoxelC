package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.testutil.SharedTestShaderCompiler;

import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.GpuArchitectureTier;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lwjgl.vulkan.EXTShaderImageAtomicInt64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 4 of {@code compute_opt_tier1_3_20261130}:
 * <ul>
 *   <li>{@code VK_EXT_shader_image_atomic_int64} capability evaluation excluding {@link GpuArchitectureTier#TBDR_MOBILE}</li>
 *   <li>{@code voxelc_api.slang} and core compute passes compiling under both {@code USE_VIS_R64_IMAGE=0} (SSBO) and {@code 1} ({@code r64ui} Storage Image)</li>
 * </ul>
 */
@Tag("contract")
final class Tier2VisImageAndBarContractTest {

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
    void evaluatesShaderImageInt64AtomicsExcludingMobileTbdr() {
        Set<String> withExt = Set.of(EXTShaderImageAtomicInt64.VK_EXT_SHADER_IMAGE_ATOMIC_INT64_EXTENSION_NAME);
        assertTrue(VulkanPhysicalDeviceProber.supportsShaderImageInt64Atomics(
                withExt, true, GpuArchitectureTier.IMR_DISCRETE));
        assertFalse(VulkanPhysicalDeviceProber.supportsShaderImageInt64Atomics(
                withExt, true, GpuArchitectureTier.TBDR));
        assertFalse(VulkanPhysicalDeviceProber.supportsShaderImageInt64Atomics(
                withExt, false, GpuArchitectureTier.IMR_DISCRETE));
        assertFalse(VulkanPhysicalDeviceProber.supportsShaderImageInt64Atomics(
                Set.of(), true, GpuArchitectureTier.IMR_DISCRETE));
    }

    @ParameterizedTest
    @CsvSource({
            "passes/clear, clearMain, 0",
            "passes/clear, clearMain, 1",
            "passes/quad_setup, quadSetupMain, 0",
            "passes/quad_setup, quadSetupMain, 1",
            "passes/quad_setup_dynamic, quadSetupDynamicMain, 0",
            "passes/quad_setup_dynamic, quadSetupDynamicMain, 1",
            "passes/raster_larrabee, rasterLarrabeeMain, 0",
            "passes/raster_larrabee, rasterLarrabeeMain, 1",
            "passes/hiz_build, hiZBuildMain, 0",
            "passes/hiz_build, hiZBuildMain, 1",
            "passes/blit_voxel, blitVoxelMain, 0",
            "passes/blit_voxel, blitVoxelMain, 1",
            "passes/blit_general, blitGeneralMain, 0",
            "passes/blit_general, blitGeneralMain, 1",
            "passes/debug_blit, debugBlitMain, 0",
            "passes/debug_blit, debugBlitMain, 1"
    })
    void visBufferPassesCompileUnderBothSsboAndR64ImageBackends(
            String moduleName, String entryPoint, String useVisR64Image) {
        BackendProfile profile = "1".equals(useVisR64Image)
                ? BackendProfile.IMR_IMAGE64_MINMAX
                : BackendProfile.BASELINE_SSBO;
        CompiledArtifact compiled = compiler.compile(CompileRequest.classpath(
                moduleName, entryPoint, ShaderStage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of(), BackendConfigGenerator.generateOverlay(profile)))
        );
        SpirvTestAssertions.assertValidSpirv(compiled.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(compiled.bytecode(), 1, 5);
    }

    @Test
    void voxelcApiUsesVisBufferAbstraction() throws IOException {
        String apiSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/api/voxelc_api.slang"),
                StandardCharsets.UTF_8);
        assertTrue(apiSrc.contains("VisBufferRW"),
                "voxelc_api.slang must declare g_VisBuffer using VisBufferRW abstraction");
        assertTrue(apiSrc.contains("readVisPixelRW(") || apiSrc.contains("readVisPixel("),
                "voxelc_api.slang must route voxelcReadVisBuffer through readVisPixel/readVisPixelRW");
    }
}
