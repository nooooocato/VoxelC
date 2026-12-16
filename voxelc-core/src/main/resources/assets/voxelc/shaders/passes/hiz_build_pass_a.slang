module hiz_build_pass_a;

import common.config;
import common.visibility;
import common.backend_config;

// Stage 1 Pass A: Current-Frame Exact Hi-Z Pyramid Builder (Mip 0..4, 16x16 pixel tiles).
// Maps 8 warps x 32 lanes directly to the 8x4 VisBuffer64 subblocks inside each 16x16 region:
//   - 2-ALU coalesced address ((tileId << 10u) | (sb << 5u) | lane) -> 100% coalesced 256B LDG.E.64
//   - Zero-LDS SHFL.XOR reduction for Mip 1 (2x2), Mip 2 (4x4), and 8x4 subblock min
//   - 32 B LDS (8 floats on Wave32; 1024 B SIMD8/generic-safe fallback on SubgroupGeneric) + 1 barrier
//   - Preserves exact conservative odd-dimension border folding from read-only uVisBuffer.

struct HiZBuildPushConstants
{
    uint mode;
    uint srcW;
    uint srcH;
    uint dstMipCount;
    uint baseW;
    uint baseH;
};

[[vk::push_constant]] ConstantBuffer<HiZBuildPushConstants> pc;

[[vk::binding(0, 1)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 1)]] RWTexture2D<float> uDstMip0;
[[vk::binding(2, 1)]] RWTexture2D<float> uDstMip1;
[[vk::binding(3, 1)]] RWTexture2D<float> uDstMip2;
[[vk::binding(4, 1)]] RWTexture2D<float> uDstMip3;
[[vk::binding(5, 1)]] RWTexture2D<float> uDstMip4;

static const uint kPassALdsFloats = ActiveSubgroupMath.kIsWave32Guaranteed ? 8u : 256u;
groupshared float s_WarpMin[kPassALdsFloats];

[ForceInline]
float decodeVisDepth(uint64_t packed)
{
    return isSkyVis(packed) ? 0.0 : unpackVisRevZ(packed);
}

float minVisRect(uint x0, uint y0, uint x1, uint y1)
{
    var md = 1.0;
    let cx1 = min(x1, pc.baseW);
    let cy1 = min(y1, pc.baseH);
    for (uint y = y0; y < cy1; ++y)
    {
        for (uint x = x0; x < cx1; ++x)
        {
            md = min(md, decodeVisDepth(readVisPixel(uVisBuffer, uint2(x, y), pc.srcW)));
        }
    }
    return md;
}

float foldOddBorder(uint k, uint tx, uint ty, uint prevW, uint prevH, uint dstW, uint dstH, float md)
{
    let oddX = (prevW & 1u) != 0u;
    let oddY = (prevH & 1u) != 0u;
    let xEnd = (tx == dstW - 1u) ? pc.baseW : ((tx + 1u) << k);
    let yEnd = (ty == dstH - 1u) ? pc.baseH : ((ty + 1u) << k);
    if (oddX && tx == dstW - 1u)
    {
        md = min(md, minVisRect((prevW - 1u) << (k - 1u), ty << k, pc.baseW, yEnd));
    }
    if (oddY && ty == dstH - 1u)
    {
        md = min(md, minVisRect(tx << k, (prevH - 1u) << (k - 1u), xEnd, pc.baseH));
    }
    return md;
}

[shader("compute")]
[numthreads(256, 1, 1)]
void hiZBuildPassAMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let warpId = gtid >> 5u;
    let lane = gtid & 31u;
    let hwLane = WaveGetLaneIndex();

    // 16x16 workgroup = 2x4 grid of 8x4 VisBuffer subblocks inside a single 32x32 tile quadrant.
    let numTilesX = (pc.srcW + 31u) >> 5u;
    let tileId = (wgid.y >> 1u) * numTilesX + (wgid.x >> 1u);
    let sbX = ((wgid.x & 1u) << 1u) | (warpId & 1u);
    let sbY = ((wgid.y & 1u) << 2u) | (warpId >> 1u);
    let sb = (sbY << 2u) | sbX;

    let lx = ((warpId & 1u) << 3u) | (lane & 7u);
    let ly = ((warpId >> 1u) << 2u) | (lane >> 3u);
    let gx = (wgid.x << 4u) | lx;
    let gy = (wgid.y << 4u) | ly;

    let inBounds = gx < pc.srcW && gy < pc.srcH;
    let d0 = inBounds ? decodeVisDepth(readVisSubblockLane(uVisBuffer, tileId, sb, lane)) : 1.0;
    if (inBounds)
    {
        uDstMip0[uint2(gx, gy)] = d0;
    }

    // Mip 1 (8x8): 2x2 reduce inside each 8x4 subblock.
    // Wave16/32/64 uses zero-LDS SHFL.XOR 1, 8; SIMD8/smaller (WaveGetLaneCount() < 16) falls back to LDS
    // so WaveReadLaneAt never indexes lanes >= WaveGetLaneCount().
    var d1 = d0;
    if (ActiveSubgroupMath.kIsWave32Guaranteed || WaveGetLaneCount() >= 16u)
    {
        d1 = min(d0, WaveReadLaneAt(d0, hwLane ^ 1u));
        d1 = min(d1, WaveReadLaneAt(d1, hwLane ^ 8u));
    }
    else
    {
        s_WarpMin[gtid] = d0;
        GroupMemoryBarrierWithGroupSync();
        if ((lane & 9u) == 0u)
        {
            d1 = min(
                min(d0, s_WarpMin[gtid ^ 1u]),
                min(s_WarpMin[gtid ^ 8u], s_WarpMin[gtid ^ 9u]));
        }
        GroupMemoryBarrierWithGroupSync();
    }
    let dstW1 = max(1u, pc.baseW >> 1u);
    let dstH1 = max(1u, pc.baseH >> 1u);
    if ((lane & 9u) == 0u)
    {
        let tx1 = gx >> 1u;
        let ty1 = gy >> 1u;
        if (tx1 < dstW1 && ty1 < dstH1)
        {
            d1 = foldOddBorder(1u, tx1, ty1, pc.baseW, pc.baseH, dstW1, dstH1, d1);
            if (pc.dstMipCount > 1u)
            {
                uDstMip1[uint2(tx1, ty1)] = d1;
            }
        }
        else
        {
            d1 = 1.0;
        }
    }

    let dstW2 = max(1u, pc.baseW >> 2u);
    let dstH2 = max(1u, pc.baseH >> 2u);
    let dstW3 = max(1u, pc.baseW >> 3u);
    let dstH3 = max(1u, pc.baseH >> 3u);

    if (ActiveSubgroupMath.kIsWave32Guaranteed)
    {
        // Wave32 fast path: Mip 2 (4x4) + 8x4 subblock min via SHFL.XOR 2, 16, 4 -> 32 B LDS (8 floats).
        var d2 = min(d1, WaveReadLaneAt(d1, hwLane ^ 2u));
        d2 = min(d2, WaveReadLaneAt(d2, hwLane ^ 16u));
        if ((lane & 27u) == 0u)
        {
            let tx2 = gx >> 2u;
            let ty2 = gy >> 2u;
            if (tx2 < dstW2 && ty2 < dstH2)
            {
                d2 = foldOddBorder(2u, tx2, ty2, dstW1, dstH1, dstW2, dstH2, d2);
                if (pc.dstMipCount > 2u)
                {
                    uDstMip2[uint2(tx2, ty2)] = d2;
                }
            }
            else
            {
                d2 = 1.0;
            }
        }

        let dSb = min(d2, WaveReadLaneAt(d2, hwLane ^ 4u));
        if (lane == 0u)
        {
            s_WarpMin[warpId] = dSb;
        }
        GroupMemoryBarrierWithGroupSync();

        // Warp 0 completes Mip 3 (2x2) and Mip 4 (1x1) with zero extra barriers.
        if (gtid < 32u)
        {
            var d3 = 1.0;
            if (gtid < 4u)
            {
                let mx = gtid & 1u;
                let my = gtid >> 1u;
                let wTop = (my << 2u) | mx;
                d3 = min(s_WarpMin[wTop], s_WarpMin[wTop | 2u]);
                let tx3 = (wgid.x << 1u) | mx;
                let ty3 = (wgid.y << 1u) | my;
                if (tx3 < dstW3 && ty3 < dstH3)
                {
                    d3 = foldOddBorder(3u, tx3, ty3, dstW2, dstH2, dstW3, dstH3, d3);
                    if (pc.dstMipCount > 3u)
                    {
                        uDstMip3[uint2(tx3, ty3)] = d3;
                    }
                }
                else
                {
                    d3 = 1.0;
                }
            }

            var d4 = min(d3, WaveReadLaneAt(d3, hwLane ^ 1u));
            d4 = min(d4, WaveReadLaneAt(d4, hwLane ^ 2u));
            if (gtid == 0u && pc.dstMipCount > 4u)
            {
                let dstW4 = max(1u, pc.baseW >> 4u);
                let dstH4 = max(1u, pc.baseH >> 4u);
                if (wgid.x < dstW4 && wgid.y < dstH4)
                {
                    d4 = foldOddBorder(4u, wgid.x, wgid.y, dstW3, dstH3, dstW4, dstH4, d4);
                    uDstMip4[wgid.xy] = d4;
                }
            }
        }
    }
    else
    {
        // Generic SIMD8/Wave16/Wave32/Wave64 LDS fallback (zero WaveReadLaneAt):
        // stores all 64 Mip 1 texels (8x8) into s_WarpMin[0..63].
        if ((lane & 9u) == 0u)
        {
            let mx1 = lx >> 1u;
            let my1 = ly >> 1u;
            s_WarpMin[(my1 << 3u) | mx1] = d1;
        }
        GroupMemoryBarrierWithGroupSync();

        // Threads 0..15 complete Mip 2 (4x4), write into disjoint s_WarpMin[64..79] for Mip 3/4.
        if (gtid < 16u)
        {
            let mx2 = gtid & 3u;
            let my2 = gtid >> 2u;
            let r0 = ((my2 << 1u) << 3u) + (mx2 << 1u);
            var d2 = min(
                min(s_WarpMin[r0], s_WarpMin[r0 + 1u]),
                min(s_WarpMin[r0 + 8u], s_WarpMin[r0 + 9u]));
            let tx2 = (wgid.x << 2u) | mx2;
            let ty2 = (wgid.y << 2u) | my2;
            if (tx2 < dstW2 && ty2 < dstH2)
            {
                d2 = foldOddBorder(2u, tx2, ty2, dstW1, dstH1, dstW2, dstH2, d2);
                if (pc.dstMipCount > 2u)
                {
                    uDstMip2[uint2(tx2, ty2)] = d2;
                }
            }
            else
            {
                d2 = 1.0;
            }
            s_WarpMin[64u + gtid] = d2;
        }
        GroupMemoryBarrierWithGroupSync();

        if (gtid < 4u)
        {
            let mx3 = gtid & 1u;
            let my3 = gtid >> 1u;
            let r0 = 64u + ((my3 << 1u) << 2u) + (mx3 << 1u);
            var d3 = min(
                min(s_WarpMin[r0], s_WarpMin[r0 + 1u]),
                min(s_WarpMin[r0 + 4u], s_WarpMin[r0 + 5u]));
            let tx3 = (wgid.x << 1u) | mx3;
            let ty3 = (wgid.y << 1u) | my3;
            if (tx3 < dstW3 && ty3 < dstH3)
            {
                d3 = foldOddBorder(3u, tx3, ty3, dstW2, dstH2, dstW3, dstH3, d3);
                if (pc.dstMipCount > 3u)
                {
                    uDstMip3[uint2(tx3, ty3)] = d3;
                }
            }
            else
            {
                d3 = 1.0;
            }
            s_WarpMin[gtid] = d3;
        }
        GroupMemoryBarrierWithGroupSync();

        if (gtid == 0u && pc.dstMipCount > 4u)
        {
            let dstW4 = max(1u, pc.baseW >> 4u);
            let dstH4 = max(1u, pc.baseH >> 4u);
            if (wgid.x < dstW4 && wgid.y < dstH4)
            {
                var d4 = min(min(s_WarpMin[0], s_WarpMin[1]), min(s_WarpMin[2], s_WarpMin[3]));
                d4 = foldOddBorder(4u, wgid.x, wgid.y, dstW3, dstH3, dstW4, dstH4, d4);
                uDstMip4[wgid.xy] = d4;
            }
        }
    }
}
