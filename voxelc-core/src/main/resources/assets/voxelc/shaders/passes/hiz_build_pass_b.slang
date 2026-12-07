module hiz_build_pass_b;

// Stage 1 Pass B: Single-workgroup Hi-Z Pyramid tail builder (Mip 5..N-1 from Mip 4).
// Reads Mip 4 via Sampler2D<float>.Load (TLD.LZ through L1 Texture Cache) and reduces
// remaining mip levels in 20 KiB shared memory with conservative odd-dimension 3x3 min-depth.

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

[[vk::binding(0, 1)]] Sampler2D<float> uSrcMip;
[[vk::binding(1, 1)]] RWTexture2D<float> uDstMip0;
[[vk::binding(2, 1)]] RWTexture2D<float> uDstMip1;
[[vk::binding(3, 1)]] RWTexture2D<float> uDstMip2;
[[vk::binding(4, 1)]] RWTexture2D<float> uDstMip3;
[[vk::binding(5, 1)]] RWTexture2D<float> uDstMip4;
[[vk::binding(6, 1)]] RWTexture2D<float> uDstMip5;
[[vk::binding(7, 1)]] RWTexture2D<float> uDstMip6;

groupshared float s_MipA[4096];
groupshared float s_MipB[1024];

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
void hiZBuildPassBMain(uint3 lid : SV_GroupThreadID)
{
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
            let x0 = int(min(sx, maxSrcX));
            let x1 = int(min(sx + 1u, maxSrcX));
            let y0 = int(min(sy, maxSrcY));
            let y1 = int(min(sy + 1u, maxSrcY));
            let d00 = uSrcMip.Load(int3(x0, y0, 0));
            let d10 = uSrcMip.Load(int3(x1, y0, 0));
            let d01 = uSrcMip.Load(int3(x0, y1, 0));
            let d11 = uSrcMip.Load(int3(x1, y1, 0));
            var md = min(min(d00, d10), min(d01, d11));
            if (oddX0)
            {
                let ex = int(min(sx + 2u, maxSrcX));
                md = min(md, uSrcMip.Load(int3(ex, y0, 0)));
                md = min(md, uSrcMip.Load(int3(ex, y1, 0)));
            }
            if (oddY0)
            {
                let ey = int(min(sy + 2u, maxSrcY));
                md = min(md, uSrcMip.Load(int3(x0, ey, 0)));
                md = min(md, uSrcMip.Load(int3(x1, ey, 0)));
                if (oddX0)
                {
                    md = min(md, uSrcMip.Load(int3(int(min(sx + 2u, maxSrcX)), ey, 0)));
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
