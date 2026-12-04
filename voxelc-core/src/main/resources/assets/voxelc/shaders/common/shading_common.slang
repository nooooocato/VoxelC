module shading_common;

import common.config;
import common.v2_types;
import common.packing;
import common.light_sampling;
import common.material_eval;
import common.quad_math;
import common.lod_profile_table;
import common.cutout_lod;

// Unified directional shading, fog, dynamic overlays, debug colors, tone mapping,
// and shared shadeGeneralQuadPixel helper for blit_general & raster_translucent (Spec 6.1).

public int3 faceNormalIvec(uint dir)
{
    switch (dir)
    {
        case 0u: return int3(1, 0, 0);
        case 1u: return int3(-1, 0, 0);
        case 2u: return int3(0, 1, 0);
        case 3u: return int3(0, -1, 0);
        case 4u: return int3(0, 0, 1);
        default: return int3(0, 0, -1);
    }
}

public float3 faceDirNormal(uint dir)
{
    return float3(faceNormalIvec(dir));
}

public float directionalShade(uint dir, ShadingUniforms uShading)
{
    switch (dir)
    {
        case 0u: return uShading.shadeXY.x;
        case 1u: return uShading.shadeXY.y;
        case 2u: return uShading.shadeXY.z;
        case 3u: return uShading.shadeXY.w;
        case 4u: return uShading.shadeZAndDepth.x;
        default: return uShading.shadeZAndDepth.y;
    }
}

public float directionalShadeFromNormal(float3 n, ShadingUniforms uShading)
{
    let n2 = n * n;
    let sx = n.x >= 0.0 ? uShading.shadeXY.x : uShading.shadeXY.y;
    let sy = n.y >= 0.0 ? uShading.shadeXY.z : uShading.shadeXY.w;
    let sz = n.z >= 0.0 ? uShading.shadeZAndDepth.x : uShading.shadeZAndDepth.y;
    return clamp(n2.x * sx + n2.y * sy + n2.z * sz, uShading.shadeZAndDepth.w, 1.0);
}

// Exact Minecraft 26.3 light.glsl minecraft_mix_light formula for dynamic entities.
public float entityDualLightShade(float3 n)
{
    let light0 = normalize(float3(0.2, 1.0, -0.7));
    let light1 = normalize(float3(-0.2, 1.0, 0.7));
    let d0 = max(0.0, dot(n, light0));
    let d1 = max(0.0, dot(n, light1));
    return min(1.0, (d0 + d1) * 0.6 + 0.4);
}

public float linearFogValue(float dist, float fogStart, float fogEnd)
{
    if (dist <= fogStart)
    {
        return 0.0;
    }
    if (dist >= fogEnd)
    {
        return 1.0;
    }
    let span = max(fogEnd - fogStart, 1e-4);
    return saturate((dist - fogStart) / span);
}

// Matches Minecraft 26.3 fog.glsl: spherical distance for environmental fog,
// cylindrical max(length(xz), abs(y)) distance for render-distance fog.
public float3 applyVanillaFog(float3 rgb, float3 camRelPos, ShadingUniforms uShading)
{
    let sphericalDist = length(camRelPos);
    let cylindricalDist = max(length(camRelPos.xz), abs(camRelPos.y));
    let envFog = fast_half(linearFogValue(sphericalDist, uShading.fogDistances.x, uShading.fogDistances.y));
    let renderFog = fast_half(linearFogValue(cylindricalDist, uShading.fogDistances.z, uShading.fogDistances.w));
    let fogFactor = max(envFog, renderFog);
    let fogRgb = fast_half3(uShading.fogColor.rgb);
    let fogAlpha = fast_half(uShading.fogColor.a);
    return float3(lerp(fast_half3(rgb), fogRgb, fogFactor * fogAlpha));
}

// Stream 2 overlayFlags: bit 0 HURT_FLASH, bit 1 WHITE_FLASH, bit 2 ENCHANT_GLINT,
// [7:4] white-flash intensity 0..15 (Spec 2.4).
public float3 applyDynamicOverlay(float3 color, uint overlayFlags, float elapsedSeconds)
{
    var result = color;
    if ((overlayFlags & 0x1u) != 0u)
    {
        result = lerp(result, float3(1.0, 0.0, 0.0), 0.45);
    }
    if ((overlayFlags & 0x2u) != 0u)
    {
        let intensity = float((overlayFlags >> 4u) & 0xFu) * (1.0 / 15.0);
        result = lerp(result, float3(1.0, 1.0, 1.0), intensity);
    }
    if ((overlayFlags & 0x4u) != 0u)
    {
        let pulse = 0.25 + 0.15 * sin(elapsedSeconds * 4.0);
        result = saturate(result + float3(0.55, 0.20, 0.90) * pulse);
    }
    return result;
}

public float3 hashMaterialColor(uint materialId)
{
    uint h = materialId * 747796405u + 2891336453u;
    h = ((h >> ((h >> 28u) + 4u)) ^ h) * 277803737u;
    h = (h >> 22u) ^ h;
    return float3(
        float(h & 0xFFu),
        float((h >> 8u) & 0xFFu),
        float((h >> 16u) & 0xFFu)
    ) * (1.0 / 255.0);
}

public uint dynamicStableHash(uint id)
{
    uint x = id ^ 0x9E3779B9u;
    x = (x ^ (x >> 16u)) * 0x85EBCA6Bu;
    x = (x ^ (x >> 13u)) * 0xC2B2AE35u;
    return x ^ (x >> 16u);
}

public float3 acesFilmicToneMap(float3 x)
{
    let a = 2.51;
    let b = 0.03;
    let c = 2.43;
    let d = 0.59;
    let e = 0.14;
    return saturate((x * (a * x + b)) / (x * (c * x + d) + e));
}

void waveBroadcastGeneralQuad(inout GeneralQuad gq)
{
    gq.origin = WaveReadLaneFirst(gq.origin);
    gq.packedMeta = WaveReadLaneFirst(gq.packedMeta);
    gq.edgeU = WaveReadLaneFirst(gq.edgeU);
    gq.packedColor = WaveReadLaneFirst(gq.packedColor);
    gq.edgeV = WaveReadLaneFirst(gq.edgeV);
    gq.packedLight = WaveReadLaneFirst(gq.packedLight);
    gq.uvOrigin = WaveReadLaneFirst(gq.uvOrigin);
    gq.uvAxisU = WaveReadLaneFirst(gq.uvAxisU);
    gq.uvAxisV = WaveReadLaneFirst(gq.uvAxisV);
    gq.bakedShadeOrAux = WaveReadLaneFirst(gq.bakedShadeOrAux);
    gq.auxFlags = WaveReadLaneFirst(gq.auxFlags);
}

// Raw GeneralQuad metadata lookup without section origin or chain-stretch evaluation (used by alpha pruning).
public GeneralQuad resolveRawGeneralQuadForPrim(
    uint primId,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    out bool isDynamic)
{
    isDynamic = unpackPrimStreamType(primId) == PRIM_STREAM_DYNAMIC_GENERAL;
    if (isDynamic)
    {
        return dynamicGeneralQuads[unpackPrimDynamicIndex(primId)];
    }
    let meta = sectionMetas[unpackPrimOwnerSlot(primId)];
    return staticGeneralQuads[meta.generalQuadOffset + unpackPrimLocalIndex(primId)];
}

public struct TranslucentAlphaMeta
{
    public float2 uvOrigin;
    public float2 uvAxisU;
    public float2 uvAxisV;
    public float2 tileSpan;
    public float vertAlpha;
    public float minAlpha;
    public uint texHandle;
    public uint animSlot;
    public uint flags; // [0] isDyn, [1] tileRepeat, [2] applyUvBounds, [3] needsAlphaPrune
};

public TranslucentAlphaMeta resolveTranslucentAlphaMetaWarp(
    uint primId,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    StructuredBuffer<MaterialEntry> materials)
{
    TranslucentAlphaMeta metaOut;
    if (WaveIsFirstLane())
    {
        bool isDynamic = false;
        let gq = resolveRawGeneralQuadForPrim(
            primId, sectionMetas, staticGeneralQuads, dynamicGeneralQuads, isDynamic);
        let tileRepeat = !isDynamic && useGeneralSmoothLightGrid(gq) && (gq.bakedShadeOrAux & 0xFFFFu) != 0u;
        let tileSpan = tileRepeat
            ? float2(float(gq.bakedShadeOrAux & 0xFFu), float((gq.bakedShadeOrAux >> 8u) & 0xFFu))
            : float2(1.0, 1.0);
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let minAlpha = cutoffMode == ALPHA_CUTOFF_NONE
            ? (1.0 / 255.0)
            : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
        let matBinding = resolveGeneralMaterialBinding(gq, materials);
        let needsAlphaPrune = !isGeneralTranslucentOpaqueAlpha(gq);
        metaOut.uvOrigin = gq.uvOrigin;
        metaOut.uvAxisU = gq.uvAxisU;
        metaOut.uvAxisV = gq.uvAxisV;
        metaOut.tileSpan = tileSpan;
        metaOut.vertAlpha = float((gq.packedColor >> 24u) & 0xFFu) / 255.0;
        metaOut.minAlpha = minAlpha;
        metaOut.texHandle = matBinding.texHandle;
        metaOut.animSlot = matBinding.animSlot;
        metaOut.flags = (isDynamic ? 1u : 0u)
            | (tileRepeat ? 2u : 0u)
            | 4u
            | (needsAlphaPrune ? 8u : 0u);
    }
    metaOut.uvOrigin = WaveReadLaneFirst(metaOut.uvOrigin);
    metaOut.uvAxisU = WaveReadLaneFirst(metaOut.uvAxisU);
    metaOut.uvAxisV = WaveReadLaneFirst(metaOut.uvAxisV);
    metaOut.tileSpan = WaveReadLaneFirst(metaOut.tileSpan);
    metaOut.vertAlpha = WaveReadLaneFirst(metaOut.vertAlpha);
    metaOut.minAlpha = WaveReadLaneFirst(metaOut.minAlpha);
    metaOut.texHandle = WaveReadLaneFirst(metaOut.texHandle);
    metaOut.animSlot = WaveReadLaneFirst(metaOut.animSlot);
    metaOut.flags = WaveReadLaneFirst(metaOut.flags);
    return metaOut;
}

public bool isTranslucentAlphaPruneRequired(TranslucentAlphaMeta meta)
{
    return (meta.flags & 8u) != 0u;
}

public float sampleTranslucentAlpha<TSampler : IGeneralAlbedoSampler>(
    TranslucentAlphaMeta meta,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    TSampler albedoSampler)
{
    var evalUv = uv;
    var evalDuvDx = duvDx;
    var evalDuvDy = duvDy;
    if ((meta.flags & 2u) != 0u)
    {
        evalUv = frac(uv * meta.tileSpan);
        evalDuvDx = duvDx * meta.tileSpan;
        evalDuvDy = duvDy * meta.tileSpan;
    }
    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        meta.uvOrigin, meta.uvAxisU, meta.uvAxisV, evalUv, evalDuvDx, evalDuvDy,
        texUv, dtexDx, dtexDy, (meta.flags & 4u) != 0u);
    return albedoSampler.sampleGrad(
        evalUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy).a * meta.vertAlpha;
}

// Resolves a Stream 1 or Stream 2 GeneralQuad, its camera-relative origin, its LightGrid slot,
// and on-demand StaticGeneralLodSidecar.lodMeta + stretched chainTileSpan (triple-guarded for Stream 2 safety).
public GeneralQuad resolveGeneralQuadForPrim(
    uint primId,
    FrameUniforms frame,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    StructuredBuffer<StaticGeneralLodSidecar> staticGeneralLodSidecars,
    out bool isDynamic,
    out float3 originCamRel,
    out uint lightGridSlot,
    out uint sidecarLodMeta,
    out float2 chainTileSpan)
{
    isDynamic = unpackPrimStreamType(primId) == PRIM_STREAM_DYNAMIC_GENERAL;
    sidecarLodMeta = 0u;
    chainTileSpan = float2(1.0, 1.0);
    if (isDynamic)
    {
        let dynGq = dynamicGeneralQuads[unpackPrimDynamicIndex(primId)];
        originCamRel = dynGq.origin;
        lightGridSlot = 0u;
        return dynGq;
    }
    let slot = unpackPrimOwnerSlot(primId);
    let meta = sectionMetas[slot];
    let globalIdx = meta.generalQuadOffset + unpackPrimLocalIndex(primId);
    var gq = staticGeneralQuads[globalIdx];
    lightGridSlot = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : meta.lightGridSlot;
    let secDelta = meta.sectionCoord - frame.camSectionAndSlots.xyz;
    let secOriginCamRel = float3(secDelta) * 16.0 - frame.camFracAndMaxDist.xyz;
    let baseOriginCamRel = secOriginCamRel + gq.origin;
    originCamRel = baseOriginCamRel;
    if (!isDynamic && hasGeneralLodSidecar(gq))
    {
        let sidecar = staticGeneralLodSidecars[globalIdx];
        sidecarLodMeta = sidecar.lodMeta;
        let pid = getSidecarLodProfileIdFromMeta(sidecarLodMeta);
        let lodFlags = decodeFrameCutoutLodFlags(frame);
        let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
        if (pid != CUTOUT_LOD_PROTECTED
            && isSidecarCanStretch(sidecar)
            && (lodFlags & requiredFlags) == requiredFlags)
        {
            let profile = getLodProfile(pid);
            if ((profile.actionAndDist.x & (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
                == (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
            {
                let elevGain = evalSectionLodElevGain(secOriginCamRel);
                var stretchedOriginCamRel = baseOriginCamRel;
                var stretchedEdgeU = gq.edgeU;
                var stretchedEdgeV = gq.edgeV;
                uint2 spanU2 = uint2(1u, 1u);
                if (evalChain1dLodStretch(
                        profile, slot, gq, sidecar, elevGain, baseOriginCamRel,
                        stretchedOriginCamRel, stretchedEdgeU, stretchedEdgeV, spanU2))
                {
                    gq.origin += (stretchedOriginCamRel - baseOriginCamRel);
                    gq.edgeU = stretchedEdgeU;
                    gq.edgeV = stretchedEdgeV;
                    originCamRel = stretchedOriginCamRel;
                    chainTileSpan = float2(float(spanU2.x), float(spanU2.y));
                }
            }
        }
    }
    return gq;
}

// Uniform-warp fast path for GeneralQuad metadata without recomputing inverse screen homography.
// When all active lanes share primId, evaluates lookup once on lane 0 and broadcasts via WaveReadLaneFirst.
public GeneralQuad resolveGeneralQuadCoalesced(
    uint primId,
    FrameUniforms frame,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    StructuredBuffer<StaticGeneralLodSidecar> staticGeneralLodSidecars,
    out bool isDynamic,
    out float3 originCamRel,
    out uint lightGridSlot,
    out uint sidecarLodMeta,
    out float2 chainTileSpan)
{
    GeneralQuad gq;
    uint isDynU = 0u;
    let allEqual = WaveActiveAllEqual(primId);
    if (!allEqual || WaveIsFirstLane())
    {
        gq = resolveGeneralQuadForPrim(
            primId, frame, sectionMetas, staticGeneralQuads, dynamicGeneralQuads, staticGeneralLodSidecars,
            isDynamic, originCamRel, lightGridSlot, sidecarLodMeta, chainTileSpan);
        isDynU = isDynamic ? 1u : 0u;
    }
    if (allEqual)
    {
        waveBroadcastGeneralQuad(gq);
        isDynamic = WaveReadLaneFirst(isDynU) != 0u;
        originCamRel = WaveReadLaneFirst(originCamRel);
        lightGridSlot = WaveReadLaneFirst(lightGridSlot);
        sidecarLodMeta = WaveReadLaneFirst(sidecarLodMeta);
        chainTileSpan = WaveReadLaneFirst(chainTileSpan);
    }
    return gq;
}

// Single-instance GeneralQuad metadata + inverse screen homography resolution.
// Callers (e.g. blit_general) handle wave-uniform WaveActiveAllEqual(primId) + WaveReadLaneFirst
// around this call so resolveGeneralQuadForPrim and computeInvScreenHomography are instantiated once.
public GeneralQuad resolveGeneralQuadAndInvH(
    uint primId,
    FrameUniforms frame,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    StructuredBuffer<StaticGeneralLodSidecar> staticGeneralLodSidecars,
    float2 viewportSize,
    out bool isDynamic,
    out float3 originCamRel,
    out uint lightGridSlot,
    out uint sidecarLodMeta,
    out float2 chainTileSpan,
    out float3 invH0,
    out float3 invH1,
    out float3 invH2)
{
    let gq = resolveGeneralQuadForPrim(
        primId, frame, sectionMetas, staticGeneralQuads, dynamicGeneralQuads, staticGeneralLodSidecars,
        isDynamic, originCamRel, lightGridSlot, sidecarLodMeta, chainTileSpan);
    computeInvScreenHomography(
        originCamRel, gq.edgeU, gq.edgeV, frame.camRelViewProj, viewportSize,
        invH0, invH1, invH2);
    return gq;
}

// Minimal albedo sampler abstraction so bindless (texSlot == 0u ? uBlockAtlas : g_Textures[...])
// branches only at the texture fetch site instead of duplicating entire shading routines.
public interface IGeneralAlbedoSampler
{
    float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy);
    float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level);
}

public struct SingleAlbedoSampler : IGeneralAlbedoSampler
{
    public Sampler2D<float4> albedoSampler;

    public float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return albedoSampler.SampleGrad(texUv, dtexDx, dtexDy);
    }

    public float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        return albedoSampler.SampleLevel(texUv, level);
    }
}

public float4 sampleGeneralAlbedoGrad(
    uint texSlot,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> bindlessTextures[],
    float2 texUv,
    float2 dtexDx,
    float2 dtexDy)
{
    return texSlot == 0u
        ? blockAtlas.SampleGrad(texUv, dtexDx, dtexDy)
        : bindlessTextures[NonUniformResourceIndex(texSlot)].SampleGrad(texUv, dtexDx, dtexDy);
}

public float4 sampleGeneralAlbedoLevel(
    uint texSlot,
    Sampler2D<float4> blockAtlas,
    Sampler2D<float4> bindlessTextures[],
    float2 texUv,
    float level)
{
    return texSlot == 0u
        ? blockAtlas.SampleLevel(texUv, level)
        : bindlessTextures[NonUniformResourceIndex(texSlot)].SampleLevel(texUv, level);
}

// Alpha-safe local blur fallback for promoted Shell 0 (tag 1) leaves hitting transparent holes.
// Averages only opaque (alpha >= 0.5) sprite-clamped mip-0 taps with a distance-ramped radius so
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
    if (weightSum > 0.0)
    {
        return rgbSum / weightSum;
    }
    let centerSample = albedoSampler.sampleLevel(
        float2(0.5, 0.5), gq.uvOrigin + 0.5 * (gq.uvAxisU + gq.uvAxisV), 0.0);
    if (centerSample.a >= alphaThreshold)
    {
        return centerSample.rgb;
    }
    let mipScale = lerp(0.14, 0.26, blurT);
    let localTexUv = gq.uvOrigin + safeUv.x * gq.uvAxisU + safeUv.y * gq.uvAxisV;
    return albedoSampler.sampleGrad(
        safeUv, float2(mipScale, 0.0), float2(0.0, mipScale),
        localTexUv, mipScale * gq.uvAxisU, mipScale * gq.uvAxisV).rgb;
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
}

public struct OpaqueAndCutoutLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = true;
    public static const bool kIncludeTranslucentSolidify = false;
}

public struct TranslucentOnlyLayerPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = false;
    public static const bool kIncludeTranslucentSolidify = true;
}

public struct AllLayersShadingPolicy : IGeneralLayerShadingPolicy
{
    public static const bool kIncludeCutoutFallback = true;
    public static const bool kIncludeTranslucentSolidify = true;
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
    float2 chainTileSpan = float2(1.0, 1.0))
{
    let dirHint = getGeneralNormalDirHint(gq);
    let normal = dirHint < 6u
        ? faceDirNormal(dirHint)
        : decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);

    var evalUv = uv;
    var evalDuvDx = duvDx;
    var evalDuvDy = duvDy;
    let hasTileRepeat = !isDynamic && useGeneralSmoothLightGrid(gq) && (gq.bakedShadeOrAux & 0xFFFFu) != 0u;
    let isStretchedChain = !isDynamic && (chainTileSpan.x > 1.0 || chainTileSpan.y > 1.0);
    if (hasTileRepeat || isStretchedChain)
    {
        let baseSpan = hasTileRepeat
            ? float2(float(gq.bakedShadeOrAux & 0xFFu), float((gq.bakedShadeOrAux >> 8u) & 0xFFu))
            : float2(1.0, 1.0);
        let tileSpan = baseSpan * (isStretchedChain ? chainTileSpan : float2(1.0, 1.0));
        evalUv = frac(uv * tileSpan);
        evalDuvDx = duvDx * tileSpan;
        evalDuvDy = duvDy * tileSpan;
    }

    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, evalUv, evalDuvDx, evalDuvDy,
        texUv, dtexDx, dtexDy, !isStretchedChain);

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
                kLodGlobalTuning.foliageHoleBlurNearDist,
                kLodGlobalTuning.foliageHoleBlurFarDist);
            texSample.rgb = sampleCutoutShellHoleFallbackRgb(
                gq, evalUv, foliageBlurT, cutoutThreshold, albedoSampler);
        }
        else if (TLayerPolicy.kIncludeTranslucentSolidify
            && getGeneralRenderLayer(gq) == RENDER_LAYER_TRANSLUCENT
            && isSidecarSolidifyPreblendMeta(sidecarLodMeta)
            && (profileActions & LOD_ACTION_TRANSLUCENT_TO_OPAQUE) != 0u)
        {
            let elevGain = evalCutoutLodVerticalGain(camRelPos, dot(camRelPos, camRelPos));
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
        let shadeFactor = isGeneralDirShadeDisabled(gq) ? 1.0 : entityDualLightShade(dynN);
        // Match MC 26.3 entity.fsh calculateFinalColor: apply overlay BEFORE lightmap.
        shadedRgb = applyDynamicOverlay(albedo.rgb * shadeFactor, getGeneralOverlayFlags(gq), elapsedSeconds);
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
    uint sidecarLodMeta = 0u)
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, BufferShadingUniformSource(shadingBuf), lightGridWords,
        albedoSampler, lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(), sidecarLodMeta);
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
    uint sidecarLodMeta = 0u)
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, ValueShadingUniformSource(uShading), lightGridWords,
        albedoSampler, lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(), sidecarLodMeta);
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
    uint sidecarLodMeta = 0u)
{
    return shadeGeneralQuadPixelCore(
        gq, uv, duvDx, duvDy, camRelPos, sectionLocalPos, lightGridSlot, isDynamic,
        debugModeId, elapsedSeconds, ValueShadingUniformSource(uShading), lightGridWords,
        SingleAlbedoSampler(albedoSampler), lightmapSampler, cutoutLodFlags, AllLayersShadingPolicy(),
        sidecarLodMeta);
}
