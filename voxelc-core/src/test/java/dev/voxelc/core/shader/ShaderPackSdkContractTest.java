package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("contract")
class ShaderPackSdkContractTest {

    @Test
    void sampleExternalShaderPackCompilesAcrossWiredSsboProfilesUnmodified() {
        String samplePackShader =
                """
                import api.voxelc_api;

                [[vk::binding(0, 1)]] VisBufferRO g_VisBuffer;
                [[vk::binding(1, 1)]] Sampler2D<float> g_HiZPyramid;
                [[vk::binding(0, 3)]] RWTexture2D<float4> g_CustomColortex[8];

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void packMain(uint3 tid : SV_DispatchThreadID)
                {
                    let frame = voxelcGetFrame();
                    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
                    {
                        return;
                    }
                    VisPayload payload = voxelcReadVisPayload(g_VisBuffer, tid.xy);
                    let occluded = voxelcQueryHiZ(
                        g_HiZPyramid, float2(tid.xy), float2(tid.xy) + float2(1.0, 1.0), 0.5);
                    let lightByte = voxelcSampleLightGridByte(0u);
                    if (!voxelcIsSkyPayload(payload) && !occluded && lightByte < 256u)
                    {
                        g_CustomColortex[0][tid.xy] = float4(
                            voxelcReadVisDepth(g_VisBuffer, tid.xy),
                            float(payload.lo32 & 255u) / 255.0,
                            float(payload.hi8 & 255u) / 255.0,
                            1.0);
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
                                        "sample_external_pack",
                                        samplePackShader,
                                        "packMain",
                                        ShaderStage.COMPUTE,
                                        opts));
                SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
                assertTrue(artifact.bytecode().length > 32);
            }
        }
    }

    @Test
    void shaderPackUsingPublicVoxelcApiCompilesWithZeroSet0BindingCollisions() {
        String packShader =
                """
                import api.voxelc_api;

                [[vk::binding(0, 3)]] RWTexture2D<float4> g_CustomColortex[8];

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
                    let skyCloud = voxelcGetSkyCloud();
                    let uv = (float2(tid.xy) + float2(0.5, 0.5)) / max(float2(frame.viewportAndTiles.xy), float2(1.0, 1.0));
                    let atlasSample = voxelcSampleBlockAtlas(uv, 0.0);
                    let smoothLight = voxelcSampleSmoothLight(
                        0u, float3(8.0, 8.0, 8.0), float3(0.0, 1.0, 0.0), 0.0);
                    let lightRgb = voxelcSampleLightmap(smoothLight).rgb;
                    g_CustomColortex[0][tid.xy] = float4(
                        atlasSample.rgb * lightRgb + shading.fogColor.rgb * 0.001 + skyCloud.skyColorAndMode.rgb * 0.001,
                        atlasSample.a);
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
                                        "sample_pack_public_api_set0",
                                        packShader,
                                        "packShadeMain",
                                        ShaderStage.COMPUTE,
                                        opts));
                SpirvTestAssertions.assertValidSpirv(artifact.bytecode());

                ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
                Map<Integer, String> set0NamesByBinding = new HashMap<>();
                for (ShaderReflection.DescriptorBinding binding : reflection.bindings()) {
                    if (binding.set() == 0) {
                        String previous = set0NamesByBinding.put(binding.binding(), binding.name());
                        assertNull(
                                previous,
                                "Set 0 binding collision at binding="
                                        + binding.binding()
                                        + " between "
                                        + previous
                                        + " and "
                                        + binding.name());
                        assertEquals(
                                EngineGraphResource.bySet0Binding(binding.binding()).slangName(),
                                binding.name(),
                                "Set 0 binding must match EngineGraphResource canonical name");
                    }
                }
                assertEquals(
                        "uFrame",
                        set0NamesByBinding.get(0),
                        "Expected canonical uFrame at Set 0 binding 0");
                assertEquals(
                        "uShading",
                        set0NamesByBinding.get(1),
                        "Expected canonical uShading at Set 0 binding 1");
                assertEquals(
                        "uSkyCloud",
                        set0NamesByBinding.get(2),
                        "Expected canonical uSkyCloud at Set 0 binding 2");
                assertEquals(
                        "uLightGridWords",
                        set0NamesByBinding.get(10),
                        "Expected canonical uLightGridWords at Set 0 binding 10");
                assertEquals(
                        "uBlockAtlas",
                        set0NamesByBinding.get(16),
                        "Expected canonical uBlockAtlas at Set 0 binding 16");
                assertEquals(
                        "uLightmap",
                        set0NamesByBinding.get(17),
                        "Expected canonical uLightmap at Set 0 binding 17");
            }
        }
    }

    @Test
    void internalShadeGeneralQuadPixelCompilesWhenExplicitlyImportingCommonGeneralShading() {
        String internalShader =
                """
                import common.v2_types;
                import common.frame_bindings;
                import common.general_shading;

                [[vk::binding(0, 3)]] RWTexture2D<float4> g_InternalOut;

                [shader("compute")]
                [numthreads(8, 8, 1)]
                void internalShadeMain(uint3 tid : SV_DispatchThreadID)
                {
                    if (tid.x >= uFrame.viewportAndTiles.x || tid.y >= uFrame.viewportAndTiles.y)
                    {
                        return;
                    }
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
                        uFrame.binAndDebug.y,
                        uFrame.timingAndClip.x,
                        uShading,
                        uLightGridWords,
                        uBlockAtlas,
                        uLightmap);
                    g_InternalOut[tid.xy] = color;
                }
                """;

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            ShaderCompileOptions opts =
                    ShaderCompileOptions.spirv15(
                            Map.of(),
                            BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO));
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "internal_shade_general_probe",
                                    internalShader,
                                    "internalShadeMain",
                                    ShaderStage.COMPUTE,
                                    opts));
            SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
            assertTrue(artifact.bytecode().length > 32);
        }
    }

    @Test
    void dummyPackFixtureImportingOnlyVoxelcApiCompilesCleanlyAndDocumentsAlphaArrays()
            throws Exception {
        String fixturePath = "/assets/voxelc/shaders/packs/dummy_voxelc_api_only_pack.slang";
        String fixtureSource;
        try (var in = ShaderPackSdkContractTest.class.getResourceAsStream(fixturePath)) {
            assertTrue(in != null, "Missing L1 pack compile fixture: " + fixturePath);
            fixtureSource = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(
                fixtureSource.contains("import api.voxelc_api;"),
                "Fixture must import api.voxelc_api");
        assertTrue(
                !fixtureSource.contains("import common."),
                "Pack fixture must never import engine-internal common.* modules directly");

        String apiHeader;
        try (var in =
                ShaderPackSdkContractTest.class.getResourceAsStream(
                        "/assets/voxelc/shaders/api/voxelc_api.slang")) {
            assertTrue(in != null);
            apiHeader = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(
                apiHeader.contains("g_AlphaArrays[]=2"),
                "voxelc_api.slang header must document Set 2 g_AlphaArrays[]=2");
        assertTrue(
                apiHeader.contains("CanvasSurface") && apiHeader.contains("voxelcSampleMaterial"),
                "voxelc_api.slang header must note Stage 3 CanvasSurface / voxelcSampleMaterial Tier-A access");

        try (ShaderCompilerBackend backend = SharedTestShaderCompiler.backend()) {
            ShaderCompileOptions opts =
                    ShaderCompileOptions.spirv15(
                            Map.of(),
                            BackendConfigGenerator.generateOverlay(BackendProfile.BASELINE_SSBO));
            CompiledArtifact artifact =
                    backend.compile(
                            CompileRequest.inline(
                                    "dummy_voxelc_api_only_pack",
                                    fixtureSource,
                                    "packMain",
                                    ShaderStage.COMPUTE,
                                    opts));
            SpirvTestAssertions.assertValidSpirv(artifact.bytecode());
            ShaderReflection reflection = SpirvInspector.inspect(artifact.bytecode());
            assertTrue(
                    reflection.bindings().stream()
                            .noneMatch(b -> b.set() == 1 && !b.name().equals("g_VisBuffer")),
                    "Unexpected Set 1 global bindings leaked from voxelc_api");
        }
    }
}
