package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("contract")
class ShaderPackSdkContractTest {

    @Test
    void sampleExternalShaderPackCompilesAcrossWiredSsboProfilesUnmodified() {
        String samplePackShader = """
                import api.voxelc_api;

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void packMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
                    {
                        return;
                    }
                    let vis = voxelcReadVisBuffer(tid.xy);
                    let occluded = voxelcQueryHiZ(float2(tid.xy), float2(tid.xy) + float2(1.0, 1.0), 0.5);
                    let lightByte = voxelcSampleLightGrid(0u);
                    if (!isSkyVis(vis) && !occluded && lightByte < 256u)
                    {
                        g_CustomColortex[0][tid.xy] = float4(voxelcReadVisDepth(tid.xy), 0.0, 0.0, 1.0);
                    }
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            for (BackendProfile profile : new BackendProfile[] {
                    BackendProfile.BASELINE_SSBO,
                    BackendProfile.IMR_SSBO_MINMAX,
                    BackendProfile.IMR_SSBO_MODERN_FP16
            }) {
                ShaderCompileOptions opts = ShaderCompileOptions.spirv15(
                        Map.of(), BackendConfigGenerator.generateOverlay(profile));
                CompiledArtifact artifact = backend.compile(CompileRequest.inline(
                        "sample_external_pack", samplePackShader, "packMain", ShaderStage.COMPUTE, opts));
                SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
                assertTrue(artifact.bytecode().length > 32);
            }
        }
    }

    @Test
    void shaderPackCallingShadeGeneralQuadPixelCompilesWithZeroSet0BindingCollisions() {
        String packShader = """
                import api.voxelc_api;

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void packShadeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
                    {
                        return;
                    }
                    let shading = voxelcGetShading();
                    GeneralQuad gq;
                    gq.origin = float3(0.0, 0.0, 0.0);
                    gq.packedMeta = 0u;
                    gq.edgeU = float3(1.0, 0.0, 0.0);
                    gq.packedColor = 0xFFFFFFFFu;
                    gq.edgeV = float3(0.0, 1.0, 0.0);
                    gq.packedLight = 0x00000F0Fu;
                    gq.uvOrigin = float2(0.0, 0.0);
                    gq.uvAxisU = float2(1.0, 0.0);
                    gq.uvAxisV = float2(0.0, 1.0);
                    gq.bakedShadeOrAux = 0u;
                    gq.auxFlags = 0u;

                    let color = shadeGeneralQuadPixel(
                        gq,
                        float2(0.5, 0.5),
                        float2(0.01, 0.0),
                        float2(0.0, 0.01),
                        float3(0.0, 0.0, -4.0),
                        float3(8.0, 8.0, 8.0),
                        0u,
                        false,
                        frame.binAndDebug.y,
                        frame.timingAndClip.x,
                        shading,
                        g_LightGridWords,
                        g_Textures[0],
                        g_Textures[1]);
                    g_CustomColortex[0][tid.xy] = color;
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            for (BackendProfile profile : new BackendProfile[] {
                    BackendProfile.BASELINE_SSBO,
                    BackendProfile.IMR_SSBO_MINMAX,
                    BackendProfile.IMR_SSBO_MODERN_FP16
            }) {
                ShaderCompileOptions opts = ShaderCompileOptions.spirv15(
                        Map.of(), BackendConfigGenerator.generateOverlay(profile));
                CompiledArtifact artifact = backend.compile(CompileRequest.inline(
                        "sample_pack_shade_general", packShader, "packShadeMain", ShaderStage.COMPUTE, opts));
                SpirvTestAssertions.assertValidSpirv(artifact.bytecode());

                ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
                Map<Integer, String> set0NamesByBinding = new HashMap<>();
                for (ShaderReflection.DescriptorBinding binding : reflection.bindings()) {
                    if (binding.set() == 0) {
                        String previous = set0NamesByBinding.put(binding.binding(), binding.name());
                        assertNull(previous,
                                "Set 0 binding collision at binding=" + binding.binding()
                                        + " between " + previous + " and " + binding.name());
                        assertFalse(binding.name().startsWith("u"),
                                "External shader pack must not pull internal frame_bindings Set 0 global: "
                                        + binding.name() + " at binding=" + binding.binding());
                    }
                }
                assertTrue(set0NamesByBinding.containsValue("g_Frame"),
                        "Expected SDK g_Frame binding in Set 0");
                assertTrue(set0NamesByBinding.containsValue("g_Shading"),
                        "Expected SDK g_Shading binding in Set 0");
            }
        }
    }
}
