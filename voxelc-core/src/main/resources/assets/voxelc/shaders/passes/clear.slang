module clear;

import common.config;
import common.v2_types;
import common.visibility;

// Pass 0: Clear unified 64-bit visBuffer, tile counters, setup counts, indirect args,
// and diagnostic counters (seeding [15] minActiveTileQuads and [16] heaviestTileId to 0xFFFFFFFF)
// (Spec 3.3, 3.4, 4.4, 5.3).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] VisBufferRW uVisBuffer;
[[vk::binding(2, 0)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(3, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(4, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint4> uIndirectArgs;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(7, 0)]] RWStructuredBuffer<uint> uOccludedQuads;

[shader("compute")]
[numthreads(kClearLocalX, 1, 1)]
void clearMain(uint3 tid : SV_DispatchThreadID)
{
    let idx = tid.x;
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let totalPixels = width * height;
    let totalTiles = frame.viewportAndTiles.z * frame.viewportAndTiles.w;

    if (idx < totalPixels)
    {
        let px = idx % width;
        let py = idx / width;
        writeVisPixel(uVisBuffer, uint2(px, py), width, EMPTY_VIS_ENTRY);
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

    if (idx < 4u)
    {
        uSetupCountBuf[idx] = 0u;
    }

    if (idx == 0u)
    {
        uOccludedQuads[0] = 0u;
    }

    let indirectCount = 4u + frame.hiZParams.y;
    if (idx < indirectCount)
    {
        uIndirectArgs[idx] = uint4(0u, 1u, 1u, 0u);
    }
}
