module quad_setup_dynamic;

import common.config;
import common.v2_types;
import common.visibility;
import common.material_eval;
import common.quad_setup_common;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 1b: Stream 2 dynamic entities, block entities, hand, particles setup
// with depthBiasTier scaling and Nanite micro-quad direct scatter (Spec 3.4 & 4.4).

struct DynamicSetupPushConstants
{
    uint dynamicQuadCount;
    uint dynamicQuadOffset;
};

[[vk::push_constant]] ConstantBuffer<DynamicSetupPushConstants> pc;

[[vk::binding(0, 1)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(4, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(5, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(6, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;

[shader("compute")]
[numthreads(64, 1, 1)]
void quadSetupDynamicMain(uint3 tid : SV_DispatchThreadID)
{
    let idx = tid.x;
    if (idx >= pc.dynamicQuadCount)
    {
        return;
    }

    let frame = uFrame;
    let quadIndex = pc.dynamicQuadOffset + idx;
    let gq = uDynamicGeneralQuads[quadIndex];
    let renderLayer = getGeneralRenderLayer(gq);
    let payload40 = packDynamicPayload40(quadIndex);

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
        payload40,
        renderLayer,
        getGeneralMaterialId(gq));

    if (!setup.valid)
    {
        return;
    }

    if ((frame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) != 0u)
    {
        let roi = decodeFrameTileRoi(frame);
        let roiMinPx = int2(int(roi.x << kTileWShift), int(roi.y << kTileHShift));
        let roiMaxPx = int2(
            min(int(frame.viewportAndTiles.x) - 1, int(((roi.z + 1u) << kTileWShift) - 1u)),
            min(int(frame.viewportAndTiles.y) - 1, int(((roi.w + 1u) << kTileHShift) - 1u)));
        setup.pixelRect.xy = max(setup.pixelRect.xy, roiMinPx);
        setup.pixelRect.zw = min(setup.pixelRect.zw, roiMaxPx);
        if (setup.pixelRect.x > setup.pixelRect.z || setup.pixelRect.y > setup.pixelRect.w)
        {
            return;
        }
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
            uMacroMaskHeaders, uMacroMaskWords, BindlessAlbedoSampler<DynamicTierBMode>(texSlot),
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
