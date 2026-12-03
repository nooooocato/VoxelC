module quad_setup;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;

// Pass 1a: Stream 0 (8B greedy voxel quads) culling, Nanite micro-quad direct scatter,
// section frustum/Hi-Z occlusion list population, and Phase-2 Stream 0 resurrection.
// Pure voxel-only pipeline with zero bindless set=1 or Stream 1 dependencies.

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(2, 0)]] StructuredBuffer<QuadData> uQuads;
[[vk::binding(3, 0)]] StructuredBuffer<uint> uSectionOrder;
[[vk::binding(4, 0)]] RWStructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(5, 0)]] RWStructuredBuffer<uint4> uQuadTileRects;
[[vk::binding(6, 0)]] RWStructuredBuffer<uint> uSetupCountBuf;
[[vk::binding(7, 0)]] RWStructuredBuffer<uint> uTileCounts;
[[vk::binding(8, 0)]] RWStructuredBuffer<uint> uOccludedList;
[[vk::binding(9, 0)]] RWStructuredBuffer<uint> uDiagCounters;
[[vk::binding(10, 0)]] VisBufferRW uVisBuffer;
[[vk::binding(11, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(12, 0)]] RWStructuredBuffer<uint> uOccludedQuads;
[[vk::binding(13, 0)]] Sampler2D<float> uHiZSampler;

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_VoxelQuadOffset;
groupshared uint g_VoxelQuadCount;
groupshared float3 g_SectionOriginCamRel;
groupshared float4 g_SectionClipOrigin;
groupshared float4 g_StepAxis[3];
groupshared uint g_DirActiveTotal;
groupshared uint g_Len0;
groupshared uint g_Len01;
groupshared uint g_Start0;
groupshared uint g_Start1;
groupshared uint g_Start2;
groupshared uint g_LaneSlot[kCullLocalX];
groupshared uint g_LaneOffset[kCullLocalX];
groupshared float3 g_LaneOrigin[kCullLocalX];
groupshared float4 g_LaneClipOrigin[kCullLocalX];

void storeFrameStepBasis()
{
    let vp = uFrame[0].camRelViewProj;
    g_StepAxis[0] = float4(vp[0][0], vp[1][0], vp[2][0], vp[3][0]);
    g_StepAxis[1] = float4(vp[0][1], vp[1][1], vp[2][1], vp[3][1]);
    g_StepAxis[2] = float4(vp[0][2], vp[1][2], vp[2][2], vp[3][2]);
}

void loadSectionDirRanges(uint slot, uint voxelQuadCount, float3 originCamRel)
{
    let bob = uFrame[0].timingAndClip.z;
    let camInsideSection = all(originCamRel <= float3(bob))
        && all(originCamRel + float3(16.0, 16.0, 16.0) >= float3(-bob));
    if (kUseSectionBasisProjection == 0u || camInsideSection)
    {
        g_Start0 = 0u;
        g_Len0 = voxelQuadCount;
        g_Len01 = voxelQuadCount;
        g_DirActiveTotal = voxelQuadCount;
        return;
    }

    let meta = uSectionMetas[slot];
    if ((meta.voxelDirEnd45 >> 16u) != voxelQuadCount)
    {
        g_Start0 = 0u;
        g_Len0 = voxelQuadCount;
        g_Len01 = voxelQuadCount;
        g_DirActiveTotal = voxelQuadCount;
        return;
    }

    let e0 = meta.voxelDirEnd01 & 0xFFFFu;
    let e1 = meta.voxelDirEnd01 >> 16u;
    let e2 = meta.voxelDirEnd23 & 0xFFFFu;
    let e3 = meta.voxelDirEnd23 >> 16u;
    let e4 = meta.voxelDirEnd45 & 0xFFFFu;
    let e5 = meta.voxelDirEnd45 >> 16u;

    let xStart = (originCamRel.x + 1.0 <= bob) ? 0u : e0;
    let xEnd = (originCamRel.x + 15.0 >= -bob) ? e1 : e0;
    let yStart = (originCamRel.y + 1.0 <= bob) ? e1 : e2;
    let yEnd = (originCamRel.y + 15.0 >= -bob) ? e3 : e2;
    let zStart = (originCamRel.z + 1.0 <= bob) ? e3 : e4;
    let zEnd = (originCamRel.z + 15.0 >= -bob) ? e5 : e4;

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

void cullAndPublishSection(uint groupIdX, uint hiZMode)
{
    g_SectionVisible = 0u;
    let slot = resolveStaticSectionSlot(
        uFrame[0].camSectionAndSlots.w, hiZMode, groupIdX, uOccludedList, uSectionOrder);
    g_SectionSlot = slot;
    if (slot >= kMaxResidentSections)
    {
        return;
    }

    let meta = uSectionMetas[slot];
    if (!isSectionActive(meta) || (meta.voxelQuadCount == 0u && meta.generalQuadCount == 0u))
    {
        return;
    }

    let camSectionAndSlots = uFrame[0].camSectionAndSlots;
    let camFracAndMaxDist = uFrame[0].camFracAndMaxDist;
    let secDelta = meta.sectionCoord - camSectionAndSlots.xyz;
    let originCamRel = float3(secDelta) * 16.0 - camFracAndMaxDist.xyz;
    g_SectionOriginCamRel = originCamRel;
    g_VoxelQuadOffset = meta.voxelQuadOffset;
    g_VoxelQuadCount = meta.voxelQuadCount;

    let bmin = originCamRel;
    let bmax = originCamRel + float3(16.0, 16.0, 16.0);
    let centerXZ = originCamRel.xz + float2(8.0, 8.0);
    let maxDist = camFracAndMaxDist.w + 14.0;

    if (dot(centerXZ, centerXZ) <= maxDist * maxDist
        && intersectsFrustumAabbFromFrame(uFrame, bmin, bmax))
    {
        let secOccluded = (hiZMode == 1u || hiZMode == 2u)
            && isSectionOccludedByHiZ(
                uHiZSampler, uFrame[0].camRelViewProj, uFrame[0].hiZParams,
                bmin, bmax, uFrame[0].timingAndClip.y);
        if (secOccluded)
        {
            if (hiZMode == 1u)
            {
                uint occIdx = 0u;
                InterlockedAdd(uOccludedList[0], 1u, occIdx);
                if (occIdx < kMaxResidentSections)
                {
                    uOccludedList[1u + occIdx] = slot;
                }
                uint prevHiZ = 0u;
                InterlockedAdd(uDiagCounters[DIAG_HIZ_CULLED_SECTIONS], 1u, prevHiZ);
            }
        }
        else
        {
            let vCount = g_VoxelQuadCount;
            g_SectionVisible = vCount > 0u ? 1u : 0u;
            if (vCount > 0u)
            {
                let secOrg = g_SectionOriginCamRel;
                if (kUseSectionBasisProjection != 0u)
                {
                    g_SectionClipOrigin = mul(uFrame[0].camRelViewProj, float4(secOrg, 1.0));
                    storeFrameStepBasis();
                }
                loadSectionDirRanges(slot, vCount, secOrg);
            }
            uint prevVis = 0u;
            InterlockedAdd(uDiagCounters[DIAG_VISIBLE_SECTIONS], 1u, prevVis);
            if (hiZMode == 2u)
            {
                InterlockedAdd(uDiagCounters[DIAG_HIZ_RESURRECTED_SECTIONS], 1u, prevVis);
            }
        }
    }
    else
    {
        uint prevCulled = 0u;
        InterlockedAdd(uDiagCounters[DIAG_CULLED_SECTIONS], 1u, prevCulled);
    }
}

void processStream0Quad(uint gtid, uint localIdx)
{
    let voxelQuadOffset = g_LaneOffset[gtid];
    QuadData qHeader;
    qHeader.word0 = uQuads[voxelQuadOffset + localIdx].word0;
    qHeader.word1 = 0u;
    let dir = unpackQuadDir(qHeader);
    let anchor = float3(unpackQuadPos(qHeader)) + float3(
        dir == 0u ? 1.0 : 0.0,
        dir == 2u ? 1.0 : 0.0,
        dir == 4u ? 1.0 : 0.0);

    if (!isAxialFrontFacing(dir, g_LaneOrigin[gtid] + anchor, uFrame[0].timingAndClip.z))
    {
        return;
    }

    let size = float2(unpackQuadSize(qHeader));
    let primId = packStaticPrimId(PRIM_STREAM_STATIC_VOXEL, g_LaneSlot[gtid], localIdx);
    float4 c0;
    float4 du;
    float4 dv;
    if (kUseSectionBasisProjection != 0u)
    {
        c0 = g_LaneClipOrigin[gtid];
        c0 += g_StepAxis[0] * anchor.x;
        c0 += g_StepAxis[1] * anchor.y;
        c0 += g_StepAxis[2] * anchor.z;
        let axisU = dir < 2u ? 2u : 0u;
        let axisV = (dir == 2u || dir == 3u) ? 2u : 1u;
        du = g_StepAxis[axisU] * size.x;
        dv = g_StepAxis[axisV] * size.y;
    }
    else
    {
        let basis = buildPlaneBasis(dir);
        let quadOrigin = g_LaneOrigin[gtid] + anchor;
        let vp = uFrame[0].camRelViewProj;
        c0 = mul(vp, float4(quadOrigin, 1.0));
        du = mul(vp, float4(basis.tU * size.x, 0.0));
        dv = mul(vp, float4(basis.tV * size.y, 0.0));
    }
    let pre = preSetupClipQuadFromBasis(
        c0, du, dv,
        uFrame[0].viewportAndTiles.xy,
        uFrame[0].timingAndClip.y,
        false);

    let hiZMode = uFrame[0].hiZParams.x;
    if (!pre.valid || tryCullQuadByHiZ(
            uFrame[0].hiZParams, uHiZSampler, uOccludedQuads, pre.pixelRect, pre.maxNdcZ, primId,
            hiZMode != 0u, hiZMode == 1u))
    {
        return;
    }

    var setup = finalizeClipQuadHomography(
        pre,
        uFrame[0].viewportAndTiles.xy,
        true,
        false,
        primId,
        RENDER_LAYER_OPAQUE,
        0u);

    if (!setup.valid)
    {
        return;
    }

    let viewportAndTiles = uFrame[0].viewportAndTiles;
    if (shouldMicroRasterize(setup, decodeMicroMaxPixels(uFrame[0])))
    {
        rasterizeMicroQuadOpaqueHomography(
            setup, viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWave(uDiagCounters);
    }
    else
    {
        let materialId = uQuads[voxelQuadOffset + localIdx].word1 & 0xFFFFu;
        setup.rasterFlags = packRasterFlags(RENDER_LAYER_OPAQUE, false, materialId);
        emitHomographyQuadToBin(
            uFrame[0].binAndDebug.w, viewportAndTiles, uFrame[0].hiZParams.x,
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
    let hiZMode = uFrame[0].hiZParams.x;
    let occSectionCount = (hiZMode == 2u) ? min(uOccludedList[0], kMaxResidentSections) : 0u;

    var loopStart = gtid;
    var loopEnd = 0u;

    if (hiZMode == 2u && wgid.x >= occSectionCount)
    {
        if (gtid == 0u)
        {
            if (kUseSectionBasisProjection != 0u)
            {
                storeFrameStepBasis();
            }
            g_Start0 = 0u;
            g_Len0 = 0xFFFFFFFFu;
            g_Len01 = 0xFFFFFFFFu;
        }
        let occQuads = min(uOccludedQuads[0], kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        if (quadIdx < occQuads)
        {
            let primId = uOccludedQuads[1u + quadIdx];
            if (unpackPrimStreamType(primId) == PRIM_STREAM_STATIC_VOXEL)
            {
                let occSlot = unpackPrimOwnerSlot(primId);
                if (occSlot < kMaxResidentSections)
                {
                    let occMeta = uSectionMetas[occSlot];
                    let secDelta = occMeta.sectionCoord - uFrame[0].camSectionAndSlots.xyz;
                    let occSecOrigin = float3(secDelta) * 16.0 - uFrame[0].camFracAndMaxDist.xyz;
                    g_LaneSlot[gtid] = occSlot;
                    g_LaneOffset[gtid] = occMeta.voxelQuadOffset;
                    g_LaneOrigin[gtid] = occSecOrigin;
                    if (kUseSectionBasisProjection != 0u)
                    {
                        g_LaneClipOrigin[gtid] = mul(uFrame[0].camRelViewProj, float4(occSecOrigin, 1.0));
                    }
                    loopStart = unpackPrimLocalIndex(primId);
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
            cullAndPublishSection(wgid.x, hiZMode);
        }
        GroupMemoryBarrierWithGroupSync();
        if (g_SectionVisible == 0u)
        {
            return;
        }
        g_LaneSlot[gtid] = g_SectionSlot;
        g_LaneOffset[gtid] = g_VoxelQuadOffset;
        g_LaneOrigin[gtid] = g_SectionOriginCamRel;
        if (kUseSectionBasisProjection != 0u)
        {
            g_LaneClipOrigin[gtid] = g_SectionClipOrigin;
        }
        loopEnd = g_DirActiveTotal;
    }

    for (uint k = loopStart; k < loopEnd; k += kCullLocalX)
    {
        processStream0Quad(gtid, mapActiveQuadIndex(k));
    }
}
