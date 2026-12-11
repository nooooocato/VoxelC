module raster_larrabee;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.quad_setup_common;
import common.material_eval;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 3: Larrabee 32x32 compute rasterizer (128 threads = 4 x Wave32) with:
//   - Preloaded global visBuffer into uint32 SoA (g_TileDepth + g_TilePrim)
//   - 2x2 checkerboard static warp-to-subblock ownership (zero shared atomics, zero per-quad barriers)
//   - Dual-PSO specialization via IRasterCutoutPolicy (OpaqueOnlyPolicy vs CutoutEnabledPolicy)
//     with identical Set 1 bindings 0..6 (zero binding slot drift)
//   - Tier-B kEnableDiagCounters Specialization Constant gating hot-loop diagnostic accumulators
//   - Dual-mode writeout: plain store for normal tiles (isSplit==0),
//     Read-Before-Atomic 64-bit InterlockedMax for split heavy-tile chunks (isSplit==1)
// (Spec 3.4, 4.4, 5.3).

[[vk::binding(0, 1)]] StructuredBuffer<RasterQuad> uRasterQuads;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileOffsets;
[[vk::binding(2, 1)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(3, 1)]] StructuredBuffer<uint> uTileQuadIndices;
[[vk::binding(4, 1)]] StructuredBuffer<TileWorkItem> uActiveTileWorkList;
[[vk::binding(5, 1)]] VisBufferRW uVisBuffer;
[[vk::binding(6, 1)]] RWStructuredBuffer<uint> uDiagCounters;

groupshared uint g_TileDepth[1024];
groupshared uint g_TilePrim[1024];
groupshared uint g_SubblockMinDepth[32];
groupshared uint g_TileMinDepth;
groupshared RasterQuad g_Batch[kRasterBatchSize];
groupshared uint g_BatchMasks[kRasterBatchSize];
groupshared uint g_BatchTrivialMasks[kRasterBatchSize];
groupshared uint g_CutoutIndices[kCutoutCompactCap];
groupshared uint g_CutoutCount;
groupshared uint g_CutoutOverflow;
groupshared uint g_WgCutoutMaskHits;
groupshared uint g_WgWroteInInterval;
groupshared uint g_WgSharedAtomics;
groupshared uint g_WgEarlyZPruned;
groupshared uint g_WgSlotsTested;
groupshared uint g_WgSlotsAccepted;
groupshared uint g_DirtySbMask;

public interface IRasterCutoutPolicy
{
    static const bool kSupportCutout;
    static TileWorkItem loadWorkItem(uint groupIdx, uint maxWorkItemsPerBin);
    static void initCutoutCounters();
    static void recordCutoutQuad(RasterQuad rq, uint quadIdx);
    static bool testPixelCutoutAlpha(
        uint2 payload40,
        uint rasterFlags,
        float3 invH0,
        float3 invH1,
        float3 invH2,
        float2 pixelCenter,
        uint2 pixelCoord,
        inout uint localMaskHits);
    static void flushCutoutMaskHits(uint localMaskHits);
    static void flushGlobalCutoutMaskHits();
}

public struct OpaqueOnlyPolicy : IRasterCutoutPolicy
{
    public static const bool kSupportCutout = false;

    public static TileWorkItem loadWorkItem(uint groupIdx, uint maxWorkItemsPerBin)
    {
        return uActiveTileWorkList[groupIdx];
    }

    public static void initCutoutCounters() {}

    public static void recordCutoutQuad(RasterQuad rq, uint quadIdx) {}

    public static bool testPixelCutoutAlpha(
        uint2 payload40,
        uint rasterFlags,
        float3 invH0,
        float3 invH1,
        float3 invH2,
        float2 pixelCenter,
        uint2 pixelCoord,
        inout uint localMaskHits)
    {
        return true;
    }

    public static void flushCutoutMaskHits(uint localMaskHits) {}

    public static void flushGlobalCutoutMaskHits() {}
}

public struct CutoutEnabledPolicy : IRasterCutoutPolicy
{
    public static const bool kSupportCutout = true;

    public static TileWorkItem loadWorkItem(uint groupIdx, uint maxWorkItemsPerBin)
    {
        return uActiveTileWorkList[maxWorkItemsPerBin - 1u - groupIdx];
    }

    public static void initCutoutCounters()
    {
        g_CutoutCount = 0u;
        g_CutoutOverflow = 0u;
        if (kEnableDiagCounters != 0u)
        {
            g_WgCutoutMaskHits = 0u;
        }
    }

    public static void recordCutoutQuad(RasterQuad rq, uint quadIdx)
    {
        if (getRasterRenderLayer(rq) == RENDER_LAYER_CUTOUT)
        {
            uint dst = 0u;
            InterlockedAdd(g_CutoutCount, 1u, dst);
            if (dst < kCutoutCompactCap)
            {
                g_CutoutIndices[dst] = quadIdx;
            }
            else
            {
                g_CutoutOverflow = 1u;
            }
        }
    }

    public static bool testPixelCutoutAlpha(
        uint2 payload40,
        uint rasterFlags,
        float3 invH0,
        float3 invH1,
        float3 invH2,
        float2 pixelCenter,
        uint2 pixelCoord,
        inout uint localMaskHits)
    {
        let holeFill4 = unpackRasterCutoutHoleFill4(rasterFlags);
        if (holeFill4 > 0u && (holeFill4 >= 15u || bayer4x4Index(pixelCoord) < holeFill4))
        {
            return true;
        }
        bool unusedDynamic = false;
        let gq = resolveRawGeneralQuadForPrim(payload40, unusedDynamic);
        float2 duvDx;
        float2 duvDy;
        let rawQuadUv = solveScreenToPlaneUv(invH0, invH1, invH2, pixelCenter, duvDx, duvDy);
        let chainTileSpan = unpackRasterChainTileSpan(rasterFlags);
        let isStretched = chainTileSpan.x > 1.0 || chainTileSpan.y > 1.0;
        let quadUv = isStretched ? frac(rawQuadUv * chainTileSpan) : rawQuadUv;
        let evalDuvDx = duvDx * chainTileSpan;
        let evalDuvDy = duvDy * chainTileSpan;

        let isDyn = isGeneralCameraRelative(gq);
        var maskId = 0u;
        var colorTexHandle = packTierBHandle(0u);
        var alphaTexHandle = ALPHA_HANDLE_NONE;
        var animSlot = 0u;
        var maskUsesSpriteUv = false;
        if (isDyn)
        {
            colorTexHandle = packTierBHandle(getGeneralTextureSlot(gq));
        }
        else
        {
            let mat = uMaterials[getGeneralMaterialId(gq)];
            let bakedLight = hasBakedVertexLight(gq);
            maskId = bakedLight ? (gq.packedLight & 0xFFFFu) : getMaterialMacroMaskId(mat);
            maskUsesSpriteUv = !bakedLight && !isTierBHandle(mat.colorTexHandle);
            colorTexHandle = (kEnableStaticBindless != 0u || !isTierBHandle(mat.colorTexHandle))
                ? mat.colorTexHandle
                : packTierBHandle(0u);
            alphaTexHandle = mat.alphaTexHandle;
            animSlot = getMaterialAnimSlot(mat);
        }

        let maskUv = maskUsesSpriteUv
            ? (gq.uvOrigin + gq.uvAxisU * quadUv.x + gq.uvAxisV * quadUv.y)
            : quadUv;
        let maskDx = maskUsesSpriteUv
            ? (gq.uvAxisU * evalDuvDx.x + gq.uvAxisV * evalDuvDx.y)
            : evalDuvDx;
        let maskDy = maskUsesSpriteUv
            ? (gq.uvAxisU * evalDuvDy.x + gq.uvAxisV * evalDuvDy.y)
            : evalDuvDy;

        let maskRes = testMacroBlockMask(
            uMacroMaskHeaders, uMacroMaskWords, maskId, maskUv, maskDx, maskDy);

        if (maskRes == CUTOUT_MASK_EMPTY)
        {
            if (kEnableDiagCounters != 0u)
            {
                localMaskHits++;
            }
            return false;
        }
        if (maskRes == CUTOUT_MASK_OPAQUE)
        {
            if (kEnableDiagCounters != 0u)
            {
                localMaskHits++;
            }
            return true;
        }

        float2 texUv;
        float2 dtexDx;
        float2 dtexDy;
        evalAffineUvAndDerivs(
            gq.uvOrigin, gq.uvAxisU, gq.uvAxisV,
            quadUv, evalDuvDx, evalDuvDy, texUv, dtexDx, dtexDy, !isStretched);
        let cutoffMode = getGeneralAlphaCutoffMode(gq);
        let threshold = cutoffMode == ALPHA_CUTOFF_0_1 ? 0.1 : 0.5;
        let useQuadLocal = isTierBHandle(colorTexHandle);
        let localUv = useQuadLocal ? quadUv : texUv;
        let localDx = useQuadLocal ? evalDuvDx : dtexDx;
        let localDy = useQuadLocal ? evalDuvDy : dtexDy;
        let alpha = sampleTieredAlphaGrad(
            alphaTexHandle, colorTexHandle, animSlot, uDynamicAnimFrames,
            uBlockAtlas, g_Textures, g_ColorArrays, g_AlphaArrays,
            localUv, localDx, localDy, texUv, dtexDx, dtexDy);
        return alpha >= threshold;
    }

    public static void flushCutoutMaskHits(uint localMaskHits)
    {
        if (kEnableDiagCounters != 0u)
        {
            let wMaskHits = WaveActiveSum(localMaskHits);
            if (WaveIsFirstLane())
            {
                InterlockedAdd(g_WgCutoutMaskHits, wMaskHits);
            }
        }
    }

    public static void flushGlobalCutoutMaskHits()
    {
        if (kEnableDiagCounters != 0u && g_WgCutoutMaskHits > 0u)
        {
            InterlockedAdd(uDiagCounters[DIAG_CUTOUT_MASK_HITS], g_WgCutoutMaskHits);
        }
    }
}

void updateSubblockAndTileMinDepth(
    uint gtid,
    uint laneId,
    uint warpSubblockMask
)
{
    if (ActiveSubgroupMath.isWave32())
    {
        var mask = warpSubblockMask;
        while (mask != 0u)
        {
            let sb = firstbitlow(mask);
            mask &= (mask - 1u);
            let dBits = g_TileDepth[sb * 32u + laneId];
            let sbMin = WaveActiveMin(dBits);
            if (laneId == 0u)
            {
                g_SubblockMinDepth[sb] = sbMin;
            }
        }
        GroupMemoryBarrierWithGroupSync();
        if (gtid < 32u)
        {
            let tileMin = WaveActiveMin(g_SubblockMinDepth[gtid]);
            if (gtid == 0u)
            {
                g_TileMinDepth = tileMin;
            }
        }
        GroupMemoryBarrierWithGroupSync();
    }
    else
    {
        // Conservative fallback for non-Wave32 GPUs (e.g., ARM Mali Wave16, Adreno Wave64).
        if (gtid < 32u)
        {
            let sb = gtid;
            var minD = 0xFFFFFFFFu;
            for (uint lane = 0u; lane < 32u; ++lane)
            {
                let dBits = g_TileDepth[sb * 32u + lane];
                minD = min(minD, dBits);
            }
            g_SubblockMinDepth[sb] = minD;
        }
        GroupMemoryBarrierWithGroupSync();
        if (gtid == 0u)
        {
            var tileMin = 0xFFFFFFFFu;
            [unroll]
            for (uint sb = 0u; sb < 32u; ++sb)
            {
                tileMin = min(tileMin, g_SubblockMinDepth[sb]);
            }
            g_TileMinDepth = tileMin;
        }
        GroupMemoryBarrierWithGroupSync();
    }
}

void classifyBatch(
    uint warpId,
    uint laneId,
    uint subblockId,
    uint tileOriginX,
    uint tileOriginY,
    uint batchCount,
    uint targetLayer,
    inout uint localEarlyZPruned,
    inout uint localSlotsTested,
    inout uint localSlotsAccepted
)
{
    let sbOrigin = float2(
        float(tileOriginX + (subblockId & 3u) * 8u),
        float(tileOriginY + (subblockId >> 2u) * 4u)
    );
    for (uint q = warpId; q < batchCount; q += 4u)
    {
        if (getRasterRenderLayer(g_Batch[q]) != targetLayer)
        {
            continue;
        }

        let maxZBits = (quantizeRevZ24(g_Batch[q].maxNdcZ) << 8u) | 0xFFu;
        var covered = false;
        var trivial = false;
        if (maxZBits > g_TileMinDepth)
        {
            if (maxZBits <= g_SubblockMinDepth[subblockId])
            {
                if (kEnableDiagCounters != 0u)
                {
                    localEarlyZPruned++;
                }
            }
            else
            {
                covered = testSubblockEdges8x4WithTrivial(g_Batch[q], sbOrigin, trivial);
            }
        }
        else if (kEnableDiagCounters != 0u)
        {
            localEarlyZPruned++;
        }

        if (ActiveSubgroupMath.isWave32())
        {
            let mask = WaveActiveBallot(covered).x;
            let trivialMask = WaveActiveBallot(trivial).x;
            if (laneId == 0u)
            {
                g_BatchMasks[q] = mask;
                g_BatchTrivialMasks[q] = trivialMask;
                if (kEnableDiagCounters != 0u)
                {
                    localSlotsTested += 32u;
                    localSlotsAccepted += countbits(mask);
                }
            }
        }
        else
        {
            if (covered)
            {
                InterlockedOr(g_BatchMasks[q], 1u << subblockId);
                if (kEnableDiagCounters != 0u)
                {
                    localSlotsAccepted++;
                }
            }
            if (trivial)
            {
                InterlockedOr(g_BatchTrivialMasks[q], 1u << subblockId);
            }
            if (laneId == 0u && kEnableDiagCounters != 0u)
            {
                localSlotsTested += 32u;
            }
        }
    }
}

void rasterizeBatch<TCutout : IRasterCutoutPolicy>(
    uint laneId,
    uint tileOriginX,
    uint tileOriginY,
    uint width,
    uint height,
    uint batchCount,
    uint warpSubblockMask,
    bool isCutoutPass,
    inout uint localSharedAtomics,
    inout uint localMaskHits,
    inout bool wroteAnyPixel,
    inout uint dirtySbMask
)
{
    let isWave32 = ActiveSubgroupMath.isWave32();
    for (uint q = 0u; q < batchCount; ++q)
    {
        var sbMask = g_BatchMasks[q] & warpSubblockMask;
        if (sbMask == 0u)
        {
            continue;
        }
        let trivialMask = g_BatchTrivialMasks[q];

        // Static 2x2 checkerboard ownership: each warp owns 8 permanently disjoint subblocks.
        // Read g_Batch[q] fields lazily from LDS instead of holding 64B RasterQuad live in VGPRs.
        while (sbMask != 0u)
        {
            let sb = firstbitlow(sbMask);
            sbMask &= (sbMask - 1u);
            var sbWrote = false;
            let isTrivial = ((trivialMask >> sb) & 1u) != 0u;

            let lx = (sb & 3u) * 8u + (laneId & 7u);
            let ly = (sb >> 2u) * 4u + (laneId >> 3u);
            let px = tileOriginX + lx;
            let py = tileOriginY + ly;
            if (px < width && py < height)
            {
                let p = float3(float(px) + 0.5, float(py) + 0.5, 1.0);
                if (isTrivial || testFiveEdges(g_Batch[q], p))
                {
                    let revZ = clamp(dot(g_Batch[q].depthPlane, p), 0.0, 1.0);
                    let revZ24 = quantizeRevZ24(revZ);
                    let payloadHi8 = unpackRasterPayloadHi8(g_Batch[q]);
                    let depthHi = (revZ24 << 8u) | payloadHi8;
                    let localIdx = sb * 32u + laneId;
                    let curDepth = g_TileDepth[localIdx];
                    let payloadLo32 = g_Batch[q].primId;

                    if (revZ24 != 0u && (depthHi > curDepth || (depthHi == curDepth && payloadLo32 > g_TilePrim[localIdx])))
                    {
                        var passesAlpha = true;
                        if (TCutout.kSupportCutout && isCutoutPass)
                        {
                            passesAlpha = TCutout.testPixelCutoutAlpha(
                                uint2(payloadLo32, payloadHi8),
                                g_Batch[q].rasterFlags,
                                g_Batch[q].invH_row0,
                                g_Batch[q].invH_row1,
                                g_Batch[q].invH_row2,
                                p.xy,
                                uint2(px, py),
                                localMaskHits);
                        }

                        if (passesAlpha)
                        {
                            // Disjoint 2x2 checkerboard subblock ownership guarantees no pixel race.
                            g_TileDepth[localIdx] = depthHi;
                            g_TilePrim[localIdx] = payloadLo32;
                            if (kEnableDiagCounters != 0u)
                            {
                                localSharedAtomics++;
                            }
                            wroteAnyPixel = true;
                            sbWrote = true;
                        }
                    }
                }
            }
            if (isWave32)
            {
                if (WaveActiveAnyTrue(sbWrote))
                {
                    dirtySbMask |= (1u << sb);
                }
            }
            else if (sbWrote)
            {
                dirtySbMask |= (1u << sb);
            }
        }
    }
}

void rasterLarrabeeKernel<TCutout : IRasterCutoutPolicy>(uint3 wgid, uint gtid)
{
    let frame = uFrame;
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let maxWorkItemsPerBin = uint(max(frame.timingAndClip.w, 1.0));

    let work = TCutout.loadWorkItem(wgid.x, maxWorkItemsPerBin);
    let tileOriginX = unpackTileWorkItemTx(work) << kTileWShift;
    let tileOriginY = unpackTileWorkItemTy(work) << kTileHShift;
    let isSplit = isSplitTileWorkItem(work);

    if (gtid == 0u)
    {
        TCutout.initCutoutCounters();
        g_WgWroteInInterval = 0u;
        g_DirtySbMask = 0u;
        if (kEnableDiagCounters != 0u)
        {
            g_WgSharedAtomics = 0u;
            g_WgEarlyZPruned = 0u;
            g_WgSlotsTested = 0u;
            g_WgSlotsAccepted = 0u;
        }
    }

    // 1. Preload global visBuffer into uint32 SoA Subblock-Major shared memory (Spec 4.4).
    for (uint i = gtid; i < 1024u; i += 128u)
    {
        let sb = i >> 5u;
        let lane = i & 31u;
        let lx = (sb & 3u) * 8u + (lane & 7u);
        let ly = (sb >> 2u) * 4u + (lane >> 3u);
        let px = tileOriginX + lx;
        let py = tileOriginY + ly;
        let packedVis = (px < width && py < height)
            ? readVisPixelRW(uVisBuffer, uint2(px, py), width)
            : EMPTY_VIS_ENTRY;
        let slotIdx = sb * 32u + lane;
        g_TileDepth[slotIdx] = uint(packedVis >> 32ULL);
        g_TilePrim[slotIdx] = uint(packedVis & 0xFFFFFFFFULL);
    }
    GroupMemoryBarrierWithGroupSync();

    let warpId = gtid >> 5u;
    let laneId = gtid & 31u;
    let subblockId = laneId; // 32 subblocks (4x8 grid of 8x4 pixels)
    let warpSubblockMask = (0x05050505u << (warpId & 1u)) << ((warpId >> 1u) * 4u);

    updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);

    var localSharedAtomics = 0u;
    var localMaskHits = 0u;
    var localEarlyZPruned = 0u;
    var localSlotsTested = 0u;
    var localSlotsAccepted = 0u;
    var dirtySbMask = 0u;

    // 2. Subpass 0: Opaque quads (with Cutout index compaction & periodic Early-Z refresh).
    uint batchIdx = 0u;
    for (uint batchStart = 0u; batchStart < work.quadCount; batchStart += kRasterBatchSize)
    {
        let batchCount = min(kRasterBatchSize, work.quadCount - batchStart);

        if (gtid < batchCount)
        {
            let quadIdx = uTileQuadIndices[work.quadOffset + batchStart + gtid];
            g_Batch[gtid] = uRasterQuads[quadIdx];
            g_BatchMasks[gtid] = 0u;
            g_BatchTrivialMasks[gtid] = 0u;
            TCutout.recordCutoutQuad(g_Batch[gtid], quadIdx);
        }
        GroupMemoryBarrierWithGroupSync();

        classifyBatch(
            warpId, laneId, subblockId, tileOriginX, tileOriginY, batchCount, RENDER_LAYER_OPAQUE,
            localEarlyZPruned, localSlotsTested, localSlotsAccepted);
        GroupMemoryBarrierWithGroupSync();

        var wroteAnyPixel = false;
        rasterizeBatch<TCutout>(
            laneId, tileOriginX, tileOriginY, width, height, batchCount, warpSubblockMask,
            false, localSharedAtomics, localMaskHits, wroteAnyPixel, dirtySbMask);

        if (WaveActiveAnyTrue(wroteAnyPixel) && WaveIsFirstLane())
        {
            g_WgWroteInInterval = 1u;
        }
        GroupMemoryBarrierWithGroupSync();

        // Refresh g_SubblockMinDepth every 2 batches so small heavy-tile chunks don't run on stale depth.
        if ((batchIdx & 1u) == 1u && (batchStart + batchCount) < work.quadCount && g_WgWroteInInterval != 0u)
        {
            updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);
            if (gtid == 0u)
            {
                g_WgWroteInInterval = 0u;
            }
            GroupMemoryBarrierWithGroupSync();
        }
        batchIdx++;
    }

    // 3. Subpass 1: Cutout quads (compile-time stripped for OpaqueOnlyPolicy, skipped at runtime when g_CutoutCount == 0).
    if (TCutout.kSupportCutout && g_CutoutCount > 0u)
    {
        updateSubblockAndTileMinDepth(gtid, laneId, warpSubblockMask);

        let useCompacted = (g_CutoutOverflow == 0u);
        let subpassCount = useCompacted ? min(g_CutoutCount, kCutoutCompactCap) : work.quadCount;

        for (uint batchStart = 0u; batchStart < subpassCount; batchStart += kRasterBatchSize)
        {
            let batchCount = min(kRasterBatchSize, subpassCount - batchStart);

            if (gtid < batchCount)
            {
                let quadIdx = useCompacted
                    ? g_CutoutIndices[batchStart + gtid]
                    : uTileQuadIndices[work.quadOffset + batchStart + gtid];
                g_Batch[gtid] = uRasterQuads[quadIdx];
                g_BatchMasks[gtid] = 0u;
                g_BatchTrivialMasks[gtid] = 0u;
            }
            GroupMemoryBarrierWithGroupSync();

            classifyBatch(
                warpId, laneId, subblockId, tileOriginX, tileOriginY, batchCount, RENDER_LAYER_CUTOUT,
                localEarlyZPruned, localSlotsTested, localSlotsAccepted);
            GroupMemoryBarrierWithGroupSync();

            var unusedWrote = false;
            rasterizeBatch<TCutout>(
                laneId, tileOriginX, tileOriginY, width, height, batchCount, warpSubblockMask,
                true, localSharedAtomics, localMaskHits, unusedWrote, dirtySbMask);
            GroupMemoryBarrierWithGroupSync();
        }
    }

    // 4. Dual-mode writeout (Spec 4.4 & 5.3) — skip clean subblocks via dirtySbMask.
    if (ActiveSubgroupMath.isWave32())
    {
        if (laneId == 0u && dirtySbMask != 0u)
        {
            InterlockedOr(g_DirtySbMask, dirtySbMask);
        }
    }
    else if (dirtySbMask != 0u)
    {
        InterlockedOr(g_DirtySbMask, dirtySbMask);
    }
    GroupMemoryBarrierWithGroupSync();

    let dirtyMask = g_DirtySbMask;
    if (dirtyMask != 0u)
    {
        for (uint i = gtid; i < 1024u; i += 128u)
        {
            let sb = i >> 5u;
            if ((dirtyMask & (1u << sb)) == 0u)
            {
                continue;
            }
            let lane = i & 31u;
            let lx = (sb & 3u) * 8u + (lane & 7u);
            let ly = (sb >> 2u) * 4u + (lane >> 3u);
            let px = tileOriginX + lx;
            let py = tileOriginY + ly;
            if (px < width && py < height)
            {
                let coord = uint2(px, py);
                let slotIdx = sb * 32u + lane;
                let entry = (uint64_t(g_TileDepth[slotIdx]) << 32ULL) | uint64_t(g_TilePrim[slotIdx]);
                if (isSplit)
                {
                    writeVisMaxPrecheckedNoReturn(uVisBuffer, coord, width, entry);
                }
                else
                {
                    writeVisPixel(uVisBuffer, coord, width, entry);
                }
            }
        }
    }

    // 5. Wave-summed diagnostic flush (1 global atomic per WG, folded away when kEnableDiagCounters == 0u).
    if (kEnableDiagCounters != 0u)
    {
        let wAtomics = WaveActiveSum(localSharedAtomics);
        let wEarlyZ = WaveActiveSum(localEarlyZPruned);
        let wTested = WaveActiveSum(localSlotsTested);
        let wAccepted = WaveActiveSum(localSlotsAccepted);
        if (WaveIsFirstLane())
        {
            InterlockedAdd(g_WgSharedAtomics, wAtomics);
            InterlockedAdd(g_WgEarlyZPruned, wEarlyZ);
            InterlockedAdd(g_WgSlotsTested, wTested);
            InterlockedAdd(g_WgSlotsAccepted, wAccepted);
        }
        TCutout.flushCutoutMaskHits(localMaskHits);
        GroupMemoryBarrierWithGroupSync();
        if (gtid == 0u)
        {
            if (g_WgSharedAtomics > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_RASTER_SHARED_ATOMICS], g_WgSharedAtomics);
            }
            TCutout.flushGlobalCutoutMaskHits();
            if (g_WgEarlyZPruned > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_EARLYZ_PRUNED], g_WgEarlyZPruned);
            }
            if (g_WgSlotsTested > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_TESTED], g_WgSlotsTested);
            }
            if (g_WgSlotsAccepted > 0u)
            {
                InterlockedAdd(uDiagCounters[DIAG_SUBBLOCK_SLOTS_ACCEPTED], g_WgSlotsAccepted);
            }
        }
    }
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterLarrabeeMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    rasterLarrabeeKernel<OpaqueOnlyPolicy>(wgid, gtid);
}

[shader("compute")]
[numthreads(128, 1, 1)]
void rasterLarrabeeCutoutMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    rasterLarrabeeKernel<CutoutEnabledPolicy>(wgid, gtid);
}
