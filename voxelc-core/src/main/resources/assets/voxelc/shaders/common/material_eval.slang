module material_eval;

import common.config;
import common.v2_types;

// Material UV evaluation, D4 symmetry transforms, dynamic 2-bit MacroMask testing,
// variant hashing, uniform-warp bindless sampling, and DynamicAnimFrame interpolation (Spec 2.6, 4.2, 6.1).

public static const uint CUTOUT_MASK_EMPTY = 0u;
public static const uint CUTOUT_MASK_OPAQUE = 1u;
public static const uint CUTOUT_MASK_INDETERMINATE = 2u;

public struct GeneralMaterialBinding
{
    public uint texHandle;
    public uint animSlot;
};

public GeneralMaterialBinding resolveGeneralMaterialBinding(
    GeneralQuad q,
    StructuredBuffer<MaterialEntry> materials)
{
    GeneralMaterialBinding b;
    if (isGeneralCameraRelative(q))
    {
        b.texHandle = packTierBHandle((q.packedMeta >> 16u) & 0xFFFFu);
        b.animSlot = 0u;
        return b;
    }
    let mat = materials[(q.packedMeta >> 16u) & 0xFFFFu];
    b.texHandle = mat.colorTexHandle;
    b.animSlot = getMaterialAnimSlot(mat);
    return b;
}

public uint resolveGeneralTexHandle(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)
{
    return resolveGeneralMaterialBinding(q, materials).texHandle;
}

// Cutout Mask ID Resolution Contract (Spec 2.4).
public uint getCutoutMaskId(GeneralQuad q, StructuredBuffer<MaterialEntry> materials)
{
    if (isGeneralCameraRelative(q))
    {
        return 0u;
    }
    if (hasBakedVertexLight(q))
    {
        return q.packedLight & 0xFFFFu;
    }
    return getMaterialMacroMaskId(materials[getGeneralMaterialId(q)]);
}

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

// Dynamic 2-bit macro-block cutout mask test with analytic-derivative mip gating (Phase 4 FR-4).
// Near range (analytic mip <= hdr.maxMipThreshold): reads 2-bit state from uMacroMaskWords[]:
//   00 = EMPTY (fast discard, 0 texture fetches)
//   01 = SOLID (fast opaque promote, 0 texture fetches)
//   10/11 = MIXED (fall through to g_AlphaArrays / fallback texture)
// Mid/far range (analytic mip > hdr.maxMipThreshold) or maskId == 0: bypasses macro-block lookup.
public uint testMacroBlockMask(
    StructuredBuffer<MacroMaskHeader> headers,
    StructuredBuffer<uint> words,
    uint maskId,
    float2 spriteLocalUv,
    float2 duvDx,
    float2 duvDy)
{
    if (maskId == 0u)
    {
        return CUTOUT_MASK_INDETERMINATE;
    }
    let hdr = headers[maskId - 1u];
    let gridSize = float2(float(hdr.gridW), float(hdr.gridH));
    let dCellDx = duvDx * gridSize;
    let dCellDy = duvDy * gridSize;
    let rhoCellSq = max(dot(dCellDx, dCellDx), dot(dCellDy, dCellDy));
    let maxMip = hdr.maxMipThreshold & 0xFFFFu;
    let cellSizeRaw = hdr.maxMipThreshold >> 16u;
    let cellSize = cellSizeRaw != 0u ? float(cellSizeRaw) : 8.0;
    let maxRhoTexelSq = float(1u << (2u * min(maxMip, 8u)));
    if (rhoCellSq * (cellSize * cellSize) > maxRhoTexelSq)
    {
        return CUTOUT_MASK_INDETERMINATE;
    }
    let cx = uint(clamp(floor(frac(spriteLocalUv.x) * gridSize.x), 0.0, gridSize.x - 1.0));
    let cy = uint(clamp(floor(frac(spriteLocalUv.y) * gridSize.y), 0.0, gridSize.y - 1.0));
    let cellIdx = cy * hdr.gridW + cx;
    let word = words[hdr.wordOffset + (cellIdx >> 4u)];
    let state = (word >> ((cellIdx & 15u) * 2u)) & 3u;
    return min(state, CUTOUT_MASK_INDETERMINATE);
}

struct U32MulExtendedResult
{
    uint lo;
    uint hi;
};

[ForceInline]
U32MulExtendedResult umul32x32Extended(uint a, uint b)
{
    __target_switch
    {
    case spirv:
        return spirv_asm
        {
            result:$$U32MulExtendedResult = OpUMulExtended $a $b;
        };
    default:
        let aLo = a & 0xFFFFu;
        let aHi = a >> 16u;
        let bLo = b & 0xFFFFu;
        let bHi = b >> 16u;
        let p0 = aLo * bLo;
        let p1 = aLo * bHi;
        let p2 = aHi * bLo;
        let p3 = aHi * bHi;
        let mid = (p0 >> 16u) + (p1 & 0xFFFFu) + (p2 & 0xFFFFu);
        U32MulExtendedResult r;
        r.lo = (p0 & 0xFFFFu) | (mid << 16u);
        r.hi = p3 + (p1 >> 16u) + (p2 >> 16u) + (mid >> 16u);
        return r;
    }
}

// Bit-exact 32x32->64 OpUMulExtended (mulhi) implementation of MC Mth.getSeed + LegacyRandomSource.nextInt.
// Eliminates all 64x64 integer multiplication chains (XMAD cascades) while matching vanilla 100% bit-for-bit.
public uint worldVoxelHash(int3 worldVoxel)
{
    let xTerm = worldVoxel.x * 3129871;
    let aLo = uint(xTerm);
    let aHi = uint(xTerm >> 31);

    let bProd = umul32x32Extended(uint(worldVoxel.z), 116129781u);
    let bLo = bProd.lo;
    let bHi = bProd.hi - ((worldVoxel.z < 0) ? 116129781u : 0u);

    let cLo = uint(worldVoxel.y);
    let cHi = uint(worldVoxel.y >> 31);

    let iLo = aLo ^ bLo ^ cLo;
    let iHi = aHi ^ bHi ^ cHi;

    // r = i * i * 42317861 + i * 11 = i * (i * 42317861 + 11) (mod 2^64)
    let mProd = umul32x32Extended(iLo, 42317861u);
    let mLo = mProd.lo + 11u;
    let mHi = mProd.hi + iHi * 42317861u + ((mLo < mProd.lo) ? 1u : 0u);

    let rProd = umul32x32Extended(iLo, mLo);
    let rLo = rProd.lo;
    let rHi = rProd.hi + iLo * mHi + iHi * mLo;

    // seed = ((r >> 16) ^ 0x5DEECE66D) & 0xFFFFFFFFFFFF
    let sLo = ((rLo >> 16u) | (rHi << 16u)) ^ 0xDEECE66Du;
    let sHi = ((rHi >> 16u) ^ 0x5u) & 0xFFFFu;

    // nextSeed = (seed * 0x5DEECE66D + 11) & 0xFFFFFFFFFFFF
    let nProd = umul32x32Extended(sLo, 0xDEECE66Du);
    let nLo = nProd.lo + 11u;
    let nHi = (nProd.hi + sLo * 5u + sHi * 0xDEECE66Du + ((nLo < nProd.lo) ? 1u : 0u)) & 0xFFFFu;

    return (nLo >> 17u) | (nHi << 15u);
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
        return variantOffset + (h >> (31u - firstbitlow(variantCount)));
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
    uvA = asfloat(anim.uvOffsetA) + wrapped * anim.uvSize;
    uvB = asfloat(anim.uvOffsetB) + wrapped * anim.uvSize;
    blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
}

// Uniform-warp bindless indexing fast paths: when all active lanes in the warp address the same
// bindless slot or Tier A pool, bypass NonUniformResourceIndex waterfall loops on pre-Turing GPUs (GP104).
float4 sampleTex2DGradUniform(
    Sampler2D<float4> g_Textures[], uint slot, float2 uv, float2 dx, float2 dy)
{
    if (WaveActiveAllEqual(slot))
    {
        return g_Textures[WaveReadLaneFirst(slot)].SampleGrad(uv, dx, dy);
    }
    return g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uv, dx, dy);
}

float4 sampleTex2DLevelUniform(
    Sampler2D<float4> g_Textures[], uint slot, float2 uv, float level)
{
    if (WaveActiveAllEqual(slot))
    {
        return g_Textures[WaveReadLaneFirst(slot)].SampleLevel(uv, level);
    }
    return g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uv, level);
}

float4 sampleColorArrayGradUniform(
    Sampler2DArray<float4> g_ColorArrays[], uint poolId, float2 uv, uint layer, float2 dx, float2 dy)
{
    let coord = float3(uv, float(layer));
    if (WaveActiveAllEqual(poolId))
    {
        return g_ColorArrays[WaveReadLaneFirst(poolId)].SampleGrad(coord, dx, dy);
    }
    return g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(coord, dx, dy);
}

float4 sampleColorArrayLevelUniform(
    Sampler2DArray<float4> g_ColorArrays[], uint poolId, float2 uv, uint layer, float level)
{
    let coord = float3(uv, float(layer));
    if (WaveActiveAllEqual(poolId))
    {
        return g_ColorArrays[WaveReadLaneFirst(poolId)].SampleLevel(coord, level);
    }
    return g_ColorArrays[NonUniformResourceIndex(poolId)].SampleLevel(coord, level);
}

float sampleAlphaArrayGradUniform(
    Sampler2DArray<float> g_AlphaArrays[], uint poolId, float2 uv, uint layer, float2 dx, float2 dy)
{
    let coord = float3(uv, float(layer));
    if (WaveActiveAllEqual(poolId))
    {
        return g_AlphaArrays[WaveReadLaneFirst(poolId)].SampleGrad(coord, dx, dy);
    }
    return g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleGrad(coord, dx, dy);
}

float sampleAlphaArrayLevelUniform(
    Sampler2DArray<float> g_AlphaArrays[], uint poolId, float2 uv, uint layer, float level)
{
    let coord = float3(uv, float(layer));
    if (WaveActiveAllEqual(poolId))
    {
        return g_AlphaArrays[WaveReadLaneFirst(poolId)].SampleLevel(coord, level);
    }
    return g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleLevel(coord, level);
}

// Unified minimal Tier A (Sampler2DArray + zero-copy layer interpolation) / Tier B (Sampler2D)
// color and alpha sampling helpers. Single primary-tap + optional blend-tap structure keeps
// SPIR-V and SASS code footprint compact while avoiding double-inlining heavy shading routines.
public float4 sampleTierBColorGrad(
    uint slot,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    float2 uv,
    float2 dx,
    float2 dy,
    bool staticPass = false)
{
    if ((staticPass && kEnableStaticBindless == 0u) || slot == 0u)
    {
        return blockAtlas.SampleGrad(uv, dx, dy);
    }
    return sampleTex2DGradUniform(g_Textures, slot, uv, dx, dy);
}

public float4 sampleTierBColorLevel(
    uint slot,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    float2 uv,
    float level,
    bool staticPass = false)
{
    if ((staticPass && kEnableStaticBindless == 0u) || slot == 0u)
    {
        return blockAtlas.SampleLevel(uv, level);
    }
    return sampleTex2DLevelUniform(g_Textures, slot, uv, level);
}

void resolveTierALayers(
    uint texHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    out uint poolId,
    out uint layerA,
    out uint layerB,
    out float blend)
{
    poolId = getTierAPoolId(texHandle);
    let baseLayer = getTierABaseLayer(texHandle);
    layerA = baseLayer;
    layerB = baseLayer;
    blend = 0.0;
    if (animSlot != 0u)
    {
        let anim = animFrames[animSlot - 1u];
        if (isAnimLayerMode(anim))
        {
            layerA = baseLayer + getAnimLayerOffsetA(anim);
            layerB = baseLayer + getAnimLayerOffsetB(anim);
            blend = (anim.flags & ANIM_FLAG_INTERPOLATE_ENABLED) != 0u ? saturate(anim.blendFactor) : 0.0;
        }
    }
}

interface IColorChannelTap<T>
{
    static T tapB(
        uint slot, Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[],
        float2 uv, float2 dx, float2 dy, bool allowUniformFastPath);
    static T tapA(
        uint poolId, Sampler2DArray<float4> g_ColorArrays[],
        float2 uv, uint layer, float2 dx, float2 dy, bool allowUniformFastPath);
    static T blendTap(T a, T b, float t);
}

struct RgbaColorTap : IColorChannelTap<float4>
{
    static float4 tapB(
        uint slot, Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[],
        float2 uv, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        if (slot == 0u)
        {
            return blockAtlas.SampleGrad(uv, dx, dy);
        }
        return allowUniformFastPath
            ? sampleTex2DGradUniform(g_Textures, slot, uv, dx, dy)
            : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uv, dx, dy);
    }

    static float4 tapA(
        uint poolId, Sampler2DArray<float4> g_ColorArrays[],
        float2 uv, uint layer, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        return allowUniformFastPath
            ? sampleColorArrayGradUniform(g_ColorArrays, poolId, uv, layer, dx, dy)
            : g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(float3(uv, float(layer)), dx, dy);
    }

    static float4 blendTap(float4 a, float4 b, float t) { return lerp(a, b, t); }
}

struct StaticRgbaColorTap : IColorChannelTap<float4>
{
    static float4 tapB(
        uint slot, Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[],
        float2 uv, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        if (kEnableStaticBindless == 0u || slot == 0u)
        {
            return blockAtlas.SampleGrad(uv, dx, dy);
        }
        return allowUniformFastPath
            ? sampleTex2DGradUniform(g_Textures, slot, uv, dx, dy)
            : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uv, dx, dy);
    }

    static float4 tapA(
        uint poolId, Sampler2DArray<float4> g_ColorArrays[],
        float2 uv, uint layer, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        return allowUniformFastPath
            ? sampleColorArrayGradUniform(g_ColorArrays, poolId, uv, layer, dx, dy)
            : g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(float3(uv, float(layer)), dx, dy);
    }

    static float4 blendTap(float4 a, float4 b, float t) { return lerp(a, b, t); }
}

struct AlphaOnlyTap : IColorChannelTap<float>
{
    static float tapB(
        uint slot, Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[],
        float2 uv, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        if (slot == 0u)
        {
            return blockAtlas.SampleGrad(uv, dx, dy).a;
        }
        return (allowUniformFastPath
            ? sampleTex2DGradUniform(g_Textures, slot, uv, dx, dy)
            : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uv, dx, dy)).a;
    }

    static float tapA(
        uint poolId, Sampler2DArray<float4> g_ColorArrays[],
        float2 uv, uint layer, float2 dx, float2 dy, bool allowUniformFastPath)
    {
        return (allowUniformFastPath
            ? sampleColorArrayGradUniform(g_ColorArrays, poolId, uv, layer, dx, dy)
            : g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(float3(uv, float(layer)), dx, dy)).a;
    }

    static float blendTap(float a, float b, float t) { return lerp(a, b, t); }
}

T sampleTieredGradCore<T, TTap : IColorChannelTap<T>>(
    uint texHandle, uint animSlot, StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[], Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv, float2 localDx, float2 localDy,
    float2 atlasUv, float2 atlasDx, float2 atlasDy)
{
    if (kEnableTierATextures == 0u || isTierBHandle(texHandle))
    {
        let slot = getTierBBindlessSlot(texHandle);
        var uvA = atlasUv;
        var uvB = atlasUv;
        var dx = atlasDx;
        var dy = atlasDy;
        var blend = 0.0;
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            evalAnimFrameUvs(anim, localUv, uvA, uvB, blend);
            dx = localDx * anim.uvSize;
            dy = localDy * anim.uvSize;
        }
        var cA = TTap.tapB(slot, blockAtlas, g_Textures, uvA, dx, dy, true);
        if (blend > 0.001)
        {
            cA = TTap.blendTap(cA, TTap.tapB(slot, blockAtlas, g_Textures, uvB, dx, dy, false), blend);
        }
        return cA;
    }

    uint poolId;
    uint layerA;
    uint layerB;
    float blend;
    resolveTierALayers(texHandle, animSlot, animFrames, poolId, layerA, layerB, blend);
    var cA = TTap.tapA(poolId, g_ColorArrays, localUv, layerA, localDx, localDy, true);
    if (blend > 0.001)
    {
        cA = TTap.blendTap(cA, TTap.tapA(poolId, g_ColorArrays, localUv, layerB, localDx, localDy, false), blend);
    }
    return cA;
}

public float4 sampleTieredColorGradRect(
    uint texHandle, uint animSlot, StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[], Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv, float2 localDx, float2 localDy,
    float2 uvMin, float2 uvMax,
    bool staticPass = false)
{
    if (kEnableTierATextures == 0u || isTierBHandle(texHandle))
    {
        let slot = getTierBBindlessSlot(texHandle);
        let uvSpan = uvMax - uvMin;
        var uvA = uvMin + localUv * uvSpan;
        var uvB = uvA;
        var dx = localDx * uvSpan;
        var dy = localDy * uvSpan;
        var blend = 0.0;
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            evalAnimFrameUvs(anim, localUv, uvA, uvB, blend);
            dx = localDx * anim.uvSize;
            dy = localDy * anim.uvSize;
        }
        var cA = sampleTierBColorGrad(slot, blockAtlas, g_Textures, uvA, dx, dy, staticPass);
        if (blend > 0.001)
        {
            let cB = ((staticPass && kEnableStaticBindless == 0u) || slot == 0u)
                ? blockAtlas.SampleGrad(uvB, dx, dy)
                : g_Textures[NonUniformResourceIndex(slot)].SampleGrad(uvB, dx, dy);
            cA = lerp(cA, cB, blend);
        }
        return cA;
    }
    uint poolId;
    uint layerA;
    uint layerB;
    float blend;
    resolveTierALayers(texHandle, animSlot, animFrames, poolId, layerA, layerB, blend);
    var cA = sampleColorArrayGradUniform(g_ColorArrays, poolId, localUv, layerA, localDx, localDy);
    if (blend > 0.001)
    {
        cA = lerp(
            cA,
            g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(float3(localUv, float(layerB)), localDx, localDy),
            blend);
    }
    return cA;
}

public float4 sampleTieredColorStaticGrad(
    uint texHandle,
    Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[], Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv, float2 localDx, float2 localDy,
    float2 atlasUv, float2 atlasDx, float2 atlasDy,
    bool staticPass = false)
{
    if (kEnableTierATextures == 0u || isTierBHandle(texHandle))
    {
        return sampleTierBColorGrad(
            getTierBBindlessSlot(texHandle), blockAtlas, g_Textures, atlasUv, atlasDx, atlasDy, staticPass);
    }
    let poolId = getTierAPoolId(texHandle);
    let baseLayer = getTierABaseLayer(texHandle);
    return sampleColorArrayGradUniform(g_ColorArrays, poolId, localUv, baseLayer, localDx, localDy);
}

public float4 sampleTieredColorGrad(
    uint texHandle, uint animSlot, StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[], Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv, float2 localDx, float2 localDy,
    float2 atlasUv, float2 atlasDx, float2 atlasDy,
    bool staticPass = false)
{
    if (staticPass)
    {
        return sampleTieredGradCore<float4, StaticRgbaColorTap>(
            texHandle, animSlot, animFrames, blockAtlas, g_Textures, g_ColorArrays,
            localUv, localDx, localDy, atlasUv, atlasDx, atlasDy);
    }
    return sampleTieredGradCore<float4, RgbaColorTap>(
        texHandle, animSlot, animFrames, blockAtlas, g_Textures, g_ColorArrays,
        localUv, localDx, localDy, atlasUv, atlasDx, atlasDy);
}

public float sampleTieredColorAlphaGrad(
    uint texHandle, uint animSlot, StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas, Sampler2D<float4> g_Textures[], Sampler2DArray<float4> g_ColorArrays[],
    float2 localUv, float2 localDx, float2 localDy,
    float2 atlasUv, float2 atlasDx, float2 atlasDy)
{
    return sampleTieredGradCore<float, AlphaOnlyTap>(
        texHandle, animSlot, animFrames, blockAtlas, g_Textures, g_ColorArrays,
        localUv, localDx, localDy, atlasUv, atlasDx, atlasDy);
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
    if (kEnableTierATextures == 0u || isTierBHandle(texHandle))
    {
        let slot = getTierBBindlessSlot(texHandle);
        var uvA = atlasUv;
        var uvB = atlasUv;
        var blend = 0.0;
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            evalAnimFrameUvs(anim, localUv, uvA, uvB, blend);
        }
        var cA = sampleTierBColorLevel(slot, blockAtlas, g_Textures, uvA, level);
        if (blend > 0.001)
        {
            let cB = (slot == 0u)
                ? blockAtlas.SampleLevel(uvB, level)
                : g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uvB, level);
            cA = lerp(cA, cB, blend);
        }
        return cA;
    }

    uint poolId;
    uint layerA;
    uint layerB;
    float blend;
    resolveTierALayers(texHandle, animSlot, animFrames, poolId, layerA, layerB, blend);
    var cA = sampleColorArrayLevelUniform(g_ColorArrays, poolId, localUv, layerA, level);
    if (blend > 0.001)
    {
        let cB = g_ColorArrays[NonUniformResourceIndex(poolId)].SampleLevel(
            float3(localUv, float(layerB)), level);
        cA = lerp(cA, cB, blend);
    }
    return cA;
}

public float sampleTieredAlphaGrad(
    uint alphaTexHandle,
    uint colorTexHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float4> g_ColorArrays[],
    Sampler2DArray<float> g_AlphaArrays[],
    float2 localUv,
    float2 localDx,
    float2 localDy,
    float2 atlasUv,
    float2 atlasDx,
    float2 atlasDy)
{
    if (kEnableTierATextures != 0u && alphaTexHandle != ALPHA_HANDLE_NONE && !isTierBHandle(alphaTexHandle))
    {
        uint poolId;
        uint layerA;
        uint layerB;
        float blend;
        resolveTierALayers(alphaTexHandle, animSlot, animFrames, poolId, layerA, layerB, blend);
        var aA = sampleAlphaArrayGradUniform(g_AlphaArrays, poolId, localUv, layerA, localDx, localDy);
        if (blend > 0.001)
        {
            let aB = g_AlphaArrays[NonUniformResourceIndex(poolId)].SampleGrad(
                float3(localUv, float(layerB)), localDx, localDy);
            aA = lerp(aA, aB, blend);
        }
        return aA;
    }

    let fallbackHandle = alphaTexHandle != ALPHA_HANDLE_NONE ? alphaTexHandle : colorTexHandle;
    if (kEnableTierATextures == 0u || isTierBHandle(fallbackHandle))
    {
        var uvA = atlasUv;
        var dx = atlasDx;
        var dy = atlasDy;
        if (animSlot != 0u)
        {
            let anim = animFrames[animSlot - 1u];
            float2 unusedUvB;
            float unusedBlend;
            evalAnimFrameUvs(anim, localUv, uvA, unusedUvB, unusedBlend);
            dx = localDx * anim.uvSize;
            dy = localDy * anim.uvSize;
        }
        return sampleTierBColorGrad(
            getTierBBindlessSlot(fallbackHandle), blockAtlas, g_Textures, uvA, dx, dy).a;
    }
    uint poolId;
    uint layerA;
    uint unusedLayerB;
    float unusedBlend;
    resolveTierALayers(fallbackHandle, animSlot, animFrames, poolId, layerA, unusedLayerB, unusedBlend);
    return g_ColorArrays[NonUniformResourceIndex(poolId)].SampleGrad(
        float3(localUv, float(layerA)), localDx, localDy).a;
}

public float sampleTieredAlphaLevel(
    uint alphaTexHandle,
    uint colorTexHandle,
    uint animSlot,
    StructuredBuffer<DynamicAnimFrame> animFrames,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> g_Textures[],
    Sampler2DArray<float4> g_ColorArrays[],
    Sampler2DArray<float> g_AlphaArrays[],
    float2 localUv,
    float2 atlasUv,
    float level)
{
    if (kEnableTierATextures != 0u && alphaTexHandle != ALPHA_HANDLE_NONE && !isTierBHandle(alphaTexHandle))
    {
        uint poolId;
        uint layerA;
        uint layerB;
        float blend;
        resolveTierALayers(alphaTexHandle, animSlot, animFrames, poolId, layerA, layerB, blend);
        var aA = sampleAlphaArrayLevelUniform(g_AlphaArrays, poolId, localUv, layerA, level);
        if (blend > 0.001)
        {
            let aB = sampleAlphaArrayLevelUniform(g_AlphaArrays, poolId, localUv, layerB, level);
            aA = lerp(aA, aB, blend);
        }
        return aA;
    }

    let fallbackHandle = alphaTexHandle != ALPHA_HANDLE_NONE ? alphaTexHandle : colorTexHandle;
    return sampleTieredColorLevel(
        fallbackHandle, animSlot, animFrames,
        blockAtlas, g_Textures, g_ColorArrays,
        localUv, atlasUv, level).a;
}
