module quad_math;

import common.backend_config;
import common.v2_types;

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
    if (mipCount == 0u || maxRevZ >= 1.0)
    {
        return false;
    }

    return ActiveHiZQuery.isOccluded(
        hiZSampler, hiZParams, minPx, maxPx, maxRevZ, mipBias, maxSpan);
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

// Quintic C2-continuous Hermite S-curve (6t^5 - 15t^4 + 10t^3): zero 1st & 2nd derivatives
// at both endpoints to avoid C0 linear Mach-band transition rings.
public float smootherstep01(float t)
{
    let x = saturate(t);
    return x * x * x * (x * (x * 6.0 - 15.0) + 10.0);
}

// Perceptual inverse-distance (1/d, proportional to retinal angular texel size) Quintic S-curve
// mapped over [d0, d1]. Uses a single rsqrt() inside the band with zero ALU outside.
public float invDistSCurve(float distSq, float d0, float d1)
{
    let safeD0 = max(d0, 1e-3);
    let safeD1 = max(d1, safeD0);
    if (distSq <= safeD0 * safeD0)
    {
        return 0.0;
    }
    if (distSq >= safeD1 * safeD1)
    {
        return 1.0;
    }
    let invD = rsqrt(distSq);
    let invD0 = rcp(safeD0);
    let invD1 = rcp(safeD1);
    return smootherstep01((invD0 - invD) * rcp(max(invD0 - invD1, 1e-6)));
}

// Deterministic [0, 1) hash per primitive or strand ID for pop-free LOD dithering.
public float cutoutLodHash01(uint key)
{
    uint h = key * 747796405u + 2891336453u;
    h = ((h >> ((h >> 28u) + 4u)) ^ h) * 277803737u;
    h = (h >> 22u) ^ h;
    return float(h & 0xFFFFu) * (1.0 / 65536.0);
}

// World Y-axis elevation multiplier (100% camera-rotation invariant):
// Horizon-level canopy walls (|y|/d ~ 0) solidify slightly earlier (0.90x) where trees stack
// densely, while sky-silhouetted crowns and deep undergrowth (high |y|/d) stay fluffy/cutout
// up to 1.30x farther out.
public float evalCutoutLodVerticalGain(float3 centerCamRel, float distSq)
{
    let absSinElev = abs(centerCamRel.y) * rsqrt(max(distSq, 1e-4));
    let elevT = smootherstep01(absSinElev * 1.6);
    return lerp(0.90, 1.30, elevT);
}

// Geometric octave band [center/1.38, center*1.38] evaluated with a C2 Quintic S-curve in
// inverse-distance (1/d) space so transition progress tracks retinal angular shrinkage without kinks.
public float evalCutoutLodTransitionProb(
    float3 centerCamRel, float distSq, float centerDist, float minHalfBand)
{
    let effectiveCenter = centerDist * evalCutoutLodVerticalGain(centerCamRel, distSq);
    if (minHalfBand <= 0.0)
    {
        return distSq > (effectiveCenter * effectiveCenter) ? 1.0 : 0.0;
    }
    let d0 = max(1.0, min(effectiveCenter - minHalfBand, effectiveCenter * (1.0 / 1.38)));
    let d1 = max(effectiveCenter + minHalfBand, effectiveCenter * 1.38);
    return invDistSCurve(distSq, d0, d1);
}

// Bottom-up decimation + top-down length-preserving stretch for vertical hanging vine chains
// (CUTOUT_LOD_VINE = 6). Shared by quad_setup and shading_common so Visibility-Buffer UV
// reconstruction matches stretched vine geometry bit-for-bit.
public bool evalVineLodStretch(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    float3 originCamRel,
    out float3 outOriginCamRel,
    out float3 outEdgeU,
    out float3 outEdgeV)
{
    outOriginCamRel = originCamRel;
    outEdgeU = gq.edgeU;
    outEdgeV = gq.edgeV;

    let lodFlags = decodeFrameCutoutLodFlags(frame);
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((lodFlags & requiredFlags) != requiredFlags)
    {
        return true;
    }
    let clutterDist = decodeFrameCutoutLodClutterDist(frame);
    if (clutterDist == 0u)
    {
        return true;
    }

    let rankFromTop = (gq.packedLight >> 16u) & 0xFu;
    let belowCount = (gq.packedLight >> 20u) & 0xFu;
    let colId = (gq.packedLight >> 24u) & 0xFFu;
    let isVerticalU = abs(gq.edgeU.y) > 0.5 && abs(gq.edgeU.y) >= abs(gq.edgeV.y);
    let isVerticalV = !isVerticalU && abs(gq.edgeV.y) > 0.5;
    if (!isVerticalU && !isVerticalV)
    {
        return true;
    }

    // Anchor distance to the strand's top block so every quad in one vertical vine strand
    // evaluates the exact same distance, hash, and stride (atomic strand LOD, zero gaps/overlap).
    let quadCenter = 0.5 * (gq.edgeU + gq.edgeV);
    let chainTopCamRel = originCamRel + float3(quadCenter.x, quadCenter.y + float(rankFromTop), quadCenter.z);
    let distSq = dot(chainTopCamRel, chainTopCamRel);
    let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));
    let chainU01 = cutoutLodHash01((slot << 8u) | colId);
    let baseDist = float(clutterDist);

    // Extreme horizon fade-out only past 2.8x clutterDist (~200m) so distant jungle hills keep
    // their iconic hanging vine silhouettes.
    let farCullProb = evalCutoutLodTransitionProb(chainTopCamRel, distSq, baseDist * 2.8, minHalfBand);
    if (chainU01 < farCullProb)
    {
        return false;
    }

    if (rankFromTop == 0u && belowCount == 0u)
    {
        return true;
    }

    let lod2Prob = evalCutoutLodTransitionProb(chainTopCamRel, distSq, baseDist * 1.25, minHalfBand);
    let lod1Prob = evalCutoutLodTransitionProb(chainTopCamRel, distSq, baseDist * 0.65, minHalfBand);
    let stride = (chainU01 < lod2Prob) ? 4u : ((chainU01 < lod1Prob) ? 2u : 1u);
    if ((rankFromTop & (stride - 1u)) != 0u)
    {
        return false;
    }

    let span = min(stride, belowCount + 1u);
    if (span <= 1u)
    {
        return true;
    }

    let extraDown = float(span - 1u);
    if (isVerticalV)
    {
        if (outEdgeV.y < 0.0)
        {
            outEdgeV.y -= extraDown;
        }
        else
        {
            outOriginCamRel.y -= extraDown;
            outEdgeV.y += extraDown;
        }
    }
    else
    {
        if (outEdgeU.y < 0.0)
        {
            outEdgeU.y -= extraDown;
        }
        else
        {
            outOriginCamRel.y -= extraDown;
            outEdgeU.y += extraDown;
        }
    }
    return true;
}
