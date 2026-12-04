module cutout_lod;

import common.v2_types;
import common.quad_math;
import common.lod_profile_table;

// Zero-block-semantics Micro-LOD V3 GPU kernel.
// All profile tables (kLodProfiles[16]), global transition curves (kLodGlobalTuning), and
// SectionMeta survival bounds (kLodBucketHardMaxDistSq[4]) are compile-time constants
// injected via common/lod_profile_table.slang (VirtualShaderOverlay).

public struct CutoutLodEvalCtx
{
    public bool hasCenterMetrics;
    public float3 centerCamRel;
    public float distSq;
};

public float smootherstep01(float t)
{
    let x = saturate(t);
    return x * x * x * (x * (x * 6.0 - 15.0) + 10.0);
}

// Perceptual inverse-distance (1/d) Quintic S-curve over [d0, d1].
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

public float cutoutLodHash01(uint key)
{
    uint h = key * 747796405u + 2891336453u;
    h = ((h >> ((h >> 28u) + 4u)) ^ h) * 277803737u;
    h = (h >> 22u) ^ h;
    return float(h & 0xFFFFu) * (1.0 / 65536.0);
}

// World Y-axis elevation gain factor driven by kLodGlobalTuning.
public float evalCutoutLodVerticalGain(float3 centerCamRel, float distSq)
{
    let absSinElev = abs(centerCamRel.y) * rsqrt(max(distSq, 1e-4));
    let elevT = smootherstep01(absSinElev * kLodGlobalTuning.elevSlope);
    return lerp(kLodGlobalTuning.elevGainMin, kLodGlobalTuning.elevGainMax, elevT);
}

// Section-level elevation gain evaluated once per visible 16^3 section and broadcast in groupshared memory.
public float evalSectionLodElevGain(float3 secOriginCamRel)
{
    let secCenter = secOriginCamRel + float3(8.0, 8.0, 8.0);
    return evalCutoutLodVerticalGain(secCenter, dot(secCenter, secCenter));
}

float evalLodTransitionProb(float distSq, float elevGain, float centerDist, float minHalfBand)
{
    let effectiveCenter = centerDist * elevGain;
    if (minHalfBand <= 0.0)
    {
        return distSq > (effectiveCenter * effectiveCenter) ? 1.0 : 0.0;
    }
    let d0 = max(1.0, min(effectiveCenter - minHalfBand, effectiveCenter * rcp(kLodGlobalTuning.octaveRatio)));
    let d1 = max(effectiveCenter + minHalfBand, effectiveCenter * kLodGlobalTuning.octaveRatio);
    return invDistSCurve(distSq, d0, d1);
}

void evalCoherentBlockCoord(
    GeneralQuad gq,
    float3 secOrigin,
    out float3 outBlockCenterCamRel)
{
    let dirHint = getGeneralNormalDirHint(gq);
    let nrm = dirHint < 6u ? buildPlaneBasis(dirHint).normal : float3(0.0, 0.0, 0.0);
    let innerPos = gq.origin + 0.5 * (gq.edgeU + gq.edgeV) - nrm * 0.25;
    let cell = float3(clamp(int3(floor(innerPos)), int3(0, 0, 0), int3(15, 15, 15)));
    outBlockCenterCamRel = secOrigin + cell + float3(0.5, 0.5, 0.5);
}

void stretchAxisEdge(inout float3 originCamRel, inout float3 edge, uint axis, float extraSpan)
{
    if (axis == CHAIN_AXIS_Y)
    {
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

// Computes the chain-start distance squared used by 1D chain LOD so all segments in a strand
// agree on plane-collapse and decimation distances cleanly.
float evalChain1dAnchorDistSq(GeneralQuad gq, StaticGeneralLodSidecar sidecar, float3 baseOriginCamRel)
{
    let rankFromStart = getSidecarChainRank(sidecar);
    let axis = getSidecarChainAxis(sidecar);
    var anchorOffset = 0.5 * (gq.edgeU + gq.edgeV);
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
    let chainStartCamRel = baseOriginCamRel + anchorOffset;
    return dot(chainStartCamRel, chainStartCamRel);
}

// Smooth inverse-distance opacity transition factor [0..1] for translucent -> opaque promotion,
// ramping progressively over [0.35 * solidifyDist, solidifyDist] so fluids and glass do not snap.
public float evalTranslucentSolidifyBlendT(
    GeneralQuad gq,
    uint sidecarLodMeta,
    float3 camRelPos,
    float sectionElevGain,
    uint cutoutLodFlags)
{
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO;
    if ((cutoutLodFlags & requiredFlags) != requiredFlags
        || !hasGeneralLodSidecar(gq)
        || !isSidecarSolidifyPreblendMeta(sidecarLodMeta))
    {
        return 0.0;
    }
    let pid = getSidecarLodProfileIdFromMeta(sidecarLodMeta);
    if (pid == CUTOUT_LOD_PROTECTED)
    {
        return 0.0;
    }
    let profile = getLodProfile(pid);
    let actions = profile.actionAndDist.x;
    if ((actions & (LOD_ACTION_ENABLED | LOD_ACTION_TRANSLUCENT_TO_OPAQUE))
        != (LOD_ACTION_ENABLED | LOD_ACTION_TRANSLUCENT_TO_OPAQUE))
    {
        return 0.0;
    }
    let solidifyDist = float(profile.actionAndDist.z & 0xFFu);
    if (solidifyDist <= 0.0)
    {
        return 0.0;
    }
    let effEnd = solidifyDist * sectionElevGain;
    let effStart = max(1.0, effEnd * 0.35);
    return invDistSCurve(dot(camRelPos, camRelPos), effStart, effEnd);
}

// Orthogonal Primitive 1: X/Y/Z 1D continuous chain decimation + length-preserving stretch,
// strictly gated by CPU pre-baked StaticGeneralLodSidecar.lodMeta[17] (canStretch).
public bool evalChain1dLodStretch(
    LodProfileGpu profile,
    uint slot,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float sectionElevGain,
    float3 originCamRel,
    out float3 outOriginCamRel,
    out float3 outEdgeU,
    out float3 outEdgeV)
{
    outOriginCamRel = originCamRel;
    outEdgeU = gq.edgeU;
    outEdgeV = gq.edgeV;

    if (!isSidecarCanStretch(sidecar) || (getGeneralNormalDirHint(gq) >= 6u && !hasBakedVertexLight(gq)))
    {
        return true;
    }

    let rankFromStart = getSidecarChainRank(sidecar);
    let remaining = getSidecarChainRemaining(sidecar);
    let axis = getSidecarChainAxis(sidecar);
    let strandHash = getSidecarChainStrandHash(sidecar);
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

    var anchorOffset = 0.5 * (gq.edgeU + gq.edgeV);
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

    let c1 = float(profile.actionAndDist.w & 0xFFu);
    let c2 = float((profile.actionAndDist.w >> 8u) & 0xFFu);
    let cFar = float((profile.actionAndDist.w >> 16u) & 0xFFu);
    let dither = float((profile.actionAndDist.z >> 16u) & 0xFFu);
    let chainU01 = cutoutLodHash01((slot << 8u) | (axis << 6u) | strandHash);

    if (cFar > 0.0)
    {
        let farProb = evalLodTransitionProb(distSq, sectionElevGain, cFar, dither);
        if (chainU01 < farProb)
        {
            return false;
        }
    }

    if (rankFromStart == 0u && remaining == 0u)
    {
        return true;
    }

    let lod2Prob = c2 > 0.0 ? evalLodTransitionProb(distSq, sectionElevGain, c2, dither) : 0.0;
    let lod1Prob = c1 > 0.0 ? evalLodTransitionProb(distSq, sectionElevGain, c1, dither) : 0.0;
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

// Shared helper invoked by quad_setup_general and sidecar-aware passes so Visibility-Buffer
// UV reconstruction matches stretched 1D chains bit-for-bit.
public void applyStream1ChainStretchIfNeeded(
    uint lodFlags,
    uint slot,
    float3 secOriginCamRel,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    inout float3 originCamRel,
    inout float3 edgeU,
    inout float3 edgeV)
{
    if (!hasGeneralLodSidecar(gq))
    {
        return;
    }
    let pid = getSidecarLodProfileId(sidecar);
    if (pid == CUTOUT_LOD_PROTECTED || !isSidecarCanStretch(sidecar))
    {
        return;
    }
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((lodFlags & requiredFlags) != requiredFlags)
    {
        return;
    }
    let profile = getLodProfile(pid);
    if ((profile.actionAndDist.x & (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
        != (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
    {
        return;
    }
    let elevGain = evalSectionLodElevGain(secOriginCamRel);
    evalChain1dLodStretch(profile, slot, gq, sidecar, elevGain, originCamRel, originCamRel, edgeU, edgeV);
}

public void applyStream1ChainStretchIfNeeded(
    FrameUniforms frame,
    uint slot,
    float3 secOriginCamRel,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    inout float3 originCamRel,
    inout float3 edgeU,
    inout float3 edgeV)
{
    applyStream1ChainStretchIfNeeded(
        decodeFrameCutoutLodFlags(frame), slot, secOriginCamRel, gq, sidecar, originCamRel, edgeU, edgeV);
}

// Orthogonal Primitive 2: Pre-baked planeRank + facingGroup multi-plane reduction.
bool evalPlaneCollapse(
    StaticGeneralLodSidecar sidecar,
    float3 centerCamRel,
    float distSq,
    float elevGain,
    float stage1Dist,
    float stage2Dist,
    float dither,
    uint collapseMode)
{
    let planeRank = getSidecarPlaneRank(sidecar);
    let coherentHash = getSidecarCoherentHash(sidecar);
    let hash01 = float(coherentHash) * (1.0 / 256.0);
    let altHash01 = cutoutLodHash01(coherentHash ^ (planeRank * 0x9E3779B9u) ^ 0x85EBCA6Bu);

    if (collapseMode == PLANE_COLLAPSE_CROP_GRID)
    {
        if (stage1Dist > 0.0 && (planeRank & 2u) != 0u)
        {
            if (altHash01 < evalLodTransitionProb(distSq, elevGain, stage1Dist, dither))
            {
                return false;
            }
        }
        if (stage2Dist > 0.0)
        {
            let preferX = abs(centerCamRel.x) >= abs(centerCamRel.z);
            let keepBit = preferX ? 0u : 1u;
            if ((planeRank & 1u) != keepBit && hash01 < evalLodTransitionProb(distSq, elevGain, stage2Dist, dither))
            {
                return false;
            }
        }
        return true;
    }

    if (collapseMode == PLANE_COLLAPSE_MULTIPLANE)
    {
        if (planeRank == 0u)
        {
            return true;
        }
        if (stage1Dist > 0.0 && (planeRank & 2u) != 0u
            && altHash01 < evalLodTransitionProb(distSq, elevGain, stage1Dist, dither))
        {
            return false;
        }
        if (stage2Dist > 0.0 && hash01 < evalLodTransitionProb(distSq, elevGain, stage2Dist, dither))
        {
            return false;
        }
        return true;
    }

    // Default PLANE_COLLAPSE_CROSS (2->1): preserves same-plane front/back pairs atomically.
    // Continuous 1D chains align via sidecar.chainMeta strandHash so the whole column collapses
    // onto one consistent plane without per-block checkerboard hashing.
    let collapseHash = isSidecarCanStretch(sidecar) ? getSidecarChainStrandHash(sidecar) : coherentHash;
    let collapseAltHash = cutoutLodHash01(collapseHash ^ (planeRank * 0x9E3779B9u) ^ 0x85EBCA6Bu);
    if (stage1Dist > 0.0 && (planeRank & 1u) != (collapseHash & 1u))
    {
        return collapseAltHash >= evalLodTransitionProb(distSq, elevGain, stage1Dist, dither);
    }
    return true;
}

// Conservative active Stream 1 loop upper bound from survival-sorted prefix bounds in SectionMeta.reserved.xy,
// driven purely by LodRuleCompiler's kLodBucketHardMaxDistSq[4] (zero block semantics).
public uint resolveActiveGeneralQuadCount(
    SectionMeta meta,
    uint lodFlags,
    float3 bmin,
    float3 bmax)
{
    if (!sectionHasStream1Bounds(meta) || meta.generalQuadCount == 0u)
    {
        return meta.generalQuadCount;
    }
    let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
    if ((lodFlags & requiredFlags) != requiredFlags)
    {
        return meta.generalQuadCount;
    }

    let closestToCam = clamp(float3(0.0, 0.0, 0.0), bmin, bmax);
    let secMinDistSq = dot(closestToCam, closestToCam);

    let p0 = meta.reserved.x & 0xFFFFu;
    let p1 = (meta.reserved.x >> 16u) & 0xFFFFu;
    let p2 = meta.reserved.y & 0xFFFFu;
    let p3 = (meta.reserved.y >> 16u) & 0xFFFFu;

    var activeCount = p0;
    if (kLodBucketHardMaxDistSq[0] > 0.0 && secMinDistSq <= kLodBucketHardMaxDistSq[0])
    {
        activeCount = max(activeCount, p1);
    }
    if (kLodBucketHardMaxDistSq[1] > 0.0 && secMinDistSq <= kLodBucketHardMaxDistSq[1])
    {
        activeCount = max(activeCount, p2);
    }
    if (kLodBucketHardMaxDistSq[2] > 0.0 && secMinDistSq <= kLodBucketHardMaxDistSq[2])
    {
        activeCount = max(activeCount, p3);
    }
    if (kLodBucketHardMaxDistSq[3] > 0.0 && secMinDistSq <= kLodBucketHardMaxDistSq[3])
    {
        activeCount = meta.generalQuadCount;
    }
    return min(activeCount, meta.generalQuadCount);
}

public uint resolveActiveGeneralQuadCount(
    SectionMeta meta,
    FrameUniforms frame,
    float3 bmin,
    float3 bmax)
{
    return resolveActiveGeneralQuadCount(meta, decodeFrameCutoutLodFlags(frame), bmin, bmax);
}

// Pre-clip Micro-LOD evaluation: !hasGeneralLodSidecar(gq) or pid == 0u short-circuits cleanly.
public bool evalLodProfilePreClip(
    uint lodFlags,
    uint slot,
    uint primId,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float3 secOrigin,
    float sectionElevGain,
    inout float3 quadOriginCamRel,
    inout float3 quadEdgeU,
    inout float3 quadEdgeV,
    out CutoutLodEvalCtx ctx)
{
    ctx.hasCenterMetrics = false;
    ctx.centerCamRel = float3(0.0, 0.0, 0.0);
    ctx.distSq = 0.0;

    if (!hasGeneralLodSidecar(gq))
    {
        return true;
    }
    let pid = getSidecarLodProfileId(sidecar);
    if (pid == CUTOUT_LOD_PROTECTED)
    {
        return true;
    }
    let profile = getLodProfile(pid);
    let actions = profile.actionAndDist.x;
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) == 0u
        || (actions & LOD_ACTION_ENABLED) == 0u
        || (lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) == 0u)
    {
        return true;
    }

    let isChainStretchQuad = (actions & LOD_ACTION_CHAIN_STRETCH) != 0u && isSidecarCanStretch(sidecar);
    let chainAnchorDistSq = isChainStretchQuad
        ? evalChain1dAnchorDistSq(gq, sidecar, quadOriginCamRel)
        : 0.0;
    if (isChainStretchQuad
        && !evalChain1dLodStretch(profile, slot, gq, sidecar, sectionElevGain, quadOriginCamRel,
            quadOriginCamRel, quadEdgeU, quadEdgeV))
    {
        return false;
    }

    let s1 = float(profile.actionAndDist.y & 0xFFu);
    let s2 = float((profile.actionAndDist.y >> 8u) & 0xFFu);
    let farDist = float((profile.actionAndDist.y >> 24u) & 0xFFu);
    let dither = float((profile.actionAndDist.z >> 16u) & 0xFFu);

    if ((actions & LOD_ACTION_SHELL_CULL) != 0u && s1 > 0.0)
    {
        evalCoherentBlockCoord(gq, secOrigin, ctx.centerCamRel);
        ctx.distSq = dot(ctx.centerCamRel, ctx.centerCamRel);
        ctx.hasCenterMetrics = true;
        let eff = s1 * sectionElevGain;
        if (ctx.distSq > (eff * eff))
        {
            return false;
        }
    }

    if ((actions & (LOD_ACTION_PLANE_COLLAPSE | LOD_ACTION_FAR_CULL)) != 0u)
    {
        let quadCenter = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
        let quadDistSq = isChainStretchQuad ? chainAnchorDistSq : dot(quadCenter, quadCenter);

        // Continuous stretchable chains evaluate whole-strand culling inside evalChain1dLodStretch;
        // never apply per-cell hash far culling on them.
        if (!isChainStretchQuad && (actions & LOD_ACTION_FAR_CULL) != 0u && farDist > 0.0)
        {
            let farProb = evalLodTransitionProb(quadDistSq, sectionElevGain, farDist, dither);
            let farHash01 = cutoutLodHash01(getSidecarCoherentHash(sidecar) ^ 0x517CC1B7u);
            if (farHash01 < farProb)
            {
                return false;
            }
        }

        if ((actions & LOD_ACTION_PLANE_COLLAPSE) != 0u
            && !evalPlaneCollapse(sidecar, quadCenter, quadDistSq, sectionElevGain, s1, s2, dither,
                profile.extraParams.x))
        {
            return false;
        }
    }

    return true;
}

public bool evalLodProfilePreClip(
    FrameUniforms frame,
    uint slot,
    uint primId,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float3 secOrigin,
    float sectionElevGain,
    inout float3 quadOriginCamRel,
    inout float3 quadEdgeU,
    inout float3 quadEdgeV,
    out CutoutLodEvalCtx ctx)
{
    return evalLodProfilePreClip(
        decodeFrameCutoutLodFlags(frame), slot, primId, gq, sidecar, secOrigin, sectionElevGain,
        quadOriginCamRel, quadEdgeU, quadEdgeV, ctx);
}

// Post-clip Micro-LOD evaluation: sub-pixel cull & Cutout/Translucent -> Opaque solidification.
public bool evalLodProfilePostClip(
    uint lodFlags,
    uint slot,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float3 secOrigin,
    float sectionElevGain,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout uint rasterFlags)
{
    if (!hasGeneralLodSidecar(gq))
    {
        return true;
    }
    let pid = getSidecarLodProfileId(sidecar);
    if (pid == CUTOUT_LOD_PROTECTED)
    {
        return true;
    }
    let profile = getLodProfile(pid);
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
            var center = ctx.centerCamRel;
            var distSq = ctx.distSq;
            if (!ctx.hasCenterMetrics)
            {
                evalCoherentBlockCoord(gq, secOrigin, center);
                distSq = dot(center, center);
            }
            let eff = solidifyDist * sectionElevGain;
            promote = distSq > (eff * eff);
        }
        if (promote)
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rasterFlags & ~0x3u);
        }
    }
    return true;
}

public bool evalLodProfilePostClip(
    uint lodFlags,
    uint slot,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float3 secOrigin,
    float sectionElevGain,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout RasterQuad rq)
{
    return evalLodProfilePostClip(
        lodFlags, slot, gq, sidecar, secOrigin, sectionElevGain,
        ctx, pixelArea, effectiveLayer, rq.rasterFlags);
}

public bool evalLodProfilePostClip(
    FrameUniforms frame,
    uint slot,
    GeneralQuad gq,
    StaticGeneralLodSidecar sidecar,
    float3 secOrigin,
    float sectionElevGain,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout RasterQuad rq)
{
    return evalLodProfilePostClip(
        decodeFrameCutoutLodFlags(frame), slot, gq, sidecar, secOrigin, sectionElevGain,
        ctx, pixelArea, effectiveLayer, rq);
}
