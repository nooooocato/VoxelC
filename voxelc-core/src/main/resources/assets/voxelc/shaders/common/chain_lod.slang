module chain_lod;

import common.v2_types;
import common.quad_math;
import common.lod_profile_table;

// Shared Micro-LOD perceptual curves, deterministic hashes, section elevation gain,
// and X/Y/Z 1D continuous chain stride-stretch decimation (Orthogonal Primitive 1).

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

public float evalLodTransitionProb(float distSq, float elevGain, float centerDist, float minHalfBand)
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
public float evalChain1dAnchorDistSq(GeneralQuad gq, StaticGeneralLodSidecar sidecar, float3 baseOriginCamRel)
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
    out float3 outEdgeV,
    out uint2 outChainSpan)
{
    outOriginCamRel = originCamRel;
    outEdgeU = gq.edgeU;
    outEdgeV = gq.edgeV;
    outChainSpan = uint2(1u, 1u);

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

    let distSq = evalChain1dAnchorDistSq(gq, sidecar, originCamRel);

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
        outChainSpan = uint2(1u, span);
    }
    else
    {
        stretchAxisEdge(outOriginCamRel, outEdgeU, axis, extraSpan);
        outChainSpan = uint2(span, 1u);
    }
    return true;
}
