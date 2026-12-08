module tile_classify;

import common.config;
import common.v2_types;
import common.visibility;
import common.frame_bindings;

// Stage 1 Phase 3 Task 1: 8x8 Visibility Tile Classification pass ([DEC-20261207-02]).
// Scans each 8x8 screen tile using [numthreads(64, 1, 1)] swizzleQuad8x4(gtid) (two 256B-coalesced
// 8x4 VisBufferSsbo subblocks), skipping empty 32x32 sky tiles via uTileTotalCounts, and emits
// compact 16B TileMeta lists + indirect dispatch args for BLIT_VOXEL (slot 6 + hiZMips) and
// BLIT_GENERAL (slot 7 + hiZMips) with UNIFORM_VOXEL_PRIM / UNIFORM_GENERAL_PRIM read-bypass tags.

[[vk::binding(0, 1)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(2, 1)]] RWStructuredBuffer<TileMeta> uTileMeta;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint4> uIndirectArgs;

// Sized for up to 16 subgroups per 64-thread workgroup (safe down to Vulkan 1.2 min subgroupSize = 4).
groupshared uint g_Flags[16];
groupshared uint g_MinLo[16];
groupshared uint g_MaxLo[16];
groupshared uint g_MinHi[16];
groupshared uint g_MaxHi[16];
groupshared uint g_MinRevZ[16];

[shader("compute")]
[numthreads(64, 1, 1)]
void tileClassifyMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame;
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let numTiles32X = frame.viewportAndTiles.z;
    let tile8x = wgid.x;
    let tile8y = wgid.y;
    let basePx = tile8x << 3u;
    let basePy = tile8y << 3u;
    if (basePx >= width || basePy >= height)
    {
        return;
    }

    // Fast 32x32 sky-tile skip: zero VisBuffer reads for empty sky tiles.
    let tile32Idx = (tile8y >> 2u) * numTiles32X + (tile8x >> 2u);
    if ((uTileTotalCounts[tile32Idx] & 0x7FFFFFFFu) == 0u)
    {
        return;
    }

    let localCoord = swizzleQuad8x4(gtid);
    let px = basePx + localCoord.x;
    let py = basePy + localCoord.y;
    let inBounds = (px < width && py < height);

    var laneFlags = 0u;
    var laneLoMin = 0xFFFFFFFFu;
    var laneLoMax = 0u;
    var laneHiMin = 0xFFFFFFFFu;
    var laneHiMax = 0u;
    var laneRevZMin = 0xFFFFFFFFu;

    if (inBounds)
    {
        let packed = readVisPixel(uVisBuffer, uint2(px, py), width);
        if (isSkyVis(packed))
        {
            laneFlags = TILE_META_FLAG_HAS_SKY;
        }
        else
        {
            let lo32 = unpackVisPayloadLo32(packed);
            let hi8 = unpackVisPayloadHi8(packed);
            let streamType = unpackPayloadStreamType(hi8);
            if (streamType == PRIM_STREAM_STATIC_VOXEL)
            {
                laneFlags = TILE_META_FLAG_HAS_VOXEL;
            }
            else if (streamType == PRIM_STREAM_STATIC_GENERAL || streamType == PRIM_STREAM_DYNAMIC_GENERAL)
            {
                laneFlags = TILE_META_FLAG_HAS_GENERAL;
            }
            laneLoMin = lo32;
            laneLoMax = lo32;
            laneHiMin = hi8;
            laneHiMax = hi8;
            laneRevZMin = unpackVisRevZ24(packed) << 6u;
        }
    }

    let wFlags = WaveActiveBitOr(laneFlags);
    let wMinLo = WaveActiveMin(laneLoMin);
    let wMaxLo = WaveActiveMax(laneLoMax);
    let wMinHi = WaveActiveMin(laneHiMin);
    let wMaxHi = WaveActiveMax(laneHiMax);
    let wMinRevZ = WaveActiveMin(laneRevZMin);

    let laneCount = WaveGetLaneCount();
    let numWarps = max(1u, 64u / laneCount);
    let warpId = gtid / laneCount;

    if (numWarps > 1u)
    {
        if (WaveIsFirstLane())
        {
            g_Flags[warpId] = wFlags;
            g_MinLo[warpId] = wMinLo;
            g_MaxLo[warpId] = wMaxLo;
            g_MinHi[warpId] = wMinHi;
            g_MaxHi[warpId] = wMaxHi;
            g_MinRevZ[warpId] = wMinRevZ;
        }
        GroupMemoryBarrierWithGroupSync();
    }

    if (gtid != 0u)
    {
        return;
    }

    var flags = wFlags;
    var minLo = wMinLo;
    var maxLo = wMaxLo;
    var minHi = wMinHi;
    var maxHi = wMaxHi;
    var minRevZ = wMinRevZ;
    if (numWarps > 1u)
    {
        for (uint w = 1u; w < numWarps; ++w)
        {
            flags |= g_Flags[w];
            minLo = min(minLo, g_MinLo[w]);
            maxLo = max(maxLo, g_MaxLo[w]);
            minHi = min(minHi, g_MinHi[w]);
            maxHi = max(maxHi, g_MaxHi[w]);
            minRevZ = min(minRevZ, g_MinRevZ[w]);
        }
    }

    let hasVoxel = (flags & TILE_META_FLAG_HAS_VOXEL) != 0u;
    let hasGeneral = (flags & TILE_META_FLAG_HAS_GENERAL) != 0u;
    if (!hasVoxel && !hasGeneral)
    {
        return;
    }

    let hasSky = (flags & TILE_META_FLAG_HAS_SKY) != 0u;
    let singlePrim = (minLo == maxLo) && (minHi == maxHi);
    var uniformHi8 = 0u;
    var uniformLo32 = 0u;
    if (!hasSky && singlePrim)
    {
        if (hasVoxel && !hasGeneral)
        {
            flags |= TILE_META_FLAG_UNIFORM_VOXEL_PRIM;
            uniformHi8 = minHi;
            uniformLo32 = minLo;
        }
        else if (hasGeneral && !hasVoxel)
        {
            flags |= TILE_META_FLAG_UNIFORM_GENERAL_PRIM;
            uniformHi8 = minHi;
            uniformLo32 = minLo;
        }
    }

    TileMeta meta;
    meta.word0 = packTileMetaWord0(flags, uniformHi8);
    meta.word1 = packTileMetaCoord8x8(tile8x, tile8y);
    meta.minRevZBits = (minRevZ == 0xFFFFFFFFu) ? 0u : minRevZ;
    meta.uniformPayloadLo32 = uniformLo32;

    let hiZMips = frame.hiZParams.y;
    let numTiles8X = (width + 7u) >> 3u;
    let numTiles8Y = (height + 7u) >> 3u;
    let totalTiles8 = numTiles8X * numTiles8Y;

    if (hasVoxel)
    {
        uint dstIdx = 0u;
        InterlockedAdd(uIndirectArgs[6u + hiZMips].x, 1u, dstIdx);
        if (dstIdx < totalTiles8)
        {
            uTileMeta[dstIdx] = meta;
        }
    }
    if (hasGeneral)
    {
        uint dstIdx = 0u;
        InterlockedAdd(uIndirectArgs[7u + hiZMips].x, 1u, dstIdx);
        if (dstIdx < totalTiles8)
        {
            uTileMeta[totalTiles8 + dstIdx] = meta;
        }
    }
}
