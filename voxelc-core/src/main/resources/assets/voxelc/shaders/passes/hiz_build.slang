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

[[vk::binding(0, 0)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 0)]] RWTexture2D<float> uSrcMip;
[[vk::binding(2, 0)]] RWTexture2D<float> uDstMip0;
[[vk::binding(3, 0)]] RWTexture2D<float> uDstMip1;
[[vk::binding(4, 0)]] RWTexture2D<float> uDstMip2;
[[vk::binding(5, 0)]] RWTexture2D<float> uDstMip3;
[[vk::binding(6, 0)]] RWTexture2D<float> uDstMip4;
[[vk::binding(7, 0)]] RWTexture2D<float> uDstMip5;
[[vk::binding(8, 0)]] RWTexture2D<float> uDstMip6;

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

float reduce3x3FromSharedA(uint tx, uint ty, uint prevW, uint prevH)
{
    let sx = tx * 2u;
    let sy = ty * 2u;
    let maxX = prevW - 1u;
    let maxY = prevH - 1u;

    let d00 = s_MipA[min(sy, maxY) * prevW + min(sx, maxX)];
    let d10 = s_MipA[min(sy, maxY) * prevW + min(sx + 1u, maxX)];
    let d01 = s_MipA[min(sy + 1u, maxY) * prevW + min(sx, maxX)];
    let d11 = s_MipA[min(sy + 1u, maxY) * prevW + min(sx + 1u, maxX)];
    var md = min(min(d00, d10), min(d01, d11));

    let oddX = (prevW & 1u) != 0u;
    let oddY = (prevH & 1u) != 0u;
    if (oddX)
    {
        let ex = min(sx + 2u, maxX);
        md = min(md, s_MipA[min(sy, maxY) * prevW + ex]);
        md = min(md, s_MipA[min(sy + 1u, maxY) * prevW + ex]);
    }
    if (oddY)
    {
        let ey = min(sy + 2u, maxY);
        md = min(md, s_MipA[ey * prevW + min(sx, maxX)]);
        md = min(md, s_MipA[ey * prevW + min(sx + 1u, maxX)]);
        if (oddX)
        {
            md = min(md, s_MipA[ey * prevW + min(sx + 2u, maxX)]);
        }
    }
    return md;
}

float reduce3x3FromSharedB(uint tx, uint ty, uint prevW, uint prevH)
{
    let sx = tx * 2u;
    let sy = ty * 2u;
    let maxX = prevW - 1u;
    let maxY = prevH - 1u;

    let d00 = s_MipB[min(sy, maxY) * prevW + min(sx, maxX)];
    let d10 = s_MipB[min(sy, maxY) * prevW + min(sx + 1u, maxX)];
    let d01 = s_MipB[min(sy + 1u, maxY) * prevW + min(sx, maxX)];
    let d11 = s_MipB[min(sy + 1u, maxY) * prevW + min(sx + 1u, maxX)];
    var md = min(min(d00, d10), min(d01, d11));

    let oddX = (prevW & 1u) != 0u;
    let oddY = (prevH & 1u) != 0u;
    if (oddX)
    {
        let ex = min(sx + 2u, maxX);
        md = min(md, s_MipB[min(sy, maxY) * prevW + ex]);
        md = min(md, s_MipB[min(sy + 1u, maxY) * prevW + ex]);
    }
    if (oddY)
    {
        let ey = min(sy + 2u, maxY);
        md = min(md, s_MipB[ey * prevW + min(sx, maxX)]);
        md = min(md, s_MipB[ey * prevW + min(sx + 1u, maxX)]);
        if (oddX)
        {
            md = min(md, s_MipB[ey * prevW + min(sx + 2u, maxX)]);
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
            if (ty * dstW + tx < 4096u)
            {
                s_MipA[ty * dstW + tx] = md;
            }
        }
    }
    GroupMemoryBarrierWithGroupSync();

    for (uint k = 1u; k < pc.dstMipCount; ++k)
    {
        prevW = dstW;
        prevH = dstH;
        dstW = max(1u, pc.baseW >> (5u + k));
        dstH = max(1u, pc.baseH >> (5u + k));

        for (uint ty = lid.y; ty < dstH; ty += 16u)
        {
            for (uint tx = lid.x; tx < dstW; tx += 16u)
            {
                let md = ((k & 1u) == 1u)
                    ? reduce3x3FromSharedA(tx, ty, prevW, prevH)
                    : reduce3x3FromSharedB(tx, ty, prevW, prevH);
                writeDstMip(k, uint2(tx, ty), md);
                let flat = ty * dstW + tx;
                if ((k & 1u) == 1u)
                {
                    if (flat < 1024u)
                    {
                        s_MipB[flat] = md;
                    }
                }
                else
                {
                    if (flat < 4096u)
                    {
                        s_MipA[flat] = md;
                    }
                }
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
}
