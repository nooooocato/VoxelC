package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.testutil.SharedTestShaderCompiler;
import dev.voxelc.testutil.SpirvTestAssertions;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Contract tests verifying that all 9 {@code shaders/common/*.slang} modules and {@code
 * shaders/api/voxelc_api.slang} compile cleanly to SPIR-V 1.5 with exact {@code std430} {@code
 * ArrayStride} layouts under both {@code USE_SHARED_INT64_ATOMICS=1} and {@code
 * USE_SHARED_INT64_ATOMICS=0}.
 */
@Tag("contract")
final class SlangCommonLibraryContractTest {

    private static final String COMMON_PROBE_SOURCE =
            """
            module test_common_probe;

            import common.config;
            import common.v2_types;
            import common.visibility;
            import common.packing;
            import common.light_sampling;
            import common.shading_common;
            import common.quad_setup_common;
            import common.quad_math;
            import common.material_eval;

            [[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
            [[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
            [[vk::binding(2, 0)]] StructuredBuffer<QuadData> uQuads;
            [[vk::binding(4, 0)]] StructuredBuffer<TileWorkItem> uWorkItems;
            [[vk::binding(5, 0)]] StructuredBuffer<MaterialVariant> uVariants;
            [[vk::binding(6, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
            [[vk::binding(7, 0)]] StructuredBuffer<DynamicAnimFrame> uAnimFrames;
            [[vk::binding(8, 0)]] StructuredBuffer<SectionMeta> uSections;
            [[vk::binding(9, 0)]] StructuredBuffer<MacroMaskHeader> uMacroHeaders;
            [[vk::binding(20, 0)]] StructuredBuffer<uint> uMacroWords;
            [[vk::binding(10, 0)]] StructuredBuffer<GeneralQuad> uGeneralQuads;
            [[vk::binding(11, 0)]] StructuredBuffer<RasterQuad> uRasterQuads;
            [[vk::binding(12, 0)]] StructuredBuffer<uint> uLightGrid;
            [[vk::binding(13, 0)]] RWStructuredBuffer<uint64_t> uVisBuffer;
            [[vk::binding(14, 0)]] RWStructuredBuffer<uint> uTileTotals;
            [[vk::binding(15, 0)]] RWStructuredBuffer<uint> uDiagCounters;
            [[vk::binding(16, 0)]] RWStructuredBuffer<float4> uOut;
            [[vk::binding(17, 0)]] Sampler2D<float4> uAtlas;
            [[vk::binding(18, 0)]] Sampler2D<float4> uLightmap;
            [[vk::binding(19, 0)]] Sampler2D<float> uHiZ;

            #if USE_SHARED_INT64_ATOMICS
            groupshared uint64_t g_TileVis[64];
            #else
            groupshared uint g_TileDepth[64];
            groupshared uint g_TilePrimId[64];
            #endif

            [shader("compute")]
            [numthreads(64, 1, 1)]
            void probeMain(uint3 tid : SV_DispatchThreadID, uint gtid : SV_GroupIndex)
            {
                let idx = tid.x;
                let frame = uFrame[0];
                let shading = uShading[0];
                let q = uQuads[idx];
                let work = uWorkItems[idx];
                let variant = uVariants[idx];
                let mat = uMaterials[idx];
                let anim = uAnimFrames[idx];
                let sec = uSections[idx];
                let gq = uGeneralQuads[idx];
                var rq = uRasterQuads[idx];

                let dir = unpackQuadDir(q);
                let basis = buildPlaneBasis(dir);
                let col0 = extractColumn(frame.camRelViewProj, 0);
                let inFrustum = intersectsFrustumAabb(frame.frustumPlanes, float3(0.0), float3(16.0));
                let front = isAxialFrontFacing(dir, basis.originOffset, frame.timingAndClip.z);
                let occluded = isSectionOccludedByHiZ(
                    uHiZ, frame.camRelViewProj, frame.hiZParams, float3(0.0), float3(16.0), frame.timingAndClip.y);

                let payload40 = packStaticPayload40(PRIM_STREAM_STATIC_VOXEL, 0u, idx);
                let visPacked = packVis64(0.75, payload40);

            #if USE_SHARED_INT64_ATOMICS
                g_TileVis[gtid] = EMPTY_VIS_ENTRY;
                GroupMemoryBarrierWithGroupSync();
                uint64_t prevShared = 0ULL;
                InterlockedMax(g_TileVis[gtid], visPacked, prevShared);
                let mergedVis = g_TileVis[gtid];
            #else
                g_TileDepth[gtid] = 0u;
                g_TilePrimId[gtid] = EMPTY_PRIM_ID;
                GroupMemoryBarrierWithGroupSync();
                g_TileDepth[gtid] = uint(visPacked >> 32ULL);
                g_TilePrimId[gtid] = unpackVisPayloadLo32(visPacked);
                let mergedVis = (uint64_t(g_TileDepth[gtid]) << 32ULL) | uint64_t(g_TilePrimId[gtid]);
            #endif

                let setup = setupClipQuad(
                    gq.origin, gq.edgeU, gq.edgeV,
                    frame.camRelViewProj, frame.viewportAndTiles.xy, frame.timingAndClip.y,
                    isGeneralDoubleSided(gq), isGeneralTriangle(gq),
                    payload40, getGeneralRenderLayer(gq), getGeneralMaterialId(gq));
                if (setup.valid)
                {
                    var localRq = setup.rq;
                    applyDepthBiasTier(localRq, getGeneralDepthBiasTier(gq));
                    if (setup.pixelArea <= decodeMicroMaxPixels(frame))
                    {
                        rasterizeMicroQuadOpaque(localRq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotals);
                    }
                    else if (setup.pixelArea <= decodeMicroCutoutMaxPixels(frame))
                    {
                        let maskId = getCutoutMaskId(gq, uMaterials);
                        rasterizeMicroQuadCutout(
                            localRq, setup.pixelRect, frame.viewportAndTiles,
                            gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, 0.5,
                            uMacroHeaders, uMacroWords, uAtlas, uVisBuffer, uTileTotals, uDiagCounters);
                    }
                }

                float2 duvDx;
                float2 duvDy;
                let planeUv = solveScreenToPlaneUv(
                    rq.invH_row0, rq.invH_row1, rq.invH_row2, float2(0.5, 0.5), duvDx, duvDy);

                float2 d4Uv;
                float2 d4Dx;
                float2 d4Dy;
                applyD4UvAndDerivs(planeUv, duvDx, duvDy, variant.uvTransform, d4Uv, d4Dx, d4Dy);

                float2 animA;
                float2 animB;
                float animBlend;
                evalAnimFrameUvs(anim, d4Uv, animA, animB, animBlend);

                let vIdx = selectVariantIndex(mat.variantOffset, mat.variantCount, sec.sectionCoord);
                let aoShade = evalBilinearCornerAo(unpackQuadCornerAoBits(q), d4Uv);
                let octN = decodeOct16Normal(encodeOct16Normal(basis.normal));
                let shaded = shadeGeneralQuadPixel(
                    gq, d4Uv, d4Dx, d4Dy, float3(1.0, 2.0, 3.0), float3(1.0, 1.0, 1.0),
                    sec.lightGridSlot, false, frame.binAndDebug.y, frame.timingAndClip.x,
                    shading, uLightGrid, uAtlas, uLightmap);

                let tone = acesFilmicToneMap(shaded.rgb * aoShade + hashMaterialColor(vIdx) * 0.01);
                let misc = float(isSplitTileWorkItem(work)) + float(inFrustum) + float(front)
                         + float(occluded) + dot(octN, float3(1.0)) + col0.x + animA.x + animB.x
                         + animBlend + float(isSkyVis(mergedVis));
                uOut[idx] = float4(tone + misc * 1e-6, shaded.a);
            }
            """;

    private static final String API_PROBE_SOURCE =
            """
            module test_api_probe;

            import api.voxelc_api;

            [[vk::binding(0, 1)]] VisBufferRO g_PassVisBuffer;
            [[vk::binding(0, 3)]] RWTexture2D<float4> g_SceneColor;
            [[vk::binding(1, 3)]] RWTexture2D<float> g_SceneDepth;

            [shader("compute")]
            [numthreads(8, 8, 1)]
            void apiProbeMain(uint3 tid : SV_DispatchThreadID)
            {
                let px = tid.xy;
                VisPayload payload = voxelcReadVisPayload(g_PassVisBuffer, px);
                if (voxelcIsSkyPayload(payload))
                {
                    g_SceneColor[px] = float4(0.0, 0.0, 0.0, 1.0);
                    g_SceneDepth[px] = 0.0;
                    return;
                }
                let depth = voxelcReadVisDepth(g_PassVisBuffer, px);
                let atlas = voxelcSampleBlockAtlas(float2(0.5, 0.5), 0.0);
                let lm = voxelcSampleLightmap(float2(15.0, 15.0));
                g_SceneColor[px] = float4(atlas.rgb * lm.rgb, 1.0);
                g_SceneDepth[px] = depth;
            }
            """;

    private static ShaderCompilerBackend compiler;

    @BeforeAll
    static void setUpCompiler() {
        compiler = SharedTestShaderCompiler.backend();
    }

    @AfterAll
    static void tearDownCompiler() {
        if (compiler != null) {
            compiler.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1"})
    void compilesCommonProbeAndVerifiesExactStd430ArrayStrides(String useSharedInt64Atomics) {
        ShaderCompileOptions options =
                ShaderCompileOptions.spirv15(
                        Map.of(
                                "USE_SHARED_INT64_ATOMICS", useSharedInt64Atomics,
                                "RASTER_BATCH_SIZE", "8",
                                "TRANSLUCENT_BATCH_SIZE", "4",
                                "HEAVY_TILE_CHUNK_QUADS", "256"));

        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.inline(
                                "test_common_probe",
                                COMMON_PROBE_SOURCE,
                                "probeMain",
                                ShaderStage.COMPUTE,
                                options));

        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);

        // Spec 7 & 2.x + FR-1/FR-3 exact std430 ArrayStride contract:
        // 8 (QuadData), 16 (TileWorkItem), 24 (MaterialVariant),
        // 32 (MaterialEntry, DynamicAnimFrame),
        // 64 (SectionMeta, CutoutAlphaMask, RasterQuad),
        // 80 (GeneralQuad, ShadingUniforms), 336 (FrameUniforms; 272 + 64B prevCamRelViewProj).
        SpirvTestAssertions.assertContainsArrayStrides(spirv, 8, 16, 24, 32, 64, 80, 336);

        SpirvTestAssertions.assertStructArrayStride(spirv, "QuadData", 8);
        SpirvTestAssertions.assertStructArrayStride(spirv, "TileWorkItem", 16);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MaterialVariant", 24);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MaterialEntry", 32);
        SpirvTestAssertions.assertStructArrayStride(spirv, "DynamicAnimFrame", 32);
        SpirvTestAssertions.assertStructArrayStride(spirv, "SectionMeta", 64);
        SpirvTestAssertions.assertStructArrayStride(spirv, "MacroMaskHeader", 16);
        SpirvTestAssertions.assertStructArrayStride(spirv, "GeneralQuad", 80);
        SpirvTestAssertions.assertStructArrayStride(spirv, "ShadingUniforms", 80);
        SpirvTestAssertions.assertStructArrayStride(spirv, "RasterQuad", 64);
        SpirvTestAssertions.assertStructArrayStride(spirv, "FrameUniforms", 336);
    }

    @Test
    void compilesPublicVoxelcApiSdkModuleToSpirv15() {
        CompiledArtifact compiled =
                compiler.compile(
                        CompileRequest.inline(
                                "test_api_probe",
                                API_PROBE_SOURCE,
                                "apiProbeMain",
                                ShaderStage.COMPUTE,
                                ShaderCompileOptions.spirv15()));

        byte[] spirv = compiled.bytecode();
        SpirvTestAssertions.assertValidSpirv(spirv);
        SpirvTestAssertions.assertSpirvVersionAtLeast(spirv, 1, 5);
        SpirvTestAssertions.assertUniformBlockSize(spirv, "FrameUniforms", 336);
    }

    @Test
    void reportsBuildTagAndThrowsOnInvalidSlangSource() {
        assertFalse(compiler.compilerVersionTag().isBlank());

        ShaderCompilationException ex =
                assertThrows(
                        ShaderCompilationException.class,
                        () ->
                                compiler.compile(
                                        CompileRequest.inline(
                                                "broken_probe",
                                                "module broken_probe; [shader(\"compute\")] void main() { syntax error here; }",
                                                "main",
                                                ShaderStage.COMPUTE,
                                                ShaderCompileOptions.spirv15())));
        assertTrue(ex.getMessage().contains("broken_probe"));
    }
}
