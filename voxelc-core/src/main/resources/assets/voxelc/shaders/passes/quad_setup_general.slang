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
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(4, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(6, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(7, 1)]] StructuredBuffer<uint> uOccludedList;
[[vk::binding(8, 1)]] RWStructuredBuffer<uint2> uOccludedQuads;
[[vk::binding(9, 1)]] Sampler2D<float> uHiZSampler;

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_GeneralQuadOffset;
groupshared uint g_ActiveGeneralQuadCount;
groupshared float g_SectionElevGain;
groupshared float3 g_SectionOriginCamRel;
groupshared uint g_SectionBucket01;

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
    let sectionExtent = 16.0;
    g_SectionOriginCamRel = originCamRel;
    g_GeneralQuadOffset = meta.generalQuadOffset;

    let bmin = originCamRel;
    let bmax = originCamRel + float3(sectionExtent, sectionExtent, sectionExtent);
    let centerXZ = originCamRel.xz + float2(sectionExtent * 0.5, sectionExtent * 0.5);
    let maxDist = frame.camFracAndMaxDist.w + sectionExtent * 0.875;

    if (dot(centerXZ, centerXZ) <= maxDist * maxDist
        && intersectsFrustumAabbFromFrame(uFrame, bmin, bmax))
    {
        let hiZViewProj = (hiZMode == 1u) ? frame.prevCamRelViewProj : frame.camRelViewProj;
        let occluded = (hiZMode == 1u || hiZMode == 2u)
            && isSectionOccludedByHiZ(
                uHiZSampler, hiZViewProj, frame.hiZParams,
                bmin, bmax, frame.timingAndClip.y);
        if (!occluded)
        {
            g_SectionVisible = 1u;
            let lodFocalGain = decodeFrameLodFocalGain(frame);
            g_SectionElevGain = evalSectionLodElevGain(originCamRel) * lodFocalGain;
            g_ActiveGeneralQuadCount = resolveActiveGeneralQuadCount(
                meta, decodeFrameCutoutLodFlags(frame), bmin, bmax, lodFocalGain, decodeFrameLiveLod0Radius(frame));
            g_SectionBucket01 = sectionHasStream1Bounds(meta) ? meta.reserved.x : 0u;
        }
    }
}

void enqueueMicroCutoutQuad(
    uint maxSetupQuadsRaw,
    uint hiZMode,
    RasterQuad rq,
    int4 pixelRect,
    uint globalIdx,
    bool canStretch)
{
    let maxSetupQuads = min(maxSetupQuadsRaw, kMaxRasterQuads);
    let laneCount = WaveActiveCountBits(true);
    uint microBase = 0u;
    if (WaveIsFirstLane())
    {
        InterlockedAdd(uSetupCountBuf[4], laneCount, microBase);
    }
    let microIdx = WaveReadLaneFirst(microBase) + WavePrefixCountBits(true);
    let binnedCount = min(uSetupCountBuf[0], maxSetupQuads);
    let validLane = microIdx < (maxSetupQuads - binnedCount);
    if (validLane)
    {
        let queueSlot = maxSetupQuads - 1u - microIdx;
        uRasterQuads[queueSlot] = rq;
        let pxMin = uint(pixelRect.x) | (uint(pixelRect.y) << 16u);
        let pxMax = uint(pixelRect.z) | (uint(pixelRect.w) << 16u);
        uQuadTileRects[queueSlot] = uint4(pxMin, pxMax, globalIdx, canStretch ? 1u : 0u);
    }
    let ovCount = laneCount - WaveActiveCountBits(validLane);
    if (ovCount > 0u && WaveIsFirstLane())
    {
        InterlockedAdd(uDiagCounters[DIAG_SETUP_OVERFLOWS], ovCount);
    }
    if (hiZMode == 2u && WaveActiveAnyTrue(validLane) && WaveIsFirstLane())
    {
        uSetupCountBuf[3] = 1u;
    }
}

void processStream1Quad(
    uint slot, uint generalQuadOffset, uint localIdx, float3 secOrigin, float sectionElevGain, uint bucket01)
{
    let globalIdx = generalQuadOffset + localIdx;
    let gq = uStaticGeneralQuads[globalIdx];
    let renderLayer = getGeneralRenderLayer(gq);
    let baseOriginCamRel = secOrigin + gq.origin;
    var quadOriginCamRel = baseOriginCamRel;
    var quadEdgeU = gq.edgeU;
    var quadEdgeV = gq.edgeV;
    let dirHint = getGeneralNormalDirHint(gq);
    let doubleSided = isGeneralDoubleSided(gq);
    if (!doubleSided
        && dirHint < 6u
        && !isAxialFrontFacing(dirHint, baseOriginCamRel, uFrame.timingAndClip.z))
    {
        return;
    }

    let isTriangle = isGeneralTriangle(gq);
    let materialId = getGeneralMaterialId(gq);
    let payload40 = packStaticPayload40(PRIM_STREAM_STATIC_GENERAL, slot, localIdx);

    let pre = preSetupClipQuad(
        quadOriginCamRel,
        quadEdgeU,
        quadEdgeV,
        uFrame,
        uFrame.viewportAndTiles.xy,
        uFrame.timingAndClip.y,
        isTriangle);

    if (!pre.valid || shouldCullSubpixelFilament(gq, pre.twiceArea))
    {
        return;
    }

    let totalSpan = uint2(1u, 1u);
    let canStretch = false;
    let hiZMode = uFrame.hiZParams.x;
    let bucket0End = bucket01 & 0xFFFFu;
    let bucket1End = (bucket01 >> 16u) & 0xFFFFu;
    // Restrict Bayer holeFill4 strictly to volumetric Shell-0 tree leaves (Bucket 1, cardinal cube faces);
    // ground flora (flowers, wildflowers, grass, seagrass, firefly_bush) never solidify into solid cards.
    let enableHoleFill = (renderLayer == RENDER_LAYER_CUTOUT)
        && (dirHint < 6u)
        && (localIdx >= bucket0End)
        && (localIdx < bucket1End)
        && !isGeneralStructuralLattice(gq)
        && !isGeneralEmissiveProtect(gq)
        && ((decodeFrameCutoutLodFlags(uFrame) & CUTOUT_LOD_FLAG_ENABLED) != 0u);
    let holeFill4 = enableHoleFill
        ? evalBand1HoleFill4(
            dot(baseOriginCamRel, baseOriginCamRel),
            decodeFrameLodFocalGain(uFrame),
            decodeFrameLiveLod0Radius(uFrame))
        : 0u;

    if (tryCullQuadByHiZ(
            uFrame.hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, payload40,
            hiZMode == 2u, false))
    {
        return;
    }

    var setup = finalizeClipQuadHomography(
        pre,
        uFrame.viewportAndTiles.xy,
        doubleSided,
        isTriangle,
        payload40,
        renderLayer,
        materialId,
        totalSpan,
        holeFill4);

    if (!setup.valid)
    {
        return;
    }

    if (renderLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame)))
    {
        rasterizeMicroQuadOpaqueHomography(setup, uFrame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else if (renderLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(uFrame)))
    {
        enqueueMicroCutoutQuad(
            uFrame.binAndDebug.w, hiZMode, buildRasterQuadFromHomography(setup), setup.pixelRect, globalIdx, canStretch);
    }
    else
    {
        let binLayer = renderLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
        emitHomographyQuadToBin(
            uFrame.binAndDebug.w, uFrame.viewportAndTiles, hiZMode,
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

    if (!isPhase2QuadDispatch)
    {
        if (gtid == 0u)
        {
            cullSectionReadOnly(wgid.x, hiZMode, slotCap);
        }
        GroupMemoryBarrierWithGroupSync();
        if (g_SectionVisible == 0u)
        {
            return;
        }
    }

    var loopStart = gtid;
    var loopEnd = g_ActiveGeneralQuadCount;
    var slot = g_SectionSlot;
    var generalOffset = g_GeneralQuadOffset;
    var secOrigin = g_SectionOriginCamRel;
    var sectionElevGain = g_SectionElevGain;
    var bucket01 = g_SectionBucket01;

    if (isPhase2QuadDispatch)
    {
        let occQuads = min(uOccludedQuads[0].x, kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        loopStart = 0u;
        loopEnd = 0u;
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
                    bucket01 = sectionHasStream1Bounds(occMeta) ? occMeta.reserved.x : 0u;
                    loopStart = unpackPayloadLocalIndex(payload.x);
                    loopEnd = loopStart + 1u;
                }
            }
        }
    }

    for (uint i = loopStart; i < loopEnd; i += kCullLocalX)
    {
        processStream1Quad(slot, generalOffset, i, secOrigin, sectionElevGain, bucket01);
    }
}

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void rasterMicroCutoutMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame;
    let maxSetupQuads = min(frame.binAndDebug.w, kMaxRasterQuads);
    let microTotal = min(uSetupCountBuf[4], maxSetupQuads);
    let microBase = (frame.hiZParams.x == 2u) ? min(uSetupCountBuf[5], microTotal) : 0u;
    let microIdx = microBase + tid.x;
    if (microIdx >= microTotal)
    {
        return;
    }
    let binnedCount = min(uSetupCountBuf[0], maxSetupQuads);
    if (microIdx >= (maxSetupQuads - binnedCount))
    {
        return;
    }

    let queueSlot = maxSetupQuads - 1u - microIdx;
    let rq = uRasterQuads[queueSlot];
    let packedMeta = uQuadTileRects[queueSlot];
    let pixelRect = int4(
        int(packedMeta.x & 0xFFFFu),
        int(packedMeta.x >> 16u),
        int(packedMeta.y & 0xFFFFu),
        int(packedMeta.y >> 16u));
    let gq = uStaticGeneralQuads[packedMeta.z];
    let mat = uMaterials[getGeneralMaterialId(gq)];
    let canStretch = (packedMeta.w & 1u) != 0u;
    let maskId = canStretch ? 0u : (hasBakedVertexLight(gq) ? (gq.packedLight & 0xFFFFu) : getMaterialMacroMaskId(mat));
    let cutoff = alphaCutoffFromMode(getGeneralAlphaCutoffMode(gq));
    rasterizeMicroQuadCutout(
        rq, pixelRect, frame.viewportAndTiles,
        gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
        uMacroMaskHeaders, uMacroMaskWords,
        StaticCutoutAlphaSampler(mat),
        uVisBuffer, uTileTotalCounts, uDiagCounters, AllowMicroHoleFillPolicy());
    addMicroQuadDiagWave(uDiagCounters);
}
