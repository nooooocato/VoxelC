module raster_translucent;

import common.config;
import common.v2_types;
import common.packing;
import common.quad_math;
import common.quad_setup_common;
import common.material_eval;
import common.shading_common;
import common.debug_shading;

// Pass 5: Deferred-Shading Batched 4-Layer K-Buffer for Bin 1 Translucent (Spec 3.4 & 4.4).
// Processes one 16x16 quarter-tile (256 px) per workgroup within ~8.5 KiB shared mem:
//   g_KDepth[4][256] (4K) + g_KPrimId[4][256] (4K, storing quadIdx) + g_TransBatch[8] (~0.6K).
// Background scene depth is cached thread-privately in registers (2 disjoint pixels/thread).
// Stage 2 performs warp-hoisted alpha pruning when required (zero LightGrid sampling);
// back-to-front flush shades at most 4 surviving quads via shadeGeneralQuadPixelCore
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
[[vk::binding(12, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(13, 0)]] StructuredBuffer<DynamicAnimFrame> uDynamicAnimFrames;
[[vk::binding(14, 0)]] StructuredBuffer<StaticGeneralLodSidecar> uStaticGeneralLodSidecars;
[[vk::binding(15, 0)]] Sampler2D<float4> uBlockAtlas;
[[vk::binding(16, 0)]] Sampler2D<float4> g_Lightmap;
[[vk::binding(17, 0)]] RWTexture2D<float> g_SceneDepth;
[[vk::binding(18, 0)]] RWTexture2D<float4> g_SceneColor;
[[vk::binding(19, 0)]] RWTexture2D<uint2> g_CloudLayer;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];
[[vk::binding(1, 1)]] Sampler2DArray<float4> g_ColorArrays[];

struct TranslucentAlbedoSampler : IGeneralAlbedoSampler, ITranslucentAlphaSampler
{
    uint texHandle;
    uint animSlot;

    __init(uint texHandleIn, uint animSlotIn)
    {
        texHandle = texHandleIn;
        animSlot = animSlotIn;
    }

    __init(GeneralMaterialBinding binding)
    {
        texHandle = binding.texHandle;
        animSlot = binding.animSlot;
    }

    float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        let useQuadLocal = isTierBHandle(texHandle);
        let localUv = useQuadLocal ? quadLocalUv : texUv;
        let localDx = useQuadLocal ? quadLocalDx : dtexDx;
        let localDy = useQuadLocal ? quadLocalDy : dtexDy;
        return sampleTieredColorGrad(
            texHandle, animSlot, uDynamicAnimFrames,
            uBlockAtlas, g_Textures, g_ColorArrays,
            localUv, localDx, localDy, texUv, dtexDx, dtexDy);
    }

    float sampleAlphaGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        let useQuadLocal = isTierBHandle(texHandle);
        let localUv = useQuadLocal ? quadLocalUv : texUv;
        let localDx = useQuadLocal ? quadLocalDx : dtexDx;
        let localDy = useQuadLocal ? quadLocalDy : dtexDy;
        return sampleTieredColorAlphaGrad(
            texHandle, animSlot, uDynamicAnimFrames,
            uBlockAtlas, g_Textures, g_ColorArrays,
            localUv, localDx, localDy, texUv, dtexDx, dtexDy);
    }

    float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        let localUv = isTierBHandle(texHandle) ? quadLocalUv : texUv;
        return sampleTieredColorLevel(
            texHandle, animSlot, uDynamicAnimFrames,
            uBlockAtlas, g_Textures, g_ColorArrays,
            localUv, texUv, level);
    }
}

groupshared float g_KDepth[4][256];
groupshared uint g_KPrimId[4][256];
groupshared uint g_QuarterSubblockMinDepth[8];
groupshared RasterQuad g_TransBatch[kTranslucentBatchSize];
groupshared uint g_TransBatchQuadIdx[kTranslucentBatchSize];
groupshared uint g_TransBatchMask[kTranslucentBatchSize];
groupshared uint g_WgPruned;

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
    uint quarterIdx,
    int layerSlot,
    uint2 pixelCoord,
    out bool isDynamicOut)
{
    let primId = uRasterQuads[quadIdx].primId;
    let invH0 = uRasterQuads[quadIdx].invH_row0;
    let invH1 = uRasterQuads[quadIdx].invH_row1;
    let invH2 = uRasterQuads[quadIdx].invH_row2;

    bool isDynamic;
    float3 originCamRel;
    uint lightGridSlot;
    uint sidecarLodMeta;
    float2 chainTileSpan;
    let gq = resolveGeneralQuadForPrim(
        primId, uFrame[0], uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
        uStaticGeneralLodSidecars, NoChainStretchPolicy(),
        isDynamic, originCamRel, lightGridSlot, sidecarLodMeta, chainTileSpan);
    isDynamicOut = isDynamic;

    float2 duvDx;
    float2 duvDy;
    let pixelCenter = float2(float(pixelCoord.x) + 0.5, float(pixelCoord.y) + 0.5);
    let uv = solveScreenToPlaneUv(invH0, invH1, invH2, pixelCenter, duvDx, duvDy);

    let mode = uFrame[0].binAndDebug.y;
    if (mode != DEBUG_MODE_SHADED && mode != DEBUG_MODE_WHITE_AO)
    {
        let uvC = clamp(uv, float2(0.0, 0.0), float2(1.0, 1.0));
        return evalGeneralQuadDebugColor(
            mode, gq, primId, g_KDepth[layerSlot][quarterIdx], uvC, duvDx, duvDy, isDynamic, true);
    }

    let cutoffMode = getGeneralAlphaCutoffMode(gq);
    let alphaCutoff = cutoffMode == ALPHA_CUTOFF_NONE
        ? 0.0
        : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
    let camRelPos = originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let sectionLocalPos = gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y;
    let matBinding = resolveGeneralMaterialBinding(gq, uMaterials);
    let cutoutLodFlags = decodeFrameCutoutLodFlags(uFrame[0]);
    var shaded = shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        mode, uFrame[0].timingAndClip.x,
        BufferShadingUniformSource(uShading), uLightGridWords,
        TranslucentAlbedoSampler(matBinding), g_Lightmap, cutoutLodFlags,
        TranslucentOnlyLayerPolicy(), sidecarLodMeta, chainTileSpan,
        decodeFrameLodFocalGain(uFrame[0]),
        (uFrame[0].binAndDebug.z & FRAME_FLAG_NETHER_ENTITY_LIGHT) != 0u);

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
        let bgD = inBounds ? g_SceneDepth[uint2(px, py)] : 0.0;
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
            uint dummy = 0u;
            InterlockedMin(g_QuarterSubblockMinDepth[sb], asuint(bgD), dummy);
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
            let mask = WaveActiveBallot(covered).x & 0xFFu;
            if (laneId == 0u)
            {
                g_TransBatchMask[q] = mask;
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
            let alphaMeta = resolveTranslucentAlphaMetaWarp(
                g_TransBatch[q].primId, uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads, uMaterials);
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
                            && (fragDepth > backD || (fragDepth == backD && isQuadInFrontOnTie(batchQuadIdx, g_KPrimId[3][quarterIdx]))))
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
                                let alphaSpan = unpackRasterChainTileSpan(g_TransBatch[q].rasterFlags);
                                let hasAlphaSpan = alphaSpan.x > 1.0 || alphaSpan.y > 1.0;
                                let alphaUv = hasAlphaSpan ? frac(uv * alphaSpan) : uv;
                                let alpha = sampleTranslucentAlpha(
                                    g_TransBatch[q].primId, alphaMeta, alphaUv, duvDx * alphaSpan, duvDy * alphaSpan,
                                    uSectionMetas, uStaticGeneralQuads, uDynamicGeneralQuads,
                                    TranslucentAlbedoSampler(alphaMeta.texHandle, alphaMeta.animSlot));
                                passAlpha = alpha >= alphaMeta.effectiveMinAlpha;
                            }
                            if (passAlpha)
                            {
                                insertKBufferLayer(quarterIdx, fragDepth, batchQuadIdx);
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

    // 3. Deferred Back-to-Front Flush in 8x4 2D subblocks (slot 3 -> 0): O(4) shading cap per pixel (Spec 4.4).
    let cloudLayerActive = (uFrame[0].binAndDebug.z & FRAME_FLAG_CLOUD_LAYER_ACTIVE) != 0u;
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
        let hasTrans = g_KPrimId[0][quarterIdx] != EMPTY_PRIM_ID;
        let cloudPacked = cloudLayerActive ? g_CloudLayer[uint2(px, py)] : uint2(0u, 0u);
        let hasCloud = cloudPacked.y != 0u;
        if (!hasTrans && !hasCloud)
        {
            continue;
        }

        var accum = g_SceneColor[uint2(px, py)];
        let initDepth = (sbLocal == 0u) ? tileDepth0 : tileDepth1;
        var frontDepth = initDepth;
        var cloudColorBits = cloudPacked.y;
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
                let src = shadeKBufferQuad(quadIdx, quarterIdx, s, uint2(px, py), isDynamicLayer);
                accum = blendSrcOver(accum, src);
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
        g_SceneColor[uint2(px, py)] = accum;
        if (frontDepth > initDepth)
        {
            g_SceneDepth[uint2(px, py)] = frontDepth;
        }
    }
}
