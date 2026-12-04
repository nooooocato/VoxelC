module blit_voxel;

import common.config;
import common.v2_types;
import common.visibility;
import common.packing;
import common.light_sampling;
import common.quad_math;
import common.material_eval;
import common.shading_common;

// Pass 4a: Shaded blit for Stream 0 (8B greedy voxel quads) with Dual-Tier bindless set=1,
// coalesced streaming row-by-row 3x3 LightGrid sampling, D4 variants, biome tint, smooth AO, and fog.

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(3, 0)]] StructuredBuffer<QuadData> uQuads;
[[vk::binding(4, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(5, 0)]] StructuredBuffer<uint> uBiomePalettes;
[[vk::binding(6, 0)]] VisBufferRO uVisBuffer;
[[vk::binding(7, 0)]] StructuredBuffer<uint> uLightGridWords;
[[vk::binding(8, 0)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(9, 0)]] StructuredBuffer<MaterialVariant> uMaterialVariants;
[[vk::binding(10, 0)]] StructuredBuffer<DynamicAnimFrame> uDynamicAnimFrames;
[[vk::binding(11, 0)]] Sampler2D<float4> uBlockAtlas;
[[vk::binding(12, 0)]] Sampler2D<float4> uLightmap;
[[vk::binding(13, 0)]] RWTexture2D<float4> uOutColor;
[[vk::binding(14, 0)]] RWTexture2D<float> uOutDepth;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];
[[vk::binding(1, 1)]] Sampler2DArray<float4> g_ColorArrays[];

void loadVoxelQuadAndInvH(
    uint primId,
    uint slot,
    FrameUniforms frame,
    float2 viewportSize,
    out int3 sectionCoord,
    out uint lightGridSlot,
    out QuadData q,
    out float3 quadOrigin,
    out float3 edgeU,
    out float3 edgeV,
    out float3 invH0,
    out float3 invH1,
    out float3 invH2)
{
    let localIdx = unpackPrimLocalIndex(primId);
    let meta = uSectionMetas[slot];
    sectionCoord = meta.sectionCoord;
    lightGridSlot = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : meta.lightGridSlot;
    q = uQuads[meta.voxelQuadOffset + localIdx];
    let basis = buildPlaneBasis(unpackQuadDir(q));
    let secOrigin = float3(sectionCoord - frame.camSectionAndSlots.xyz) * 16.0 - frame.camFracAndMaxDist.xyz;
    quadOrigin = secOrigin + float3(unpackQuadPos(q)) + basis.originOffset;
    let size = float2(unpackQuadSize(q));
    edgeU = basis.tU * size.x;
    edgeV = basis.tV * size.y;
    computeInvScreenHomography(
        quadOrigin, edgeU, edgeV, frame.camRelViewProj, viewportSize,
        invH0, invH1, invH2);
}

void sampleLightGridRow3Coalesced(
    uint lightGridSlot,
    int3 rowCenter,
    int3 iU,
    bool waveUniformVoxel,
    out float2 r0,
    out float2 r1,
    out float2 r2)
{
    if (!waveUniformVoxel || WaveIsFirstLane())
    {
        if (iU.x == 1)
        {
            float2 row[3];
            sampleLightGridRow3X(uLightGridWords, lightGridSlot, rowCenter.x, rowCenter.y, rowCenter.z, row);
            r0 = row[0];
            r1 = row[1];
            r2 = row[2];
        }
        else
        {
            r0 = sampleLightGrid(uLightGridWords, lightGridSlot, rowCenter - iU);
            r1 = sampleLightGrid(uLightGridWords, lightGridSlot, rowCenter);
            r2 = sampleLightGrid(uLightGridWords, lightGridSlot, rowCenter + iU);
        }
    }
    if (waveUniformVoxel)
    {
        r0 = WaveReadLaneFirst(r0);
        r1 = WaveReadLaneFirst(r1);
        r2 = WaveReadLaneFirst(r2);
    }
}

float2 sampleLightGrid3x3(
    uint lightGridSlot,
    int3 pCenter,
    int3 iU,
    int3 iV,
    bool waveUniformVoxel,
    float2 cL,
    float2 nU0,
    float2 nU1,
    float selfEmit,
    float2 localFrac)
{
    let emitFloor = float2(selfEmit, 0.0);
    let isDark = (cL.x <= 2.0 && cL.y <= 2.0);
    let wx = quadBSplineWeights(localFrac.x);
    let wy = quadBSplineWeights(localFrac.y);

    let lC = max(cL, emitFloor);
    let bU0 = !isDark && (nU0.x <= 0.0 && nU0.y <= 0.0);
    let bU1 = !isDark && (nU1.x <= 0.0 && nU1.y <= 0.0);
    let lU0 = max(isDark ? nU0 : fixZeroLightNeighbor(cL, nU0), emitFloor);
    let lU1 = max(isDark ? nU1 : fixZeroLightNeighbor(cL, nU1), emitFloor);

    var accum = (lU0 * wx.x + lC * wx.y + lU1 * wx.z) * wy.y;

    float2 r0;
    float2 r1;
    float2 r2;
    sampleLightGridRow3Coalesced(lightGridSlot, pCenter - iV, iU, waveUniformVoxel, r0, r1, r2);
    accum += evalBSpline3x3RowAccum(
        r0, r1, r2, cL, lC, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.x);

    sampleLightGridRow3Coalesced(lightGridSlot, pCenter + iV, iU, waveUniformVoxel, r0, r1, r2);
    accum += evalBSpline3x3RowAccum(
        r0, r1, r2, cL, lC, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.z);

    return accum;
}

groupshared uint g_TileTotal;

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void blitVoxelMain(uint3 tid : SV_DispatchThreadID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let tileIdx = (min(tid.y, max(height, 1u) - 1u) >> kTileHShift) * frame.viewportAndTiles.z
        + (min(tid.x, max(width, 1u) - 1u) >> kTileWShift);
    if (gtid == 0u)
    {
        g_TileTotal = uTileTotalCounts[tileIdx];
    }
    GroupMemoryBarrierWithGroupSync();

    if (tid.x >= width || tid.y >= height)
    {
        return;
    }

    if ((g_TileTotal & 0x7FFFFFFFu) == 0u)
    {
        return;
    }

    let packed = readVisPixel(uVisBuffer, tid.xy, width);
    if (isSkyVis(packed))
    {
        return;
    }

    let primId = unpackVisPrimId(packed);
    if (unpackPrimStreamType(primId) != PRIM_STREAM_STATIC_VOXEL)
    {
        return;
    }

    let revZ = unpackVisRevZ(packed);
    let slot = unpackPrimOwnerSlot(primId);

    int3 sectionCoord;
    uint lightGridSlot;
    QuadData q;
    float3 quadOrigin;
    float3 edgeU;
    float3 edgeV;
    float3 invH0;
    float3 invH1;
    float3 invH2;
    let viewportSize = float2(float(width), float(height));

    let waveUniformPrim = WaveActiveAllEqual(primId);
    if (!waveUniformPrim || WaveIsFirstLane())
    {
        loadVoxelQuadAndInvH(
            primId, slot, frame, viewportSize,
            sectionCoord, lightGridSlot, q, quadOrigin, edgeU, edgeV, invH0, invH1, invH2);
    }
    if (waveUniformPrim)
    {
        sectionCoord = WaveReadLaneFirst(sectionCoord);
        lightGridSlot = WaveReadLaneFirst(lightGridSlot);
        q.word0 = WaveReadLaneFirst(q.word0);
        q.word1 = WaveReadLaneFirst(q.word1);
        quadOrigin = WaveReadLaneFirst(quadOrigin);
        edgeU = WaveReadLaneFirst(edgeU);
        edgeV = WaveReadLaneFirst(edgeV);
        invH0 = WaveReadLaneFirst(invH0);
        invH1 = WaveReadLaneFirst(invH1);
        invH2 = WaveReadLaneFirst(invH2);
    }

    let dir = unpackQuadDir(q);
    let pos = float3(unpackQuadPos(q));
    let size = float2(unpackQuadSize(q));
    let basis = buildPlaneBasis(dir);

    float2 duvDx;
    float2 duvDy;
    let quadUv = solveScreenToPlaneUv(
        invH0, invH1, invH2, float2(float(tid.x) + 0.5, float(tid.y) + 0.5), duvDx, duvDy);

    // Resolve camRelPos immediately so quadOrigin, edgeU, and edgeV (9 VGPRs) die before LightGrid sampling.
    let camRelPos = quadOrigin + edgeU * quadUv.x + edgeV * quadUv.y;

    let tiledUv = clamp(quadUv, float2(0.0, 0.0), float2(1.0, 1.0)) * size;
    let voxelCell = floor(tiledUv);
    let localFrac = frac(tiledUv);
    let st = basis.stOffset + basis.stSign * localFrac;
    let dstDx = basis.stSign * (duvDx * size);
    let dstDy = basis.stSign * (duvDy * size);

    let localVoxel = int3(pos + basis.tU * voxelCell.x + basis.tV * voxelCell.y);
    let worldVoxel = sectionCoord * 16 + localVoxel;

    let mat = uMaterials[unpackQuadMaterialId(q)];
    let isMatEmissive = isMaterialEmissive(mat);
    let varIdx = selectVariantIndex(mat.variantOffset, mat.variantCount, worldVoxel);
    let variant = uMaterialVariants[varIdx];

    float2 d4Uv;
    float2 d4Dx;
    float2 d4Dy;
    applyD4UvAndDerivs(st, dstDx, dstDy, variant.uvTransform, d4Uv, d4Dx, d4Dy);

    let uvSpan = variant.uvMax - variant.uvMin;
    let atlasUv = variant.uvMin + d4Uv * uvSpan;
    let atlasDx = d4Dx * uvSpan;
    let atlasDy = d4Dy * uvSpan;

    let matAnimSlot = getMaterialAnimSlot(mat);
    var albedo = sampleTieredColorGrad(
        variant.colorTexHandle, matAnimSlot, uDynamicAnimFrames,
        uBlockAtlas, g_Textures, g_ColorArrays,
        d4Uv, d4Dx, d4Dy, atlasUv, atlasDx, atlasDy).rgb;
    if (frame.binAndDebug.y == DEBUG_MODE_WHITE_AO)
    {
        albedo = float3(1.0, 1.0, 1.0);
    }
    else if (unpackQuadFlags(q) != 0u)
    {
        let biomePacked = uBiomePalettes[slot * 256u + unpackQuadBiomeIdx(q)];
        let tint = unpackArgb8(biomePacked).rgb;
        if (mat.tintType == TINT_GRASS_SIDE && mat.overlayMatId != 0u)
        {
            let ovMat = uMaterials[mat.overlayMatId];
            let ovVar = uMaterialVariants[ovMat.variantOffset];
            let ovSpan = ovVar.uvMax - ovVar.uvMin;
            let ovSample = sampleTieredColorGrad(
                ovVar.colorTexHandle, getMaterialAnimSlot(ovMat), uDynamicAnimFrames,
                uBlockAtlas, g_Textures, g_ColorArrays,
                d4Uv, d4Dx, d4Dy,
                ovVar.uvMin + d4Uv * ovSpan, d4Dx * ovSpan, d4Dy * ovSpan);
            albedo = lerp(albedo, ovSample.rgb * tint, ovSample.a);
        }
        else
        {
            albedo *= tint;
        }
    }

    // 3x3 Uniform Quadratic B-Spline AO & Light (C1-continuous across every voxel edge).
    // FR-3.2: Coalesce LightGrid SSBO reads across lanes sharing (primId, localVoxel).
    let isUniformLight = isUniformLightState(lightGridSlot);
    let selfEmit = float(getMaterialLightEmission(mat));
    var smoothLightCoord = float2(0.0, 0.0);
    if (isUniformLight)
    {
        smoothLightCoord = max(unpackUniformLightCoords(lightGridSlot), float2(selfEmit, 0.0));
    }
    else
    {
        let packedLocalVoxel = uint((localVoxel.x & 15) | ((localVoxel.y & 15) << 4) | ((localVoxel.z & 15) << 8));
        let waveUniformVoxel = waveUniformPrim && WaveActiveAllEqual(packedLocalVoxel);
        if (!isMatEmissive)
        {
            let iU = int3(basis.tU);
            let iV = int3(basis.tV);
            let pCenter = localVoxel + faceNormalIvec(dir);
            let centerOccluded = isQuadCenterOccluded(q);

            var nU0 = float2(0.0, 0.0);
            var cL = float2(0.0, 0.0);
            var nU1 = float2(0.0, 0.0);
            if (!waveUniformVoxel || WaveIsFirstLane())
            {
                if (iU.x == 1)
                {
                    float2 rowC[3];
                    sampleLightGridRow3X(uLightGridWords, lightGridSlot, pCenter.x, pCenter.y, pCenter.z, rowC);
                    nU0 = rowC[0];
                    cL = rowC[1];
                    nU1 = rowC[2];
                }
                else
                {
                    nU0 = sampleLightGrid(uLightGridWords, lightGridSlot, pCenter - iU);
                    cL = sampleLightGrid(uLightGridWords, lightGridSlot, pCenter);
                    nU1 = sampleLightGrid(uLightGridWords, lightGridSlot, pCenter + iU);
                }
                if (centerOccluded && cL.x <= 0.0 && cL.y <= 0.0 && dir != 2u && dir != 3u)
                {
                    cL = sampleLightGrid(uLightGridWords, lightGridSlot, pCenter + int3(0, 1, 0));
                }
            }
            if (waveUniformVoxel)
            {
                cL = WaveReadLaneFirst(cL);
                nU0 = WaveReadLaneFirst(nU0);
                nU1 = WaveReadLaneFirst(nU1);
            }

            smoothLightCoord = sampleLightGrid3x3(
                lightGridSlot, pCenter, iU, iV, waveUniformVoxel, cL, nU0, nU1, selfEmit, localFrac);
        }
    }

    let isLightEmitter = isMatEmissive || selfEmit > 0.0;
    let centerOccluded = isQuadCenterOccluded(q);
    let aoFloor = centerOccluded ? 0.20 : 0.40;
    var litAoColor = float3(1.0, 1.0, 1.0);

    if (isMatEmissive)
    {
        litAoColor = uLightmap.SampleLevel(lightCoordsToLightmapUv(float2(15.0, 15.0)), 0.0).rgb;
    }
    else
    {
        let smoothLight = uLightmap.SampleLevel(lightCoordsToLightmapUv(smoothLightCoord), 0.0).rgb;

        var smoothAo = 1.0;
        if (!isLightEmitter)
        {
            let aoCorners = unpackCornerAo(unpackQuadCornerAoBits(q));
            let aoS00 = clamp(aoFloor + 0.20 * aoCorners.x, aoFloor, 1.0);
            let aoS10 = clamp(aoFloor + 0.20 * aoCorners.y, aoFloor, 1.0);
            let aoS11 = clamp(aoFloor + 0.20 * aoCorners.z, aoFloor, 1.0);
            let aoS01 = clamp(aoFloor + 0.20 * aoCorners.w, aoFloor, 1.0);
            smoothAo = evalSmoothAo4(aoS00, aoS10, aoS11, aoS01, localFrac);
        }
        litAoColor = smoothLight * smoothAo;
    }

    let shading = uShading[0];
    let dirShade = directionalShade(dir, shading);
    var shaded = albedo * litAoColor * dirShade;
    shaded = applyVanillaFog(shaded, camRelPos, shading);

    uOutColor[tid.xy] = float4(shaded, 1.0);
    uOutDepth[tid.xy] = revZ;
}
