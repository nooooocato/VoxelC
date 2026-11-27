module hiz_build;

import common.config;
import common.visibility;

// Current-Frame Exact Hi-Z Pyramid Builder (Spec 3.4 & 4.4).
// mode == 0: builds Mip 0 directly from unified 64-bit visBuffer (sky -> 0.0).
// mode != 0: conservative odd-dimension 3x3 min-depth downsample for Reversed-Z.

struct HiZBuildPushConstants
{
    uint mode;
    uint srcW;
    uint srcH;
    uint dstW;
    uint dstH;
};

[[vk::push_constant]] ConstantBuffer<HiZBuildPushConstants> pc;

[[vk::binding(0, 0)]] StructuredBuffer<uint64_t> uVisBuffer;
[[vk::binding(1, 0)]] RWTexture2D<float> uSrcMip;
[[vk::binding(2, 0)]] RWTexture2D<float> uDstMip;

[shader("compute")]
[numthreads(kHizLocalX, kHizLocalY, 1)]
void hiZBuildMain(uint3 tid : SV_DispatchThreadID)
{
    if (tid.x >= pc.dstW || tid.y >= pc.dstH)
    {
        return;
    }

    if (pc.mode == 0u)
    {
        let pixelIdx = tid.y * pc.srcW + tid.x;
        let packed = uVisBuffer[pixelIdx];
        uDstMip[tid.xy] = isSkyVis(packed) ? 0.0 : unpackVisRevZ(packed);
        return;
    }

    let sx = tid.x * 2u;
    let sy = tid.y * 2u;
    let maxSrcX = pc.srcW - 1u;
    let maxSrcY = pc.srcH - 1u;

    let d00 = uSrcMip[uint2(min(sx, maxSrcX), min(sy, maxSrcY))];
    let d10 = uSrcMip[uint2(min(sx + 1u, maxSrcX), min(sy, maxSrcY))];
    let d01 = uSrcMip[uint2(min(sx, maxSrcX), min(sy + 1u, maxSrcY))];
    let d11 = uSrcMip[uint2(min(sx + 1u, maxSrcX), min(sy + 1u, maxSrcY))];
    var minDepth = min(min(d00, d10), min(d01, d11));

    let oddX = (pc.srcW & 1u) != 0u;
    let oddY = (pc.srcH & 1u) != 0u;

    if (oddX)
    {
        let ex = min(sx + 2u, maxSrcX);
        minDepth = min(minDepth, uSrcMip[uint2(ex, min(sy, maxSrcY))]);
        minDepth = min(minDepth, uSrcMip[uint2(ex, min(sy + 1u, maxSrcY))]);
    }
    if (oddY)
    {
        let ey = min(sy + 2u, maxSrcY);
        minDepth = min(minDepth, uSrcMip[uint2(min(sx, maxSrcX), ey)]);
        minDepth = min(minDepth, uSrcMip[uint2(min(sx + 1u, maxSrcX), ey)]);
        if (oddX)
        {
            minDepth = min(minDepth, uSrcMip[uint2(min(sx + 2u, maxSrcX), ey)]);
        }
    }

    uDstMip[tid.xy] = minDepth;
}
