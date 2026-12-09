module quad_setup_general;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.cutout_lod;
import common.material_eval;
import common.quad_setup_common;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 1b: Stream 1 (80B GeneralQuad) culling, Micro-LOD V3 evaluation, cutout micro-quad scatter
// via single-instanced IGeneralAlbedoSampler, and Phase-2 Stream 1 resurrection.
// Runs barrier-free after quad_setup (Stream 0); section-level uOccludedList & DIAG_* counters
// are owned exclusively by quad_setup to avoid duplicate entries.

[[vk::binding(0, 1)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(4, 1)]] StructuredBuffer<uint> uOccludedList;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(6, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(7, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(8, 1)]] RWStructuredBuffer<uint2> uOccludedQuads;
[[vk::binding(9, 1)]] Sampler2D<float> uHiZSampler;

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_GeneralQuadOffset;
groupshared uint g_ActiveGeneralQuadCount;
groupshared float g_SectionElevGain;
groupshared float3 g_SectionOriginCamRel;

void cullSectionReadOnly(uint groupIdX, uint hiZMode, uint slotCap)
{
    g_SectionVisible = 0u;
    g_ActiveGeneralQuadCount = 0u;
    let frame = uFrame;
    let slot = resolveStaticSectionSlot(
        frame.camSectionAndSlots.w, slotCap, hiZMode, groupIdX, uOccludedList, uSectionOrder);
    g_SectionSlot = slot;
    if (slot >= slotCap)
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
    let sectionLod = getSectionLod(meta);
    let sectionExtent = sectionLod <= 4u ? 16.0 : (16.0 * float(1u << sectionLod));
    g_SectionOriginCamRel = originCamRel;
    g_GeneralQuadOffset = meta.generalQuadOffset;

    let bmin = originCamRel;
    let bmax = originCamRel + float3(sectionExtent, sectionExtent, sectionExtent);
    let centerXZ = originCamRel.xz + float2(sectionExtent * 0.5, sectionExtent * 0.5);
    let maxDist = frame.camFracAndMaxDist.w + sectionExtent * 0.875;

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
        && !isAxialFrontFacing(dirHint, baseOriginCamRel, uFrame.timingAndClip.z))
    {
        return;
    }

    let payload40 = packStaticPayload40(PRIM_STREAM_STATIC_GENERAL, slot, localIdx);
    let lodFlags = decodeCutoutLodFlagsWord(uFrame.tuningParams.w);
    let hasSidecar = hasGeneralLodSidecar(gq);
    StaticGeneralLodSidecar sidecar;
    sidecar.lodMeta = 0u;
    sidecar.chainMeta = 0u;
    if (hasSidecar)
    {
        sidecar = uStaticGeneralLodSidecars[globalIdx];
    }
    CutoutLodEvalCtx lodCtx;
    if (!evalLodProfilePreClip(
            lodFlags, slot, payload40.x, gq, sidecar, secOrigin, sectionElevGain,
            quadOriginCamRel, quadEdgeU, quadEdgeV, lodCtx))
    {
        return;
    }

    let isTriangle = isGeneralTriangle(gq);
    let doubleSided = isGeneralDoubleSided(gq);
    let materialId = getGeneralMaterialId(gq);
    let viewportAndTiles = uFrame.viewportAndTiles;
    let pre = preSetupClipQuad(
        quadOriginCamRel,
        quadEdgeU,
        quadEdgeV,
        uFrame,
        viewportAndTiles.xy,
        uFrame.timingAndClip.y,
        isTriangle);

    if (!pre.valid || tryCullQuadByHiZ(
            uFrame.hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, payload40, testHiZ, recordOccluded))
    {
        return;
    }

    let greedySpan = hasSidecar ? getSidecarGreedySpan(sidecar) : uint2(1u, 1u);
    let totalSpan = clamp(lodCtx.chainSpan * greedySpan, uint2(1u, 1u), uint2(16u, 16u));
    var setup = finalizeClipQuadHomography(
        pre,
        viewportAndTiles.xy,
        doubleSided,
        isTriangle,
        payload40,
        renderLayer,
        materialId,
        totalSpan);

    if (!setup.valid)
    {
        return;
    }

    var effectiveLayer = renderLayer;
    if (!evalLodProfilePostClip(
            lodFlags, hasSidecar, sidecar, sectionElevGain, lodCtx, setup.pixelArea, effectiveLayer, setup.rasterFlags))
    {
        return;
    }

    if (effectiveLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame)))
    {
        rasterizeMicroQuadOpaqueHomography(
            setup, viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else if (effectiveLayer == RENDER_LAYER_CUTOUT
        && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(uFrame))
        && (kEnableTierATextures == 0u || isTierBHandle(resolveGeneralTexHandle(gq, uMaterials))))
    {
        let maskId = isSidecarCanStretch(sidecar) ? 0u : getCutoutMaskId(gq, uMaterials);
        let cutoff = alphaCutoffFromMode(getGeneralAlphaCutoffMode(gq));
        let texSlot = (kEnableStaticBindless != 0u)
            ? getTierBBindlessSlot(resolveGeneralTexHandle(gq, uMaterials))
            : 0u;
        rasterizeMicroQuadCutoutHomography(
            setup, viewportAndTiles,
            gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
            uMacroMaskHeaders, uMacroMaskWords, BindlessAlbedoSampler<StaticTierBMode>(texSlot),
            uVisBuffer, uTileTotalCounts, uDiagCounters, AllowMicroHoleFillPolicy());
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else
    {
        let binLayer = effectiveLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
        emitHomographyQuadToBin(
            uFrame.binAndDebug.w, viewportAndTiles, hiZMode,
            setup, binLayer,
            uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
    }
}

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void quadSetupGeneralMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let hiZMode = uFrame.hiZParams.x;
    let slotCap = decodeActiveSectionSlotCapWord(uFrame.tuningParams.x);
    let occSectionCount = (hiZMode == 2u) ? min(uOccludedList[0], slotCap) : 0u;
    let isPhase2QuadDispatch = (hiZMode == 2u && wgid.x >= occSectionCount);

    if (!isPhase2QuadDispatch && gtid == 0u)
    {
        cullSectionReadOnly(wgid.x, hiZMode, slotCap);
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
        let occQuads = min(uOccludedQuads[0].x, kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        loopStart = 0u;
        loopEnd = 0u;
        loopStep = 1u;
        if (quadIdx < occQuads)
        {
            let payload = uOccludedQuads[1u + quadIdx];
            if (unpackPayloadStreamType(payload.y) == PRIM_STREAM_STATIC_GENERAL)
            {
                let occSlot = unpackPayloadOwnerSlot(payload.x, payload.y);
                if (occSlot < slotCap)
                {
                    let occMeta = uSectionMetas[occSlot];
                    let secDelta = occMeta.sectionCoord - uFrame.camSectionAndSlots.xyz;
                    slot = occSlot;
                    generalOffset = occMeta.generalQuadOffset;
                    secOrigin = float3(secDelta) * 16.0 - uFrame.camFracAndMaxDist.xyz;
                    sectionElevGain = evalSectionLodElevGain(secOrigin) * decodeFrameLodFocalGain(uFrame);
                    loopStart = unpackPayloadLocalIndex(payload.x);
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
