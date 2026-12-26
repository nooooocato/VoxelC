module quad_setup;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;
import common.frame_bindings;

// Pass 1a: Stream 0 (8B greedy voxel quads) culling, Nanite micro-quad direct scatter,
// section frustum/Hi-Z occlusion list population, and Phase-2 Stream 0 resurrection.
// Pure voxel-only pipeline with zero bindless set=2 or Stream 1 dependencies.

[[vk::binding(0, 1)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(2, 1)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(3, 1)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(4, 1)]] RWStructuredBuffer<uint> uOccludedList;
[[vk::binding(5, 1)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(6, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(7, 1)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(8, 1)]] RWStructuredBuffer<uint2> uOccludedQuads;
[[vk::binding(9, 1)]] Sampler2D<float> uHiZSampler;

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_VoxelQuadOffset;
groupshared uint g_VoxelQuadCount;
groupshared float g_LodScale;
groupshared float3 g_SectionOriginCamRel;
groupshared float4 g_SectionClipOrigin;
groupshared float4 g_StepX;
groupshared float4 g_StepY;
groupshared float4 g_StepZ;
groupshared uint g_DirActiveTotal;
groupshared uint g_Len0;
groupshared uint g_Len01;
groupshared uint g_Start0;
groupshared uint g_Start1;
groupshared uint g_Start2;

void storeFrameStepBasis()
{
    let vp = uFrame.camRelViewProj;
    g_StepX = float4(vp[0][0], vp[1][0], vp[2][0], vp[3][0]);
    g_StepY = float4(vp[0][1], vp[1][1], vp[2][1], vp[3][1]);
    g_StepZ = float4(vp[0][2], vp[1][2], vp[2][2], vp[3][2]);
}

void loadSectionDirRanges(
    uint voxelDirEnd01,
    uint voxelDirEnd23,
    uint voxelDirEnd45,
    uint voxelQuadCount,
    float3 originCamRel,
    float lodScale,
    float extent)
{
    let bob = uFrame.timingAndClip.z;
    let camInsideSection = all(originCamRel <= float3(bob))
        && all(originCamRel + float3(extent, extent, extent) >= float3(-bob));
    if (kUseSectionBasisProjection == 0u
        || camInsideSection
        || (voxelDirEnd45 >> 16u) != voxelQuadCount)
    {
        g_Start0 = 0u;
        g_Len0 = voxelQuadCount;
        g_Len01 = voxelQuadCount;
        g_DirActiveTotal = voxelQuadCount;
        return;
    }

    let e0 = voxelDirEnd01 & 0xFFFFu;
    let e1 = voxelDirEnd01 >> 16u;
    let e2 = voxelDirEnd23 & 0xFFFFu;
    let e3 = voxelDirEnd23 >> 16u;
    let e4 = voxelDirEnd45 & 0xFFFFu;
    let e5 = voxelDirEnd45 >> 16u;

    let minEdge = (lodScale > 1.0) ? 0.0 : lodScale;
    let maxEdge = max(0.0, extent - lodScale);
    let xStart = (originCamRel.x + minEdge <= bob) ? 0u : e0;
    let xEnd = (originCamRel.x + maxEdge >= -bob) ? e1 : e0;
    let submergedMacro = (g_LodScale > 0.0) && ((uFrame.binAndDebug.z & FRAME_FLAG_CAMERA_SUBMERGED) != 0u);
    let yStart = (submergedMacro || (originCamRel.y + minEdge <= bob)) ? e1 : e2;
    let yEnd = (originCamRel.y + maxEdge >= -bob) ? e3 : e2;
    let zStart = (originCamRel.z + minEdge <= bob) ? e3 : e4;
    let zEnd = (originCamRel.z + maxEdge >= -bob) ? e5 : e4;

    let l0 = xEnd > xStart ? (xEnd - xStart) : 0u;
    let l1 = yEnd > yStart ? (yEnd - yStart) : 0u;
    let l2 = zEnd > zStart ? (zEnd - zStart) : 0u;
    g_Start0 = xStart;
    g_Start1 = yStart;
    g_Start2 = zStart;
    g_Len0 = l0;
    g_Len01 = l0 + l1;
    g_DirActiveTotal = l0 + l1 + l2;
}

void cullAndPublishSection(uint groupIdX, uint hiZMode, uint slotCap)
{
    g_SectionVisible = 0u;
    let slot = resolveStaticSectionSlot(
        uFrame.camSectionAndSlots.w, slotCap, hiZMode, groupIdX, uOccludedList, uSectionOrder);
    g_SectionSlot = slot;
    if (slot >= slotCap)
    {
        return;
    }

    let meta = uSectionMetas[slot];
    if (!isSectionActive(meta) || (meta.voxelQuadCount == 0u && meta.generalQuadCount == 0u))
    {
        return;
    }

    let camSectionAndSlots = uFrame.camSectionAndSlots;
    let camFracAndMaxDist = uFrame.camFracAndMaxDist;
    let secDelta = meta.sectionCoord - camSectionAndSlots.xyz;
    let originCamRel = float3(secDelta) * 16.0 - camFracAndMaxDist.xyz;
    let sectionLod = getSectionLod(meta);
    let isMacro = sectionLod != 0u;
    let cellShift = sectionHasFine1mCells(meta) ? 0u : sectionLod;
    let lodScale = float(1u << cellShift);
    let nodeShift = getSectionNodeShift(meta);
    let sectionExtent = float(16u << nodeShift);
    g_LodScale = isMacro ? lodScale : -1.0;
    g_SectionOriginCamRel = originCamRel;
    g_VoxelQuadOffset = meta.voxelQuadOffset;
    g_VoxelQuadCount = meta.voxelQuadCount;

    let bmin = float3(originCamRel.x, originCamRel.y - (isMacro ? (2.0 * lodScale) : 0.0), originCamRel.z);
    let bmax = originCamRel + float3(sectionExtent, sectionExtent, sectionExtent);
    let centerXZ = originCamRel.xz + float2(sectionExtent * 0.5, sectionExtent * 0.5);
    let maxDist = camFracAndMaxDist.w + sectionExtent * 0.875;

    if (dot(centerXZ, centerXZ) <= maxDist * maxDist
        && intersectsFrustumAabbFromFrame(uFrame, bmin, bmax))
    {
        let hiZViewProj = (hiZMode == 1u) ? uFrame.prevCamRelViewProj : uFrame.camRelViewProj;
        let secOccluded = (hiZMode == 1u || hiZMode == 2u)
            && isSectionOccludedByHiZ(
                uHiZSampler, hiZViewProj, uFrame.hiZParams,
                bmin, bmax, uFrame.timingAndClip.y);
        if (secOccluded)
        {
            if (hiZMode == 1u)
            {
                uint occIdx = 0u;
                InterlockedAdd(uOccludedList[0], 1u, occIdx);
                if (occIdx < slotCap)
                {
                    uOccludedList[1u + occIdx] = slot;
                }
                InterlockedAdd(uDiagCounters[DIAG_HIZ_CULLED_SECTIONS], 1u);
            }
        }
        else
        {
            InterlockedOr(uSectionVisibleBits[slot >> 5u], 1u << (slot & 31u));
            let vCount = g_VoxelQuadCount;
            g_SectionVisible = vCount > 0u ? 1u : 0u;
            if (vCount > 0u)
            {
                let secOrg = g_SectionOriginCamRel;
                if (kUseSectionBasisProjection != 0u)
                {
                    g_SectionClipOrigin = mul(uFrame.camRelViewProj, float4(secOrg, 1.0));
                    storeFrameStepBasis();
                }
                let mReload = uSectionMetas[slot];
                loadSectionDirRanges(
                    mReload.voxelDirEnd01, mReload.voxelDirEnd23, mReload.voxelDirEnd45,
                    vCount, secOrg, abs(g_LodScale), float(16u << getSectionNodeShift(mReload)));
            }
            InterlockedAdd(uDiagCounters[DIAG_VISIBLE_SECTIONS], 1u);
            if (hiZMode == 2u)
            {
                InterlockedAdd(uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS], 1u);
            }
        }
    }
    else
    {
        InterlockedAdd(uDiagCounters[DIAG_CULLED_SECTIONS], 1u);
    }
}

void processStream0Quad(
    uint slot,
    uint voxelQuadOffset,
    uint localIdx,
    float3 secOrigin,
    float4 secClipOrigin,
    float signedLodScale)
{
    let q = uQuads[voxelQuadOffset + localIdx];
    let materialId = unpackQuadMaterialId(q);
    let dir = unpackQuadDir(q);
    let isMacro = signedLodScale > 0.0;
    let lodScale = abs(signedLodScale);
    let dropMeters = select(isMacro, evalQuadTopDropMeters(q, lodScale), 0.0);
    let floorSkirtMeters = select(isMacro, evalQuadFloorSkirtMeters(q, dir, 1u, lodScale), 0.0);
    var anchor = (float3(unpackQuadPos(q)) + float3(
        dir == 0u ? 1.0 : 0.0,
        dir == 2u ? 1.0 : 0.0,
        dir == 4u ? 1.0 : 0.0)) * lodScale;
    anchor.y -= select(dir == 2u, dropMeters, floorSkirtMeters);
    var size = float2(unpackQuadSize(q)) * lodScale;
    size.y = select((dir != 2u) & (dir != 3u), max(0.125, size.y - dropMeters + floorSkirtMeters), size.y);

    let quadOrigin = secOrigin + anchor;
    let allowSubmergedWater = isMacro && (dir == 2u) && isQuadMacroFluidInset(q)
        && ((uFrame.binAndDebug.z & FRAME_FLAG_CAMERA_SUBMERGED) != 0u);
    if (!allowSubmergedWater && !isAxialFrontFacing(dir, quadOrigin, uFrame.timingAndClip.z))
    {
        return;
    }
    let payload40 = packStaticPayload40(PRIM_STREAM_STATIC_VOXEL, slot, localIdx);
    float4 c0;
    float4 du;
    float4 dv;
    if (kUseSectionBasisProjection != 0u)
    {
        c0 = secClipOrigin + g_StepX * anchor.x + g_StepY * anchor.y + g_StepZ * anchor.z;
        du = (dir < 2u ? g_StepZ : g_StepX) * size.x;
        dv = ((dir == 2u || dir == 3u) ? g_StepZ : g_StepY) * size.y;
    }
    else
    {
        let basis = buildPlaneBasis(dir);
        let vp = uFrame.camRelViewProj;
        c0 = mul(vp, float4(quadOrigin, 1.0));
        du = mul(vp, float4(basis.tU * size.x, 0.0));
        dv = mul(vp, float4(basis.tV * size.y, 0.0));
    }
    let pre = preSetupClipQuadFromBasis(
        c0, du, dv,
        uFrame.viewportAndTiles.xy,
        uFrame.timingAndClip.y,
        false);

    let hiZMode = uFrame.hiZParams.x;
    if (!pre.valid || tryCullQuadByHiZ(
            uFrame.hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, payload40,
            hiZMode == 2u, false))
    {
        return;
    }

    var setup = finalizeClipQuadHomography(
        pre,
        uFrame.viewportAndTiles.xy,
        true,
        false,
        payload40,
        RENDER_LAYER_OPAQUE,
        0u);

    if (!setup.valid)
    {
        return;
    }

    let viewportAndTiles = uFrame.viewportAndTiles;
    if (shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame)))
    {
        rasterizeMicroQuadOpaqueHomography(
            setup, viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWaveWithPhase2(uFrame.hiZParams.x, uSetupCountBuf, uDiagCounters);
    }
    else
    {
        setup.rasterFlags = packRasterFlags(RENDER_LAYER_OPAQUE, false, materialId);
        emitHomographyQuadToBin(
            uFrame.binAndDebug.w, viewportAndTiles, uFrame.hiZParams.x,
            setup, 0u,
            uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
    }
}

uint mapActiveQuadIndex(uint k)
{
    if (k < g_Len0)
    {
        return g_Start0 + k;
    }
    if (k < g_Len01)
    {
        return g_Start1 + (k - g_Len0);
    }
    return g_Start2 + (k - g_Len01);
}

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void quadSetupMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let hiZMode = uFrame.hiZParams.x;
    let slotCap = decodeActiveSectionSlotCapWord(uFrame.tuningParams.x);
    let occSectionCount = (hiZMode == 2u) ? min(uOccludedList[0], slotCap) : 0u;

    var loopStart = gtid;
    var loopEnd = 0u;
    var secSlot = 0u;
    var voxelQuadOffset = 0u;
    var secOrigin = float3(0.0, 0.0, 0.0);
    var secClipOrigin = float4(0.0, 0.0, 0.0, 0.0);
    var signedLodScale = -1.0;
    var isPrimarySection = false;

    if (hiZMode == 2u && wgid.x >= occSectionCount)
    {
        if (gtid == 0u && kUseSectionBasisProjection != 0u)
        {
            storeFrameStepBasis();
        }
        let occQuads = min(uOccludedQuads[0].x, kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        if (quadIdx < occQuads)
        {
            let payload = uOccludedQuads[1u + quadIdx];
            if (unpackPayloadStreamType(payload.y) == PRIM_STREAM_STATIC_VOXEL)
            {
                let occSlot = unpackPayloadOwnerSlot(payload.x, payload.y);
                if (occSlot < slotCap)
                {
                    let occMeta = uSectionMetas[occSlot];
                    let secDelta = occMeta.sectionCoord - uFrame.camSectionAndSlots.xyz;
                    let occLod = getSectionLod(occMeta);
                    let occCellShift = sectionHasFine1mCells(occMeta) ? 0u : occLod;
                    secSlot = occSlot;
                    voxelQuadOffset = occMeta.voxelQuadOffset;
                    signedLodScale = (occLod != 0u) ? float(1u << occCellShift) : -1.0;
                    secOrigin = float3(secDelta) * 16.0 - uFrame.camFracAndMaxDist.xyz;
                    if (kUseSectionBasisProjection != 0u)
                    {
                        secClipOrigin = mul(uFrame.camRelViewProj, float4(secOrigin, 1.0));
                    }
                    loopStart = unpackPayloadLocalIndex(payload.x);
                    loopEnd = loopStart + 1u;
                }
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
    else
    {
        if (gtid == 0u)
        {
            cullAndPublishSection(wgid.x, hiZMode, slotCap);
        }
        GroupMemoryBarrierWithGroupSync();
        if (g_SectionVisible == 0u)
        {
            return;
        }
        isPrimarySection = true;
        secSlot = g_SectionSlot;
        voxelQuadOffset = g_VoxelQuadOffset;
        signedLodScale = g_LodScale;
        secOrigin = g_SectionOriginCamRel;
        if (kUseSectionBasisProjection != 0u)
        {
            secClipOrigin = g_SectionClipOrigin;
        }
        loopEnd = g_DirActiveTotal;
    }

    for (uint k = loopStart; k < loopEnd; k += kCullLocalX)
    {
        let localIdx = isPrimarySection ? mapActiveQuadIndex(k) : k;
        processStream0Quad(secSlot, voxelQuadOffset, localIdx, secOrigin, secClipOrigin, signedLodScale);
    }
}
