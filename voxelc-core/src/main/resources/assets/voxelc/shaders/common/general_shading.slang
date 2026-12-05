module general_shading;

import common.config;
import common.v2_types;
import common.packing;
import common.light_sampling;
import common.material_eval;
import common.lod_profile_table;
import common.cutout_lod;
import common.lighting_fog;
import common.general_quad_resolve;

// Shared GeneralQuad pixel shading routine for Stream 1 & Stream 2 (Spec 4.4 & 6.1),
// specialized by IShadingUniformSource and IGeneralLayerShadingPolicy.

// Alpha-safe local blur fallback for promoted Shell 0 (tag 1) leaves hitting transparent holes.
// Averages only opaque sprite-clamped mip-0 taps with a distance-ramped radius so
// black transparent texels never bleed into and darken the foliage fill.
float3 sampleCutoutShellHoleFallbackRgb<TSampler : IGeneralAlbedoSampler>(
    GeneralQuad gq, float2 evalUv, float blurT, float alphaThreshold, TSampler albedoSampler)
{
    let safeUv = clamp(evalUv, float2(0.08, 0.08), float2(0.92, 0.92));
    let radius = lerp(0.12, 0.28, blurT);
    var rgbSum = float3(0.0, 0.0, 0.0);
    var weightSum = 0.0;
    float2 offsets[4] = {
        float2(-radius, 0.0),
        float2(radius, 0.0),
        float2(0.0, -radius),
        float2(0.0, radius)
    };
    for (int i = 0; i < 4; ++i)
    {
        let tapUv = clamp(safeUv + offsets[i], float2(0.08, 0.08), float2(0.92, 0.92));
        let s = albedoSampler.sampleLevel(
            tapUv, gq.uvOrigin + tapUv.x * gq.uvAxisU + tapUv.y * gq.uvAxisV, 0.0);
        if (s.a >= alphaThreshold)
        {
            rgbSum += s.rgb;
            weightSum += 1.0;
        }
    }
    let interiorScale = lerp(0.74, 0.90, blurT);
    if (weightSum > 0.0)
    {
        return (rgbSum / weightSum) * interiorScale;
    }
    let centerSample = albedoSampler.sampleLevel(
        float2(0.5, 0.5), gq.uvOrigin + 0.5 * (gq.uvAxisU + gq.uvAxisV), 0.0);
    if (centerSample.a >= alphaThreshold)
    {
        return centerSample.rgb * interiorScale;
    }
    let mipScale = lerp(0.14, 0.26, blurT);
    let localTexUv = gq.uvOrigin + safeUv.x * gq.uvAxisU + safeUv.y * gq.uvAxisV;
    return albedoSampler.sampleGrad(
        safeUv, float2(mipScale, 0.0), float2(0.0, mipScale),
        localTexUv, mipScale * gq.uvAxisU, mipScale * gq.uvAxisV).rgb * interiorScale;
}

// Abstraction letting hot passes read ShadingUniforms lazily from StructuredBuffer without pinning 80B live in registers.
public interface IShadingUniformSource
{
    ShadingUniforms load();
    float3 getFogColorRgb();
}

public struct ValueShadingUniformSource : IShadingUniformSource
{
    public ShadingUniforms value;

    public ShadingUniforms load()
    {
        return value;
    }

    public float3 getFogColorRgb()
    {
        return value.fogColor.rgb;
    }
}

public struct BufferShadingUniformSource : IShadingUniformSource
{
    public StructuredBuffer<ShadingUniforms> buf;

    public ShadingUniforms load()
    {
        return buf[0];
    }

    public float3 getFogColorRgb()
    {
        return buf[0].fogColor.rgb;
    }
}

// Compile-time layer specialization so Bin 0 (blit_general) and Bin 1 (raster_translucent)
// eliminate unreachable cutout/translucent branches and extra texture samples during SPIR-V->ISA DCE.
public interface IGeneralLayerShadingPolicy
{
    static const bool kIncludeCutoutFallback;
    static const bool kIncludeTranslucentSolidify;
    static const bool kIncludeChainStretch;
}

public struct OpaqueAndCutoutLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = true;
    public static const bool kIncludeTranslucentSolidify = false;
    public static const bool kIncludeChainStretch = true;
}

public struct TranslucentOnlyLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = false;
    public static const bool kIncludeTranslucentSolidify = true;
    public static const bool kIncludeChainStretch = false;
}

public struct AllLayersShadingPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = true;
    public static const bool kIncludeTranslucentSolidify = true;
    public static const bool kIncludeChainStretch = true;
}

// Shared pixel shading routine for Stream 1 & Stream 2 GeneralQuads (Spec 4.4 & 6.1).
// Used by both blit_general and raster_translucent deferred K-buffer flush.
public float4 shadeGeneralQuadPixelCore<TSampler : IGeneralAlbedoSampler, TShading : IShadingUniformSource, TLayerPolicy : IGeneralLayerShadingPolicy>(
    GeneralQuad gq,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    float3 camRelPos,
    float3 sectionLocalPos,
    uint lightGridSlot,
    bool isDynamic,
    uint debugModeId,
    float elapsedSeconds,
    TShading shadingSource,
    StructuredBuffer<uint> lightGridWords,
    TSampler albedoSampler,
    Sampler2D<float4> lightmapSampler,
    uint cutoutLodFlags,
    TLayerPolicy policy,
    uint sidecarLodMeta = 0u,
    float2 chainTileSpan = float2(1.0, 1.0),
    float lodFocalGain = 1.0,
    bool netherEntityLight = false)
{
    let dirHint = getGeneralNormalDirHint(gq);
    let normal = dirHint < 6u
        ? faceDirNormal(dirHint)
        : decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);

    var evalUv = uv;
    var evalDuvDx = duvDx;
    var evalDuvDy = duvDy;
    let hasTileRepeat = !isDynamic && useGeneralSmoothLightGrid(gq) && (gq.bakedShadeOrAux & 0xFFFFu) != 0u;
    let hasTileSpan = !isDynamic && (chainTileSpan.x > 1.0 || chainTileSpan.y > 1.0);
    let is1dChainStretch = TLayerPolicy.kIncludeChainStretch
        && hasTileSpan
        && isSidecarCanStretchMeta(sidecarLodMeta);
    if (hasTileRepeat || hasTileSpan)
    {
        let baseSpan = hasTileRepeat
            ? float2(float(gq.bakedShadeOrAux & 0xFFu), float((gq.bakedShadeOrAux >> 8u) & 0xFFu))
            : float2(1.0, 1.0);
        let tileSpan = baseSpan * (hasTileSpan ? chainTileSpan : float2(1.0, 1.0));
        evalUv = frac(uv * tileSpan);
        evalDuvDx = duvDx * tileSpan;
        evalDuvDy = duvDy * tileSpan;
    }

    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, evalUv, evalDuvDx, evalDuvDy,
        texUv, dtexDx, dtexDy, !is1dChainStretch);

    var texSample = albedoSampler.sampleGrad(
        evalUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy);
    let holeFallbackEnabled = (cutoutLodFlags & (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO))
        == (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_OPAQUE_PROMO);
    var transSolidifyT = 0.0;
    if (!isDynamic && holeFallbackEnabled && hasGeneralLodSidecar(gq))
    {
        let pid = getSidecarLodProfileIdFromMeta(sidecarLodMeta);
        let profile = getLodProfile(pid);
        let profileActions = (pid != CUTOUT_LOD_PROTECTED && (profile.actionAndDist.x & LOD_ACTION_ENABLED) != 0u)
            ? profile.actionAndDist.x
            : 0u;
        let holeFallbackAllowed = ((profileActions & LOD_ACTION_HOLE_RGB_FALLBACK) != 0u)
            || isSidecarSolidifyPreblendMeta(sidecarLodMeta);
        let cutoutThreshold = (getGeneralAlphaCutoffMode(gq) == ALPHA_CUTOFF_0_1) ? 0.1 : 0.5;
        if (TLayerPolicy.kIncludeCutoutFallback
            && getGeneralRenderLayer(gq) == RENDER_LAYER_CUTOUT
            && holeFallbackAllowed
            && texSample.a < cutoutThreshold)
        {
            let foliageBlurT = invDistSCurve(
                dot(camRelPos, camRelPos),
                kLodGlobalTuning.foliageHoleBlurNearDist * lodFocalGain,
                kLodGlobalTuning.foliageHoleBlurFarDist * lodFocalGain);
            texSample.rgb = sampleCutoutShellHoleFallbackRgb(
                gq, evalUv, foliageBlurT, cutoutThreshold, albedoSampler);
        }
        else if (TLayerPolicy.kIncludeTranslucentSolidify
            && getGeneralRenderLayer(gq) == RENDER_LAYER_TRANSLUCENT
            && isSidecarSolidifyPreblendMeta(sidecarLodMeta)
            && (profileActions & LOD_ACTION_TRANSLUCENT_TO_OPAQUE) != 0u)
        {
            let elevGain = evalCutoutLodVerticalGain(camRelPos, dot(camRelPos, camRelPos)) * lodFocalGain;
            transSolidifyT = evalTranslucentSolidifyBlendT(
                gq, sidecarLodMeta, camRelPos, elevGain, cutoutLodFlags);
            if (transSolidifyT > 0.0)
            {
                let fogRgb = shadingSource.getFogColorRgb();
                let brightSkyBase = lerp(
                    float3(0.90, 0.94, 0.98),
                    max(fogRgb, float3(0.60, 0.66, 0.75)),
                    0.40);
                let isClearCenter = texSample.a < 0.15;
                let baseTarget = isClearCenter
                    ? brightSkyBase
                    : (fogRgb * kLodGlobalTuning.solidifyFogWeight);
                let fillRgb = isClearCenter ? brightSkyBase : texSample.rgb;
                let opaqueTargetRgb = lerp(
                    baseTarget,
                    fillRgb,
                    saturate(max(texSample.a, isClearCenter ? 0.5 : 0.0) * kLodGlobalTuning.solidifyAlphaBoost));
                texSample.rgb = lerp(texSample.rgb, opaqueTargetRgb, transSolidifyT);
            }
        }
    }
    let vertColor = unpackRgba8(gq.packedColor);
    var albedo = debugModeId == DEBUG_MODE_WHITE_AO
        ? float4(1.0, 1.0, 1.0, texSample.a * vertColor.a)
        : (texSample * vertColor);
    if (transSolidifyT > 0.0 && debugModeId != DEBUG_MODE_WHITE_AO)
    {
        albedo.a = lerp(albedo.a, 1.0, transSolidifyT);
    }

    let isTri = isGeneralTriangle(gq);
    var litShadeRgb = float3(1.0, 1.0, 1.0);

    var shadedRgb = albedo.rgb;
    if (isDynamic)
    {
        let blockSkyLight = float2(
            float(gq.packedLight & 0xFFu),
            float((gq.packedLight >> 8u) & 0xFFu)
        );
        var dynN = normal;
        if (isGeneralDoubleSided(gq) && dot(dynN, camRelPos) > 0.0)
        {
            dynN = -dynN;
        }
        let shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : entityDualLightShade(dynN, netherEntityLight);
        // Match MC 26.3 entity.fsh calculateFinalColor: apply overlay BEFORE lightmap.
        shadedRgb = applyDynamicOverlay(
            albedo.rgb * shadeFactor,
            getGeneralOverlayFlags(gq),
            getGeneralWhiteFlashIntensity(gq),
            elapsedSeconds);
        shadedRgb *= lightmapSampler.SampleLevel(lightCoordsToLightmapUv(blockSkyLight), 0.0).rgb;
    }
    else
    {
        bool bakedEmissive = false;
        float2 blockSkyLight = float2(0.0, 0.0);
        float shadeFactor = 1.0;
        if (hasBakedVertexLight(gq))
        {
            // Unified GPU 3x3 Quadratic B-Spline light field for non-emissive Stream 1 models,
            // paired with SmoothBlockLighter's exact baked AO (emissive quads keep full-bright
            // even indoors/at night when skyLight < 15).
            bakedEmissive = isGeneralDirShadeDisabled(gq)
                || gq.auxFlags == 0xFFFFFFFFu
                || ((gq.auxFlags & 0x0F0F0F0Fu) == 0x0F0F0F0Fu);
            if (bakedEmissive)
            {
                litShadeRgb = evalBakedVertexLitColor(gq.auxFlags, gq.bakedShadeOrAux, uv, isTri, lightmapSampler);
            }
            else
            {
                shadeFactor = evalBakedVertexShadeSmooth(gq.bakedShadeOrAux, uv, isTri);
                let rawN = cross(gq.edgeU, gq.edgeV);
                var surfN = dot(rawN, rawN) > 1e-12 ? normalize(rawN) : normal;
                if (dot(surfN, camRelPos) > 0.0)
                {
                    surfN = -surfN;
                }
                blockSkyLight = isUniformLightState(lightGridSlot)
                    ? unpackUniformLightCoords(lightGridSlot)
                    : sampleSurfaceBSpline3x3Light(
                        lightGridWords, lightGridSlot, sectionLocalPos, surfN, 0.0);
            }
        }
        else
        {
            shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : directionalShadeFromNormal(normal, shadingSource.load());
            if (useGeneralSmoothLightGrid(gq))
            {
                blockSkyLight = isUniformLightState(lightGridSlot)
                    ? unpackUniformLightCoords(lightGridSlot)
                    : sampleGeneralQuadSmoothLight(lightGridWords, lightGridSlot, sectionLocalPos, normal);
            }
            else
            {
                blockSkyLight = float2(
                    float(gq.packedLight & 0xFFu),
                    float((gq.packedLight >> 8u) & 0xFFu)
                );
            }
        }
        if (!bakedEmissive)
        {
            litShadeRgb = lightmapSampler.SampleLevel(lightCoordsToLightmapUv(blockSkyLight), 0.0).rgb * shadeFactor;
        }
        shadedRgb = albedo.rgb * litShadeRgb;
    }

    shadedRgb = applyVanillaFog(shadedRgb, camRelPos, shadingSource.load());

    return float4(shadedRgb, albedo.a);
}

public float4 shadeGeneralQuadPixel<TSampler : IGeneralAlbedoSampler>(
    GeneralQuad gq,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    float3 camRelPos,
    float3 sectionLocalPos,
    uint lightGridSlot,
    bool isDynamic,
    uint debugModeId,
    float elapsedSeconds,
    StructuredBuffer<ShadingUniforms> shadingBuf,
    StructuredBuffer<uint> lightGridWords,
    TSampler albedoSampler,
    Sampler2D<float4> lightmapSampler,
    uint cutoutLodFlags = 0u,
    uint sidecarLodMeta = 0u,
    float2 chainTileSpan = float2(1.0, 1.0))
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, BufferShadingUniformSource(shadingBuf), lightGridWords,
        albedoSampler, lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(),
        sidecarLodMeta, chainTileSpan);
}

public float4 shadeGeneralQuadPixel<TSampler : IGeneralAlbedoSampler>(
    GeneralQuad gq,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    float3 camRelPos,
    float3 sectionLocalPos,
    uint lightGridSlot,
    bool isDynamic,
    uint debugModeId,
    float elapsedSeconds,
    ShadingUniforms uShading,
    StructuredBuffer<uint> lightGridWords,
    TSampler albedoSampler,
    Sampler2D<float4> lightmapSampler,
    uint cutoutLodFlags = 0u,
    uint sidecarLodMeta = 0u,
    float2 chainTileSpan = float2(1.0, 1.0))
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, ValueShadingUniformSource(uShading), lightGridWords,
        albedoSampler, lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(),
        sidecarLodMeta, chainTileSpan);
}

public float4 shadeGeneralQuadPixel(
    GeneralQuad gq,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    float3 camRelPos,
    float3 sectionLocalPos,
    uint lightGridSlot,
    bool isDynamic,
    uint debugModeId,
    float elapsedSeconds,
    ShadingUniforms uShading,
    StructuredBuffer<uint> lightGridWords,
    Sampler2D<float4> albedoSampler,
    Sampler2D<float4> lightmapSampler,
    uint cutoutLodFlags = 0u,
    uint sidecarLodMeta = 0u,
    float2 chainTileSpan = float2(1.0, 1.0))
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, ValueShadingUniformSource(uShading), lightGridWords,
        SingleAlbedoSampler(albedoSampler), lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(),
        sidecarLodMeta, chainTileSpan);
}
