module tile_prefix_sum;

import common.config;
import common.v2_types;
import common.frame_bindings;

// Pass 2a: Dual-bin exclusive prefix sum, heavy-tile splitting into TileWorkItems,
// uniform-flow occupancy stats, and indirect dispatch argument emission (Spec 3.3, 3.4, 4.4, 5.3).

[[vk::binding(0, 1)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint> uTileOffsets;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uTileCursors;
[[vk::binding(3, 1)]] RWStructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(4, 1)]] RWStructuredBuffer<uint4> uIndirectArgs;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(6, 1)]] StructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(7, 1)]] StructuredBuffer<uint> uOccludedList;
[[vk::binding(8, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(9, 1)]] StructuredBuffer<uint2> uOccludedQuads;

groupshared uint g_WarpSums[32];
groupshared uint g_BlockTotal;
groupshared uint g_CarryOffset;
groupshared uint g_WorkItemCount;
groupshared uint g_OpaqueWorkCount;
groupshared uint g_CutoutWorkCount;
groupshared uint g_MaxTileCount;
groupshared uint g_MinActiveTileCount;
groupshared uint g_ActiveTiles;
groupshared uint g_SplitHeavyTiles;

void writePhase2HiZIndirectArgs(
    FrameUniforms frame,
    bool hasResurrected,
    RWStructuredBuffer<uint4> indirectArgs)
{
    let mipCount = frame.hiZParams.y;
    let baseW = max(frame.hiZParams.z, 1u);
    let baseH = max(frame.hiZParams.w, 1u);
    indirectArgs[4u] = hasResurrected
        ? uint4((baseW + 15u) >> 4u, (baseH + 15u) >> 4u, 1u, 0u)
        : uint4(0u, 1u, 1u, 0u);
    indirectArgs[5u] = (hasResurrected && mipCount > 5u)
        ? uint4(1u, 1u, 1u, 0u)
        : uint4(0u, 1u, 1u, 0u);
}

[shader("compute")]
[numthreads(256, 1, 1)]
void tilePrefixSumMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let binLayer = wgid.x; // 0 = Bin 0 (Opaque+Cutout), 1 = Bin 1 (Translucent)
    if (binLayer > 1u)
    {
        return;
    }

    let frame = uFrame;
    if (frame.hiZParams.x == 2u && binLayer == 1u && uSetupCountBuf[2] == 0u)
    {
        return;
    }
    if (frame.hiZParams.x == 2u && binLayer == 0u)
    {
        let maxSetupQuads = min(frame.binAndDebug.w, kMaxRasterQuads);
        let microTotal0 = min(uSetupCountBuf[4], maxSetupQuads);
        let microWatermark0 = min(uSetupCountBuf[5], microTotal0);
        let phase2MicroCount = microTotal0 - microWatermark0;
        let maxBinned0 = maxSetupQuads - microTotal0;
        let setupCount0 = min(uSetupCountBuf[0], maxBinned0);
        let watermark0 = min(uSetupCountBuf[1], setupCount0);
        let hasPhase2Binned = (setupCount0 > watermark0) || (uSetupCountBuf[2] != 0u);
        if (!hasPhase2Binned)
        {
            if (gtid == 0u)
            {
                uIndirectArgs[8u + frame.hiZParams.y] = uint4((phase2MicroCount + 63u) >> 6u, 1u, 1u, 0u);
                let hasResurrected = (uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS] > 0u)
                    || (uSetupCountBuf[3] != 0u)
                    || (phase2MicroCount > 0u);
                writePhase2HiZIndirectArgs(frame, hasResurrected, uIndirectArgs);
            }
            return;
        }
    }
    let numTilesX = frame.viewportAndTiles.z;
    let totalTiles = numTilesX * frame.viewportAndTiles.w;
    let maxIndicesPerBin = frame.binAndDebug.x;
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));
    let binBase = binLayer * totalTiles;
    let workBase = binLayer * maxWorkItemsPerBin;

    if (gtid == 0u)
    {
        g_CarryOffset = 0u;
        g_WorkItemCount = 0u;
        g_OpaqueWorkCount = 0u;
        g_CutoutWorkCount = 0u;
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
            if (waveMax > 0u)
            {
                InterlockedMax(g_MaxTileCount, waveMax);
            }
            if (waveMin != kNoTileSentinel)
            {
                InterlockedMin(g_MinActiveTileCount, waveMin);
            }
            if (waveActive > 0u)
            {
                InterlockedAdd(g_ActiveTiles, waveActive);
            }
        }

        // Workgroup-wide exclusive prefix sum across 256 lanes via WavePrefixSum (2 barriers).
        let laneCount = WaveGetLaneCount();
        let laneIdx = WaveGetLaneIndex();
        let warpId = gtid / laneCount;
        let numWarps = 256u / laneCount;
        let warpPrefix = WavePrefixSum(count);
        if (laneIdx == laneCount - 1u)
        {
            g_WarpSums[warpId] = warpPrefix + count;
        }
        GroupMemoryBarrierWithGroupSync();

        if (gtid < laneCount)
        {
            if (numWarps <= laneCount)
            {
                let wVal = gtid < numWarps ? g_WarpSums[gtid] : 0u;
                let wScan = WavePrefixSum(wVal);
                let wTotal = WaveActiveSum(wVal);
                if (gtid < numWarps)
                {
                    g_WarpSums[gtid] = wScan;
                }
                if (gtid == 0u)
                {
                    g_BlockTotal = wTotal;
                }
            }
            else if (gtid == 0u)
            {
                var acc = 0u;
                for (uint w = 0u; w < numWarps; ++w)
                {
                    let v = g_WarpSums[w];
                    g_WarpSums[w] = acc;
                    acc += v;
                }
                g_BlockTotal = acc;
            }
        }
        GroupMemoryBarrierWithGroupSync();

        let exclusive = g_WarpSums[warpId] + warpPrefix;
        let globalOffset = g_CarryOffset + exclusive;
        let clampedOffset = min(globalOffset, maxIndicesPerBin);
        let hasWork = inRange && count > 0u && clampedOffset < maxIndicesPerBin;
        let dynChunk = (frame.binAndDebug.z >> 16u) & 0xFFFFu;
        let heavyChunk = dynChunk > 0u ? dynChunk : kHeavyTileChunkQuads;
        let clampedCount = hasWork ? min(count, maxIndicesPerBin - clampedOffset) : 0u;
        let isHeavy = hasWork && binLayer == 0u && clampedCount > heavyChunk;
        let chunks = isHeavy ? ((clampedCount + heavyChunk - 1u) / heavyChunk) : 0u;
        let itemNeed = hasWork ? (isHeavy ? chunks : (binLayer == 1u ? 4u : 1u)) : 0u;
        let isCutoutTile = hasWork && binLayer == 0u && hasTileCutoutFlag(uTileTotalCounts[tileId]);
        let opaqueNeed = (binLayer == 0u && !isCutoutTile) ? itemNeed : 0u;
        let cutoutNeed = (binLayer == 0u && isCutoutTile) ? itemNeed : 0u;

        // Wave-aggregated work item allocation (1 shared atomic per wave per queue).
        let waveNeed = WaveActiveSum(itemNeed);
        uint waveBase = 0u;
        if (waveNeed > 0u && WaveIsFirstLane())
        {
            InterlockedAdd(g_WorkItemCount, waveNeed, waveBase);
        }
        let baseSlot = WaveReadLaneFirst(waveBase) + WavePrefixSum(itemNeed);

        let waveOpaqueNeed = WaveActiveSum(opaqueNeed);
        uint waveOpaqueBase = 0u;
        if (waveOpaqueNeed > 0u && WaveIsFirstLane())
        {
            InterlockedAdd(g_OpaqueWorkCount, waveOpaqueNeed, waveOpaqueBase);
        }
        let opaqueBaseSlot = WaveReadLaneFirst(waveOpaqueBase) + WavePrefixSum(opaqueNeed);

        let waveCutoutNeed = WaveActiveSum(cutoutNeed);
        uint waveCutoutBase = 0u;
        if (waveCutoutNeed > 0u && WaveIsFirstLane())
        {
            InterlockedAdd(g_CutoutWorkCount, waveCutoutNeed, waveCutoutBase);
        }
        let cutoutBaseSlot = WaveReadLaneFirst(waveCutoutBase) + WavePrefixSum(cutoutNeed);

        let heavyWaveCount = WaveActiveCountBits(isHeavy);
        if (heavyWaveCount > 0u && WaveIsFirstLane())
        {
            InterlockedAdd(g_SplitHeavyTiles, heavyWaveCount);
        }

        if (inRange)
        {
            if (binLayer == 0u)
            {
                let combinedTileQuads = frame.hiZParams.x == 2u
                    ? count
                    : (count + uTileCounts[totalTiles + tileId]);
                uTileTotalCounts[tileId] += combinedTileQuads;
            }
            uTileOffsets[binBase + tileId] = clampedOffset;
            uTileCursors[binBase + tileId] = clampedOffset;

            if (hasWork)
            {
                let tileX = tileId % numTilesX;
                let tileY = tileId / numTilesX;
                if (isHeavy)
                {
                    // Heavy-tile splitting across multiple SMs (Spec 4.4 & 5.3).
                    for (uint c = 0u; c < chunks; ++c)
                    {
                        let totalSlot = baseSlot + c;
                        if (totalSlot < maxWorkItemsPerBin)
                        {
                            let chunkOff = clampedOffset + c * heavyChunk;
                            let chunkCnt = min(heavyChunk, clampedCount - c * heavyChunk);
                            TileWorkItem item;
                            item.tileId = tileId;
                            item.quadOffset = chunkOff;
                            item.quadCount = chunkCnt;
                            item.flags = packTileWorkItemFlags(1u, tileX, tileY); // isSplit = 1
                            let outIdx = isCutoutTile
                                ? (maxWorkItemsPerBin - 1u - (cutoutBaseSlot + c))
                                : (opaqueBaseSlot + c);
                            uActiveTileWorkList[workBase + outIdx] = item;
                        }
                    }
                }
                else if (binLayer == 1u)
                {
                    // Split each active Bin-1 tile into four 16x16 quarter-tile workgroups (bits [2:1] = quarterPass).
                    for (uint qp = 0u; qp < 4u; ++qp)
                    {
                        let outIdx = baseSlot + qp;
                        if (outIdx < maxWorkItemsPerBin)
                        {
                            TileWorkItem item;
                            item.tileId = tileId;
                            item.quadOffset = clampedOffset;
                            item.quadCount = clampedCount;
                            item.flags = packTileWorkItemFlags(qp << 1u, tileX, tileY);
                            uActiveTileWorkList[workBase + outIdx] = item;
                        }
                    }
                }
                else
                {
                    if (baseSlot < maxWorkItemsPerBin)
                    {
                        TileWorkItem item;
                        item.tileId = tileId;
                        item.quadOffset = clampedOffset;
                        item.quadCount = clampedCount;
                        item.flags = packTileWorkItemFlags(0u, tileX, tileY); // isSplit = 0
                        let outIdx = isCutoutTile
                            ? (maxWorkItemsPerBin - 1u - cutoutBaseSlot)
                            : opaqueBaseSlot;
                        uActiveTileWorkList[workBase + outIdx] = item;
                    }
                }
            }
        }

        if (gtid == 0u)
        {
            g_CarryOffset += g_BlockTotal;
        }
        GroupMemoryBarrierWithGroupSync();
    }

    if (gtid == 0u)
    {
        let totalWork = min(g_WorkItemCount, maxWorkItemsPerBin);
        if (binLayer == 0u)
        {
            let opaqueWork = min(g_OpaqueWorkCount, totalWork);
            let cutoutWork = min(g_CutoutWorkCount, totalWork - opaqueWork);
            uIndirectArgs[0] = uint4(opaqueWork, 1u, 1u, 0u);
            uIndirectArgs[4u + frame.hiZParams.y] = uint4(cutoutWork, 1u, 1u, 0u);
        }
        else
        {
            uIndirectArgs[binLayer] = uint4(totalWork, 1u, 1u, 0u);
        }

        if (g_CarryOffset > maxIndicesPerBin)
        {
            InterlockedAdd(uDiagCounters[DIAG_BIN_INDEX_OVERFLOWS], g_CarryOffset - maxIndicesPerBin);
        }

        if (binLayer == 0u)
        {
            // Phase 2 safe diagnostic updates (Spec 5.3).
            if (g_MaxTileCount > 0u)
            {
                InterlockedMax(uDiagCounters[DIAG_MAX_TILE_QUADS], g_MaxTileCount);
            }
            if (g_ActiveTiles > 0u)
            {
                InterlockedMax(uDiagCounters[DIAG_ACTIVE_TILES], g_ActiveTiles);
            }
            if (g_MinActiveTileCount != kNoTileSentinel)
            {
                InterlockedMin(uDiagCounters[DIAG_MIN_ACTIVE_TILE_QUADS], g_MinActiveTileCount);
            }
            if (g_SplitHeavyTiles > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_SPLIT_HEAVY_TILES], g_SplitHeavyTiles);
            }

            let maxSetupQuads = min(frame.binAndDebug.w, kMaxRasterQuads);
            let microTotal = min(uSetupCountBuf[4], maxSetupQuads);
            let microWatermark = (frame.hiZParams.x == 2u) ? min(uSetupCountBuf[5], microTotal) : 0u;
            let microDispatchCount = microTotal - microWatermark;
            uIndirectArgs[8u + frame.hiZParams.y] = uint4((microDispatchCount + 63u) >> 6u, 1u, 1u, 0u);

            let setupCount = min(uSetupCountBuf[0], maxSetupQuads - microTotal);
            let watermark = min(uSetupCountBuf[1], setupCount);
            let scatterCount = (frame.hiZParams.x == 2u && uSetupCountBuf[2] == 0u)
                ? (setupCount - watermark)
                : setupCount;
            uIndirectArgs[2] = uint4((scatterCount + 63u) >> 6u, 1u, 1u, 0u);

            let occCount = min(uOccludedList[0], decodeActiveSectionSlotCap(frame));
            let occQuads = min(uOccludedQuads[0].x, kMaxOccludedQuads);
            let occQuadWgs = (occQuads + kCullLocalX - 1u) / kCullLocalX;
            let hasPhase1Occluded = !(occCount == 0u && occQuads == 0u);
            uIndirectArgs[3] = hasPhase1Occluded
                ? uint4(occCount + occQuadWgs, 1u, 1u, 0u)
                : uint4(0u, 1u, 1u, 0u);
            uIndirectArgs[5u + frame.hiZParams.y] = hasPhase1Occluded
                ? uint4(2u, 1u, 1u, 0u)
                : uint4(0u, 1u, 1u, 0u);

            if (frame.hiZParams.x == 2u)
            {
                let hasResurrected = (uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS] > 0u)
                    || (uSetupCountBuf[3] != 0u)
                    || (microDispatchCount > 0u)
                    || (g_WorkItemCount > 0u);
                writePhase2HiZIndirectArgs(frame, hasResurrected, uIndirectArgs);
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
                InterlockedMin(uDiagCounters[DIAG_HEAVIEST_TILE_ID], tileId);
            }
        }
    }
}
