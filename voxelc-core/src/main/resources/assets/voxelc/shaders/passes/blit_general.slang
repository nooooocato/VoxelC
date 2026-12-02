module blit_general;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.shading_common;

// Pass 4b: Shaded blit for Stream 1 (static general) & Stream 2 (dynamic general)
// using bindless set=1 and shared shadeGeneralQuadPixel (Spec 3.4, 4.4, 5.1 #4).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(3, 0)]] VisBufferRO uVisBuffer;
[[vk::binding(4, 0)]] StructuredBuffer<uint> uLightGridWords;
[[vk::binding(5, 0)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(6, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(7, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(8, 0)]] Sampler2D<float4> uBlockAtlas;
[[vk::binding(9, 0)]] Sampler2D<float4> uLightmap;
[[vk::binding(10, 0)]] RWTexture2D<float4> uOutColor;
[[vk::binding(11, 0)]] RWTexture2D<float> uOutDepth;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void blitGeneralMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let inBounds = (tid.x < width && tid.y < height);

    var isGeneralPixel = false;
    uint64_t packed = 0ULL;
    uint primId = 0u;
    if (inBounds)
    {
        let tileIdx = (tid.y >> kTileHShift) * frame.viewportAndTiles.z + (tid.x >> kTileWShift);
        if (hasTileGeneralFlag(uTileTotalCounts[tileIdx]))
        {
            packed = readVisPixel(uVisBuffer, tid.xy, width);
            if (!isSkyVis(packed))
            {
                primId = unpackVisPrimId(packed);
                let streamType = unpackPrimStreamType(primId);
                isGeneralPixel = (streamType == PRIM_STREAM_STATIC_GENERAL || streamType == PRIM_STREAM_DYNAMIC_GENERAL);
            }
        }
    }

    if (!WaveActiveAnyTrue(isGeneralPixel))
    {
        return;
    }
    if (!isGeneralPixel)
    {
        return;
    }

    let viewportSize = float2(float(width), float(height));
    GeneralQuad gq;
    bool isDynamic;
    float3 originCamRel;
    uint lightGridSlot;
    float3 invH0;
    float3 invH1;
    float3 invH2;

    if (WaveActiveAllEqual(primId))
    {
        if (WaveIsFirstLane())
        {
            gq = resolveGeneralQuadAndInvH(
                primId, frame, uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
                viewportSize,
                isDynamic, originCamRel, lightGridSlot, invH0, invH1, invH2);
        }
        gq.origin = WaveReadLaneFirst(gq.origin);
        gq.packedMeta = WaveReadLaneFirst(gq.packedMeta);
        gq.edgeU = WaveReadLaneFirst(gq.edgeU);
        gq.packedColor = WaveReadLaneFirst(gq.packedColor);
        gq.edgeV = WaveReadLaneFirst(gq.edgeV);
        gq.packedLight = WaveReadLaneFirst(gq.packedLight);
        gq.uvOrigin = WaveReadLaneFirst(gq.uvOrigin);
        gq.uvAxisU = WaveReadLaneFirst(gq.uvAxisU);
        gq.uvAxisV = WaveReadLaneFirst(gq.uvAxisV);
        gq.materialId = WaveReadLaneFirst(gq.materialId);
        gq.animAndFlags = WaveReadLaneFirst(gq.animAndFlags);
        isDynamic = WaveReadLaneFirst(isDynamic ? 1u : 0u) != 0u;
        originCamRel = WaveReadLaneFirst(originCamRel);
        lightGridSlot = WaveReadLaneFirst(lightGridSlot);
        invH0 = WaveReadLaneFirst(invH0);
        invH1 = WaveReadLaneFirst(invH1);
        invH2 = WaveReadLaneFirst(invH2);
    }
    else
    {
        gq = resolveGeneralQuadAndInvH(
            primId, frame, uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
            viewportSize,
            isDynamic, originCamRel, lightGridSlot, invH0, invH1, invH2);
    }

    float2 duvDx;
    float2 duvDy;
    let uv = solveScreenToPlaneUv(
        invH0, invH1, invH2, float2(float(tid.x) + 0.5, float(tid.y) + 0.5), duvDx, duvDy);

    let camRelPos = originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let sectionLocalPos = gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let cutoutLodFlags = decodeFrameCutoutOpaquePromoMaxPixels(frame) > 0u
        ? decodeFrameCutoutLodFlags(frame)
        : 0u;
    let texSlot = getGeneralTextureSlot(gq);
    let shaded = texSlot == 0u
        ? shadeGeneralQuadPixel(
            gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
            frame.binAndDebug.y, frame.timingAndClip.x,
            uShading[0], uLightGridWords, uBlockAtlas, uLightmap, cutoutLodFlags)
        : shadeGeneralQuadPixel(
            gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
            frame.binAndDebug.y, frame.timingAndClip.x,
            uShading[0], uLightGridWords, g_Textures[NonUniformResourceIndex(texSlot)], uLightmap, cutoutLodFlags);

    uOutColor[tid.xy] = float4(shaded.rgb, 1.0);
    uOutDepth[tid.xy] = unpackVisRevZ(packed);
}
