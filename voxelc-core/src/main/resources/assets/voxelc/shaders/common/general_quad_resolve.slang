module general_quad_resolve;

import common.v2_types;
import common.material_eval;
import common.quad_math;
import common.lod_profile_table;
import common.chain_lod;

// Shared GeneralQuad lookup, wave broadcast, translucent Stage-2 alpha metadata resolution,
// on-demand StaticGeneralLodSidecar loading, and screen-to-plane homography inversion.

public interface IGeneralAlbedoSampler
{
    float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy);
    float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level);
}

public interface ITranslucentAlphaSampler
{
    float sampleAlphaGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy);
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

public void waveBroadcastGeneralQuad(inout GeneralQuad gq)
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
    public float effectiveMinAlpha;
    public uint texHandle;
    public uint animSlot;
    public uint flags; // [0] tileRepeat, [1] needsAlphaPrune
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
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let minAlpha = cutoffMode == ALPHA_CUTOFF_NONE
            ? (1.0 / 255.0)
            : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
        let vertAlpha = float((gq.packedColor >> 24u) & 0xFFu) / 255.0;
        let matBinding = resolveGeneralMaterialBinding(gq, materials);
        let needsAlphaPrune = !isGeneralTranslucentOpaqueAlpha(gq);
        metaOut.effectiveMinAlpha = minAlpha / max(vertAlpha, 1e-6);
        metaOut.texHandle = matBinding.texHandle;
        metaOut.animSlot = matBinding.animSlot;
        metaOut.flags = (tileRepeat ? 1u : 0u) | (needsAlphaPrune ? 2u : 0u);
    }
    metaOut.effectiveMinAlpha = WaveReadLaneFirst(metaOut.effectiveMinAlpha);
    metaOut.texHandle = WaveReadLaneFirst(metaOut.texHandle);
    metaOut.animSlot = WaveReadLaneFirst(metaOut.animSlot);
    metaOut.flags = WaveReadLaneFirst(metaOut.flags);
    return metaOut;
}

public bool isTranslucentAlphaPruneRequired(TranslucentAlphaMeta meta)
{
    return (meta.flags & 2u) != 0u;
}

public float sampleTranslucentAlpha<TSampler : ITranslucentAlphaSampler>(
    uint primId,
    TranslucentAlphaMeta meta,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    TSampler alphaSampler)
{
    bool isDynamic = false;
    let gq = resolveRawGeneralQuadForPrim(
        primId, sectionMetas, staticGeneralQuads, dynamicGeneralQuads, isDynamic);
    var evalUv = uv;
    var evalDuvDx = duvDx;
    var evalDuvDy = duvDy;
    if ((meta.flags & 1u) != 0u)
    {
        let tileSpan = float2(
            float(gq.bakedShadeOrAux & 0xFFu),
            float((gq.bakedShadeOrAux >> 8u) & 0xFFu));
        evalUv = frac(uv * tileSpan);
        evalDuvDx = duvDx * tileSpan;
        evalDuvDy = duvDy * tileSpan;
    }
    float2 texUv;
    float2 dtexDx;
    float2 dtexDy;
    evalAffineUvAndDerivs(
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, evalUv, evalDuvDx, evalDuvDy,
        texUv, dtexDx, dtexDy, true);
    return alphaSampler.sampleAlphaGrad(
        evalUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy);
}

public interface IChainStretchResolvePolicy
{
    static const bool kEnableChainStretch;
}

public struct EnableChainStretchPolicy : IChainStretchResolvePolicy
{
    public static const bool kEnableChainStretch = true;
}

public struct NoChainStretchPolicy : IChainStretchResolvePolicy
{
    public static const bool kEnableChainStretch = false;
}

// Resolves a Stream 1 or Stream 2 GeneralQuad, its camera-relative origin, its LightGrid slot,
// and on-demand StaticGeneralLodSidecar.lodMeta + stretched chainTileSpan (triple-guarded for Stream 2 safety).
public GeneralQuad resolveGeneralQuadForPrim<TChainPolicy : IChainStretchResolvePolicy>(
    uint primId,
    FrameUniforms frame,
    StructuredBuffer<SectionMeta> sectionMetas,
    StructuredBuffer<GeneralQuad> staticGeneralQuads,
    StructuredBuffer<GeneralQuad> dynamicGeneralQuads,
    StructuredBuffer<StaticGeneralLodSidecar> staticGeneralLodSidecars,
    TChainPolicy chainPolicy,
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
        chainTileSpan = float2(getSidecarGreedySpanFromMeta(sidecarLodMeta));
        if (TChainPolicy.kEnableChainStretch)
        {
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
                    let elevGain = evalSectionLodElevGain(secOriginCamRel) * decodeFrameLodFocalGain(frame);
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
                        chainTileSpan *= float2(float(spanU2.x), float(spanU2.y));
                    }
                }
            }
        }
    }
    return gq;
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
    return resolveGeneralQuadForPrim(
        primId, frame, sectionMetas, staticGeneralQuads, dynamicGeneralQuads,
        staticGeneralLodSidecars, EnableChainStretchPolicy(),
        isDynamic, originCamRel, lightGridSlot, sidecarLodMeta, chainTileSpan);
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
