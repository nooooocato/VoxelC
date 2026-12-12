module micro_quad_raster;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.material_eval;
import common.shading_common;
import common.quad_clip_homography;

// Nanite-style micro-quad direct scatter rasterization (opaque & alpha-tested cutout)
// for sub-threshold Stream 0, Stream 1, and Stream 2 quads (Spec 4.4 & 5.1 #6).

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
    let u = dot(h.invH0, p);
    let v = dot(h.invH1, p);
    let w = dot(h.invH2, p);
    let eps = -1.0e-4 * abs(w);
    let e2 = h.isTriangle ? (w - u - v) : min(w - u, w - v);
    if (min(min(u, v), e2) < eps)
    {
        return false;
    }
    let revZ = dot(h.depthPlane, p);
    if (revZ <= 0.0 || revZ > 1.0)
    {
        return false;
    }
    let revZ24 = quantizeRevZ24(revZ);
    if (revZ24 == 0u)
    {
        return false;
    }
    packed = packVis64FromZ24(revZ24, h.primId, h.payloadHi8);
    return true;
}

public bool evalMicroQuadPixel(
    RasterQuad rq,
    int px,
    int py,
    out uint64_t packed)
{
    let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
    packed = EMPTY_VIS_ENTRY;
    if (!testFiveEdges(rq, p))
    {
        return false;
    }
    let revZ = clamp(dot(rq.depthPlane, p), 0.0, 1.0);
    let revZ24 = quantizeRevZ24(revZ);
    if (revZ24 == 0u)
    {
        return false;
    }
    packed = packVis64FromZ24(revZ24, rq.primId, unpackRasterPayloadHi8(rq));
    return true;
}

public bool commitMicroQuadPixel(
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

public void recordMicroQuadTiles(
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
            unpackPayloadStreamType(h.payloadHi8) != PRIM_STREAM_STATIC_VOXEL,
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

    for (int py = pixelRect.y; py <= pixelRect.w; ++py)
    {
        for (int px = pixelRect.x; px <= pixelRect.z; ++px)
        {
            uint64_t packed;
            if (!evalMicroQuadPixel(rq, px, py, packed))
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
            pixelRect, numTilesX,
            unpackPayloadStreamType(unpackRasterPayloadHi8(rq)) != PRIM_STREAM_STATIC_VOXEL,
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

// packedMaskId layout: [15:0]=macroMaskId, [19:16]=spanU-1, [23:20]=spanV-1, [24]=maskUsesSpriteUv.
public bool testMicroQuadCutoutAlpha<TSampler : ITranslucentAlphaSampler>(
    float3 invH0,
    float3 invH1,
    float3 invH2,
    float2 pXY,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint packedMaskId,
    float alphaThreshold,
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    TSampler albedoSampler,
    out uint maskHitInc)
{
    maskHitInc = 0u;
    float2 duvDx;
    float2 duvDy;
    let rawQuadUv = solveScreenToPlaneUv(invH0, invH1, invH2, pXY, duvDx, duvDy);
    let hasTileRepeat = (packedMaskId & 0x00FF0000u) != 0u;
    let tileSpan = hasTileRepeat
        ? float2(float(((packedMaskId >> 16u) & 0xFu) + 1u), float(((packedMaskId >> 20u) & 0xFu) + 1u))
        : float2(1.0, 1.0);
    let quadUv = hasTileRepeat ? frac(rawQuadUv * tileSpan) : rawQuadUv;
    let evalDuvDx = duvDx * tileSpan;
    let evalDuvDy = duvDy * tileSpan;

    let maskId = packedMaskId & 0xFFFFu;
    if (maskId != 0u)
    {
        let maskUsesSpriteUv = (packedMaskId & 0x01000000u) != 0u;
        let maskUv = maskUsesSpriteUv
            ? (uvOrigin + uvAxisU * quadUv.x + uvAxisV * quadUv.y)
            : quadUv;
        let maskDx = maskUsesSpriteUv
            ? (uvAxisU * evalDuvDx.x + uvAxisV * evalDuvDx.y)
            : evalDuvDx;
        let maskDy = maskUsesSpriteUv
            ? (uvAxisU * evalDuvDy.x + uvAxisV * evalDuvDy.y)
            : evalDuvDy;

        let maskResult = testMacroBlockMask(
            macroMaskHeaders, macroMaskWords, maskId, maskUv, maskDx, maskDy);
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
    }
    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        uvOrigin, uvAxisU, uvAxisV, quadUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy, !hasTileRepeat);
    return albedoSampler.sampleAlphaGrad(quadUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy) >= alphaThreshold;
}

public void flushMicroCutoutMaskHits(uint maskHits, RWStructuredBuffer<uint> diagCounters)
{
    let waveMaskHits = WaveActiveSum(maskHits);
    if (waveMaskHits > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(diagCounters[DIAG_CUTOUT_MASK_HITS], waveMaskHits);
    }
}

public interface IMicroCutoutFillPolicy
{
    static const bool kAllowHoleFill;
}

public struct NoMicroHoleFillPolicy : IMicroCutoutFillPolicy
{
    public static const bool kAllowHoleFill = false;
}

public struct AllowMicroHoleFillPolicy : IMicroCutoutFillPolicy
{
    public static const bool kAllowHoleFill = true;
}

public bool rasterizeMicroQuadCutoutHomography<TSampler : ITranslucentAlphaSampler, TFill : IMicroCutoutFillPolicy>(
    QuadHomography h,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters,
    TFill fillPolicy)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    let holeFill4 = TFill.kAllowHoleFill ? unpackRasterCutoutHoleFill4(h.rasterFlags) : 0u;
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
            let bayerFill = TFill.kAllowHoleFill && holeFill4 > 0u && (holeFill4 >= 15u || bayer4x4Index(coord) < holeFill4);
            let passed = bayerFill || testMicroQuadCutoutAlpha(
                h.invH0, h.invH1, h.invH2, p.xy,
                uvOrigin, uvAxisU, uvAxisV, cutoutMaskId, alphaThreshold,
                macroMaskHeaders, macroMaskWords, albedoSampler, maskInc);
            maskHits += maskInc;
            if (passed && commitMicroQuadPixel(coord, width, packed, visBuffer))
            {
                wroteAny = true;
            }
        }
    }

    if (wroteAny)
    {
        recordMicroQuadTiles(
            h.pixelRect, numTilesX,
            unpackPayloadStreamType(h.payloadHi8) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    flushMicroCutoutMaskHits(maskHits, diagCounters);
    return wroteAny;
}

public bool rasterizeMicroQuadCutoutHomography<TSampler : ITranslucentAlphaSampler>(
    QuadHomography h,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    return rasterizeMicroQuadCutoutHomography(
        h, viewportAndTiles, uvOrigin, uvAxisU, uvAxisV, cutoutMaskId, alphaThreshold,
        macroMaskHeaders, macroMaskWords, albedoSampler, visBuffer, tileTotalCounts, diagCounters, NoMicroHoleFillPolicy());
}

// Nanite Micro-Quad Direct Scatter (Cutout with dynamic 2-bit MacroMask fast path) (Spec 4.4 & 5.1 #6).
// Generic over IGeneralAlbedoSampler and IMicroCutoutFillPolicy.
public bool rasterizeMicroQuadCutout<TSampler : ITranslucentAlphaSampler, TFill : IMicroCutoutFillPolicy>(
    RasterQuad rq,
    int4 pixelRect,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters,
    TFill fillPolicy)
{
    let width = viewportAndTiles.x;
    let numTilesX = viewportAndTiles.z;
    let holeFill4 = TFill.kAllowHoleFill ? unpackRasterCutoutHoleFill4(rq.rasterFlags) : 0u;
    var wroteAny = false;
    var maskHits = 0u;

    for (int py = pixelRect.y; py <= pixelRect.w; ++py)
    {
        for (int px = pixelRect.x; px <= pixelRect.z; ++px)
        {
            uint64_t packed;
            if (!evalMicroQuadPixel(rq, px, py, packed))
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
            let bayerFill = TFill.kAllowHoleFill && holeFill4 > 0u && (holeFill4 >= 15u || bayer4x4Index(coord) < holeFill4);
            let passed = bayerFill || testMicroQuadCutoutAlpha(
                rq.invH_row0, rq.invH_row1, rq.invH_row2, float2(float(px) + 0.5, float(py) + 0.5),
                uvOrigin, uvAxisU, uvAxisV, cutoutMaskId, alphaThreshold,
                macroMaskHeaders, macroMaskWords, albedoSampler, maskInc);
            maskHits += maskInc;
            if (passed && commitMicroQuadPixel(coord, width, packed, visBuffer))
            {
                wroteAny = true;
            }
        }
    }

    if (wroteAny)
    {
        recordMicroQuadTiles(
            pixelRect, numTilesX,
            unpackPayloadStreamType(unpackRasterPayloadHi8(rq)) != PRIM_STREAM_STATIC_VOXEL,
            tileTotalCounts);
    }
    flushMicroCutoutMaskHits(maskHits, diagCounters);
    return wroteAny;
}

public bool rasterizeMicroQuadCutout<TSampler : ITranslucentAlphaSampler>(
    RasterQuad rq,
    int4 pixelRect,
    uint4 viewportAndTiles,
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    uint cutoutMaskId,
    float alphaThreshold,
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    TSampler albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    return rasterizeMicroQuadCutout(
        rq, pixelRect, viewportAndTiles, uvOrigin, uvAxisU, uvAxisV,
        cutoutMaskId, alphaThreshold, macroMaskHeaders, macroMaskWords,
        albedoSampler, visBuffer, tileTotalCounts, diagCounters, NoMicroHoleFillPolicy());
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
    StructuredBuffer<MacroMaskHeader> macroMaskHeaders,
    StructuredBuffer<uint> macroMaskWords,
    Sampler2D<float4> albedoSampler,
    VisBufferRW visBuffer,
    RWStructuredBuffer<uint> tileTotalCounts,
    RWStructuredBuffer<uint> diagCounters)
{
    return rasterizeMicroQuadCutout(
        rq, pixelRect, viewportAndTiles, uvOrigin, uvAxisU, uvAxisV,
        cutoutMaskId, alphaThreshold, macroMaskHeaders, macroMaskWords,
        SingleAlbedoSampler(albedoSampler), visBuffer, tileTotalCounts, diagCounters);
}
