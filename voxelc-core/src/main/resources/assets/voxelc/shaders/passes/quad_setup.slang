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
[[vk::binding(11, 0)]] RWStructuredBuffer<uint64_t> uVisBuffer;
[[vk::binding(12, 0)]] RWStructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(13, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(14, 0)]] StructuredBuffer<CutoutAlphaMask> uCutoutAlphaMasks;
[[vk::binding(15, 0)]] Sampler2D<float> uHiZSampler;
[[vk::binding(16, 0)]] Sampler2D<float4> uBlockAtlas;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

groupshared uint g_SectionSlot;
groupshared uint g_SectionVisible;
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

[shader("compute")]
[numthreads(kCullLocalX, 1, 1)]
void quadSetupMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let hiZMode = frame.hiZParams.x;

    if (gtid == 0u)
    {
        g_SectionVisible = 0u;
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
    let viewport = frame.viewportAndTiles.xy;
    let nearEps = frame.timingAndClip.y;
    let bobMargin = frame.timingAndClip.z;

    // 1. Stream 0 (Opaque 8B greedy voxel quads) runs BEFORE Stream 1 (Spec 4.4).
    for (uint i = gtid; i < meta.voxelQuadCount; i += kCullLocalX)
    {
        let q = uQuads[meta.voxelQuadOffset + i];
        let dir = unpackQuadDir(q);
        let pos = float3(unpackQuadPos(q));
        let size = float2(unpackQuadSize(q));
        let basis = buildPlaneBasis(dir);
        let quadOrigin = secOrigin + pos + basis.originOffset;

        if (!isAxialFrontFacing(dir, quadOrigin, bobMargin))
        {
            continue;
        }

        let primId = packStaticPrimId(PRIM_STREAM_STATIC_VOXEL, slot, i);
        let setup = setupClipQuad(
            quadOrigin,
            basis.tU * size.x,
            basis.tV * size.y,
            frame.camRelViewProj,
            viewport,
            nearEps,
            true,
            false,
            primId,
            RENDER_LAYER_OPAQUE,
            unpackQuadMaterialId(q));

        if (!setup.valid)
        {
            continue;
        }

        if (setup.pixelArea <= kMicroMaxPixels)
        {
            rasterizeMicroQuadOpaque(
                setup.rq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
            uint prevMicro = 0u;
            InterlockedAdd(uDiagCounters[DIAG_MICRO_RASTERIZED_QUADS], 1u, prevMicro);
        }
        else
        {
            emitToBin(frame, setup.rq, setup.pixelRect, 0u);
        }
    }

    // 2. Stream 1 (Static 80B GeneralQuads: opaque, cutout, translucent).
    for (uint i = gtid; i < meta.generalQuadCount; i += kCullLocalX)
    {
        let gq = uStaticGeneralQuads[meta.generalQuadOffset + i];
        let renderLayer = getGeneralRenderLayer(gq);
        if (hiZMode == 2u && renderLayer == RENDER_LAYER_TRANSLUCENT)
        {
            // Phase 2 only re-tests Bin 0 opaque/cutout; translucent is binned in Phase 1.
            continue;
        }

        let primId = packStaticPrimId(PRIM_STREAM_STATIC_GENERAL, slot, i);
        let setup = setupClipQuad(
            secOrigin + gq.origin,
            gq.edgeU,
            gq.edgeV,
            frame.camRelViewProj,
            viewport,
            nearEps,
            isGeneralDoubleSided(gq),
            isGeneralTriangle(gq),
            primId,
            renderLayer,
            gq.materialId);

        if (!setup.valid)
        {
            continue;
        }

        if (renderLayer == RENDER_LAYER_OPAQUE && setup.pixelArea <= kMicroMaxPixels)
        {
            rasterizeMicroQuadOpaque(
                setup.rq, setup.pixelRect, frame.viewportAndTiles, uVisBuffer, uTileTotalCounts);
            uint prevMicro = 0u;
            InterlockedAdd(uDiagCounters[DIAG_MICRO_RASTERIZED_QUADS], 1u, prevMicro);
        }
        else if (renderLayer == RENDER_LAYER_CUTOUT && setup.pixelArea <= kMicroCutoutMaxPixels)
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
            uint prevMicro = 0u;
            InterlockedAdd(uDiagCounters[DIAG_MICRO_RASTERIZED_QUADS], 1u, prevMicro);
        }
        else
        {
            let binLayer = renderLayer == RENDER_LAYER_TRANSLUCENT ? 1u : 0u;
            emitToBin(frame, setup.rq, setup.pixelRect, binLayer);
        }
    }
}
