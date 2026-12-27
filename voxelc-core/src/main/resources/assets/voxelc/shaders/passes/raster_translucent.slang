module raster_translucent;

import common.config;
import common.v2_types;
import common.packing;
import common.quad_math;
import common.quad_setup_common;
import common.material_eval;
import common.shading_common;
import common.debug_shading;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 5: Deferred-Shading Batched 4-Layer K-Buffer for Bin 1 Translucent (Spec 3.4 & 4.4).
// Processes one 16x16 quarter-tile (256 px) per workgroup within ~8.5 KiB shared mem:
//   g_KDepth[4][256] (4K) + g_KPrimId[4][256] (4K, storing quadIdx) + g_TransBatch[8] (~0.6K).
// Background scene depth is cached thread-privately in registers (2 disjoint pixels/thread).
// Stage 2 performs warp-hoisted alpha pruning when required (zero LightGrid sampling);
// back-to-front flush shades at most 4 surviving quads via shadeGeneralQuadPixelCore
// and reads uOutColor lazily only for pixels with translucent hits.

[[vk::binding(0, 1)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileOffsets;
[[vk::binding(2, 1)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(3, 1)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(4, 1)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(6, 1)]] Sampler2D<uint2> uCloudLayer;
[[vk::binding(7, 1)]] RWTexture2D<float> uOutDepth;
[[vk::binding(8, 1)]] RWTexture2D<float4> uOutColor;

groupshared float g_KDepth[4][256];
groupshared uint g_KPrimId[4][256];
groupshared uint g_QuarterSubblockMinDepth[8];
groupshared RasterQuad g_TransBatch[kTranslucentBatchSize];
groupshared uint g_TransBatchQuadIdx[kTranslucentBatchSize];
groupshared uint g_TransBatchMask[kTranslucentBatchSize];
groupshared uint g_WgPruned;

[ForceInline]
uint64_t loadQuadTieKey40(uint quadIdx)
{
    let rq = uRasterQuads[quadIdx];
    return (uint64_t(unpackRasterPayloadHi8(rq)) << 32ULL) | uint64_t(rq.primId);
}

[ForceInline]
bool isTieInFrontWithKey(uint64_t candKey, uint existingQuadIdx)
{
    if (existingQuadIdx == EMPTY_PRIM_ID)
    {
        return true;
    }
    return candKey > loadQuadTieKey40(existingQuadIdx);
}

void insertKBufferLayer(uint halfIdx, float fragDepth, uint quadIdx, uint64_t quadTieKey)
{
    // Sorted descending by Reversed-Z (slot 0 = nearest, slot 3 = farthest of top 4).
    // Equal-depth coplanar layers (e.g. banner patterns) tie-break deterministically by 40-bit VisPayload,
    // caching the incoming tie key in registers to avoid redundant global uRasterQuads reloads.
    var insD = fragDepth;
    var insId = quadIdx;
    var insKey = quadTieKey;
    var insKeyValid = true;
    [unroll]
    for (int s = 0; s < 4; ++s)
    {
        let curD = g_KDepth[s][halfIdx];
        let curId = g_KPrimId[s][halfIdx];
        var replace = (insD > curD);
        var curKey = 0ULL;
        var curKeyValid = false;
        if (!replace && insD == curD)
        {
            if (curId == EMPTY_PRIM_ID)
            {
                replace = true;
            }
            else if (insId != EMPTY_PRIM_ID)
            {
                if (!insKeyValid)
                {
                    insKey = loadQuadTieKey40(insId);
                    insKeyValid = true;
                }
                curKey = loadQuadTieKey40(curId);
                curKeyValid = true;
                replace = (insKey > curKey);
            }
        }
        if (replace)
        {
            g_KDepth[s][halfIdx] = insD;
            g_KPrimId[s][halfIdx] = insId;
            insD = curD;
            insId = curId;
            insKey = curKey;
            insKeyValid = curKeyValid;
        }
    }
}

float4 shadeKBufferQuad(
    uint quadIdx,
    uint quarterIdx,
    int layerSlot,
    uint2 pixelCoord,
    out bool isDynamicOut,
    out uint waterDistPackedOut)
{
    let payload40 = unpackRasterPayload40(uRasterQuads[quadIdx]);
    let invH0 = uRasterQuads[quadIdx].invH_row0;
    let invH1 = uRasterQuads[quadIdx].invH_row1;
    let invH2 = uRasterQuads[quadIdx].invH_row2;

    let resolved = resolveGeneralQuadForPrim(payload40);
    let gq = resolved.gq;
    isDynamicOut = resolved.isDynamic;
    waterDistPackedOut = 0u;

    float2 duvDx;
    float2 duvDy;
    let pixelCenter = float2(float(pixelCoord.x) + 0.5, float(pixelCoord.y) + 0.5);
    let uv = solveScreenToPlaneUv(invH0, invH1, invH2, pixelCenter, duvDx, duvDy);

    // Specialized via ID_DEBUG_VIEW_MODE = 6 (default 5 = DEBUG_MODE_SHADED) so production
    // pipelines dead-code-eliminate evalGeneralQuadDebugColor and stay <= 64 VGPRs (Occ >= 50%).
    let mode = kDebugViewMode;
    if (mode != DEBUG_MODE_SHADED && mode != DEBUG_MODE_WHITE_AO)
    {
        let uvC = clamp(uv, float2(0.0, 0.0), float2(1.0, 1.0));
        return evalGeneralQuadDebugColor(
            mode, gq, payload40, g_KDepth[layerSlot][quarterIdx], uvC, duvDx, duvDy, resolved.isDynamic, true);
    }

    let cutoffMode = getGeneralAlphaCutoffMode(gq);
    let alphaCutoff = cutoffMode == ALPHA_CUTOFF_NONE
        ? 0.0
        : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
    let camRelPos = resolved.originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    GeneralQuadPixelInput pixel = {
        uv,
        duvDx,
        duvDy,
        camRelPos,
        gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y
    };
    let matBinding = resolveGeneralMaterialBinding(gq, uMaterials);
    let isWaterSurface = !resolved.isDynamic
        && (matBinding.pbrClass == MAT_CLASS_WATER
            || (useGeneralSmoothLightGrid(gq) && !hasBakedVertexLight(gq)))
        && (camRelPos.y < 0.0)
        && (abs(gq.edgeU.z * gq.edgeV.x - gq.edgeU.x * gq.edgeV.z) > 1.0e-4);
    if (isWaterSurface)
    {
        let xzSq = dot(camRelPos.xz, camRelPos.xz);
        let horizDist = sqrt(xzSq);
        let rayDist3d = sqrt(xzSq + camRelPos.y * camRelPos.y);
        // Pure 32-bit unsigned 12.4 fixed-point packing (0.0625 m resolution up to 4095.9 m,
        // zero OpCapability Float16/Int16; upper 16 bits clamped >= 1 for non-zero water sentinel).
        waterDistPackedOut = (uint(clamp(horizDist * 16.0, 0.0, 65535.0)) & 0xFFFFu)
            | (uint(clamp(rayDist3d * 16.0, 1.0, 65535.0)) << 16u);
    }
    var shaded = shadeGeneralQuadPixelCore(
        resolved,
        pixel,
        EngineFrameShadingEnv(),
        BindlessAlbedoSampler<TieredBindlessMode>(matBinding),
        TranslucentOnlyLayerPolicy());

    if (alphaCutoff > 0.0 && shaded.a < alphaCutoff)
    {
        shaded.a = 0.0;
    }
    return shaded;
}

[ForceInline]
float4 blendSrcOver(float4 dst, float4 src)
{
    return float4(src.rgb * src.a + dst.rgb * (1.0 - src.a), src.a + dst.a * (1.0 - src.a));
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterTranslucentMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let viewportAndTiles = uFrame.viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let maxIndicesPerBin = uFrame.binAndDebug.x;
    let maxWorkItemsPerBin = uint(max(uFrame.timingAndClip.w, 1.0));

    let work = uActiveTileWorkList[maxWorkItemsPerBin + wgid.x];
    let tileX = unpackTileWorkItemTx(work);
    let tileY = unpackTileWorkItemTy(work);
    if ((uFrame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) != 0u)
    {
        let roi = decodeFrameTileRoi(uFrame);
        if (tileX < roi.x || tileX > roi.z || tileY < roi.y || tileY > roi.w)
        {
            return;
        }
    }
    let tileOriginX = tileX << kTileWShift;
    let tileOriginY = tileY << kTileHShift;

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    if (kEnableDiagCounters != 0u && gtid == 0u)
    {
        g_WgPruned = 0u;
    }

    var localPruned = 0u;
    let quarterPass = (work.flags >> 1u) & 3u;
    let quarterOriginX = tileOriginX + (quarterPass & 1u) * 16u;
    let quarterOriginY = tileOriginY + (quarterPass >> 1u) * 16u;
    let isWave32 = ActiveSubgroupMath.isWave32();

    if (!isWave32 && gtid < 8u)
    {
        g_QuarterSubblockMinDepth[gtid] = 0xFFFFFFFFu;
    }
    if (!isWave32)
    {
        GroupMemoryBarrierWithGroupSync();
    }

    var tileDepth0 = 0.0;
    var tileDepth1 = 0.0;

    // 1. Preload 16x16 quarter-tile SceneDepth into thread-private registers and clear 4-layer K-buffer (8 subblocks = 2 per warp).
    for (uint sbLocal = 0u; sbLocal < 2u; ++sbLocal)
    {
        let sb = sbLocal * 4u + warpId;
        let lx = (sb & 1u) * 8u + (laneId & 7u);
        let ly = (sb >> 1u) * 4u + (laneId >> 3u);
        let quarterIdx = sb * 32u + laneId;
        let px = quarterOriginX + lx;
        let py = quarterOriginY + ly;
        let inBounds = px < width && py < height;
        let bgD = inBounds ? uOutDepth[uint2(px, py)] : 0.0;
        if (sbLocal == 0u)
        {
            tileDepth0 = bgD;
        }
        else
        {
            tileDepth1 = bgD;
        }
        [unroll]
        for (int s = 0; s < 4; ++s)
        {
            g_KDepth[s][quarterIdx] = 0.0;
            g_KPrimId[s][quarterIdx] = EMPTY_PRIM_ID;
        }
        if (isWave32)
        {
            let minD = WaveActiveMin(asuint(bgD));
            if (WaveIsFirstLane())
            {
                g_QuarterSubblockMinDepth[sb] = minD;
            }
        }
        else
        {
            InterlockedMin(g_QuarterSubblockMinDepth[sb], asuint(bgD));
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

        // Classify 8 quarter-tile 8x4 subblocks across warps (lanes 0..7) using per-8x4-subblock Early-Z.
        for (uint q = warpId; q < batchCount; q += 4u)
        {
            let maxZBits = asuint(clamp(g_TransBatch[q].maxNdcZ, 0.0, 1.0));
            var covered = false;
            if (laneId < 8u)
            {
                if (maxZBits < g_QuarterSubblockMinDepth[laneId])
                {
                    if (kEnableDiagCounters != 0u)
                    {
                        localPruned++;
                    }
                }
                else
                {
                    let sbOrigin = float2(
                        float(quarterOriginX + (laneId & 1u) * 8u),
                        float(quarterOriginY + (laneId >> 1u) * 4u)
                    );
                    covered = testSubblockEdges8x4(g_TransBatch[q], sbOrigin);
                }
            }
            if (isWave32)
            {
                let mask = WaveActiveBallot(covered).x & 0xFFu;
                if (laneId == 0u)
                {
                    g_TransBatchMask[q] = mask;
                }
            }
            else if (covered)
            {
                InterlockedOr(g_TransBatchMask[q], 1u << laneId);
            }
        }
        GroupMemoryBarrierWithGroupSync();

        // Each warp permanently owns 2 disjoint subblocks (sb % 4 == warpId), guaranteeing
        // zero cross-warp pixel races in g_KDepth/g_KPrimId and eliminating per-quad barriers.
        let warpSubblockMask = 0x11u << warpId;
        for (uint q = 0u; q < batchCount; ++q)
        {
            var sbMask = g_TransBatchMask[q] & warpSubblockMask;
            if (sbMask == 0u)
            {
                continue;
            }
            let batchQuadIdx = g_TransBatchQuadIdx[q];
            let batchPayload40 = unpackRasterPayload40(g_TransBatch[q]);
            let batchTieKey = (uint64_t(batchPayload40.y) << 32ULL) | uint64_t(batchPayload40.x);
            let alphaMeta = resolveTranslucentAlphaMetaWarp(batchPayload40);
            let pruneAlpha = isTranslucentAlphaPruneRequired(alphaMeta);
            while (sbMask != 0u)
            {
                let sb = firstbitlow(sbMask);
                sbMask &= (sbMask - 1u);
                let lx = (sb & 1u) * 8u + (laneId & 7u);
                let ly = (sb >> 1u) * 4u + (laneId >> 3u);
                let px = quarterOriginX + lx;
                let py = quarterOriginY + ly;
                if (px < width && py < height)
                {
                    let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                    if (testFiveEdges(g_TransBatch[q], p))
                    {
                        let fragDepth = clamp(dot(g_TransBatch[q].depthPlane, p), 0.0, 1.0);
                        let quarterIdx = sb * 32u + laneId;
                        let bgDepth = (sb < 4u) ? tileDepth0 : tileDepth1;
                        let backD = g_KDepth[3][quarterIdx];
                        if (fragDepth >= bgDepth
                            && (fragDepth > backD || (fragDepth == backD && isTieInFrontWithKey(batchTieKey, g_KPrimId[3][quarterIdx]))))
                        {
                            var passAlpha = !pruneAlpha;
                            if (pruneAlpha)
                            {
                                float2 duvDx;
                                float2 duvDy;
                                let uv = solveScreenToPlaneUv(
                                    g_TransBatch[q].invH_row0,
                                    g_TransBatch[q].invH_row1,
                                    g_TransBatch[q].invH_row2,
                                    p.xy, duvDx, duvDy);
                                let alpha = sampleTranslucentAlpha(
                                    batchPayload40, alphaMeta, uv, duvDx, duvDy,
                                    BindlessAlbedoSampler<TieredBindlessMode>(alphaMeta.texHandle, alphaMeta.animSlot));
                                passAlpha = alpha >= alphaMeta.effectiveMinAlpha;
                            }
                            if (passAlpha)
                            {
                                insertKBufferLayer(quarterIdx, fragDepth, batchQuadIdx, batchTieKey);
                            }
                        }
                    }
                }
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }

    if (kEnableDiagCounters != 0u)
    {
        let wPruned = WaveActiveSum(localPruned);
        if (WaveIsFirstLane())
        {
            InterlockedAdd(g_WgPruned, wPruned);
        }
        GroupMemoryBarrierWithGroupSync();
        if (gtid == 0u && g_WgPruned > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_EARLYZ_PRUNED], g_WgPruned);
        }
    }

    // 3. Deferred Back-to-Front Flush in 8x4 2D subblocks (slot 3 -> 0): O(4) shading cap per pixel (Spec 4.4).
    for (uint sbLocal = 0u; sbLocal < 2u; ++sbLocal)
    {
        let sb = sbLocal * 4u + warpId;
        let lx = (sb & 1u) * 8u + (laneId & 7u);
        let ly = (sb >> 1u) * 4u + (laneId >> 3u);
        let quarterIdx = sb * 32u + laneId;
        let px = quarterOriginX + lx;
        let py = quarterOriginY + ly;
        if (px >= width || py >= height)
        {
            continue;
        }
        let pixelCoord = uint2(px, py);
        let hasTrans = g_KPrimId[0][quarterIdx] != EMPTY_PRIM_ID;
        let cloudPacked = ((uFrame.binAndDebug.z & FRAME_FLAG_CLOUD_LAYER_ACTIVE) != 0u)
            ? uCloudLayer.Load(int3(int(px), int(py), 0))
            : uint2(0u, 0u);
        var cloudColorBits = cloudPacked.y;
        if (!hasTrans && cloudColorBits == 0u)
        {
            continue;
        }

        var accum = uOutColor[pixelCoord];
        let bgDepth = (sbLocal == 0u) ? tileDepth0 : tileDepth1;
        var frontDepth = bgDepth;
        if (hasTrans)
        {
            for (int s = 3; s >= 0; --s)
            {
                let quadIdx = g_KPrimId[s][quarterIdx];
                if (quadIdx == EMPTY_PRIM_ID)
                {
                    continue;
                }
                if (cloudColorBits != 0u && asfloat(cloudPacked.x) <= g_KDepth[s][quarterIdx])
                {
                    accum = blendSrcOver(accum, unpackUnorm4x8Bits(cloudColorBits));
                    cloudColorBits = 0u;
                }
                bool isDynamicLayer = false;
                uint waterDistPacked = 0u;
                let src = shadeKBufferQuad(
                    quadIdx, quarterIdx, s, pixelCoord, isDynamicLayer, waterDistPacked);
                if (waterDistPacked != 0u && (uFrame.binAndDebug.z & FRAME_FLAG_CAMERA_SUBMERGED) == 0u)
                {
                    let waterHorizDist = float(waterDistPacked & 0xFFFFu) * (1.0 / 16.0);
                    let waterRayDist = float(waterDistPacked >> 16u) * (1.0 / 16.0);
                    let fogAlpha = saturate(uShading.fogColor.a);
                    let envFog = saturate(
                        (waterRayDist - uShading.fogDistances.x)
                        * rcp(max(uShading.fogDistances.y - uShading.fogDistances.x, 1.0e-4)));
                    let renderFog = saturate(
                        (waterHorizDist - uShading.fogDistances.z)
                        * rcp(max(uShading.fogDistances.w - uShading.fogDistances.z, 1.0e-4)));
                    let fogW = max(envFog, renderFog) * fogAlpha;
                    let waterRevZ = g_KDepth[s][quarterIdx];
                    let rayThickness = (bgDepth <= 1.0e-6)
                        ? 32.0
                        : clamp(waterRayDist * (waterRevZ / max(bgDepth, 1.0e-6) - 1.0), 0.0, 32.0);
                    // Preserve Vanilla-transparent src-over seabed/kelp visibility and natural
                    // midnight darkening across near/mid LOD 0 (<= 0.65 * R_live), then smoothly
                    // converge into blit_voxel.slang's 0.30 deep-body opaque macro model across
                    // [0.65 * R_live, 0.96 * R_live] so L0 <-> L1 ocean seams stay continuous.
                    let rLive = max(decodeFrameLiveLod0Radius(uFrame), 32.0);
                    let lodWaterBlend = smoothstep(0.65 * rLive, 0.96 * rLive, waterHorizDist);
                    let waterTransmit = lerp(1.0, exp(-0.16 * rayThickness), lodWaterBlend);
                    let deepBodyRgb = 0.30 * src.rgb + (0.70 * fogW) * uShading.fogColor.rgb;
                    let underwaterRgb = lerp(deepBodyRgb, accum.rgb, waterTransmit);
                    accum = float4(
                        src.a * src.rgb + (1.0 - src.a) * underwaterRgb,
                        1.0 - (1.0 - src.a) * (1.0 - accum.a) * waterTransmit);
                }
                else
                {
                    accum = blendSrcOver(accum, src);
                }
                if (src.a >= 0.5 && isDynamicLayer)
                {
                    frontDepth = max(frontDepth, g_KDepth[s][quarterIdx]);
                }
            }
        }
        if (cloudColorBits != 0u)
        {
            accum = blendSrcOver(accum, unpackUnorm4x8Bits(cloudColorBits));
        }
        uOutColor[pixelCoord] = accum;
        if (frontDepth > bgDepth)
        {
            uOutDepth[pixelCoord] = frontDepth;
        }
    }
}
