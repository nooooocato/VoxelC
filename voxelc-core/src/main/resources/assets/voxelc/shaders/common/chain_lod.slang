module chain_lod;

import common.v2_types;
import common.quad_math;

// Shared BSK-on-80B optical curves and camera-invariant quad-center XZ deterministic hashes.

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

// Coherent 1x1x1 block coordinate inside a 16^3 section so all 6 faces of one block share
// identical distance and hash during culling, solidification, and zoom restoration.
[ForceInline]
public int3 evalCoherentBlockCell(float3 localOrigin, float3 edgeU, float3 edgeV, uint dirHint)
{
    let nrm = dirHint < 6u ? buildPlaneBasis(dirHint).normal : float3(0.0, 0.0, 0.0);
    let innerPos = localOrigin + 0.5 * (edgeU + edgeV) - nrm * 0.25;
    return clamp(int3(floor(innerPos)), int3(0, 0, 0), int3(15, 15, 15));
}

// 3D section+block coherent hash eliminating vertical-column striping across Y levels.
[ForceInline]
public float quadBlockHash01(uint slot, int3 cell)
{
    let key = (slot * 73856093u)
        ^ (uint(cell.x) * 19349663u)
        ^ (uint(cell.y) * 83492791u)
        ^ (uint(cell.z) * 0x9E3779B1u);
    return cutoutLodHash01(key);
}

// Camera-invariant quad-center XZ hash shared across vertical vine columns and tall flora.
[ForceInline]
public float quadCenterXzHash01(float3 localOrigin, float3 edgeU, float3 edgeV)
{
    let centerXZ = localOrigin.xz + 0.5 * (edgeU.xz + edgeV.xz);
    let qx = uint(int(floor(centerXZ.x * 2.0)));
    let qz = uint(int(floor(centerXZ.y * 2.0)));
    return cutoutLodHash01((qx * 73856093u) ^ (qz * 19349663u));
}

// Clamps Band-1 optical curve endpoint strictly inside 0.85 * R_live so Band-1 converges to LOD 1 across RD = 2..32.
[ForceInline]
public float evalBand1ClampedEnd(float profileDist, float lodFocalGain, float liveRadiusBlocks)
{
    let gain = max(lodFocalGain, 1.0e-2);
    let rClamp = 0.85 * max(liveRadiusBlocks, 1.0);
    return min(profileDist * gain, rClamp);
}

// Dual-ramp Band-1 Bayer 4x4 cutout holeFill4 [0..15] for volumetric Shell-0 foliage only:
//   1. Focal-scaled optical ramp (d_eff = dist / lodFocalGain over [d0..min(solidifyFarM, 0.85 * R_live)])
//      snapping canopies inside < 0.72 * R_live back to crisp cutout (holeFill4 == 0) under Spyglass zoom.
//   2. Unscaled frontier ramp over [0.72 * R_live .. 0.85 * R_live] strictly before Shell-1 cull (0.88 * R_live)
//      per K3b so Spyglass zoom near the LOD 0/1 boundary never exposes hollow trees.
public uint evalBand1HoleFill4(
    float distSq,
    float lodFocalGain,
    float liveRadiusBlocks,
    float solidifyFarMeters = 84.0)
{
    let gain = max(lodFocalGain, 1.0e-2);
    let rLive = max(liveRadiusBlocks, 1.0);
    let rClamp = 0.85 * rLive;
    let dEffSq = distSq * rcp(gain * gain);
    let d1 = min(max(solidifyFarMeters, 16.0), rClamp);
    let d0 = min(40.0, 0.45 * d1);
    let opticalT = (d1 <= d0 + 0.01)
        ? (dEffSq >= d1 * d1 ? 1.0 : 0.0)
        : invDistSCurve(dEffSq, d0, d1);
    // K3b normal-FOV frontier ramp over [0.72 * R_live .. 0.85 * R_live] converges Shell-0 before Shell-1 cull (0.88 * R_live);
    // under active Spyglass/optical zoom (gain > 1.5), release the unscaled clamp alongside Shell-1 so distant LOD 0 canopies
    // restore crisp cutout detail smoothly instead of staying solidified.
    let frontierT = (gain > 1.5) ? 0.0 : invDistSCurve(distSq, 0.72 * rLive, rClamp);
    let t = max(opticalT, frontierT);
    return min(uint(t * 15.0 + 0.5), 15u);
}

// Clamped Band-1 optical detail attenuation factor in [0, 1] for wind / POM Shader Packs.
// Strictly 0.0 for baked LOD >= 1 sections so Stage-3 vertex wind never tears LOD 0/1 seams.
public float evalLiveDetailFactor(
    float dist,
    float lodFocalGain,
    float liveRadiusBlocks,
    float fadeEndMeters = 96.0,
    uint sectionLod = 0u)
{
    if (sectionLod > 0u)
    {
        return 0.0;
    }
    let d1 = evalBand1ClampedEnd(max(fadeEndMeters, 2.0), lodFocalGain, liveRadiusBlocks);
    let d0 = min(0.55 * d1, d1 - 1.0);
    return 1.0 - smootherstep01((dist - d0) * rcp(max(d1 - d0, 1.0)));
}
