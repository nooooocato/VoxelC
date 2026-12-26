package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.hardware.CapabilityEvaluator;
import dev.voxelc.core.hardware.VulkanPhysicalDeviceProber;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.VulkanFrameExecutor;
import dev.voxelc.testutil.RecordingRenderGraphCommandSink;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.EXTSamplerFilterMinmax;
import org.lwjgl.vulkan.VK10;

/**
 * Contract tests for Phase 3 of {@code compute_opt_tier1_3_20261130}:
 *
 * <ul>
 *   <li>{@code samplerFilterMinmax} probing in {@link VulkanPhysicalDeviceProber} and {@link
 *       CapabilityEvaluator}
 *   <li>Hardware {@code VK_SAMPLER_REDUCTION_MODE_MIN} sampling in {@code quad_math.slang}
 *   <li>Two-stage merged {@code hiz_build.slang} and {@code VulkanFrameExecutor} dispatch
 * </ul>
 */
@Tag("contract")
final class Tier2HiZAndSamplerMinmaxContractTest {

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
    void probesAndEvaluatesSamplerFilterMinmaxCapability() {
        int vk12 = VK10.VK_MAKE_API_VERSION(0, 1, 2, 0);
        int vk11 = VK10.VK_MAKE_API_VERSION(0, 1, 1, 0);

        assertTrue(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk12, Set.of(), true));
        assertFalse(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk12, Set.of(), false));
        assertTrue(
                VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(
                        vk11,
                        Set.of(EXTSamplerFilterMinmax.VK_EXT_SAMPLER_FILTER_MINMAX_EXTENSION_NAME),
                        false));
        assertFalse(VulkanPhysicalDeviceProber.supportsSamplerFilterMinmax(vk11, Set.of(), false));

        CapabilityEvaluator.CapabilityDecision enabled =
                CapabilityEvaluator.evaluate(
                        CapabilityEvaluator.CapabilityInput.builder()
                                .vulkanBackendAvailable(true)
                                .shaderInt64(true)
                                .shaderBufferInt64Atomics(true)
                                .samplerFilterMinmax(true)
                                .build());
        assertTrue(enabled.isActive());
        assertTrue(enabled.samplerFilterMinmax());

        CapabilityEvaluator.CapabilityDecision disabled =
                CapabilityEvaluator.evaluate(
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
        CompiledArtifact minMaxOn =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(),
                                        BackendConfigGenerator.generateOverlay(
                                                BackendProfile.IMR_SSBO_MINMAX))));
        SpirvTestAssertions.assertValidSpirv(minMaxOn.bytecode());

        CompiledArtifact minMaxOff =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup",
                                "quadSetupMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15(
                                        Map.of(),
                                        BackendConfigGenerator.generateOverlay(
                                                BackendProfile.BASELINE_SSBO))));
        SpirvTestAssertions.assertValidSpirv(minMaxOff.bytecode());

        String mathSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/quad_math.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                mathSrc.contains("ActiveHiZQuery.isOccluded"),
                "quad_math.slang must dispatch Hi-Z queries through ActiveHiZQuery interface");
        String ifacesSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                ifacesSrc.contains("HiZMinmaxSampler") && ifacesSrc.contains("SampleLevel("),
                "backend_interfaces.slang must implement HiZMinmaxSampler using SampleLevel");
    }

    @Test
    void hizBuildAndExecutorUseTwoStageMergedDispatch() throws IOException {
        CompiledArtifact hizA =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/hiz_build_pass_a",
                                "hiZBuildPassAMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(hizA.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(hizA.bytecode(), 1, 5);

        CompiledArtifact hizB =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/hiz_build_pass_b",
                                "hiZBuildPassBMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(hizB.bytecode());
        SpirvTestAssertions.assertSpirvVersionAtLeast(hizB.bytecode(), 1, 5);

        String hizASrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/hiz_build_pass_a.slang"),
                        StandardCharsets.UTF_8);
        String hizBSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/hiz_build_pass_b.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                hizASrc.contains("uDstMip0")
                        && hizASrc.contains("uDstMip4")
                        && hizBSrc.contains("uDstMip0")
                        && hizBSrc.contains("uDstMip6"),
                "hiz_build_pass_a/b must expose multi-mip storage image outputs uDstMip0..uDstMip6");

        RenderGraphExecutor executor = new RenderGraphExecutor(1920, 1080, false);
        RecordingRenderGraphCommandSink sink = new RecordingRenderGraphCommandSink();
        ComputeOutputTarget target =
                ComputeOutputTarget.externalDirect(
                        1001L,
                        1002L,
                        1003L,
                        1004L,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                        ComputeOutputTarget.ColorPrecision.LDR_RGBA8);
        VulkanFrameExecutor.executeWorldWithSink(
                executor,
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        0,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 0, true, false, false),
                        false,
                        target),
                sink);

        List<RecordingRenderGraphCommandSink.RecordedCommand> hizPushConsts =
                sink.commands().stream()
                        .filter(c ->
                                "PUSH_CONST_6I".equals(c.type())
                                        && (c.computePassId() == ComputePassId.HIZ_BUILD_PASS_A
                                                || c.computePassId()
                                                        == ComputePassId.HIZ_BUILD_PASS_B))
                        .toList();
        assertEquals(
                4,
                hizPushConsts.size(),
                "1920x1080 world frame with Phase 2 must record exactly 4 merged SPD HIZ_BUILD passes (Phase 1 A+B, Phase 2 A+B)");
        assertEquals(
                List.of(
                        "phase1_hiz_build_a",
                        "phase1_hiz_build_b",
                        "phase2_hiz_build_a",
                        "phase2_hiz_build_b"),
                hizPushConsts.stream()
                        .map(RecordingRenderGraphCommandSink.RecordedCommand::passId)
                        .toList());
        assertEquals(0L, hizPushConsts.get(0).arg0());
        assertEquals(1L, hizPushConsts.get(1).arg0());
        assertEquals(0L, hizPushConsts.get(2).arg0());
        assertEquals(1L, hizPushConsts.get(3).arg0());
    }
}
