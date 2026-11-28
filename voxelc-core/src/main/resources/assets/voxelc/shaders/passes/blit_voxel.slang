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

    // Bit 0 of binAndDebug.z enables 50/50 split-screen compare (left = Vanilla, right = VoxelC).
    if ((frame.binAndDebug.z & 1u) != 0u)
    {
        let splitX = width >> 1u;
        if (tid.x < splitX)
        {
            uOutColor[tid.xy] = float4(0.0, 0.0, 0.0, 0.0);
            uOutDepth[tid.xy] = 0.0;
            return;
        }
        if (tid.x == splitX)
        {
            uOutColor[tid.xy] = float4(0.95, 0.90, 0.25, 1.0);
            uOutDepth[tid.xy] = 1.0;
            return;
        }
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

    // Smooth 3x3 LightGrid bilinear interpolation across the exposed face (matching vanilla smooth lighting).
    let selfEmit = sampleLightGrid(uLightGridWords, meta.lightGridSlot, localVoxel).x;
    let isLightEmitter = isMaterialEmissive(mat) || selfEmit > 0.0;
    float2 lightCoords;
    if (isMaterialEmissive(mat))
    {
        lightCoords = float2(15.0, 15.0);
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

        let l00 = smoothBlendCorner(cL, nU0, nV0, n00);
        let l10 = smoothBlendCorner(cL, nU1, nV0, n10);
        let l11 = smoothBlendCorner(cL, nU1, nV1, n11);
        let l01 = smoothBlendCorner(cL, nU0, nV1, n01);
        let diagFlipped = (basis.stSign.x * basis.stSign.y) < 0.0;
        let triT = diagFlipped ? float2(localFrac.x, 1.0 - localFrac.y) : localFrac;
        lightCoords = diagFlipped
            ? evalQuadTriFloat2(l01, l11, l10, l00, triT)
            : evalQuadTriFloat2(l00, l10, l11, l01, triT);
        lightCoords.x = max(lightCoords.x, selfEmit);
    }
    let lmUv = lightCoordsToLightmapUv(lightCoords);
    let lightColor = uLightmap.SampleLevel(lmUv, 0.0).rgb;

    let aoCorners = unpackCornerAo(unpackQuadCornerAoBits(q));
    let aoDiagFlipped = (basis.stSign.x * basis.stSign.y) < 0.0;
    let aoTriT = aoDiagFlipped ? float2(localFrac.x, 1.0 - localFrac.y) : localFrac;
    let aoVal = aoDiagFlipped
        ? evalQuadTriFloat(aoCorners.w, aoCorners.z, aoCorners.y, aoCorners.x, aoTriT)
        : evalQuadTriFloat(aoCorners.x, aoCorners.y, aoCorners.z, aoCorners.w, aoTriT);
    let aoFloor = isQuadCenterOccluded(q) ? 0.20 : 0.40;
    // Matches vanilla: blocks with getLightEmission() > 0 disable Ambient Occlusion.
    let aoShade = isLightEmitter ? 1.0 : clamp(aoFloor + 0.20 * aoVal, aoFloor, 1.0);
    let dirShade = directionalShade(dir, shading);
    var shaded = albedo * lightColor * aoShade * dirShade;

    let camRelPos = quadOrigin + edgeU * quadUv.x + edgeV * quadUv.y;
    shaded = applyVanillaFog(shaded, camRelPos, shading);

    uOutColor[tid.xy] = float4(shaded, 1.0);
    uOutDepth[tid.xy] = revZ;
}
