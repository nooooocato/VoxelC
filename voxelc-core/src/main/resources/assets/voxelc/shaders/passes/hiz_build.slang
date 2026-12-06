module hiz_build;

import common.config;
import common.visibility;

// Two-stage Current-Frame Exact Hi-Z Pyramid Builder (Spec 3.4 & 4.4).
// mode == 0 (Pass A): builds Mip 0..4 from unified 64-bit visBuffer (sky -> 0.0) in 16x16 workgroups.
// mode != 0 (Pass B): builds Mip 5..N-1 from Mip 4 in a single 16x16 workgroup using <=20 KiB shared memory,
// preserving conservative odd-dimension 3x3 min-depth downsampling for Reversed-Z.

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

[[vk::binding(0, 2)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 2)]] RWTexture2D<float> uSrcMip;
[[vk::binding(2, 2)]] RWTexture2D<float> uDstMip0;
[[vk::binding(3, 2)]] RWTexture2D<float> uDstMip1;
[[vk::binding(4, 2)]] RWTexture2D<float> uDstMip2;
[[vk::binding(5, 2)]] RWTexture2D<float> uDstMip3;
[[vk::binding(6, 2)]] RWTexture2D<float> uDstMip4;
[[vk::binding(7, 2)]] RWTexture2D<float> uDstMip5;
[[vk::binding(8, 2)]] RWTexture2D<float> uDstMip6;

groupshared float s_MipA[4096];
groupshared float s_MipB[1024];

float loadVisDepth(uint px, uint py)
{
    let packed = readVisPixel(uVisBuffer, uint2(px, py), pc.srcW);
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
            md = min(md, loadVisDepth(x, y));
        }
    }
    return md;
}

void writeDstMip(uint idx, uint2 coord, float val)
{
    switch (idx)
    {
        case 0u: uDstMip0[coord] = val; break;
        case 1u: uDstMip1[coord] = val; break;
        case 2u: uDstMip2[coord] = val; break;
        case 3u: uDstMip3[coord] = val; break;
        case 4u: uDstMip4[coord] = val; break;
        case 5u: uDstMip5[coord] = val; break;
        default: uDstMip6[coord] = val; break;
    }
}

float readDstMip(uint idx, uint2 coord)
{
    switch (idx)
    {
        case 0u: return uDstMip0[coord];
        case 1u: return uDstMip1[coord];
        case 2u: return uDstMip2[coord];
        case 3u: return uDstMip3[coord];
        case 4u: return uDstMip4[coord];
        case 5u: return uDstMip5[coord];
        default: return uDstMip6[coord];
    }
}

float readPassBMip(uint srcMipIdx, bool fromB, uint x, uint y, uint prevW, bool useShared)
{
    if (useShared)
    {
        let flat = y * prevW + x;
        return fromB ? s_MipB[flat] : s_MipA[flat];
    }
    return readDstMip(srcMipIdx, uint2(x, y));
}

float reduce3x3PassB(uint srcMipIdx, bool fromB, uint tx, uint ty, uint prevW, uint prevH, bool useShared)
{
    let sx = tx * 2u;
    let sy = ty * 2u;
    let maxX = prevW - 1u;
    let maxY = prevH - 1u;
    let cx0 = min(sx, maxX);
    let cx1 = min(sx + 1u, maxX);
    let cy0 = min(sy, maxY);
    let cy1 = min(sy + 1u, maxY);

    let d00 = readPassBMip(srcMipIdx, fromB, cx0, cy0, prevW, useShared);
    let d10 = readPassBMip(srcMipIdx, fromB, cx1, cy0, prevW, useShared);
    let d01 = readPassBMip(srcMipIdx, fromB, cx0, cy1, prevW, useShared);
    let d11 = readPassBMip(srcMipIdx, fromB, cx1, cy1, prevW, useShared);
    var md = min(min(d00, d10), min(d01, d11));

    let oddX = (prevW & 1u) != 0u;
    let oddY = (prevH & 1u) != 0u;
    if (oddX)
    {
        let ex = min(sx + 2u, maxX);
        md = min(md, readPassBMip(srcMipIdx, fromB, ex, cy0, prevW, useShared));
        md = min(md, readPassBMip(srcMipIdx, fromB, ex, cy1, prevW, useShared));
    }
    if (oddY)
    {
        let ey = min(sy + 2u, maxY);
        md = min(md, readPassBMip(srcMipIdx, fromB, cx0, ey, prevW, useShared));
        md = min(md, readPassBMip(srcMipIdx, fromB, cx1, ey, prevW, useShared));
        if (oddX)
        {
            md = min(md, readPassBMip(srcMipIdx, fromB, min(sx + 2u, maxX), ey, prevW, useShared));
        }
    }
    return md;
}

[shader("compute")]
[numthreads(16, 16, 1)]
void hiZBuildMain(uint3 wgid : SV_GroupID, uint3 lid : SV_GroupThreadID)
{
    if (pc.mode == 0u)
    {
        let gx = wgid.x * 16u + lid.x;
        let gy = wgid.y * 16u + lid.y;
        let inBounds = gx < pc.srcW && gy < pc.srcH;
        let d0 = inBounds ? loadVisDepth(gx, gy) : 1.0;
        if (inBounds)
        {
            uDstMip0[uint2(gx, gy)] = d0;
        }
        s_MipA[lid.y * 16u + lid.x] = d0;
        GroupMemoryBarrierWithGroupSync();

        for (uint k = 1u; k < pc.dstMipCount; ++k)
        {
            let dim = 16u >> k;
            let prevW = max(1u, pc.baseW >> (k - 1u));
            let prevH = max(1u, pc.baseH >> (k - 1u));
            let dstW = max(1u, pc.baseW >> k);
            let dstH = max(1u, pc.baseH >> k);
            let oddX = (prevW & 1u) != 0u;
            let oddY = (prevH & 1u) != 0u;

            var md = 1.0;
            let active = lid.x < dim && lid.y < dim;
            let tx = wgid.x * dim + lid.x;
            let ty = wgid.y * dim + lid.y;
            if (active && tx < dstW && ty < dstH)
            {
                let sx = lid.x * 2u;
                let sy = lid.y * 2u;
                if ((k & 1u) == 1u)
                {
                    md = min(
                        min(s_MipA[sy * 16u + sx], s_MipA[sy * 16u + sx + 1u]),
                        min(s_MipA[(sy + 1u) * 16u + sx], s_MipA[(sy + 1u) * 16u + sx + 1u]));
                }
                else
                {
                    md = min(
                        min(s_MipB[sy * 16u + sx], s_MipB[sy * 16u + sx + 1u]),
                        min(s_MipB[(sy + 1u) * 16u + sx], s_MipB[(sy + 1u) * 16u + sx + 1u]));
                }

                // Conservative odd-dimension border fold from read-only uVisBuffer.
                if (oddX && tx == dstW - 1u)
                {
                    let x0 = (prevW - 1u) << (k - 1u);
                    let y0 = ty << k;
                    let y1 = (ty + 1u) << k;
                    md = min(md, minVisRect(x0, y0, pc.baseW, y1));
                }
                if (oddY && ty == dstH - 1u)
                {
                    let x0 = tx << k;
                    let x1 = (tx + 1u) << k;
                    let y0 = (prevH - 1u) << (k - 1u);
                    md = min(md, minVisRect(x0, y0, x1, pc.baseH));
                    if (oddX && tx == dstW - 1u)
                    {
                        md = min(md, minVisRect((prevW - 1u) << (k - 1u), y0, pc.baseW, pc.baseH));
                    }
                }
                writeDstMip(k, uint2(tx, ty), md);
            }

            if ((k & 1u) == 1u)
            {
                s_MipB[lid.y * 16u + lid.x] = md;
            }
            else
            {
                s_MipA[lid.y * 16u + lid.x] = md;
            }
            GroupMemoryBarrierWithGroupSync();
        }
        return;
    }

    // Pass B: single workgroup reduces Mip 4 (uSrcMip) -> Mip 5..N-1 in shared memory.
    var prevW = pc.srcW;
    var prevH = pc.srcH;
    var dstW = max(1u, pc.baseW >> 5u);
    var dstH = max(1u, pc.baseH >> 5u);
    let maxSrcX = prevW - 1u;
    let maxSrcY = prevH - 1u;
    let oddX0 = (prevW & 1u) != 0u;
    let oddY0 = (prevH & 1u) != 0u;

    for (uint ty = lid.y; ty < dstH; ty += 16u)
    {
        for (uint tx = lid.x; tx < dstW; tx += 16u)
        {
            let sx = tx * 2u;
            let sy = ty * 2u;
            let d00 = uSrcMip[uint2(min(sx, maxSrcX), min(sy, maxSrcY))];
            let d10 = uSrcMip[uint2(min(sx + 1u, maxSrcX), min(sy, maxSrcY))];
            let d01 = uSrcMip[uint2(min(sx, maxSrcX), min(sy + 1u, maxSrcY))];
            let d11 = uSrcMip[uint2(min(sx + 1u, maxSrcX), min(sy + 1u, maxSrcY))];
            var md = min(min(d00, d10), min(d01, d11));
            if (oddX0)
            {
                let ex = min(sx + 2u, maxSrcX);
                md = min(md, uSrcMip[uint2(ex, min(sy, maxSrcY))]);
                md = min(md, uSrcMip[uint2(ex, min(sy + 1u, maxSrcY))]);
            }
            if (oddY0)
            {
                let ey = min(sy + 2u, maxSrcY);
                md = min(md, uSrcMip[uint2(min(sx, maxSrcX), ey)]);
                md = min(md, uSrcMip[uint2(min(sx + 1u, maxSrcX), ey)]);
                if (oddX0)
                {
                    md = min(md, uSrcMip[uint2(min(sx + 2u, maxSrcX), ey)]);
                }
            }
            uDstMip0[uint2(tx, ty)] = md;
            if (dstW * dstH <= 4096u)
            {
                s_MipA[ty * dstW + tx] = md;
            }
        }
    }
    AllMemoryBarrierWithGroupSync();

    for (uint k = 1u; k < pc.dstMipCount; ++k)
    {
        prevW = dstW;
        prevH = dstH;
        dstW = max(1u, pc.baseW >> (5u + k));
        dstH = max(1u, pc.baseH >> (5u + k));
        let fromB = (k & 1u) == 0u;
        let useShared = (prevW * prevH) <= (fromB ? 1024u : 4096u);
        let writeToB = (k & 1u) == 1u;
        let cacheDst = (dstW * dstH) <= (writeToB ? 1024u : 4096u);

        for (uint ty = lid.y; ty < dstH; ty += 16u)
        {
            for (uint tx = lid.x; tx < dstW; tx += 16u)
            {
                let md = reduce3x3PassB(k - 1u, fromB, tx, ty, prevW, prevH, useShared);
                writeDstMip(k, uint2(tx, ty), md);
                if (cacheDst)
                {
                    let flat = ty * dstW + tx;
                    if (writeToB)
                    {
                        s_MipB[flat] = md;
                    }
                    else
                    {
                        s_MipA[flat] = md;
                    }
                }
            }
        }
        AllMemoryBarrierWithGroupSync();
    }
}
