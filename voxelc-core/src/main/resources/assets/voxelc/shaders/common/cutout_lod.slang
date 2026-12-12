module cutout_lod;

import common.v2_types;
import common.quad_math;
__exported import common.chain_lod;

// Sidecar-free BSK-on-80B Stream-1 optical survival cutoff helper driven by
// SectionMeta.reserved.x = alwaysCount[15:0] | (maxFiniteKey[7:0] << 16).

// Section-level early truncation in gtid == 0: skips all finite-dSurv tail quads when the
// closest corner of the section already exceeds decodeBskSurvivalMeters(maxFiniteKey).
public uint resolveBskActiveQuadCount(
    SectionMeta meta,
    uint lodFlags,
    float secMinDistEff)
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
    let alwaysCount = meta.reserved.x & 0xFFFFu;
    let maxFiniteKey = (meta.reserved.x >> 16u) & 0xFFu;
    if (maxFiniteKey == 0u || secMinDistEff > decodeBskSurvivalMeters(maxFiniteKey))
    {
        return min(alwaysCount, meta.generalQuadCount);
    }
    return meta.generalQuadCount;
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
