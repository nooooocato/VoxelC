module subgroup_ballot;

import common.backend_config;

// Portable Vulkan 1.2 bounded VOTE.BALLOT atomic peeling (Stage 1 Phase 2 Task 2).
// Coalesces up to kMaxPeelIters distinct keys per subgroup using WaveReadLaneFirst +
// ActiveSubgroupMath.ballotCount without vendor subgroup-partitioned intrinsics or
// unbounded loops, falling back to fire-and-forget 2-arg InterlockedAdd (RED.E.ADD)
// for tail lanes.

public static const uint kMaxPeelIters = 2u;

// Coalesces per-tile bin counts (2-arg RED.E.ADD) and tile flags (read-before-atomic RED.E.OR)
// across non-uniform single-tile lanes in the active subgroup.
public void wavePeelAddTileCountsAndFlags(
    bool isSingleTile,
    uint tileKey,
    uint tileIdx,
    uint tileFlags,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    var pending = isSingleTile;
    for (uint iter = 0u; iter < kMaxPeelIters; ++iter)
    {
        if (!WaveActiveAnyTrue(pending))
        {
            return;
        }
        if (pending)
        {
            let leaderKey = WaveReadLaneFirst(tileKey);
            let leaderTileIdx = WaveReadLaneFirst(tileIdx);
            let match = (tileKey == leaderKey);
            let matchCount = ActiveSubgroupMath.ballotCount(match);
            let matchFlags = WaveActiveBitOr(match ? tileFlags : 0u);
            if (WaveIsFirstLane())
            {
                InterlockedAdd(tileCounts[leaderKey], matchCount);
                if (matchFlags != 0u && (tileTotalCounts[leaderTileIdx] & matchFlags) != matchFlags)
                {
                    InterlockedOr(tileTotalCounts[leaderTileIdx], matchFlags);
                }
            }
            if (match)
            {
                pending = false;
            }
        }
    }

    if (pending)
    {
        InterlockedAdd(tileCounts[tileKey], 1u);
        if (tileFlags != 0u && (tileTotalCounts[tileIdx] & tileFlags) != tileFlags)
        {
            InterlockedOr(tileTotalCounts[tileIdx], tileFlags);
        }
    }
}

// Coalesces single-tile cursor allocations and scatters quadIdx into uTileQuadIndices across
// non-uniform single-tile lanes in the active subgroup.
public void wavePeelScatterSingleTile(
    bool isSingleTile,
    uint cursorKey,
    uint indexBase,
    uint quadIdx,
    uint maxIndicesPerBin,
    RWStructuredBuffer<uint> tileCursors,
    RWStructuredBuffer<uint> tileQuadIndices)
{
    var pending = isSingleTile;
    for (uint iter = 0u; iter < kMaxPeelIters; ++iter)
    {
        if (!WaveActiveAnyTrue(pending))
        {
            return;
        }
        if (pending)
        {
            let leaderKey = WaveReadLaneFirst(cursorKey);
            let match = (cursorKey == leaderKey);
            let matchCount = ActiveSubgroupMath.ballotCount(match);
            let matchRank = WavePrefixCountBits(match);
            uint waveBaseSlot = 0u;
            if (WaveIsFirstLane())
            {
                InterlockedAdd(tileCursors[leaderKey], matchCount, waveBaseSlot);
            }
            let baseSlot = WaveReadLaneFirst(waveBaseSlot);
            if (match)
            {
                let slot = baseSlot + matchRank;
                if (slot < maxIndicesPerBin)
                {
                    tileQuadIndices[indexBase + slot] = quadIdx;
                }
                pending = false;
            }
        }
    }

    if (pending)
    {
        uint slot = 0u;
        InterlockedAdd(tileCursors[cursorKey], 1u, slot);
        if (slot < maxIndicesPerBin)
        {
            tileQuadIndices[indexBase + slot] = quadIdx;
        }
    }
}
