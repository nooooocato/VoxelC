module quad_clip_homography;

import common.config;
import common.v2_types;
import common.quad_math;

// Shared near-plane clipping, 3x3 screen homography setup, depth bias, subblock edge tests,
// and Hi-Z per-quad culling helpers (Spec 2.5, 4.4, 5.1 #6, 6.1).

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
    public uint payloadHi8;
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

public uint packRasterFlags(uint renderLayer, bool isTriangle, uint materialId, uint2 chainSpan = uint2(1u, 1u), uint cutoutHoleFill4 = 0u)
{
    let spanBits = (((chainSpan.x - 1u) & 0xFu) << 19u) | (((chainSpan.y - 1u) & 0xFu) << 23u) | ((cutoutHoleFill4 & 0xFu) << 27u);
    return (renderLayer & 0x3u) | (isTriangle ? (1u << 2u) : 0u) | ((materialId & 0xFFFFu) << 3u) | spanBits;
}

public bool intersectsFrustumAabbFromFrame(ConstantBuffer<FrameUniforms> frameBuf, float3 bmin, float3 bmax)
{
    for (int i = 0; i < 6; ++i)
    {
        let plane = frameBuf.frustumPlanes[i];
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

// Accumulates a single near-plane-clipped vertex directly into screen AABB, maxNdcZ, and
// 2x signed shoelace area with zero stack/local-memory arrays.
[ForceInline]
void accumClippedVertex(
    float4 v,
    float fw,
    float fh,
    float nearEps,
    inout int outCount,
    inout float2 firstPx,
    inout float2 prevPx,
    inout float2 minPx,
    inout float2 maxPx,
    inout float maxNdcZ,
    inout float twiceArea)
{
    let invW = rcp(max(v.w, nearEps));
    let ndc = v.xyz * invW;
    let px = float2((ndc.x * 0.5 + 0.5) * fw, (ndc.y * 0.5 + 0.5) * fh);
    if (outCount == 0)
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
    outCount++;
}

// Streams one polygon edge (prev -> curr) through Sutherland-Hodgman near-plane clipping (w >= nearEps).
[ForceInline]
void streamNearClipEdge(
    inout float4 prev,
    inout bool prevInside,
    float4 curr,
    float fw,
    float fh,
    float nearEps,
    inout int outCount,
    inout float2 firstPx,
    inout float2 prevPx,
    inout float2 minPx,
    inout float2 maxPx,
    inout float maxNdcZ,
    inout float twiceArea)
{
    let currInside = curr.w >= nearEps;
    if (currInside != prevInside)
    {
        let denom = curr.w - prev.w;
        let t = abs(denom) > 1e-12 ? saturate((nearEps - prev.w) / denom) : 0.0;
        accumClippedVertex(
            lerp(prev, curr, t), fw, fh, nearEps,
            outCount, firstPx, prevPx, minPx, maxPx, maxNdcZ, twiceArea);
    }
    if (currInside)
    {
        accumClippedVertex(
            curr, fw, fh, nearEps,
            outCount, firstPx, prevPx, minPx, maxPx, maxNdcZ, twiceArea);
    }
    prev = curr;
    prevInside = currInside;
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
    rq.edgeCornerBits = (rq.edgeCornerBits & 0xFFFFFCFFu) | (c4 << 8u);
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
    PreClipQuad pre;
    pre.valid = false;
    pre.c0 = c0;
    pre.du = du;
    pre.dv = dv;
    pre.twiceArea = 0.0;
    pre.pixelRect = int4(0, 0, -1, -1);
    pre.maxNdcZ = 0.0;

    let fw = float(viewport.x);
    let fh = float(viewport.y);
    var minPx = float2(fw, fh);
    var maxPx = float2(-1.0, -1.0);
    var maxNdcZ = 0.0;
    var firstPx = float2(0.0, 0.0);
    var prevPx = float2(0.0, 0.0);
    var twiceArea = 0.0;
    int clipCount = 0;

    // Both triangles (c0, c0+du, c0+dv) and quads (c0, c0+du, c0+du+dv, c0+dv) end at c0 + dv.
    // Loop algebraically over vertices with zero stack arrays (0 B Local Memory, single copy of clip body).
    let vLast = c0 + dv;
    var prev = vLast;
    var prevInside = prev.w >= nearEps;
    let edgeCount = isTriangle ? 3 : 4;

    for (int i = 0; i < edgeCount; ++i)
    {
        float4 curr;
        if (i == 0)
        {
            curr = c0;
        }
        else if (i == 1)
        {
            curr = c0 + du;
        }
        else if (i == 2 && !isTriangle)
        {
            curr = c0 + du + dv;
        }
        else
        {
            curr = vLast;
        }
        streamNearClipEdge(
            prev, prevInside, curr, fw, fh, nearEps,
            clipCount, firstPx, prevPx, minPx, maxPx, maxNdcZ, twiceArea);
    }

    if (clipCount < 3)
    {
        return pre;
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

// Stage 1 of quad setup reading camRelViewProj directly from FrameUniforms UBO (LDC constant cache).
[ForceInline]
public PreClipQuad preSetupClipQuad(
    float3 originCamRel,
    float3 edgeU,
    float3 edgeV,
    ConstantBuffer<FrameUniforms> frameBuf,
    uint2 viewport,
    float nearEps,
    bool isTriangle)
{
    let c0 = mul(frameBuf.camRelViewProj, float4(originCamRel, 1.0));
    let du = mul(frameBuf.camRelViewProj, float4(edgeU, 0.0));
    let dv = mul(frameBuf.camRelViewProj, float4(edgeV, 0.0));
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
    rq.edgeCornerBits = c0 | (c1 << 2u) | (c2 << 4u) | (c3 << 6u) | (c4 << 8u) | ((h.payloadHi8 & 0xFFu) << 24u);
    return rq;
}

// Slim homography stage 2: computes invH + depthPlane without keeping 64B RasterQuad live across branches.
public QuadHomography finalizeClipQuadHomography(
    PreClipQuad pre,
    uint2 viewport,
    bool doubleSided,
    bool isTriangle,
    uint2 payload40,
    uint renderLayer,
    uint materialId,
    uint2 chainSpan = uint2(1u, 1u),
    uint cutoutHoleFill4 = 0u)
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
    h.primId = payload40.x;
    h.payloadHi8 = payload40.y & 0xFFu;
    h.rasterFlags = packRasterFlags(renderLayer, isTriangle, materialId, chainSpan, cutoutHoleFill4);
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
    uint2 payload40,
    uint renderLayer,
    uint materialId)
{
    let h = finalizeClipQuadHomography(pre, viewport, doubleSided, isTriangle, payload40, renderLayer, materialId);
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
    uint2 payload40,
    uint renderLayer,
    uint materialId)
{
    let pre = preSetupClipQuad(originCamRel, edgeU, edgeV, camRelViewProj, viewport, nearEps, isTriangle);
    return finalizeClipQuad(pre, viewport, doubleSided, isTriangle, payload40, renderLayer, materialId);
}

// Runtime micro-quad routing thresholds carried in FrameUniforms.tuningParams.
public uint decodeMicroMaxPixels(FrameUniforms frame) { return frame.tuningParams.x & 0xFFu; }
public uint decodeMicroCutoutMaxPixels(FrameUniforms frame) { return frame.tuningParams.y & 0xFFu; }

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

public bool testFiveEdges(RasterQuad rq, float3 p)
{
    let u = dot(rq.invH_row0, p);
    let v = dot(rq.invH_row1, p);
    let e01 = float2(u, v) - edgeMarginsTopLeft2(
        float2(rq.invH_row0.x, rq.invH_row1.x), float2(rq.invH_row0.y, rq.invH_row1.y));
    let m01 = min(e01.x, e01.y);
    let w = dot(rq.invH_row2, p);
    let tri = isRasterTriangle(rq);
    let e2 = (w - u) - (tri ? v : 0.0);
    let e3 = (w - v) - (tri ? u : 0.0);
    let ge2 = (rq.invH_row2.xy - rq.invH_row0.xy) - (tri ? rq.invH_row1.xy : float2(0.0));
    let ge3 = (rq.invH_row2.xy - rq.invH_row1.xy) - (tri ? rq.invH_row0.xy : float2(0.0));
    let e23 = float2(e2, e3) - edgeMarginsTopLeft2(float2(ge2.x, ge3.x), float2(ge2.y, ge3.y));
    return min(m01, min(e23.x, e23.y)) >= 0.0 && dot(rq.depthPlane, p) <= 1.0;
}

[ForceInline]
void accumSubblockEdge(
    float3 abc, uint cornerBits, float x0, float y0, float x1, float y1,
    inout uint acceptMask, inout uint trivialMask)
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
    float3 abc, uint cornerBits, float x0, float y0, float x1, float y1,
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

// Resolves the section slot index for Phase 1 direct dispatch or Phase 2 occluded-section resurrection.
public uint resolveStaticSectionSlot(
    int activeSlotsRaw,
    uint slotCap,
    uint hiZMode,
    uint groupIdX,
    StructuredBuffer<uint> occludedList,
    StructuredBuffer<uint> sectionOrder)
{
    let activeSlots = min(uint(max(activeSlotsRaw, 0)), slotCap);
    if (hiZMode == 2u)
    {
        let occCount = occludedList[0];
        return groupIdX < occCount ? occludedList[1u + groupIdX] : kNoTileSentinel;
    }
    return groupIdX < activeSlots ? sectionOrder[groupIdX] : kNoTileSentinel;
}

public uint resolveStaticSectionSlot(
    int activeSlotsRaw,
    uint slotCap,
    uint hiZMode,
    uint groupIdX,
    RWStructuredBuffer<uint> occludedList,
    StructuredBuffer<uint> sectionOrder)
{
    let activeSlots = min(uint(max(activeSlotsRaw, 0)), slotCap);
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
    RWStructuredBuffer<uint2> occludedQuads,
    int4 pixelRect,
    float maxNdcZ,
    uint2 payload40,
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
            InterlockedAdd(occludedQuads[0].x, occCount, occBase);
        }
        let occIdx = WaveReadLaneFirst(occBase) + WavePrefixCountBits(true);
        if (occIdx < kMaxOccludedQuads)
        {
            occludedQuads[1u + occIdx] = payload40;
            return true;
        }
        // Overflow: fall back to normal Phase-1 emission for zero-hole safety.
        return false;
    }
    return true;
}
