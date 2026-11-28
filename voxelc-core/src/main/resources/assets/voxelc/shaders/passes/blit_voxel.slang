module blit_voxel;

import common.config;
import common.v2_types;
import common.visibility;
import common.packing;
import common.light_sampling;
import common.quad_math;
import common.material_eval;
import common.shading_common;

// Pass 4a: Shaded blit for Stream 0 (8B greedy voxel quads) with zero bindless bindings,
// coalesced X-row LightGrid sampling, D4 variants, biome tint, smooth AO, and fog (Spec 3.4 & 4.4).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(3, 0)]] StructuredBuffer<QuadData> uQuads;
[[vk::binding(4, 0)]] StructuredBuffer<MaterialEntry> uMaterials;
[[vk::binding(5, 0)]] StructuredBuffer<uint> uBiomePalettes;
[[vk::binding(6, 0)]] StructuredBuffer<uint64_t> uVisBuffer;
[[vk::binding(7, 0)]] StructuredBuffer<uint> uLightGridWords;
[[vk::binding(8, 0)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(9, 0)]] StructuredBuffer<MaterialVariant> uMaterialVariants;
[[vk::binding(10, 0)]] Sampler2D<float4> uBlockAtlas;
[[vk::binding(11, 0)]] Sampler2D<float4> uLightmap;
[[vk::binding(12, 0)]] RWTexture2D<float4> uOutColor;
[[vk::binding(13, 0)]] RWTexture2D<float> uOutDepth;

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void blitVoxelMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    if (tid.x >= width || tid.y >= height)
    {
        return;
    }

    let tileIdx = (tid.y >> kTileHShift) * frame.viewportAndTiles.z + (tid.x >> kTileWShift);
    if (uTileTotalCounts[tileIdx] == 0u)
    {
        uOutColor[tid.xy] = float4(0.0, 0.0, 0.0, 0.0);
        uOutDepth[tid.xy] = 0.0;
        return;
    }

    let packed = uVisBuffer[tid.y * width + tid.x];
    if (isSkyVis(packed))
    {
        uOutColor[tid.xy] = float4(0.0, 0.0, 0.0, 0.0);
        uOutDepth[tid.xy] = 0.0;
        return;
    }

    let primId = unpackVisPrimId(packed);
    if (unpackPrimStreamType(primId) != PRIM_STREAM_STATIC_VOXEL)
    {
        return;
    }

    let revZ = unpackVisRevZ(packed);
    let slot = unpackPrimOwnerSlot(primId);
    let localIdx = unpackPrimLocalIndex(primId);
    let meta = uSectionMetas[slot];
    let q = uQuads[meta.voxelQuadOffset + localIdx];
    let shading = uShading[0];

    let dir = unpackQuadDir(q);
    let pos = float3(unpackQuadPos(q));
    let size = float2(unpackQuadSize(q));
    let basis = buildPlaneBasis(dir);
    let secDelta = meta.sectionCoord - frame.camSectionAndSlots.xyz;
    let secOrigin = float3(secDelta) * 16.0 - frame.camFracAndMaxDist.xyz;
    let quadOrigin = secOrigin + pos + basis.originOffset;

    let edgeU = basis.tU * size.x;
    let edgeV = basis.tV * size.y;

    float3 invH0;
    float3 invH1;
    float3 invH2;
    computeInvScreenHomography(
        quadOrigin, edgeU, edgeV, frame.camRelViewProj, float2(float(width), float(height)),
        invH0, invH1, invH2);

    float2 duvDx;
    float2 duvDy;
    let quadUv = solveScreenToPlaneUv(
        invH0, invH1, invH2, float2(float(tid.x) + 0.5, float(tid.y) + 0.5), duvDx, duvDy);

    let tiledUv = clamp(quadUv, float2(0.0, 0.0), float2(1.0, 1.0)) * size;
    let voxelCell = floor(tiledUv);
    let localFrac = frac(tiledUv);
    let st = basis.stOffset + basis.stSign * localFrac;
    let dstDx = basis.stSign * (duvDx * size);
    let dstDy = basis.stSign * (duvDy * size);

    let localVoxel = int3(pos + basis.tU * voxelCell.x + basis.tV * voxelCell.y);
    let worldVoxel = meta.sectionCoord * 16 + localVoxel;

    let mat = uMaterials[unpackQuadMaterialId(q)];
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

    var albedo = uBlockAtlas.SampleGrad(atlasUv, atlasDx, atlasDy).rgb;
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
            let ovSample = uBlockAtlas.SampleGrad(ovVar.uvMin + d4Uv * ovSpan, d4Dx * ovSpan, d4Dy * ovSpan);
            albedo = lerp(albedo, ovSample.rgb * tint, ovSample.a);
        }
        else
        {
            albedo *= tint;
        }
    }

    // 3x3 Uniform Quadratic B-Spline AO & Light (C1-continuous across every voxel edge:
    // zero block seams, zero multi-block stepping, zero 4-pointed stars, and exact corner AO).
    let selfEmit = sampleLightGrid(uLightGridWords, meta.lightGridSlot, localVoxel).x;
    let isLightEmitter = isMaterialEmissive(mat) || selfEmit > 0.0;
    let aoCorners = unpackCornerAo(unpackQuadCornerAoBits(q));
    let aoFloor = isQuadCenterOccluded(q) ? 0.20 : 0.40;
    var litAoColor = float3(1.0, 1.0, 1.0);

    if (isMaterialEmissive(mat))
    {
        litAoColor = uLightmap.SampleLevel(lightCoordsToLightmapUv(float2(15.0, 15.0)), 0.0).rgb;
    }
    else
    {
        let iU = int3(basis.tU);
        let iV = int3(basis.tV);
        let pCenter = localVoxel + faceNormalIvec(dir);
        var cL = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter);
        if (isQuadCenterOccluded(q) && cL.x <= 0.0 && cL.y <= 0.0 && dir != 2u && dir != 3u)
        {
            cL = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter + int3(0, 1, 0));
        }
        let nU0 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter - iU);
        let nU1 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter + iU);
        let nV0 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter - iV);
        let nV1 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter + iV);
        let n00 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter - iU - iV);
        let n10 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter + iU - iV);
        let n11 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter + iU + iV);
        let n01 = sampleLightGrid(uLightGridWords, meta.lightGridSlot, pCenter - iU + iV);

        // By MC Manhattan light attenuation (<=1 per air step), when max(cL) > 2,
        // a (0, 0) cell in the 3x3 face neighborhood is guaranteed to be a solid occluder.
        if (cL.x > 2.0 || cL.y > 2.0)
        {
            let bU0 = (nU0.x <= 0.0 && nU0.y <= 0.0);
            let bU1 = (nU1.x <= 0.0 && nU1.y <= 0.0);
            let bV0 = (nV0.x <= 0.0 && nV0.y <= 0.0);
            let bV1 = (nV1.x <= 0.0 && nV1.y <= 0.0);
            let b00 = (bU0 && bV0) || (n00.x <= 0.0 && n00.y <= 0.0);
            let b10 = (bU1 && bV0) || (n10.x <= 0.0 && n10.y <= 0.0);
            let b11 = (bU1 && bV1) || (n11.x <= 0.0 && n11.y <= 0.0);
            let b01 = (bU0 && bV1) || (n01.x <= 0.0 && n01.y <= 0.0);

            let smoothLightCoord = evalBSpline3x3SeamlessLight(
                cL, nU0, nU1, nV0, nV1, n00, n10, n11, n01, selfEmit, localFrac);
            let smoothLight = uLightmap.SampleLevel(lightCoordsToLightmapUv(smoothLightCoord), 0.0).rgb;

            let vC = isQuadCenterOccluded(q) ? 0.20 : 1.00;
            let smoothAo = isLightEmitter ? 1.0 : evalBSpline3x3Float(
                b00 ? 0.20 : 1.00, bV0 ? 0.20 : 1.00, b10 ? 0.20 : 1.00,
                bU0 ? 0.20 : 1.00, vC,                bU1 ? 0.20 : 1.00,
                b01 ? 0.20 : 1.00, bV1 ? 0.20 : 1.00, b11 ? 0.20 : 1.00,
                localFrac);
            litAoColor = smoothLight * smoothAo;
        }
        else
        {
            var l00 = smoothBlendCorner(cL, nU0, nV0, n00);
            var l10 = smoothBlendCorner(cL, nU1, nV0, n10);
            var l11 = smoothBlendCorner(cL, nU1, nV1, n11);
            var l01 = smoothBlendCorner(cL, nU0, nV1, n01);
            l00.x = max(l00.x, selfEmit);
            l10.x = max(l10.x, selfEmit);
            l11.x = max(l11.x, selfEmit);
            l01.x = max(l01.x, selfEmit);

            let aoS00 = isLightEmitter ? 1.0 : clamp(aoFloor + 0.20 * aoCorners.x, aoFloor, 1.0);
            let aoS10 = isLightEmitter ? 1.0 : clamp(aoFloor + 0.20 * aoCorners.y, aoFloor, 1.0);
            let aoS11 = isLightEmitter ? 1.0 : clamp(aoFloor + 0.20 * aoCorners.z, aoFloor, 1.0);
            let aoS01 = isLightEmitter ? 1.0 : clamp(aoFloor + 0.20 * aoCorners.w, aoFloor, 1.0);

            let vLit00 = uLightmap.SampleLevel(lightCoordsToLightmapUv(l00), 0.0).rgb * aoS00;
            let vLit10 = uLightmap.SampleLevel(lightCoordsToLightmapUv(l10), 0.0).rgb * aoS10;
            let vLit11 = uLightmap.SampleLevel(lightCoordsToLightmapUv(l11), 0.0).rgb * aoS11;
            let vLit01 = uLightmap.SampleLevel(lightCoordsToLightmapUv(l01), 0.0).rgb * aoS01;
            litAoColor = evalQuadBilinearFloat3(vLit00, vLit10, vLit11, vLit01, localFrac);
        }
    }
    let dirShade = directionalShade(dir, shading);
    var shaded = albedo * litAoColor * dirShade;

    let camRelPos = quadOrigin + edgeU * quadUv.x + edgeV * quadUv.y;
    shaded = applyVanillaFog(shaded, camRelPos, shading);

    uOutColor[tid.xy] = float4(shaded, 1.0);
    uOutDepth[tid.xy] = revZ;
}
