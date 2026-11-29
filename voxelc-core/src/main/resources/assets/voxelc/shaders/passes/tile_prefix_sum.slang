module tile_prefix_sum;

import common.config;
import common.v2_types;

// Pass 2a: Dual-bin exclusive prefix sum, heavy-tile splitting into TileWorkItems,
// uniform-flow occupancy stats, and indirect dispatch argument emission (Spec 3.3, 3.4, 4.4, 5.3).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(2, 0)]] RWStructuredBuffer<uint> uTileOffsets;
[[vk::binding(3, 0)]] RWStructuredBuffer<uint> uTileCursors;
[[vk::binding(4, 0)]] RWStructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint4> uIndirectArgs;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(7, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(8, 0)]] StructuredBuffer<uint> uOccludedList;
[[vk::binding(9, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(10, 0)]] StructuredBuffer<uint> uOccludedQuads;

groupshared uint g_BlockCounts[256];
groupshared uint g_CarryOffset;
groupshared uint g_WorkItemCount;
groupshared uint g_MaxTileCount;
groupshared uint g_MinActiveTileCount;
groupshared uint g_ActiveTiles;
groupshared uint g_SplitHeavyTiles;

[shader("compute")]
[numthreads(256, 1, 1)]
void tilePrefixSumMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let binLayer = wgid.x; // 0 = Bin 0 (Opaque+Cutout), 1 = Bin 1 (Translucent)
    if (binLayer > 1u)
    {
        return;
    }

    let frame = uFrame[0];
    if (frame.hiZParams.x == 2u && binLayer == 1u && uSetupCountBuf[2] == 0u)
    {
        return;
    }
    let totalTiles = frame.viewportAndTiles.z * frame.viewportAndTiles.w;
    let maxIndicesPerBin = frame.binAndDebug.x;
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));
    let binBase = binLayer * totalTiles;
    let workBase = binLayer * maxWorkItemsPerBin;

    if (gtid == 0u)
    {
        g_CarryOffset = 0u;
        g_WorkItemCount = 0u;
        g_MaxTileCount = 0u;
        g_MinActiveTileCount = kNoTileSentinel;
        g_ActiveTiles = 0u;
        g_SplitHeavyTiles = 0u;
    }
    GroupMemoryBarrierWithGroupSync();

    let numBlocks = (totalTiles + 255u) >> 8u;
    for (uint block = 0u; block < numBlocks; ++block)
    {
        let tileId = (block << 8u) + gtid;
        let inRange = tileId < totalTiles;
        let count = inRange ? uTileCounts[binBase + tileId] : 0u;

        // Track Bin 0 occupancy using uniform-flow sentinel kNoTileSentinel (Spec 5.3).
        let activeCountForMin = (inRange && count > 0u) ? count : kNoTileSentinel;
        let waveMin = WaveActiveMin(activeCountForMin);
        let waveMax = WaveActiveMax(count);
        let waveActive = WaveActiveCountBits(inRange && count > 0u);
        if (WaveIsFirstLane())
        {
            uint dummy = 0u;
            if (waveMax > 0u)
            {
                InterlockedMax(g_MaxTileCount, waveMax, dummy);
            }
            if (waveMin != kNoTileSentinel)
            {
                InterlockedMin(g_MinActiveTileCount, waveMin, dummy);
            }
            if (waveActive > 0u)
            {
                InterlockedAdd(g_ActiveTiles, waveActive, dummy);
            }
        }

        // Workgroup-wide exclusive prefix sum across 256 lanes.
        g_BlockCounts[gtid] = count;
        GroupMemoryBarrierWithGroupSync();

        for (uint stride = 1u; stride < 256u; stride <<= 1u)
        {
            let addVal = gtid >= stride ? g_BlockCounts[gtid - stride] : 0u;
            GroupMemoryBarrierWithGroupSync();
            g_BlockCounts[gtid] += addVal;
            GroupMemoryBarrierWithGroupSync();
        }

        let inclusive = g_BlockCounts[gtid];
        let exclusive = inclusive - count;
        let globalOffset = g_CarryOffset + exclusive;

        if (inRange)
        {
            if (binLayer == 0u)
            {
                let combinedTileQuads = frame.hiZParams.x == 2u
                    ? count
                    : (count + uTileCounts[totalTiles + tileId]);
                uTileTotalCounts[tileId] += combinedTileQuads;
            }
            let clampedOffset = min(globalOffset, maxIndicesPerBin);
            uTileOffsets[binBase + tileId] = clampedOffset;
            uTileCursors[binBase + tileId] = clampedOffset;

            if (count > 0u && clampedOffset < maxIndicesPerBin)
            {
                let dynChunk = (frame.binAndDebug.z >> 16u) & 0xFFFFu;
                let heavyChunk = dynChunk > 0u ? dynChunk : kHeavyTileChunkQuads;
                let clampedCount = min(count, maxIndicesPerBin - clampedOffset);
                if (binLayer == 0u && clampedCount > heavyChunk)
                {
                    // Heavy-tile splitting across multiple SMs (Spec 4.4 & 5.3).
                    let chunks = (clampedCount + heavyChunk - 1u) / heavyChunk;
                    uint baseSlot = 0u;
                    InterlockedAdd(g_WorkItemCount, chunks, baseSlot);
                    uint prevSplit = 0u;
                    InterlockedAdd(g_SplitHeavyTiles, 1u, prevSplit);

                    for (uint c = 0u; c < chunks; ++c)
                    {
                        let outIdx = baseSlot + c;
                        if (outIdx < maxWorkItemsPerBin)
                        {
                            let chunkOff = clampedOffset + c * heavyChunk;
                            let chunkCnt = min(heavyChunk, clampedCount - c * heavyChunk);
                            TileWorkItem item;
                            item.tileId = tileId;
                            item.quadOffset = chunkOff;
                            item.quadCount = chunkCnt;
                            item.flags = 1u; // isSplit = 1
                            uActiveTileWorkList[workBase + outIdx] = item;
                        }
                    }
                }
                else if (binLayer == 1u)
                {
                    // Split each active Bin-1 tile into two 32x16 half-tile workgroups (bit 1 = halfPass).
                    uint outIdx = 0u;
                    InterlockedAdd(g_WorkItemCount, 2u, outIdx);
                    for (uint hp = 0u; hp < 2u; ++hp)
                    {
                        if (outIdx + hp < maxWorkItemsPerBin)
                        {
                            TileWorkItem item;
                            item.tileId = tileId;
                            item.quadOffset = clampedOffset;
                            item.quadCount = clampedCount;
                            item.flags = hp == 0u ? 0u : 2u;
                            uActiveTileWorkList[workBase + outIdx + hp] = item;
                        }
                    }
                }
                else
                {
                    uint outIdx = 0u;
                    InterlockedAdd(g_WorkItemCount, 1u, outIdx);
                    if (outIdx < maxWorkItemsPerBin)
                    {
                        TileWorkItem item;
                        item.tileId = tileId;
                        item.quadOffset = clampedOffset;
                        item.quadCount = clampedCount;
                        item.flags = 0u; // isSplit = 0
                        uActiveTileWorkList[workBase + outIdx] = item;
                    }
                }
            }
        }

        GroupMemoryBarrierWithGroupSync();
        if (gtid == 0u)
        {
            g_CarryOffset += g_BlockCounts[255];
        }
        GroupMemoryBarrierWithGroupSync();
    }

    if (gtid == 0u)
    {
        let totalWork = min(g_WorkItemCount, maxWorkItemsPerBin);
        uIndirectArgs[binLayer] = uint4(totalWork, 1u, 1u, 0u);

        if (g_CarryOffset > maxIndicesPerBin)
        {
            uint prevOv = 0u;
            InterlockedAdd(uDiagCounters[DIAG_BIN_INDEX_OVERFLOWS], g_CarryOffset - maxIndicesPerBin, prevOv);
        }

        if (binLayer == 0u)
        {
            // Phase 2 safe diagnostic updates (Spec 5.3).
            uint dummy = 0u;
            if (g_MaxTileCount > 0u)
            {
                InterlockedMax(uDiagCounters[DIAG_MAX_TILE_QUADS], g_MaxTileCount, dummy);
            }
            if (g_ActiveTiles > 0u)
            {
                InterlockedMax(uDiagCounters[DIAG_ACTIVE_TILES], g_ActiveTiles, dummy);
            }
            if (g_MinActiveTileCount != kNoTileSentinel)
            {
                InterlockedMin(uDiagCounters[DIAG_MIN_ACTIVE_TILE_QUADS], g_MinActiveTileCount, dummy);
            }
            if (g_SplitHeavyTiles > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_SPLIT_HEAVY_TILES], g_SplitHeavyTiles, dummy);
            }

            let setupCount = min(uSetupCountBuf[0], min(frame.binAndDebug.w, kMaxRasterQuads));
            let watermark = min(uSetupCountBuf[1], setupCount);
            let scatterCount = (frame.hiZParams.x == 2u && uSetupCountBuf[2] == 0u)
                ? (setupCount - watermark)
                : setupCount;
            uIndirectArgs[2] = uint4((scatterCount + 63u) >> 6u, 1u, 1u, 0u);

            let occCount = min(uOccludedList[0], kMaxResidentSections);
            let occQuads = min(uOccludedQuads[0], kMaxOccludedQuads);
            let occQuadWgs = (occQuads + kCullLocalX - 1u) / kCullLocalX;
            uIndirectArgs[3] = uint4(occCount + occQuadWgs, 1u, 1u, 0u);

            if (frame.hiZParams.x == 2u)
            {
                let hasResurrected = (uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS] > 0u) || (g_WorkItemCount > 0u);
                let mipCount = frame.hiZParams.y;
                let baseW = max(frame.hiZParams.z, 1u);
                let baseH = max(frame.hiZParams.w, 1u);
                for (uint m = 0u; m < mipCount; ++m)
                {
                    if (hasResurrected)
                    {
                        let dstW = max(1u, baseW >> m);
                        let dstH = max(1u, baseH >> m);
                        uIndirectArgs[4u + m] = uint4((dstW + 7u) >> 3u, (dstH + 7u) >> 3u, 1u, 0u);
                    }
                    else
                    {
                        uIndirectArgs[4u + m] = uint4(0u, 1u, 1u, 0u);
                    }
                }
            }
        }
    }

    GroupMemoryBarrierWithGroupSync();

    // Strided rescan for heaviestTileId (Bin 0 only, Spec 3.3 & 5.3).
    if (binLayer == 0u && g_MaxTileCount > 0u && uDiagCounters[DIAG_MAX_TILE_QUADS] == g_MaxTileCount)
    {
        for (uint tileId = gtid; tileId < totalTiles; tileId += 256u)
        {
            if (uTileCounts[tileId] == g_MaxTileCount)
            {
                uint prevId = 0u;
                InterlockedMin(uDiagCounters[DIAG_HEAVIEST_TILE_ID], tileId, prevId);
            }
        }
    }
}
