module raster_translucent;

import common.config;
import common.v2_types;
import common.packing;
import common.quad_math;
import common.quad_setup_common;
import common.shading_common;

// Pass 5: Deferred-Shading Batched 4-Layer K-Buffer for Bin 1 Translucent (Spec 3.4 & 4.4).
// Splits each 32x32 tile into two 32x16 half-tile passes (512 px) within <= 23 KiB shared mem:
//   g_TileDepth[512] (2K) + g_TileColor[512] (4K) + g_KDepth[4][512] (8K) + g_KPrimId[4][512] (8K).
// Rasterization performs ZERO texture fetches and ZERO LightGrid sampling;
// back-to-front flush shades at most 4 surviving primIds via shadeGeneralQuadPixel.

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

groupshared float g_TileDepth[512];
groupshared uint2 g_TileColor[512];
groupshared float g_KDepth[4][512];
groupshared uint g_KPrimId[4][512];
groupshared uint g_HalfTileMinDepth;
groupshared RasterQuad g_TransBatch[kTranslucentBatchSize];
groupshared uint g_TransBatchMask[kTranslucentBatchSize];
groupshared uint g_WgPruned;

void insertKBufferLayer(uint halfIdx, float fragDepth, uint primId)
{
    // Sorted descending by Reversed-Z (slot 0 = nearest, slot 3 = farthest of top 4).
    if (fragDepth <= g_KDepth[3][halfIdx])
    {
        return;
    }
    var insD = fragDepth;
    var insId = primId;
    [unroll]
    for (int s = 0; s < 4; ++s)
    {
        if (insD > g_KDepth[s][halfIdx])
        {
            let tmpD = g_KDepth[s][halfIdx];
            let tmpId = g_KPrimId[s][halfIdx];
            g_KDepth[s][halfIdx] = insD;
            g_KPrimId[s][halfIdx] = insId;
            insD = tmpD;
            insId = tmpId;
        }
    }
}

float4 shadeKBufferPrim(
    FrameUniforms frame,
    ShadingUniforms shading,
    uint primId,
    float fragDepth,
    float2 pixelCenter)
{
    bool isDynamic;
    float3 originCamRel;
    uint lightGridSlot;
    let gq = resolveGeneralQuadForPrim(
        primId, frame, uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
        isDynamic, originCamRel, lightGridSlot);

    float3 invH0;
    float3 invH1;
    float3 invH2;
    computeInvScreenHomography(
        originCamRel, gq.edgeU, gq.edgeV, frame.camRelViewProj,
        float2(float(frame.viewportAndTiles.x), float(frame.viewportAndTiles.y)),
        invH0, invH1, invH2);

    float2 duvDx;
    float2 duvDy;
    let uv = solveScreenToPlaneUv(invH0, invH1, invH2, pixelCenter, duvDx, duvDy);

    let mode = frame.binAndDebug.y;
    if (mode != DEBUG_MODE_SHADED && mode != DEBUG_MODE_WHITE_AO)
    {
        let uvC = clamp(uv, float2(0.0, 0.0), float2(1.0, 1.0));
        let dirHint = getGeneralNormalDirHint(gq);
        let normal = dirHint < 6u ? faceDirNormal(dirHint) : decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);
        if (mode == DEBUG_MODE_WIREFRAME)
        {
            let pxScaleU = max(length(float2(duvDx.x, duvDy.x)), 1.0e-5);
            let pxScaleV = max(length(float2(duvDx.y, duvDy.y)), 1.0e-5);
            var edgePx = min(min(uvC.x, 1.0 - uvC.x) / pxScaleU, min(uvC.y, 1.0 - uvC.y) / pxScaleV);
            if (isGeneralTriangle(gq))
            {
                let distDiag = max(0.0, 1.0 - uvC.x - uvC.y);
                let pxScaleDiag = max(length(float2(duvDx.x + duvDx.y, duvDy.x + duvDy.y)), 1.0e-5);
                edgePx = min(min(uvC.x / pxScaleU, uvC.y / pxScaleV), distDiag / pxScaleDiag);
            }
            let wire = 1.0 - smoothstep(0.4, 1.4, edgePx);
            let wireCol = isGeneralTriangle(gq) ? float3(1.00, 0.85, 0.20) : float3(0.35, 1.00, 0.65);
            let fillCol = float3(0.15, 0.55, 0.85);
            return float4(lerp(fillCol, wireCol, wire), lerp(0.30, 0.95, wire));
        }
        if (mode == DEBUG_MODE_NORMAL_MATERIAL)
        {
            return float4(normal * 0.5 + 0.5, 0.65);
        }
        if (mode == DEBUG_MODE_REVERSED_Z_DEPTH)
        {
            let v = saturate(log2(1.0 + fragDepth * 128.0) / 7.0);
            return float4(v, v, v, 0.65);
        }
        if (mode == DEBUG_MODE_UV_AO)
        {
            return float4(uvC.x, uvC.y, 1.0, 0.65);
        }
        let slot = unpackPrimOwnerSlot(primId);
        return float4(hashMaterialColor(slot * 2654435761u), 0.55);
    }

    let camRelPos = originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let sectionLocalPos = gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let texSlot = getGeneralTextureSlot(gq);
    return texSlot == 0u
        ? shadeGeneralQuadPixel(
            gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
            frame.binAndDebug.y, frame.timingAndClip.x,
            shading, uLightGridWords, uBlockAtlas, g_Lightmap)
        : shadeGeneralQuadPixel(
            gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
            frame.binAndDebug.y, frame.timingAndClip.x,
            shading, uLightGridWords, g_Textures[NonUniformResourceIndex(texSlot)], g_Lightmap);
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterTranslucentMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let shading = uShading[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let numTilesX = frame.viewportAndTiles.z;
    let maxIndicesPerBin = frame.binAndDebug.x;
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));

    let work = uActiveTileWorkList[maxWorkItemsPerBin + wgid.x];
    let tileId = work.tileId;
    let tileOriginX = (tileId % numTilesX) * kTileW;
    let tileOriginY = (tileId / numTilesX) * kTileH;

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    if (gtid == 0u)
    {
        g_WgPruned = 0u;
    }

    var localPruned = 0u;

    // Two 32x16 half-tile passes (512 px each).
    for (uint halfPass = 0u; halfPass < 2u; ++halfPass)
    {
        let halfOriginY = tileOriginY + halfPass * 16u;
        if (gtid == 0u)
        {
            g_HalfTileMinDepth = 0xFFFFFFFFu;
        }
        GroupMemoryBarrierWithGroupSync();

        // 1. Preload SceneDepth/SceneColor and clear 4-layer K-buffer.
        var laneMinD = 0xFFFFFFFFu;
        for (uint i = gtid; i < 512u; i += 128u)
        {
            let lx = i & 31u;
            let ly = i >> 5u;
            let px = tileOriginX + lx;
            let py = halfOriginY + ly;
            let inBounds = px < width && py < height;
            let bgD = inBounds ? g_SceneDepth[uint2(px, py)] : 0.0;
            let bgCol = inBounds ? g_SceneColor[uint2(px, py)] : float4(0.0, 0.0, 0.0, 0.0);
            g_TileDepth[i] = bgD;
            g_TileColor[i] = packRgba16f(bgCol);
            [unroll]
            for (int s = 0; s < 4; ++s)
            {
                g_KDepth[s][i] = 0.0;
                g_KPrimId[s][i] = EMPTY_PRIM_ID;
            }
            laneMinD = min(laneMinD, asuint(bgD));
        }
        let waveMinD = WaveActiveMin(laneMinD);
        if (WaveIsFirstLane())
        {
            uint dummy = 0u;
            InterlockedMin(g_HalfTileMinDepth, waveMinD, dummy);
        }
        GroupMemoryBarrierWithGroupSync();

        let halfMinPx = float2(float(tileOriginX), float(halfOriginY));
        let halfMaxPx = float2(float(tileOriginX + 31u), float(halfOriginY + 15u));

        // 2. Zero-shading batched rasterization into (g_KDepth, g_KPrimId).
        for (uint batchStart = 0u; batchStart < work.quadCount; batchStart += kTranslucentBatchSize)
        {
            let batchCount = min(kTranslucentBatchSize, work.quadCount - batchStart);
            if (gtid < batchCount)
            {
                let quadIdx = uTileQuadIndices[maxIndicesPerBin + work.quadOffset + batchStart + gtid];
                g_TransBatch[gtid] = uRasterQuads[quadIdx];
                g_TransBatchMask[gtid] = 0u;
            }
            GroupMemoryBarrierWithGroupSync();

            // Classify 16 half-tile 8x4 subblocks across warps (lanes 0..15).
            for (uint q = warpId; q < batchCount; q += 4u)
            {
                let rq = g_TransBatch[q];
                let maxZBits = asuint(clamp(rq.maxNdcZ, 0.0, 1.0));
                var covered = false;
                if (laneId < 16u)
                {
                    if (maxZBits <= g_HalfTileMinDepth
                        || isScreenRectOccludedByHiZ(
                            uHiZSampler, frame.hiZParams, halfMinPx, halfMaxPx, rq.maxNdcZ))
                    {
                        if (laneId == 0u)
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
                        covered = testSubblockEdges8x4(rq, sbOrigin);
                    }
                }
                let mask = WaveActiveBallot(covered).x & 0xFFFFu;
                if (laneId == 0u)
                {
                    g_TransBatchMask[q] = mask;
                }
            }
            GroupMemoryBarrierWithGroupSync();

            for (uint q = 0u; q < batchCount; ++q)
            {
                var sbMask = g_TransBatchMask[q];
                if (sbMask == 0u)
                {
                    continue;
                }
                let rq = g_TransBatch[q];
                uint sbIdx = 0u;
                while (sbMask != 0u)
                {
                    let sb = firstbitlow(sbMask);
                    sbMask &= (sbMask - 1u);
                    if ((sbIdx & 3u) == warpId)
                    {
                        let lx = (sb & 3u) * 8u + (laneId & 7u);
                        let ly = (sb >> 2u) * 4u + (laneId >> 3u);
                        let px = tileOriginX + lx;
                        let py = halfOriginY + ly;
                        if (px < width && py < height)
                        {
                            let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                            if (testFiveEdges(rq, p))
                            {
                                let fragDepth = clamp(dot(rq.depthPlane, p), 0.0, 1.0);
                                let halfIdx = ly * 32u + lx;
                                if (fragDepth > g_TileDepth[halfIdx])
                                {
                                    insertKBufferLayer(halfIdx, fragDepth, rq.primId);
                                }
                            }
                        }
                    }
                    sbIdx++;
                }
                GroupMemoryBarrierWithGroupSync();
            }
        }

        // 3. Deferred Back-to-Front Flush (slot 3 -> 0): O(4) shading cap per pixel (Spec 4.4).
        for (uint i = gtid; i < 512u; i += 128u)
        {
            let lx = i & 31u;
            let ly = i >> 5u;
            let px = tileOriginX + lx;
            let py = halfOriginY + ly;
            if (px >= width || py >= height)
            {
                continue;
            }
            if (g_KPrimId[0][i] == EMPTY_PRIM_ID)
            {
                continue;
            }

            var accum = unpackRgba16f(g_TileColor[i]);
            let pixelCenter = float2(float(px) + 0.5, float(py) + 0.5);
            for (int s = 3; s >= 0; --s)
            {
                let pid = g_KPrimId[s][i];
                if (pid == EMPTY_PRIM_ID)
                {
                    continue;
                }
                let src = shadeKBufferPrim(frame, shading, pid, g_KDepth[s][i], pixelCenter);
                let outA = src.a + accum.a * (1.0 - src.a);
                let outRgb = src.rgb * src.a + accum.rgb * (1.0 - src.a);
                accum = float4(outRgb, outA);
            }
            g_SceneColor[uint2(px, py)] = accum;
        }
        GroupMemoryBarrierWithGroupSync();
    }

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
