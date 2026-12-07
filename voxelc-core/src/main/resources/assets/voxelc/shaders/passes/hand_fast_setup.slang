module hand_fast_setup;

import common.config;
import common.v2_types;
import common.quad_setup_common;
import common.frame_bindings;

// Dedicated First-Person Hand fast-path Pass A (dynamicQuadCount <= 256, shaded modes):
// Clips dynamic hand quads into uRasterQuads[idx], builds per-32x32-tile quad bitmasks
// in uTileQuadIndices, and atomically appends active tiles to uActiveTileWorkList +
// uIndirectArgs[0] = (activeTiles, 16, 1) using wave-coalesced allocation.

struct HandFastSetupPushConstants
{
    uint dynamicQuadCount;
    uint dynamicQuadOffset;
};

[[vk::push_constant]] ConstantBuffer<HandFastSetupPushConstants> pc;

[[vk::binding(0, 1)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(4, 1)]] RWStructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uIndirectArgs;
[[vk::binding(6, 1)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(7, 1)]] RWStructuredBuffer<uint> uDiagCounters;

void markHandTileWave(
    bool hasTile,
    uint tileIdx,
    uint qIdx,
    uint wordsPerTile,
    uint tileFlags,
    uint maxWorkItemsPerBin,
    inout uint newActiveTiles)
{
    var isNewTile = false;
    if (hasTile)
    {
        uint prevMask = 0u;
        InterlockedOr(
            uTileQuadIndices[tileIdx * wordsPerTile + (qIdx >> 5u)],
            1u << (qIdx & 31u),
            prevMask);
        if (wordsPerTile == 1u)
        {
            isNewTile = (prevMask == 0u);
        }
        else if (prevMask == 0u)
        {
            uint prevFlag = 0u;
            InterlockedOr(uTileCounts[tileIdx], 1u, prevFlag);
            isNewTile = (prevFlag == 0u);
        }
        if (kEnableDiagCounters != 0u)
        {
            InterlockedAdd(uTileTotalCounts[tileIdx], 1u);
            if (tileFlags != 0u)
            {
                InterlockedOr(uTileTotalCounts[tileIdx], tileFlags);
            }
        }
    }

    let newCount = WaveActiveCountBits(isNewTile);
    if (newCount > 0u)
    {
        uint waveBase = 0u;
        if (WaveIsFirstLane())
        {
            InterlockedAdd(uIndirectArgs[0], newCount, waveBase);
        }
        let base = WaveReadLaneFirst(waveBase);
        let prefix = WavePrefixCountBits(isNewTile);
        if (isNewTile)
        {
            let workIdx = base + prefix;
            if (workIdx < maxWorkItemsPerBin)
            {
                TileWorkItem item;
                item.tileId = tileIdx;
                item.quadOffset = 0u;
                item.quadCount = 0u;
                item.flags = 0u;
                uActiveTileWorkList[workIdx] = item;
            }
            newActiveTiles++;
        }
    }
}

[shader("compute")]
[numthreads(64, 1, 1)]
void handFastSetupMain(uint3 tid : SV_DispatchThreadID)
{
    let idx = tid.x;
    let frame = uFrame[0];
    let quadCount = pc.dynamicQuadCount;
    let wordsPerTile = max((quadCount + 31u) >> 5u, 1u);

    var valid = (idx < quadCount);
    uint tx0 = 0u;
    uint ty0 = 0u;
    uint tx1 = 0u;
    uint ty1 = 0u;
    uint tileFlags = 0u;

    if (valid)
    {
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
            valid = false;
        }
        else
        {
            applyDepthBiasTierToHomography(setup, getGeneralDepthBiasTier(gq));
            uRasterQuads[idx] = buildRasterQuadFromHomography(setup);

            let rect = setup.pixelRect;
            tx0 = uint(rect.x) >> kTileWShift;
            ty0 = uint(rect.y) >> kTileHShift;
            tx1 = uint(rect.z) >> kTileWShift;
            ty1 = uint(rect.w) >> kTileHShift;
            let isBin0 = (renderLayer != RENDER_LAYER_TRANSLUCENT);
            tileFlags = (isBin0 ? kTileFlagHasGeneral : 0u)
                | (renderLayer == RENDER_LAYER_CUTOUT ? kTileFlagHasCutout : 0u);
        }
    }

    if (!WaveActiveAnyTrue(valid))
    {
        return;
    }

    let numTilesX = frame.viewportAndTiles.z;
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));
    let spanX = valid ? (tx1 - tx0 + 1u) : 0u;
    let tileRefs = valid ? (spanX * (ty1 - ty0 + 1u)) : 0u;

    let validCount = WaveActiveCountBits(valid);
    let tileRefsSum = WaveActiveSum(tileRefs);
    if (WaveIsFirstLane())
    {
        if (validCount > 0u)
        {
            InterlockedAdd(uSetupCountBuf[0], validCount);
            InterlockedAdd(uDiagCounters[DIAG_RASTERIZED_QUADS], validCount);
        }
        if (tileRefsSum > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_BINNED_QUADS], tileRefsSum);
            InterlockedAdd(uDiagCounters[DIAG_TOTAL_TILE_QUADS_SUM], tileRefsSum);
        }
    }

    var localNewActiveTiles = 0u;
    var needCoop = valid && (tileRefs >= kCoopBinTileThreshold);
    let coopCount = WaveActiveCountBits(needCoop);
    if (coopCount > 0u)
    {
        let myLane = WaveGetLaneIndex();
        let activeRank = WavePrefixCountBits(true);
        let activeCount = WaveActiveCountBits(true);
        for (uint iter = 0u; iter < coopCount; ++iter)
        {
            let ownerLane = WaveActiveMin(needCoop ? myLane : 0xFFFFFFFFu);
            let isOwner = (myLane == ownerLane);
            let p0 = WaveActiveBitOr(isOwner ? (tx0 | (ty0 << 16u)) : 0u);
            let p1 = WaveActiveBitOr(isOwner ? (spanX | (idx << 16u)) : 0u);
            let cTileRefs = WaveActiveBitOr(isOwner ? tileRefs : 0u);
            let cFlags = WaveActiveBitOr(isOwner ? tileFlags : 0u);
            let cTx0 = p0 & 0xFFFFu;
            let cTy0 = p0 >> 16u;
            let cSpanX = p1 & 0xFFFFu;
            let cQIdx = p1 >> 16u;

            let stepY = activeCount / cSpanX;
            let stepX = activeCount - stepY * cSpanX;
            let tileStep = stepY * numTilesX + stepX;
            let wrapStep = numTilesX - cSpanX;

            let initDy = activeRank / cSpanX;
            var dx = activeRank - initDy * cSpanX;
            var tileIdx = (cTy0 + initDy) * numTilesX + (cTx0 + dx);
            let maxIters = (cTileRefs + activeCount - 1u) / activeCount;
            for (uint step = 0u; step < maxIters; ++step)
            {
                let t = activeRank + step * activeCount;
                let hasT = (t < cTileRefs);
                markHandTileWave(hasT, tileIdx, cQIdx, wordsPerTile, cFlags, maxWorkItemsPerBin, localNewActiveTiles);
                dx += stepX;
                tileIdx += tileStep;
                if (dx >= cSpanX)
                {
                    dx -= cSpanX;
                    tileIdx += wrapStep;
                }
            }
            if (isOwner)
            {
                needCoop = false;
                valid = false;
            }
        }
    }

    if (valid)
    {
        for (uint ty = ty0; ty <= ty1; ++ty)
        {
            for (uint tx = tx0; tx <= tx1; ++tx)
            {
                let tileIdx = ty * numTilesX + tx;
                uint prevMask = 0u;
                InterlockedOr(
                    uTileQuadIndices[tileIdx * wordsPerTile + (idx >> 5u)],
                    1u << (idx & 31u),
                    prevMask);
                var isNew = false;
                if (wordsPerTile == 1u)
                {
                    isNew = (prevMask == 0u);
                }
                else if (prevMask == 0u)
                {
                    uint prevFlag = 0u;
                    InterlockedOr(uTileCounts[tileIdx], 1u, prevFlag);
                    isNew = (prevFlag == 0u);
                }
                if (isNew)
                {
                    uint workIdx = 0u;
                    InterlockedAdd(uIndirectArgs[0], 1u, workIdx);
                    if (workIdx < maxWorkItemsPerBin)
                    {
                        TileWorkItem item;
                        item.tileId = tileIdx;
                        item.quadOffset = 0u;
                        item.quadCount = 0u;
                        item.flags = 0u;
                        uActiveTileWorkList[workIdx] = item;
                    }
                    localNewActiveTiles++;
                }
                if (kEnableDiagCounters != 0u)
                {
                    InterlockedAdd(uTileTotalCounts[tileIdx], 1u);
                    if (tileFlags != 0u)
                    {
                        InterlockedOr(uTileTotalCounts[tileIdx], tileFlags);
                    }
                }
            }
        }
    }

    let waveActiveTiles = WaveActiveSum(localNewActiveTiles);
    if (waveActiveTiles > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(uDiagCounters[DIAG_ACTIVE_TILES], waveActiveTiles);
    }
}
