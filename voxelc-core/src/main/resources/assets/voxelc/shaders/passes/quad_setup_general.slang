module quad_setup_general;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.cutout_lod;
import common.material_eval;
import common.quad_setup_common;
import common.shading_common;

// Pass 1b: Stream 1 (80B GeneralQuad) culling, Micro-LOD V3 evaluation, cutout micro-quad scatter
// via single-instanced IGeneralAlbedoSampler, and Phase-2 Stream 1 resurrection.
// Runs barrier-free after quad_setup (Stream 0); section-level uOccludedList & DIAG_* counters
// are owned exclusively by quad_setup to avoid duplicate entries.

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(2, 0)]] StructuredBuffer<uint> uSectionOrder;
[[vk::binding(3, 0)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(4, 0)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(7, 0)]] StructuredBuffer<uint> uOccludedList;
[[vk::binding(8, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(9, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(10, 0)]] VisBufferRW uVisBuffer;
[[vk::binding(11, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(12, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(13, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(14, 0)]] RWStructuredBuffer<uint> uOccludedQuads;
[[vk::binding(15, 0)]] StructuredBuffer<StaticGeneralLodSidecar> uStaticGeneralLodSidecars;
[[vk::binding(16, 0)]] Sampler2D<float> uHiZSampler;
[[vk::binding(17, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

struct SetupGeneralAlbedoSampler : IGeneralAlbedoSampler
{
    uint texSlot;

    float4 sampleGrad(
        float2 quadLocalUv, float2 quadLocalDx, float2 quadLocalDy,
        float2 texUv, float2 dtexDx, float2 dtexDy)
    {
        return sampleTierBColorGrad(texSlot, uBlockAtlas, g_Textures, texUv, dtexDx, dtexDy, true);
    }

    float4 sampleLevel(float2 quadLocalUv, float2 texUv, float level)
    {
        return sampleTierBColorLevel(texSlot, uBlockAtlas, g_Textures, texUv, level, true);
    }
}

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_GeneralQuadOffset;
groupshared uint g_ActiveGeneralQuadCount;
groupshared float g_SectionElevGain;
groupshared float3 g_SectionOriginCamRel;

void cullSectionReadOnly(uint groupIdX, uint hiZMode)
{
    g_SectionVisible = 0u;
    g_ActiveGeneralQuadCount = 0u;
    let frame = uFrame[0];
    let slot = resolveStaticSectionSlot(
        frame.camSectionAndSlots.w, hiZMode, groupIdX, uOccludedList, uSectionOrder);
    g_SectionSlot = slot;
    if (slot >= kMaxResidentSections)
    {
        return;
    }

    let meta = uSectionMetas[slot];
    if (!isSectionActive(meta) || meta.generalQuadCount == 0u)
    {
        return;
    }

    let secDelta = meta.sectionCoord - frame.camSectionAndSlots.xyz;
    let originCamRel = float3(secDelta) * 16.0 - frame.camFracAndMaxDist.xyz;
    g_SectionOriginCamRel = originCamRel;
    g_GeneralQuadOffset = meta.generalQuadOffset;

    let bmin = originCamRel;
    let bmax = originCamRel + float3(16.0, 16.0, 16.0);
    let centerXZ = originCamRel.xz + float2(8.0, 8.0);
    let maxDist = frame.camFracAndMaxDist.w + 14.0;

    if (dot(centerXZ, centerXZ) <= maxDist * maxDist
        && intersectsFrustumAabbFromFrame(uFrame, bmin, bmax))
    {
        let occluded = (hiZMode == 1u || hiZMode == 2u)
            && isSectionOccludedByHiZ(
                uHiZSampler, frame.camRelViewProj, frame.hiZParams,
                bmin, bmax, frame.timingAndClip.y);
        if (!occluded)
        {
            g_SectionVisible = 1u;
            let lodFocalGain = decodeFrameLodFocalGain(frame);
            g_SectionElevGain = evalSectionLodElevGain(originCamRel) * lodFocalGain;
            g_ActiveGeneralQuadCount = resolveActiveGeneralQuadCount(
                meta, decodeFrameCutoutLodFlags(frame), bmin, bmax, lodFocalGain);
        }
    }
}

void processStream1Quad(
    uint slot, uint generalQuadOffset, uint localIdx, float3 secOrigin,
    float sectionElevGain, uint hiZMode, bool testHiZ, bool recordOccluded)
{
    let globalIdx = generalQuadOffset + localIdx;
    let gq = uStaticGeneralQuads[globalIdx];
    let renderLayer = getGeneralRenderLayer(gq);
    let baseOriginCamRel = secOrigin + gq.origin;
    var quadOriginCamRel = baseOriginCamRel;
    var quadEdgeU = gq.edgeU;
    var quadEdgeV = gq.edgeV;
    let dirHint = getGeneralNormalDirHint(gq);
    if (!isGeneralDoubleSided(gq)
        && dirHint < 6u
        && !isAxialFrontFacing(dirHint, baseOriginCamRel, uFrame[0].timingAndClip.z))
    {
        return;
    }

    let primId = packStaticPrimId(PRIM_STREAM_STATIC_GENERAL, slot, localIdx);
    let lodFlags = decodeFrameCutoutLodFlags(uFrame[0]);
    StaticGeneralLodSidecar sidecar;
    sidecar.lodMeta = 0u;
    sidecar.chainMeta = 0u;
    if (hasGeneralLodSidecar(gq))
    {
        sidecar = uStaticGeneralLodSidecars[globalIdx];
    }
    CutoutLodEvalCtx lodCtx;
    if (!evalLodProfilePreClip(
            lodFlags, slot, primId, gq, sidecar, secOrigin, sectionElevGain,
            quadOriginCamRel, quadEdgeU, quadEdgeV, lodCtx))
    {
        return;
    }

    let isTriangle = isGeneralTriangle(gq);
    let doubleSided = isGeneralDoubleSided(gq);
    let materialId = getGeneralMaterialId(gq);
    let viewportAndTiles = uFrame[0].viewportAndTiles;
    let pre = preSetupClipQuad(
        quadOriginCamRel,
        quadEdgeU,
        quadEdgeV,
        uFrame,
        viewportAndTiles.xy,
        uFrame[0].timingAndClip.y,
        isTriangle);

    if (!pre.valid || tryCullQuadByHiZ(
            uFrame[0].hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, primId, testHiZ, recordOccluded))
    {
        return;
    }

    let greedySpan = hasGeneralLodSidecar(gq) ? getSidecarGreedySpan(sidecar) : uint2(1u, 1u);
    let totalSpan = clamp(lodCtx.chainSpan * greedySpan, uint2(1u, 1u), uint2(16u, 16u));
    var setup = finalizeClipQuadHomography(
        pre,
        viewportAndTiles.xy,
        doubleSided,
        isTriangle,
        primId,
        renderLayer,
        materialId,
        totalSpan);

    if (!setup.valid)
    {
        return;
    }

    var effectiveLayer = renderLayer;
    let postClipGq = uStaticGeneralQuads[globalIdx];
    if (!evalLodProfilePostClip(
            lodFlags, slot, postClipGq, sidecar, secOrigin, sectionElevGain, lodCtx, setup.pixelArea, effectiveLayer, setup.rasterFlags))
    {
        return;
    }

    if (effectiveLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame[0])))
    {
        rasterizeMicroQuadOpaqueHomography(
            setup, viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else if (effectiveLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(uFrame[0])))
    {
        let maskId = isSidecarCanStretch(sidecar) ? 0u : getCutoutMaskId(postClipGq, uMaterials);
        let cutoff = alphaCutoffFromMode(getGeneralAlphaCutoffMode(postClipGq));
        let texSlot = getGeneralTextureSlot(postClipGq);
        rasterizeMicroQuadCutoutHomography(
            setup, viewportAndTiles,
            postClipGq.uvOrigin, postClipGq.uvAxisU, postClipGq.uvAxisV, maskId, cutoff,
            uCutoutAlphaMasks, SetupGeneralAlbedoSampler(texSlot),
            uVisBuffer, uTileTotalCounts, uDiagCounters, AllowMicroHoleFillPolicy());
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else
    {
        let binLayer = effectiveLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
        emitHomographyQuadToBin(
            uFrame[0].binAndDebug.w, viewportAndTiles, hiZMode,
            setup, binLayer,
            uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
    }
}

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void quadSetupGeneralMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let hiZMode = uFrame[0].hiZParams.x;
    let occSectionCount = (hiZMode == 2u) ? min(uOccludedList[0], kMaxResidentSections) : 0u;
    let isPhase2QuadDispatch = (hiZMode == 2u && wgid.x >= occSectionCount);

    if (!isPhase2QuadDispatch && gtid == 0u)
    {
        cullSectionReadOnly(wgid.x, hiZMode);
    }

    if (!isPhase2QuadDispatch)
    {
        GroupMemoryBarrierWithGroupSync();
        if (g_SectionVisible == 0u)
        {
            return;
        }
    }

    var loopStart = gtid;
    var loopEnd = g_ActiveGeneralQuadCount;
    var loopStep = kCullLocalX;
    var slot = g_SectionSlot;
    var generalOffset = g_GeneralQuadOffset;
    var secOrigin = g_SectionOriginCamRel;
    var sectionElevGain = g_SectionElevGain;
    var testPerQuadHiZ = (hiZMode == 1u) || (hiZMode == 2u);
    var recordPerQuadHiZ = (hiZMode == 1u);

    if (isPhase2QuadDispatch)
    {
        let occQuads = min(uOccludedQuads[0], kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        loopStart = 0u;
        loopEnd = 0u;
        loopStep = 1u;
        if (quadIdx < occQuads)
        {
            let primId = uOccludedQuads[1u + quadIdx];
            if (unpackPrimStreamType(primId) == PRIM_STREAM_STATIC_GENERAL)
            {
                let occSlot = unpackPrimOwnerSlot(primId);
                if (occSlot < kMaxResidentSections)
                {
                    let occMeta = uSectionMetas[occSlot];
                    let secDelta = occMeta.sectionCoord - uFrame[0].camSectionAndSlots.xyz;
                    slot = occSlot;
                    generalOffset = occMeta.generalQuadOffset;
                    secOrigin = float3(secDelta) * 16.0 - uFrame[0].camFracAndMaxDist.xyz;
                    sectionElevGain = evalSectionLodElevGain(secOrigin) * decodeFrameLodFocalGain(uFrame[0]);
                    loopStart = unpackPrimLocalIndex(primId);
                    loopEnd = loopStart + 1u;
                    testPerQuadHiZ = true;
                    recordPerQuadHiZ = false;
                }
            }
        }
    }

    for (uint i = loopStart; i < loopEnd; i += loopStep)
    {
        processStream1Quad(
            slot, generalOffset, i, secOrigin, sectionElevGain, hiZMode,
            testPerQuadHiZ, recordPerQuadHiZ);
    }
}
