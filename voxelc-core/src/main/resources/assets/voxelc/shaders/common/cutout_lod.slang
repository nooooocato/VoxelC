module cutout_lod;

import common.v2_types;
import common.quad_math;

// Data-Driven Physical Cutout LOD & Mip-Level Opaque Promotion math and policy.
// Single source of truth for transition curves, suffix truncation bounds, vine chain LOD,
// pre-clip culling, and post-clip opaque promotion / overlay culling.

public static const float kCutoutLodElevGainMin = 0.90;
public static const float kCutoutLodElevGainMax = 1.30;
public static const float kCutoutLodElevSlope = 1.60;
public static const float kCutoutLodOctaveRatio = 1.38;

public static const float kCutoutLodShell1CullScale = 1.50;
public static const float kCutoutLodShell1CullBias = 4.0;
public static const float kCutoutLodShell0PromoScale = 1.50;
public static const float kCutoutLodShell1PromoBias = -4.0;
public static const float kCutoutLodShell1PromoMinDist = 8.0;

public static const float kCutoutLodClutterCrossStage1Scale = 0.72;
public static const float kCutoutLodClutterCrossStage2Scale = 1.65;
public static const float kCutoutLodClutterFlatScale = 1.35;

public static const float kCutoutLodVineLod1Scale = 0.65;
public static const float kCutoutLodVineLod2Scale = 1.25;
public static const float kCutoutLodVineFarCullScale = 2.80;

// Cached block-coherent metrics passed from pre-clip to post-clip so Shell 1 never
// evaluates evalCoherentBlockCoord twice per quad.
public struct CutoutLodEvalCtx
{
    public bool hasBlockMetrics;
    public float3 blockCenterCamRel;
    public float blockDistSq;
};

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
// Horizon-level canopy walls solidify slightly earlier (0.90x), while sky-silhouetted crowns
// and deep undergrowth stay cutout up to 1.30x farther out.
public float evalCutoutLodVerticalGain(float3 centerCamRel, float distSq)
{
    let absSinElev = abs(centerCamRel.y) * rsqrt(max(distSq, 1e-4));
    let elevT = smootherstep01(absSinElev * kCutoutLodElevSlope);
    return lerp(kCutoutLodElevGainMin, kCutoutLodElevGainMax, elevT);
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
    let d0 = max(1.0, min(effectiveCenter - minHalfBand, effectiveCenter * rcp(kCutoutLodOctaveRatio)));
    let d1 = max(effectiveCenter + minHalfBand, effectiveCenter * kCutoutLodOctaveRatio);
    return invDistSCurve(distSq, d0, d1);
}

// Resolves a quad's owning 16^3 voxel coordinate and camera-relative cube center by stepping
// 0.25 blocks inward along cardinal normals, so all 6 faces of a leaf block transition atomically.
public void evalCoherentBlockCoord(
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

void stretchVerticalEdge(inout float3 originCamRel, inout float3 edge, float extraDown)
{
    if (edge.y < 0.0)
    {
        edge.y -= extraDown;
    }
    else
    {
        originCamRel.y -= extraDown;
        edge.y += extraDown;
    }
}

// Bottom-up decimation + top-down length-preserving stretch for vertical hanging vine chains
// (CUTOUT_LOD_VINE = 6). Shared by quad_setup, shading_common, and debug_blit so Visibility-Buffer
// UV reconstruction matches stretched vine geometry bit-for-bit.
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
    // Never interpret oct16 normal bits as vine chain metadata.
    if (getGeneralNormalDirHint(gq) >= 6u)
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

    let quadCenter = 0.5 * (gq.edgeU + gq.edgeV);
    let chainTopCamRel = originCamRel + float3(quadCenter.x, quadCenter.y + float(rankFromTop), quadCenter.z);
    let distSq = dot(chainTopCamRel, chainTopCamRel);
    let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));
    let chainU01 = cutoutLodHash01((slot << 8u) | colId);
    let baseDist = float(clutterDist);

    let farCullProb = evalCutoutLodTransitionProb(
        chainTopCamRel, distSq, baseDist * kCutoutLodVineFarCullScale, minHalfBand);
    if (chainU01 < farCullProb)
    {
        return false;
    }

    if (rankFromTop == 0u && belowCount == 0u)
    {
        return true;
    }

    let lod2Prob = evalCutoutLodTransitionProb(
        chainTopCamRel, distSq, baseDist * kCutoutLodVineLod2Scale, minHalfBand);
    let lod1Prob = evalCutoutLodTransitionProb(
        chainTopCamRel, distSq, baseDist * kCutoutLodVineLod1Scale, minHalfBand);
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
        stretchVerticalEdge(outOriginCamRel, outEdgeV, extraDown);
    }
    else
    {
        stretchVerticalEdge(outOriginCamRel, outEdgeU, extraDown);
    }
    return true;
}

bool isCutoutBucketNeededAtMinDistSq(
    uint baseDist,
    float scale,
    float bias,
    float minHalfBand,
    float ditherMultiplier,
    float secMinDistSq)
{
    if (baseDist == 0u)
    {
        return true;
    }
    let maxCenter = (float(baseDist) * scale + bias) * kCutoutLodElevGainMax;
    let hardMaxDist = ditherMultiplier > 1.0
        ? max(maxCenter + minHalfBand, maxCenter * ditherMultiplier)
        : maxCenter;
    return secMinDistSq <= (hardMaxDist * hardMaxDist);
}

// Resolves the conservative active Stream 1 loop upper bound for a visible 16^3 section from its
// survival-sorted prefix boundaries packed in SectionMeta.reserved.xy, eliminating empty 80B
// SSBO loads for distance-culled shells and clutter beyond their exact hard cutoff.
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
    if ((decodeFrameCutoutLodFlags(frame) & requiredFlags) != requiredFlags)
    {
        return meta.generalQuadCount;
    }

    let closestToCam = clamp(float3(0.0, 0.0, 0.0), bmin, bmax);
    let secMinDistSq = dot(closestToCam, closestToCam);
    let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));

    let p0 = meta.reserved.x & 0xFFFFu;
    let p1 = (meta.reserved.x >> 16u) & 0xFFFFu;
    let p2 = meta.reserved.y & 0xFFFFu;
    let p3 = (meta.reserved.y >> 16u) & 0xFFFFu;

    var activeCount = p0;
    if (isCutoutBucketNeededAtMinDistSq(
            decodeFrameCutoutLodClutterDist(frame),
            kCutoutLodClutterCrossStage2Scale, 0.0, minHalfBand, kCutoutLodOctaveRatio, secMinDistSq))
    {
        activeCount = max(activeCount, p1);
    }
    if (isCutoutBucketNeededAtMinDistSq(
            decodeFrameCutoutLodShell1Dist(frame),
            kCutoutLodShell1CullScale, kCutoutLodShell1CullBias, 0.0, 1.0, secMinDistSq))
    {
        activeCount = max(activeCount, p2);
    }
    if (isCutoutBucketNeededAtMinDistSq(
            decodeFrameCutoutLodShell2Dist(frame),
            1.0, 0.0, 0.0, 1.0, secMinDistSq))
    {
        activeCount = max(activeCount, p3);
    }
    if (isCutoutBucketNeededAtMinDistSq(
            decodeFrameCutoutLodShell3Dist(frame),
            1.0, 0.0, 0.0, 1.0, secMinDistSq))
    {
        activeCount = meta.generalQuadCount;
    }
    return min(activeCount, meta.generalQuadCount);
}

bool shouldCullClutterQuad(
    FrameUniforms frame, uint primId, uint slot, GeneralQuad gq, float3 centerCamRel)
{
    let clutterDist = decodeFrameCutoutLodClutterDist(frame);
    if (clutterDist == 0u)
    {
        return false;
    }
    let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));
    let distSq = dot(centerCamRel, centerCamRel);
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
            centerCamRel, distSq, baseDist * kCutoutLodClutterCrossStage2Scale, minHalfBand);
        if (cutoutLodHash01(blockKey ^ 0x517CC1B7u) < stage2Prob)
        {
            return true;
        }
        let keepPlaneBit = cutoutLodHash01(blockKey ^ 0x9E3779B9u) < 0.5 ? 0u : 1u;
        let planeBit = (horiz.x * horiz.y >= 0.0) ? 0u : 1u;
        if (planeBit != keepPlaneBit)
        {
            let stage1Prob = evalCutoutLodTransitionProb(
                centerCamRel, distSq, baseDist * kCutoutLodClutterCrossStage1Scale, minHalfBand);
            return cutoutLodHash01(blockKey ^ 0x85EBCA6Bu) < stage1Prob;
        }
        return false;
    }
    let clutterProb = evalCutoutLodTransitionProb(
        centerCamRel, distSq, baseDist * kCutoutLodClutterFlatScale, minHalfBand);
    return cutoutLodHash01(primId) < clutterProb;
}

bool shouldCullShellQuad(
    FrameUniforms frame,
    uint cutoutLodTag,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    inout CutoutLodEvalCtx ctx)
{
    uint maxDist = 0u;
    switch (cutoutLodTag)
    {
        case CUTOUT_LOD_SHELL_1: maxDist = decodeFrameCutoutLodShell1Dist(frame); break;
        case CUTOUT_LOD_SHELL_2: maxDist = decodeFrameCutoutLodShell2Dist(frame); break;
        case CUTOUT_LOD_SHELL_3: maxDist = decodeFrameCutoutLodShell3Dist(frame); break;
        default: return false;
    }
    if (maxDist == 0u)
    {
        return false;
    }

    uint leafBlockKey;
    evalCoherentBlockCoord(slot, gq, secOrigin, leafBlockKey, ctx.blockCenterCamRel);
    ctx.blockDistSq = dot(ctx.blockCenterCamRel, ctx.blockCenterCamRel);
    ctx.hasBlockMetrics = true;

    let baseCutoff = cutoutLodTag == CUTOUT_LOD_SHELL_1
        ? (float(maxDist) * kCutoutLodShell1CullScale + kCutoutLodShell1CullBias)
        : float(maxDist);
    let effectiveDist = baseCutoff * evalCutoutLodVerticalGain(ctx.blockCenterCamRel, ctx.blockDistSq);
    return ctx.blockDistSq > (effectiveDist * effectiveDist);
}

// Unified pre-clip Cutout LOD evaluation for Stream 1 quads.
// Returns false if the quad is culled before preSetupClipQuad.
public bool evalCutoutLodPreClip(
    FrameUniforms frame,
    uint slot,
    uint primId,
    GeneralQuad gq,
    float3 secOrigin,
    inout float3 quadOriginCamRel,
    inout float3 quadEdgeU,
    inout float3 quadEdgeV,
    out CutoutLodEvalCtx ctx)
{
    ctx.hasBlockMetrics = false;
    ctx.blockCenterCamRel = float3(0.0, 0.0, 0.0);
    ctx.blockDistSq = 0.0;

    let tag = getGeneralCutoutLodTag(gq);
    if (tag == CUTOUT_LOD_PROTECTED || tag == CUTOUT_LOD_SHELL_0 || tag == CUTOUT_LOD_OVERLAY)
    {
        return true;
    }
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((decodeFrameCutoutLodFlags(frame) & requiredFlags) != requiredFlags)
    {
        return true;
    }

    switch (tag)
    {
        case CUTOUT_LOD_VINE:
            return evalVineLodStretch(
                frame, slot, gq, quadOriginCamRel, quadOriginCamRel, quadEdgeU, quadEdgeV);
        case CUTOUT_LOD_CLUTTER:
        {
            let centerCamRel = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
            return !shouldCullClutterQuad(frame, primId, slot, gq, centerCamRel);
        }
        case CUTOUT_LOD_SHELL_1:
        case CUTOUT_LOD_SHELL_2:
        case CUTOUT_LOD_SHELL_3:
            return !shouldCullShellQuad(frame, tag, slot, gq, secOrigin, ctx);
        default:
            return true;
    }
}

bool shouldPromoteShellToOpaque(
    FrameUniforms frame,
    uint tag,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    CutoutLodEvalCtx ctx,
    uint pixelArea)
{
    let lodFlags = decodeFrameCutoutLodFlags(frame);
    let promoMaxPx = decodeFrameCutoutOpaquePromoMaxPixels(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_OPAQUE_PROMO) == 0u || promoMaxPx == 0u)
    {
        return false;
    }

    var blockCenter = ctx.blockCenterCamRel;
    var blockDistSq = ctx.blockDistSq;
    if (!ctx.hasBlockMetrics)
    {
        uint leafBlockKey;
        evalCoherentBlockCoord(slot, gq, secOrigin, leafBlockKey, blockCenter);
        blockDistSq = dot(blockCenter, blockCenter);
    }

    if (tag == CUTOUT_LOD_SHELL_1)
    {
        let shell2Dist = decodeFrameCutoutLodShell2Dist(frame);
        if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) == 0u || shell2Dist == 0u)
        {
            return false;
        }
        let promoBaseDist = max(kCutoutLodShell1PromoMinDist, float(shell2Dist) + kCutoutLodShell1PromoBias);
        let effectivePromoDist = promoBaseDist * evalCutoutLodVerticalGain(blockCenter, blockDistSq);
        return blockDistSq > (effectivePromoDist * effectivePromoDist);
    }

    // Shell 0: promotes either beyond far world distance or when projected area drops below promoMaxPx.
    if (pixelArea <= promoMaxPx)
    {
        return true;
    }
    let shell1Dist = decodeFrameCutoutLodShell1Dist(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && shell1Dist > 0u)
    {
        let effectivePromoDist = (float(shell1Dist) * kCutoutLodShell0PromoScale)
            * evalCutoutLodVerticalGain(blockCenter, blockDistSq);
        return blockDistSq > (effectivePromoDist * effectivePromoDist);
    }
    return false;
}

// Unified post-clip Cutout LOD evaluation for Stream 1 quads (overlay cull & Shell 0/1 opaque promotion).
// Returns false if the quad is culled.
public bool evalCutoutLodPostClip(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout RasterQuad rq)
{
    if (effectiveLayer != RENDER_LAYER_CUTOUT)
    {
        return true;
    }
    let lodFlags = decodeFrameCutoutLodFlags(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) == 0u)
    {
        return true;
    }

    let tag = getGeneralCutoutLodTag(gq);
    switch (tag)
    {
        case CUTOUT_LOD_OVERLAY:
        {
            if ((lodFlags & CUTOUT_LOD_FLAG_OVERLAY_CULL) != 0u)
            {
                let overlayMaxPx = decodeFrameCutoutOverlayCullMaxPixels(frame);
                if (overlayMaxPx > 0u && pixelArea <= overlayMaxPx)
                {
                    return false;
                }
            }
            return true;
        }
        case CUTOUT_LOD_SHELL_0:
        case CUTOUT_LOD_SHELL_1:
        {
            if (shouldPromoteShellToOpaque(frame, tag, slot, gq, secOrigin, ctx, pixelArea))
            {
                effectiveLayer = RENDER_LAYER_OPAQUE;
                rq.rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rq.rasterFlags & ~0x3u);
            }
            return true;
        }
        default:
            return true;
    }
}
