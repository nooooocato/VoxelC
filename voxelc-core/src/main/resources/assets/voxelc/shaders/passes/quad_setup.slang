module quad_setup;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;

// Pass 1a: Static Streams 0 & 1 culling, Nanite micro-quad direct scatter,
// and Larrabee Bin 0 / Bin 1 binning with Two-Phase Hi-Z occlusion culling (Spec 3.4, 4.4, 5.1 #6).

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
[[vk::binding(10, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(11, 0)]] VisBufferRW uVisBuffer;
[[vk::binding(12, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(13, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(14, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(15, 0)]] RWStructuredBuffer<uint> uOccludedQuads;
[[vk::binding(16, 0)]] Sampler2D<float> uHiZSampler;
[[vk::binding(17, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
groupshared uint g_ActiveGeneralQuadCount;
groupshared SectionMeta g_Meta;
groupshared float3 g_SectionOriginCamRel;

void emitToBin(FrameUniforms frame, RasterQuad rq, int4 pixelRect, uint binLayer)
{
    emitQuadToBin(
        frame, rq, pixelRect, binLayer,
        uRasterQuads, uQuadTileRects, uSetupCountBuf, uTileCounts, uTileTotalCounts, uDiagCounters);
}

float alphaCutoffFromMode(uint mode)
{
    if (mode == ALPHA_CUTOFF_0_1)
    {
        return 0.1;
    }
    if (mode == ALPHA_CUTOFF_0_5 || mode == ALPHA_CUTOFF_DITHER)
    {
        return 0.5;
    }
    return 0.0;
}

bool tryCullQuadByHiZ(
    FrameUniforms frame, int4 pixelRect, float maxNdcZ, uint primId, bool testHiZ, bool recordOccluded)
{
    if (!testHiZ)
    {
        return false;
    }
    if (!isScreenRectOccludedByHiZ2x2(
            uHiZSampler, frame.hiZParams,
            float2(pixelRect.xy), float2(pixelRect.zw), maxNdcZ))
    {
        return false;
    }
    if (recordOccluded)
    {
        let occCount = WaveActiveCountBits(true);
        uint occBase = 0u;
        if (WaveIsFirstLane())
        {
            InterlockedAdd(uOccludedQuads[0], occCount, occBase);
        }
        let occIdx = WaveReadLaneFirst(occBase) + WavePrefixCountBits(true);
        if (occIdx < kMaxOccludedQuads)
        {
            uOccludedQuads[1u + occIdx] = primId;
            return true;
        }
        // Overflow: fall back to normal Phase-1 emission for zero-hole safety.
        return false;
    }
    return true;
}


void processStream0Quad(
    FrameUniforms frame, uint slot, uint voxelQuadOffset, uint localIdx, float3 secOrigin,
    bool testHiZ, bool recordOccluded)
{
    let q = uQuads[voxelQuadOffset + localIdx];
    let dir = unpackQuadDir(q);
    let pos = float3(unpackQuadPos(q));
    let size = float2(unpackQuadSize(q));
    let basis = buildPlaneBasis(dir);
    let quadOrigin = secOrigin + pos + basis.originOffset;

    if (!isAxialFrontFacing(dir, quadOrigin, frame.timingAndClip.z))
    {
        return;
    }

    let primId = packStaticPrimId(PRIM_STREAM_STATIC_VOXEL, slot, localIdx);
    let pre = preSetupClipQuad(
        quadOrigin,
        basis.tU * size.x,
        basis.tV * size.y,
        frame.camRelViewProj,
        frame.viewportAndTiles.xy,
        frame.timingAndClip.y,
        false);

    if (!pre.valid || tryCullQuadByHiZ(frame, pre.pixelRect, pre.maxNdcZ, primId, testHiZ, recordOccluded))
    {
        return;
    }

    let setup = finalizeClipQuad(
        pre,
        frame.viewportAndTiles.xy,
        true,
        false,
        primId,
        RENDER_LAYER_OPAQUE,
        unpackQuadMaterialId(q));

    if (!setup.valid)
    {
        return;
    }

    if (shouldMicroRasterize(setup, decodeMicroMaxPixels(frame)))
    {
        rasterizeMicroQuadOpaque(
            setup.rq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWave(uDiagCounters);
    }
    else
    {
        emitToBin(frame, setup.rq, setup.pixelRect, 0u);
    }
}

void processStream1Quad(
    FrameUniforms frame, uint slot, uint generalQuadOffset, uint localIdx, float3 secOrigin,
    bool testHiZ, bool recordOccluded)
{
    let gq = uStaticGeneralQuads[generalQuadOffset + localIdx];
    let renderLayer = getGeneralRenderLayer(gq);
    let baseOriginCamRel = secOrigin + gq.origin;
    var quadOriginCamRel = baseOriginCamRel;
    var quadEdgeU = gq.edgeU;
    var quadEdgeV = gq.edgeV;
    let dirHint = getGeneralNormalDirHint(gq);
    if (!isGeneralDoubleSided(gq)
        && dirHint < 6u
        && !isAxialFrontFacing(dirHint, baseOriginCamRel, frame.timingAndClip.z))
    {
        return;
    }

    let cutoutLodTag = getGeneralCutoutLodTag(gq);
    let primId = packStaticPrimId(PRIM_STREAM_STATIC_GENERAL, slot, localIdx);
    if (cutoutLodTag == CUTOUT_LOD_VINE)
    {
        if (!evalVineLodStretch(frame, slot, gq, baseOriginCamRel, quadOriginCamRel, quadEdgeU, quadEdgeV))
        {
            return;
        }
    }
    let quadCenterCamRel = quadOriginCamRel + 0.5 * (quadEdgeU + quadEdgeV);
    if (cutoutLodTag != CUTOUT_LOD_PROTECTED
        && cutoutLodTag != CUTOUT_LOD_VINE
        && shouldDistanceCullCutoutLod(frame, cutoutLodTag, primId, slot, gq, secOrigin, quadCenterCamRel))
    {
        return;
    }

    let isTriangle = isGeneralTriangle(gq);
    let pre = preSetupClipQuad(
        quadOriginCamRel,
        quadEdgeU,
        quadEdgeV,
        frame.camRelViewProj,
        frame.viewportAndTiles.xy,
        frame.timingAndClip.y,
        isTriangle);

    if (!pre.valid || tryCullQuadByHiZ(frame, pre.pixelRect, pre.maxNdcZ, primId, testHiZ, recordOccluded))
    {
        return;
    }

    var setup = finalizeClipQuad(
        pre,
        frame.viewportAndTiles.xy,
        isGeneralDoubleSided(gq),
        isTriangle,
        primId,
        renderLayer,
        gq.materialId);

    if (!setup.valid)
    {
        return;
    }

    var effectiveLayer = renderLayer;
    let lodFlags = decodeCutoutLodFlags(frame);
    if ((lodFlags & CUTOUT_LOD_FLAG_ENABLED) != 0u && effectiveLayer == RENDER_LAYER_CUTOUT)
    {
        if (cutoutLodTag == CUTOUT_LOD_OVERLAY && (lodFlags & CUTOUT_LOD_FLAG_OVERLAY_CULL) != 0u)
        {
            let overlayMaxPx = decodeCutoutOverlayCullMaxPixels(frame);
            if (overlayMaxPx > 0u && setup.pixelArea <= overlayMaxPx)
            {
                return;
            }
        }
        else if ((cutoutLodTag == CUTOUT_LOD_SHELL_0
                && shouldPromoteCutoutShell0ToOpaque(frame, slot, gq, secOrigin, setup.pixelArea))
            || (cutoutLodTag == CUTOUT_LOD_SHELL_1
                && shouldPromoteCutoutShell1ToOpaque(frame, slot, gq, secOrigin)))
        {
            effectiveLayer = RENDER_LAYER_OPAQUE;
            setup.rq.rasterFlags = (RENDER_LAYER_OPAQUE & 0x3u) | (setup.rq.rasterFlags & ~0x3u);
        }
    }

    if (effectiveLayer == RENDER_LAYER_OPAQUE && shouldMicroRasterize(setup, decodeMicroMaxPixels(frame)))
    {
        rasterizeMicroQuadOpaque(
            setup.rq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
        addMicroQuadDiagWave(uDiagCounters);
    }
    else if (effectiveLayer == RENDER_LAYER_CUTOUT && shouldMicroRasterize(setup, decodeMicroCutoutMaxPixels(frame)))
    {
        let maskId = getCutoutMaskId(gq, uMaterials);
        let cutoff = alphaCutoffFromMode(getGeneralAlphaCutoffMode(gq));
        let texSlot = getGeneralTextureSlot(gq);
        if (texSlot == 0u)
        {
            rasterizeMicroQuadCutout(
                setup.rq, setup.pixelRect, frame.viewportAndTiles,
                gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
                uCutoutAlphaMasks, uBlockAtlas, uVisBuffer, uTileTotalCounts, uDiagCounters);
        }
        else
        {
            rasterizeMicroQuadCutout(
                setup.rq, setup.pixelRect, frame.viewportAndTiles,
                gq.uvOrigin, gq.uvAxisU, gq.uvAxisV, maskId, cutoff,
                uCutoutAlphaMasks, g_Textures[NonUniformResourceIndex(texSlot)],
                uVisBuffer, uTileTotalCounts, uDiagCounters);
        }
        addMicroQuadDiagWave(uDiagCounters);
    }
    else
    {
        let binLayer = effectiveLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
        emitToBin(frame, setup.rq, setup.pixelRect, binLayer);
    }
}

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void quadSetupMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let hiZMode = frame.hiZParams.x;
    let occSectionCount = (hiZMode == 2u) ? min(uOccludedList[0], kMaxResidentSections) : 0u;

    if (hiZMode == 2u && wgid.x >= occSectionCount)
    {
        let occQuads = min(uOccludedQuads[0], kMaxOccludedQuads);
        let quadIdx = (wgid.x - occSectionCount) * kCullLocalX + gtid;
        if (quadIdx < occQuads)
        {
            let primId = uOccludedQuads[1u + quadIdx];
            let streamType = unpackPrimStreamType(primId);
            let slot = unpackPrimOwnerSlot(primId);
            let localIdx = unpackPrimLocalIndex(primId);
            if (slot < kMaxResidentSections)
            {
                let meta = uSectionMetas[slot];
                let secDelta = meta.sectionCoord - frame.camSectionAndSlots.xyz;
                let secOrigin = float3(secDelta) * 16.0 - frame.camFracAndMaxDist.xyz;
                if (streamType == PRIM_STREAM_STATIC_VOXEL)
                {
                    processStream0Quad(frame, slot, meta.voxelQuadOffset, localIdx, secOrigin, true, false);
                }
                else if (streamType == PRIM_STREAM_STATIC_GENERAL)
                {
                    processStream1Quad(frame, slot, meta.generalQuadOffset, localIdx, secOrigin, true, false);
                }
            }
        }
        return;
    }

    if (gtid == 0u)
    {
        g_SectionVisible = 0u;
        g_ActiveGeneralQuadCount = 0u;
        let activeSlots = min(uint(max(frame.camSectionAndSlots.w, 0)), kMaxResidentSections);
        var slot = kNoTileSentinel;

        if (hiZMode == 2u)
        {
            let occCount = uOccludedList[0];
            if (wgid.x < occCount)
            {
                slot = uOccludedList[1u + wgid.x];
            }
        }
        else if (wgid.x < activeSlots)
        {
            slot = uSectionOrder[wgid.x];
        }

        g_SectionSlot = slot;
        if (slot < kMaxResidentSections)
        {
            let meta = uSectionMetas[slot];
            g_Meta = meta;
            if (isSectionActive(meta) && (meta.voxelQuadCount > 0u || meta.generalQuadCount > 0u))
            {
                let secDelta = meta.sectionCoord - frame.camSectionAndSlots.xyz;
                let originCamRel = float3(secDelta) * 16.0 - frame.camFracAndMaxDist.xyz;
                g_SectionOriginCamRel = originCamRel;

                let bmin = originCamRel;
                let bmax = originCamRel + float3(16.0, 16.0, 16.0);
                let centerXZ = originCamRel.xz + float2(8.0, 8.0);
                let maxDist = frame.camFracAndMaxDist.w + 14.0;

                if (dot(centerXZ, centerXZ) <= maxDist * maxDist
                    && intersectsFrustumAabb(frame.frustumPlanes, bmin, bmax))
                {
                    if (hiZMode == 1u
                        && isSectionOccludedByHiZ(
                            uHiZSampler, frame.camRelViewProj, frame.hiZParams,
                            bmin, bmax, frame.timingAndClip.y))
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
                    else if (hiZMode == 2u
                        && isSectionOccludedByHiZ(
                            uHiZSampler, frame.camRelViewProj, frame.hiZParams,
                            bmin, bmax, frame.timingAndClip.y))
                    {
                        // Still occluded by freshly built Phase-1 Hi-Z: do not resurrect.
                    }
                    else
                    {
                        g_SectionVisible = 1u;
                        g_ActiveGeneralQuadCount = resolveActiveGeneralQuadCount(meta, frame, bmin, bmax);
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
        }
    }

    GroupMemoryBarrierWithGroupSync();
    if (g_SectionVisible == 0u)
    {
        return;
    }

    let meta = g_Meta;
    let secOrigin = g_SectionOriginCamRel;
    let slot = g_SectionSlot;
    let testPerQuadHiZ = (hiZMode == 1u) || (hiZMode == 2u);
    let recordPerQuadHiZ = (hiZMode == 1u);

    // 1. Stream 0 (Opaque 8B greedy voxel quads) runs BEFORE Stream 1 (Spec 4.4).
    for (uint i = gtid; i < meta.voxelQuadCount; i += kCullLocalX)
    {
        processStream0Quad(frame, slot, meta.voxelQuadOffset, i, secOrigin, testPerQuadHiZ, recordPerQuadHiZ);
    }

    // 2. Stream 1 (Static 80B GeneralQuads: opaque, cutout, translucent) with suffix truncation.
    let activeGeneralCount = g_ActiveGeneralQuadCount;
    for (uint i = gtid; i < activeGeneralCount; i += kCullLocalX)
    {
        processStream1Quad(frame, slot, meta.generalQuadOffset, i, secOrigin, testPerQuadHiZ, recordPerQuadHiZ);
    }
}
