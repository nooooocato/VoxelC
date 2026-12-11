module chain_lod;

import common.v2_types;
import common.quad_math;
import common.lod_profile_table;

// Shared Micro-LOD perceptual curves, deterministic hashes, and section elevation gain.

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
