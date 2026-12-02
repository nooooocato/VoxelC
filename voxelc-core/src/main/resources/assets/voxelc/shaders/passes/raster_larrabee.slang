module raster_larrabee;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;
#if LARRABEE_OPAQUE_ONLY == 0
import common.material_eval;
#endif

#ifndef LARRABEE_OPAQUE_ONLY
#define LARRABEE_OPAQUE_ONLY 0
#endif

// Pass 3: Larrabee 32x32 compute rasterizer (128 threads = 4 x Wave32) with:
//   - Preloaded global visBuffer into uint32 SoA (g_TileDepth + g_TilePrim)
//   - 2x2 checkerboard static warp-to-subblock ownership (zero shared atomics, zero per-quad barriers)
//   - Dual-PSO split: LARRABEE_OPAQUE_ONLY=1 strips cutout/texture bindings & branches for lower VGPRs
//   - Dual-mode writeout: plain store for normal tiles (isSplit==0),
//     Read-Before-Atomic 64-bit InterlockedMax for split heavy-tile chunks (isSplit==1)
// (Spec 3.4, 4.4, 5.3).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(2, 0)]] StructuredBuffer<uint> uTileOffsets;
[[vk::binding(3, 0)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(4, 0)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(5, 0)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(6, 0)]] VisBufferRW uVisBuffer;
#if LARRABEE_OPAQUE_ONLY == 1
[[vk::binding(7, 0)]] RWStructuredBuffer<uint> uDiagCounters;
#else
[[vk::binding(7, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(8, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(9, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(10, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(11, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(12, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(13, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];
#endif

groupshared uint g_TileDepth[1024];
groupshared uint g_TilePrim[1024];
groupshared uint g_SubblockMinDepth[32];
groupshared uint g_TileMinDepth;
groupshared RasterQuad g_Batch[kRasterBatchSize];
groupshared uint g_BatchMasks[kRasterBatchSize];
groupshared uint g_BatchTrivialMasks[kRasterBatchSize];
#if LARRABEE_OPAQUE_ONLY == 0
groupshared uint g_CutoutIndices[kCutoutCompactCap];
groupshared uint g_CutoutCount;
groupshared uint g_CutoutOverflow;
groupshared uint g_WgCutoutMaskHits;
#endif
groupshared uint g_WgWroteInInterval;
groupshared uint g_WgSharedAtomics;
groupshared uint g_WgEarlyZPruned;
groupshared uint g_WgSlotsTested;
groupshared uint g_WgSlotsAccepted;
groupshared uint g_DirtySbMask;

#if LARRABEE_OPAQUE_ONLY == 0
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
#endif

void updateSubblockAndTileMinDepth(
    uint gtid,
    uint laneId,
    uint warpSubblockMask
)
{
    if (ActiveSubgroupMath.isWave32())
    {
        var mask = warpSubblockMask;
        while (mask != 0u)
        {
            let sb = firstbitlow(mask);
            mask &= (mask - 1u);
            let dBits = g_TileDepth[sb * 32u + laneId];
            let sbMin = WaveActiveMin(dBits);
            if (laneId == 0u)
            {
                g_SubblockMinDepth[sb] = sbMin;
            }
        }
        GroupMemoryBarrierWithGroupSync();
        if (gtid < 32u)
        {
            let tileMin = WaveActiveMin(g_SubblockMinDepth[gtid]);
            if (gtid == 0u)
            {
                g_TileMinDepth = tileMin;
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
    else
    {
        // Conservative fallback for non-Wave32 GPUs (e.g., ARM Mali Wave16, Adreno Wave64).
        if (gtid < 32u)
        {
            let sb = gtid;
            var minD = 0xFFFFFFFFu;
            for (uint lane = 0u; lane < 32u; ++lane)
            {
                let dBits = g_TileDepth[sb * 32u + lane];
                minD = min(minD, dBits);
            }
            g_SubblockMinDepth[sb] = minD;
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
}

void classifyBatch(
    uint warpId,
    uint laneId,
    uint subblockId,
    float2 sbOrigin,
    uint batchCount,
    uint targetLayer,
    inout uint localEarlyZPruned,
    inout uint localSlotsTested,
    inout uint localSlotsAccepted
)
{
    for (uint q = warpId; q < batchCount; q += 4u)
    {
        let rq = g_Batch[q];
        if (getRasterRenderLayer(rq) != targetLayer)
        {
            continue;
        }

        let maxZBits = asuint(clamp(rq.maxNdcZ, 0.0, 1.0));
        var covered = false;
        var trivial = false;
        if (maxZBits > g_TileMinDepth)
        {
            if (maxZBits <= g_SubblockMinDepth[subblockId])
            {
                localEarlyZPruned++;
            }
            else
            {
                covered = testSubblockEdges8x4WithTrivial(rq, sbOrigin, trivial);
            }
        }
        else
        {
            localEarlyZPruned++;
        }

        if (ActiveSubgroupMath.isWave32())
        {
            let mask = WaveActiveBallot(covered).x;
            let trivialMask = WaveActiveBallot(trivial).x;
            if (laneId == 0u)
            {
                g_BatchMasks[q] = mask;
                g_BatchTrivialMasks[q] = trivialMask;
                localSlotsTested += 32u;
                localSlotsAccepted += countbits(mask);
            }
        }
        else
        {
            if (covered)
            {
                InterlockedOr(g_BatchMasks[q], 1u << subblockId);
                localSlotsAccepted++;
            }
            if (trivial)
            {
                InterlockedOr(g_BatchTrivialMasks[q], 1u << subblockId);
            }
            if (laneId == 0u)
            {
                localSlotsTested += 32u;
            }
        }
    }
}

void rasterizeBatch(
    uint laneId,
    uint tileOriginX,
    uint tileOriginY,
    uint width,
    uint height,
    uint batchCount,
    uint warpSubblockMask,
    bool isCutoutPass,
    inout uint localSharedAtomics,
    inout uint localMaskHits,
    inout bool wroteAnyPixel,
    inout uint dirtySbMask
)
{
    let isWave32 = ActiveSubgroupMath.isWave32();
    for (uint q = 0u; q < batchCount; ++q)
    {
        var sbMask = g_BatchMasks[q] & warpSubblockMask;
        if (sbMask == 0u)
        {
            continue;
        }
        let rq = g_Batch[q];
        let trivialMask = g_BatchTrivialMasks[q];

        // Static 2x2 checkerboard ownership: each warp owns 8 permanently disjoint subblocks.
        while (sbMask != 0u)
        {
            let sb = firstbitlow(sbMask);
            sbMask &= (sbMask - 1u);
            var sbWrote = false;
            let isTrivial = ((trivialMask >> sb) & 1u) != 0u;

            let lx = (sb & 3u) * 8u + (laneId & 7u);
            let ly = (sb >> 2u) * 4u + (laneId >> 3u);
            let px = tileOriginX + lx;
            let py = tileOriginY + ly;
            if (px < width && py < height)
            {
                let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                if (isTrivial || testFiveEdges(rq, p))
                {
                    let revZ = clamp(dot(rq.depthPlane, p), 0.0, 1.0);
                    let revZBits = asuint(revZ);
                    let localIdx = sb * 32u + laneId;
                    let curDepth = g_TileDepth[localIdx];

                    if (revZ > 0.0 && (revZBits > curDepth || (revZBits == curDepth && rq.primId > g_TilePrim[localIdx])))
                    {
                        var passesAlpha = true;
#if LARRABEE_OPAQUE_ONLY == 0
                        if (isCutoutPass)
                        {
                            let gq = loadGeneralQuadForPrim(rq.primId);
                            float2 duvDx;
                            float2 duvDy;
                            let quadUv = solveScreenToPlaneUv(
                                rq.invH_row0, rq.invH_row1, rq.invH_row2, p.xy, duvDx, duvDy);

                            var maskRes = CUTOUT_MASK_INDETERMINATE;
                            if (!isGeneralLodCanStretch(gq)
                                && kEnableCutoutAlphaMask != 0u
                                && isCutoutMaskMip0(duvDx, duvDy))
                            {
                                let maskId = getCutoutMaskId(gq, uMaterials);
                                maskRes = testCutoutAlphaMask(uCutoutAlphaMasks, maskId, quadUv);
                            }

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
                                    quadUv, duvDx, duvDy, texUv, dtexDx, dtexDy, !isGeneralLodCanStretch(gq));
                                let texSlot = getGeneralTextureSlot(gq);
                                let cutoffMode = getGeneralAlphaCutoffMode(gq);
                                let threshold = cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5;
                                let alpha = texSlot == 0u
                                    ? uBlockAtlas.SampleGrad(texUv, dtexDx, dtexDy).a
                                    : g_Textures[NonUniformResourceIndex(texSlot)].SampleGrad(texUv, dtexDx, dtexDy).a;
                                passesAlpha = alpha >= threshold;
                            }
                        }
#endif

                        if (passesAlpha)
                        {
                            // Disjoint 2x2 checkerboard subblock ownership guarantees no pixel race.
                            g_TileDepth[localIdx] = revZBits;
                            g_TilePrim[localIdx] = rq.primId;
                            localSharedAtomics++;
                            wroteAnyPixel = true;
                            sbWrote = true;
                        }
                    }
                }
            }
            if (isWave32)
            {
                if (WaveActiveAnyTrue(sbWrote))
                {
                    dirtySbMask |= (1u << sb);
                }
            }
            else if (sbWrote)
            {
                dirtySbMask |= (1u << sb);
            }
        }
    }
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterLarrabeeMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let numTilesX = frame.viewportAndTiles.z;

#if LARRABEE_OPAQUE_ONLY == 1
    let work = uActiveTileWorkList[wgid.x];
#else
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));
    let work = uActiveTileWorkList[maxWorkItemsPerBin - 1u - wgid.x];
#endif
    let tileId = work.tileId;
    let tileOriginX = (tileId % numTilesX) * kTileW;
    let tileOriginY = (tileId / numTilesX) * kTileH;
    let isSplit = isSplitTileWorkItem(work);

    if (gtid == 0u)
    {
#if LARRABEE_OPAQUE_ONLY == 0
        g_CutoutCount = 0u;
        g_CutoutOverflow = 0u;
        g_WgCutoutMaskHits = 0u;
#endif
        g_WgWroteInInterval = 0u;
        g_WgSharedAtomics = 0u;
        g_WgEarlyZPruned = 0u;
        g_WgSlotsTested = 0u;
        g_WgSlotsAccepted = 0u;
        g_DirtySbMask = 0u;
    }

    // 1. Preload global visBuffer into uint32 SoA Subblock-Major shared memory (Spec 4.4).
    for (uint i = gtid; i < 1024u; i += 128u)
    {
        let sb = i >> 5u;
        let lane = i & 31u;
        let lx = (sb & 3u) * 8u + (lane & 7u);
        let ly = (sb >> 2u) * 4u + (lane >> 3u);
        let px = tileOriginX + lx;
        let py = tileOriginY + ly;
        let packedVis = (px < width && py < height)
            ? readVisPixelRW(uVisBuffer, uint2(px, py), width)
            : EMPTY_VIS_ENTRY;
        let slotIdx = sb * 32u + lane;
        g_TileDepth[slotIdx] = uint(packedVis >> 32ULL);
        g_TilePrim[slotIdx] = uint(packedVis & 0xFFFFFFFFULL);
    }
    GroupMemoryBarrierWithGroupSync();

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    let subblockId = laneId; // 32 subblocks (4x8 grid of 8x4 pixels)
    let warpSubblockMask = (0x05050505u << (warpId & 1u)) << ((warpId >> 1u) * 4u);
    let sbOrigin = float2(
        float(tileOriginX + (subblockId & 3u) * 8u),
        float(tileOriginY + (subblockId >> 2u) * 4u)
    );

    updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);

    var localSharedAtomics = 0u;
    var localMaskHits = 0u;
    var localEarlyZPruned = 0u;
    var localSlotsTested = 0u;
    var localSlotsAccepted = 0u;
    var dirtySbMask = 0u;

    // 2. Subpass 0: Opaque quads (with Cutout index compaction & periodic Early-Z refresh).
    uint batchIdx = 0u;
    for (uint batchStart = 0u; batchStart < work.quadCount; batchStart += kRasterBatchSize)
    {
        let batchCount = min(kRasterBatchSize, work.quadCount - batchStart);

        if (gtid < batchCount)
        {
            let quadIdx = uTileQuadIndices[work.quadOffset + batchStart + gtid];
            let rq = uRasterQuads[quadIdx];
            g_Batch[gtid] = rq;
            g_BatchMasks[gtid] = 0u;
            g_BatchTrivialMasks[gtid] = 0u;

#if LARRABEE_OPAQUE_ONLY == 0
            if (getRasterRenderLayer(rq) == RENDER_LAYER_CUTOUT)
            {
                uint dst = 0u;
                InterlockedAdd(g_CutoutCount, 1u, dst);
                if (dst < kCutoutCompactCap)
                {
                    g_CutoutIndices[dst] = quadIdx;
                }
                else
                {
                    g_CutoutOverflow = 1u;
                }
            }
#endif
        }
        GroupMemoryBarrierWithGroupSync();

        classifyBatch(
            warpId, laneId, subblockId, sbOrigin, batchCount, RENDER_LAYER_OPAQUE,
            localEarlyZPruned, localSlotsTested, localSlotsAccepted);
        GroupMemoryBarrierWithGroupSync();

        var wroteAnyPixel = false;
        rasterizeBatch(
            laneId, tileOriginX, tileOriginY, width, height, batchCount, warpSubblockMask,
            false, localSharedAtomics, localMaskHits, wroteAnyPixel, dirtySbMask);

        if (WaveActiveAnyTrue(wroteAnyPixel) && WaveIsFirstLane())
        {
            g_WgWroteInInterval = 1u;
        }
        GroupMemoryBarrierWithGroupSync();

        // Refresh g_SubblockMinDepth every 2 batches so small heavy-tile chunks don't run on stale depth.
        if ((batchIdx & 1u) == 1u && (batchStart + batchCount) < work.quadCount && g_WgWroteInInterval != 0u)
        {
            updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);
            if (gtid == 0u)
            {
                g_WgWroteInInterval = 0u;
            }
            GroupMemoryBarrierWithGroupSync();
        }
        batchIdx++;
    }

#if LARRABEE_OPAQUE_ONLY == 0
    // 3. Subpass 1: Cutout quads (skipped completely when g_CutoutCount == 0).
    if (g_CutoutCount > 0u)
    {
        updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);

        let useCompacted = (g_CutoutOverflow == 0u);
        let subpassCount = useCompacted ? min(g_CutoutCount, kCutoutCompactCap) : work.quadCount;

        for (uint batchStart = 0u; batchStart < subpassCount; batchStart += kRasterBatchSize)
        {
            let batchCount = min(kRasterBatchSize, subpassCount - batchStart);

            if (gtid < batchCount)
            {
                let quadIdx = useCompacted
                    ? g_CutoutIndices[batchStart + gtid]
                    : uTileQuadIndices[work.quadOffset + batchStart + gtid];
                g_Batch[gtid] = uRasterQuads[quadIdx];
                g_BatchMasks[gtid] = 0u;
                g_BatchTrivialMasks[gtid] = 0u;
            }
            GroupMemoryBarrierWithGroupSync();

            classifyBatch(
                warpId, laneId, subblockId, sbOrigin, batchCount, RENDER_LAYER_CUTOUT,
                localEarlyZPruned, localSlotsTested, localSlotsAccepted);
            GroupMemoryBarrierWithGroupSync();

            var unusedWrote = false;
            rasterizeBatch(
                laneId, tileOriginX, tileOriginY, width, height, batchCount, warpSubblockMask,
                true, localSharedAtomics, localMaskHits, unusedWrote, dirtySbMask);
            GroupMemoryBarrierWithGroupSync();
        }
    }
#endif

    // 4. Dual-mode writeout (Spec 4.4 & 5.3) — skip clean subblocks via dirtySbMask.
    if (ActiveSubgroupMath.isWave32())
    {
        if (laneId == 0u && dirtySbMask != 0u)
        {
            InterlockedOr(g_DirtySbMask, dirtySbMask);
        }
    }
    else if (dirtySbMask != 0u)
    {
        InterlockedOr(g_DirtySbMask, dirtySbMask);
    }
    GroupMemoryBarrierWithGroupSync();

    let dirtyMask = g_DirtySbMask;
    if (dirtyMask != 0u)
    {
        for (uint i = gtid; i < 1024u; i += 128u)
        {
            let sb = i >> 5u;
            if ((dirtyMask & (1u << sb)) == 0u)
            {
                continue;
            }
            let lane = i & 31u;
            let lx = (sb & 3u) * 8u + (lane & 7u);
            let ly = (sb >> 2u) * 4u + (lane >> 3u);
            let px = tileOriginX + lx;
            let py = tileOriginY + ly;
            if (px < width && py < height)
            {
                let coord = uint2(px, py);
                let slotIdx = sb * 32u + lane;
                let entry = (uint64_t(g_TileDepth[slotIdx]) << 32ULL) | uint64_t(g_TilePrim[slotIdx]);
                if (isSplit)
                {
                    writeVisMaxPrecheckedNoReturn(uVisBuffer, coord, width, entry);
                }
                else
                {
                    writeVisPixel(uVisBuffer, coord, width, entry);
                }
            }
        }
    }

    // 5. Wave-summed diagnostic flush (1 global atomic per WG).
    let wAtomics = WaveActiveSum(localSharedAtomics);
#if LARRABEE_OPAQUE_ONLY == 0
    let wMaskHits = WaveActiveSum(localMaskHits);
#endif
    let wEarlyZ = WaveActiveSum(localEarlyZPruned);
    let wTested = WaveActiveSum(localSlotsTested);
    let wAccepted = WaveActiveSum(localSlotsAccepted);
    if (WaveIsFirstLane())
    {
        InterlockedAdd(g_WgSharedAtomics, wAtomics);
#if LARRABEE_OPAQUE_ONLY == 0
        InterlockedAdd(g_WgCutoutMaskHits, wMaskHits);
#endif
        InterlockedAdd(g_WgEarlyZPruned, wEarlyZ);
        InterlockedAdd(g_WgSlotsTested, wTested);
        InterlockedAdd(g_WgSlotsAccepted, wAccepted);
    }
    GroupMemoryBarrierWithGroupSync();
    if (gtid == 0u)
    {
        if (g_WgSharedAtomics > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_RASTER_SHARED_ATOMICS], g_WgSharedAtomics);
        }
#if LARRABEE_OPAQUE_ONLY == 0
        if (g_WgCutoutMaskHits > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_CUTOUT_MASK_HITS], g_WgCutoutMaskHits);
        }
#endif
        if (g_WgEarlyZPruned > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_EARLYZ_PRUNED], g_WgEarlyZPruned);
        }
        if (g_WgSlotsTested > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_TESTED], g_WgSlotsTested);
        }
        if (g_WgSlotsAccepted > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_ACCEPTED], g_WgSlotsAccepted);
        }
    }
}
