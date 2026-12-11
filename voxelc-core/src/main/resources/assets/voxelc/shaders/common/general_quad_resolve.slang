module general_quad_resolve;

import common.v2_types;
import common.material_eval;
import common.quad_math;
import common.lod_profile_table;
import common.chain_lod;
import common.frame_bindings;

// Shared GeneralQuad lookup, wave broadcast, translucent Stage-2 alpha metadata resolution,
// on-demand StaticGeneralLodSidecar loading, and screen-to-plane homography inversion.
// Reads persistent Set 0 arena buffers directly from common.frame_bindings.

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

public struct SingleAlbedoSampler : IGeneralAlbedoSampler, ITranslucentAlphaSampler
{
    public Sampler2D<float4> albedoSampler;

    public float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return albedoSampler.SampleGrad(texUv, dtexDx, dtexDy);
    }

    public float sampleAlphaGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return albedoSampler.SampleGrad(texUv, dtexDx, dtexDy).a;
    }

    public float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        return albedoSampler.SampleLevel(texUv, level);
    }
}

public struct ResolvedGeneralQuad
{
    public GeneralQuad gq;
    public float3 originCamRel;
    public uint lightGridSlot;
    public uint sidecarLodMeta;
    public float2 chainTileSpan;
    public bool isDynamic;
};

public struct ScreenInvHomography
{
    public float3 row0;
    public float3 row1;
    public float3 row2;
};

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

public void waveBroadcastResolvedQuad(
    inout ResolvedGeneralQuad resolved,
    inout ScreenInvHomography invH)
{
    waveBroadcastGeneralQuad(resolved.gq);
    resolved.isDynamic = WaveReadLaneFirst(resolved.isDynamic ? 1u : 0u) != 0u;
    resolved.originCamRel = WaveReadLaneFirst(resolved.originCamRel);
    resolved.lightGridSlot = WaveReadLaneFirst(resolved.lightGridSlot);
    resolved.sidecarLodMeta = WaveReadLaneFirst(resolved.sidecarLodMeta);
    resolved.chainTileSpan = WaveReadLaneFirst(resolved.chainTileSpan);
    invH.row0 = WaveReadLaneFirst(invH.row0);
    invH.row1 = WaveReadLaneFirst(invH.row1);
    invH.row2 = WaveReadLaneFirst(invH.row2);
}

// Raw GeneralQuad metadata lookup without section origin or chain-stretch evaluation
// (shared by raster_larrabee cutout and raster_translucent alpha pruning).
public GeneralQuad resolveRawGeneralQuadForPrim(uint2 payload40, out bool isDynamic)
{
    isDynamic = unpackPayloadStreamType(payload40.y) == PRIM_STREAM_DYNAMIC_GENERAL;
    if (isDynamic)
    {
        return uDynamicGeneralQuads[unpackPayloadDynamicIndex(payload40.x)];
    }
    let meta = uSectionMetas[unpackPayloadOwnerSlot(payload40.x, payload40.y)];
    return uStaticGeneralQuads[meta.generalQuadOffset + unpackPayloadLocalIndex(payload40.x)];
}

public struct TranslucentAlphaMeta
{
    public float effectiveMinAlpha;
    public uint texHandle;
    public uint animSlot;
    public uint flags; // [0] tileRepeat, [1] needsAlphaPrune
};

public TranslucentAlphaMeta resolveTranslucentAlphaMetaWarp(uint2 payload40)
{
    TranslucentAlphaMeta metaOut;
    if (WaveIsFirstLane())
    {
        bool isDynamic = false;
        let gq = resolveRawGeneralQuadForPrim(payload40, isDynamic);
        let tileRepeat = !isDynamic && (gq.packedMeta & 0x800u) == 0u && (gq.bakedShadeOrAux & 0xFFFFu) != 0u;
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let minAlpha = cutoffMode == ALPHA_CUTOFF_NONE
            ? (1.0 / 255.0)
            : (cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5);
        let vertAlpha = float((gq.packedColor >> 24u) & 0xFFu) / 255.0;
        let matBinding = resolveGeneralMaterialBinding(gq, uMaterials);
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
    uint2 payload40,
    TranslucentAlphaMeta meta,
    float2 uv,
    float2 duvDx,
    float2 duvDy,
    TSampler alphaSampler)
{
    bool isDynamic = false;
    let gq = resolveRawGeneralQuadForPrim(payload40, isDynamic);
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

// Core GeneralQuad resolver taking explicit camera-origin vectors and scalar LOD words so
// hot-loop callers (e.g. raster_translucent) never materialize the full 272B FrameUniforms struct.
ResolvedGeneralQuad resolveGeneralQuadCore<TChainPolicy : IChainStretchResolvePolicy>(
    uint2 payload40,
    int3 camSection,
    float3 camFrac,
    uint tuningParamsZ,
    uint tuningParamsW,
    TChainPolicy chainPolicy)
{
    ResolvedGeneralQuad outRes;
    let isDynamic = unpackPayloadStreamType(payload40.y) == PRIM_STREAM_DYNAMIC_GENERAL;
    outRes.isDynamic = isDynamic;
    outRes.sidecarLodMeta = 0u;
    outRes.chainTileSpan = float2(1.0, 1.0);
    if (isDynamic)
    {
        let dynGq = uDynamicGeneralQuads[unpackPayloadDynamicIndex(payload40.x)];
        outRes.gq = dynGq;
        outRes.originCamRel = dynGq.origin;
        outRes.lightGridSlot = 0u;
        return outRes;
    }
    let slot = unpackPayloadOwnerSlot(payload40.x, payload40.y);
    let meta = uSectionMetas[slot];
    let globalIdx = meta.generalQuadOffset + unpackPayloadLocalIndex(payload40.x);
    var gq = uStaticGeneralQuads[globalIdx];
    outRes.lightGridSlot = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : meta.lightGridSlot;
    let secDelta = meta.sectionCoord - camSection;
    let secOriginCamRel = float3(secDelta) * 16.0 - camFrac;
    let baseOriginCamRel = secOriginCamRel + gq.origin;
    outRes.originCamRel = baseOriginCamRel;
    if (!isDynamic && hasGeneralLodSidecar(gq))
    {
        let sidecar = uStaticGeneralLodSidecars[globalIdx];
        outRes.sidecarLodMeta = sidecar.lodMeta;
        outRes.chainTileSpan = float2(getSidecarGreedySpanFromMeta(outRes.sidecarLodMeta));
        if (TChainPolicy.kEnableChainStretch)
        {
            let pid = getSidecarLodProfileIdFromMeta(outRes.sidecarLodMeta);
            let lodFlags = decodeCutoutLodFlagsWord(tuningParamsW);
            let requiredFlags = CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL;
            if (pid != CUTOUT_LOD_PROTECTED
                && isSidecarCanStretch(sidecar)
                && (lodFlags & requiredFlags) == requiredFlags)
            {
                let profile = getLodProfile(pid);
                if ((profile.actionAndDist.x & (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
                    == (LOD_ACTION_ENABLED | LOD_ACTION_CHAIN_STRETCH))
                {
                    let elevGain = evalSectionLodElevGain(secOriginCamRel) * decodeLodFocalGainWord(tuningParamsZ);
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
                        outRes.originCamRel = stretchedOriginCamRel;
                        outRes.chainTileSpan = min(
                            outRes.chainTileSpan * float2(float(spanU2.x), float(spanU2.y)),
                            float2(16.0, 16.0));
                    }
                }
            }
        }
    }
    outRes.gq = gq;
    return outRes;
}

// Resolves a Stream 1 or Stream 2 GeneralQuad reading only minimal scalar/vec3 fields from Set 0 uFrame.
public ResolvedGeneralQuad resolveGeneralQuadForPrim<TChainPolicy : IChainStretchResolvePolicy>(
    uint2 payload40,
    TChainPolicy chainPolicy)
{
    uint tz = TChainPolicy.kEnableChainStretch ? uFrame.tuningParams.z : 0u;
    uint tw = TChainPolicy.kEnableChainStretch ? uFrame.tuningParams.w : 0u;
    return resolveGeneralQuadCore(
        payload40,
        uFrame.camSectionAndSlots.xyz,
        uFrame.camFracAndMaxDist.xyz,
        tz,
        tw,
        chainPolicy);
}

// Resolves a Stream 1 or Stream 2 GeneralQuad, its camera-relative origin, its LightGrid slot,
// and on-demand StaticGeneralLodSidecar.lodMeta + stretched chainTileSpan (triple-guarded for Stream 2 safety).
public ResolvedGeneralQuad resolveGeneralQuadForPrim<TChainPolicy : IChainStretchResolvePolicy>(
    uint2 payload40,
    FrameUniforms frame,
    TChainPolicy chainPolicy)
{
    return resolveGeneralQuadCore(
        payload40,
        frame.camSectionAndSlots.xyz,
        frame.camFracAndMaxDist.xyz,
        frame.tuningParams.z,
        frame.tuningParams.w,
        chainPolicy);
}

public ResolvedGeneralQuad resolveGeneralQuadForPrim(uint2 payload40, FrameUniforms frame)
{
    return resolveGeneralQuadForPrim(payload40, frame, EnableChainStretchPolicy());
}

// Single-instance GeneralQuad metadata + inverse screen homography resolution reading uFrame
// directly so callers avoid materializing the full 272B FrameUniforms struct before early-outs.
public ResolvedGeneralQuad resolveGeneralQuadAndInvH(
    uint2 payload40,
    float2 viewportSize,
    out ScreenInvHomography outInvH)
{
    let resolved = resolveGeneralQuadForPrim(payload40, EnableChainStretchPolicy());
    computeInvScreenHomography(
        resolved.originCamRel, resolved.gq.edgeU, resolved.gq.edgeV,
        uFrame.camRelViewProj, viewportSize,
        outInvH.row0, outInvH.row1, outInvH.row2);
    return resolved;
}

// Single-instance GeneralQuad metadata + inverse screen homography resolution.
// Callers (e.g. blit_general) handle wave-uniform WaveActiveAllEqual(lo32) && WaveActiveAllEqual(hi8)
// around this call so resolveGeneralQuadForPrim and computeInvScreenHomography are instantiated once.
public ResolvedGeneralQuad resolveGeneralQuadAndInvH(
    uint2 payload40,
    FrameUniforms frame,
    float2 viewportSize,
    out ScreenInvHomography invH)
{
    let resolved = resolveGeneralQuadForPrim(payload40, frame, EnableChainStretchPolicy());
    computeInvScreenHomography(
        resolved.originCamRel, resolved.gq.edgeU, resolved.gq.edgeV,
        frame.camRelViewProj, viewportSize,
        invH.row0, invH.row1, invH.row2);
    return resolved;
}
