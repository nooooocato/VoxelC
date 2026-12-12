module bindless_bindings;

import common.config;
import common.v2_types;
import common.material_eval;
import common.general_quad_resolve;
import common.frame_bindings;

// Vulkan 1.2 Dual-Tier bindless descriptor set (Set 2, bound selectively on bindless passes).
// Only passes with DescriptorPlan.usesBindless() == true import this module.

[[vk::binding(0, 2)]] public Sampler2D<float4> g_Textures[];
[[vk::binding(1, 2)]] public Sampler2DArray<float4> g_ColorArrays[];
[[vk::binding(2, 2)]] public Sampler2DArray<float> g_AlphaArrays[];

// Compile-time mode policy specializing BindlessAlbedoSampler across all 4 consumer passes
// without pulling Tier A g_ColorArrays[] or uDynamicAnimFrames into Tier B setup passes.
public interface IAlbedoSamplerMode
{
    static const bool kTiered;
    static const bool kStaticPass;
}

public struct TieredBindlessMode : IAlbedoSamplerMode
{
    public static const bool kTiered = true;
    public static const bool kStaticPass = false;
}

public struct StaticTierBMode : IAlbedoSamplerMode
{
    public static const bool kTiered = false;
    public static const bool kStaticPass = true;
}

public struct DynamicTierBMode : IAlbedoSamplerMode
{
    public static const bool kTiered = false;
    public static const bool kStaticPass = false;
}

// Unified bindless albedo & translucent-alpha sampler consolidating blit_general,
// raster_translucent, quad_setup_general, and quad_setup_dynamic into one implementation.
public struct BindlessAlbedoSampler<TMode : IAlbedoSamplerMode>
    : IGeneralAlbedoSampler, ITranslucentAlphaSampler
{
    public uint texHandleOrSlot;
    public uint animSlot;

    public __init(uint texHandleOrSlotIn)
    {
        texHandleOrSlot = texHandleOrSlotIn;
        animSlot = 0u;
    }

    public __init(uint texHandleOrSlotIn, uint animSlotIn)
    {
        texHandleOrSlot = texHandleOrSlotIn;
        animSlot = animSlotIn;
    }

    public __init(GeneralMaterialBinding binding)
    {
        texHandleOrSlot = binding.texHandle;
        animSlot = binding.animSlot;
    }

    public float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        if (TMode.kTiered)
        {
            let useQuadLocal = isTierBHandle(texHandleOrSlot);
            let localUv = useQuadLocal ? quadLocalUv : texUv;
            let localDx = useQuadLocal ? quadLocalDx : dtexDx;
            let localDy = useQuadLocal ? quadLocalDy : dtexDy;
            return sampleTieredColorGrad(
                texHandleOrSlot, animSlot, uDynamicAnimFrames,
                uBlockAtlas, g_Textures, g_ColorArrays,
                localUv, localDx, localDy, texUv, dtexDx, dtexDy);
        }
        return sampleTierBColorGrad(
            texHandleOrSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy, TMode.kStaticPass);
    }

    public float sampleAlphaGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        if (TMode.kTiered)
        {
            let useQuadLocal = isTierBHandle(texHandleOrSlot);
            let localUv = useQuadLocal ? quadLocalUv : texUv;
            let localDx = useQuadLocal ? quadLocalDx : dtexDx;
            let localDy = useQuadLocal ? quadLocalDy : dtexDy;
            return sampleTieredColorAlphaGrad(
                texHandleOrSlot, animSlot, uDynamicAnimFrames,
                uBlockAtlas, g_Textures, g_ColorArrays,
                localUv, localDx, localDy, texUv, dtexDx, dtexDy);
        }
        return sampleTierBColorGrad(
            texHandleOrSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy, TMode.kStaticPass).a;
    }

    public float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        if (TMode.kTiered)
        {
            // Used by distant foliage hole-color fallback; static base-layer tap avoids
            // inlining dual-frame animation blending into cold fallback taps.
            let localUv = isTierBHandle(texHandleOrSlot) ? quadLocalUv : texUv;
            return sampleTieredColorLevel(
                texHandleOrSlot, 0u, uDynamicAnimFrames,
                uBlockAtlas, g_Textures, g_ColorArrays,
                localUv, texUv, level);
        }
        return sampleTierBColorLevel(
            texHandleOrSlot, uBlockAtlas, g_Textures, texUv, level, TMode.kStaticPass);
    }
}

public struct StaticCutoutAlphaSampler : ITranslucentAlphaSampler
{
    public uint alphaTexHandle;
    public uint colorTexHandle;
    public uint animSlot;

    public __init(MaterialEntry mat)
    {
        alphaTexHandle = mat.alphaTexHandle;
        colorTexHandle = (kEnableStaticBindless != 0u || !isTierBHandle(mat.colorTexHandle))
            ? mat.colorTexHandle
            : packTierBHandle(0u);
        animSlot = getMaterialAnimSlot(mat);
    }

    public float sampleAlphaGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        let useQuadLocal = isTierBHandle(colorTexHandle);
        let localUv = useQuadLocal ? quadLocalUv : texUv;
        let localDx = useQuadLocal ? quadLocalDx : dtexDx;
        let localDy = useQuadLocal ? quadLocalDy : dtexDy;
        return sampleTieredAlphaGrad(
            alphaTexHandle, colorTexHandle, animSlot, uDynamicAnimFrames,
            uBlockAtlas, g_Textures, g_ColorArrays, g_AlphaArrays,
            localUv, localDx, localDy, texUv, dtexDx, dtexDy);
    }
}
