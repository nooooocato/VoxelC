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

// Clamps Band-1 optical curve endpoint strictly inside 0.85 * R_live so M3 converges to LOD 1 across RD = 2..32.
[ForceInline]
public float evalBand1ClampedEnd(float profileDist, float lodFocalGain, float liveRadiusBlocks)
{
    let gain = max(lodFocalGain, 1.0e-2);
    let rClamp = 0.85 * max(liveRadiusBlocks, 1.0);
    return min(profileDist * gain, rClamp);
}

// Clamped Band-1 Bayer 4x4 cutout holeFill4 [0..15] for volumetric Shell-0 foliage only.
// Evaluates focal-scaled d_eff = dist / lodFocalGain against the <= 0.85 * R_live curve so
// Spyglass zoom snaps distant canopies back to sharp M0 (holeFill4 == 0).
public uint evalBand1HoleFill4(float distSq, float lodFocalGain, float liveRadiusBlocks)
{
    let gain = max(lodFocalGain, 1.0e-2);
    let dEffSq = distSq * rcp(gain * gain);
    let rClamp = 0.85 * max(liveRadiusBlocks, 1.0);
    let d1 = min(kLodGlobalTuning.foliageHoleBlurFarDist, rClamp);
    let d0 = min(kLodGlobalTuning.foliageHoleBlurNearDist, 0.55 * rClamp);
    if (d1 <= d0 + 0.01)
    {
        return dEffSq >= d1 * d1 ? 15u : 0u;
    }
    let t = invDistSCurve(dEffSq, d0, d1);
    return min(uint(t * 15.0 + 0.5), 15u);
}

// Clamped Band-1 optical detail attenuation factor in [0, 1] for wind / POM Shader Packs.
public float evalLiveDetailFactor(
    float dist,
    float lodFocalGain,
    float liveRadiusBlocks,
    float fadeEndMeters = 96.0)
{
    let d1 = evalBand1ClampedEnd(max(fadeEndMeters, 2.0), lodFocalGain, liveRadiusBlocks);
    let d0 = min(0.55 * d1, d1 - 1.0);
    return 1.0 - smootherstep01((dist - d0) * rcp(max(d1 - d0, 1.0)));
}
