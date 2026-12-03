module raster_translucent;

import common.config;
import common.v2_types;
import common.packing;
import common.quad_math;
import common.quad_setup_common;
import common.shading_common;
import common.debug_shading;

// Pass 5: Deferred-Shading Batched 4-Layer K-Buffer for Bin 1 Translucent (Spec 3.4 & 4.4).
// Splits each 32x32 tile into two 32x16 half-tile passes (512 px) within <= 19 KiB shared mem:
//   g_TileDepth[512] (2K) + g_KDepth[4][512] (8K) + g_KPrimId[4][512] (8K).
// Rasterization performs ZERO texture fetches and ZERO LightGrid sampling;
// back-to-front flush shades at most 4 surviving primIds via shadeGeneralQuadPixel
// and reads g_SceneColor lazily only for pixels with translucent hits.

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(3, 0)]] StructuredBuffer<uint> uTileOffsets;
[[vk::binding(4, 0)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(5, 0)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(6, 0)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(7, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(8, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(9, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(10, 0)]] StructuredBuffer<uint> uLightGridWords;
[[vk::binding(11, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(12, 0)]] Sampler2D<float4> uBlockAtlas;
[[vk::binding(13, 0)]] Sampler2D<float4> g_Lightmap;
[[vk::binding(14, 0)]] Sampler2D<float> uHiZSampler;
[[vk::binding(15, 0)]] RWTexture2D<float> g_SceneDepth;
[[vk::binding(16, 0)]] RWTexture2D<float4> g_SceneColor;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

struct TranslucentAlbedoSampler : IGeneralAlbedoSampler
{
    uint texSlot;

    float4 sampleGrad(float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return sampleGeneralAlbedoGrad(texSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy);
    }

    float4 sampleLevel(float2 texUv, float level)
    {
        return sampleGeneralAlbedoLevel(texSlot, uBlockAtlas, g_Textures, texUv, level);
    }
}

groupshared float g_TileDepth[512];
groupshared float g_KDepth[4][512];
groupshared uint g_KPrimId[4][512];
groupshared uint g_HalfSubblockMinDepth[16];
groupshared RasterQuad g_TransBatch[kTranslucentBatchSize];
groupshared uint g_TransBatchQuadIdx[kTranslucentBatchSize];
groupshared uint g_TransBatchMask[kTranslucentBatchSize];
groupshared uint g_WgPruned;

[ForceInline]
bool testFiveEdgesTransBatch(uint q, float3 p)
{
    return dot(g_TransBatch[q].edges[0].abc, p) >= 0.0
        && dot(g_TransBatch[q].edges[1].abc, p) >= 0.0
        && dot(g_TransBatch[q].edges[2].abc, p) >= 0.0
        && dot(g_TransBatch[q].edges[3].abc, p) >= 0.0
        && dot(g_TransBatch[q].edges[4].abc, p) >= 0.0;
}

[ForceInline]
bool testSubblockEdges8x4TransBatch(uint q, float2 sbOrigin)
{
    [unroll]
    for (int e = 0; e < 5; ++e)
    {
        let eq = g_TransBatch[q].edges[e];
        let rx = (eq.cornerBits & 1u) != 0u ? (sbOrigin.x + 8.0) : sbOrigin.x;
        let ry = (eq.cornerBits & 2u) != 0u ? (sbOrigin.y + 4.0) : sbOrigin.y;
        if (dot(eq.abc, float3(rx, ry, 1.0)) < 0.0)
        {
            return false;
        }
    }
    return true;
}

bool isQuadInFrontOnTie(uint aQuadIdx, uint bQuadIdx)
{
    if (bQuadIdx == EMPTY_PRIM_ID)
    {
        return true;
    }
    if (aQuadIdx == EMPTY_PRIM_ID)
    {
        return false;
    }
    return uRasterQuads[aQuadIdx].primId > uRasterQuads[bQuadIdx].primId;
}

void insertKBufferLayer(uint halfIdx, float fragDepth, uint quadIdx)
{
    // Sorted descending by Reversed-Z (slot 0 = nearest, slot 3 = farthest of top 4).
    // Equal-depth coplanar layers (e.g. banner patterns) tie-break deterministically by primId.
    let backD = g_KDepth[3][halfIdx];
    if (fragDepth < backD || (fragDepth == backD && !isQuadInFrontOnTie(quadIdx, g_KPrimId[3][halfIdx])))
    {
        return;
    }
    var insD = fragDepth;
    var insId = quadIdx;
    [unroll]
    for (int s = 0; s < 4; ++s)
    {
        let curD = g_KDepth[s][halfIdx];
        if (insD > curD || (insD == curD && isQuadInFrontOnTie(insId, g_KPrimId[s][halfIdx])))
        {
            let tmpD = curD;
            let tmpId = g_KPrimId[s][halfIdx];
            g_KDepth[s][halfIdx] = insD;
            g_KPrimId[s][halfIdx] = insId;
            insD = tmpD;
            insId = tmpId;
        }
    }
}

float4 shadeKBufferQuad(
    uint quadIdx,
    float fragDepth,
    float2 pixelCenter,
    out uint primId)
{
    let frame = uFrame[0];
    let rq = uRasterQuads[quadIdx];
    primId = rq.primId;

    bool isDynamic;
    float3 originCamRel;
    uint lightGridSlot;
    let gq = resolveGeneralQuadForPrim(
        primId, frame, uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
        isDynamic, originCamRel, lightGridSlot);

    float2 duvDx;
    float2 duvDy;
    let uv = solveScreenToPlaneUv(rq.invH_row0, rq.invH_row1, rq.invH_row2, pixelCenter, duvDx, duvDy);

    let mode = frame.binAndDebug.y;
    if (mode != DEBUG_MODE_SHADED && mode != DEBUG_MODE_WHITE_AO)
    {
        let uvC = clamp(uv, float2(0.0, 0.0), float2(1.0, 1.0));
        return evalGeneralQuadDebugColor(
            mode, gq, primId, fragDepth, uvC, duvDx, duvDy, isDynamic, true);
    }

    let camRelPos = originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let sectionLocalPos = gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let texSlot = getGeneralTextureSlot(gq);
    let cutoutLodFlags = decodeFrameCutoutLodFlags(frame);
    var shaded = shadeGeneralQuadPixel(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        mode, frame.timingAndClip.x,
        uShading, uLightGridWords, TranslucentAlbedoSampler(texSlot), g_Lightmap, cutoutLodFlags);

    let cutoffMode = getGeneralAlphaCutoffMode(gq);
    if (cutoffMode != ALPHA_CUTOFF_NONE)
    {
        let threshold = cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5;
        if (shaded.a < threshold)
        {
            shaded.a = 0.0;
        }
    }
    return shaded;
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterTranslucentMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let viewportAndTiles = uFrame[0].viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let numTilesX = viewportAndTiles.z;
    let maxIndicesPerBin = uFrame[0].binAndDebug.x;
    let maxWorkItemsPerBin = uint(max(uFrame[0].timingAndClip.w, 1.0));

    let work = uActiveTileWorkList[maxWorkItemsPerBin + wgid.x];
    let tileId = work.tileId;
    let tileOriginX = (tileId % numTilesX) * kTileW;
    let tileOriginY = (tileId / numTilesX) * kTileH;

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    if (kEnableDiagCounters != 0u && gtid == 0u)
    {
        g_WgPruned = 0u;
    }

    var localPruned = 0u;
    let halfPass = (work.flags >> 1u) & 1u;
    let halfOriginY = tileOriginY + halfPass * 16u;
    let isWave32 = ActiveSubgroupMath.isWave32();

    if (!isWave32 && gtid < 16u)
    {
        g_HalfSubblockMinDepth[gtid] = 0xFFFFFFFFu;
    }
    if (!isWave32)
    {
        GroupMemoryBarrierWithGroupSync();
    }

    // 1. Preload SceneDepth in 8x4 subblocks and clear 4-layer K-buffer (zero shared atomics on Wave32).
    for (uint sbLocal = 0u; sbLocal < 4u; ++sbLocal)
    {
        let sb = sbLocal * 4u + warpId;
        let lx = (sb & 3u) * 8u + (laneId & 7u);
        let ly = (sb >> 2u) * 4u + (laneId >> 3u);
        let halfIdx = sb * 32u + laneId;
        let px = tileOriginX + lx;
        let py = halfOriginY + ly;
        let inBounds = px < width && py < height;
        let bgD = inBounds ? g_SceneDepth[uint2(px, py)] : 0.0;
        g_TileDepth[halfIdx] = bgD;
        [unroll]
        for (int s = 0; s < 4; ++s)
        {
            g_KDepth[s][halfIdx] = 0.0;
            g_KPrimId[s][halfIdx] = EMPTY_PRIM_ID;
        }
        if (isWave32)
        {
            let minD = WaveActiveMin(asuint(bgD));
            if (WaveIsFirstLane())
            {
                g_HalfSubblockMinDepth[sb] = minD;
            }
        }
        else
        {
            uint dummy = 0u;
            InterlockedMin(g_HalfSubblockMinDepth[sb], asuint(bgD), dummy);
        }
    }
    GroupMemoryBarrierWithGroupSync();

    // 2. Zero-shading batched rasterization into (g_KDepth, g_KPrimId).
    for (uint batchStart = 0u; batchStart < work.quadCount; batchStart += kTranslucentBatchSize)
    {
        let batchCount = min(kTranslucentBatchSize, work.quadCount - batchStart);
        if (gtid < batchCount)
        {
            let quadIdx = uTileQuadIndices[maxIndicesPerBin + work.quadOffset + batchStart + gtid];
            g_TransBatch[gtid] = uRasterQuads[quadIdx];
            g_TransBatchQuadIdx[gtid] = quadIdx;
            g_TransBatchMask[gtid] = 0u;
        }
        GroupMemoryBarrierWithGroupSync();

        // Classify 16 half-tile 8x4 subblocks across warps (lanes 0..15) using per-8x4-subblock Early-Z.
        for (uint q = warpId; q < batchCount; q += 4u)
        {
            let maxZBits = asuint(clamp(g_TransBatch[q].maxNdcZ, 0.0, 1.0));
            var covered = false;
            if (laneId < 16u)
            {
                if (maxZBits < g_HalfSubblockMinDepth[laneId])
                {
                    if (kEnableDiagCounters != 0u)
                    {
                        localPruned++;
                    }
                }
                else
                {
                    let sbOrigin = float2(
                        float(tileOriginX + (laneId & 3u) * 8u),
                        float(halfOriginY + (laneId >> 2u) * 4u)
                    );
                    covered = testSubblockEdges8x4TransBatch(q, sbOrigin);
                }
            }
            let mask = WaveActiveBallot(covered).x & 0xFFFFu;
            if (laneId == 0u)
            {
                g_TransBatchMask[q] = mask;
            }
        }
        GroupMemoryBarrierWithGroupSync();

        // Each warp permanently owns 4 disjoint subblocks (sb % 4 == warpId), guaranteeing
        // zero cross-warp pixel races in g_KDepth/g_KPrimId and eliminating per-quad barriers.
        let warpSubblockMask = 0x1111u << warpId;
        for (uint q = 0u; q < batchCount; ++q)
        {
            var sbMask = g_TransBatchMask[q] & warpSubblockMask;
            if (sbMask == 0u)
            {
                continue;
            }
            let batchQuadIdx = g_TransBatchQuadIdx[q];
            while (sbMask != 0u)
            {
                let sb = firstbitlow(sbMask);
                sbMask &= (sbMask - 1u);
                let lx = (sb & 3u) * 8u + (laneId & 7u);
                let ly = (sb >> 2u) * 4u + (laneId >> 3u);
                let px = tileOriginX + lx;
                let py = halfOriginY + ly;
                if (px < width && py < height)
                {
                    let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                    if (testFiveEdgesTransBatch(q, p))
                    {
                        let fragDepth = clamp(dot(g_TransBatch[q].depthPlane, p), 0.0, 1.0);
                        let halfIdx = sb * 32u + laneId;
                        if (fragDepth >= g_TileDepth[halfIdx])
                        {
                            float2 duvDx;
                            float2 duvDy;
                            let uv = solveScreenToPlaneUv(
                                g_TransBatch[q].invH_row0,
                                g_TransBatch[q].invH_row1,
                                g_TransBatch[q].invH_row2,
                                p.xy, duvDx, duvDy);
                            bool isDyn;
                            let gq = resolveRawGeneralQuadCoalesced(
                                g_TransBatch[q].primId,
                                uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
                                isDyn);
                            let texSlot = getGeneralTextureSlot(gq);
                            let alpha = sampleGeneralQuadAlpha(
                                gq, uv, duvDx, duvDy, isDyn, TranslucentAlbedoSampler(texSlot));
                            let cutoffMode = getGeneralAlphaCutoffMode(gq);
                            let minAlpha = cutoffMode == ALPHA_CUTOFF_NONE
                                ? (1.0 / 255.0)
                                : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
                            if (alpha >= minAlpha)
                            {
                                insertKBufferLayer(halfIdx, fragDepth, batchQuadIdx);
                            }
                        }
                    }
                }
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }

    // 3. Deferred Back-to-Front Flush in 8x4 2D subblocks (slot 3 -> 0): O(4) shading cap per pixel (Spec 4.4).
    for (uint sbLocal = 0u; sbLocal < 4u; ++sbLocal)
    {
        let sb = sbLocal * 4u + warpId;
        let lx = (sb & 3u) * 8u + (laneId & 7u);
        let ly = (sb >> 2u) * 4u + (laneId >> 3u);
        let halfIdx = sb * 32u + laneId;
        let px = tileOriginX + lx;
        let py = halfOriginY + ly;
        if (px >= width || py >= height)
        {
            continue;
        }
        if (g_KPrimId[0][halfIdx] == EMPTY_PRIM_ID)
        {
            continue;
        }

        var accum = g_SceneColor[uint2(px, py)];
        var frontDepth = g_TileDepth[halfIdx];
        let pixelCenter = float2(float(px) + 0.5, float(py) + 0.5);
        for (int s = 3; s >= 0; --s)
        {
            let quadIdx = g_KPrimId[s][halfIdx];
            if (quadIdx == EMPTY_PRIM_ID)
            {
                continue;
            }
            let layerDepth = g_KDepth[s][halfIdx];
            uint pid = 0u;
            let src = shadeKBufferQuad(quadIdx, layerDepth, pixelCenter, pid);
            let outA = src.a + accum.a * (1.0 - src.a);
            let outRgb = src.rgb * src.a + accum.rgb * (1.0 - src.a);
            accum = float4(outRgb, outA);
            if (src.a >= 0.5 && unpackPrimStreamType(pid) == PRIM_STREAM_DYNAMIC_GENERAL)
            {
                frontDepth = max(frontDepth, layerDepth);
            }
        }
        g_SceneColor[uint2(px, py)] = accum;
        if (frontDepth > g_TileDepth[halfIdx])
        {
            g_SceneDepth[uint2(px, py)] = frontDepth;
        }
    }

    if (kEnableDiagCounters != 0u)
    {
        let wPruned = WaveActiveSum(localPruned);
        if (WaveIsFirstLane())
        {
            uint dummy = 0u;
            InterlockedAdd(g_WgPruned, wPruned, dummy);
        }
        GroupMemoryBarrierWithGroupSync();
        if (gtid == 0u && g_WgPruned > 0u)
        {
            uint dummy = 0u;
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_EARLYZ_PRUNED], g_WgPruned, dummy);
        }
    }
}
