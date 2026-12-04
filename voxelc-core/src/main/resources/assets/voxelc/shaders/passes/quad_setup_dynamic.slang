module quad_setup_dynamic;

import common.config;
import common.v2_types;
import common.visibility;
import common.material_eval;
import common.quad_setup_common;
import common.shading_common;

// Pass 1b: Stream 2 dynamic entities, block entities, hand, particles setup
// with depthBiasTier scaling and Nanite micro-quad direct scatter (Spec 3.4 & 4.4).

struct DynamicSetupPushConstants
{
    uint dynamicQuadCount;
    uint dynamicQuadOffset;
};

[[vk::push_constant]] ConstantBuffer<DynamicSetupPushConstants> pc;

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(2, 0)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(3, 0)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(4, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(7, 0)]] VisBufferRW uVisBuffer;
[[vk::binding(8, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(9, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(10, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(11, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

struct SetupDynamicAlbedoSampler : IGeneralAlbedoSampler
{
    uint texSlot;

    float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return sampleTierBColorGrad(texSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy);
    }

    float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        return sampleTierBColorLevel(texSlot, uBlockAtlas, g_Textures, texUv, level);
    }
}

[shader("compute")]
[numthreads(64, 1, 1)]
void quadSetupDynamicMain(uint3 tid : SV_DispatchThreadID)
{
    let idx = tid.x;
    if (idx >= pc.dynamicQuadCount)
    {
        return;
    }

    let frame = uFrame[0];
    let quadIndex = pc.dynamicQuadOffset + idx;
    let gq = uDynamicGeneralQuads[quadIndex];
    let renderLayer = getGeneralRenderLayer(gq);
    let primId = packDynamicPrimId(quadIndex);

    let pre = preSetupClipQuad(
        gq.origin,
        gq.edgeU,
        gq.edgeV,
        frame.camRelViewProj,
        frame.viewportAndTiles.xy,
        frame.timingAndClip.y,
        isGeneralTriangle(gq));
    var setup = finalizeClipQuadHomography(
        pre,
        frame.viewportAndTiles.xy,
        isGeneralDoubleSided(gq),
        isGeneralTriangle(gq),
        primId,
        renderLayer,
        getGeneralMaterialId(gq));

    if (!setup.valid)
    {
        return;
    }

    applyDepthBiasTierToHomography(setup, getGeneralDepthBiasTier(gq));

    if (renderLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(frame)))
    {
        rasterizeMicroQuadOpaqueHomography(
            setup, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWave(uDiagCounters);
        return;
    }

    if (renderLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(frame)))
    {
        let maskId = getCutoutMaskId(gq, uMaterials);
        let cutoff = alphaCutoffFromMode(getGeneralAlphaCutoffMode(gq));
        let texSlot = getGeneralTextureSlot(gq);
        rasterizeMicroQuadCutoutHomography(
            setup, frame.viewportAndTiles,
            gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
            uCutoutAlphaMasks, SetupDynamicAlbedoSampler(texSlot),
            uVisBuffer, uTileTotalCounts, uDiagCounters);
        addMicroQuadDiagWave(uDiagCounters);
        return;
    }

    let binLayer = renderLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
    emitHomographyQuadToBin(
        frame.binAndDebug.w, frame.viewportAndTiles, frame.hiZParams.x,
        setup, binLayer,
        uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
}
