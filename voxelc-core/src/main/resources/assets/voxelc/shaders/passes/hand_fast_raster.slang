module hand_fast_raster;

import common.config;
import common.v2_types;
import common.packing;
import common.quad_math;
import common.quad_setup_common;
import common.material_eval;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Dedicated First-Person Hand fast-path Pass B (dynamicQuadCount <= 256, shaded modes):
// Indirect (activeTiles, 16, 1) x [8x8] threads (1 pixel/thread, 0 B LDS, 0 barriers),
// register-resident opaque/cutout depth + 4-layer translucent K-buffer with front-to-back
// early-out Porter-Duff compositing and early alpha-reject before lightmap sampling.

struct HandFastRasterPushConstants
{
    uint dynamicQuadCount;
    uint dynamicQuadOffset;
};

[[vk::push_constant]] ConstantBuffer<HandFastRasterPushConstants> pc;

[[vk::binding(0, 1)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(2, 1)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(3, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(4, 1)]] RWTexture2D<float> uOutDepth;

bool isHandQuadInFront(uint a, uint b)
{
    return (b == EMPTY_PRIM_ID) || (a != EMPTY_PRIM_ID && a > b);
}

// Register-resident 4-slot K-buffer (zero local memory indexing).
void insertHandKBuffer(
    inout float4 kDepth,
    inout uint4 kQuadIdx,
    float fragDepth,
    uint qIdx)
{
    if (fragDepth < kDepth.w || (fragDepth == kDepth.w && !isHandQuadInFront(qIdx, kQuadIdx.w)))
    {
        return;
    }
    var insD = fragDepth;
    var insQ = qIdx;

    if (insD > kDepth.x || (insD == kDepth.x && isHandQuadInFront(insQ, kQuadIdx.x)))
    {
        let td = kDepth.x; let tq = kQuadIdx.x;
        kDepth.x = insD;   kQuadIdx.x = insQ;
        insD = td;         insQ = tq;
    }
    if (insD > kDepth.y || (insD == kDepth.y && isHandQuadInFront(insQ, kQuadIdx.y)))
    {
        let td = kDepth.y; let tq = kQuadIdx.y;
        kDepth.y = insD;   kQuadIdx.y = insQ;
        insD = td;         insQ = tq;
    }
    if (insD > kDepth.z || (insD == kDepth.z && isHandQuadInFront(insQ, kQuadIdx.z)))
    {
        let td = kDepth.z; let tq = kQuadIdx.z;
        kDepth.z = insD;   kQuadIdx.z = insQ;
        insD = td;         insQ = tq;
    }
    if (insD > kDepth.w || (insD == kDepth.w && isHandQuadInFront(insQ, kQuadIdx.w)))
    {
        kDepth.w = insD;   kQuadIdx.w = insQ;
    }
}

bool testHandCutoutAlpha(RasterQuad rq, float2 pixelCenter)
{
    let gq = uDynamicGeneralQuads[unpackPayloadDynamicIndex(rq.primId)];
    float2 duvDx;
    float2 duvDy;
    let quadUv = solveScreenToPlaneUv(rq.invH_row0, rq.invH_row1, rq.invH_row2, pixelCenter, duvDx, duvDy);

    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV,
        quadUv, duvDx, duvDy, texUv, dtexDx, dtexDy, true);
    let texSlot = getGeneralTextureSlot(gq);
    let cutoffMode = getGeneralAlphaCutoffMode(gq);
    let threshold = (cutoffMode == ALPHA_CUTOFF_0_1) ? 0.1 : 0.5;
    let alpha = sampleTierBColorGrad(texSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy, false).a;
    return alpha >= threshold;
}

float4 shadeHandQuad(uint qIdx, float2 pixelCenter, bool isOpaqueSlot)
{
    let rq = uRasterQuads[qIdx];
    let gq = uDynamicGeneralQuads[unpackPayloadDynamicIndex(rq.primId)];

    float2 duvDx;
    float2 duvDy;
    let uv = solveScreenToPlaneUv(rq.invH_row0, rq.invH_row1, rq.invH_row2, pixelCenter, duvDx, duvDy);
    return shadeDynamicHandQuadPixel(
        gq,
        uv,
        duvDx,
        duvDy,
        isOpaqueSlot,
        EngineFrameShadingEnv(),
        BindlessAlbedoSampler<DynamicTierBMode>(getGeneralTextureSlot(gq)));
}

[shader("compute")]
[numthreads(8, 8, 1)]
void handFastRasterMain(uint3 wgid : SV_GroupID, uint3 gtid : SV_GroupThreadID)
{
    let viewportAndTiles = uFrame[0].viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let numTilesX = viewportAndTiles.z;
    let maxWorkItems = uint(max(uFrame[0].timingAndClip.w, 1.0));
    if (wgid.x >= maxWorkItems)
    {
        return;
    }
    let wordsPerTile = max((pc.dynamicQuadCount + 31u) >> 5u, 1u);

    let tileId = uActiveTileWorkList[wgid.x].tileId;
    let tileOriginX = (tileId % numTilesX) * kTileW;
    let tileOriginY = (tileId / numTilesX) * kTileH;
    let px = tileOriginX + (wgid.y & 3u) * 8u + gtid.x;
    let py = tileOriginY + (wgid.y >> 2u) * 8u + gtid.y;
    let inBounds = (px < width && py < height);
    let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);

    var bestOpaqueDepth = 0.0;
    var bestOpaqueQuadIdx = EMPTY_PRIM_ID;
    var kDepth = float4(0.0, 0.0, 0.0, 0.0);
    var kQuadIdx = uint4(EMPTY_PRIM_ID, EMPTY_PRIM_ID, EMPTY_PRIM_ID, EMPTY_PRIM_ID);

    let maskBase = tileId * wordsPerTile;
    for (uint w = 0u; w < wordsPerTile; ++w)
    {
        var mask = uTileQuadIndices[maskBase + w];
        while (mask != 0u)
        {
            let bit = firstbitlow(mask);
            mask &= (mask - 1u);
            let qIdx = (w << 5u) + bit;
            let rq = uRasterQuads[qIdx];

            let hit = inBounds && testFiveEdges(rq, p);
            if (!WaveActiveAnyTrue(hit))
            {
                continue;
            }

            let layer = getRasterRenderLayer(rq);
            let fragDepth = hit ? clamp(dot(rq.depthPlane, p), 0.0, 1.0) : 0.0;

            if (layer == RENDER_LAYER_OPAQUE)
            {
                if (hit && (fragDepth > bestOpaqueDepth
                    || (fragDepth == bestOpaqueDepth && (bestOpaqueQuadIdx == EMPTY_PRIM_ID || qIdx > bestOpaqueQuadIdx))))
                {
                    bestOpaqueDepth = fragDepth;
                    bestOpaqueQuadIdx = qIdx;
                }
            }
            else if (layer == RENDER_LAYER_CUTOUT)
            {
                let cand = hit && (fragDepth > bestOpaqueDepth
                    || (fragDepth == bestOpaqueDepth && (bestOpaqueQuadIdx == EMPTY_PRIM_ID || qIdx > bestOpaqueQuadIdx)));
                if (WaveActiveAnyTrue(cand) && cand && testHandCutoutAlpha(rq, p.xy))
                {
                    bestOpaqueDepth = fragDepth;
                    bestOpaqueQuadIdx = qIdx;
                }
            }
            else
            {
                if (hit && fragDepth >= bestOpaqueDepth)
                {
                    insertHandKBuffer(kDepth, kQuadIdx, fragDepth, qIdx);
                }
            }
        }
    }

    let hasOpaque = (bestOpaqueQuadIdx != EMPTY_PRIM_ID);
    let hasTrans = (kQuadIdx.x != EMPTY_PRIM_ID);
    if (!WaveActiveAnyTrue(hasOpaque || hasTrans))
    {
        return;
    }
    if (!hasOpaque && !hasTrans)
    {
        return;
    }

    // Unified front-to-back shading loop (single instantiation of shadeDynamicHandQuadPixel).
    var accum = float4(0.0, 0.0, 0.0, 0.0);
    var frontDepth = bestOpaqueDepth;
    let startSlot = hasTrans ? 0 : 4;
    for (int s = startSlot; s < 5; ++s)
    {
        let isOpaqueSlot = (s == 4);
        uint qIdx = bestOpaqueQuadIdx;
        float qDepth = bestOpaqueDepth;
        if (!isOpaqueSlot)
        {
            qIdx = (s == 0) ? kQuadIdx.x : ((s == 1) ? kQuadIdx.y : ((s == 2) ? kQuadIdx.z : kQuadIdx.w));
            qDepth = (s == 0) ? kDepth.x : ((s == 1) ? kDepth.y : ((s == 2) ? kDepth.z : kDepth.w));
            if (qIdx == EMPTY_PRIM_ID || qDepth < bestOpaqueDepth)
            {
                continue;
            }
        }
        else if (!hasOpaque)
        {
            break;
        }

        let src = shadeHandQuad(qIdx, p.xy, isOpaqueSlot);
        if (isOpaqueSlot)
        {
            let remain = 1.0 - accum.a;
            accum.rgb += remain * src.rgb;
            accum.a = 1.0;
            break;
        }

        if (src.a > 0.0)
        {
            let remain = 1.0 - accum.a;
            accum.rgb += remain * (src.rgb * src.a);
            accum.a += remain * src.a;
            if (src.a >= 0.5)
            {
                frontDepth = max(frontDepth, qDepth);
            }
            if (accum.a >= 0.996)
            {
                break;
            }
        }
    }

    if (accum.a > 0.0)
    {
        uOutColor[uint2(px, py)] = accum;
        uOutDepth[uint2(px, py)] = frontDepth;
    }
}
