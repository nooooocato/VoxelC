module quad_setup_common;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.material_eval;

// Shared near-plane clipping, screen homography setup, depth bias, and Nanite micro-quad
// direct scatter for both quad_setup and quad_setup_dynamic (Spec 2.5, 4.4, 5.1 #6, 6.1).

public struct PreClipQuad
{
    public bool valid;
    public float4 c0;
    public float4 du;
    public float4 dv;
    public float2 screenPoly[5];
    public int clipCount;
    public int4 pixelRect;
    public float maxNdcZ;
};

public struct ClipSetupResult
{
    public bool valid;
    public RasterQuad rq;
    public int4 pixelRect; // (minPx, minPy, maxPx, maxPy)
    public uint pixelArea;
};

public uint packCornerBits(float a, float b)
{
    return (a > 0.0 ? 1u : 0u) | (b > 0.0 ? 2u : 0u);
}

public EdgeEq makeEdgeEq(float3 abc)
{
    EdgeEq e;
    e.abc = abc;
    e.cornerBits = packCornerBits(abc.x, abc.y);
    return e;
}

// Clips a convex clip-space polygon (up to 4 input vertices) against w >= nearEps.
// Returns the clipped vertex count (0..5).
public int clipPolygonNearW(
    float4 inVerts[4],
    int inCount,
    float nearEps,
    out float4 outVerts[5])
{
    int outCount = 0;
    [unroll]
    for (int i = 0; i < 5; ++i)
    {
        outVerts[i] = float4(0.0, 0.0, 0.0, 1.0);
    }
    if (inCount <= 0)
    {
        return 0;
    }

    var prev = inVerts[inCount - 1];
    var prevInside = prev.w >= nearEps;

    for (int i = 0; i < inCount; ++i)
    {
        let curr = inVerts[i];
        let currInside = curr.w >= nearEps;

        if (currInside != prevInside)
        {
            let denom = curr.w - prev.w;
            let t = abs(denom) > 1e-12 ? saturate((nearEps - prev.w) / denom) : 0.0;
            if (outCount < 5)
            {
                outVerts[outCount++] = lerp(prev, curr, t);
            }
        }
        if (currInside && outCount < 5)
        {
            outVerts[outCount++] = curr;
        }
        prev = curr;
        prevInside = currInside;
    }
    return outCount;
}

// Scales Reversed-Z depth plane, maxNdcZ, and 5th edge by (1.0 + tier * 5e-4) (Spec 4.4).
public void applyDepthBiasTier(inout RasterQuad rq, uint tier)
{
    if (tier == 0u)
    {
        return;
    }
    let scale = 1.0 + float(tier) * 5e-4;
    rq.depthPlane *= scale;
    rq.maxNdcZ = clamp(rq.maxNdcZ * scale, 0.0, 1.0);
    // 5th edge: ndcZ <= 1.0  <=>  1.0 - dot(depthPlane, (px, py, 1)) >= 0
    rq.edges[4] = makeEdgeEq(float3(-rq.depthPlane.x, -rq.depthPlane.y, 1.0 - rq.depthPlane.z));
}

// Stage 1 of quad setup: transforms, near-clips, and computes screen pixel AABB + maxNdcZ
// before homography/edge setup so Hi-Z culling can reject occluded quads early.
public PreClipQuad preSetupClipQuad(
    float3 originCamRel,
    float3 edgeU,
    float3 edgeV,
    float4x4 camRelViewProj,
    uint2 viewport,
    float nearEps,
    bool isTriangle)
{
    PreClipQuad pre;
    pre.valid = false;
    pre.c0 = float4(0.0, 0.0, 0.0, 1.0);
    pre.du = float4(0.0, 0.0, 0.0, 0.0);
    pre.dv = float4(0.0, 0.0, 0.0, 0.0);
    [unroll]
    for (int i = 0; i < 5; ++i)
    {
        pre.screenPoly[i] = float2(0.0, 0.0);
    }
    pre.clipCount = 0;
    pre.pixelRect = int4(0, 0, -1, -1);
    pre.maxNdcZ = 0.0;

    let c0 = mul(camRelViewProj, float4(originCamRel, 1.0));
    let du = mul(camRelViewProj, float4(edgeU, 0.0));
    let dv = mul(camRelViewProj, float4(edgeV, 0.0));

    float4 polyIn[4];
    polyIn[0] = c0;
    polyIn[1] = c0 + du;
    if (isTriangle)
    {
        polyIn[2] = c0 + dv;
        polyIn[3] = c0;
    }
    else
    {
        polyIn[2] = c0 + du + dv;
        polyIn[3] = c0 + dv;
    }

    float4 clipped[5];
    let clipCount = clipPolygonNearW(polyIn, isTriangle ? 3 : 4, nearEps, clipped);
    if (clipCount < 3)
    {
        return pre;
    }

    let fw = float(viewport.x);
    let fh = float(viewport.y);
    var minPx = float2(fw, fh);
    var maxPx = float2(-1.0, -1.0);
    var maxNdcZ = 0.0;

    for (int i = 0; i < clipCount; ++i)
    {
        let invW = rcp(max(clipped[i].w, nearEps));
        let ndc = clipped[i].xyz * invW;
        let px = float2((ndc.x * 0.5 + 0.5) * fw, (ndc.y * 0.5 + 0.5) * fh);
        pre.screenPoly[i] = px;
        minPx = min(minPx, px);
        maxPx = max(maxPx, px);
        maxNdcZ = max(maxNdcZ, clamp(ndc.z, 0.0, 1.0));
    }

    let iMinX = max(0, int(floor(minPx.x)));
    let iMinY = max(0, int(floor(minPx.y)));
    let iMaxX = min(int(viewport.x) - 1, int(floor(maxPx.x)));
    let iMaxY = min(int(viewport.y) - 1, int(floor(maxPx.y)));
    if (iMinX > iMaxX || iMinY > iMaxY)
    {
        return pre;
    }

    pre.valid = true;
    pre.c0 = c0;
    pre.du = du;
    pre.dv = dv;
    pre.clipCount = clipCount;
    pre.pixelRect = int4(iMinX, iMinY, iMaxX, iMaxY);
    pre.maxNdcZ = maxNdcZ;
    return pre;
}

// Stage 2 of quad setup: computes shoelace area, 3x3 inverse screen homography, depth plane,
// and 5 edge equations for quads that survive Hi-Z culling.
public ClipSetupResult finalizeClipQuad(
    PreClipQuad pre,
    uint2 viewport,
    bool doubleSided,
    bool isTriangle,
    uint primId,
    uint renderLayer,
    uint materialId)
{
    ClipSetupResult res;
    res.valid = false;
    res.pixelRect = pre.pixelRect;
    res.pixelArea = 0u;
    if (!pre.valid)
    {
        return res;
    }

    var twiceArea = 0.0;
    for (int i = 0; i < pre.clipCount; ++i)
    {
        let j = (i + 1) < pre.clipCount ? (i + 1) : 0;
        twiceArea += pre.screenPoly[i].x * pre.screenPoly[j].y - pre.screenPoly[j].x * pre.screenPoly[i].y;
    }
    let realPixelArea = max(1u, uint(ceil(abs(twiceArea) * 0.5)));

    let fw = float(viewport.x);
    let fh = float(viewport.y);
    let c0 = pre.c0;
    let du = pre.du;
    let dv = pre.dv;

    // Build 3x3 screen homography H mapping (u, v, 1) -> (px * w, py * w, w).
    let hx = float3(
        (du.x + du.w) * 0.5 * fw,
        (dv.x + dv.w) * 0.5 * fw,
        (c0.x + c0.w) * 0.5 * fw
    );
    let hy = float3(
        (du.y + du.w) * 0.5 * fh,
        (dv.y + dv.w) * 0.5 * fh,
        (c0.y + c0.w) * 0.5 * fh
    );
    let hw = float3(du.w, dv.w, c0.w);

    // Cofactor matrix of H = [hx; hy; hw].
    let cof0 = cross(hy, hw);
    let cof1 = cross(hw, hx);
    let cof2 = cross(hx, hy);
    let det = dot(hx, cof0);

    if (abs(det) < 1e-12)
    {
        return res;
    }
    if (!doubleSided && det < 0.0)
    {
        return res;
    }

    let invDet = rcp(det);
    // Rows of inv(H) = transpose([cof0, cof1, cof2]) * invDet.
    let invH0 = float3(cof0.x, cof1.x, cof2.x) * invDet;
    let invH1 = float3(cof0.y, cof1.y, cof2.y) * invDet;
    let invH2 = float3(cof0.z, cof1.z, cof2.z) * invDet;

    // inv(H) * (px, py, 1) = (u/w, v/w, 1/w), which is already positive for w > 0 regardless of det sign.
    let eU = invH0;
    let eV = invH1;
    let eW = invH2;

    // Depth plane: ndcZ = (du.z*u + dv.z*v + c0.z) / w = dot(float3(du.z, dv.z, c0.z), inv(H) * (px, py, 1)).
    let hz = float3(du.z, dv.z, c0.z);
    let depthPlane = float3(
        dot(hz, float3(invH0.x, invH1.x, invH2.x)),
        dot(hz, float3(invH0.y, invH1.y, invH2.y)),
        dot(hz, float3(invH0.z, invH1.z, invH2.z))
    );

    RasterQuad rq;
    if (isTriangle)
    {
        rq.edges[0] = makeEdgeEq(eU);
        rq.edges[1] = makeEdgeEq(eV);
        rq.edges[2] = makeEdgeEq(eW - eU - eV);
        rq.edges[3] = rq.edges[2];
    }
    else
    {
        rq.edges[0] = makeEdgeEq(eU);
        rq.edges[1] = makeEdgeEq(eW - eU);
        rq.edges[2] = makeEdgeEq(eV);
        rq.edges[3] = makeEdgeEq(eW - eV);
    }
    rq.edges[4] = makeEdgeEq(float3(-depthPlane.x, -depthPlane.y, 1.0 - depthPlane.z));
    rq.invH_row0 = invH0;
    rq.primId = primId;
    rq.invH_row1 = invH1;
    rq.rasterFlags = (renderLayer & 0x3u) | ((materialId & 0x3FFFFFFFu) << 2u);
    rq.invH_row2 = invH2;
    rq.maxNdcZ = pre.maxNdcZ;
    rq.depthPlane = depthPlane;
    rq.pad0 = 0u;

    res.valid = true;
    res.rq = rq;
    res.pixelRect = pre.pixelRect;
    let aabbArea = uint((pre.pixelRect.z - pre.pixelRect.x + 1) * (pre.pixelRect.w - pre.pixelRect.y + 1));
    res.pixelArea = min(realPixelArea, aabbArea);
    return res;
}

// Builds a 144B RasterQuad and clamped screen pixel AABB from camera-relative origin, edgeU, edgeV.
public ClipSetupResult setupClipQuad(
    float3 originCamRel,
    float3 edgeU,
    float3 edgeV,
    float4x4 camRelViewProj,
    uint2 viewport,
    float nearEps,
    bool doubleSided,
    bool isTriangle,
    uint primId,
    uint renderLayer,
    uint materialId)
{
    let pre = preSetupClipQuad(originCamRel, edgeU, edgeV, camRelViewProj, viewport, nearEps, isTriangle);
    return finalizeClipQuad(pre, viewport, doubleSided, isTriangle, primId, renderLayer, materialId);
}

// FR-1: micro-quad routing thresholds are runtime device-adaptive values carried in
// FrameUniforms.tuningParams (appended at offset 256 under an approved one-off layout change).
// They used to be MICRO_MAX_PIXELS / MICRO_CUTOUT_MAX_PIXELS compile-time macros, which froze the
// viewport-dependent solution into the SPIR-V and forced a 12-pass recompile on every resize.
//   tuningParams.x = microMaxPixels
//   tuningParams.y = microCutoutMaxPixels
//   tuningParams.z = uint8x4(shell1MaxDist, shell2MaxDist, shell3MaxDist, clutterMaxDist)
//   tuningParams.w = uint8x4(opaquePromoMaxPixels, overlayCullMaxPixels, ditherHalfBandMeters, lodFlags)
public uint decodeMicroMaxPixels(FrameUniforms frame)
{
    return frame.tuningParams.x;
}

public uint decodeMicroCutoutMaxPixels(FrameUniforms frame)
{
    return frame.tuningParams.y;
}

public uint decodeCutoutLodShell1Dist(FrameUniforms frame)
{
    return frame.tuningParams.z & 0xFFu;
}

public uint decodeCutoutLodShell2Dist(FrameUniforms frame)
{
    return (frame.tuningParams.z >> 8u) & 0xFFu;
}

public uint decodeCutoutLodShell3Dist(FrameUniforms frame)
{
    return (frame.tuningParams.z >> 16u) & 0xFFu;
}

public uint decodeCutoutLodClutterDist(FrameUniforms frame)
{
    return decodeFrameCutoutLodClutterDist(frame);
}

public uint decodeCutoutOpaquePromoMaxPixels(FrameUniforms frame)
{
    return frame.tuningParams.w & 0xFFu;
}

public uint decodeCutoutOverlayCullMaxPixels(FrameUniforms frame)
{
    return (frame.tuningParams.w >> 8u) & 0xFFu;
}

public uint decodeCutoutDitherHalfBandMeters(FrameUniforms frame)
{
    return decodeFrameCutoutDitherHalfBandMeters(frame);
}

public uint decodeCutoutLodFlags(FrameUniforms frame)
{
    return decodeFrameCutoutLodFlags(frame);
}

bool isCutoutBucketNeededAtMinDistSq(
    uint baseDist,
    float maxScale,
    float minHalfBand,
    float ditherMultiplier,
    float secMinDistSq)
{
    if (baseDist == 0u)
    {
        return true;
    }
    let maxCenter = float(baseDist) * maxScale * 1.30;
    let hardMaxDist = ditherMultiplier > 1.0
        ? max(maxCenter + minHalfBand, maxCenter * ditherMultiplier)
        : maxCenter;
    return secMinDistSq <= (hardMaxDist * hardMaxDist);
}

// Resolves the conservative active Stream 1 loop upper bound for a visible 16^3 section from its
// survival-sorted prefix boundaries packed in SectionMeta.reserved.xy, eliminating empty 80B
// SSBO loads for distance-culled shells and clutter beyond their hard cutoff.
public uint resolveActiveGeneralQuadCount(
    SectionMeta meta,
    FrameUniforms frame,
    float3 bmin,
    float3 bmax)
{
    if (!sectionHasStream1Bounds(meta) || meta.generalQuadCount == 0u)
    {
        return meta.generalQuadCount;
    }
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((decodeCutoutLodFlags(frame) & requiredFlags) != requiredFlags)
    {
        return meta.generalQuadCount;
    }

    let closestToCam = clamp(float3(0.0, 0.0, 0.0), bmin, bmax);
    let secMinDistSq = dot(closestToCam, closestToCam);
    let minHalfBand = float(decodeCutoutDitherHalfBandMeters(frame));

    let p0 = meta.reserved.x & 0xFFFFu;
    let p1 = (meta.reserved.x >> 16u) & 0xFFFFu;
    let p2 = meta.reserved.y & 0xFFFFu;
    let p3 = (meta.reserved.y >> 16u) & 0xFFFFu;

    var activeCount = p0;
    if (isCutoutBucketNeededAtMinDistSq(decodeCutoutLodClutterDist(frame), 1.65, minHalfBand, 1.38, secMinDistSq))
    {
        activeCount = p1;
    }
    if (isCutoutBucketNeededAtMinDistSq(decodeCutoutLodShell1Dist(frame), 1.56, 0.0, 1.00, secMinDistSq))
    {
        activeCount = p2;
    }
    if (isCutoutBucketNeededAtMinDistSq(decodeCutoutLodShell2Dist(frame), 1.00, 0.0, 1.00, secMinDistSq))
    {
        activeCount = p3;
    }
    if (isCutoutBucketNeededAtMinDistSq(decodeCutoutLodShell3Dist(frame), 1.00, 0.0, 1.00, secMinDistSq))
    {
        activeCount = meta.generalQuadCount;
    }
    return min(activeCount, meta.generalQuadCount);
}

// Resolves a quad's owning 16^3 voxel coordinate and camera-relative cube center by stepping
// 0.25 blocks inward along cardinal normals, so all 6 faces of a leaf block hash and transition atomically.
void evalCoherentBlockCoord(
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    out uint outBlockKey,
    out float3 outBlockCenterCamRel)
{
    let dirHint = getGeneralNormalDirHint(gq);
    let nrm = dirHint < 6u ? buildPlaneBasis(dirHint).normal : float3(0.0, 0.0, 0.0);
    let innerPos = gq.origin + 0.5 * (gq.edgeU + gq.edgeV) - nrm * 0.25;
    let cell = uint3(clamp(int3(floor(innerPos)), int3(0, 0, 0), int3(15, 15, 15)));
    outBlockKey = (slot << 12u) | (cell.y << 8u) | (cell.z << 4u) | cell.x;
    outBlockCenterCamRel = secOrigin + float3(cell) + float3(0.5, 0.5, 0.5);
}

// Early pre-transform distance culling for Cutout LOD shells (2..4) and clutter (5).
// Cross plants (tall grass/flowers) use a 2-stage LOD: Stage 1 collapses 2 cross planes -> 1
// card around 0.72*clutterDist (cutting quads 50%), and Stage 2 extends thinning to 1.65*clutterDist.
public bool shouldDistanceCullCutoutLod(
    FrameUniforms frame,
    uint cutoutLodTag,
    uint primId,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    float3 centerCamRel)
{
    if (cutoutLodTag < CUTOUT_LOD_SHELL_1 || cutoutLodTag > CUTOUT_LOD_CLUTTER)
    {
        return false;
    }
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((decodeCutoutLodFlags(frame) & requiredFlags) != requiredFlags)
    {
        return false;
    }

    let minHalfBand = float(decodeCutoutDitherHalfBandMeters(frame));
    let distSq = dot(centerCamRel, centerCamRel);

    if (cutoutLodTag == CUTOUT_LOD_CLUTTER)
    {
        let clutterDist = decodeCutoutLodClutterDist(frame);
        if (clutterDist == 0u)
        {
            return false;
        }
        let baseDist = float(clutterDist);
        let dirHint = getGeneralNormalDirHint(gq);
        let absEu = abs(gq.edgeU);
        let absEv = abs(gq.edgeV);
        let uMoreHoriz = absEu.y < absEv.y;
        let horiz = uMoreHoriz ? gq.edgeU.xz : gq.edgeV.xz;
        let vertSpan = uMoreHoriz ? absEv.y : absEu.y;
        let isCrossQuad = dirHint >= 6u && vertSpan > 0.25 && abs(horiz.x) > 0.25 && abs(horiz.y) > 0.25;
        if (isCrossQuad)
        {
            let centerSec = gq.origin + 0.5 * (gq.edgeU + gq.edgeV);
            let cellXZ = uint2(clamp(int2(floor(centerSec.xz)), int2(0, 0), int2(15, 15)));
            let blockKey = (slot << 8u) | (cellXZ.y << 4u) | cellXZ.x;
            let stage2Prob = evalCutoutLodTransitionProb(
                centerCamRel, distSq, baseDist * 1.65, minHalfBand);
            if (cutoutLodHash01(blockKey ^ 0x517CC1B7u) < stage2Prob)
            {
                return true;
            }
            let keepPlaneBit = cutoutLodHash01(blockKey ^ 0x9E3779B9u) < 0.5 ? 0u : 1u;
            let planeBit = (horiz.x * horiz.y >= 0.0) ? 0u : 1u;
            if (planeBit != keepPlaneBit)
            {
                let stage1Prob = evalCutoutLodTransitionProb(
                    centerCamRel, distSq, baseDist * 0.72, minHalfBand);
                return cutoutLodHash01(blockKey ^ 0x85EBCA6Bu) < stage1Prob;
            }
            return false;
        }
        let clutterProb = evalCutoutLodTransitionProb(
            centerCamRel, distSq, baseDist * 1.35, minHalfBand);
        return cutoutLodHash01(primId) < clutterProb;
    }

    uint maxDist = 0u;
    if (cutoutLodTag == CUTOUT_LOD_SHELL_1)
    {
        maxDist = decodeCutoutLodShell1Dist(frame);
    }
    else if (cutoutLodTag == CUTOUT_LOD_SHELL_2)
    {
        maxDist = decodeCutoutLodShell2Dist(frame);
    }
    else
    {
        maxDist = decodeCutoutLodShell3Dist(frame);
    }
    if (maxDist == 0u)
    {
        return false;
    }

    // Inside-out deterministic foliage culling (zero hash):
    // Shell 3 (24m) and Shell 2 (44m) drop behind solidified Shell 1; Shell 1 only culls at
    // 1.5 * shell1Dist + 4m (~112m) strictly AFTER outer Shell 0 has already solidified.
    uint leafBlockKey;
    float3 leafCenterCamRel;
    evalCoherentBlockCoord(slot, gq, secOrigin, leafBlockKey, leafCenterCamRel);
    let leafDistSq = dot(leafCenterCamRel, leafCenterCamRel);
    let baseCutoff = cutoutLodTag == CUTOUT_LOD_SHELL_1
        ? (float(maxDist) * 1.5 + 4.0)
        : float(maxDist);
    let effectiveDist = baseCutoff * evalCutoutLodVerticalGain(leafCenterCamRel, leafDistSq);
    return leafDistSq > (effectiveDist * effectiveDist);
}

// Inside-out Stage 1: Inner Shell 1 (tag 2) solidifies FIRST (at shell2Dist - 4m, ~40m) behind
// still-cutout Shell 0 so outer canopy silhouettes stay airy while Early-Z occludes Shell 2/3.
public bool shouldPromoteCutoutShell1ToOpaque(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin)
{
    let lodFlags = decodeCutoutLodFlags(frame);
    if ((lodFlags & (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO))
        != (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO))
    {
        return false;
    }
    let shell2Dist = decodeCutoutLodShell2Dist(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) == 0u || shell2Dist == 0u)
    {
        return false;
    }
    uint leafBlockKey;
    float3 leafCenterCamRel;
    evalCoherentBlockCoord(slot, gq, secOrigin, leafBlockKey, leafCenterCamRel);
    let leafDistSq = dot(leafCenterCamRel, leafCenterCamRel);
    let promoBaseDist = max(8.0, float(shell2Dist) - 4.0);
    let effectivePromoDist = promoBaseDist * evalCutoutLodVerticalGain(leafCenterCamRel, leafDistSq);
    return leafDistSq > (effectivePromoDist * effectivePromoDist);
}

// Inside-out Stage 2: Outer Shell 0 (tag 1) stays genuine mipmapped cutout through Mip 1/2
// and only promotes to opaque in the far sub-pixel regime (1.5 * shell1Dist, ~108m), zero hash.
public bool shouldPromoteCutoutShell0ToOpaque(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    uint pixelArea)
{
    let lodFlags = decodeCutoutLodFlags(frame);
    if ((lodFlags & (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO))
        != (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO))
    {
        return false;
    }
    let promoMaxPx = decodeCutoutOpaquePromoMaxPixels(frame);
    if (promoMaxPx == 0u)
    {
        return false;
    }

    let shell1Dist = decodeCutoutLodShell1Dist(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && shell1Dist > 0u)
    {
        uint leafBlockKey;
        float3 leafCenterCamRel;
        evalCoherentBlockCoord(slot, gq, secOrigin, leafBlockKey, leafCenterCamRel);
        let leafDistSq = dot(leafCenterCamRel, leafCenterCamRel);
        let effectivePromoDist = (float(shell1Dist) * 1.5) * evalCutoutLodVerticalGain(leafCenterCamRel, leafDistSq);
        return leafDistSq > (effectivePromoDist * effectivePromoDist);
    }
    return pixelArea <= promoMaxPx;
}

public bool shouldMicroRasterize(ClipSetupResult setup, uint maxPixels)
{
    let rectW = uint(setup.pixelRect.z - setup.pixelRect.x + 1);
    let rectH = uint(setup.pixelRect.w - setup.pixelRect.y + 1);
    let aabbArea = rectW * rectH;
    let isThinStrip = min(rectW, rectH) <= 2u;
    if (isThinStrip)
    {
        return setup.pixelArea <= maxPixels && aabbArea <= min(maxPixels * 2u, 48u);
    }
    return setup.pixelArea <= maxPixels && aabbArea <= maxPixels * 2u;
}

public bool testFiveEdges(RasterQuad rq, float3 p)
{
    return dot(rq.edges[0].abc, p) >= 0.0
        && dot(rq.edges[1].abc, p) >= 0.0
        && dot(rq.edges[2].abc, p) >= 0.0
        && dot(rq.edges[3].abc, p) >= 0.0
        && dot(rq.edges[4].abc, p) >= 0.0;
}

public bool testSubblockEdges8x4WithTrivial(
    RasterQuad rq,
    float2 sbOrigin,
    out bool trivialAccept)
{
    trivialAccept = true;
    [unroll]
    for (int e = 0; e < 5; ++e)
    {
        let eq = rq.edges[e];
        let x0 = sbOrigin.x;
        let x1 = sbOrigin.x + 8.0;
        let y0 = sbOrigin.y;
        let y1 = sbOrigin.y + 4.0;
        let posX = (eq.cornerBits & 1u) != 0u;
        let posY = (eq.cornerBits & 2u) != 0u;
        let rx = posX ? x1 : x0;
        let ry = posY ? y1 : y0;
        if (dot(eq.abc, float3(rx, ry, 1.0)) < 0.0)
        {
            trivialAccept = false;
            return false;
        }
        let ax = posX ? x0 : x1;
        let ay = posY ? y0 : y1;
        if (dot(eq.abc, float3(ax, ay, 1.0)) < 0.0)
        {
            trivialAccept = false;
        }
    }
    return true;
}

public bool testSubblockEdges8x4(RasterQuad rq, float2 sbOrigin)
{
    bool unusedTrivial = false;
    return testSubblockEdges8x4WithTrivial(rq, sbOrigin, unusedTrivial);
}

public void emitQuadToBin(
    FrameUniforms frame,
    RasterQuad rq,
    int4 pixelRect,
    uint binLayer,
    RWStructuredBuffer<RasterQuad> rasterQuads,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let maxSetupQuads = min(frame.binAndDebug.w, kMaxRasterQuads);
    let laneCount = WaveActiveCountBits(true);
    uint setupBase = 0u;
    if (WaveIsFirstLane())
    {
        InterlockedAdd(setupCountBuf[0], laneCount, setupBase);
    }
    let setupIdx = WaveReadLaneFirst(setupBase) + WavePrefixCountBits(true);
    let validLane = setupIdx < maxSetupQuads;
    let validCount = WaveActiveCountBits(validLane);
    let ovCount = laneCount - validCount;

    uint tileRefs = 0u;
    if (validLane)
    {
        let numTilesX = frame.viewportAndTiles.z;
        let totalTiles = numTilesX * frame.viewportAndTiles.w;
        let tx0 = uint(pixelRect.x) >> kTileWShift;
        let ty0 = uint(pixelRect.y) >> kTileHShift;
        let tx1 = uint(pixelRect.z) >> kTileWShift;
        let ty1 = uint(pixelRect.w) >> kTileHShift;

        rasterQuads[setupIdx] = rq;
        quadTileRects[setupIdx] = uint4(tx0, ty0, tx1, (ty1 & 0xFFFFu) | ((binLayer & 0xFFFFu) << 16u));

        let binBase = binLayer * totalTiles;
        tileRefs = (tx1 - tx0 + 1u) * (ty1 - ty0 + 1u);
        let isGeneralOpaque = (binLayer == 0u) && (unpackPrimStreamType(rq.primId) != PRIM_STREAM_STATIC_VOXEL);
        let isCutoutBin0 = (binLayer == 0u) && (getRasterRenderLayer(rq) == RENDER_LAYER_CUTOUT);
        let tileFlags = (isGeneralOpaque ? kTileFlagHasGeneral : 0u) | (isCutoutBin0 ? kTileFlagHasCutout : 0u);
        for (uint ty = ty0; ty <= ty1; ++ty)
        {
            for (uint tx = tx0; tx <= tx1; ++tx)
            {
                let tileIdx = ty * numTilesX + tx;
                InterlockedAdd(tileCounts[binBase + tileIdx], 1u);
                if (tileFlags != 0u)
                {
                    InterlockedOr(tileTotalCounts[tileIdx], tileFlags);
                }
            }
        }
    }

    let tileRefsSum = WaveActiveSum(tileRefs);
    let hasPhase2Bin1 = WaveActiveAnyTrue(validLane && frame.hiZParams.x == 2u && binLayer == 1u);
    if (WaveIsFirstLane())
    {
        if (validCount > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_RASTERIZED_QUADS], validCount);
        }
        if (tileRefsSum > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_BINNED_QUADS], tileRefsSum);
            InterlockedAdd(diagCounters[DIAG_TOTAL_TILE_QUADS_SUM], tileRefsSum);
        }
        if (ovCount > 0u)
        {
            InterlockedAdd(diagCounters[DIAG_SETUP_OVERFLOWS], ovCount);
        }
        if (hasPhase2Bin1)
        {
            setupCountBuf[2] = 1u;
        }
    }
}

// Wave-aggregated micro-quad diagnostic counter update shared by static and dynamic setup.
public void addMicroQuadDiagWave(RWStructuredBuffer<uint> diagCounters)
{
    let microCount = WaveActiveCountBits(true);
    if (microCount > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(diagCounters[DIAG_MICRO_RASTERIZED_QUADS], microCount);
    }
}

bool evalMicroQuadPixel(
    RasterQuad rq,
    int px,
    int py,
    out float3 p,
    out uint64_t packed)
{
    p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
    packed = EMPTY_VIS_ENTRY;
    if (!testFiveEdges(rq, p))
    {
        return false;
    }
    let revZ = clamp(dot(rq.depthPlane, p), 0.0, 1.0);
    if (revZ <= 0.0)
    {
        return false;
    }
    packed = packVis64(revZ, rq.primId);
    return true;
}

bool commitMicroQuadPixel(
    uint2 coord,
    uint width,
    uint64_t packed,
    VisBufferRW visBuffer)
{
    if (packed <= readVisPixelRW(visBuffer, coord, width))
    {
        return false;
    }
    writeVisMaxPrecheckedNoReturn(visBuffer, coord, width, packed);
    return true;
}

void recordMicroQuadTiles(
    int4 pixelRect,
    uint numTilesX,
    bool markGeneral,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    let tx0 = uint(pixelRect.x) >> kTileWShift;
    let ty0 = uint(pixelRect.y) >> kTileHShift;
    let tx1 = uint(pixelRect.z) >> kTileWShift;
    let ty1 = uint(pixelRect.w) >> kTileHShift;
    let flags = kTileFlagHasMicro | (markGeneral ? kTileFlagHasGeneral : 0u);
    for (uint ty = ty0; ty <= ty1; ++ty)
    {
        for (uint tx = tx0; tx <= tx1; ++tx)
        {
            let tileIdx = ty * numTilesX + tx;
            if ((tileTotalCounts[tileIdx] & flags) != flags)
            {
                InterlockedOr(tileTotalCounts[tileIdx], flags);
            }
        }
    }
}

// Nanite Micro-Quad Direct Scatter (Opaque) (Spec 4.4 & 5.1 #6).
// Returns true if at least one pixel was written to visBuffer.
public bool rasterizeMicroQuadOpaque(
    RasterQuad rq,
    int4 pixelRect,
    uint4 viewportAndTiles,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    var wroteAny = false;

    uint rowIdx = uint(pixelRect.y) * width;
    for (int py = pixelRect.y; py <= pixelRect.w; ++py, rowIdx += width)
    {
        for (int px = pixelRect.x; px <= pixelRect.z; ++px)
        {
            float3 p;
            uint64_t packed;
            if (!evalMicroQuadPixel(rq, px, py, p, packed))
            {
                continue;
            }
            let _unusedRowIdx = rowIdx;
            if (commitMicroQuadPixel(uint2(uint(px), uint(py)), width, packed, visBuffer))
            {
                wroteAny = true;
            }
        }
    }
    if (wroteAny)
    {
        recordMicroQuadTiles(
            pixelRect, numTilesX,
            unpackPrimStreamType(rq.primId) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    return wroteAny;
}

// Nanite Micro-Quad Direct Scatter (Cutout with 16x16 CutoutAlphaMask fast path) (Spec 4.4 & 5.1 #6).
public bool rasterizeMicroQuadCutout(
    RasterQuad rq,
    int4 pixelRect,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<CutoutAlphaMask> cutoutAlphaMasks,
    Sampler2D<float4> albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    var wroteAny = false;
    var maskHits = 0u;

    uint rowIdx = uint(pixelRect.y) * width;
    for (int py = pixelRect.y; py <= pixelRect.w; ++py, rowIdx += width)
    {
        for (int px = pixelRect.x; px <= pixelRect.z; ++px)
        {
            float3 p;
            uint64_t packed;
            if (!evalMicroQuadPixel(rq, px, py, p, packed))
            {
                continue;
            }
            let coord = uint2(uint(px), uint(py));
            // Read-Before-Atomic Early-Z BEFORE alpha test (Spec 4.4).
            if (packed <= readVisPixelRW(visBuffer, coord, width))
            {
                continue;
            }

            float2 duvDx;
            float2 duvDy;
            let quadUv = solveScreenToPlaneUv(
                rq.invH_row0, rq.invH_row1, rq.invH_row2, p.xy, duvDx, duvDy);

            var maskResult = CUTOUT_MASK_INDETERMINATE;
            let isMip0 = max(dot(duvDx, duvDx), dot(duvDy, duvDy)) < (1.0 / 256.0);
            if (kEnableCutoutAlphaMask != 0u && isMip0)
            {
                maskResult = testCutoutAlphaMask(cutoutAlphaMasks, cutoutMaskId, quadUv);
            }
            if (maskResult == CUTOUT_MASK_EMPTY)
            {
                maskHits++;
                continue;
            }
            if (maskResult == CUTOUT_MASK_OPAQUE)
            {
                maskHits++;
            }
            else
            {
                float2 texUv;
                float2 dtexDx;
                float2 dtexDy;
                evalAffineUvAndDerivs(uvOrigin, uvAxisU, uvAxisV, quadUv, duvDx, duvDy, texUv, dtexDx, dtexDy);
                let alpha = albedoSampler.SampleGrad(texUv, dtexDx, dtexDy).a;
                if (alpha < alphaThreshold)
                {
                    continue;
                }
            }

            if (commitMicroQuadPixel(coord, width, packed, visBuffer))
            {
                wroteAny = true;
            }
        }
    }

    if (wroteAny)
    {
        recordMicroQuadTiles(
            pixelRect, numTilesX,
            unpackPrimStreamType(rq.primId) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    let waveMaskHits = WaveActiveSum(maskHits);
    if (waveMaskHits > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(diagCounters[DIAG_CUTOUT_MASK_HITS], waveMaskHits);
    }
    return wroteAny;
}
