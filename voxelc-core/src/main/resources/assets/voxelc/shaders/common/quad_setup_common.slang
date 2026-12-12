module quad_setup_common;

import common.config;
import common.v2_types;
import common.subgroup_ballot;
__exported import common.quad_clip_homography;
__exported import common.micro_quad_raster;

// Shared tile-bin allocation, wave-coalesced tile counting, and setup scatter helpers
// for quad_setup, quad_setup_general, and quad_setup_dynamic (Spec 2.5, 4.4, 6.1).

uint allocateBinSetupSlot(
    uint maxSetupQuads,
    RWStructuredBuffer<uint> setupCountBuf)
{
    let laneCount = WaveActiveCountBits(true);
    uint setupBase = 0u;
    if (WaveIsFirstLane())
    {
        InterlockedAdd(setupCountBuf[0], laneCount, setupBase);
    }
    return WaveReadLaneFirst(setupBase) + WavePrefixCountBits(true);
}

uint recordTileBins(
    uint setupIdx,
    uint4 viewportAndTiles,
    int4 pixelRect,
    uint binLayer,
    uint payloadHi8,
    uint renderLayer,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    let numTilesX = viewportAndTiles.z;
    let totalTiles = numTilesX * viewportAndTiles.w;
    let tx0 = uint(pixelRect.x) >> kTileWShift;
    let ty0 = uint(pixelRect.y) >> kTileHShift;
    let tx1 = uint(pixelRect.z) >> kTileWShift;
    let ty1 = uint(pixelRect.w) >> kTileHShift;

    quadTileRects[setupIdx] = uint4(tx0, ty0, tx1, (ty1 & 0xFFFFu) | ((binLayer & 0xFFFFu) << 16u));

    let binBase = binLayer * totalTiles;
    let tileRefs = (tx1 - tx0 + 1u) * (ty1 - ty0 + 1u);
    let isGeneralOpaque = (binLayer == 0u) && (unpackPayloadStreamType(payloadHi8) != PRIM_STREAM_STATIC_VOXEL);
    let isCutoutBin0 = (binLayer == 0u) && (renderLayer == RENDER_LAYER_CUTOUT);
    let tileFlags = (isGeneralOpaque ? kTileFlagHasGeneral : 0u) | (isCutoutBin0 ? kTileFlagHasCutout : 0u);

    let isSingleTile = (tx0 == tx1) && (ty0 == ty1);
    let singleTileIdx = ty0 * numTilesX + tx0;
    let singleTileKey = binBase + singleTileIdx;
    if (WaveActiveAllTrue(isSingleTile) && WaveActiveAllEqual(singleTileKey))
    {
        let waveCount = WaveActiveCountBits(true);
        let combinedFlags = WaveActiveBitOr(tileFlags);
        if (WaveIsFirstLane())
        {
            InterlockedAdd(tileCounts[singleTileKey], waveCount);
            if (combinedFlags != 0u && (tileTotalCounts[singleTileIdx] & combinedFlags) != combinedFlags)
            {
                InterlockedOr(tileTotalCounts[singleTileIdx], combinedFlags);
            }
        }
        return 1u;
    }

    if (WaveActiveAnyTrue(isSingleTile))
    {
        wavePeelAddTileCountsAndFlags(
            isSingleTile, singleTileKey, singleTileIdx, tileFlags,
            tileCounts, tileTotalCounts);
        if (isSingleTile)
        {
            return 1u;
        }
    }

    for (uint ty = ty0; ty <= ty1; ++ty)
    {
        for (uint tx = tx0; tx <= tx1; ++tx)
        {
            let tileIdx = ty * numTilesX + tx;
            InterlockedAdd(tileCounts[binBase + tileIdx], 1u);
            if (tileFlags != 0u)
            {
                InterlockedOr(tileTotalCounts[tileIdx], tileFlags);
            }
        }
    }
    return tileRefs;
}

void flushBinWaveCounters(
    bool validLane,
    uint tileRefs,
    uint hiZMode,
    uint binLayer,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> diagCounters)
{
    let laneCount = WaveActiveCountBits(true);
    let validCount = WaveActiveCountBits(validLane);
    let ovCount = laneCount - validCount;
    let tileRefsSum = WaveActiveSum(tileRefs);
    let hasPhase2Bin1 = WaveActiveAnyTrue(validLane && hiZMode == 2u && binLayer == 1u);
    if (WaveIsFirstLane())
    {
        if (validCount > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_RASTERIZED_QUADS], validCount);
        }
        if (tileRefsSum > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_BINNED_QUADS], tileRefsSum);
            InterlockedAdd(diagCounters[DIAG_TOTAL_TILE_QUADS_SUM], tileRefsSum);
        }
        if (ovCount > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_SETUP_OVERFLOWS], ovCount);
        }
        if (hasPhase2Bin1)
        {
            setupCountBuf[2] = 1u;
        }
    }
}

public void emitQuadToBin(
    uint maxSetupQuadsRaw,
    uint4 viewportAndTiles,
    uint hiZMode,
    RasterQuad rq,
    int4 pixelRect,
    uint binLayer,
    RWStructuredBuffer<RasterQuad> rasterQuads,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let maxSetupQuads = min(maxSetupQuadsRaw, kMaxRasterQuads);
    let setupIdx = allocateBinSetupSlot(maxSetupQuads, setupCountBuf);
    let microReserved = min(setupCountBuf[4], maxSetupQuads);
    let validLane = setupIdx < (maxSetupQuads - microReserved);

    uint tileRefs = 0u;
    if (validLane)
    {
        rasterQuads[setupIdx] = rq;
        tileRefs = recordTileBins(
            setupIdx, viewportAndTiles, pixelRect, binLayer,
            unpackRasterPayloadHi8(rq), getRasterRenderLayer(rq),
            quadTileRects, tileCounts, tileTotalCounts);
    }

    flushBinWaveCounters(validLane, tileRefs, hiZMode, binLayer, setupCountBuf, diagCounters);
}

public void emitHomographyQuadToBin(
    uint maxSetupQuadsRaw,
    uint4 viewportAndTiles,
    uint hiZMode,
    QuadHomography h,
    uint binLayer,
    RWStructuredBuffer<RasterQuad> rasterQuads,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let maxSetupQuads = min(maxSetupQuadsRaw, kMaxRasterQuads);
    let setupIdx = allocateBinSetupSlot(maxSetupQuads, setupCountBuf);
    let microReserved = min(setupCountBuf[4], maxSetupQuads);
    let validLane = setupIdx < (maxSetupQuads - microReserved);

    uint tileRefs = 0u;
    if (validLane)
    {
        rasterQuads[setupIdx] = buildRasterQuadFromHomography(h);
        tileRefs = recordTileBins(
            setupIdx, viewportAndTiles, h.pixelRect, binLayer,
            h.payloadHi8, h.rasterFlags & 0x3u,
            quadTileRects, tileCounts, tileTotalCounts);
    }

    flushBinWaveCounters(validLane, tileRefs, hiZMode, binLayer, setupCountBuf, diagCounters);
}
