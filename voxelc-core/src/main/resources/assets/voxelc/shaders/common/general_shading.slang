module general_shading;

import common.config;
import common.v2_types;
import common.packing;
import common.light_sampling;
import common.material_eval;
import common.lighting_fog;
import common.general_quad_resolve;
import common.frame_bindings;

// Shared GeneralQuad pixel shading routine for Stream 1 & Stream 2 (Spec 4.4 & 6.1),
// specialized by IShadingEnvironment and IGeneralLayerShadingPolicy.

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
    uint loadMaterialPbrClass(uint materialId);
}

public struct EngineFrameShadingEnv : IShadingEnvironment
{
    public ShadingUniforms loadShading() { return uShading; }
    public float3 getFogColorRgb() { return uShading.fogColor.rgb; }
    public uint debugModeId() { return uFrame.binAndDebug.y; }
    public float elapsedSeconds() { return uFrame.timingAndClip.x; }
    public uint cutoutLodFlags() { return decodeCutoutLodFlagsWord(uFrame.tuningParams.w); }
    public float lodFocalGain() { return decodeLodFocalGainWord(uFrame.tuningParams.z); }
    public bool netherEntityLight() { return (uFrame.binAndDebug.z & FRAME_FLAG_NETHER_ENTITY_LIGHT) != 0u; }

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

    public uint loadMaterialPbrClass(uint materialId)
    {
        return getMaterialPbrClass(uMaterials[materialId]);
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

    public uint loadMaterialPbrClass(uint materialId)
    {
        return MAT_CLASS_DEFAULT;
    }
}

// Compile-time layer specialization so Bin 0 (blit_general) and Bin 1 (raster_translucent)
// eliminate unreachable cutout/translucent branches and extra texture samples during SPIR-V->ISA DCE.
public interface IGeneralLayerShadingPolicy
{
    static const bool kAllowCutoutHoleFillPorosity;
}

public struct OpaqueAndCutoutLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kAllowCutoutHoleFillPorosity = true;
}

public struct TranslucentOnlyLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kAllowCutoutHoleFillPorosity = false;
}

public struct AllLayersShadingPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kAllowCutoutHoleFillPorosity = true;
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
    let uv = clamp(pixel.uv, float2(0.0, 0.0), float2(0.9999, 0.9999));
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
    let hasTileRepeat = hasGeneralTileRepeat(gq);
    if (hasTileRepeat)
    {
        let tileSpan = float2(
            float(max(gq.bakedShadeOrAux & 0xFFu, 1u)),
            float(max((gq.bakedShadeOrAux >> 8u) & 0xFFu, 1u)));
        evalUv = frac(uv * tileSpan);
        evalDuvDx = duvDx * tileSpan;
        evalDuvDy = duvDy * tileSpan;
    }

    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, evalUv, evalDuvDx, evalDuvDy,
        texUv, dtexDx, dtexDy, !hasTileRepeat);

    var texSample = albedoSampler.sampleGrad(
        evalUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy);
    let rawVertColor = unpackRgba8(gq.packedColor);
    let vertAlpha = (!isDynamic && getGeneralRenderLayer(gq) != RENDER_LAYER_TRANSLUCENT)
        ? 1.0
        : rawVertColor.a;
    let vertColor = float4(rawVertColor.rgb, vertAlpha);
    // Evaluate Shell-0 filled-hole flag before lighting so float4 texSample dies immediately (0 B local mem).
    let isShell0FilledHole = TLayerPolicy.kAllowCutoutHoleFillPorosity
        && !isDynamic
        && isGeneralShell0Canopy(gq)
        && (getGeneralAlphaCutoffMode(gq) == ALPHA_CUTOFF_0_5)
        && (texSample.a < 0.5);
    let albedo = debugModeId == DEBUG_MODE_WHITE_AO
        ? float4(1.0, 1.0, 1.0, texSample.a * vertColor.a)
        : (texSample * vertColor);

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
        // Route canopy hole darkening & Shell-1 backplate AO strictly into CanvasSurface.ao (never albedo.rgb).
        var surfaceAo = 1.0;
        if (TLayerPolicy.kAllowCutoutHoleFillPorosity)
        {
            let hasShell1Backplate = isGeneralShell1Backplate(gq);
            let isSolidifiedFoliage = (env.loadMaterialPbrClass(getGeneralMaterialId(gq)) == MAT_CLASS_FOLIAGE)
                && (getGeneralRenderLayer(gq) == RENDER_LAYER_OPAQUE);
            surfaceAo = (hasShell1Backplate || isShell0FilledHole || isSolidifiedFoliage) ? 0.50 : 1.0;
        }
        shadedRgb = albedo.rgb * litShadeRgb * surfaceAo;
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
    float2 chainTileSpan = float2(1.0, 1.0))
{
    ResolvedGeneralQuad resolved = {
        gq, camRelPos, lightGridSlot, chainTileSpan, isDynamic
    };
    GeneralQuadPixelInput pixel = { uv, duvDx, duvDy, camRelPos, sectionLocalPos };
    ExplicitShadingEnv env = {
        uShading, lightGridWords, lightmapSampler, debugModeId, elapsedSeconds, cutoutLodFlags, 1.0, false
    };
    return shadeGeneralQuadPixelCore(
        resolved, pixel, env, SingleAlbedoSampler(albedoSampler), AllLayersShadingPolicy());
}
