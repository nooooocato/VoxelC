module material_eval;

import common.v2_types;

// Material UV evaluation, D4 symmetry transforms, 16x16 CutoutAlphaMask testing,
// variant hashing, and DynamicAnimFrame UV interpolation (Spec 2.6, 4.2, 6.1).

public static const uint CUTOUT_MASK_EMPTY = 0u;
public static const uint CUTOUT_MASK_OPAQUE = 1u;
public static const uint CUTOUT_MASK_INDETERMINATE = 2u;

// Canonicalizes D4 transform bitfield: [1:0] rot90 (0..3), [2] flipU, [3] flipV.
public uint canonicalizeUvTransform(uint rawTransform)
{
    var rot = rawTransform & 0x3u;
    var flipU = (rawTransform >> 2u) & 0x1u;
    var flipV = (rawTransform >> 3u) & 0x1u;
    // flipU + flipV == 180-degree rotation.
    if (flipU != 0u && flipV != 0u)
    {
        rot = (rot + 2u) & 0x3u;
        flipU = 0u;
        flipV = 0u;
    }
    return rot | (flipU << 2u) | (flipV << 3u);
}

// Applies D4 transform (flipU, flipV, rot90) to tile-local UV [0, 1]^2 and its screen-space Jacobian.
public void applyD4UvAndDerivs(
    float2 st,
    float2 dstDx,
    float2 dstDy,
    uint uvTransform,
    out float2 outUv,
    out float2 outDuvDx,
    out float2 outDuvDy)
{
    let canon = canonicalizeUvTransform(uvTransform);
    let rot = canon & 0x3u;
    let flipU = ((canon >> 2u) & 0x1u) != 0u;
    let flipV = ((canon >> 3u) & 0x1u) != 0u;

    var p = st;
    var dx = dstDx;
    var dy = dstDy;

    if (flipU)
    {
        p.x = 1.0 - p.x;
        dx.x = -dx.x;
        dy.x = -dy.x;
    }
    if (flipV)
    {
        p.y = 1.0 - p.y;
        dx.y = -dx.y;
        dy.y = -dy.y;
    }

    switch (rot)
    {
        case 1u: // 90 deg CW: (x, y) -> (1 - y, x)
            outUv = float2(1.0 - p.y, p.x);
            outDuvDx = float2(-dx.y, dx.x);
            outDuvDy = float2(-dy.y, dy.x);
            break;
        case 2u: // 180 deg: (x, y) -> (1 - x, 1 - y)
            outUv = float2(1.0 - p.x, 1.0 - p.y);
            outDuvDx = float2(-dx.x, -dx.y);
            outDuvDy = float2(-dy.x, -dy.y);
            break;
        case 3u: // 270 deg CW: (x, y) -> (y, 1 - x)
            outUv = float2(p.y, 1.0 - p.x);
            outDuvDx = float2(dx.y, -dx.x);
            outDuvDy = float2(dy.y, -dy.x);
            break;
        default:
            outUv = p;
            outDuvDx = dx;
            outDuvDy = dy;
            break;
    }
}

public void evalAffineUvAndDerivs(
    float2 uvOrigin,
    float2 uvAxisU,
    float2 uvAxisV,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    out float2 outTexUv,
    out float2 outDtexDx,
    out float2 outDtexDy,
    bool capAniso = true)
{
    outTexUv = uvOrigin + uvAxisU * uv.x + uvAxisV * uv.y;
    outDtexDx = uvAxisU * duvDx.x + uvAxisV * duvDx.y;
    outDtexDy = uvAxisU * duvDy.x + uvAxisV * duvDy.y;
    // Cap extreme grazing-angle derivative anisotropy on unstretched floor quads (e.g. rails/redstone)
    // without distorting stretched 1D vertical chains.
    if (capAniso)
    {
        let lenXSq = dot(outDtexDx, outDtexDx);
        let lenYSq = dot(outDtexDy, outDtexDy);
        let maxAnisoSq = 2.25;
        if (lenXSq > lenYSq * maxAnisoSq && lenYSq > 1e-16)
        {
            outDtexDx *= sqrt((lenYSq * maxAnisoSq) / lenXSq);
        }
        else if (lenYSq > lenXSq * maxAnisoSq && lenXSq > 1e-16)
        {
            outDtexDy *= sqrt((lenXSq * maxAnisoSq) / lenYSq);
        }
    }
}

// Returns true when screen-space UV derivatives stay within Mip 0 (< 1 texel of a 16x16 sprite per pixel),
// allowing the 16x16 CutoutAlphaMask bitmask to bypass texture fetches without breaking mipmap alpha averaging.
public bool isCutoutMaskMip0(float2 duvDx, float2 duvDy)
{
    return max(dot(duvDx, duvDx), dot(duvDy, duvDy)) < (1.0 / 256.0);
}

// Conservative 16x16 CutoutAlphaMask bit-test (Spec 2.6 & 4.4).
// maskId is 1-based (0 = no mask -> CUTOUT_MASK_INDETERMINATE).
public uint testCutoutAlphaMask(
    StructuredBuffer<CutoutAlphaMask> masks,
    uint maskId,
    float2 spriteLocalUv)
{
    if (maskId == 0u)
    {
        return CUTOUT_MASK_INDETERMINATE;
    }
    let tx = uint(clamp(floor(frac(spriteLocalUv.x) * 16.0), 0.0, 15.0));
    let ty = uint(clamp(floor(frac(spriteLocalUv.y) * 16.0), 0.0, 15.0));
    let bitIdx = (ty << 4u) | tx;
    let wordIdx = bitIdx >> 5u;
    let bitMask = 1u << (bitIdx & 31u);

    let mask = masks[maskId - 1u];
    if ((mask.emptyBits[wordIdx] & bitMask) != 0u)
    {
        return CUTOUT_MASK_EMPTY;
    }
    if ((mask.opaqueBits[wordIdx] & bitMask) != 0u)
    {
        return CUTOUT_MASK_OPAQUE;
    }
    return CUTOUT_MASK_INDETERMINATE;
}

public uint worldVoxelHash(int3 worldVoxel)
{
    int64_t i = int64_t(worldVoxel.x * 3129871)
              ^ (int64_t(worldVoxel.z) * 116129781LL)
              ^ int64_t(worldVoxel.y);
    i = i * i * 42317861LL + i * 11LL;
    uint64_t seed = (uint64_t(i >> 16) ^ 25214903917ULL) & 0xFFFFFFFFFFFFULL;
    uint64_t nextSeed = (seed * 25214903917ULL + 11ULL) & 0xFFFFFFFFFFFFULL;
    return uint(nextSeed >> 17);
}

public uint selectVariantIndex(uint variantOffset, uint variantCount, int3 worldVoxel)
{
    if (variantCount <= 1u)
    {
        return variantOffset;
    }
    let h = worldVoxelHash(worldVoxel);
    if ((variantCount & (variantCount - 1u)) == 0u)
    {
        return variantOffset + uint((uint64_t(variantCount) * uint64_t(h)) >> 31);
    }
    return variantOffset + (h % variantCount);
}

public void evalAnimFrameUvs(
    DynamicAnimFrame anim,
    float2 localUv,
    out float2 uvA,
    out float2 uvB,
    out float blend)
{
    let wrapped = frac(localUv);
    uvA = anim.uvOffsetA + wrapped * anim.uvSize;
    uvB = anim.uvOffsetB + wrapped * anim.uvSize;
    blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
}

// Unified minimal Tier A (Sampler2DArray + zero-copy layer interpolation) / Tier B (Sampler2D)
// color sampling helpers. Branching stays strictly inside these helpers to avoid double-inlining
// heavy shading routines across compute passes.
public float4 sampleTieredColorGrad(
    uint texHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv,
    float2 localDx,
    float2 localDy,
    float2 atlasUv,
    float2 atlasDx,
    float2 atlasDy)
{
    if (isTierBHandle(texHandle))
    {
        let slot = getTierBBindlessSlot(texHandle);
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            float2 uvA;
            float2 uvB;
            float blend;
            evalAnimFrameUvs(anim, localUv, uvA, uvB, blend);
            let dA = localDx * anim.uvSize;
            let dB = localDy * anim.uvSize;
            var cA = slot == 0u
                ? blockAtlas.SampleGrad(uvA, dA, dB)
                : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uvA, dA, dB);
            if (blend > 0.001)
            {
                let cB = slot == 0u
                    ? blockAtlas.SampleGrad(uvB, dA, dB)
                    : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uvB, dA, dB);
                cA = lerp(cA, cB, blend);
            }
            return cA;
        }
        if (slot == 0u)
        {
            return blockAtlas.SampleGrad(atlasUv, atlasDx, atlasDy);
        }
        return g_Textures[NonUniformResourceIndex(slot)].SampleGrad(atlasUv, atlasDx, atlasDy);
    }

    let poolId = getTierAPoolId(texHandle);
    let baseLayer = getTierABaseLayer(texHandle);
    if (animSlot != 0u)
    {
        let anim = animFrames[animSlot - 1u];
        if (isAnimLayerMode(anim))
        {
            let layerA = float(baseLayer + getAnimLayerOffsetA(anim));
            var cA = g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(
                float3(localUv, layerA), localDx, localDy);
            let blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
            if (blend > 0.001)
            {
                let layerB = float(baseLayer + getAnimLayerOffsetB(anim));
                let cB = g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(
                    float3(localUv, layerB), localDx, localDy);
                cA = lerp(cA, cB, blend);
            }
            return cA;
        }
    }
    return g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(
        float3(localUv, float(baseLayer)), localDx, localDy);
}

public float4 sampleTieredColorLevel(
    uint texHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv,
    float2 atlasUv,
    float level)
{
    if (isTierBHandle(texHandle))
    {
        let slot = getTierBBindlessSlot(texHandle);
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            float2 uvA;
            float2 uvB;
            float blend;
            evalAnimFrameUvs(anim, localUv, uvA, uvB, blend);
            var cA = slot == 0u
                ? blockAtlas.SampleLevel(uvA, level)
                : g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uvA, level);
            if (blend > 0.001)
            {
                let cB = slot == 0u
                    ? blockAtlas.SampleLevel(uvB, level)
                    : g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uvB, level);
                cA = lerp(cA, cB, blend);
            }
            return cA;
        }
        if (slot == 0u)
        {
            return blockAtlas.SampleLevel(atlasUv, level);
        }
        return g_Textures[NonUniformResourceIndex(slot)].SampleLevel(atlasUv, level);
    }

    let poolId = getTierAPoolId(texHandle);
    let baseLayer = getTierABaseLayer(texHandle);
    if (animSlot != 0u)
    {
        let anim = animFrames[animSlot - 1u];
        if (isAnimLayerMode(anim))
        {
            let layerA = float(baseLayer + getAnimLayerOffsetA(anim));
            var cA = g_ColorArrays[NonUniformResourceIndex(poolId)].SampleLevel(
                float3(localUv, layerA), level);
            let blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
            if (blend > 0.001)
            {
                let layerB = float(baseLayer + getAnimLayerOffsetB(anim));
                let cB = g_ColorArrays[NonUniformResourceIndex(poolId)].SampleLevel(
                    float3(localUv, layerB), level);
                cA = lerp(cA, cB, blend);
            }
            return cA;
        }
    }
    return g_ColorArrays[NonUniformResourceIndex(poolId)].SampleLevel(
        float3(localUv, float(baseLayer)), level);
}

public float sampleTieredAlphaGrad(
    uint alphaTexHandle,
    uint colorTexHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float> g_AlphaArrays[],
    float2 localUv,
    float2 localDx,
    float2 localDy,
    float2 atlasUv,
    float2 atlasDx,
    float2 atlasDy)
{
    if (alphaTexHandle != ALPHA_HANDLE_NONE && !isTierBHandle(alphaTexHandle))
    {
        let poolId = getTierAPoolId(alphaTexHandle);
        let baseLayer = getTierABaseLayer(alphaTexHandle);
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            if (isAnimLayerMode(anim))
            {
                let layerA = float(baseLayer + getAnimLayerOffsetA(anim));
                var aA = g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleGrad(
                    float3(localUv, layerA), localDx, localDy);
                let blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
                if (blend > 0.001)
                {
                    let layerB = float(baseLayer + getAnimLayerOffsetB(anim));
                    let aB = g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleGrad(
                        float3(localUv, layerB), localDx, localDy);
                    aA = lerp(aA, aB, blend);
                }
                return aA;
            }
        }
        return g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleGrad(
            float3(localUv, float(baseLayer)), localDx, localDy);
    }

    let handle = alphaTexHandle != ALPHA_HANDLE_NONE ? alphaTexHandle : colorTexHandle;
    let slot = isTierBHandle(handle) ? getTierBBindlessSlot(handle) : 0u;
    if (slot == 0u)
    {
        return blockAtlas.SampleGrad(atlasUv, atlasDx, atlasDy).a;
    }
    return g_Textures[NonUniformResourceIndex(slot)].SampleGrad(atlasUv, atlasDx, atlasDy).a;
}

public float sampleTieredAlphaLevel(
    uint alphaTexHandle,
    uint colorTexHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float> g_AlphaArrays[],
    float2 localUv,
    float2 atlasUv,
    float level)
{
    if (alphaTexHandle != ALPHA_HANDLE_NONE && !isTierBHandle(alphaTexHandle))
    {
        let poolId = getTierAPoolId(alphaTexHandle);
        let baseLayer = getTierABaseLayer(alphaTexHandle);
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            if (isAnimLayerMode(anim))
            {
                let layerA = float(baseLayer + getAnimLayerOffsetA(anim));
                var aA = g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleLevel(
                    float3(localUv, layerA), level);
                let blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
                if (blend > 0.001)
                {
                    let layerB = float(baseLayer + getAnimLayerOffsetB(anim));
                    let aB = g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleLevel(
                        float3(localUv, layerB), level);
                    aA = lerp(aA, aB, blend);
                }
                return aA;
            }
        }
        return g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleLevel(
            float3(localUv, float(baseLayer)), level);
    }

    let handle = alphaTexHandle != ALPHA_HANDLE_NONE ? alphaTexHandle : colorTexHandle;
    let slot = isTierBHandle(handle) ? getTierBBindlessSlot(handle) : 0u;
    if (slot == 0u)
    {
        return blockAtlas.SampleLevel(atlasUv, level).a;
    }
    return g_Textures[NonUniformResourceIndex(slot)].SampleLevel(atlasUv, level).a;
}
