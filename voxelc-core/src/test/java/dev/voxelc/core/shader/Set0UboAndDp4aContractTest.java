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
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.FramePassActivation;
import dev.voxelc.core.rendergraph.RenderGraphExecutor;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.runtime.EngineGlobalDescriptorSet;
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
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

/**
 * Contract tests for Stage 1 Phase 1 Task 2:
 *
 * <ul>
 *   <li>Set 0 bindings {@code 0..2} ({@code uFrame}, {@code uShading}, {@code uSkyCloud}) bound as
 *       {@code ConstantBuffer<T>} ({@code VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER}) for Pascal/modern
 *       constant-cache {@code LDC} folding.
 *   <li>Phase-2 {@code vkCmdUpdateBuffer -> phase2_quad_setup} Sync2 barrier carries {@code
 *       VK_ACCESS_2_UNIFORM_READ_BIT}.
 *   <li>{@code IPackedMath} emits hardware {@code OpSDot}/{@code OpSUDot} with {@code
 *       DotProductInput4x8BitPackedKHR} (DP4A) when {@code hasPackedDp4a=true}, zero emulated
 *       {@code 16Bit}/{@code InputAll} DP2A capabilities, and clean scalar fallback when {@code
 *       hasPackedDp4a=false}.
 * </ul>
 */
@Tag("contract")
final class Set0UboAndDp4aContractTest {

    private static final String DP4A_PROBE_SHADER =
            """
            module dp4a_probe;

            import common.backend_config;

            [[vk::binding(0, 1)]] StructuredBuffer<uint2> uPairs;
            [[vk::binding(1, 1)]] RWStructuredBuffer<int> uOut;

            [shader("compute")]
            [numthreads(64, 1, 1)]
            void dp4aProbeMain(uint3 tid : SV_DispatchThreadID)
            {
                let p = uPairs[tid.x];
                let sdot = ActivePackedMath.dot4I8Packed(p.x, p.y, int(tid.x));
                let sudot = ActivePackedMath.dot4I8U8Packed(p.x, p.y, sdot);
                let compat = ActivePackedMath.dot4(p.x, p.y);
                uOut[tid.x] = sudot + compat;
            }
            """;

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
    void set0UniformBindings0To2UseUniformBufferAndPhase2Sync2UniformRead() {
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                EngineGraphResource.U_FRAME.set0VkDescriptorType());
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                EngineGraphResource.U_SHADING.set0VkDescriptorType());
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                EngineGraphResource.U_SKY_CLOUD.set0VkDescriptorType());
        assertEquals(
                VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                EngineGraphResource.SECTION_ORDER.set0VkDescriptorType());

        List<EngineGlobalDescriptorSet.PoolSizeSpec> poolSizes =
                EngineGlobalDescriptorSet.describePoolSizes();
        assertEquals(
                3, poolSizes.size(), "Set 0 pool must have UBO + SSBO + COMBINED_IMAGE_SAMPLER");
        assertTrue(
                poolSizes.stream()
                        .anyMatch(s ->
                                s.descriptorType() == VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                        && s.descriptorCount()
                                                == 3 * EngineGlobalDescriptorSet.TOTAL_SET_SLOTS));
        assertTrue(
                poolSizes.stream()
                        .anyMatch(s ->
                                s.descriptorType() == VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                                        && s.descriptorCount()
                                                == 13 * EngineGlobalDescriptorSet.TOTAL_SET_SLOTS));

        // Verify phase2_transfer -> phase2_quad_setup Sync2 barrier includes
        // VK_ACCESS_2_UNIFORM_READ_BIT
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
        executor.executeWorld(
                new RenderGraphExecutor.ExecutionParams(
                        DebugViewMode.SHADED,
                        64,
                        16,
                        0,
                        FramePassActivation.worldMask(
                                DebugViewMode.SHADED, true, 16, true, true, false),
                        false,
                        target),
                sink);

        RecordingRenderGraphCommandSink.RecordedBufferBarrier uFrameBarrier =
                sink.findBufferBarrier("phase2_quad_setup", EngineGraphResource.U_FRAME);
        assertTrue(
                (uFrameBarrier.dstAccessMask() & VK13.VK_ACCESS_2_UNIFORM_READ_BIT) != 0L,
                "phase2_quad_setup U_FRAME barrier must include VK_ACCESS_2_UNIFORM_READ_BIT");

        // Verify compiled SPIR-V reflects ConstantBuffer<T> as UNIFORM_BUFFER at Set 0 bindings
        // 0..2
        ShaderCompileOptions opts =
                ShaderCompileOptions.spirv15(
                        Map.of(),
                        BackendConfigGenerator.generateOverlay(
                                BackendProfile.IMR_SSBO_MINMAX, true, true));
        for (ComputePassId pass :
                List.of(
                        ComputePassId.QUAD_SETUP,
                        ComputePassId.BLIT_VOXEL,
                        ComputePassId.ENV_SKY_CLOUDS)) {
            String mod =
                    pass.shaderPath().substring(0, pass.shaderPath().length() - ".slang".length());
            byte[] spirv =
                    compiler.compile(
                                    CompileRequest.classpath(
                                            mod, pass.entryPoint(), ShaderStage.COMPUTE, opts))
                            .bytecode();
            Map<String, SpirvTestAssertions.SpirvDescriptorKind> kinds =
                    SpirvTestAssertions.extractDescriptorBindingKinds(spirv);
            assertEquals(
                    SpirvTestAssertions.SpirvDescriptorKind.UNIFORM_BUFFER,
                    kinds.get("0:0"),
                    pass + " uFrame (0:0) must be UNIFORM_BUFFER");
            if (kinds.containsKey("0:1")) {
                assertEquals(
                        SpirvTestAssertions.SpirvDescriptorKind.UNIFORM_BUFFER,
                        kinds.get("0:1"),
                        pass + " uShading (0:1) must be UNIFORM_BUFFER");
            }
            if (kinds.containsKey("0:2")) {
                assertEquals(
                        SpirvTestAssertions.SpirvDescriptorKind.UNIFORM_BUFFER,
                        kinds.get("0:2"),
                        pass + " uSkyCloud (0:2) must be UNIFORM_BUFFER");
            }
        }
    }

    @Test
    void packedMathEmitsOpSDotAndOpSUDotFor4x8BitPackedDp4aAndCleanScalarFallback()
            throws IOException {
        String dp4aConfig =
                BackendConfigGenerator.generateSource(BackendProfile.IMR_SSBO_MINMAX, true, true);
        assertTrue(
                dp4aConfig.contains("public typealias ActivePackedMath = PackedMathDp4a;"),
                "hasPackedDp4a=true must select PackedMathDp4a, got:\n" + dp4aConfig);

        ShaderCompileOptions dp4aOpts =
                ShaderCompileOptions.spirv15(
                        Map.of(),
                        BackendConfigGenerator.generateOverlay(
                                BackendProfile.IMR_SSBO_MINMAX, true, true));
        CompiledArtifact dp4aArtifact =
                compiler.compile(
                        CompileRequest.inline(
                                "dp4a_probe_hw",
                                DP4A_PROBE_SHADER,
                                "dp4aProbeMain",
                                ShaderStage.COMPUTE,
                                dp4aOpts));
        byte[] dp4aSpirv = dp4aArtifact.bytecode();
        SpirvTestAssertions.assertValidSpirv(dp4aSpirv);

        Set<Integer> dp4aCaps = SpirvTestAssertions.extractCapabilities(dp4aSpirv);
        assertTrue(
                dp4aCaps.contains(SpirvTestAssertions.CAPABILITY_DOT_PRODUCT_KHR),
                "Expected OpCapability DotProductKHR (6019), got caps=" + dp4aCaps);
        assertTrue(
                dp4aCaps.contains(
                        SpirvTestAssertions.CAPABILITY_DOT_PRODUCT_INPUT_4X8BIT_PACKED_KHR),
                "Expected OpCapability DotProductInput4x8BitPackedKHR (6018), got caps="
                        + dp4aCaps);
        assertFalse(
                dp4aCaps.contains(SpirvTestAssertions.CAPABILITY_DOT_PRODUCT_INPUT_ALL_KHR),
                "Must NOT emit DotProductInputAllKHR (bans emulated 16Bit DP2A), got caps="
                        + dp4aCaps);
        assertFalse(
                dp4aCaps.contains(SpirvTestAssertions.CAPABILITY_DOT_PRODUCT_INPUT_4X8BIT_KHR),
                "Must NOT emit unpacked DotProductInput4x8BitKHR, got caps=" + dp4aCaps);
        assertTrue(
                SpirvTestAssertions.countOpcode(dp4aSpirv, SpirvTestAssertions.OP_S_DOT) >= 1,
                "Expected at least one OpSDot (4450) instruction under PackedMathDp4a");
        assertTrue(
                SpirvTestAssertions.countOpcode(dp4aSpirv, SpirvTestAssertions.OP_SU_DOT) >= 1,
                "Expected at least one OpSUDot (4452) instruction under PackedMathDp4a");

        // Scalar fallback when hasPackedDp4a == false
        String scalarConfig =
                BackendConfigGenerator.generateSource(BackendProfile.IMR_SSBO_MINMAX, true, false);
        assertTrue(scalarConfig.contains("public typealias ActivePackedMath = PackedMathScalar;"));

        ShaderCompileOptions scalarOpts =
                ShaderCompileOptions.spirv15(
                        Map.of(),
                        BackendConfigGenerator.generateOverlay(
                                BackendProfile.IMR_SSBO_MINMAX, true, false));
        byte[] scalarSpirv =
                compiler.compile(
                                CompileRequest.inline(
                                        "dp4a_probe_scalar",
                                        DP4A_PROBE_SHADER,
                                        "dp4aProbeMain",
                                        ShaderStage.COMPUTE,
                                        scalarOpts))
                        .bytecode();
        SpirvTestAssertions.assertValidSpirv(scalarSpirv);

        Set<Integer> scalarCaps = SpirvTestAssertions.extractCapabilities(scalarSpirv);
        assertFalse(
                scalarCaps.contains(SpirvTestAssertions.CAPABILITY_DOT_PRODUCT_KHR),
                "Scalar fallback must NOT require DotProductKHR");
        assertEquals(0, SpirvTestAssertions.countOpcode(scalarSpirv, SpirvTestAssertions.OP_S_DOT));
        assertEquals(
                0, SpirvTestAssertions.countOpcode(scalarSpirv, SpirvTestAssertions.OP_SU_DOT));

        // Guard spirv_asm inside PackedMathDp4a.dot4I8U8Packed behind __target_switch for
        // non-SPIR-V target safety.
        String backendIfSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/backend_interfaces.slang"),
                        StandardCharsets.UTF_8);
        int dp4aIdx = backendIfSrc.indexOf("public struct PackedMathDp4a");
        assertTrue(
                dp4aIdx >= 0 && backendIfSrc.substring(dp4aIdx).contains("__target_switch"),
                "PackedMathDp4a.dot4I8U8Packed must wrap spirv_asm in __target_switch with scalar default fallback");
    }
}
