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
import common.frame_bindings;

// Shared GeneralQuad pixel shading routine for Stream 1 & Stream 2 (Spec 4.4 & 6.1),
// specialized by IShadingEnvironment and IGeneralLayerShadingPolicy.

// Alpha-safe local blur fallback for promoted Shell 0 (tag 1) leaves hitting transparent holes.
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

// Cohesive per-pixel geometric inputs for GeneralQuad shading.
public struct GeneralQuadPixelInput
{
    public float2 uv;
    public float2 duvDx;
    public float2 duvDy;
    public float3 camRelPos;
    public float3 sectionLocalPos;
};

// Compile-time shading environment letting engine passes read Set 0 buffers lazily
// (without pinning FrameUniforms/ShadingUniforms in VGPRs) while external Shader Pack
// callers bind their own explicit resources with zero Set 0 binding collisions.
public interface IShadingEnvironment
{
    ShadingUniforms loadShading();
    float3 getFogColorRgb();
    uint debugModeId();
    float elapsedSeconds();
    uint cutoutLodFlags();
    float lodFocalGain();
    bool netherEntityLight();
    float2 sampleLightGridSurfaceBSpline(uint lightGridSlot, float3 sectionLocalPos, float3 surfN);
    float2 sampleLightGridGeneralSmooth(uint lightGridSlot, float3 sectionLocalPos, float3 normal);
    float3 sampleLightmapRgb(float2 uv);
    float3 evalBakedVertexLitRgb(uint auxFlags, uint bakedShadeOrAux, float2 uv, bool isTri);
}

public struct EngineFrameShadingEnv : IShadingEnvironment
{
    public ShadingUniforms loadShading() { return uShading[0]; }
    public float3 getFogColorRgb() { return uShading[0].fogColor.rgb; }
    public uint debugModeId() { return uFrame[0].binAndDebug.y; }
    public float elapsedSeconds() { return uFrame[0].timingAndClip.x; }
    public uint cutoutLodFlags() { return decodeCutoutLodFlagsWord(uFrame[0].tuningParams.w); }
    public float lodFocalGain() { return decodeLodFocalGainWord(uFrame[0].tuningParams.z); }
    public bool netherEntityLight() { return (uFrame[0].binAndDebug.z & FRAME_FLAG_NETHER_ENTITY_LIGHT) != 0u; }

    public float2 sampleLightGridSurfaceBSpline(uint lightGridSlot, float3 sectionLocalPos, float3 surfN)
    {
        return sampleSurfaceBSpline3x3Light(uLightGridWords, lightGridSlot, sectionLocalPos, surfN, 0.0);
    }

    public float2 sampleLightGridGeneralSmooth(uint lightGridSlot, float3 sectionLocalPos, float3 normal)
    {
        return sampleGeneralQuadSmoothLight(uLightGridWords, lightGridSlot, sectionLocalPos, normal);
    }

    public float3 sampleLightmapRgb(float2 uv)
    {
        return uLightmap.SampleLevel(uv, 0.0).rgb;
    }

    public float3 evalBakedVertexLitRgb(uint auxFlags, uint bakedShadeOrAux, float2 uv, bool isTri)
    {
        return evalBakedVertexLitColor(auxFlags, bakedShadeOrAux, uv, isTri, uLightmap);
    }
}

public struct ExplicitShadingEnv : IShadingEnvironment
{
    public ShadingUniforms shading;
    public StructuredBuffer<uint> lightGridWords;
    public Sampler2D<float4> lightmapSampler;
    public uint debugMode;
    public float elapsed;
    public uint lodFlags;
    public float focalGain;
    public bool netherLight;

    public ShadingUniforms loadShading() { return shading; }
    public float3 getFogColorRgb() { return shading.fogColor.rgb; }
    public uint debugModeId() { return debugMode; }
    public float elapsedSeconds() { return elapsed; }
    public uint cutoutLodFlags() { return lodFlags; }
    public float lodFocalGain() { return focalGain; }
    public bool netherEntityLight() { return netherLight; }

    public float2 sampleLightGridSurfaceBSpline(uint lightGridSlot, float3 sectionLocalPos, float3 surfN)
    {
        return sampleSurfaceBSpline3x3Light(lightGridWords, lightGridSlot, sectionLocalPos, surfN, 0.0);
    }

    public float2 sampleLightGridGeneralSmooth(uint lightGridSlot, float3 sectionLocalPos, float3 normal)
    {
        return sampleGeneralQuadSmoothLight(lightGridWords, lightGridSlot, sectionLocalPos, normal);
    }

    public float3 sampleLightmapRgb(float2 uv)
    {
        return lightmapSampler.SampleLevel(uv, 0.0).rgb;
    }

    public float3 evalBakedVertexLitRgb(uint auxFlags, uint bakedShadeOrAux, float2 uv, bool isTri)
    {
        return evalBakedVertexLitColor(auxFlags, bakedShadeOrAux, uv, isTri, lightmapSampler);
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

// Fast Stream 2 First-Person Hand pixel shading helper with early alpha-cutoff reject BEFORE
// directional shading and lightmap sampling (eliminating redundant lightmap fetches on transparent
// outer-sleeve / glass-center pixels while remaining bit-identical to shadeGeneralQuadPixelCore).
public float4 shadeDynamicHandQuadPixel<
    TSampler : IGeneralAlbedoSampler,
    TEnv : IShadingEnvironment>(
    GeneralQuad gq,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    bool isOpaqueSlot,
    TEnv env,
    TSampler albedoSampler)
{
    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV,
        uv, duvDx, duvDy, texUv, dtexDx, dtexDy, true);
    let texSample = albedoSampler.sampleGrad(uv, duvDx, duvDy, texUv, dtexDx, dtexDy);
    let vertColor = unpackRgba8(gq.packedColor);
    let alpha = texSample.a * vertColor.a;

    if (!isOpaqueSlot)
    {
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let alphaCutoff = (cutoffMode == ALPHA_CUTOFF_NONE) ? 0.0
            : ((cutoffMode == ALPHA_CUTOFF_0_1) ? 0.1 : 0.5);
        if (alpha <= 0.0 || (alphaCutoff > 0.0 && alpha < alphaCutoff))
        {
            return float4(0.0, 0.0, 0.0, 0.0);
        }
    }

    let albedoRgb = (env.debugModeId() == DEBUG_MODE_WHITE_AO)
        ? float3(1.0, 1.0, 1.0)
        : (texSample.rgb * vertColor.rgb);

    let dirHint = getGeneralNormalDirHint(gq);
    var dynN = dirHint < 6u
        ? faceDirNormal(dirHint)
        : decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);
    let camRelPos = gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y;
    if (isGeneralDoubleSided(gq) && dot(dynN, camRelPos) > 0.0)
    {
        dynN = -dynN;
    }

    let shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : entityDualLightShade(dynN, env.netherEntityLight());
    var shadedRgb = applyDynamicOverlay(
        albedoRgb * shadeFactor,
        getGeneralOverlayFlags(gq),
        getGeneralWhiteFlashIntensity(gq),
        env.elapsedSeconds());
    let blockSkyLight = float2(
        float(gq.packedLight & 0xFFu),
        float((gq.packedLight >> 8u) & 0xFFu));
    shadedRgb *= env.sampleLightmapRgb(lightCoordsToLightmapUv(blockSkyLight));
    return float4(shadedRgb, alpha);
}

// Shared pixel shading routine for Stream 1 & Stream 2 GeneralQuads (Spec 4.4 & 6.1).
// Used by both blit_general and raster_translucent deferred K-buffer flush.
public float4 shadeGeneralQuadPixelCore<
    TSampler : IGeneralAlbedoSampler,
    TEnv : IShadingEnvironment,
    TLayerPolicy : IGeneralLayerShadingPolicy>(
    ResolvedGeneralQuad resolved,
    GeneralQuadPixelInput pixel,
    TEnv env,
    TSampler albedoSampler,
    TLayerPolicy policy)
{
    let gq = resolved.gq;
    let isDynamic = resolved.isDynamic;
    let lightGridSlot = resolved.lightGridSlot;
    let sidecarLodMeta = resolved.sidecarLodMeta;
    let chainTileSpan = resolved.chainTileSpan;
    let uv = pixel.uv;
    let duvDx = pixel.duvDx;
    let duvDy = pixel.duvDy;
    let camRelPos = pixel.camRelPos;
    let sectionLocalPos = pixel.sectionLocalPos;
    let debugModeId = env.debugModeId();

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
    let cutoutLodFlags = env.cutoutLodFlags();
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
        let lodFocalGain = env.lodFocalGain();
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
                let fogRgb = env.getFogColorRgb();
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
        let shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : entityDualLightShade(dynN, env.netherEntityLight());
        // Match MC 26.3 entity.fsh calculateFinalColor: apply overlay BEFORE lightmap.
        shadedRgb = applyDynamicOverlay(
            albedo.rgb * shadeFactor,
            getGeneralOverlayFlags(gq),
            getGeneralWhiteFlashIntensity(gq),
            env.elapsedSeconds());
        shadedRgb *= env.sampleLightmapRgb(lightCoordsToLightmapUv(blockSkyLight));
    }
    else
    {
        bool bakedEmissive = false;
        float2 blockSkyLight = float2(0.0, 0.0);
        float shadeFactor = 1.0;
        if (hasBakedVertexLight(gq))
        {
            bakedEmissive = isGeneralDirShadeDisabled(gq)
                || gq.auxFlags == 0xFFFFFFFFu
                || ((gq.auxFlags & 0x0F0F0F0Fu) == 0x0F0F0F0Fu);
            if (bakedEmissive)
            {
                litShadeRgb = env.evalBakedVertexLitRgb(gq.auxFlags, gq.bakedShadeOrAux, uv, isTri);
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
                    : env.sampleLightGridSurfaceBSpline(lightGridSlot, sectionLocalPos, surfN);
            }
        }
        else
        {
            shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : directionalShadeFromNormal(normal, env.loadShading());
            if (useGeneralSmoothLightGrid(gq))
            {
                blockSkyLight = isUniformLightState(lightGridSlot)
                    ? unpackUniformLightCoords(lightGridSlot)
                    : env.sampleLightGridGeneralSmooth(lightGridSlot, sectionLocalPos, normal);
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
            litShadeRgb = env.sampleLightmapRgb(lightCoordsToLightmapUv(blockSkyLight)) * shadeFactor;
        }
        shadedRgb = albedo.rgb * litShadeRgb;
    }

    shadedRgb = applyVanillaFog(shadedRgb, camRelPos, env.loadShading());

    return float4(shadedRgb, albedo.a);
}

// Public Shader Pack compatible convenience overload with explicit resource parameters.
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
    ResolvedGeneralQuad resolved = {
        gq, camRelPos, lightGridSlot, sidecarLodMeta, chainTileSpan, isDynamic
    };
    GeneralQuadPixelInput pixel = { uv, duvDx, duvDy, camRelPos, sectionLocalPos };
    ExplicitShadingEnv env = {
        uShading, lightGridWords, lightmapSampler, debugModeId, elapsedSeconds, cutoutLodFlags, 1.0, false
    };
    return shadeGeneralQuadPixelCore(
        resolved, pixel, env, SingleAlbedoSampler(albedoSampler), AllLayersShadingPolicy());
}
