module quad_setup_dynamic;

import common.config;
import common.v2_types;
import common.quad_setup_common;

// Pass 1b: Stream 2 dynamic entities, block entities, hand, particles setup
// with depthBiasTier scaling and Nanite micro-quad direct scatter (Spec 3.4 & 4.4).

struct DynamicSetupPushConstants
{
    uint dynamicQuadCount;
};

[[vk::push_constant]] ConstantBuffer<DynamicSetupPushConstants> pc;

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(2, 0)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(3, 0)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(4, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(7, 0)]] RWStructuredBuffer<uint64_t> uVisBuffer;
[[vk::binding(8, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(9, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(10, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(11, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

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
    let gq = uDynamicGeneralQuads[idx];
    let renderLayer = getGeneralRenderLayer(gq);
    let primId = packDynamicPrimId(idx);

    var setup = setupClipQuad(
        gq.origin,
        gq.edgeU,
        gq.edgeV,
        frame.camRelViewProj,
        frame.viewportAndTiles.xy,
        frame.timingAndClip.y,
        isGeneralDoubleSided(gq),
        isGeneralTriangle(gq),
        primId,
        renderLayer,
        gq.materialId);

    if (!setup.valid)
    {
        return;
    }

    applyDepthBiasTier(setup.rq, getGeneralDepthBiasTier(gq));

    if (renderLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, kMicroMaxPixels))
    {
        rasterizeMicroQuadOpaque(
            setup.rq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        uint prevMicro = 0u;
        InterlockedAdd(uDiagCounters[DIAG_MICRO_RASTERIZED_QUADS], 1u, prevMicro);
        return;
    }

    if (renderLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, kMicroCutoutMaxPixels))
    {
        let maskId = getCutoutMaskId(gq, uMaterials);
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let cutoff = cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : (cutoffMode == ALPHA_CUTOFF_NONE ? 0.0 : 0.5);
        let texSlot = getGeneralTextureSlot(gq);
        if (texSlot == 0u)
        {
            rasterizeMicroQuadCutout(
                setup.rq, setup.pixelRect, frame.viewportAndTiles,
                gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
                uCutoutAlphaMasks, uBlockAtlas, uVisBuffer, uTileTotalCounts, uDiagCounters);
        }
        else
        {
            rasterizeMicroQuadCutout(
                setup.rq, setup.pixelRect, frame.viewportAndTiles,
                gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
                uCutoutAlphaMasks, g_Textures[NonUniformResourceIndex(texSlot)],
                uVisBuffer, uTileTotalCounts, uDiagCounters);
        }
        uint prevMicro = 0u;
        InterlockedAdd(uDiagCounters[DIAG_MICRO_RASTERIZED_QUADS], 1u, prevMicro);
        return;
    }

    let binLayer = renderLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
    emitQuadToBin(
        frame, setup.rq, setup.pixelRect, binLayer,
        uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
}
