module cutout_lod;

import common.v2_types;
import common.quad_math;
import common.lod_profile_table;
__exported import common.chain_lod;

// Zero-block-semantics Micro-LOD V3 GPU kernel.
// All profile tables (kLodProfiles[16]), global transition curves (kLodGlobalTuning), and
// SectionMeta survival bounds (kLodBucketHardMaxDistSq[4]) are compile-time constants
// injected via common/lod_profile_table.slang (VirtualShaderOverlay).

public struct CutoutLodEvalCtx
{
    public bool hasCenterMetrics;
    public float distSq;
    public uint2 chainSpan;
};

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

// Orthogonal Primitive 2: Pre-baked planeRank + view-aware multi-plane reduction.
bool evalPlaneCollapse(
    StaticGeneralLodSidecar sidecar,
    float3 centerCamRel,
    float3 quadEdgeU,
    float3 quadEdgeV,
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
        let rawN = cross(quadEdgeU, quadEdgeV);
        let nLenSq = dot(rawN, rawN);
        let toCam = -centerCamRel * rsqrt(max(distSq, 1e-6));
        let n = nLenSq > 1e-12 ? (rawN * rsqrt(nLenSq)) : float3(0.0, 1.0, 0.0);
        let facing = dot(n, toCam);
        let isXDom = abs(n.x) >= abs(n.z);
        let horizAlign = isXDom ? (n.x * toCam.x) : (n.z * toCam.z);
        let preferX = abs(toCam.x) >= abs(toCam.z);
        let isCeiling = abs(n.y) > max(abs(n.x), abs(n.z));
        let isPrimary = isCeiling
            ? (horizAlign >= 0.0)
            : (isXDom == preferX && horizAlign >= 0.0);
        if (isPrimary)
        {
            return true;
        }
        if (stage1Dist > 0.0 && (horizAlign <= 0.0 || facing < 0.25)
            && altHash01 < evalLodTransitionProb(distSq, elevGain, stage1Dist, dither))
        {
            return false;
        }
        if (stage2Dist > 0.0
            && hash01 < evalLodTransitionProb(distSq, elevGain, stage2Dist, dither))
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
    float3 bmax,
    float lodFocalGain = 1.0)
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
    let safeGain = max(lodFocalGain, 1e-2);
    let secMinDistSq = dot(closestToCam, closestToCam) * rcp(safeGain * safeGain);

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
    ctx.distSq = 0.0;
    ctx.chainSpan = uint2(1u, 1u);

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
        || (actions & LOD_ACTION_ENABLED) == 0u)
    {
        return true;
    }

    let s1 = float(profile.actionAndDist.y & 0xFFu);
    let solidifyDist = float(profile.actionAndDist.z & 0xFFu);
    let needsCoherentDist =
        ((actions & LOD_ACTION_SHELL_CULL) != 0u && s1 > 0.0)
        || ((actions & (LOD_ACTION_SOLIDIFY_OPAQUE | LOD_ACTION_TRANSLUCENT_TO_OPAQUE)) != 0u && solidifyDist > 0.0);
    if (needsCoherentDist)
    {
        float3 blockCenter;
        evalCoherentBlockCoord(gq, secOrigin, blockCenter);
        ctx.distSq = dot(blockCenter, blockCenter);
        ctx.hasCenterMetrics = true;
    }

    if ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) == 0u)
    {
        return true;
    }

    let isChainStretchQuad = (actions & LOD_ACTION_CHAIN_STRETCH) != 0u && isSidecarCanStretch(sidecar);
    let chainAnchorDistSq = isChainStretchQuad
        ? evalChain1dAnchorDistSq(gq, sidecar, quadOriginCamRel)
        : 0.0;
    if (isChainStretchQuad
        && !evalChain1dLodStretch(profile, slot, gq, sidecar, sectionElevGain, quadOriginCamRel,
            quadOriginCamRel, quadEdgeU, quadEdgeV, ctx.chainSpan))
    {
        return false;
    }

    let s2 = float((profile.actionAndDist.y >> 8u) & 0xFFu);
    let farDist = float((profile.actionAndDist.y >> 24u) & 0xFFu);
    let dither = float((profile.actionAndDist.z >> 16u) & 0xFFu);

    if ((actions & LOD_ACTION_SHELL_CULL) != 0u && s1 > 0.0)
    {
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
            && !evalPlaneCollapse(sidecar, quadCenter, quadEdgeU, quadEdgeV,
                quadDistSq, sectionElevGain, s1, s2, dither, profile.extraParams.x))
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

// Post-clip Micro-LOD evaluation (register-lean overload: uses precomputed ctx.distSq so
// gq.origin/edgeU/edgeV can die before near-plane clipping & homography setup).
public bool evalLodProfilePostClip(
    uint lodFlags,
    bool hasSidecar,
    StaticGeneralLodSidecar sidecar,
    float sectionElevGain,
    CutoutLodEvalCtx ctx,
    uint pixelArea,
    inout uint effectiveLayer,
    inout uint rasterFlags)
{
    if (!hasSidecar)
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
    if (canPromoteCutout)
    {
        let gSpan = getSidecarGreedySpan(sidecar);
        let perCellArea = float(pixelArea) * rcp(float(max(gSpan.x * gSpan.y, 1u)));
        var holeFillT = subpixelMaxPx > 0u
            ? saturate((4.0 * float(subpixelMaxPx) - perCellArea) * rcp(max(3.0 * float(subpixelMaxPx), 1.0)))
            : 0.0;
        if (solidifyDist > 0.0 && ctx.hasCenterMetrics)
        {
            let eff = solidifyDist * sectionElevGain;
            let dist = sqrt(max(ctx.distSq, 0.0));
            holeFillT = max(holeFillT, smoothstep(eff * 0.45, eff, dist));
        }
        let holeFill4 = uint(clamp(round(holeFillT * 15.0), 0.0, 15.0));
        if (holeFill4 >= 15u)
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rasterFlags & ~0x3u);
        }
        else if (holeFill4 > 0u)
        {
            rasterFlags = (rasterFlags & ~(0xFu << 27u)) | (holeFill4 << 27u);
        }
    }
    else if (canPromoteTranslucent)
    {
        let gSpan = getSidecarGreedySpan(sidecar);
        let perCellArea = float(pixelArea) * rcp(float(max(gSpan.x * gSpan.y, 1u)));
        var promote = subpixelMaxPx > 0u && perCellArea <= float(subpixelMaxPx);
        if (!promote && solidifyDist > 0.0 && ctx.hasCenterMetrics)
        {
            let eff = solidifyDist * sectionElevGain;
            promote = ctx.distSq > (eff * eff);
        }
        if (promote)
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (rasterFlags & ~0x3u);
        }
    }
    return true;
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
    var resolvedCtx = ctx;
    if (!resolvedCtx.hasCenterMetrics && hasGeneralLodSidecar(gq))
    {
        float3 blockCenter;
        evalCoherentBlockCoord(gq, secOrigin, blockCenter);
        resolvedCtx.distSq = dot(blockCenter, blockCenter);
        resolvedCtx.hasCenterMetrics = true;
    }
    return evalLodProfilePostClip(
        lodFlags, hasGeneralLodSidecar(gq), sidecar, sectionElevGain,
        resolvedCtx, pixelArea, effectiveLayer, rasterFlags);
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
