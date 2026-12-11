module clear;

import common.config;
import common.v2_types;
import common.visibility;
import common.frame_bindings;

// Pass 0: Clear unified 64-bit visBuffer, tile counters, setup counts, indirect args,
// and diagnostic counters (seeding [15] minActiveTileQuads and [16] heaviestTileId to 0xFFFFFFFF)
// (Spec 3.3, 3.4, 4.4, 5.3).

[[vk::binding(0, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(4, 1)]] RWStructuredBuffer<uint4> uIndirectArgs;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(6, 1)]] RWStructuredBuffer<uint2> uOccludedQuads;

[shader("compute")]
[numthreads(kClearLocalX, 1, 1)]
void clearMain(uint3 tid : SV_DispatchThreadID)
{
    let idx = tid.x;
    let frame = uFrame;
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let totalTiles = frame.viewportAndTiles.z * frame.viewportAndTiles.w;

    if ((frame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) == 0u)
    {
        clearVisEntry(uVisBuffer, idx, width, height, totalTiles);
    }
    else
    {
        let roi = decodeFrameTileRoi(frame);
        let roiW = roi.z - roi.x + 1u;
        let roiH = roi.w - roi.y + 1u;
        let roiTiles = roiW * roiH;
        if (idx < (roiTiles << 10u))
        {
            let roiTileOrd = idx >> 10u;
            let rty = roiTileOrd / roiW;
            let rtx = roiTileOrd - rty * roiW;
            let tileId = (roi.y + rty) * frame.viewportAndTiles.z + (roi.x + rtx);
            clearVisTileEntry(uVisBuffer, tileId, idx & 1023u);
        }
    }

    if (idx < totalTiles * 2u)
    {
        uTileCounts[idx] = 0u;
    }

    if (idx < totalTiles)
    {
        uTileTotalCounts[idx] = 0u;
    }

    if (idx < 20u)
    {
        // Spec 3.3 & 5.3: seed [15] and [16] with 0xFFFFFFFF sentinel.
        uDiagCounters[idx] = (idx == DIAG_MIN_ACTIVE_TILE_QUADS || idx == DIAG_HEAVIEST_TILE_ID)
            ? kNoTileSentinel
            : 0u;
    }

    if (idx < 6u)
    {
        uSetupCountBuf[idx] = 0u;
    }

    if (idx == 0u)
    {
        uOccludedQuads[0] = uint2(0u, 0u);
    }

    let indirectCount = 9u + frame.hiZParams.y;
    if (idx < indirectCount)
    {
        uIndirectArgs[idx] = uint4(0u, 1u, 1u, 0u);
    }
}
