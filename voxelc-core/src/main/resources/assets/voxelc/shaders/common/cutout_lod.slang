module cutout_lod;

import common.v2_types;
import common.quad_math;
import common.lod_profile_table;
__exported import common.chain_lod;

// Sidecar-free U2b Stream-1 optical survival cutoff helper driven by SectionMeta.reserved.xy
// bucket prefix bounds [p0..p3] and kLodBucketHardMaxDistSq[4].

// Conservative active Stream 1 loop upper bound from survival-sorted prefix bounds in SectionMeta.reserved.xy
// clamped to <= 0.85 * R_live across RD = 2..32 with instant Spyglass focal restoration inside [0..0.85 * R_live].
public uint resolveActiveGeneralQuadCount(
    SectionMeta meta,
    uint lodFlags,
    float3 bmin,
    float3 bmax,
    float lodFocalGain = 1.0,
    float liveRadiusBlocks = 2048.0)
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

    let p0 = meta.reserved.x & 0xFFFFu;
    let closestToCam = clamp(float3(0.0, 0.0, 0.0), bmin, bmax);
    let rawDistSq = dot(closestToCam, closestToCam);
    let rClamp = 0.85 * max(liveRadiusBlocks, 1.0);
    if (rawDistSq > rClamp * rClamp)
    {
        return min(p0, meta.generalQuadCount);
    }

    let safeGain = max(lodFocalGain, 1e-2);
    let secMinDistSq = rawDistSq * rcp(safeGain * safeGain);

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

// A2 thin filament culling (< 0.35 px) with STRUCTURAL_LATTICE and emissive (light >= 4) protection.
public bool shouldCullSubpixelFilament(GeneralQuad gq, float twiceScreenArea)
{
    if (isGeneralEmissiveProtect(gq) || isGeneralStructuralLattice(gq))
    {
        return false;
    }
    if (getGeneralRenderLayer(gq) == RENDER_LAYER_TRANSLUCENT)
    {
        return false;
    }
    return (abs(twiceScreenArea) * 0.5) < 0.35;
}
