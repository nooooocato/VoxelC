module tile_scatter;

import common.config;
import common.v2_types;
import common.subgroup_ballot;
import common.frame_bindings;

// Pass 2b: Scatters RasterQuad indices into per-tile contiguous bins (Spec 3.4 & 4.4).
// In Phase 2 (hiZParams.x == 2), skips Bin 0 quads with quadIdx < setupCountBuf[1].

[[vk::binding(0, 1)]] StructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uTileCursors;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uTileQuadIndices;

[shader("compute")]
[numthreads(64, 1, 1)]
void tileScatterMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame;
    let maxSetupQuads = min(frame.binAndDebug.w, kMaxRasterQuads);
    let microTotal = min(uSetupCountBuf[4], maxSetupQuads);
    let totalSetup = min(uSetupCountBuf[0], maxSetupQuads - microTotal);
    let baseQuad = (frame.hiZParams.x == 2u && uSetupCountBuf[2] == 0u) ? uSetupCountBuf[1] : 0u;
    let quadIdx = baseQuad + tid.x;
    var valid = quadIdx < totalSetup;

    uint tx0 = 0u;
    uint ty0 = 0u;
    uint tx1 = 0u;
    uint ty1 = 0u;
    uint binLayer = 0u;
    if (valid)
    {
        let rect = uQuadTileRects[quadIdx];
        tx0 = rect.x;
        ty0 = rect.y;
        tx1 = rect.z;
        ty1 = rect.w & 0xFFFFu;
        binLayer = (rect.w >> 16u) & 0xFFFFu;

        // Phase 2 skips Phase 1 Bin 0 quads (below watermark setupCountBuf[1]),
        // while re-scattering all Bin 1 translucent quads (Phase 1 + Phase 2) before raster_translucent.
        if (frame.hiZParams.x == 2u && binLayer == 0u && quadIdx < uSetupCountBuf[1])
        {
            valid = false;
        }
    }

    if (!WaveActiveAnyTrue(valid))
    {
        return;
    }

    let numTilesX = frame.viewportAndTiles.z;
    let totalTiles = numTilesX * frame.viewportAndTiles.w;
    let maxIndicesPerBin = frame.binAndDebug.x;
    let cursorBase = binLayer * totalTiles;
    let indexBase = binLayer * maxIndicesPerBin;

    let isSingleTile = valid && (tx0 == tx1) && (ty0 == ty1);
    let singleTileIdx = ty0 * numTilesX + tx0;
    let singleCursorKey = cursorBase + singleTileIdx;
    if (WaveActiveAllTrue(isSingleTile) && WaveActiveAllEqual(singleCursorKey))
    {
        let waveCount = WaveActiveCountBits(true);
        uint waveBaseSlot = 0u;
        if (WaveIsFirstLane())
        {
            InterlockedAdd(uTileCursors[singleCursorKey], waveCount, waveBaseSlot);
        }
        let slot = WaveReadLaneFirst(waveBaseSlot) + WavePrefixCountBits(true);
        if (slot < maxIndicesPerBin)
        {
            uTileQuadIndices[indexBase + slot] = quadIdx;
        }
        return;
    }

    let spanX = tx1 - tx0 + 1u;
    let tileRefs = valid ? (spanX * (ty1 - ty0 + 1u)) : 0u;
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
            let p1 = WaveActiveBitOr(isOwner ? (spanX | (binLayer << 16u)) : 0u);
            let cQuadIdx = WaveActiveBitOr(isOwner ? quadIdx : 0u);
            let cTileRefs = WaveActiveBitOr(isOwner ? tileRefs : 0u);
            let cTx0 = p0 & 0xFFFFu;
            let cTy0 = p0 >> 16u;
            let cSpanX = p1 & 0xFFFFu;
            let cBin = p1 >> 16u;
            let cCursorBase = cBin * totalTiles;
            let cIndexBase = cBin * maxIndicesPerBin;

            let stepY = activeCount / cSpanX;
            let stepX = activeCount - stepY * cSpanX;
            let tileStep = stepY * numTilesX + stepX;
            let wrapStep = numTilesX - cSpanX;

            let initDy = activeRank / cSpanX;
            var dx = activeRank - initDy * cSpanX;
            var tileIdx = (cTy0 + initDy) * numTilesX + (cTx0 + dx);
            for (uint idx = activeRank; idx < cTileRefs; idx += activeCount)
            {
                uint slot = 0u;
                InterlockedAdd(uTileCursors[cCursorBase + tileIdx], 1u, slot);
                if (slot < maxIndicesPerBin)
                {
                    uTileQuadIndices[cIndexBase + slot] = cQuadIdx;
                }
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

    if (!valid)
    {
        return;
    }

    let remSingleTile = (tx0 == tx1) && (ty0 == ty1);
    if (WaveActiveAnyTrue(remSingleTile))
    {
        wavePeelScatterSingleTile(
            remSingleTile, singleCursorKey, indexBase, quadIdx, maxIndicesPerBin,
            uTileCursors, uTileQuadIndices);
        if (remSingleTile)
        {
            return;
        }
    }

    for (uint ty = ty0; ty <= ty1; ++ty)
    {
        for (uint tx = tx0; tx <= tx1; ++tx)
        {
            let tileIdx = ty * numTilesX + tx;
            uint slot = 0u;
            InterlockedAdd(uTileCursors[cursorBase + tileIdx], 1u, slot);
            if (slot < maxIndicesPerBin)
            {
                uTileQuadIndices[indexBase + slot] = quadIdx;
            }
        }
    }
}
