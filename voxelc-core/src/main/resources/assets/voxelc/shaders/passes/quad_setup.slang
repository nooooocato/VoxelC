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
groupshared uint g_LaneSlot[kCullLocalX];
groupshared uint g_LaneOffset[kCullLocalX];
groupshared float3 g_LaneOrigin[kCullLocalX];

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
            g_SectionVisible = meta.voxelQuadCount > 0u ? 1u : 0u;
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

void processStream0Quad(
    uint slot, uint voxelQuadOffset, uint localIdx, float3 secOrigin)
{
    QuadData qHeader;
    qHeader.word0 = uQuads[voxelQuadOffset + localIdx].word0;
    qHeader.word1 = 0u;
    let dir = unpackQuadDir(qHeader);
    let pos = float3(unpackQuadPos(qHeader));
    let size = float2(unpackQuadSize(qHeader));
    let basis = buildPlaneBasis(dir);
    let quadOrigin = secOrigin + pos + basis.originOffset;

    if (!isAxialFrontFacing(dir, quadOrigin, uFrame[0].timingAndClip.z))
    {
        return;
    }

    let primId = packStaticPrimId(PRIM_STREAM_STATIC_VOXEL, slot, localIdx);
    let pre = preSetupClipQuad(
        quadOrigin,
        basis.tU * size.x,
        basis.tV * size.y,
        uFrame,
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
        setup.rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | ((materialId & 0x3FFFFFFFu) << 2u);
        emitHomographyQuadToBin(
            uFrame[0].binAndDebug.w, viewportAndTiles, uFrame[0].hiZParams.x,
            setup, 0u,
            uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
    }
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
                    g_LaneSlot[gtid] = occSlot;
                    g_LaneOffset[gtid] = occMeta.voxelQuadOffset;
                    g_LaneOrigin[gtid] = float3(secDelta) * 16.0 - uFrame[0].camFracAndMaxDist.xyz;
                    loopStart = unpackPrimLocalIndex(primId);
                    loopEnd = loopStart + 1u;
                }
            }
        }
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
        loopEnd = g_VoxelQuadCount;
    }

    for (uint i = loopStart; i < loopEnd; i += kCullLocalX)
    {
        processStream0Quad(g_LaneSlot[gtid], g_LaneOffset[gtid], i, g_LaneOrigin[gtid]);
    }
}
