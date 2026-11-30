module quad_math;

// Geometry, homography, frustum, axial backface, and Hi-Z occlusion math (Spec 2.2 & 6.1).

public struct PlaneBasis
{
    public float3 originOffset;
    public float3 tU;
    public float3 tV;
    public float3 normal;
    public float2 stSign;
    public float2 stOffset;
};

// Canonical QuadDirection tangent & blit (s, t) basis (Spec 2.2).
// dir: 0=+X (EAST), 1=-X (WEST), 2=+Y (UP), 3=-Y (DOWN), 4=+Z (SOUTH), 5=-Z (NORTH).
public PlaneBasis buildPlaneBasis(uint dir)
{
    PlaneBasis b;
    switch (dir)
    {
        case 0u: // +X EAST
            b.originOffset = float3(1.0, 0.0, 0.0);
            b.tU = float3(0.0, 0.0, 1.0);
            b.tV = float3(0.0, 1.0, 0.0);
            b.normal = float3(1.0, 0.0, 0.0);
            b.stSign = float2(-1.0, -1.0);
            b.stOffset = float2(1.0, 1.0);
            break;
        case 1u: // -X WEST
            b.originOffset = float3(0.0, 0.0, 0.0);
            b.tU = float3(0.0, 0.0, 1.0);
            b.tV = float3(0.0, 1.0, 0.0);
            b.normal = float3(-1.0, 0.0, 0.0);
            b.stSign = float2(1.0, -1.0);
            b.stOffset = float2(0.0, 1.0);
            break;
        case 2u: // +Y UP
            b.originOffset = float3(0.0, 1.0, 0.0);
            b.tU = float3(1.0, 0.0, 0.0);
            b.tV = float3(0.0, 0.0, 1.0);
            b.normal = float3(0.0, 1.0, 0.0);
            b.stSign = float2(1.0, 1.0);
            b.stOffset = float2(0.0, 0.0);
            break;
        case 3u: // -Y DOWN
            b.originOffset = float3(0.0, 0.0, 0.0);
            b.tU = float3(1.0, 0.0, 0.0);
            b.tV = float3(0.0, 0.0, 1.0);
            b.normal = float3(0.0, -1.0, 0.0);
            b.stSign = float2(1.0, -1.0);
            b.stOffset = float2(0.0, 1.0);
            break;
        case 4u: // +Z SOUTH
            b.originOffset = float3(0.0, 0.0, 1.0);
            b.tU = float3(1.0, 0.0, 0.0);
            b.tV = float3(0.0, 1.0, 0.0);
            b.normal = float3(0.0, 0.0, 1.0);
            b.stSign = float2(1.0, -1.0);
            b.stOffset = float2(0.0, 1.0);
            break;
        default: // 5u: -Z NORTH
            b.originOffset = float3(0.0, 0.0, 0.0);
            b.tU = float3(1.0, 0.0, 0.0);
            b.tV = float3(0.0, 1.0, 0.0);
            b.normal = float3(0.0, 0.0, -1.0);
            b.stSign = float2(-1.0, -1.0);
            b.stOffset = float2(1.0, 1.0);
            break;
    }
    return b;
}

public float4 extractColumn(float4x4 m, int col)
{
    return float4(m[0][col], m[1][col], m[2][col], m[3][col]);
}

// Computes inverse 3x3 screen homography rows mapping pixel (px, py, 1) -> (u*w, v*w, w).
public void computeInvScreenHomography(
    float3 originCamRel,
    float3 edgeU,
    float3 edgeV,
    float4x4 camRelViewProj,
    float2 viewport,
    out float3 invH0,
    out float3 invH1,
    out float3 invH2)
{
    let c0 = mul(camRelViewProj, float4(originCamRel, 1.0));
    let du = mul(camRelViewProj, float4(edgeU, 0.0));
    let dv = mul(camRelViewProj, float4(edgeV, 0.0));

    let hx = float3((du.x + du.w) * 0.5 * viewport.x, (dv.x + dv.w) * 0.5 * viewport.x, (c0.x + c0.w) * 0.5 * viewport.x);
    let hy = float3((du.y + du.w) * 0.5 * viewport.y, (dv.y + dv.w) * 0.5 * viewport.y, (c0.y + c0.w) * 0.5 * viewport.y);
    let hw = float3(du.w, dv.w, c0.w);

    let cof0 = cross(hy, hw);
    let cof1 = cross(hw, hx);
    let cof2 = cross(hx, hy);
    let det = dot(hx, cof0);
    let invDet = abs(det) > 1e-12 ? rcp(det) : 0.0;
    invH0 = float3(cof0.x, cof1.x, cof2.x) * invDet;
    invH1 = float3(cof0.y, cof1.y, cof2.y) * invDet;
    invH2 = float3(cof0.z, cof1.z, cof2.z) * invDet;
}

// Evaluates perspective-correct plane (u, v) from inverse screen homography rows at pixel center.
public float2 solveScreenToPlaneUv(
    float3 invHRow0,
    float3 invHRow1,
    float3 invHRow2,
    float2 pixelCenter)
{
    let p = float3(pixelCenter, 1.0);
    let uw = dot(invHRow0, p);
    let vw = dot(invHRow1, p);
    let w = dot(invHRow2, p);
    let invW = abs(w) > 1e-12 ? rcp(w) : 0.0;
    return float2(uw * invW, vw * invW);
}

// Evaluates perspective-correct plane (u, v) and exact analytic screen-space Jacobian (dUV/dx, dUV/dy).
public float2 solveScreenToPlaneUv(
    float3 invHRow0,
    float3 invHRow1,
    float3 invHRow2,
    float2 pixelCenter,
    out float2 dUvDx,
    out float2 dUvDy)
{
    let p = float3(pixelCenter, 1.0);
    let uw = dot(invHRow0, p);
    let vw = dot(invHRow1, p);
    let w = dot(invHRow2, p);
    let invW = abs(w) > 1e-12 ? rcp(w) : 0.0;
    let uv = float2(uw * invW, vw * invW);

    // Quotient rule: d(uw / w)/dx = (invHRow0.x - uv.x * invHRow2.x) / w
    dUvDx = float2(
        (invHRow0.x - uv.x * invHRow2.x) * invW,
        (invHRow1.x - uv.y * invHRow2.x) * invW
    );
    dUvDy = float2(
        (invHRow0.y - uv.x * invHRow2.y) * invW,
        (invHRow1.y - uv.y * invHRow2.y) * invW
    );
    return uv;
}

public bool intersectsFrustumAabb(float4 frustumPlanes[6], float3 bmin, float3 bmax)
{
    [unroll]
    for (int i = 0; i < 6; ++i)
    {
        let plane = frustumPlanes[i];
        let pVertex = float3(
            plane.x >= 0.0 ? bmax.x : bmin.x,
            plane.y >= 0.0 ? bmax.y : bmin.y,
            plane.z >= 0.0 ? bmax.z : bmin.z
        );
        if (dot(plane.xyz, pVertex) + plane.w < 0.0)
        {
            return false;
        }
    }
    return true;
}

// Axial backface cull with bobMargin tolerance (Spec 3.6 & 6.1).
// planeOriginCamRel is (planePos - camPos), so camera is at origin; front-facing iff dot(normal, -planeOriginCamRel) >= -bobMargin.
public bool isAxialFrontFacing(uint dir, float3 planeOriginCamRel, float bobMargin)
{
    switch (dir)
    {
        case 0u: return -planeOriginCamRel.x >= -bobMargin;
        case 1u: return  planeOriginCamRel.x >= -bobMargin;
        case 2u: return -planeOriginCamRel.y >= -bobMargin;
        case 3u: return  planeOriginCamRel.y >= -bobMargin;
        case 4u: return -planeOriginCamRel.z >= -bobMargin;
        default: return  planeOriginCamRel.z >= -bobMargin;
    }
}

// Conservative Reversed-Z Hi-Z test for a screen-space pixel rectangle [minPx, maxPx].
// Returns true iff every covered Hi-Z texel has stored min-depth strictly closer than maxRevZ.
bool isScreenRectOccludedByHiZWithSpan(
    Sampler2D<float> hiZSampler,
    uint4 hiZParams,
    float2 minPx,
    float2 maxPx,
    float maxRevZ,
    int mipBias,
    uint maxSpan)
{
    let mipCount = hiZParams.y;
    let widthU = max(hiZParams.z, 1u);
    let heightU = max(hiZParams.w, 1u);
    let width = float(widthU);
    let height = float(heightU);
    if (mipCount == 0u || maxRevZ >= 1.0)
    {
        return false;
    }

    let clampedMin = clamp(minPx, float2(0.0, 0.0), float2(width - 1.0, height - 1.0));
    let clampedMax = clamp(maxPx, float2(0.0, 0.0), float2(width - 1.0, height - 1.0));
    let minI = uint2(floor(clampedMin));
    let maxI = uint2(floor(clampedMax));
    let extent = max(float2(maxI - minI + uint2(1u, 1u)), float2(1.0, 1.0));
    let maxDim = max(extent.x, extent.y);

    var mip = uint(clamp(int(ceil(log2(maxDim))) - mipBias, 0, int(mipCount - 1u)));
    var mipW = max(1u, widthU >> mip);
    var mipH = max(1u, heightU >> mip);
    var tx0 = min(minI.x >> mip, mipW - 1u);
    var tx1 = min(maxI.x >> mip, mipW - 1u);
    var ty0 = min(minI.y >> mip, mipH - 1u);
    var ty1 = min(maxI.y >> mip, mipH - 1u);

    if ((tx1 - tx0) > maxSpan || (ty1 - ty0) > maxSpan)
    {
        mip = min(mip + 1u, mipCount - 1u);
        mipW = max(1u, widthU >> mip);
        mipH = max(1u, heightU >> mip);
        tx0 = min(minI.x >> mip, mipW - 1u);
        tx1 = min(maxI.x >> mip, mipW - 1u);
        ty0 = min(minI.y >> mip, mipH - 1u);
        ty1 = min(maxI.y >> mip, mipH - 1u);
    }

    let invMipSize = float2(1.0 / float(mipW), 1.0 / float(mipH));
    let mipF = float(mip);

#ifndef USE_SAMPLER_FILTER_MINMAX
#define USE_SAMPLER_FILTER_MINMAX 0
#endif
#if USE_SAMPLER_FILTER_MINMAX
    if ((tx1 - tx0) <= 1u && (ty1 - ty0) <= 1u)
    {
        let uv = (float2(float(tx0 + tx1), float(ty0 + ty1)) * 0.5 + float2(0.5, 0.5)) * invMipSize;
        let minHiZ = hiZSampler.SampleLevel(uv, mipF);
        return maxRevZ < minHiZ;
    }
#endif

    var minHiZ = 1.0;

    for (uint ty = ty0; ty <= ty1; ++ty)
    {
        for (uint tx = tx0; tx <= tx1; ++tx)
        {
            let uv = (float2(float(tx), float(ty)) + float2(0.5, 0.5)) * invMipSize;
            minHiZ = min(minHiZ, hiZSampler.SampleLevel(uv, mipF));
        }
    }

    // Reversed-Z: larger depth is closer to camera. Occluded if nearest candidate < farthest occluder.
    return maxRevZ < minHiZ;
}

public bool isScreenRectOccludedByHiZ(
    Sampler2D<float> hiZSampler,
    uint4 hiZParams,
    float2 minPx,
    float2 maxPx,
    float maxRevZ)
{
    return isScreenRectOccludedByHiZWithSpan(hiZSampler, hiZParams, minPx, maxPx, maxRevZ, 2, 3u);
}

// Fast <=4-tap (2x2) Hi-Z test for per-quad culling.
public bool isScreenRectOccludedByHiZ2x2(
    Sampler2D<float> hiZSampler,
    uint4 hiZParams,
    float2 minPx,
    float2 maxPx,
    float maxRevZ)
{
    return isScreenRectOccludedByHiZWithSpan(hiZSampler, hiZParams, minPx, maxPx, maxRevZ, 1, 1u);
}

public bool isSectionOccludedByHiZ(
    Sampler2D<float> hiZSampler,
    float4x4 camRelViewProj,
    uint4 hiZParams,
    float3 aabbMinCamRel,
    float3 aabbMaxCamRel,
    float nearEps)
{
    let width = float(max(hiZParams.z, 1u));
    let height = float(max(hiZParams.w, 1u));

    var minPx = float2(width, height);
    var maxPx = float2(-1.0, -1.0);
    var maxRevZ = 0.0;

    [unroll]
    for (int i = 0; i < 8; ++i)
    {
        let corner = float3(
            (i & 1) != 0 ? aabbMaxCamRel.x : aabbMinCamRel.x,
            (i & 2) != 0 ? aabbMaxCamRel.y : aabbMinCamRel.y,
            (i & 4) != 0 ? aabbMaxCamRel.z : aabbMinCamRel.z
        );
        let clip = mul(camRelViewProj, float4(corner, 1.0));
        if (clip.w <= nearEps)
        {
            // Straddles or behind near plane: conservatively visible.
            return false;
        }
        let invW = rcp(clip.w);
        let ndc = clip.xyz * invW;
        let px = float2((ndc.x * 0.5 + 0.5) * width, (ndc.y * 0.5 + 0.5) * height);
        minPx = min(minPx, px);
        maxPx = max(maxPx, px);
        maxRevZ = max(maxRevZ, clamp(ndc.z, 0.0, 1.0));
    }

    if (maxPx.x < 0.0 || maxPx.y < 0.0 || minPx.x >= width || minPx.y >= height)
    {
        return true;
    }

    return isScreenRectOccludedByHiZ(hiZSampler, hiZParams, minPx, maxPx, maxRevZ);
}
