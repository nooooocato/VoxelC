package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import dev.voxelc.core.vulkan.compute.DescriptorPlan;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Micro-LOD V3 Slang decoders, zero-block-semantic GPU kernels reading
 * compile-time {@code kLodProfiles} + {@code kLodGlobalTuning}, reverted {@code 16 SSBO + 2 Sampler}
 * {@code quad_setup} bindings, section-level elevation gain, and shared shading/debug chain stretch.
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
    void v2TypesExposesZeroBlockSemanticsAndSidecarDecoders() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public uint getSidecarLodProfileId(StaticGeneralLodSidecar s)"),
                "v2_types.slang must expose 4-bit getSidecarLodProfileId");
        assertTrue(v2Types.contains("public uint getSidecarPlaneRank(StaticGeneralLodSidecar s)")
                        && v2Types.contains("public uint getSidecarFacingGroup(StaticGeneralLodSidecar s)")
                        && v2Types.contains("public uint getSidecarCoherentHash(StaticGeneralLodSidecar s)")
                        && v2Types.contains("public bool isSidecarCanStretch(StaticGeneralLodSidecar s)")
                        && v2Types.contains("public bool isSidecarSolidifyPreblend(StaticGeneralLodSidecar s)")
                        && v2Types.contains("public bool isSidecarOuterShell(StaticGeneralLodSidecar s)"),
                "v2_types.slang must expose all StaticGeneralLodSidecar CPU pre-bake decoders");
        assertTrue(v2Types.contains("isGeneralCameraRelative(q) ? ((q.packedMeta >> 16u) & 0xFFFFu) : 0u"),
                "getGeneralTextureSlot must gate [31:16] on isGeneralCameraRelative so Stream 1 materialId never aliases texture slots");
        String matEval = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                StandardCharsets.UTF_8);
        assertTrue(matEval.contains("public uint resolveGeneralTexHandle(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)"),
                "material_eval.slang must expose resolveGeneralTexHandle");
        assertFalse(v2Types.contains("CUTOUT_LOD_SHELL_0")
                        || v2Types.contains("LOD_PROFILE_CROP_GRID")
                        || v2Types.contains("LOD_PROFILE_STAINED_GLASS_OUTER")
                        || v2Types.contains("LOD_PROFILE_FLUID_WATER")
                        || v2Types.contains("LOD_PROFILE_EMISSIVE_MULTIPLANE"),
                "v2_types.slang must contain zero hardcoded block-semantic profile IDs");
        assertTrue(v2Types.contains("public struct LodProfileGpu"),
                "v2_types.slang must preserve 32-byte LodProfileGpu struct");

        String microQuadRaster = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                StandardCharsets.UTF_8);
        assertTrue(microQuadRaster.contains("WaveActiveSum(maskHits)"),
                "micro_quad_raster.slang must aggregate DIAG_CUTOUT_MASK_HITS with WaveActiveSum");
        assertTrue(microQuadRaster.contains("isCutoutMaskMip0("),
                "micro_quad_raster.slang must use shared isCutoutMaskMip0 helper from material_eval.slang");

        CompiledArtifact setupGeneralSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup_general", "quadSetupGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupGeneralSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(setupGeneralSpirv.bytecode(), "GeneralQuad", 80);
        SpirvTestAssertions.assertStructArrayStride(setupGeneralSpirv.bytecode(), "StaticGeneralLodSidecar", 8);
        SpirvTestAssertions.assertStructArrayStride(setupGeneralSpirv.bytecode(), "FrameUniforms", 272);
        SpirvTestAssertions.assertStructArrayStride(setupGeneralSpirv.bytecode(), "SectionMeta", 64);
    }

    @Test
    void cutoutLodAndQuadSetupUseCompileTimeConstantsWithZeroBlockSemanticsOrSsbo() throws IOException {
        String chainLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/chain_lod.slang"),
                StandardCharsets.UTF_8);
        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("__exported import common.chain_lod;"),
                "cutout_lod.slang must re-export common/chain_lod");
        assertTrue(cutoutLod.contains("import common.lod_profile_table;"),
                "cutout_lod.slang must import compile-time common/lod_profile_table");
        assertTrue(cutoutLod.contains("kLodGlobalTuning")
                        && cutoutLod.contains("kLodBucketHardMaxDistSq")
                        && cutoutLod.contains("getLodProfile("),
                "cutout_lod.slang must evaluate kLodGlobalTuning, kLodBucketHardMaxDistSq, and getLodProfile");
        assertTrue(chainLod.contains("evalSectionLodElevGain(")
                        && cutoutLod.contains("evalLodProfilePreClip(")
                        && cutoutLod.contains("evalLodProfilePostClip(")
                        && chainLod.contains("evalChain1dLodStretch(")
                        && cutoutLod.contains("resolveActiveGeneralQuadCount("),
                "chain_lod.slang & cutout_lod.slang must expose V3 orthogonal primitives and shared helpers");
        assertFalse(cutoutLod.contains("applyStream1ChainStretchIfNeeded("),
                "cutout_lod.slang must delete dead applyStream1ChainStretchIfNeeded overloads");
        assertFalse(cutoutLod.contains("evalCutoutLodPreClip")
                        || cutoutLod.contains("evalCutoutLodPostClip")
                        || cutoutLod.contains("evalCropGridCollapse")
                        || cutoutLod.contains("evalEmissiveMultiPlaneCollapse")
                        || cutoutLod.contains("shouldCullClutterQuad")
                        || cutoutLod.contains("kCutoutLodShell1CullBias")
                        || cutoutLod.contains("kCutoutLodElevGainMin"),
                "cutout_lod.slang must remove all legacy hardcoded block evaluators and tuning constants");

        String quadSetup = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        assertFalse(quadSetup.contains("uStaticGeneralQuads") || quadSetup.contains("uBlockAtlas"),
                "quad_setup.slang (Stream 0 Voxel) must not reference uStaticGeneralQuads or uBlockAtlas");

        String quadSetupGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                StandardCharsets.UTF_8);
        assertFalse(quadSetupGeneral.contains("uLodProfiles"),
                "quad_setup_general.slang must NOT bind uLodProfiles SSBO");
        assertTrue(quadSetupGeneral.contains("groupshared float g_SectionElevGain;")
                        && quadSetupGeneral.contains("evalSectionLodElevGain("),
                "quad_setup_general.slang must compute section-level elevation gain once in groupshared memory");
        int earlyCullIdx = quadSetupGeneral.indexOf("evalLodProfilePreClip(");
        int stream1PreSetupIdx = quadSetupGeneral.indexOf(
                "preSetupClipQuad(", quadSetupGeneral.indexOf("processStream1Quad("));
        assertTrue(earlyCullIdx >= 0 && stream1PreSetupIdx >= 0 && earlyCullIdx < stream1PreSetupIdx,
                "Early Micro-LOD pre-clip evaluation must run BEFORE preSetupClipQuad in processStream1Quad");
        assertTrue(quadSetupGeneral.contains("evalLodProfilePostClip("),
                "quad_setup_general.slang must invoke evalLodProfilePostClip after finalizeClipQuad");
        assertTrue(quadSetupGeneral.contains("resolveActiveGeneralQuadCount("),
                "quad_setup_general.slang must truncate culled Stream 1 suffixes using resolveActiveGeneralQuadCount");

        String debugBlit = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                StandardCharsets.UTF_8);
        assertTrue(debugBlit.contains("uStaticGeneralLodSidecars"),
                "debug_blit.slang must bind uStaticGeneralLodSidecars for on-demand sidecar reads");
        assertFalse(debugBlit.contains("evalVineLodStretch("),
                "debug_blit.slang must not call legacy FrameUniforms-only evalVineLodStretch");

        CompiledArtifact debugSpirv = compiler.compile(CompileRequest.classpath(
                "passes/debug_blit", "debugBlitMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(debugSpirv.bytecode());

        CompiledArtifact larrabeeSpirv = compiler.compile(CompileRequest.classpath(
                "passes/raster_larrabee", "rasterLarrabeeMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(larrabeeSpirv.bytecode());
    }

    @Test
    void shadingCommonUsesGlobalTuningAndCompiledProfileTableWithoutHardcodedConstants() throws IOException {
        String generalShading = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                StandardCharsets.UTF_8);
        assertTrue(generalShading.contains("hasGeneralLodSidecar("),
                "general_shading.slang must gate cutout/translucent LOD fallback on hasGeneralLodSidecar");
        assertTrue(generalShading.contains("kLodGlobalTuning.solidifyFogWeight")
                        && generalShading.contains("kLodGlobalTuning.solidifyAlphaBoost")
                        && generalShading.contains("kLodGlobalTuning.foliageHoleBlurNearDist"),
                "general_shading.slang must source solidify fog/alpha/blur tuning from kLodGlobalTuning");
        assertFalse(generalShading.contains("CUTOUT_LOD_SHELL_0")
                        || generalShading.contains("CUTOUT_LOD_VINE")
                        || generalShading.contains("evalVineLodStretch"),
                "general_shading.slang must contain zero hardcoded block-semantic profile IDs");

        CompiledArtifact blitSpirv = compiler.compile(CompileRequest.classpath(
                "passes/blit_general", "blitGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
    }

    @Test
    void probeCompilesWithCompileTimeLodProfileTableAndZeroLodProfileSsbo() {
        String probeSource = """
                module test_lod_profile_probe;
                import common.v2_types;
                import common.lod_profile_table;
                import common.cutout_lod;

                [[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
                [[vk::binding(1, 0)]] StructuredBuffer<GeneralQuad> uQuads;
                [[vk::binding(2, 0)]] StructuredBuffer<StaticGeneralLodSidecar> uSidecars;
                [[vk::binding(3, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let gq = uQuads[tid.x];
                    let sidecar = uSidecars[tid.x];
                    var orig = gq.origin;
                    var eu = gq.edgeU;
                    var ev = gq.edgeV;
                    CutoutLodEvalCtx ctx;
                    let keep = evalLodProfilePreClip(
                        uFrame[0], 0u, tid.x, gq, sidecar, float3(0.0, 0.0, 0.0), 1.0, orig, eu, ev, ctx);
                    var layer = getGeneralRenderLayer(gq);
                    RasterQuad rq;
                    rq.rasterFlags = layer;
                    let keepPost = keep && evalLodProfilePostClip(
                        uFrame[0], 0u, gq, sidecar, float3(0.0, 0.0, 0.0), 1.0, ctx, 2u, layer, rq);
                    let pid = getSidecarLodProfileId(sidecar);
                    uOut[tid.x] = keepPost ? (layer | (pid << 4u)) : 0u;
                }
                """;
        CompiledArtifact probeSpirv = compiler.compile(CompileRequest.inline(
                "test_lod_profile_probe", probeSource, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(probeSpirv.bytecode(), "GeneralQuad", 80);
    }

    @Test
    void onDemandSidecarRemovesFullTableScanDeadHiZAndRestoresExactPidAndCutoutGating() throws IOException {
        for (ComputePassId pass : new ComputePassId[] {
                ComputePassId.BLIT_GENERAL,
                ComputePassId.DEBUG_BLIT,
                ComputePassId.RASTER_TRANSLUCENT
        }) {
            assertTrue(pass.descriptorPlan().bindings().stream()
                            .anyMatch(b -> b.resource() == EngineGraphResource.STATIC_GENERAL_LOD_SIDECARS),
                    pass + " must bind STATIC_GENERAL_LOD_SIDECARS");
        }
        assertFalse(ComputePassId.DEBUG_BLIT.descriptorPlan().usesBindlessSet1(),
                "DEBUG_BLIT must keep bindlessSet1(false)");
        DescriptorPlan rtPlan = ComputePassId.RASTER_TRANSLUCENT.descriptorPlan();
        assertTrue(rtPlan.totalBindings() <= 20,
                "RASTER_TRANSLUCENT Set 0 bindings must stay <= 20 (indices < 20 including uCloudLayer@19)");
        assertFalse(rtPlan.bindings().stream().anyMatch(b -> b.resource() == EngineGraphResource.HIZ_PYRAMID),
                "RASTER_TRANSLUCENT must remove dead 0-reference HIZ_PYRAMID binding");

        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertFalse(cutoutLod.contains("for (uint pid = 1u; pid < 16u; ++pid)"),
                "cutout_lod.slang must not scan profiles 1..15 in evalTranslucentSolidifyBlendT");
        assertTrue(cutoutLod.contains("LOD_ACTION_TRANSLUCENT_TO_OPAQUE")
                        && cutoutLod.contains("isSidecarSolidifyPreblendMeta("),
                "evalTranslucentSolidifyBlendT must gate on isSidecarSolidifyPreblendMeta + LOD_ACTION_TRANSLUCENT_TO_OPAQUE");

        String generalShading = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                StandardCharsets.UTF_8);
        assertTrue(generalShading.contains("LOD_ACTION_HOLE_RGB_FALLBACK")
                        && generalShading.contains("ALPHA_CUTOFF_0_1"),
                "general_shading.slang must gate cutout shell hole fallback on LOD_ACTION_HOLE_RGB_FALLBACK and ALPHA_CUTOFF_0_1");
        int translucentPolicyIdx = generalShading.indexOf("struct TranslucentOnlyLayerPolicy");
        assertTrue(translucentPolicyIdx >= 0
                        && generalShading.indexOf("public static const bool kIncludeChainStretch = false;", translucentPolicyIdx) > translucentPolicyIdx,
                "TranslucentOnlyLayerPolicy must set kIncludeChainStretch = false");
        String generalResolve = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                StandardCharsets.UTF_8);
        assertTrue(generalResolve.contains("staticGeneralLodSidecars")
                        && generalResolve.contains("!isDynamic && hasGeneralLodSidecar(gq)"),
                "resolveGeneralQuadForPrim must read staticGeneralLodSidecars under !isDynamic && hasGeneralLodSidecar(gq)");

        String blitGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitGeneral.contains("uStaticGeneralLodSidecars"),
                "blit_general.slang must bind uStaticGeneralLodSidecars");

        String rasterTranslucent = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_translucent.slang"),
                StandardCharsets.UTF_8);
        assertTrue(rasterTranslucent.contains("uStaticGeneralLodSidecars"),
                "raster_translucent.slang must bind uStaticGeneralLodSidecars");
        assertTrue(rasterTranslucent.contains("NoChainStretchPolicy()"),
                "raster_translucent.slang must specialize resolveGeneralQuadForPrim with NoChainStretchPolicy()");
        assertFalse(rasterTranslucent.contains("uHiZSampler"),
                "raster_translucent.slang must remove dead uHiZSampler binding");
    }

    @Test
    void chainStretchUnifiesSpanAcrossQuadSetupLarrabeeBlitAndDebugBlitWithZeroExtraBindings() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public float2 unpackRasterChainTileSpan("),
                "v2_types.slang must decode 4-bit chain span from RasterQuad.rasterFlags[22:19]");
        assertFalse(v2Types.contains("getRasterMaterialId("),
                "v2_types.slang must retire 0-caller getRasterMaterialId");

        String microQuadRaster = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/micro_quad_raster.slang"),
                StandardCharsets.UTF_8);
        assertTrue(microQuadRaster.contains("unpackRasterChainTileSpan(")
                        && microQuadRaster.contains("frac(rawQuadUv * chainTileSpan)"),
                "micro_quad_raster.slang micro-quad cutout must apply frac(rawQuadUv * chainTileSpan) and scaled derivatives");

        String quadSetupGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadSetupGeneral.contains("lodCtx.chainSpan"),
                "quad_setup_general.slang must forward lodCtx.chainSpan into finalizeClipQuadHomography");

        String rasterLarrabee = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/raster_larrabee.slang"),
                StandardCharsets.UTF_8);
        assertTrue(rasterLarrabee.contains("unpackRasterChainTileSpan(")
                        && rasterLarrabee.contains("frac(rawQuadUv * chainTileSpan)"),
                "raster_larrabee.slang must decode chainTileSpan from LDS g_Batch[q].rasterFlags");
        assertFalse(rasterLarrabee.contains("inUnitUv")
                        || rasterLarrabee.contains("uStaticGeneralLodSidecars"),
                "raster_larrabee.slang must drop dead !inUnitUv branch and bind zero extra sidecar SSBO");

        String generalShading = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_shading.slang"),
                StandardCharsets.UTF_8);
        assertFalse(generalShading.contains("uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0"),
                "general_shading.slang must eliminate uv < 0 || uv > 1 heuristic guesses");
        String generalResolve = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/general_quad_resolve.slang"),
                StandardCharsets.UTF_8);
        assertTrue(generalResolve.contains("gq.origin += (stretchedOriginCamRel - baseOriginCamRel)")
                        && generalResolve.contains("gq.edgeU = stretchedEdgeU")
                        && generalResolve.contains("gq.edgeV = stretchedEdgeV")
                        && generalShading.contains("frac(uv * tileSpan)"),
                "resolveGeneralQuadForPrim must update gq.origin/edgeU/edgeV/originCamRel together and shade with frac(uv * tileSpan)");

        String debugBlit = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                StandardCharsets.UTF_8);
        assertTrue(debugBlit.contains("resolveGeneralQuadAndInvH("),
                "debug_blit.slang must resolve stretched Stream 1 quads via resolveGeneralQuadAndInvH");

        String probeSource = """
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
        CompiledArtifact probeSpirv = compiler.compile(CompileRequest.inline(
                "test_chain_span_probe", probeSource, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
    }

    @Test
    void v2TypesIsPurifiedUnder600LinesPreservesWhiteFlashAndDeduplicatesMaterialEval() throws IOException {
        Path v2TypesPath = Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang");
        String v2Types = Files.readString(v2TypesPath, StandardCharsets.UTF_8);
        long v2Lines = Files.readAllLines(v2TypesPath, StandardCharsets.UTF_8).size();
        assertTrue(v2Lines < 600, "v2_types.slang must be strictly < 600 lines, got " + v2Lines);

        assertFalse(v2Types.contains("DEBUG_MODE_")
                        || v2Types.contains("public static const uint DIAG_")
                        || v2Types.contains("SKY_MODE_")
                        || v2Types.contains("SkyAndCloudUniforms")
                        || v2Types.contains("GeneralMaterialBinding")
                        || v2Types.contains("resolveGeneralMaterialBinding")
                        || v2Types.contains("resolveGeneralTexHandle")
                        || v2Types.contains("getCutoutMaskId"),
                "v2_types.slang must not retain config/sky/material lookup declarations");

        assertTrue(v2Types.contains("(q.auxFlags >> 16u) & 0xFu")
                        && v2Types.contains("public uint getGeneralWhiteFlashIntensity(GeneralQuad q)")
                        && v2Types.contains("(q.auxFlags >> 20u) & 0xFu"),
                "v2_types.slang must expose both 4-bit getGeneralOverlayFlags [19:16] and getGeneralWhiteFlashIntensity [23:20]");

        String configSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/config.slang"),
                StandardCharsets.UTF_8);
        assertTrue(configSrc.contains("DEBUG_MODE_SHADED") && configSrc.contains("DIAG_RASTERIZED_QUADS"),
                "config.slang must host DEBUG_MODE_* and DIAG_* constants");

        Path skyTypesPath = Path.of("src/main/resources/assets/voxelc/shaders/common/sky_types.slang");
        assertTrue(Files.exists(skyTypesPath), "common/sky_types.slang must exist");
        String skyTypesSrc = Files.readString(skyTypesPath, StandardCharsets.UTF_8);
        assertTrue(skyTypesSrc.contains("public struct SkyAndCloudUniforms")
                        && skyTypesSrc.contains("SKY_MODE_OVERWORLD"),
                "sky_types.slang must host SKY_* and SkyAndCloudUniforms");

        String matEvalSrc = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                StandardCharsets.UTF_8);
        assertTrue(matEvalSrc.contains("resolveTierALayers(")
                        && matEvalSrc.contains("public float4 sampleTierBColorGrad(")
                        && matEvalSrc.contains("public float4 sampleTierBColorLevel(")
                        && matEvalSrc.contains("resolveGeneralMaterialBinding(")
                        && matEvalSrc.contains("getCutoutMaskId("),
                "material_eval.slang must deduplicate Tier A layer animation and own material lookup helpers");

        String probeSource = """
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
        CompiledArtifact probeSpirv = compiler.compile(CompileRequest.inline(
                "test_white_flash_probe", probeSource, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
    }

    @Test
    void everyCommonSlangModuleIsUnder600LinesWithOrthogonalSplitAndDeadCodeCleaned() throws IOException {
        Path commonDir = Path.of("src/main/resources/assets/voxelc/shaders/common");
        for (String expectedModule : new String[] {
                "chain_lod.slang",
                "lighting_fog.slang",
                "general_quad_resolve.slang",
                "general_shading.slang",
                "micro_quad_raster.slang",
                "quad_clip_homography.slang"
        }) {
            assertTrue(Files.exists(commonDir.resolve(expectedModule)),
                    "Expected split common module " + expectedModule + " to exist");
        }

        try (Stream<Path> walk = Files.list(commonDir)) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".slang")).toList()) {
                long lines = Files.readAllLines(file, StandardCharsets.UTF_8).size();
                assertTrue(lines < 600,
                        "Every common/*.slang must be < 600 lines, got " + lines + " in " + file.getFileName());
            }
        }

        String shadingFacade = Files.readString(commonDir.resolve("shading_common.slang"), StandardCharsets.UTF_8);
        assertTrue(shadingFacade.contains("__exported import common.lighting_fog;")
                        && shadingFacade.contains("__exported import common.general_quad_resolve;")
                        && shadingFacade.contains("__exported import common.general_shading;"),
                "shading_common.slang must remain a thin __exported import facade for api/voxelc_api.slang");

        String generalResolve = Files.readString(commonDir.resolve("general_quad_resolve.slang"), StandardCharsets.UTF_8);
        assertTrue(generalResolve.contains("public void waveBroadcastGeneralQuad("),
                "general_quad_resolve.slang must export waveBroadcastGeneralQuad");
        assertFalse(generalResolve.contains("resolveGeneralQuadCoalesced("),
                "Dead resolveGeneralQuadCoalesced must be removed");

        String lightingFog = Files.readString(commonDir.resolve("lighting_fog.slang"), StandardCharsets.UTF_8);
        assertFalse(lightingFog.contains("dynamicStableHash("),
                "Dead dynamicStableHash must be removed");
        assertTrue(lightingFog.contains("entityDualLightShade(float3 n, bool netherLight"),
                "lighting_fog.slang must support Nether entity dual-light orientation");

        String cutoutLod = Files.readString(commonDir.resolve("cutout_lod.slang"), StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("cross(quadEdgeU, quadEdgeV)") && cutoutLod.contains("let isPrimary ="),
                "PLANE_COLLAPSE_MULTIPLANE must select surviving plane by camera view direction");
        assertFalse(cutoutLod.contains("if (planeRank == 0u)"),
                "PLANE_COLLAPSE_MULTIPLANE must not keep a view-blind static planeRank == 0u");

        String blitGeneral = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/blit_general.slang"),
                StandardCharsets.UTF_8);
        assertTrue(blitGeneral.contains("waveBroadcastGeneralQuad(gq);"),
                "blit_general.slang must reuse waveBroadcastGeneralQuad(gq)");
    }
}
