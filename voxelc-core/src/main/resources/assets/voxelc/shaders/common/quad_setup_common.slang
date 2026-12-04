module quad_setup_common;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.material_eval;
import common.shading_common;

// Shared near-plane clipping, screen homography setup, depth bias, and Nanite micro-quad
// direct scatter for both quad_setup and quad_setup_dynamic (Spec 2.5, 4.4, 5.1 #6, 6.1).

public struct PreClipQuad
{
    public bool valid;
    public float4 c0;
    public float4 du;
    public float4 dv;
    public float twiceArea;
    public int4 pixelRect;
    public float maxNdcZ;
};

public struct QuadHomography
{
    public bool valid;
    public float3 invH0;
    public float3 invH1;
    public float3 invH2;
    public float3 depthPlane;
    public int4 pixelRect;
    public uint pixelArea;
    public float maxNdcZ;
    public uint primId;
    public uint rasterFlags;
    public bool isTriangle;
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

public uint packRasterFlags(
    uint renderLayer,
    bool isTriangle,
    uint materialId,
    uint2 chainSpan = uint2(1u, 1u))
{
    let spanBits = (((chainSpan.x - 1u) & 0x3u) << 19u)
                 | (((chainSpan.y - 1u) & 0x3u) << 21u);
    return (renderLayer & 0x3u)
        | (isTriangle ? (1u << 2u) : 0u)
        | ((materialId & 0xFFFFu) << 3u)
        | spanBits;
}

public bool intersectsFrustumAabbFromFrame(StructuredBuffer<FrameUniforms> frameBuf, float3 bmin, float3 bmax)
{
    for (int i = 0; i < 6; ++i)
    {
        let plane = frameBuf[0].frustumPlanes[i];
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

public void applyDepthBiasTierToHomography(inout QuadHomography h, uint tier)
{
    if (tier == 0u)
    {
        return;
    }
    let scale = 1.0 + float(tier) * 5e-4;
    h.depthPlane *= scale;
    h.maxNdcZ = clamp(h.maxNdcZ * scale, 0.0, 1.0);
}

// Scales Reversed-Z depth plane, maxNdcZ, and depth-edge corner bits by (1.0 + tier * 5e-4) (Spec 4.4).
public void applyDepthBiasTier(inout RasterQuad rq, uint tier)
{
    if (tier == 0u)
    {
        return;
    }
    let scale = 1.0 + float(tier) * 5e-4;
    rq.depthPlane *= scale;
    rq.maxNdcZ = clamp(rq.maxNdcZ * scale, 0.0, 1.0);
    let c4 = packCornerBits(-rq.depthPlane.x, -rq.depthPlane.y);
    rq.edgeCornerBits = (rq.edgeCornerBits & 0xFFu) | (c4 << 8u);
}

[ForceInline]
public PreClipQuad preSetupClipQuadFromBasis(
    float4 c0,
    float4 du,
    float4 dv,
    uint2 viewport,
    float nearEps,
    bool isTriangle)
{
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

    PreClipQuad pre;
    pre.valid = false;
    pre.c0 = c0;
    pre.du = du;
    pre.dv = dv;
    pre.twiceArea = 0.0;
    pre.pixelRect = int4(0, 0, -1, -1);
    pre.maxNdcZ = 0.0;
    if (clipCount < 3)
    {
        return pre;
    }

    let fw = float(viewport.x);
    let fh = float(viewport.y);
    var minPx = float2(fw, fh);
    var maxPx = float2(-1.0, -1.0);
    var maxNdcZ = 0.0;
    var firstPx = float2(0.0, 0.0);
    var prevPx = float2(0.0, 0.0);
    var twiceArea = 0.0;

    for (int i = 0; i < clipCount; ++i)
    {
        let invW = rcp(max(clipped[i].w, nearEps));
        let ndc = clipped[i].xyz * invW;
        let px = float2((ndc.x * 0.5 + 0.5) * fw, (ndc.y * 0.5 + 0.5) * fh);
        if (i == 0)
        {
            firstPx = px;
        }
        else
        {
            twiceArea += prevPx.x * px.y - px.x * prevPx.y;
        }
        prevPx = px;
        minPx = min(minPx, px);
        maxPx = max(maxPx, px);
        maxNdcZ = max(maxNdcZ, clamp(ndc.z, 0.0, 1.0));
    }
    twiceArea += prevPx.x * firstPx.y - firstPx.x * prevPx.y;

    let iMinX = max(0, int(floor(minPx.x)));
    let iMinY = max(0, int(floor(minPx.y)));
    let iMaxX = min(int(viewport.x) - 1, int(floor(maxPx.x)));
    let iMaxY = min(int(viewport.y) - 1, int(floor(maxPx.y)));
    if (iMinX > iMaxX || iMinY > iMaxY)
    {
        return pre;
    }

    pre.valid = true;
    pre.twiceArea = twiceArea;
    pre.pixelRect = int4(iMinX, iMinY, iMaxX, iMaxY);
    pre.maxNdcZ = maxNdcZ;
    return pre;
}

// Stage 1 of quad setup reading camRelViewProj directly from FrameUniforms SSBO to avoid 16-float by-value copy.
[ForceInline]
public PreClipQuad preSetupClipQuad(
    float3 originCamRel,
    float3 edgeU,
    float3 edgeV,
    StructuredBuffer<FrameUniforms> frameBuf,
    uint2 viewport,
    float nearEps,
    bool isTriangle)
{
    let c0 = mul(frameBuf[0].camRelViewProj, float4(originCamRel, 1.0));
    let du = mul(frameBuf[0].camRelViewProj, float4(edgeU, 0.0));
    let dv = mul(frameBuf[0].camRelViewProj, float4(edgeV, 0.0));
    return preSetupClipQuadFromBasis(c0, du, dv, viewport, nearEps, isTriangle);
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
    let c0 = mul(camRelViewProj, float4(originCamRel, 1.0));
    let du = mul(camRelViewProj, float4(edgeU, 0.0));
    let dv = mul(camRelViewProj, float4(edgeV, 0.0));
    return preSetupClipQuadFromBasis(c0, du, dv, viewport, nearEps, isTriangle);
}

public RasterQuad buildRasterQuadFromHomography(QuadHomography h)
{
    RasterQuad rq;
    let eU = h.invH0;
    let eV = h.invH1;
    let eW = h.invH2;
    let triScale = h.isTriangle ? 1.0 : 0.0;
    let e2 = eW - eU - triScale * eV;
    let e3 = eW - eV - triScale * eU;
    let c0 = packCornerBits(eU.x, eU.y);
    let c1 = packCornerBits(eV.x, eV.y);
    let c2 = packCornerBits(e2.x, e2.y);
    let c3 = packCornerBits(e3.x, e3.y);
    let c4 = packCornerBits(-h.depthPlane.x, -h.depthPlane.y);
    rq.invH_row0 = h.invH0;
    rq.primId = h.primId;
    rq.invH_row1 = h.invH1;
    rq.rasterFlags = h.rasterFlags;
    rq.invH_row2 = h.invH2;
    rq.maxNdcZ = h.maxNdcZ;
    rq.depthPlane = h.depthPlane;
    rq.edgeCornerBits = c0 | (c1 << 2u) | (c2 << 4u) | (c3 << 6u) | (c4 << 8u);
    return rq;
}

// Slim homography stage 2: computes invH + depthPlane without keeping 64B RasterQuad live across branches.
public QuadHomography finalizeClipQuadHomography(
    PreClipQuad pre,
    uint2 viewport,
    bool doubleSided,
    bool isTriangle,
    uint primId,
    uint renderLayer,
    uint materialId,
    uint2 chainSpan = uint2(1u, 1u))
{
    QuadHomography h;
    h.valid = false;
    h.invH0 = float3(0.0);
    h.invH1 = float3(0.0);
    h.invH2 = float3(0.0);
    h.depthPlane = float3(0.0);
    h.pixelRect = pre.pixelRect;
    h.pixelArea = 0u;
    h.maxNdcZ = pre.maxNdcZ;
    h.primId = primId;
    h.rasterFlags = packRasterFlags(renderLayer, isTriangle, materialId, chainSpan);
    h.isTriangle = isTriangle;
    if (!pre.valid)
    {
        return h;
    }

    let realPixelArea = max(1u, uint(ceil(abs(pre.twiceArea) * 0.5)));

    let fw = float(viewport.x);
    let fh = float(viewport.y);
    let c0 = pre.c0;
    let du = pre.du;
    let dv = pre.dv;
    let hz = float3(du.z, dv.z, c0.z);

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

    if (abs(det) < 1e-12 || (!doubleSided && det < 0.0))
    {
        return h;
    }

    let invDet = rcp(det);
    let depthPlane = float3(dot(hz, cof0), dot(hz, cof1), dot(hz, cof2)) * invDet;
    // Rows of inv(H) = transpose([cof0, cof1, cof2]) * invDet.
    let invH0 = float3(cof0.x, cof1.x, cof2.x) * invDet;
    let invH1 = float3(cof0.y, cof1.y, cof2.y) * invDet;
    let invH2 = float3(cof0.z, cof1.z, cof2.z) * invDet;

    h.valid = true;
    h.invH0 = invH0;
    h.invH1 = invH1;
    h.invH2 = invH2;
    h.depthPlane = depthPlane;
    let aabbArea = uint((pre.pixelRect.z - pre.pixelRect.x + 1) * (pre.pixelRect.w - pre.pixelRect.y + 1));
    h.pixelArea = min(realPixelArea, aabbArea);
    return h;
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
    let h = finalizeClipQuadHomography(pre, viewport, doubleSided, isTriangle, primId, renderLayer, materialId);
    ClipSetupResult res;
    res.valid = h.valid;
    res.pixelRect = h.pixelRect;
    res.pixelArea = h.pixelArea;
    res.rq = buildRasterQuadFromHomography(h);
    return res;
}

// Builds a 64B RasterQuad and clamped screen pixel AABB from camera-relative origin, edgeU, edgeV.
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

public bool shouldMicroRasterizeRectArea(int4 pixelRect, uint pixelArea, uint maxPixels)
{
    let rectW = uint(pixelRect.z - pixelRect.x + 1);
    let rectH = uint(pixelRect.w - pixelRect.y + 1);
    let aabbArea = rectW * rectH;
    let isThinStrip = min(rectW, rectH) <= 2u;
    if (isThinStrip)
    {
        return pixelArea <= maxPixels && aabbArea <= min(maxPixels * 2u, 48u);
    }
    return pixelArea <= maxPixels && aabbArea <= maxPixels * 2u;
}

public bool shouldMicroRasterize(ClipSetupResult setup, uint maxPixels)
{
    return shouldMicroRasterizeRectArea(setup.pixelRect, setup.pixelArea, maxPixels);
}

public bool shouldMicroRasterize(QuadHomography h, uint maxPixels)
{
    return shouldMicroRasterizeRectArea(h.pixelRect, h.pixelArea, maxPixels);
}

[ForceInline]
public bool testFiveEdges(RasterQuad rq, float3 p)
{
    let u = dot(rq.invH_row0, p);
    let v = dot(rq.invH_row1, p);
    let w = dot(rq.invH_row2, p);
    let e2 = isRasterTriangle(rq) ? (w - u - v) : min(w - u, w - v);
    return min(min(u, v), e2) >= 0.0 && dot(rq.depthPlane, p) <= 1.0;
}

[ForceInline]
void accumSubblockEdge(
    float3 abc,
    uint cornerBits,
    float x0,
    float y0,
    float x1,
    float y1,
    inout uint acceptMask,
    inout uint trivialMask)
{
    let posX = (cornerBits & 1u) != 0u;
    let posY = (cornerBits & 2u) != 0u;
    let rx = posX ? x1 : x0;
    let ry = posY ? y1 : y0;
    acceptMask &= uint(dot(abc, float3(rx, ry, 1.0)) >= 0.0);
    let ax = posX ? x0 : x1;
    let ay = posY ? y0 : y1;
    trivialMask &= uint(dot(abc, float3(ax, ay, 1.0)) >= 0.0);
}

[ForceInline]
bool testSubblockEdgeWithTrivial(
    float3 abc,
    uint cornerBits,
    float x0,
    float y0,
    float x1,
    float y1,
    inout uint trivialMask)
{
    let posX = (cornerBits & 1u) != 0u;
    let posY = (cornerBits & 2u) != 0u;
    let rx = posX ? x1 : x0;
    let ry = posY ? y1 : y0;
    if (dot(abc, float3(rx, ry, 1.0)) < 0.0)
    {
        trivialMask = 0u;
        return false;
    }
    let ax = posX ? x0 : x1;
    let ay = posY ? y0 : y1;
    trivialMask &= uint(dot(abc, float3(ax, ay, 1.0)) >= 0.0);
    return true;
}

[ForceInline]
public bool testSubblockEdges8x4WithTrivial(
    RasterQuad rq,
    float2 sbOrigin,
    out bool trivialAccept)
{
    var acceptMask = 1u;
    var trivialMask = 1u;
    let x0 = sbOrigin.x;
    let x1 = sbOrigin.x + 8.0;
    let y0 = sbOrigin.y;
    let y1 = sbOrigin.y + 4.0;
    let bits = rq.edgeCornerBits;

    accumSubblockEdge(rq.invH_row0, bits & 0x3u, x0, y0, x1, y1, acceptMask, trivialMask);
    accumSubblockEdge(rq.invH_row1, (bits >> 2u) & 0x3u, x0, y0, x1, y1, acceptMask, trivialMask);
    if (acceptMask == 0u)
    {
        trivialAccept = false;
        return false;
    }
    let triScale = isRasterTriangle(rq) ? 1.0 : 0.0;
    if (!testSubblockEdgeWithTrivial(rq.invH_row2 - rq.invH_row0 - triScale * rq.invH_row1, (bits >> 4u) & 0x3u, x0, y0, x1, y1, trivialMask)
        || !testSubblockEdgeWithTrivial(rq.invH_row2 - rq.invH_row1 - triScale * rq.invH_row0, (bits >> 6u) & 0x3u, x0, y0, x1, y1, trivialMask))
    {
        trivialAccept = false;
        return false;
    }
    accumSubblockEdge(float3(-rq.depthPlane.x, -rq.depthPlane.y, 1.0 - rq.depthPlane.z), (bits >> 8u) & 0x3u, x0, y0, x1, y1, acceptMask, trivialMask);
    trivialAccept = (acceptMask & trivialMask) != 0u;
    return acceptMask != 0u;
}

public bool testSubblockEdges8x4(RasterQuad rq, float2 sbOrigin)
{
    bool unusedTrivial = false;
    return testSubblockEdges8x4WithTrivial(rq, sbOrigin, unusedTrivial);
}

uint allocateBinSetupSlot(
    uint maxSetupQuads,
    RWStructuredBuffer<uint> setupCountBuf)
{
    let laneCount = WaveActiveCountBits(true);
    uint setupBase = 0u;
    if (WaveIsFirstLane())
    {
        InterlockedAdd(setupCountBuf[0], laneCount, setupBase);
    }
    return WaveReadLaneFirst(setupBase) + WavePrefixCountBits(true);
}

uint recordTileBins(
    uint setupIdx,
    uint4 viewportAndTiles,
    int4 pixelRect,
    uint binLayer,
    uint primId,
    uint renderLayer,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    let numTilesX = viewportAndTiles.z;
    let totalTiles = numTilesX * viewportAndTiles.w;
    let tx0 = uint(pixelRect.x) >> kTileWShift;
    let ty0 = uint(pixelRect.y) >> kTileHShift;
    let tx1 = uint(pixelRect.z) >> kTileWShift;
    let ty1 = uint(pixelRect.w) >> kTileHShift;

    quadTileRects[setupIdx] = uint4(tx0, ty0, tx1, (ty1 & 0xFFFFu) | ((binLayer & 0xFFFFu) << 16u));

    let binBase = binLayer * totalTiles;
    let tileRefs = (tx1 - tx0 + 1u) * (ty1 - ty0 + 1u);
    let isGeneralOpaque = (binLayer == 0u) && (unpackPrimStreamType(primId) != PRIM_STREAM_STATIC_VOXEL);
    let isCutoutBin0 = (binLayer == 0u) && (renderLayer == RENDER_LAYER_CUTOUT);
    let tileFlags = (isGeneralOpaque ? kTileFlagHasGeneral : 0u) | (isCutoutBin0 ? kTileFlagHasCutout : 0u);

    let isSingleTile = (tx0 == tx1) && (ty0 == ty1);
    let singleTileIdx = ty0 * numTilesX + tx0;
    let singleTileKey = binBase + singleTileIdx;
    if (WaveActiveAllTrue(isSingleTile) && WaveActiveAllEqual(singleTileKey))
    {
        let waveCount = WaveActiveCountBits(true);
        let combinedFlags = WaveActiveBitOr(tileFlags);
        if (WaveIsFirstLane())
        {
            InterlockedAdd(tileCounts[singleTileKey], waveCount);
            if (combinedFlags != 0u)
            {
                InterlockedOr(tileTotalCounts[singleTileIdx], combinedFlags);
            }
        }
        return 1u;
    }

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
    return tileRefs;
}

void flushBinWaveCounters(
    bool validLane,
    uint tileRefs,
    uint hiZMode,
    uint binLayer,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> diagCounters)
{
    let laneCount = WaveActiveCountBits(true);
    let validCount = WaveActiveCountBits(validLane);
    let ovCount = laneCount - validCount;
    let tileRefsSum = WaveActiveSum(tileRefs);
    let hasPhase2Bin1 = WaveActiveAnyTrue(validLane && hiZMode == 2u && binLayer == 1u);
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

public void emitQuadToBin(
    uint maxSetupQuadsRaw,
    uint4 viewportAndTiles,
    uint hiZMode,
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
    let maxSetupQuads = min(maxSetupQuadsRaw, kMaxRasterQuads);
    let setupIdx = allocateBinSetupSlot(maxSetupQuads, setupCountBuf);
    let validLane = setupIdx < maxSetupQuads;

    uint tileRefs = 0u;
    if (validLane)
    {
        rasterQuads[setupIdx] = rq;
        tileRefs = recordTileBins(
            setupIdx, viewportAndTiles, pixelRect, binLayer,
            rq.primId, getRasterRenderLayer(rq),
            quadTileRects, tileCounts, tileTotalCounts);
    }

    flushBinWaveCounters(validLane, tileRefs, hiZMode, binLayer, setupCountBuf, diagCounters);
}

public void emitHomographyQuadToBin(
    uint maxSetupQuadsRaw,
    uint4 viewportAndTiles,
    uint hiZMode,
    QuadHomography h,
    uint binLayer,
    RWStructuredBuffer<RasterQuad> rasterQuads,
    RWStructuredBuffer<uint4> quadTileRects,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> tileCounts,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let maxSetupQuads = min(maxSetupQuadsRaw, kMaxRasterQuads);
    let setupIdx = allocateBinSetupSlot(maxSetupQuads, setupCountBuf);
    let validLane = setupIdx < maxSetupQuads;

    uint tileRefs = 0u;
    if (validLane)
    {
        rasterQuads[setupIdx] = buildRasterQuadFromHomography(h);
        tileRefs = recordTileBins(
            setupIdx, viewportAndTiles, h.pixelRect, binLayer,
            h.primId, h.rasterFlags & 0x3u,
            quadTileRects, tileCounts, tileTotalCounts);
    }

    flushBinWaveCounters(validLane, tileRefs, hiZMode, binLayer, setupCountBuf, diagCounters);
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

// Tracks micro-quad diagnostics and flags Phase-2 micro-quad resurrection in setupCountBuf[3].
public void addMicroQuadDiagWaveWithPhase2(
    uint hiZMode,
    RWStructuredBuffer<uint> setupCountBuf,
    RWStructuredBuffer<uint> diagCounters)
{
    addMicroQuadDiagWave(diagCounters);
    if (hiZMode == 2u && WaveIsFirstLane())
    {
        setupCountBuf[3] = 1u;
    }
}

bool evalMicroQuadHomographyPixel(
    QuadHomography h,
    int px,
    int py,
    out float3 p,
    out uint64_t packed)
{
    p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
    packed = EMPTY_VIS_ENTRY;
    let uw = dot(h.invH0, p);
    let vw = dot(h.invH1, p);
    let wi = dot(h.invH2, p);
    if (uw < 0.0 || vw < 0.0)
    {
        return false;
    }
    let e2 = h.isTriangle ? (wi - uw - vw) : min(wi - uw, wi - vw);
    if (e2 < 0.0)
    {
        return false;
    }
    let revZ = dot(h.depthPlane, p);
    if (revZ <= 0.0 || revZ > 1.0)
    {
        return false;
    }
    packed = packVis64(revZ, h.primId);
    return true;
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
    let packedCoord = (coord.x & 0xFFFFu) | (coord.y << 16u);
    if (WaveActiveAllEqual(packedCoord))
    {
        let depth32 = uint(packed >> 32ULL);
        let maxDepth = WaveActiveMax(depth32);
        let candLow = (depth32 == maxDepth) ? uint(packed & 0xFFFFFFFFULL) : 0u;
        let winLow = WaveActiveMax(candLow);
        let winPacked = (uint64_t(maxDepth) << 32ULL) | uint64_t(winLow);
        if (WaveIsFirstLane())
        {
            writeVisMaxPrecheckedNoReturn(visBuffer, coord, width, winPacked);
        }
        return packed == winPacked;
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
    let isSingleTile = (tx0 == tx1) && (ty0 == ty1);
    let singleTileIdx = ty0 * numTilesX + tx0;
    if (WaveActiveAllTrue(isSingleTile) && WaveActiveAllEqual(singleTileIdx))
    {
        let combinedFlags = WaveActiveBitOr(flags);
        if (WaveIsFirstLane() && (tileTotalCounts[singleTileIdx] & combinedFlags) != combinedFlags)
        {
            InterlockedOr(tileTotalCounts[singleTileIdx], combinedFlags);
        }
        return;
    }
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

public bool rasterizeMicroQuadOpaqueHomography(
    QuadHomography h,
    uint4 viewportAndTiles,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    var wroteAny = false;

    for (int py = h.pixelRect.y; py <= h.pixelRect.w; ++py)
    {
        for (int px = h.pixelRect.x; px <= h.pixelRect.z; ++px)
        {
            float3 p;
            uint64_t packed;
            if (!evalMicroQuadHomographyPixel(h, px, py, p, packed))
            {
                continue;
            }
            if (commitMicroQuadPixel(uint2(uint(px), uint(py)), width, packed, visBuffer))
            {
                wroteAny = true;
            }
        }
    }
    if (wroteAny)
    {
        recordMicroQuadTiles(
            h.pixelRect, numTilesX,
            unpackPrimStreamType(h.primId) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    return wroteAny;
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

// Shared alpha cutoff decoder for Stream 1 & Stream 2 cutout quads.
public float alphaCutoffFromMode(uint mode)
{
    if (mode == ALPHA_CUTOFF_0_1)
    {
        return 0.1;
    }
    if (mode == ALPHA_CUTOFF_0_5 || mode == ALPHA_CUTOFF_DITHER)
    {
        return 0.5;
    }
    return 0.0;
}

// Resolves the section slot index for Phase 1 direct dispatch or Phase 2 occluded-section resurrection.
public uint resolveStaticSectionSlot(
    int activeSlotsRaw,
    uint hiZMode,
    uint groupIdX,
    StructuredBuffer<uint> occludedList,
    StructuredBuffer<uint> sectionOrder)
{
    let activeSlots = min(uint(max(activeSlotsRaw, 0)), kMaxResidentSections);
    if (hiZMode == 2u)
    {
        let occCount = occludedList[0];
        return groupIdX < occCount ? occludedList[1u + groupIdX] : kNoTileSentinel;
    }
    return groupIdX < activeSlots ? sectionOrder[groupIdX] : kNoTileSentinel;
}

public uint resolveStaticSectionSlot(
    int activeSlotsRaw,
    uint hiZMode,
    uint groupIdX,
    RWStructuredBuffer<uint> occludedList,
    StructuredBuffer<uint> sectionOrder)
{
    let activeSlots = min(uint(max(activeSlotsRaw, 0)), kMaxResidentSections);
    if (hiZMode == 2u)
    {
        let occCount = occludedList[0];
        return groupIdX < occCount ? occludedList[1u + groupIdX] : kNoTileSentinel;
    }
    return groupIdX < activeSlots ? sectionOrder[groupIdX] : kNoTileSentinel;
}

// Per-quad 2x2 Hi-Z occlusion test with Phase-1 uOccludedQuads recording and overflow fallback.
public bool tryCullQuadByHiZ(
    uint4 hiZParams,
    Sampler2D<float> hiZSampler,
    RWStructuredBuffer<uint> occludedQuads,
    int4 pixelRect,
    float maxNdcZ,
    uint primId,
    bool testHiZ,
    bool recordOccluded)
{
    if (!testHiZ)
    {
        return false;
    }
    if (!isScreenRectOccludedByHiZ2x2(
            hiZSampler, hiZParams,
            float2(pixelRect.xy), float2(pixelRect.zw), maxNdcZ))
    {
        return false;
    }
    if (recordOccluded)
    {
        let occCount = WaveActiveCountBits(true);
        uint occBase = 0u;
        if (WaveIsFirstLane())
        {
            InterlockedAdd(occludedQuads[0], occCount, occBase);
        }
        let occIdx = WaveReadLaneFirst(occBase) + WavePrefixCountBits(true);
        if (occIdx < kMaxOccludedQuads)
        {
            occludedQuads[1u + occIdx] = primId;
            return true;
        }
        // Overflow: fall back to normal Phase-1 emission for zero-hole safety.
        return false;
    }
    return true;
}

bool testMicroQuadCutoutAlpha<TSampler : IGeneralAlbedoSampler>(
    float3 invH0,
    float3 invH1,
    float3 invH2,
    float2 pXY,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    float2 chainTileSpan,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<CutoutAlphaMask> cutoutAlphaMasks,
    TSampler albedoSampler,
    out uint maskHitInc)
{
    maskHitInc = 0u;
    float2 duvDx;
    float2 duvDy;
    let rawQuadUv = solveScreenToPlaneUv(invH0, invH1, invH2, pXY, duvDx, duvDy);
    let isStretched = chainTileSpan.x > 1.0 || chainTileSpan.y > 1.0;
    let quadUv = isStretched ? frac(rawQuadUv * chainTileSpan) : rawQuadUv;
    let evalDuvDx = duvDx * chainTileSpan;
    let evalDuvDy = duvDy * chainTileSpan;

    var maskResult = CUTOUT_MASK_INDETERMINATE;
    if (kEnableCutoutAlphaMask != 0u && isCutoutMaskMip0(evalDuvDx, evalDuvDy))
    {
        maskResult = testCutoutAlphaMask(cutoutAlphaMasks, cutoutMaskId, quadUv);
    }
    if (maskResult == CUTOUT_MASK_EMPTY)
    {
        maskHitInc = 1u;
        return false;
    }
    if (maskResult == CUTOUT_MASK_OPAQUE)
    {
        maskHitInc = 1u;
        return true;
    }
    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        uvOrigin, uvAxisU, uvAxisV, quadUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy, !isStretched);
    return albedoSampler.sampleGrad(quadUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy).a >= alphaThreshold;
}

public bool rasterizeMicroQuadCutoutHomography<TSampler : IGeneralAlbedoSampler>(
    QuadHomography h,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<CutoutAlphaMask> cutoutAlphaMasks,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    let chainTileSpan = unpackRasterChainTileSpan(h.rasterFlags);
    var wroteAny = false;
    var maskHits = 0u;

    for (int py = h.pixelRect.y; py <= h.pixelRect.w; ++py)
    {
        for (int px = h.pixelRect.x; px <= h.pixelRect.z; ++px)
        {
            float3 p;
            uint64_t packed;
            if (!evalMicroQuadHomographyPixel(h, px, py, p, packed))
            {
                continue;
            }
            let coord = uint2(uint(px), uint(py));
            if (packed <= readVisPixelRW(visBuffer, coord, width))
            {
                continue;
            }
            uint maskInc = 0u;
            let passed = testMicroQuadCutoutAlpha(
                h.invH0, h.invH1, h.invH2, p.xy,
                uvOrigin, uvAxisU, uvAxisV, chainTileSpan, cutoutMaskId, alphaThreshold,
                cutoutAlphaMasks, albedoSampler, maskInc);
            maskHits += maskInc;
            if (!passed)
            {
                continue;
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
            h.pixelRect, numTilesX,
            unpackPrimStreamType(h.primId) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    let waveMaskHits = WaveActiveSum(maskHits);
    if (waveMaskHits > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(diagCounters[DIAG_CUTOUT_MASK_HITS], waveMaskHits);
    }
    return wroteAny;
}

// Nanite Micro-Quad Direct Scatter (Cutout with 16x16 CutoutAlphaMask fast path) (Spec 4.4 & 5.1 #6).
// Generic over IGeneralAlbedoSampler so bindless set=1 vs uBlockAtlas branches only at the SampleGrad call.
public bool rasterizeMicroQuadCutout<TSampler : IGeneralAlbedoSampler>(
    RasterQuad rq,
    int4 pixelRect,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<CutoutAlphaMask> cutoutAlphaMasks,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    let chainTileSpan = unpackRasterChainTileSpan(rq.rasterFlags);
    var wroteAny = false;
    var maskHits = 0u;

    for (int py = pixelRect.y; py <= pixelRect.w; ++py)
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
            uint maskInc = 0u;
            let passed = testMicroQuadCutoutAlpha(
                rq.invH_row0, rq.invH_row1, rq.invH_row2, p.xy,
                uvOrigin, uvAxisU, uvAxisV, chainTileSpan, cutoutMaskId, alphaThreshold,
                cutoutAlphaMasks, albedoSampler, maskInc);
            maskHits += maskInc;
            if (!passed)
            {
                continue;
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
    return rasterizeMicroQuadCutout(
        rq, pixelRect, viewportAndTiles, uvOrigin, uvAxisU, uvAxisV,
        cutoutMaskId, alphaThreshold, cutoutAlphaMasks,
        SingleAlbedoSampler(albedoSampler), visBuffer, tileTotalCounts, diagCounters);
}
