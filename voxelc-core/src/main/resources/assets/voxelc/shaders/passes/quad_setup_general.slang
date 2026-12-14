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
// Sign-bit zero-reg LOD >= 1 gate ([DEC-20261212-01]):
//   >= 0.0 -> LOD 0 live section (value = secMinDistEff for monotonic BSK early-break)
//    < 0.0 -> LOD >= 1 macro section (abs(val) = secMinDistEff; bypasses Band-1 R_live clamp)
groupshared float g_SecMinDistEff;
groupshared float3 g_SectionOriginCamRel;
groupshared int2 g_SectionCoordXZ;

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
    let nodeShift = getSectionNodeShift(meta);
    let sectionExtent = float(16u << nodeShift);
    g_SectionOriginCamRel = originCamRel;
    g_SectionCoordXZ = meta.sectionCoord.xz;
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
            InterlockedOr(uSectionVisibleBits[slot >> 5u], 1u << (slot & 31u));
            g_SectionVisible = 1u;
            let lodFocalGain = decodeFrameLodFocalGain(frame);
            let closestToCam = clamp(float3(0.0, 0.0, 0.0), bmin, bmax);
            let secMinDistEff = length(closestToCam) * rcp(max(lodFocalGain, 1.0e-2));
            let isMacroLod = getSectionLod(meta) > 0u;
            g_SecMinDistEff = isMacroLod ? -max(secMinDistEff, 1.0e-4) : secMinDistEff;
            g_ActiveGeneralQuadCount = isMacroLod
                ? meta.generalQuadCount
                : resolveBskActiveQuadCount(meta, decodeFrameCutoutLodFlags(frame), secMinDistEff);
        }
    }
}

void enqueueMicroCutoutQuad(
    uint maxSetupQuadsRaw,
    uint hiZMode,
    RasterQuad rq,
    int4 pixelRect,
    uint globalIdx)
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
        uQuadTileRects[queueSlot] = uint4(pxMin, pxMax, globalIdx, 0u);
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

// Returns false ONLY on monotonic BSK early-break so caller breaks the section tail loop cleanly.
bool processStream1Quad(
    uint slot, uint generalQuadOffset, uint localIdx, float3 secOrigin, bool isPhase2Quad, bool occIsMacro)
{
    let globalIdx = generalQuadOffset + localIdx;
    let gq = uStaticGeneralQuads[globalIdx];
    let renderLayer = getGeneralRenderLayer(gq);
    let baseOriginCamRel = secOrigin + gq.origin;
    let dirHint = getGeneralNormalDirHint(gq);
    let doubleSided = isGeneralDoubleSided(gq);
    if (!doubleSided
        && dirHint < 6u
        && !isAxialFrontFacing(dirHint, baseOriginCamRel, uFrame.timingAndClip.z))
    {
        return true;
    }

    // Load g_SecMinDistEff lazily so secMinDistEff dies immediately at the BSK early-break
    // before preSetupClipQuad/finalizeClipQuadHomography (0 extra live VGPRs).
    let rawSecDist = isPhase2Quad ? (occIsMacro ? -1.0 : 0.0) : g_SecMinDistEff;
    let isLod0 = rawSecDist >= 0.0;
    let lodFlags = decodeFrameCutoutLodFlags(uFrame);
    let dSurv = unpackGeneralSurvivalKey(gq);
    var holeFill4 = 0u;
    if (isLod0 && ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) != 0u))
    {
        let blockCell = evalCoherentBlockCell(gq.origin, gq.edgeU, gq.edgeV, dirHint);
        let blockCenterCamRel = secOrigin + float3(blockCell) + float3(0.5, 0.5, 0.5);
        let blockDistSq = dot(blockCenterCamRel, blockCenterCamRel);
        let gain = max(decodeFrameLodFocalGain(uFrame), 1.0e-2);
        let rLive = max(decodeFrameLiveLod0Radius(uFrame), 1.0);
        if (dSurv < BSK_KEY_ALWAYS_KEEP
            && ((lodFlags & CUTOUT_LOD_FLAG_DISTANCE_CULL) != 0u))
        {
            if (dSurv == 0u)
            {
                return !isPhase2Quad ? false : true;
            }
            let dBase = decodeBskSurvivalMeters(dSurv);
            if (!isPhase2Quad && rawSecDist > dBase)
            {
                return false;
            }
            let isShell1 = isGeneralShell1Backplate(gq) || isGeneralShell0Canopy(gq);
            let invGainSq = rcp(gain * gain);
            if (isShell1)
            {
                // K3b: Shell-1 culls strictly after unscaled holeFill4 (0.85 * R_live) at 0.88 * R_live;
                // under Spyglass/optical zoom (gain > 1.5), expand rShell1 to full rLive so interior leaves
                // restore together with Shell-0 crisp cutout (zero hollow trees).
                let rShell1 = (gain > 1.5) ? rLive : (0.88 * rLive);
                if (blockDistSq > rShell1 * rShell1)
                {
                    return true;
                }
                let dMax = min(dBase, rShell1);
                if (quadBlockHash01(slot, blockCell) < invDistSCurve(blockDistSq * invGainSq, 0.78 * dMax, dMax))
                {
                    return true;
                }
            }
            else
            {
                let isProminentBridge = (dSurv == BSK_KEY_PROMINENT_BRIDGE);
                let dMax = min(dBase, isProminentBridge ? rLive : (0.85 * rLive));
                let fadeStart = (isProminentBridge ? 0.50 : 0.72) * dMax;
                let isCrossFlora = dirHint >= 6u;
                let evalDistSq = isCrossFlora ? dot(blockCenterCamRel.xz, blockCenterCamRel.xz) : blockDistSq;
                let secXZ = isPhase2Quad ? uSectionMetas[slot].sectionCoord.xz : g_SectionCoordXZ;
                let h = isCrossFlora
                    ? cutoutLodHash01(
                        (uint((secXZ.x << 4) + blockCell.x) * 73856093u)
                        ^ (uint((secXZ.y << 4) + blockCell.z) * 19349663u))
                    : quadBlockHash01(slot, blockCell);
                if (h < invDistSCurve(evalDistSq * invGainSq, fadeStart, dMax))
                {
                    return true;
                }
            }
        }

        // Compute holeFill4 BEFORE preSetupClipQuad so blockDistSq, isLod0, lodFlags, dirHint, dSurv
        // all die before peak register pressure in preSetupClipQuad/finalizeClipQuadHomography.
        // Inside-out solidification (matching 在LOD里打转):
        //   Shell 1 (isGeneralShell0Canopy && dSurv < 0xFF) solidifies FIRST at 0.524 * solidifyFarM (~44m),
        //   while outermost Shell 0 (dSurv == 0xFF) keeps its fluffy cutout silhouette until solidifyFarM (84m).
        if ((kEnableTierATextures != 0u) && isGeneralShell0Canopy(gq))
        {
            let baseSolidifyM = decodeFrameSolidifyFarMeters(uFrame);
            let quadSolidifyM = (dSurv < BSK_KEY_ALWAYS_KEEP) ? (baseSolidifyM * 0.524) : baseSolidifyM;
            holeFill4 = evalBand1HoleFill4(blockDistSq, gain, rLive, quadSolidifyM);
        }
    }
    else if (!isLod0 && dSurv < BSK_KEY_ALWAYS_KEEP
        && ((lodFlags & (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL))
            == (CUTOUT_LOD_FLAG_ENABLED | CUTOUT_LOD_FLAG_DISTANCE_CULL)))
    {
        // Track U3 FR-2b: MacroCard16 LOD 1..2 physics d_max (exp2(dSurv * 0.0625), scales with Spyglass focal gain).
        let dMaxMacro = exp2(float(dSurv) * 0.0625);
        if (dSurv == 0u || (!isPhase2Quad && abs(rawSecDist) > dMaxMacro))
        {
            return true;
        }
        let qCenter = baseOriginCamRel + 0.5 * (gq.edgeU + gq.edgeV);
        let dLimit = dMaxMacro * max(decodeFrameLodFocalGain(uFrame), 1.0e-2);
        if (dot(qCenter, qCenter) > dLimit * dLimit)
        {
            return true;
        }
    }

    let isTriangle = isGeneralTriangle(gq);
    let pre = preSetupClipQuad(
        baseOriginCamRel,
        gq.edgeU,
        gq.edgeV,
        uFrame,
        uFrame.viewportAndTiles.xy,
        uFrame.timingAndClip.y,
        isTriangle);

    if (!pre.valid || shouldCullSubpixelFilament(gq, pre.twiceArea))
    {
        return true;
    }

    let payload40 = packStaticPayload40(PRIM_STREAM_STATIC_GENERAL, slot, localIdx);
    let hiZMode = uFrame.hiZParams.x;
    if (tryCullQuadByHiZ(
            uFrame.hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, payload40,
            hiZMode == 2u, false))
    {
        return true;
    }

    let effectiveLayer = (holeFill4 >= 15u) ? RENDER_LAYER_OPAQUE : getGeneralRenderLayer(gq);
    var setup = finalizeClipQuadHomography(
        pre,
        uFrame.viewportAndTiles.xy,
        isGeneralDoubleSided(gq),
        isTriangle,
        payload40,
        effectiveLayer,
        getGeneralMaterialId(gq),
        uint2(1u, 1u),
        holeFill4);

    if (!setup.valid)
    {
        return true;
    }

    if (effectiveLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame)))
    {
        rasterizeMicroQuadOpaqueHomography(setup, uFrame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWaveWithPhase2(hiZMode, uSetupCountBuf, uDiagCounters);
    }
    else if (effectiveLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(uFrame)))
    {
        enqueueMicroCutoutQuad(
            uFrame.binAndDebug.w, hiZMode, buildRasterQuadFromHomography(setup), setup.pixelRect, globalIdx);
    }
    else
    {
        let binLayer = effectiveLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
        emitHomographyQuadToBin(
            uFrame.binAndDebug.w, uFrame.viewportAndTiles, hiZMode,
            setup, binLayer,
            uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
    }
    return true;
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
    var occIsMacro = false;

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
                    occIsMacro = getSectionLod(occMeta) > 0u;
                    loopStart = unpackPayloadLocalIndex(payload.x);
                    loopEnd = loopStart + 1u;
                }
            }
        }
    }

    for (uint i = loopStart; i < loopEnd; i += kCullLocalX)
    {
        if (!processStream1Quad(slot, generalOffset, i, secOrigin, isPhase2QuadDispatch, occIsMacro))
        {
            break;
        }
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
    let gqIdx = packedMeta.z;
    let width = frame.viewportAndTiles.x;
    let holeFill4 = unpackRasterCutoutHoleFill4(rq.rasterFlags);
    var wroteAny = false;
    var maskHits = 0u;

    for (int py = pixelRect.y; py <= pixelRect.w; ++py)
    {
        for (int px = pixelRect.x; px <= pixelRect.z; ++px)
        {
            uint64_t packed;
            if (!evalMicroQuadPixel(rq, px, py, packed))
            {
                continue;
            }
            let coord = uint2(uint(px), uint(py));
            if (packed <= readVisPixelRW(uVisBuffer, coord, width))
            {
                continue;
            }
            var passed = holeFill4 > 0u && (holeFill4 >= 15u || bayer4x4Index(coord) < holeFill4);
            if (!passed)
            {
                let gq = uStaticGeneralQuads[gqIdx];
                let mat = uMaterials[getGeneralMaterialId(gq)];
                let bakedLight = hasBakedVertexLight(gq);
                let rawMaskId = (bakedLight ? (gq.packedLight & 0xFFFFu) : getMaterialMacroMaskId(mat)) & 0xFFFFu;
                let maskUsesSpriteUv = !bakedLight && !isTierBHandle(mat.colorTexHandle);
                let tileBits = hasGeneralTileRepeat(gq) ? gq.bakedShadeOrAux : 0u;
                let spanUOff = tileBits != 0u ? (clamp(tileBits & 0xFFu, 1u, 16u) - 1u) : 0u;
                let spanVOff = tileBits != 0u ? (clamp((tileBits >> 8u) & 0xFFu, 1u, 16u) - 1u) : 0u;
                let packedMaskId = rawMaskId | (spanUOff << 16u) | (spanVOff << 20u) | (maskUsesSpriteUv ? 0x01000000u : 0u);
                uint maskInc = 0u;
                passed = testMicroQuadCutoutAlpha(
                    rq.invH_row0, rq.invH_row1, rq.invH_row2, float2(float(px) + 0.5, float(py) + 0.5),
                    gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, packedMaskId,
                    alphaCutoffFromMode(getGeneralAlphaCutoffMode(gq)),
                    uMacroMaskHeaders, uMacroMaskWords, StaticCutoutAlphaSampler(mat), maskInc);
                maskHits += maskInc;
            }
            if (passed && commitMicroQuadPixel(coord, width, packed, uVisBuffer))
            {
                wroteAny = true;
            }
        }
    }
    if (wroteAny)
    {
        recordMicroQuadTiles(pixelRect, frame.viewportAndTiles.z, true, uTileTotalCounts);
    }
    flushMicroCutoutMaskHits(maskHits, uDiagCounters);
    addMicroQuadDiagWave(uDiagCounters);
}
