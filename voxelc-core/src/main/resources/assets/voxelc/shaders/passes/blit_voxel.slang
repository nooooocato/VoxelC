module blit_voxel;

import common.config;
import common.v2_types;
import common.visibility;
import common.packing;
import common.light_sampling;
import common.quad_math;
import common.material_eval;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 4a: Shaded blit for Stream 0 (8B greedy voxel quads) with Dual-Tier bindless set=2,
// coalesced streaming row-by-row 3x3 LightGrid sampling, D4 variants, biome tint, smooth AO, and fog.

[[vk::binding(0, 1)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 1)]] StructuredBuffer<TileMeta> uTileMeta;
[[vk::binding(2, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(3, 1)]] RWTexture2D<float> uOutDepth;

void loadVoxelQuadAndInvH(
    uint payloadLo32,
    uint slot,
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
    let localIdx = unpackPayloadLocalIndex(payloadLo32);
    let meta = uSectionMetas[slot];
    sectionCoord = meta.sectionCoord;
    lightGridSlot = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : meta.lightGridSlot;
    q = uQuads[meta.voxelQuadOffset + localIdx];
    let basis = buildPlaneBasis(unpackQuadDir(q));
    let secOrigin = float3(sectionCoord - uFrame.camSectionAndSlots.xyz) * 16.0 - uFrame.camFracAndMaxDist.xyz;
    quadOrigin = secOrigin + float3(unpackQuadPos(q)) + basis.originOffset;
    let size = float2(unpackQuadSize(q));
    edgeU = basis.tU * size.x;
    edgeV = basis.tV * size.y;
    computeInvScreenHomography(
        quadOrigin, edgeU, edgeV, uFrame.camRelViewProj, viewportSize,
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

[shader("compute")]
[numthreads(64, 1, 1)]
void blitVoxelMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame;
    let viewportAndTiles = frame.viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;

    let tileMeta = uTileMeta[wgid.x];
    let tile8x8 = unpackTileMetaCoord8x8(tileMeta);
    let pixelCoord = (tile8x8 << 3u) + swizzleQuad8x4(gtid);
    if (pixelCoord.x >= width || pixelCoord.y >= height)
    {
        return;
    }

    let uniformVoxelTile = isTileMetaUniformVoxel(tileMeta);
    uint payloadLo32;
    uint payloadHi8;
    float revZ = 0.0;
    if (uniformVoxelTile)
    {
        // UNIFORM_VOXEL_PRIM bypass: skip uVisBuffer LDG.E.64 read completely.
        payloadLo32 = tileMeta.uniformPayloadLo32;
        payloadHi8 = unpackTileMetaPayloadHi8(tileMeta);
    }
    else
    {
        let packed = readVisPixel(uVisBuffer, pixelCoord, width);
        if (isSkyVis(packed))
        {
            return;
        }
        payloadLo32 = unpackVisPayloadLo32(packed);
        payloadHi8 = unpackVisPayloadHi8(packed);
        if (unpackPayloadStreamType(payloadHi8) != PRIM_STREAM_STATIC_VOXEL)
        {
            return;
        }
        revZ = unpackVisRevZ(packed);
        if ((frame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
            && revZ < uOutDepth[pixelCoord])
        {
            return;
        }
    }
    let slot = unpackPayloadOwnerSlot(payloadLo32, payloadHi8);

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

    let waveUniformPrim = uniformVoxelTile
        || (WaveActiveAllEqual(payloadLo32) && WaveActiveAllEqual(payloadHi8));
    if (!waveUniformPrim || WaveIsFirstLane())
    {
        loadVoxelQuadAndInvH(
            payloadLo32, slot, viewportSize,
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
        invH0, invH1, invH2, float2(float(pixelCoord.x) + 0.5, float(pixelCoord.y) + 0.5), duvDx, duvDy);

    // Resolve camRelPos immediately so quadOrigin, edgeU, and edgeV (9 VGPRs) die before LightGrid sampling.
    let camRelPos = quadOrigin + edgeU * quadUv.x + edgeV * quadUv.y;
    if (uniformVoxelTile)
    {
        let clipHit = mul(frame.camRelViewProj, float4(camRelPos, 1.0));
        revZ = clamp(clipHit.z / max(clipHit.w, 1e-6), 0.0, 1.0);
        if ((frame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
            && revZ < uOutDepth[pixelCoord])
        {
            return;
        }
    }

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
        d4Uv, d4Dx, d4Dy, atlasUv, atlasDx, atlasDy, true).rgb;
    if (uFrame.binAndDebug.y == DEBUG_MODE_WHITE_AO)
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
            let ovSample = sampleTieredColorStaticGrad(
                ovVar.colorTexHandle, uBlockAtlas, g_Textures, g_ColorArrays,
                d4Uv, d4Dx, d4Dy,
                ovVar.uvMin + d4Uv * ovSpan, d4Dx * ovSpan, d4Dy * ovSpan, true);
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

    let shading = uShading;
    let dirShade = directionalShade(dir, shading);
    var shaded = albedo * litAoColor * dirShade;
    shaded = applyVanillaFog(shaded, camRelPos, shading);

    uOutColor[pixelCoord] = float4(shaded, 1.0);
    uOutDepth[pixelCoord] = revZ;
}
