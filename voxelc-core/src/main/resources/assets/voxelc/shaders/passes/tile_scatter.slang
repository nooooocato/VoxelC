module tile_scatter;

import common.config;
import common.v2_types;

// Pass 2b: Scatters RasterQuad indices into per-tile contiguous bins (Spec 3.4 & 4.4).
// In Phase 2 (hiZParams.x == 2), skips Bin 0 quads with quadIdx < setupCountBuf[1].

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(2, 0)]] StructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(3, 0)]] RWStructuredBuffer<uint> uTileCursors;
[[vk::binding(4, 0)]] RWStructuredBuffer<uint> uTileQuadIndices;

[shader("compute")]
[numthreads(64, 1, 1)]
void tileScatterMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame[0];
    let totalSetup = min(uSetupCountBuf[0], min(frame.binAndDebug.w, kMaxRasterQuads));
    let baseQuad = (frame.hiZParams.x == 2u && uSetupCountBuf[2] == 0u) ? uSetupCountBuf[1] : 0u;
    let quadIdx = baseQuad + tid.x;
    if (quadIdx >= totalSetup)
    {
        return;
    }

    let rect = uQuadTileRects[quadIdx];
    let tx0 = rect.x;
    let ty0 = rect.y;
    let tx1 = rect.z;
    let ty1 = rect.w & 0xFFFFu;
    let binLayer = (rect.w >> 16u) & 0xFFFFu;

    // Phase 2 skips Phase 1 Bin 0 quads (below watermark setupCountBuf[1]),
    // while re-scattering all Bin 1 translucent quads (Phase 1 + Phase 2) before raster_translucent.
    if (frame.hiZParams.x == 2u && binLayer == 0u && quadIdx < uSetupCountBuf[1])
    {
        return;
    }

    let numTilesX = frame.viewportAndTiles.z;
    let totalTiles = numTilesX * frame.viewportAndTiles.w;
    let maxIndicesPerBin = frame.binAndDebug.x;
    let cursorBase = binLayer * totalTiles;
    let indexBase = binLayer * maxIndicesPerBin;

    let isSingleTile = (tx0 == tx1) && (ty0 == ty1);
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
