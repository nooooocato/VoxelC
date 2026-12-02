package dev.voxelc.core.shader;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.testutil.SpirvTestAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contract tests for Physical Cutout LOD Slang decoders, wave-aggregated cutout mask diagnostics,
 * early distance culling, small-area opaque promotion, and alpha-hole RGB fallback.
 */
final class PhysicalCutoutLodShaderContractTest {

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
    void v2TypesAndQuadSetupCommonExposeCutoutLodDecodersAndWaveAggregatedMaskHits() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public uint getGeneralCutoutLodTag(GeneralQuad q)"),
                "v2_types.slang must expose getGeneralCutoutLodTag(GeneralQuad)");
        assertTrue(v2Types.contains("CUTOUT_LOD_SHELL_0"),
                "v2_types.slang must define CUTOUT_LOD_* constants");
        assertTrue(v2Types.contains("decodeFrameCutoutLodShell1Dist(FrameUniforms frame)"),
                "v2_types.slang must expose canonical tuningParams.z shell1 distance decoder");
        assertTrue(v2Types.contains("decodeFrameCutoutLodClutterDist(FrameUniforms frame)"),
                "v2_types.slang must expose canonical tuningParams.z clutter distance decoder");
        assertTrue(v2Types.contains("decodeFrameCutoutOpaquePromoMaxPixels(FrameUniforms frame)"),
                "v2_types.slang must expose canonical tuningParams.w opaque promotion threshold decoder");
        assertTrue(v2Types.contains("decodeFrameCutoutOverlayCullMaxPixels(FrameUniforms frame)"),
                "v2_types.slang must expose canonical tuningParams.w overlay cull threshold decoder");

        String common = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/quad_setup_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(common.contains("WaveActiveSum(maskHits)"),
                "rasterizeMicroQuadCutout must aggregate DIAG_CUTOUT_MASK_HITS with WaveActiveSum");
        assertTrue(common.contains("isCutoutMaskMip0("),
                "rasterizeMicroQuadCutout must use shared isCutoutMaskMip0 helper from material_eval.slang");

        String materialEval = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/material_eval.slang"),
                StandardCharsets.UTF_8);
        assertTrue(materialEval.contains("public bool isCutoutMaskMip0("),
                "material_eval.slang must expose shared isCutoutMaskMip0 helper");

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "GeneralQuad", 80);
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "FrameUniforms", 272);
    }

    @Test
    void quadSetupAppliesEarlyDistanceCullingOpaquePromotionAndOverlayCulling() throws IOException {
        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("evalCutoutLodPreClip(")
                        && cutoutLod.contains("evalCutoutLodPostClip("),
                "cutout_lod.slang must expose unified evalCutoutLodPreClip and evalCutoutLodPostClip");
        assertTrue(cutoutLod.contains("kCutoutLodShell1CullBias")
                        && cutoutLod.contains("max(activeCount, p2)"),
                "resolveActiveGeneralQuadCount must use exact Shell 1 bias and monotonic max bounds");
        assertTrue(cutoutLod.contains("evalCoherentBlockCoord(")
                        && cutoutLod.contains("pixelArea <= promoMaxPx"),
                "cutout_lod.slang must support block-coherent and pixelArea-responsive Shell 0 promotion");
        assertTrue(cutoutLod.contains("isCrossQuad") && cutoutLod.contains("keepPlaneBit"),
                "CUTOUT_LOD_CLUTTER must implement 2-stage cross-to-card and extended thinning LOD");
        assertTrue(cutoutLod.contains("decodeFrameCutoutLodFlags(frame)")
                        && cutoutLod.contains("decodeFrameCutoutLodClutterDist(frame)"),
                "cutout_lod.slang must use canonical v2_types tuningParams.zw decoders");

        String quadSetup = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/quad_setup.slang"),
                StandardCharsets.UTF_8);
        assertTrue(quadSetup.contains("StructuredBuffer<LodProfileGpu> uLodProfiles"),
                "quad_setup.slang must bind StructuredBuffer<LodProfileGpu> uLodProfiles");
        int earlyCullIdx = quadSetup.indexOf("evalLodProfilePreClip(");
        int stream1PreSetupIdx = quadSetup.indexOf("preSetupClipQuad(", quadSetup.indexOf("processStream1Quad("));
        assertTrue(earlyCullIdx >= 0 && stream1PreSetupIdx >= 0 && earlyCullIdx < stream1PreSetupIdx,
                "Early Micro-LOD pre-clip evaluation must run BEFORE preSetupClipQuad in processStream1Quad");
        assertTrue(quadSetup.contains("evalLodProfilePostClip("),
                "quad_setup.slang must invoke evalLodProfilePostClip after finalizeClipQuad");
        assertTrue(quadSetup.contains("resolveActiveGeneralQuadCount("),
                "quad_setup must truncate culled Stream 1 suffixes using resolveActiveGeneralQuadCount");

        String debugBlit = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/passes/debug_blit.slang"),
                StandardCharsets.UTF_8);
        assertTrue(debugBlit.contains("evalVineLodStretch("),
                "debug_blit must apply evalVineLodStretch so wireframe reflects stretched vine quads");

        CompiledArtifact debugSpirv = compiler.compile(CompileRequest.classpath(
                "passes/debug_blit", "debugBlitMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(debugSpirv.bytecode());

        CompiledArtifact larrabeeSpirv = compiler.compile(CompileRequest.classpath(
                "passes/raster_larrabee", "rasterLarrabeeMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(larrabeeSpirv.bytecode());

        CompiledArtifact setupSpirv = compiler.compile(CompileRequest.classpath(
                "passes/quad_setup", "quadSetupMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(setupSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(setupSpirv.bytecode(), "SectionMeta", 48);
    }

    @Test
    void shadingCommonAppliesAlphaHoleRgbFallbackForPromotedShell0Quads() throws IOException {
        String shadingCommon = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/shading_common.slang"),
                StandardCharsets.UTF_8);
        assertTrue(shadingCommon.contains("sampleCutoutShellHoleFallbackRgb("),
                "shading_common.slang must implement sampleCutoutShellHoleFallbackRgb helper");
        assertTrue(shadingCommon.contains("holeFallbackEnabled")
                        && shadingCommon.contains("CUTOUT_LOD_SHELL_0")
                        && shadingCommon.contains("texSample.a < 0.5"),
                "shadeGeneralQuadPixel must gate hole RGB fallback on cutoutLodFlags and texSample.a < 0.5");

        CompiledArtifact blitSpirv = compiler.compile(CompileRequest.classpath(
                "passes/blit_general", "blitGeneralMain", ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(blitSpirv.bytecode());
    }

    @Test
    void v2TypesAndCutoutLodSupport16ProfileGpuTable3AxisChainsCropGridAndStainedGlass() throws IOException {
        String v2Types = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                StandardCharsets.UTF_8);
        assertTrue(v2Types.contains("public struct LodProfileGpu"),
                "v2_types.slang must define 32-byte LodProfileGpu struct");
        assertTrue(v2Types.contains("public uint getGeneralLodProfileId(GeneralQuad q)"),
                "v2_types.slang must expose 4-bit getGeneralLodProfileId");
        assertTrue(v2Types.contains("LOD_PROFILE_CROP_GRID")
                        && v2Types.contains("LOD_PROFILE_STAINED_GLASS_OUTER")
                        && v2Types.contains("LOD_PROFILE_CROSS_CHAIN_1D")
                        && v2Types.contains("LOD_PROFILE_FLUID_WATER")
                        && v2Types.contains("LOD_PROFILE_EMISSIVE_MULTIPLANE")
                        && v2Types.contains("PLANE_COLLAPSE_MULTIPLANE")
                        && v2Types.contains("CHAIN_AXIS_Z"),
                "v2_types.slang must define V2 profile IDs (0..14), multiplane collapse, and X/Y/Z chain axis constants");

        String cutoutLod = Files.readString(
                Path.of("src/main/resources/assets/voxelc/shaders/common/cutout_lod.slang"),
                StandardCharsets.UTF_8);
        assertTrue(cutoutLod.contains("evalChain1dLodStretch("),
                "cutout_lod.slang must generalize vine stretch into 3-axis evalChain1dLodStretch");
        assertTrue(cutoutLod.contains("evalCropGridCollapse("),
                "cutout_lod.slang must implement 4->2->1->0 evalCropGridCollapse");
        assertTrue(cutoutLod.contains("evalEmissiveMultiPlaneCollapse("),
                "cutout_lod.slang must implement fire N->2->1 evalEmissiveMultiPlaneCollapse");
        assertTrue(cutoutLod.contains("evalLodProfilePreClip(")
                        && cutoutLod.contains("evalLodProfilePostClip("),
                "cutout_lod.slang must expose data-driven LodProfileGpu pre/post-clip evaluators");
        assertTrue(cutoutLod.contains("LOD_PROFILE_STAINED_GLASS_OUTER")
                        && cutoutLod.contains("RENDER_LAYER_TRANSLUCENT"),
                "cutout_lod.slang must support Bin 1 -> Bin 0 solidification for stained_glass_outer");

        String probeSource = """
                module test_lod_profile_probe;
                import common.v2_types;
                import common.cutout_lod;

                [[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
                [[vk::binding(1, 0)]] StructuredBuffer<LodProfileGpu> uProfiles;
                [[vk::binding(2, 0)]] StructuredBuffer<GeneralQuad> uQuads;
                [[vk::binding(3, 0)]] RWStructuredBuffer<uint> uOut;

                [shader("compute")]
                [numthreads(1, 1, 1)]
                void probeMain(uint3 tid : SV_DispatchThreadID)
                {
                    let gq = uQuads[tid.x];
                    let pid = getGeneralLodProfileId(gq);
                    let prof = uProfiles[pid];
                    var orig = gq.origin;
                    var eu = gq.edgeU;
                    var ev = gq.edgeV;
                    CutoutLodEvalCtx ctx;
                    let keep = evalLodProfilePreClip(
                        uFrame[0], prof, 0u, tid.x, gq, float3(0.0, 0.0, 0.0), orig, eu, ev, ctx);
                    var layer = getGeneralRenderLayer(gq);
                    RasterQuad rq;
                    rq.rasterFlags = layer;
                    let keepPost = keep && evalLodProfilePostClip(
                        uFrame[0], prof, 0u, gq, float3(0.0, 0.0, 0.0), ctx, 2u, layer, rq);
                    uOut[tid.x] = keepPost ? (layer | (pid << 4u)) : 0u;
                }
                """;
        CompiledArtifact probeSpirv = compiler.compile(CompileRequest.inline(
                "test_lod_profile_probe", probeSource, "probeMain",
                ShaderStage.COMPUTE, ShaderCompileOptions.spirv15()));
        SpirvTestAssertions.assertValidSpirv(probeSpirv.bytecode());
        SpirvTestAssertions.assertStructArrayStride(probeSpirv.bytecode(), "LodProfileGpu", 32);
        SpirvTestAssertions.assertStructArrayStride(probeSpirv.bytecode(), "GeneralQuad", 80);
    }
}
