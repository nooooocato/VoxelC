package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.core.layout.FrameUniformsLayout;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for sidecar-free Stream 1 Slang decoders, {@code RESERVED_SLOT_7} Set 0 fallback
 * binding, shared shading/debug helpers, and {@code v2_types.slang} purity.
 */
@Tag("contract")
final class PhysicalCutoutLodShaderContractTest {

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
    void v2TypesExposesZeroBlockSemanticsAndOpticalProtectionBits() throws IOException {
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("public bool isGeneralStructuralLattice(GeneralQuad q)")
                        && v2Types.contains("public bool isGeneralEmissiveProtect(GeneralQuad q)"),
                "v2_types.slang must expose structuralLattice [13] and emissiveProtect [14] helpers");
        assertFalse(
                v2Types.contains("StaticGeneralLodSidecar")
                        || v2Types.contains("hasGeneralLodSidecar")
                        || v2Types.contains("getSidecar")
                        || v2Types.contains("isSidecar"),
                "v2_types.slang must physically remove StaticGeneralLodSidecar and sidecar decoders");
        assertTrue(
                v2Types.contains(
                        "isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u"),
                "getGeneralTextureSlot must gate [31:16] on isGeneralCameraRelative so Stream 1 materialId never aliases texture slots");
        String matEval =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                matEval.contains(
                        "public uint resolveGeneralTexHandle(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)"),
                "material_eval.slang must expose resolveGeneralTexHandle");
        assertFalse(
                v2Types.contains("CUTOUT_LOD_SHELL_0")
                        || v2Types.contains("LOD_PROFILE_CROP_GRID")
                        || v2Types.contains("LOD_PROFILE_STAINED_GLASS_OUTER")
                        || v2Types.contains("LOD_PROFILE_FLUID_WATER")
                        || v2Types.contains("LOD_PROFILE_EMISSIVE_MULTIPLANE"),
                "v2_types.slang must contain zero hardcoded block-semantic profile IDs");
        assertFalse(
                v2Types.contains("public struct LodProfileGpu"),
                "v2_types.slang must physically delete dead LodProfileGpu struct (Law 5)");

        String microQuadRaster =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                microQuadRaster.contains("WaveActiveSum(maskHits)"),
                "micro_quad_raster.slang must aggregate DIAG_CUTOUT_MASK_HITS with WaveActiveSum");
        assertTrue(
                microQuadRaster.contains("testMacroBlockMask("),
                "micro_quad_raster.slang must use shared testMacroBlockMask helper from material_eval.slang");

        CompiledArtifact setupGeneralSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/quad_setup_general",
                                "quadSetupGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupGeneralSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(
                setupGeneralSpirv.bytecode(), "GeneralQuad", 80);
        SpirvTestAssertions.assertUniformBlockSize(
                setupGeneralSpirv.bytecode(), "FrameUniforms", FrameUniformsLayout.BYTE_SIZE);
        SpirvTestAssertions.assertStructArrayStride(
                setupGeneralSpirv.bytecode(), "SectionMeta", 64);
    }

    @Test
    void cutoutLodAndQuadSetupRetireSidecarsAndEnforceFilamentCullWithoutExtraSsbo()
            throws IOException {
        String chainLod =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/chain_lod.slang"),
                        StandardCharsets.UTF_8);
        String cutoutLod =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                cutoutLod.contains("__exported import common.chain_lod;"),
                "cutout_lod.slang must re-export common/chain_lod");
        assertTrue(
                chainLod.contains("quadCenterXzHash01(")
                        && cutoutLod.contains("shouldCullSubpixelFilament(")
                        && cutoutLod.contains("resolveBskActiveQuadCount("),
                "chain_lod.slang & cutout_lod.slang must expose BSK-on-80B filament cull and prefix count helpers");
        assertFalse(
                cutoutLod.contains("evalLodProfilePreClip")
                        || cutoutLod.contains("evalLodProfilePostClip")
                        || chainLod.contains("evalChain1dLodStretch"),
                "cutout_lod.slang and chain_lod.slang must physically delete V3 heuristic/chain-stretch evaluators");

        String quadSetup =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                quadSetup.contains("uStaticGeneralQuads") || quadSetup.contains("uBlockAtlas"),
                "quad_setup.slang (Stream 0 Voxel) must not reference uStaticGeneralQuads or uBlockAtlas");

        String quadSetupGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                quadSetupGeneral.contains("uLodProfiles")
                        || quadSetupGeneral.contains("uStaticGeneralLodSidecars"),
                "quad_setup_general.slang must NOT bind uLodProfiles or uStaticGeneralLodSidecars");
        assertTrue(
                quadSetupGeneral.contains("shouldCullSubpixelFilament(")
                        && quadSetupGeneral.contains("resolveBskActiveQuadCount(")
                        && quadSetupGeneral.contains("unpackGeneralSurvivalKey("),
                "quad_setup_general.slang must invoke shouldCullSubpixelFilament, resolveBskActiveQuadCount, and BSK survival");

        CompiledArtifact debugSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/debug_blit",
                                "debugBlitMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(debugSpirv.bytecode());

        CompiledArtifact larrabeeSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/raster_larrabee",
                                "rasterLarrabeeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(larrabeeSpirv.bytecode());
    }

    @Test
    void shadingCommonRetiresHoleFallbackAndCompilesSidecarFree() throws IOException {
        String generalShading =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                generalShading.contains("hasGeneralLodSidecar(")
                        || generalShading.contains("sampleCutoutShellHoleFallbackRgb")
                        || generalShading.contains("brightSkyBase")
                        || generalShading.contains("solidifyFogWeight")
                        || generalShading.contains("evalChain1dLodStretch")
                        || generalShading.contains("evalVineLodStretch"),
                "general_shading.slang must delete V3 sidecar, hole fallback, and chain stretch code");
        assertTrue(
                generalShading.contains("frac(uv * tileSpan)"),
                "general_shading.slang must preserve frac(uv * tileSpan) for merged Stream 1 quads");

        CompiledArtifact blitSpirv =
                compiler.compile(
                        CompileRequest.classpath(
                                "passes/blit_general",
                                "blitGeneralMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
    }

    @Test
    void probeCompilesWithSubpixelFilamentCullAndZeroSidecarSsbo() {
        String probeSource =
                """
                module test_filament_cull_probe;
                import common.v2_types;
                import common.cutout_lod;

                [[vk::binding(0, 0)]] StructuredBuffer<GeneralQuad> uQuads;
                [[vk::binding(1, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let gq = uQuads[tid.x];
                    let cull = shouldCullSubpixelFilament(gq, 0.05);
                    uOut[tid.x] = cull ? 0u : (getGeneralRenderLayer(gq) + 1u);
                }
                """;
        CompiledArtifact probeSpirv =
                compiler.compile(
                        CompileRequest.inline(
                                "test_filament_cull_probe",
                                probeSource,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(probeSpirv.bytecode(), "GeneralQuad", 80);
    }

    @Test
    void slot7BindsSectionVisibleBitsAndTranslucentDropsDeadHiZ() throws IOException {
        assertEquals(
                7,
                EngineGraphResource.SECTION_VISIBLE_BITS.set0Binding(),
                "SECTION_VISIBLE_BITS must occupy Set 0 binding 7 without shifting any Set 0 slots");
        assertTrue(
                ComputePassId.DEBUG_BLIT.descriptorPlan().usesBindless(),
                "DEBUG_BLIT requires bindless(true) for TEXTURE_MIP_LOD Set 2 GetDimensions queries");
        DescriptorPlan rtPlan = ComputePassId.RASTER_TRANSLUCENT.descriptorPlan();
        assertTrue(
                rtPlan.totalBindings() <= 10,
                "RASTER_TRANSLUCENT Set 1 push bindings must stay <= 10 (got "
                        + rtPlan.totalBindings()
                        + ")");
        assertFalse(
                rtPlan.bindings().stream()
                        .anyMatch(b -> b.resource() == EngineGraphResource.HIZ_PYRAMID),
                "RASTER_TRANSLUCENT must remove dead 0-reference HIZ_PYRAMID binding");

        String generalResolve =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                generalResolve.contains("uStaticGeneralLodSidecars")
                        || generalResolve.contains("hasGeneralLodSidecar"),
                "general_quad_resolve.slang must NOT read uStaticGeneralLodSidecars");

        String blitGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                blitGeneral.contains("import common.frame_bindings;"),
                "blit_general.slang must import Set 0 common.frame_bindings");

        String rasterTranslucent =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                rasterTranslucent.contains("import common.frame_bindings;"),
                "raster_translucent.slang must import Set 0 common.frame_bindings");
        assertFalse(
                rasterTranslucent.contains("uHiZSampler")
                        || rasterTranslucent.contains("NoChainStretchPolicy"),
                "raster_translucent.slang must remove dead uHiZSampler binding and V3 chain stretch policy");
    }

    @Test
    void chainTileSpanInBakedShadeOrAuxUnifiesBlitAndDebugBlit() throws IOException {
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                v2Types.contains("public float2 unpackGeneralTileSpan(")
                        && v2Types.contains("public bool isGeneralTranslucentOpaqueAlpha(")
                        && v2Types.contains("!hasBakedVertexLight(q)"),
                "v2_types.slang must decode tileSpan from bakedShadeOrAux, Way-A bit15 translucent, and guard depthBiasTier");
        assertFalse(
                v2Types.contains("getRasterMaterialId("),
                "v2_types.slang must retire 0-caller getRasterMaterialId");

        String microQuadRaster =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                microQuadRaster.contains("frac(rawQuadUv * tileSpan)")
                        && microQuadRaster.contains("maskUsesSpriteUv"),
                "micro_quad_raster.slang micro-quad cutout must apply frac(rawQuadUv * tileSpan) and Tier-A maskUsesSpriteUv");

        String rasterLarrabee =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                rasterLarrabee.contains("unpackGeneralTileSpan(")
                        && rasterLarrabee.contains("frac(rawQuadUv * tileSpan)"),
                "raster_larrabee.slang must decode tileSpan from GeneralQuad.bakedShadeOrAux");
        assertFalse(
                rasterLarrabee.contains("inUnitUv")
                        || rasterLarrabee.contains("uStaticGeneralLodSidecars"),
                "raster_larrabee.slang must drop dead !inUnitUv branch and bind zero extra sidecar SSBO");

        String generalShading =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                        StandardCharsets.UTF_8);
        assertFalse(
                generalShading.contains("uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0"),
                "general_shading.slang must eliminate uv < 0 || uv > 1 heuristic guesses");

        String debugBlit =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                debugBlit.contains("resolveGeneralQuadAndInvH("),
                "debug_blit.slang must resolve Stream 1 quads via resolveGeneralQuadAndInvH");

        String probeSource =
                """
                module test_chain_span_probe;
                import common.v2_types;
                import common.quad_setup_common;

                [[vk::binding(0, 0)]] RWStructuredBuffer<float2> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let flags = packRasterFlags(RENDER_LAYER_CUTOUT, false, 42u, uint2(4u, 2u));
                    uOut[tid.x] = unpackRasterChainTileSpan(flags);
                }
                """;
        CompiledArtifact probeSpirv =
                compiler.compile(
                        CompileRequest.inline(
                                "test_chain_span_probe",
                                probeSource,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
    }

    @Test
    void v2TypesIsPurifiedPreservesWhiteFlashAndDeduplicatesMaterialEval() throws IOException {
        Path v2TypesPath =
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang");
        String v2Types = Files.readString(v2TypesPath, StandardCharsets.UTF_8);

        assertFalse(
                v2Types.contains("DEBUG_MODE_")
                        || v2Types.contains("public static const uint DIAG_")
                        || v2Types.contains("SKY_MODE_")
                        || v2Types.contains("SkyAndCloudUniforms")
                        || v2Types.contains("GeneralMaterialBinding")
                        || v2Types.contains("resolveGeneralMaterialBinding")
                        || v2Types.contains("resolveGeneralTexHandle")
                        || v2Types.contains("getCutoutMaskId"),
                "v2_types.slang must not retain config/sky/material lookup declarations");

        assertTrue(
                v2Types.contains("(q.auxFlags >> 16u) & 0xFu")
                        && v2Types.contains(
                                "public uint getGeneralWhiteFlashIntensity(GeneralQuad q)")
                        && v2Types.contains("(q.auxFlags >> 20u) & 0xFu"),
                "v2_types.slang must expose both 4-bit getGeneralOverlayFlags [19:16] and getGeneralWhiteFlashIntensity [23:20]");

        String configSrc =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                configSrc.contains("DEBUG_MODE_SHADED")
                        && configSrc.contains("DIAG_RASTERIZED_QUADS"),
                "config.slang must host DEBUG_MODE_* and DIAG_* constants");

        Path skyTypesPath =
                Path.of("src/main/resources/assets/voxelc/shaders/common/sky_types.slang");
        assertTrue(Files.exists(skyTypesPath), "common/sky_types.slang must exist");
        String skyTypesSrc = Files.readString(skyTypesPath, StandardCharsets.UTF_8);
        assertTrue(
                skyTypesSrc.contains("public struct SkyAndCloudUniforms")
                        && skyTypesSrc.contains("SKY_MODE_OVERWORLD"),
                "sky_types.slang must host SKY_* and SkyAndCloudUniforms");

        String matEvalSrc =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                matEvalSrc.contains("resolveTierALayers(")
                        && matEvalSrc.contains("public float4 sampleTierBColorGrad(")
                        && matEvalSrc.contains("public float4 sampleTierBColorLevel(")
                        && matEvalSrc.contains("resolveGeneralMaterialBinding(")
                        && matEvalSrc.contains("getCutoutMaskId("),
                "material_eval.slang must deduplicate Tier A layer animation and own material lookup helpers");

        String probeSource =
                """
                module test_white_flash_probe;
                import common.v2_types;
                import common.shading_common;

                [[vk::binding(0, 0)]] StructuredBuffer<GeneralQuad> uQuads;
                [[vk::binding(1, 0)]] RWStructuredBuffer<float4> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let gq = uQuads[tid.x];
                    let flags = getGeneralOverlayFlags(gq);
                    let intensity = getGeneralWhiteFlashIntensity(gq);
                    let col = applyDynamicOverlay(float3(0.2, 0.4, 0.2), flags, intensity, 1.0);
                    uOut[tid.x] = float4(col, float(flags | (intensity << 4u)));
                }
                """;
        CompiledArtifact probeSpirv =
                compiler.compile(
                        CompileRequest.inline(
                                "test_white_flash_probe",
                                probeSource,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
    }

    @Test
    void commonSlangModulesMaintainOrthogonalSplitAndDeadCodeCleaned() throws IOException {
        Path commonDir = Path.of("src/main/resources/assets/voxelc/shaders/common");
        for (String expectedModule :
                new String[] {
                    "chain_lod.slang",
                    "lighting_fog.slang",
                    "general_quad_resolve.slang",
                    "general_shading.slang",
                    "micro_quad_raster.slang",
                    "quad_clip_homography.slang"
                }) {
            assertTrue(
                    Files.exists(commonDir.resolve(expectedModule)),
                    "Expected split common module " + expectedModule + " to exist");
        }

        String shadingFacade =
                Files.readString(commonDir.resolve("shading_common.slang"), StandardCharsets.UTF_8);
        assertTrue(
                shadingFacade.contains("__exported import common.lighting_fog;")
                        && shadingFacade.contains("__exported import common.general_quad_resolve;")
                        && shadingFacade.contains("__exported import common.general_shading;"),
                "shading_common.slang must remain a thin __exported import facade for api/voxelc_api.slang");

        String generalResolve =
                Files.readString(
                        commonDir.resolve("general_quad_resolve.slang"), StandardCharsets.UTF_8);
        assertTrue(
                generalResolve.contains("public void waveBroadcastGeneralQuad("),
                "general_quad_resolve.slang must export waveBroadcastGeneralQuad");
        assertFalse(
                generalResolve.contains("resolveGeneralQuadCoalesced("),
                "Dead resolveGeneralQuadCoalesced must be removed");

        String lightingFog =
                Files.readString(commonDir.resolve("lighting_fog.slang"), StandardCharsets.UTF_8);
        assertFalse(
                lightingFog.contains("dynamicStableHash("),
                "Dead dynamicStableHash must be removed");
        assertTrue(
                lightingFog.contains("entityDualLightShade(float3 n, bool netherLight"),
                "lighting_fog.slang must support Nether entity dual-light orientation");

        String blitGeneral =
                Files.readString(
                        Path.of(
                                "src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                        StandardCharsets.UTF_8);
        assertTrue(
                blitGeneral.contains("waveBroadcastResolvedQuad(resolved, invH);"),
                "blit_general.slang must reuse waveBroadcastResolvedQuad(resolved, invH)");
        assertTrue(
                generalResolve.contains("waveBroadcastGeneralQuad(resolved.gq);"),
                "waveBroadcastResolvedQuad must delegate to waveBroadcastGeneralQuad");
    }
}
