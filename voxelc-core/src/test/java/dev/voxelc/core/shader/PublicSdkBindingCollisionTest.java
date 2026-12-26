package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.inspect.SpirvInspector;
import dev.voxelc.core.hardware.BackendConfigGenerator;
import dev.voxelc.core.hardware.BackendProfile;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.vulkan.VK10;

/**
 * Contract test guarding the frozen one-shot {@code api/voxelc_api.slang} public Shader Pack SDK:
 * Set 0 bindings are accessed exclusively via {@code voxelcGet*} / {@code voxelcSample*} helpers
 * with zero hardcoded Set 1 globals, zero leaked internal Set 2 bindless bindings, zero collisions
 * with engine Set 0 slots, opaque {@code struct VisPayload { uint lo32; uint hi8; }}, and stable
 * {@code voxelcGetFrame()} / {@code voxelcSampleSmoothLight()} accessors.
 */
@Tag("contract")
final class PublicSdkBindingCollisionTest {

    @Test
    void publicSdkHasZeroSet1GlobalsAndZeroCollisionsAcrossSet0Set1Set2Set3() {
        String packShader =
                """
                import api.voxelc_api;

                // Pack-owned Set 1 push descriptors and Set 3 custom target must never collide with SDK.
                [[vk::binding(0, 1)]] VisBufferRO g_PassVisBuffer;
                [[vk::binding(1, 1)]] Sampler2D<float> g_PassHiZ;
                [[vk::binding(0, 3)]] RWTexture2D<float4> g_PackOutput;

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void sdkCollisionProbeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
                    {
                        return;
                    }
                    let shading = voxelcGetShading();
                    let skyCloud = voxelcGetSkyCloud();
                    VisPayload payload = voxelcReadVisPayload(g_PassVisBuffer, tid.xy);
                    let depth = voxelcReadVisDepth(g_PassVisBuffer, tid.xy);
                    let occluded = voxelcQueryHiZ(
                        g_PassHiZ, float2(tid.xy), float2(tid.xy) + float2(1.0, 1.0), depth);
                    let smoothLight = voxelcSampleSmoothLight(
                        0u, float3(8.0, 8.0, 8.0), float3(0.0, 1.0, 0.0), 0.0);
                    let lightRgb = voxelcSampleLightmap(smoothLight).rgb;
                    let atlasRgba = voxelcSampleBlockAtlas(float2(0.25, 0.25), 0.0);
                    if (!voxelcIsSkyPayload(payload) && !occluded)
                    {
                        float payloadMarker = float((payload.lo32 ^ payload.hi8) & 1u);
                        g_PackOutput[tid.xy] = float4(
                            atlasRgba.rgb * lightRgb
                                + shading.fogColor.rgb * 0.001 + skyCloud.skyColorAndMode.rgb * 0.001,
                            payloadMarker);
                    }
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            for (BackendProfile profile : BackendProfile.values()) {
                ShaderCompileOptions opts =
                        ShaderCompileOptions.spirv15(
                                Map.of(), BackendConfigGenerator.generateOverlay(profile));
                CompiledArtifact artifact =
                        backend.compile(
                                CompileRequest.inline(
                                        "public_sdk_collision_probe",
                                        packShader,
                                        "sdkCollisionProbeMain",
                                        ShaderStage.COMPUTE,
                                        opts));
                byte[] spirv = artifact.bytecode();
                SpirvTestAssertions.assertValidSpirv(spirv);

                ShaderReflection reflection = SpirvInspector.inspect(spirv);
                Map<String, SpirvTestAssertions.SpirvDescriptorKind> kinds =
                        SpirvTestAssertions.extractDescriptorBindingKinds(spirv);
                Map<String, String> seenSetBinding = new HashMap<>();

                for (ShaderReflection.DescriptorBinding b : reflection.bindings()) {
                    String key = b.set() + ":" + b.binding();
                    String prev = seenSetBinding.put(key, b.name());
                    assertNull(
                            prev,
                            "Binding collision at "
                                    + key
                                    + " between "
                                    + prev
                                    + " and "
                                    + b.name());

                    switch (b.set()) {
                        case 0 -> {
                            EngineGraphResource expectedRes =
                                    EngineGraphResource.bySet0Binding(b.binding());
                            assertEquals(
                                    expectedRes.slangName(),
                                    b.name(),
                                    "Set 0 binding "
                                            + b.binding()
                                            + " must match EngineGraphResource catalog");
                            SpirvTestAssertions.SpirvDescriptorKind expectedKind =
                                    switch (expectedRes.set0VkDescriptorType()) {
                                        case VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER ->
                                                SpirvTestAssertions.SpirvDescriptorKind
                                                        .UNIFORM_BUFFER;
                                        case VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ->
                                                SpirvTestAssertions.SpirvDescriptorKind
                                                        .STORAGE_BUFFER;
                                        default ->
                                                SpirvTestAssertions.SpirvDescriptorKind
                                                        .COMBINED_IMAGE_SAMPLER;
                                    };
                            assertEquals(
                                    expectedKind,
                                    kinds.get(key),
                                    "Set 0 descriptor type mismatch at " + key);
                        }
                        case 1 ->
                                assertTrue(
                                        "g_PassVisBuffer".equals(b.name())
                                                || "g_PassHiZ".equals(b.name()),
                                        "SDK must declare 0 Set 1 globals; unexpected Set 1 binding: "
                                                + b);
                        case 2 ->
                                throw new AssertionError(
                                        "Public voxelc_api.slang must not transitively leak internal Set 2 bindless bindings: "
                                                + b);
                        case 3 ->
                                assertEquals(
                                        "g_PackOutput",
                                        b.name(),
                                        "Set 3 binding 0 must be pack-owned g_PackOutput");
                        default -> throw new AssertionError("Unexpected descriptor set " + b.set());
                    }
                }

                assertTrue(seenSetBinding.containsKey("0:0"), "Expected canonical uFrame at 0:0");
                assertTrue(seenSetBinding.containsKey("0:1"), "Expected canonical uShading at 0:1");
                assertTrue(
                        seenSetBinding.containsKey("0:2"), "Expected canonical uSkyCloud at 0:2");
                assertTrue(
                        seenSetBinding.containsKey("0:10"),
                        "Expected canonical uLightGridWords at 0:10");
                assertTrue(
                        seenSetBinding.containsKey("0:16"),
                        "Expected canonical uBlockAtlas at 0:16");
                assertTrue(
                        seenSetBinding.containsKey("0:17"), "Expected canonical uLightmap at 0:17");
                assertFalse(
                        seenSetBinding.containsKey("2:0"),
                        "Internal Set 2 g_Textures must not leak from voxelc_api");
                assertTrue(
                        seenSetBinding.containsKey("3:0"),
                        "Expected pack-owned g_PackOutput at 3:0");
            }
        }
    }

    @Test
    void importingPublicSdkAloneEmitsZeroSet1Bindings() {
        String minimalPack =
                """
                import api.voxelc_api;

                [[vk::binding(0, 3)]] RWStructuredBuffer<float4> g_Out;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void minimalSdkMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    let light = voxelcSampleSmoothLight(0u, float3(1.0, 2.0, 3.0), float3(0.0, 1.0, 0.0));
                    g_Out[tid.x] = float4(light, float(frame.viewportAndTiles.x), 1.0);
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "minimal_sdk_zero_set1",
                                    minimalPack,
                                    "minimalSdkMain",
                                    ShaderStage.COMPUTE,
                                    ShaderCompileOptions.spirv15()));
            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            assertFalse(
                    reflection.bindings().stream().anyMatch(b -> b.set() == 1),
                    "api/voxelc_api.slang must emit 0 hardcoded Set 1 bindings, got "
                            + reflection.bindings());
        }
    }
}
