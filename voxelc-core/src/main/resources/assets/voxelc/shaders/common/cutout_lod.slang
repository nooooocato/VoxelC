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

void stretchAxisEdge(inout float3 originCamRel, inout float3 edge, uint axis, float extraSpan)
{
    if (axis == CHAIN_AXIS_Y)
    {
        // Vertical hanging chains grow downward (-Y) from chain top.
        if (edge.y < 0.0)
        {
            edge.y -= extraSpan;
        }
        else
        {
            originCamRel.y -= extraSpan;
            edge.y += extraSpan;
        }
    }
    else if (axis == CHAIN_AXIS_X)
    {
        // Horizontal X chains grow toward +X from chain start.
        if (edge.x >= 0.0)
        {
            edge.x += extraSpan;
        }
        else
        {
            originCamRel.x += extraSpan;
            edge.x -= extraSpan;
        }
    }
    else
    {
        // Horizontal Z chains grow toward +Z from chain start.
        if (edge.z >= 0.0)
        {
            edge.z += extraSpan;
        }
        else
        {
            originCamRel.z += extraSpan;
            edge.z -= extraSpan;
        }
    }
}

float axisComponent(float3 v, uint axis)
{
    return axis == CHAIN_AXIS_Y ? v.y : (axis == CHAIN_AXIS_X ? v.x : v.z);
}

// Generalized X/Y/Z 1D continuous chain decimation + length-preserving stretch (CUTOUT_LOD_VINE = 6).
// Shared by quad_setup, shading_common, and debug_blit so Visibility-Buffer UV reconstruction
// matches stretched vine/rail/redstone geometry bit-for-bit.
public bool evalChain1dLodStretch(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    float3 originCamRel,
    float lod1Dist,
    float lod2Dist,
    float farCullDist,
    float minHalfBand,
    out float3 outOriginCamRel,
    out float3 outEdgeU,
    out float3 outEdgeV)
{
    outOriginCamRel = originCamRel;
    outEdgeU = gq.edgeU;
    outEdgeV = gq.edgeV;

    // Never interpret oct16 normal bits as chain metadata on non-baked quads.
    // Baked-vertex-light static models (including cross_chain_1d sugar cane / weeping vines)
    // derive surface normals from cross(edgeU, edgeV) and leave packedLight[31:16] free for chain data.
    if (getGeneralNormalDirHint(gq) >= 6u && !hasBakedVertexLight(gq))
    {
        return true;
    }

    let rankFromStart = (gq.packedLight >> 16u) & 0xFu;
    let remaining = (gq.packedLight >> 20u) & 0xFu;
    let axis = (gq.packedLight >> 24u) & 0x3u;
    let strandHash = (gq.packedLight >> 26u) & 0x3Fu;
    if (axis > CHAIN_AXIS_Z)
    {
        return true;
    }

    let absU = abs(axisComponent(gq.edgeU, axis));
    let absV = abs(axisComponent(gq.edgeV, axis));
    let isAxisU = absU > 0.5 && absU >= absV;
    let isAxisV = !isAxisU && absV > 0.5;
    if (!isAxisU && !isAxisV)
    {
        return true;
    }

    let quadCenter = 0.5 * (gq.edgeU + gq.edgeV);
    var anchorOffset = quadCenter;
    if (axis == CHAIN_AXIS_Y)
    {
        anchorOffset.y += float(rankFromStart);
    }
    else if (axis == CHAIN_AXIS_X)
    {
        anchorOffset.x -= float(rankFromStart);
    }
    else
    {
        anchorOffset.z -= float(rankFromStart);
    }
    let chainStartCamRel = originCamRel + anchorOffset;
    let distSq = dot(chainStartCamRel, chainStartCamRel);
    let chainU01 = cutoutLodHash01((slot << 8u) | (axis << 6u) | strandHash);

    if (farCullDist > 0.0)
    {
        let farCullProb = evalCutoutLodTransitionProb(chainStartCamRel, distSq, farCullDist, minHalfBand);
        if (chainU01 < farCullProb)
        {
            return false;
        }
    }

    if (rankFromStart == 0u && remaining == 0u)
    {
        return true;
    }

    let lod2Prob = lod2Dist > 0.0
        ? evalCutoutLodTransitionProb(chainStartCamRel, distSq, lod2Dist, minHalfBand)
        : 0.0;
    let lod1Prob = lod1Dist > 0.0
        ? evalCutoutLodTransitionProb(chainStartCamRel, distSq, lod1Dist, minHalfBand)
        : 0.0;
    let stride = (chainU01 < lod2Prob) ? 4u : ((chainU01 < lod1Prob) ? 2u : 1u);
    if ((rankFromStart & (stride - 1u)) != 0u)
    {
        return false;
    }

    let span = min(stride, remaining + 1u);
    if (span <= 1u)
    {
        return true;
    }

    let extraSpan = float(span - 1u);
    if (isAxisV)
    {
        stretchAxisEdge(outOriginCamRel, outEdgeV, axis, extraSpan);
    }
    else
    {
        stretchAxisEdge(outOriginCamRel, outEdgeU, axis, extraSpan);
    }
    return true;
}

// Backward-compatible wrapper using FrameUniforms.tuningParams.zw clutter distance scaling.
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
    let baseDist = float(clutterDist);
    let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));
    return evalChain1dLodStretch(
        frame, slot, gq, originCamRel,
        baseDist * kCutoutLodVineLod1Scale,
        baseDist * kCutoutLodVineLod2Scale,
        baseDist * kCutoutLodVineFarCullScale,
        minHalfBand,
        outOriginCamRel, outEdgeU, outEdgeV);
}

// Camera-position-invariant 4->2->1->0 plane collapse for `#` crop grids (LOD_PROFILE_CROP_GRID = 8).
// Stage 1 (4->2): keeps 1 X-plane + 1 Z-plane per cell; Stage 2 (2->1): keeps the plane facing
// centerCamRel.xz more head-on (100% camera-rotation invariant); Stage 3 (1->0): smooth far cull.
public bool evalCropGridCollapse(
    uint slot,
    GeneralQuad gq,
    float3 centerCamRel,
    float stage1Dist,
    float stage2Dist,
    float farCullDist,
    float minHalfBand)
{
    let distSq = dot(centerCamRel, centerCamRel);
    let centerSec = gq.origin + 0.5 * (gq.edgeU + gq.edgeV);
    let cell = uint3(clamp(int3(floor(centerSec)), int3(0, 0, 0), int3(15, 15, 15)));
    let blockKey = (slot << 12u) | (cell.y << 8u) | (cell.z << 4u) | cell.x;

    if (farCullDist > 0.0)
    {
        let farProb = evalCutoutLodTransitionProb(centerCamRel, distSq, farCullDist, minHalfBand);
        if (cutoutLodHash01(blockKey ^ 0x517CC1B7u) < farProb)
        {
            return false;
        }
    }

    let localPos = frac(centerSec);
    let rawN = cross(gq.edgeU, gq.edgeV);
    let isXNormal = abs(rawN.x) >= abs(rawN.z);
    let pairBit = (isXNormal ? localPos.x : localPos.z) >= 0.5 ? 1u : 0u;
    let keepPairBit = cutoutLodHash01(blockKey ^ 0x9E3779B9u) < 0.5 ? 0u : 1u;

    if (stage1Dist > 0.0 && pairBit != keepPairBit)
    {
        let s1Prob = evalCutoutLodTransitionProb(centerCamRel, distSq, stage1Dist, minHalfBand);
        if (cutoutLodHash01(blockKey ^ 0x85EBCA6Bu) < s1Prob)
        {
            return false;
        }
    }

    if (stage2Dist > 0.0)
    {
        let preferXNormal = abs(centerCamRel.x) >= abs(centerCamRel.z);
        if (isXNormal != preferXNormal)
        {
            let s2Prob = evalCutoutLodTransitionProb(centerCamRel, distSq, stage2Dist, minHalfBand);
            if (cutoutLodHash01(blockKey ^ 0xC2B2AE35u) < s2Prob)
            {
                return false;
            }
        }
    }
    return true;
}

// Progressive plane reduction for emissive multi-plane blocks (fire / soul fire):
// Stage 1 (stage1Dist) drops half of redundant planes, Stage 2 (stage2Dist) collapses down to
// 1 surviving plane per block, and NEVER culls all planes so fire remains visible at distance.
public bool evalEmissiveMultiPlaneCollapse(
    uint slot,
    uint primId,
    GeneralQuad gq,
    float3 centerCamRel,
    float stage1Dist,
    float stage2Dist,
    float minHalfBand)
{
    let distSq = dot(centerCamRel, centerCamRel);
    let centerSec = gq.origin + 0.5 * (gq.edgeU + gq.edgeV);
    let cell = uint3(clamp(int3(floor(centerSec)), int3(0, 0, 0), int3(15, 15, 15)));
    let blockKey = (slot << 12u) | (cell.y << 8u) | (cell.z << 4u) | cell.x;

    // Classify each fire quad into a 2-bit deterministic plane bucket from its normal/orientation
    // so exactly one primary bucket (bucket 0) always survives per fire cell.
    let rawN = cross(gq.edgeU, gq.edgeV);
    let isXDom = abs(rawN.x) >= abs(rawN.z);
    let localPos = frac(centerSec);
    let sideBit = (isXDom ? localPos.x : localPos.z) >= 0.5 ? 1u : 0u;
    let bucket = (isXDom ? 0u : 2u) | sideBit;
    let keepPrimary = uint(floor(cutoutLodHash01(blockKey ^ 0x9E3779B9u) * 4.0)) & 3u;
    if (bucket == keepPrimary)
    {
        return true;
    }

    if (stage1Dist > 0.0 && ((bucket ^ keepPrimary) & 1u) != 0u)
    {
        let s1Prob = evalCutoutLodTransitionProb(centerCamRel, distSq, stage1Dist, minHalfBand);
        if (cutoutLodHash01(primId ^ 0x85EBCA6Bu) < s1Prob)
        {
            return false;
        }
    }
    if (stage2Dist > 0.0)
    {
        let s2Prob = evalCutoutLodTransitionProb(centerCamRel, distSq, stage2Dist, minHalfBand);
        if (cutoutLodHash01(primId ^ 0xC2B2AE35u) < s2Prob)
        {
            return false;
        }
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
        case LOD_PROFILE_CROP_GRID:
        {
            let centerCamRel = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
            let minHalfBand = float(decodeFrameCutoutDitherHalfBandMeters(frame));
            return evalCropGridCollapse(slot, gq, centerCamRel, 28.0, 52.0, 88.0, minHalfBand);
        }
        case LOD_PROFILE_CLEAR_GLASS_INNER:
        case LOD_PROFILE_STAINED_GLASS_INNER:
        {
            uint glassBlockKey;
            evalCoherentBlockCoord(slot, gq, secOrigin, glassBlockKey, ctx.blockCenterCamRel);
            ctx.blockDistSq = dot(ctx.blockCenterCamRel, ctx.blockCenterCamRel);
            ctx.hasBlockMetrics = true;
            let eff = 48.0 * evalCutoutLodVerticalGain(ctx.blockCenterCamRel, ctx.blockDistSq);
            return ctx.blockDistSq <= (eff * eff);
        }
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
    let lodFlags = decodeFrameCutoutLodFlags(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) == 0u)
    {
        return true;
    }

    let tag = getGeneralCutoutLodTag(gq);
    if (effectiveLayer == RENDER_LAYER_TRANSLUCENT
        && tag == LOD_PROFILE_STAINED_GLASS_OUTER
        && (lodFlags & CUTOUT_LOD_FLAG_OPAQUE_PROMO) != 0u)
    {
        var blockCenter = ctx.blockCenterCamRel;
        var blockDistSq = ctx.blockDistSq;
        if (!ctx.hasBlockMetrics)
        {
            uint glassKey;
            evalCoherentBlockCoord(slot, gq, secOrigin, glassKey, blockCenter);
            blockDistSq = dot(blockCenter, blockCenter);
        }
        if (pixelArea <= 4u || blockDistSq > (140.0 * 140.0))
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            rq.rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rq.rasterFlags & ~0x3u);
        }
        return true;
    }
    if (effectiveLayer != RENDER_LAYER_CUTOUT)
    {
        return true;
    }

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

// Data-driven LodProfileGpu pre-clip evaluator composing the 4 orthogonal GPU reduction primitives.
public bool evalLodProfilePreClip(
    FrameUniforms frame,
    LodProfileGpu profile,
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

    let lodFlags = decodeFrameCutoutLodFlags(frame);
    let actions = profile.actionAndDist.x;
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) == 0u || (actions & LOD_ACTION_ENABLED) == 0u)
    {
        return true;
    }

    let s1 = float(profile.actionAndDist.y & 0xFFu);
    let s2 = float((profile.actionAndDist.y >> 8u) & 0xFFu);
    let farDist = float((profile.actionAndDist.y >> 24u) & 0xFFu);
    let dither = float((profile.actionAndDist.z >> 16u) & 0xFFu);

    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && (actions & LOD_ACTION_CHAIN_STRETCH) != 0u)
    {
        let c1 = float(profile.actionAndDist.w & 0xFFu);
        let c2 = float((profile.actionAndDist.w >> 8u) & 0xFFu);
        let cFar = float((profile.actionAndDist.w >> 16u) & 0xFFu);
        if (!evalChain1dLodStretch(
                frame, slot, gq, quadOriginCamRel, c1, c2, cFar, dither,
                quadOriginCamRel, quadEdgeU, quadEdgeV))
        {
            return false;
        }
    }

    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && (actions & LOD_ACTION_SHELL_CULL) != 0u && s1 > 0.0)
    {
        uint blockKey;
        evalCoherentBlockCoord(slot, gq, secOrigin, blockKey, ctx.blockCenterCamRel);
        ctx.blockDistSq = dot(ctx.blockCenterCamRel, ctx.blockCenterCamRel);
        ctx.hasBlockMetrics = true;
        let eff = s1 * evalCutoutLodVerticalGain(ctx.blockCenterCamRel, ctx.blockDistSq);
        if (ctx.blockDistSq > (eff * eff))
        {
            return false;
        }
    }

    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && (actions & LOD_ACTION_PLANE_COLLAPSE) != 0u)
    {
        let centerCamRel = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
        let mode = profile.extraParams.x;
        if (mode == PLANE_COLLAPSE_CROP_GRID)
        {
            return evalCropGridCollapse(slot, gq, centerCamRel, s1, s2, farDist, dither);
        }
        if (mode == PLANE_COLLAPSE_MULTIPLANE)
        {
            return evalEmissiveMultiPlaneCollapse(slot, primId, gq, centerCamRel, s1, s2, dither);
        }
        if (mode == PLANE_COLLAPSE_CROSS)
        {
            return !shouldCullClutterQuad(frame, primId, slot, gq, centerCamRel);
        }
    }

    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u && (actions & LOD_ACTION_FAR_CULL) != 0u && farDist > 0.0)
    {
        let centerCamRel = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
        let prob = evalCutoutLodTransitionProb(
            centerCamRel, dot(centerCamRel, centerCamRel), farDist, dither);
        if (cutoutLodHash01(primId) < prob)
        {
            return false;
        }
    }
    return true;
}

// Data-driven LodProfileGpu post-clip evaluator (subpixel cull & Cutout/Translucent -> Opaque promotion).
public bool evalLodProfilePostClip(
    FrameUniforms frame,
    LodProfileGpu profile,
    uint slot,
    GeneralQuad gq,
    float3 secOrigin,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout RasterQuad rq)
{
    let lodFlags = decodeFrameCutoutLodFlags(frame);
    let actions = profile.actionAndDist.x;
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) == 0u || (actions & LOD_ACTION_ENABLED) == 0u)
    {
        return true;
    }
    let solidifyDist = float(profile.actionAndDist.z & 0xFFu);
    let subpixelMaxPx = (profile.actionAndDist.z >> 8u) & 0xFFu;

    if ((lodFlags & CUTOUT_LOD_FLAG_OVERLAY_CULL) != 0u
        && (actions & LOD_ACTION_SUBPIXEL_CULL) != 0u
        && subpixelMaxPx > 0u
        && pixelArea <= subpixelMaxPx)
    {
        return false;
    }

    let promoAllowed = (lodFlags & CUTOUT_LOD_FLAG_OPAQUE_PROMO) != 0u;
    let canPromoteCutout = promoAllowed && effectiveLayer == RENDER_LAYER_CUTOUT
        && (actions & LOD_ACTION_SOLIDIFY_OPAQUE) != 0u;
    let canPromoteTranslucent = promoAllowed && effectiveLayer == RENDER_LAYER_TRANSLUCENT
        && (actions & LOD_ACTION_TRANSLUCENT_TO_OPAQUE) != 0u;
    if (canPromoteCutout || canPromoteTranslucent)
    {
        var promote = subpixelMaxPx > 0u && pixelArea <= subpixelMaxPx;
        if (!promote && solidifyDist > 0.0)
        {
            var blockCenter = ctx.blockCenterCamRel;
            var blockDistSq = ctx.blockDistSq;
            if (!ctx.hasBlockMetrics)
            {
                uint key;
                evalCoherentBlockCoord(slot, gq, secOrigin, key, blockCenter);
                blockDistSq = dot(blockCenter, blockCenter);
            }
            let eff = solidifyDist * evalCutoutLodVerticalGain(blockCenter, blockDistSq);
            promote = blockDistSq > (eff * eff);
        }
        if (promote)
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            rq.rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rq.rasterFlags & ~0x3u);
        }
    }
    return true;
}
