package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;

import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.testutil.SpirvTestAssertions;
import dev.voxelc.compiler.api.ShaderStage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;
import org.lwjgl.vulkan.VK10;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Phase 3 of {@code compute_opt_tier1_3_20261130}:
 * <ul>
 *   <li>{@code samplerFilterMinmax} probing in {@link VulkanPhysicalDeviceProber} and {@link CapabilityEvaluator}</li>
 *   <li>Hardware {@code VK_SAMPLER_REDUCTION_MODE_MIN} sampling in {@code quad_math.slang}</li>
 *   <li>Two-stage merged {@code hiz_build.slang} and {@code VulkanFrameExecutor} dispatch</li>
 * </ul>
 */
final class Tier2HiZAndSamplerMinmaxContractTest {

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUp() {
        compiler = new RefuxSlangBackend();
    }

    @AfterAll
    static void tearDown() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @Test
    void probesAndEvaluatesSamplerFilterMinmaxCapability() {
        int vk12 = VK10.VK_MAKE_API_VERSION(0, 1, 2, 0);
        int vk11 = VK10.VK_MAKE_API_VERSION(0, 1, 1, 0);

        assertTrue(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk12, Set.of(), true));
        assertFalse(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk12, Set.of(), false));
        assertTrue(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(
                vk11, Set.of(EXTSamplerFilterMinmax.VK_EXT_SAMPLER_FILTER_MINMAX_EXTENSION_NAME), false));
        assertFalse(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk11, Set.of(), false));

        CapabilityEvaluator.CapabilityDecision enabled = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .samplerFilterMinmax(true)
                        .build());
        assertTrue(enabled.isActive());
        assertTrue(enabled.samplerFilterMinmax());

        CapabilityEvaluator.CapabilityDecision disabled = CapabilityEvaluator.evaluate(
                CapabilityEvaluator.CapabilityInput.builder()
                        .vulkanBackendAvailable(true)
                        .shaderInt64(true)
                        .shaderBufferInt64Atomics(true)
                        .samplerFilterMinmax(false)
                        .build());
        assertTrue(disabled.isActive());
        assertFalse(disabled.samplerFilterMinmax());
    }

    @Test
    void quadMathCompilesWithSamplerFilterMinmaxProfile() throws IOException {
        CompiledArtifact minMaxOn = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of(), BackendConfigGenerator.generateOverlay(BackendProfile.IMR_IMAGE64_MINMAX)))
        );
        SpirvTestAssertions.assertValidSpirv(minMaxOn.bytecode());

        CompiledArtifact minMaxOff = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE,
                ShaderCompileOptions.spirv15(Map.of(), BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO)))
        );
        SpirvTestAssertions.assertValidSpirv(minMaxOff.bytecode());

        String mathSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_math.slang"),
                StandardCharsets.UTF_8);
        assertTrue(mathSrc.contains("ActiveHiZQuery.isOccluded"),
                "quad_math.slang must dispatch Hi-Z queries through ActiveHiZQuery interface");
        String ifacesSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                StandardCharsets.UTF_8);
        assertTrue(ifacesSrc.contains("HiZMinmaxSampler") && ifacesSrc.contains("SampleLevel("),
                "backend_interfaces.slang must implement HiZMinmaxSampler using SampleLevel");
    }

    @Test
    void hizBuildAndExecutorUseTwoStageMergedDispatch() throws IOException {
        CompiledArtifact hiz = compiler.compile(CompileRequest.classpath(
                "passes/hiz_build", "hiZBuildMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(hiz.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(hiz.bytecode(), 1, 5);

        String hizSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/hiz_build.slang"),
                StandardCharsets.UTF_8);
        assertTrue(hizSrc.contains("uDstMip0") && hizSrc.contains("uDstMip4"),
                "hiz_build.slang must expose multi-mip storage image outputs uDstMip0..uDstMip6");

        String execSrc = Files.readString(
                Path.of("src/main/java/dev/voxelc/core/vulkan/runtime/VulkanFrameExecutor.java"),
                StandardCharsets.UTF_8);
        assertFalse(execSrc.contains("for (int m = 0; m < mips; m++)"),
                "VulkanFrameExecutor must replace per-mip Hi-Z loop with two-stage merged dispatch");
    }
}
