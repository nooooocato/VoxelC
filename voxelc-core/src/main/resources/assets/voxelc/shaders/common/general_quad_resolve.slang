module general_quad_resolve;

import common.v2_types;
import common.material_eval;
import common.quad_math;
import common.frame_bindings;

// Shared GeneralQuad lookup, wave broadcast, translucent Stage-2 alpha metadata resolution,
// and screen-to-plane homography inversion. Reads persistent Set 0 arena buffers directly.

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

// Core GeneralQuad resolver taking explicit camera-origin vectors so hot-loop callers
// (e.g. raster_translucent) never materialize the full 272B FrameUniforms struct.
ResolvedGeneralQuad resolveGeneralQuadCore(
    uint2 payload40,
    int3 camSection,
    float3 camFrac)
{
    ResolvedGeneralQuad outRes;
    let isDynamic = unpackPayloadStreamType(payload40.y) == PRIM_STREAM_DYNAMIC_GENERAL;
    outRes.isDynamic = isDynamic;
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
    let gq = uStaticGeneralQuads[globalIdx];
    outRes.lightGridSlot = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : meta.lightGridSlot;
    let secDelta = meta.sectionCoord - camSection;
    let secOriginCamRel = float3(secDelta) * 16.0 - camFrac;
    outRes.originCamRel = secOriginCamRel + gq.origin;
    outRes.gq = gq;
    return outRes;
}

public ResolvedGeneralQuad resolveGeneralQuadForPrim(uint2 payload40)
{
    return resolveGeneralQuadCore(
        payload40,
        uFrame.camSectionAndSlots.xyz,
        uFrame.camFracAndMaxDist.xyz);
}

public ResolvedGeneralQuad resolveGeneralQuadForPrim(uint2 payload40, FrameUniforms frame)
{
    return resolveGeneralQuadCore(
        payload40,
        frame.camSectionAndSlots.xyz,
        frame.camFracAndMaxDist.xyz);
}

// Single-instance GeneralQuad metadata + inverse screen homography resolution reading uFrame
// directly so callers avoid materializing the full 272B FrameUniforms struct before early-outs.
public ResolvedGeneralQuad resolveGeneralQuadAndInvH(
    uint2 payload40,
    float2 viewportSize,
    out ScreenInvHomography outInvH)
{
    let resolved = resolveGeneralQuadForPrim(payload40);
    computeInvScreenHomography(
        resolved.originCamRel, resolved.gq.edgeU, resolved.gq.edgeV,
        uFrame.camRelViewProj, viewportSize,
        outInvH.row0, outInvH.row1, outInvH.row2);
    return resolved;
}

public ResolvedGeneralQuad resolveGeneralQuadAndInvH(
    uint2 payload40,
    FrameUniforms frame,
    float2 viewportSize,
    out ScreenInvHomography invH)
{
    let resolved = resolveGeneralQuadForPrim(payload40, frame);
    computeInvScreenHomography(
        resolved.originCamRel, resolved.gq.edgeU, resolved.gq.edgeV,
        frame.camRelViewProj, viewportSize,
        invH.row0, invH.row1, invH.row2);
    return resolved;
}
