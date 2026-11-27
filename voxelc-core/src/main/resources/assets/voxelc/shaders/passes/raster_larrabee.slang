module raster_larrabee;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;
import common.material_eval;

// Pass 3: Larrabee 32x32 compute rasterizer (128 threads = 4 x Wave32) with:
//   - Preloaded global visBuffer (captures Nanite micro-quads & Phase 1 depth for Early-Z)
//   - Dual shared-memory mode: USE_SHARED_INT64_ATOMICS=1 (g_TileVis[1024]) vs 0 (split depth+primId)
//   - Two-pass Opaque-before-Cutout with 16x16 CutoutAlphaMask fast path
//   - Dual-mode writeout: plain store for normal tiles (isSplit==0),
//     Read-Before-Atomic 64-bit InterlockedMax for split heavy-tile chunks (isSplit==1)
// (Spec 3.4, 4.4, 5.3).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(2, 0)]] StructuredBuffer<uint> uTileOffsets;
[[vk::binding(3, 0)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(4, 0)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(5, 0)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint64_t> uVisBuffer;
[[vk::binding(7, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(8, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(9, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(10, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(11, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(12, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(13, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

#if USE_SHARED_INT64_ATOMICS
groupshared uint64_t g_TileVis[1024];
#else
groupshared uint g_TileDepth[1024];
groupshared uint g_TilePrimId[1024];
#endif

groupshared uint g_SubblockMinDepth[32];
groupshared uint g_TileMinDepth;
groupshared RasterQuad g_Batch[kRasterBatchSize];
groupshared uint g_BatchMasks[kRasterBatchSize];
groupshared uint g_WgSharedAtomics;
groupshared uint g_WgCutoutMaskHits;
groupshared uint g_WgEarlyZPruned;
groupshared uint g_WgSlotsTested;
groupshared uint g_WgSlotsAccepted;

GeneralQuad loadGeneralQuadForPrim(uint primId)
{
    let streamType = unpackPrimStreamType(primId);
    if (streamType == PRIM_STREAM_DYNAMIC_GENERAL)
    {
        return uDynamicGeneralQuads[unpackPrimDynamicIndex(primId)];
    }
    let slot = unpackPrimOwnerSlot(primId);
    let localIdx = unpackPrimLocalIndex(primId);
    let meta = uSectionMetas[slot];
    return uStaticGeneralQuads[meta.generalQuadOffset + localIdx];
}

void updateSubblockAndTileMinDepth(uint gtid)
{
    if (gtid < 32u)
    {
        let sbX = (gtid & 3u) * 8u;
        let sbY = (gtid >> 2u) * 4u;
        var minD = 0xFFFFFFFFu;
        for (uint dy = 0u; dy < 4u; ++dy)
        {
            for (uint dx = 0u; dx < 8u; ++dx)
            {
                let localIdx = (sbY + dy) * 32u + (sbX + dx);
#if USE_SHARED_INT64_ATOMICS
                let dBits = uint(g_TileVis[localIdx] >> 32ULL);
#else
                let dBits = g_TileDepth[localIdx];
#endif
                minD = min(minD, dBits);
            }
        }
        g_SubblockMinDepth[gtid] = minD;
    }
    GroupMemoryBarrierWithGroupSync();
    if (gtid == 0u)
    {
        var tileMin = 0xFFFFFFFFu;
        [unroll]
        for (uint sb = 0u; sb < 32u; ++sb)
        {
            tileMin = min(tileMin, g_SubblockMinDepth[sb]);
        }
        g_TileMinDepth = tileMin;
    }
    GroupMemoryBarrierWithGroupSync();
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterLarrabeeMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let numTilesX = frame.viewportAndTiles.z;

    let work = uActiveTileWorkList[wgid.x];
    let tileId = work.tileId;
    let tileOriginX = (tileId % numTilesX) * kTileW;
    let tileOriginY = (tileId / numTilesX) * kTileH;
    let isSplit = isSplitTileWorkItem(work);

    if (gtid == 0u)
    {
        g_WgSharedAtomics = 0u;
        g_WgCutoutMaskHits = 0u;
        g_WgEarlyZPruned = 0u;
        g_WgSlotsTested = 0u;
        g_WgSlotsAccepted = 0u;
    }

    // 1. Preload global visBuffer into 8 KiB shared memory (Spec 4.4).
    for (uint i = gtid; i < 1024u; i += 128u)
    {
        let lx = i & 31u;
        let ly = i >> 5u;
        let px = tileOriginX + lx;
        let py = tileOriginY + ly;
        let entry = (px < width && py < height)
            ? uVisBuffer[py * width + px]
            : EMPTY_VIS_ENTRY;
#if USE_SHARED_INT64_ATOMICS
        g_TileVis[i] = entry;
#else
        g_TileDepth[i] = uint(entry >> 32ULL);
        g_TilePrimId[i] = uint(entry & 0xFFFFFFFFULL);
#endif
    }
    GroupMemoryBarrierWithGroupSync();
    updateSubblockAndTileMinDepth(gtid);

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    let subblockId = laneId; // 32 subblocks (4x8 grid of 8x4 pixels)
    let sbOrigin = float2(
        float(tileOriginX + (subblockId & 3u) * 8u),
        float(tileOriginY + (subblockId >> 2u) * 4u)
    );

    var localSharedAtomics = 0u;
    var localMaskHits = 0u;
    var localEarlyZPruned = 0u;
    var localSlotsTested = 0u;
    var localSlotsAccepted = 0u;

    // 2. Two-Pass Opaque-before-Cutout (subpass 0 = Opaque, subpass 1 = Cutout).
    for (uint subpass = 0u; subpass < 2u; ++subpass)
    {
        if (subpass == 1u)
        {
            updateSubblockAndTileMinDepth(gtid);
        }

        for (uint batchStart = 0u; batchStart < work.quadCount; batchStart += kRasterBatchSize)
        {
            let batchCount = min(kRasterBatchSize, work.quadCount - batchStart);

            // Cooperatively load batch into groupshared memory.
            if (gtid < batchCount)
            {
                let quadIdx = uTileQuadIndices[work.quadOffset + batchStart + gtid];
                g_Batch[gtid] = uRasterQuads[quadIdx];
                g_BatchMasks[gtid] = 0u;
            }
            GroupMemoryBarrierWithGroupSync();

            // Classify 32 subblocks per quad across the 4 warps.
            for (uint q = warpId; q < batchCount; q += 4u)
            {
                let rq = g_Batch[q];
                let layer = getRasterRenderLayer(rq);
                let matchPass = (subpass == 0u)
                    ? (layer == RENDER_LAYER_OPAQUE)
                    : (layer == RENDER_LAYER_CUTOUT);
                let maxZBits = asuint(clamp(rq.maxNdcZ, 0.0, 1.0));
                var covered = false;
                if (matchPass && maxZBits > g_TileMinDepth)
                {
                    if (maxZBits <= g_SubblockMinDepth[subblockId])
                    {
                        localEarlyZPruned++;
                    }
                    else
                    {
                        covered = testSubblockEdges8x4(rq, sbOrigin);
                    }
                }
                else if (matchPass)
                {
                    localEarlyZPruned++;
                }

                let mask = WaveActiveBallot(covered).x;
                if (laneId == 0u)
                {
                    g_BatchMasks[q] = mask;
                    localSlotsTested += 32u;
                    localSlotsAccepted += countbits(mask);
                }
            }
            GroupMemoryBarrierWithGroupSync();

            // Rasterize surviving subblocks.
            for (uint q = 0u; q < batchCount; ++q)
            {
                var sbMask = g_BatchMasks[q];
                if (sbMask == 0u)
                {
                    continue;
                }
                let rq = g_Batch[q];

                // Warp-striped subblock distribution (1 warp per 8x4 = 32-pixel subblock).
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
                        let py = tileOriginY + ly;
                        if (px < width && py < height)
                        {
                            let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                            if (testFiveEdges(rq, p))
                            {
                                let revZ = clamp(dot(rq.depthPlane, p), 0.0, 1.0);
                                let localIdx = ly * 32u + lx;
                                let packed = packVis64(revZ, rq.primId);

#if USE_SHARED_INT64_ATOMICS
                                let passesEarlyZ = revZ > 0.0 && packed > g_TileVis[localIdx];
#else
                                let zBits = asuint(revZ);
                                let passesEarlyZ = revZ > 0.0 && zBits > g_TileDepth[localIdx];
#endif
                                if (passesEarlyZ)
                                {
                                    var passesAlpha = true;
                                    if (subpass == 1u)
                                    {
                                        let gq = loadGeneralQuadForPrim(rq.primId);
                                        float2 duvDx;
                                        float2 duvDy;
                                        let quadUv = solveScreenToPlaneUv(
                                            rq.invH_row0, rq.invH_row1, rq.invH_row2, p.xy, duvDx, duvDy);
                                        let maskId = getCutoutMaskId(gq, uMaterials);
                                        let maskRes = testCutoutAlphaMask(uCutoutAlphaMasks, maskId, quadUv);
                                        if (maskRes == CUTOUT_MASK_EMPTY)
                                        {
                                            localMaskHits++;
                                            passesAlpha = false;
                                        }
                                        else if (maskRes == CUTOUT_MASK_OPAQUE)
                                        {
                                            localMaskHits++;
                                        }
                                        else
                                        {
                                            float2 texUv;
                                            float2 dtexDx;
                                            float2 dtexDy;
                                            evalAffineUvAndDerivs(
                                                gq.uvOrigin, gq.uvAxisU, gq.uvAxisV,
                                                quadUv, duvDx, duvDy, texUv, dtexDx, dtexDy);
                                            let texSlot = getGeneralTextureSlot(gq);
                                            let cutoffMode = getGeneralAlphaCutoffMode(gq);
                                            let threshold = cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5;
                                            let alpha = texSlot == 0u
                                                ? uBlockAtlas.SampleGrad(texUv, dtexDx, dtexDy).a
                                                : g_Textures[NonUniformResourceIndex(texSlot)].SampleGrad(texUv, dtexDx, dtexDy).a;
                                            passesAlpha = alpha >= threshold;
                                        }
                                    }

                                    if (passesAlpha)
                                    {
#if USE_SHARED_INT64_ATOMICS
                                        uint64_t prev = 0ULL;
                                        InterlockedMax(g_TileVis[localIdx], packed, prev);
                                        localSharedAtomics++;
#else
                                        // Disjoint subblock ownership per warp guarantees no pixel race.
                                        g_TileDepth[localIdx] = asuint(revZ);
                                        g_TilePrimId[localIdx] = rq.primId;
                                        localSharedAtomics++;
#endif
                                    }
                                }
                            }
                        }
                    }
                    sbIdx++;
                }
#if !USE_SHARED_INT64_ATOMICS
                GroupMemoryBarrierWithGroupSync();
#endif
            }
            GroupMemoryBarrierWithGroupSync();
        }
    }

    // 3. Dual-mode writeout (Spec 4.4 & 5.3).
    for (uint i = gtid; i < 1024u; i += 128u)
    {
        let lx = i & 31u;
        let ly = i >> 5u;
        let px = tileOriginX + lx;
        let py = tileOriginY + ly;
        if (px < width && py < height)
        {
            let pixelIdx = py * width + px;
#if USE_SHARED_INT64_ATOMICS
            let entry = g_TileVis[i];
#else
            let entry = (uint64_t(g_TileDepth[i]) << 32ULL) | uint64_t(g_TilePrimId[i]);
#endif
            if (isSplit)
            {
                writeVisMaxPrechecked(uVisBuffer, pixelIdx, entry);
            }
            else
            {
                uVisBuffer[pixelIdx] = entry;
            }
        }
    }

    // 4. Wave-summed diagnostic flush (1 global atomic per WG).
    let wAtomics = WaveActiveSum(localSharedAtomics);
    let wMaskHits = WaveActiveSum(localMaskHits);
    let wEarlyZ = WaveActiveSum(localEarlyZPruned);
    let wTested = WaveActiveSum(localSlotsTested);
    let wAccepted = WaveActiveSum(localSlotsAccepted);
    if (WaveIsFirstLane())
    {
        uint dummy = 0u;
        InterlockedAdd(g_WgSharedAtomics, wAtomics, dummy);
        InterlockedAdd(g_WgCutoutMaskHits, wMaskHits, dummy);
        InterlockedAdd(g_WgEarlyZPruned, wEarlyZ, dummy);
        InterlockedAdd(g_WgSlotsTested, wTested, dummy);
        InterlockedAdd(g_WgSlotsAccepted, wAccepted, dummy);
    }
    GroupMemoryBarrierWithGroupSync();
    if (gtid == 0u)
    {
        uint dummy = 0u;
        if (g_WgSharedAtomics > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_RASTER_SHARED_ATOMICS], g_WgSharedAtomics, dummy);
        }
        if (g_WgCutoutMaskHits > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_CUTOUT_MASK_HITS], g_WgCutoutMaskHits, dummy);
        }
        if (g_WgEarlyZPruned > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_EARLYZ_PRUNED], g_WgEarlyZPruned, dummy);
        }
        if (g_WgSlotsTested > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_TESTED], g_WgSlotsTested, dummy);
        }
        if (g_WgSlotsAccepted > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_ACCEPTED], g_WgSlotsAccepted, dummy);
        }
    }
}
