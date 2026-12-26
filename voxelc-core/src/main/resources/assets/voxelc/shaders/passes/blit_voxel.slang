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

void loadVoxelQuad(
    uint payloadLo32,
    uint slot,
    out int3 sectionCoord,
    out uint lightAndFadeWord,
    out uint biomeAndLodWord,
    out QuadData q,
    out float3 quadOrigin,
    out float2 sizeMeters)
{
    let localIdx = unpackPayloadLocalIndex(payloadLo32);
    let meta = uSectionMetas[slot];
    sectionCoord = meta.sectionCoord;
    let sectionLod = getSectionLod(meta);
    let isMacro = sectionLod != 0u;
    let cellShift = sectionHasFine1mCells(meta) ? 0u : sectionLod;
    let biomePaletteSlot = getSectionBiomePaletteSlot(meta);
    biomeAndLodWord = biomePaletteSlot | (cellShift << 24u) | (isMacro ? (1u << 27u) : 0u);

    let rawLightState = (sectionHasUniformLight(meta) || meta.lightGridSlot == 0xFFFFFFFFu)
        ? encodeUniformLightState(meta)
        : (meta.lightGridSlot & 0x3FFFFFu);
    lightAndFadeWord = rawLightState;

    q = uQuads[meta.voxelQuadOffset + localIdx];
    let dir = unpackQuadDir(q);
    let basis = buildPlaneBasis(dir);
    let secOrigin = float3(sectionCoord - uFrame.camSectionAndSlots.xyz) * 16.0 - uFrame.camFracAndMaxDist.xyz;
    let lodScale = float(1u << cellShift);
    let dropMeters = isMacro ? evalQuadTopDropMeters(q, lodScale) : 0.0;
    let floorSkirtMeters = isMacro ? evalQuadFloorSkirtMeters(q, dir, 1u, lodScale) : 0.0;
    quadOrigin = secOrigin + (float3(unpackQuadPos(q)) + basis.originOffset) * lodScale;
    quadOrigin.y -= select(dir == 2u, dropMeters, floorSkirtMeters);
    let size = float2(unpackQuadSize(q));
    sizeMeters = float2(
        size.x * lodScale,
        select((dir != 2u) & (dir != 3u), max(0.125, size.y * lodScale + floorSkirtMeters - dropMeters), size.y * lodScale));
}

void sampleLightGridRow3Coalesced(
    uint baseSectionWord,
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
            sampleLightGridRow3XAtBase(uLightGridWords, baseSectionWord, rowCenter.x, rowCenter.y, rowCenter.z, row);
            r0 = row[0];
            r1 = row[1];
            r2 = row[2];
        }
        else
        {
            r0 = sampleLightGridAtBase(uLightGridWords, baseSectionWord, rowCenter - iU);
            r1 = sampleLightGridAtBase(uLightGridWords, baseSectionWord, rowCenter);
            r2 = sampleLightGridAtBase(uLightGridWords, baseSectionWord, rowCenter + iU);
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
    uint baseSectionWord,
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
    sampleLightGridRow3Coalesced(baseSectionWord, pCenter - iV, iU, waveUniformVoxel, r0, r1, r2);
    accum += evalBSpline3x3RowAccum(
        r0, r1, r2, cL, lC, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.x);

    sampleLightGridRow3Coalesced(baseSectionWord, pCenter + iV, iU, waveUniformVoxel, r0, r1, r2);
    accum += evalBSpline3x3RowAccum(
        r0, r1, r2, cL, lC, lU0, lU1, bU0, bU1, isDark, emitFloor, wx, wy.z);

    return accum;
}

// 3-FMA axis-aligned ray-plane solver replacing 3x3 homography cofactor inversion.
// Uses LDC-cached uSkyCloud.invCamRelViewProj, supports view-bobbing pinhole offsets
// (col2.xyz / col2.w), LOD 0..7 scaling (1u << sectionLod), and guards grazing rays with abs(denom) >= 1e-6.
void solveAxisAlignedRayPlane(
    uint2 pixelCoord,
    uint width,
    uint height,
    float3 quadOrigin,
    PlaneBasis basis,
    float2 sizeMeters,
    out float3 camRelPos,
    out float2 relMetersRaw,
    out float2 dtiledDx,
    out float2 dtiledDy)
{
    let invVP = uSkyCloud.invCamRelViewProj;
    let c2 = extractColumn(invVP, 2);
    let invC2W = abs(c2.w) > 1e-12 ? rcp(c2.w) : 0.0;
    let rayOrigin = c2.xyz * invC2W;

    let c0 = extractColumn(invVP, 0);
    let c1 = extractColumn(invVP, 1);
    let c3 = extractColumn(invVP, 3);
    let rx = c0.xyz - rayOrigin * c0.w;
    let ry = c1.xyz - rayOrigin * c1.w;
    let rb = c3.xyz - rayOrigin * c3.w;

    let twoInvW = 2.0 * rcp(float(width));
    let twoInvH = 2.0 * rcp(float(height));
    let ndc = float2((float(pixelCoord.x) + 0.5) * twoInvW - 1.0, (float(pixelCoord.y) + 0.5) * twoInvH - 1.0);
    let rayDir = rx * ndc.x + ry * ndc.y + rb;

    let denom = dot(rayDir, basis.normal);
    if (abs(denom) >= 1e-6)
    {
        let invDenom = rcp(denom);
        let planeDist = dot(quadOrigin - rayOrigin, basis.normal);
        let t = planeDist * invDenom;
        camRelPos = rayOrigin + rayDir * t;
        let rel = camRelPos - quadOrigin;
        relMetersRaw = float2(dot(rel, basis.tU), dot(rel, basis.tV));

        // Keep screen-space texture derivatives in physical world-meter units (t, not t/2^L)
        // so SampleGrad selects continuous mip levels across LOD 0 <-> LOD 1..5 Clipmap seams.
        let dPdx = rx - rayDir * (dot(rx, basis.normal) * invDenom);
        dtiledDx = float2(dot(dPdx, basis.tU), dot(dPdx, basis.tV)) * (twoInvW * t);
        let dPdy = ry - rayDir * (dot(ry, basis.normal) * invDenom);
        dtiledDy = float2(dot(dPdy, basis.tU), dot(dPdy, basis.tV)) * (twoInvH * t);
    }
    else
    {
        relMetersRaw = sizeMeters * 0.5;
        camRelPos = quadOrigin + basis.tU * relMetersRaw.x + basis.tV * relMetersRaw.y;
        dtiledDx = float2(0.0, 0.0);
        dtiledDy = float2(0.0, 0.0);
    }
}

[shader("compute")]
[numthreads(64, 1, 1)]
void blitVoxelMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let width = uFrame.viewportAndTiles.x;
    let height = uFrame.viewportAndTiles.y;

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
        if ((uFrame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
            && revZ < uOutDepth[pixelCoord])
        {
            return;
        }
    }
    let slot = unpackPayloadOwnerSlot(payloadLo32, payloadHi8);

    int3 sectionCoord;
    uint lightAndFadeWord;
    uint biomeAndLodWord;
    QuadData q;
    float3 quadOrigin;
    float2 sizeMeters;

    let waveUniformPrim = uniformVoxelTile
        || (WaveActiveAllEqual(payloadLo32) && WaveActiveAllEqual(payloadHi8));
    if (!waveUniformPrim || WaveIsFirstLane())
    {
        loadVoxelQuad(payloadLo32, slot, sectionCoord, lightAndFadeWord, biomeAndLodWord, q, quadOrigin, sizeMeters);
    }
    if (waveUniformPrim)
    {
        sectionCoord = WaveReadLaneFirst(sectionCoord);
        lightAndFadeWord = WaveReadLaneFirst(lightAndFadeWord);
        biomeAndLodWord = WaveReadLaneFirst(biomeAndLodWord);
        q.word0 = WaveReadLaneFirst(q.word0);
        q.word1 = WaveReadLaneFirst(q.word1);
        quadOrigin = WaveReadLaneFirst(quadOrigin);
        sizeMeters = WaveReadLaneFirst(sizeMeters);
    }

    let cellShift = (biomeAndLodWord >> 24u) & 0x7u;
    let isMacro = (biomeAndLodWord & (1u << 27u)) != 0u;

    let dir = unpackQuadDir(q);
    let pos = unpackQuadPos(q);
    let basis = buildPlaneBasis(dir);
    let lodScale = float(1u << cellShift);
    let floorSkirtMeters = select(isMacro, evalQuadFloorSkirtMeters(q, dir, 1u, lodScale), 0.0);

    float3 camRelPos;
    float2 relMetersRaw;
    float2 dtiledDx;
    float2 dtiledDy;
    solveAxisAlignedRayPlane(
        pixelCoord, width, height, quadOrigin, basis, sizeMeters,
        camRelPos, relMetersRaw, dtiledDx, dtiledDy);

    if (uniformVoxelTile)
    {
        let clipHit = mul(uFrame.camRelViewProj, float4(camRelPos, 1.0));
        revZ = clamp(clipHit.z / max(clipHit.w, 1e-6), 0.0, 1.0);
        if ((uFrame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
            && revZ < uOutDepth[pixelCoord])
        {
            return;
        }
    }

    let relMeters = clamp(relMetersRaw, float2(0.0, 0.0), sizeMeters);
    let meterCell = min(floor(relMeters), max(sizeMeters - float2(1.0, 1.0), float2(0.0, 0.0)));
    let localFrac = relMeters - meterCell;
    let st = basis.stOffset + basis.stSign * localFrac;
    let dstDx = basis.stSign * dtiledDx;
    let dstDy = basis.stSign * dtiledDy;

    let localMeter = (int3(pos) << int(cellShift))
        + int3(basis.tU * meterCell.x + basis.tV * meterCell.y)
        - int3(0, int(floorSkirtMeters), 0);
    let localVoxel = clamp(localMeter >> int(cellShift), int3(0, 0, 0), int3(15, 15, 15));
    let packedLocalVoxel = uint((localVoxel.x & 15) | ((localVoxel.y & 15) << 4) | ((localVoxel.z & 15) << 8));
    let waveUniformVoxel = waveUniformPrim && WaveActiveAllEqual(packedLocalVoxel);
    // Keep adaptive Light-LOD uniform across the active wave so waveUniformVoxel single-lane fetches
    // never broadcast unpopulated nU0/nU1 (0,0) across a 64m boundary seam.
    let useFarLightLod = isMacro | WaveActiveAllTrue(dot(camRelPos, camRelPos) >= 4096.0);

    let mat = uMaterials[unpackQuadMaterialId(q)];
    let matTintType = mat.tintType;
    let matOverlayMatId = mat.overlayMatId;
    let isMacroWater = isMacro & (getMaterialPbrClass(mat) == MAT_CLASS_WATER);
    let isMatEmissive = isMaterialEmissive(mat);
    let matAnimSlot = getMaterialAnimSlot(mat);
    let selfEmit = float(getMaterialLightEmission(mat));
    var varIdx = mat.variantOffset;
    if (!waveUniformVoxel || WaveIsFirstLane())
    {
        let worldVoxel = sectionCoord * 16 + localMeter;
        varIdx = selectVariantIndex(mat.variantOffset, mat.variantCount, worldVoxel);
    }
    if (waveUniformVoxel)
    {
        varIdx = WaveReadLaneFirst(varIdx);
    }
    let variant = uMaterialVariants[varIdx];

    float2 d4Uv;
    float2 d4Dx;
    float2 d4Dy;
    applyD4UvAndDerivs(st, dstDx, dstDy, variant.uvTransform, d4Uv, d4Dx, d4Dy);

    let texRgb = sampleTieredColorGradRect(
        variant.colorTexHandle, matAnimSlot, uDynamicAnimFrames,
        uBlockAtlas, g_Textures, g_ColorArrays,
        d4Uv, d4Dx, d4Dy, variant.uvMin, variant.uvMax, true).rgb;

    let isFloraSplat = isMacro & (dir == 2u) & isQuadFloraSplat(q);
    let quadHasBiomeTint = unpackQuadFlags(q) != 0u;

    // Stage-3 clean CanvasSurface decode + post-TMU branchless ARGB8 macroOpticalAux
    // (0 extra live registers across sampleTieredColorGradRect and sampleTieredColorStaticGrad).
    CanvasSurface surface;
    surface.baseAlbedo = float3(1.0, 1.0, 1.0);
    surface.macroOpticalAux = 0u;
    var pack0Albedo = float3(1.0, 1.0, 1.0);

    if (uFrame.binAndDebug.y != DEBUG_MODE_WHITE_AO)
    {
        let biomePaletteSlot = biomeAndLodWord & SECTION_BIOME_PALETTE_NONE;
        var rawPaletteArgb = 0x00FFFFFFu;
        if ((quadHasBiomeTint | isFloraSplat) & (biomePaletteSlot != SECTION_BIOME_PALETTE_NONE))
        {
            rawPaletteArgb = uBiomePalettes[biomePaletteSlot * 256u + unpackQuadBiomeIdx(q)];
        }

        if (quadHasBiomeTint & !isFloraSplat & (matTintType == TINT_GRASS_SIDE) & (matOverlayMatId != 0u))
        {
            let ovMat = uMaterials[matOverlayMatId];
            let ovVar = uMaterialVariants[ovMat.variantOffset];
            let ovSpan = ovVar.uvMax - ovVar.uvMin;
            let ovSample = sampleTieredColorStaticGrad(
                ovVar.colorTexHandle, uBlockAtlas, g_Textures, g_ColorArrays,
                d4Uv, d4Dx, d4Dy,
                ovVar.uvMin + d4Uv * ovSpan, d4Dx * ovSpan, d4Dy * ovSpan, true);
            let biomeRgb = unpackUnorm4x8ToFloat(rawPaletteArgb).zyx;
            surface.baseAlbedo = lerp(texRgb, ovSample.rgb * biomeRgb, ovSample.a);
            surface.macroOpticalAux = packMacroOpticalAux(rawPaletteArgb, q, isMacro, false, false);
            pack0Albedo = surface.baseAlbedo;
        }
        else
        {
            // 100% pure Stage-3 CanvasSurface.baseAlbedo = strictly tex * biomeTint:
            //   0% FLAG_FLORA_SPLAT modulation, 0% macro water Beer-Lambert, 0% porosityAo2.
            let biomeRgba = unpackUnorm4x8ToFloat(rawPaletteArgb).zyxw;
            let applyBiomeTint = quadHasBiomeTint & (!isFloraSplat | (matTintType != TINT_NONE));
            surface.baseAlbedo = select(applyBiomeTint, texRgb * biomeRgba.rgb, texRgb);
            surface.macroOpticalAux = packMacroOpticalAux(rawPaletteArgb, q, isMacro, isMacroWater, isFloraSplat);

            // Pack-0 built-in SHADED optical modulation strictly downstream of CanvasSurface.baseAlbedo
            // (consumes macroOpticalAux without extending register live ranges across 3x3 LightGrid).
            pack0Albedo = surface.baseAlbedo;
            if (isFloraSplat)
            {
                // Texture-preserving flora/overlay top-splat modulation (K3c):
                // Keep full underlying ground texture detail at all view angles while shifting toward biomeRgba.rgb.
                let distSq = dot(camRelPos, camRelPos);
                let invDist = rsqrt(max(distSq, 1.0e-6));
                let dEff = (distSq * invDist) * rcp(max(decodeFrameLodFocalGain(uFrame), 1.0e-2));
                let rClamp = 0.85 * max(decodeFrameLiveLod0Radius(uFrame), 1.0);
                let wDistStart = min(32.0, 0.50 * rClamp);
                let wDistEnd = max(min(96.0, rClamp), wDistStart + 1.0);
                let wDist = smoothstep(wDistStart, wDistEnd, dEff);
                let wTop = smoothstep(0.55, 0.85, abs(camRelPos.y) * invDist)
                    * smoothstep(24.0, 64.0, dEff);
                let texLuma = max(dot(texRgb, float3(0.2126, 0.7152, 0.0722)), 0.08);
                let texDetail = clamp(texRgb * rcp(texLuma), 0.65, 1.35) * clamp(texLuma * 1.45, 0.35, 1.15);
                let texturedFlora = biomeRgba.rgb * texDetail;
                let blendW = max(wDist, wTop) * biomeRgba.a * select(matTintType != TINT_NONE, 0.25, 0.85);
                pack0Albedo = lerp(surface.baseAlbedo, texturedFlora, blendW);
            }
            else if (quadHasBiomeTint & isMacroWater)
            {
                let d4 = float(unpackMacroAuxWaterDepth4(surface.macroOpticalAux));
                let effDepth = d4 + d4 * d4 * 0.0625;
                let distSqW = dot(camRelPos, camRelPos);
                let invSinElev = rcp(clamp(abs(camRelPos.y) * rsqrt(max(distSqW, 1.0e-6)), 0.24, 1.0));
                let rayDepth = effDepth * invSinElev;
                let seabedTransmit = exp(-0.22 * rayDepth);
                let seabedLuma = float(unpackMacroAuxSeabedLuma4(surface.macroOpticalAux)) * (1.0 / 15.0);
                let hue2 = unpackMacroAuxSeabedHue2(surface.macroOpticalAux);
                let hueRgb = select(
                    hue2 == 0u,
                    float3(0.96, 0.94, 0.88),
                    select(hue2 == 1u, float3(0.86, 0.93, 0.84), select(hue2 == 2u, float3(0.86, 0.89, 0.93), float3(0.80, 0.83, 0.88))));
                // Unified radiative transfer matching raster_translucent.slang (0.30 deep-body in-scatter):
                // 0.71 * base + 0.29 * lerp(0.30 * base, seabedLuma * hueRgb, seabedTransmit)
                pack0Albedo = (0.797 - 0.087 * seabedTransmit) * surface.baseAlbedo
                    + ((0.29 * seabedTransmit) * seabedLuma) * hueRgb;
            }
        }
    }

    // Adaptive Light LOD: 3x3 Quadratic B-Spline (C1-continuous) for near/mid LOD 0 (< 64m),
    // coalesced 1-tap LightGrid lookup for distant (>= 64m) or LOD > 0 sections, with
    // baseSectionWord = lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION hoisted once per quad.
    let lightGridSlot = (lightAndFadeWord & kUniformLightSlotFlag) != 0u
        ? (lightAndFadeWord & (kUniformLightSlotFlag | 0xFFu))
        : (lightAndFadeWord & 0x3FFFFFu);
    let isUniformLight = isUniformLightState(lightGridSlot);
    var smoothLightCoord = float2(0.0, 0.0);
    if (isUniformLight || isMacro)
    {
        let uCoord = max(unpackUniformLightCoords(lightGridSlot), float2(selfEmit, 0.0));
        let mCoord = max(unpackQuadMacroLightCoords(q), float2(selfEmit, 0.0));
        smoothLightCoord = select(isMacro, mCoord, uCoord);
    }
    else if (!isMatEmissive)
    {
        let baseSectionWord = lightGridSlot * LIGHT_GRID_WORDS_PER_SECTION;
        let lightBasis = buildPlaneBasis(dir);
        let iU = int3(lightBasis.tU);
        let iV = int3(lightBasis.tV);
        let pLocal = int3(
            int(packedLocalVoxel & 15u),
            int((packedLocalVoxel >> 4u) & 15u),
            int((packedLocalVoxel >> 8u) & 15u));
        let pCenter = pLocal + faceNormalIvec(dir);
        let centerOccluded = isQuadCenterOccluded(q);

        var nU0 = float2(0.0, 0.0);
        var cL = float2(0.0, 0.0);
        var nU1 = float2(0.0, 0.0);
        if (!waveUniformVoxel || WaveIsFirstLane())
        {
            if (useFarLightLod)
            {
                cL = sampleLightGridAtBase(uLightGridWords, baseSectionWord, pCenter);
            }
            else if (iU.x == 1)
            {
                float2 rowC[3];
                sampleLightGridRow3XAtBase(uLightGridWords, baseSectionWord, pCenter.x, pCenter.y, pCenter.z, rowC);
                nU0 = rowC[0];
                cL = rowC[1];
                nU1 = rowC[2];
            }
            else
            {
                nU0 = sampleLightGridAtBase(uLightGridWords, baseSectionWord, pCenter - iU);
                cL = sampleLightGridAtBase(uLightGridWords, baseSectionWord, pCenter);
                nU1 = sampleLightGridAtBase(uLightGridWords, baseSectionWord, pCenter + iU);
            }
            if (centerOccluded && cL.x <= 0.0 && cL.y <= 0.0 && dir != 2u && dir != 3u)
            {
                cL = sampleLightGridAtBase(uLightGridWords, baseSectionWord, pCenter + int3(0, 1, 0));
            }
        }
        if (waveUniformVoxel)
        {
            cL = WaveReadLaneFirst(cL);
            nU0 = WaveReadLaneFirst(nU0);
            nU1 = WaveReadLaneFirst(nU1);
        }

        smoothLightCoord = useFarLightLod
            ? max(cL, float2(selfEmit, 0.0))
            : sampleLightGrid3x3(
                baseSectionWord, pCenter, iU, iV, waveUniformVoxel, cL, nU0, nU1, selfEmit, localFrac);
    }

    // Keep macro blk4 strictly in CanvasSurface.blockLight; derive HDR emissive strictly from
    // MaterialEntry.lightEmission / isMaterialEmissive (never promoting blk4 into HDR emissive).
    surface.blockLight = smoothLightCoord.x;
    surface.skyLight = smoothLightCoord.y;
    surface.emissive = select(isMatEmissive, 1.0, selfEmit * (1.0 / 15.0));

    let isLightEmitter = isMatEmissive || selfEmit > 0.0;
    let centerOccluded = !isMacro & isQuadCenterOccluded(q);
    let aoFloor = select(isMacro, 0.67, centerOccluded ? 0.20 : 0.40);
    let aoStep = select(isMacro, 0.11, 0.20);
    var smoothAo = 1.0;
    if (!isLightEmitter)
    {
        let aoCorners = unpackCornerAo(unpackQuadCornerAoBits(q));
        let porAo = select(isMacroWater, 3.0, float(unpackQuadMacroPorosityAo2(q)));
        let cornerW = select(isMacro, float4(porAo, porAo, porAo, porAo), aoCorners);
        let aoS00 = clamp(aoFloor + aoStep * cornerW.x, aoFloor, 1.0);
        let aoS10 = clamp(aoFloor + aoStep * cornerW.y, aoFloor, 1.0);
        let aoS11 = clamp(aoFloor + aoStep * cornerW.z, aoFloor, 1.0);
        let aoS01 = clamp(aoFloor + aoStep * cornerW.w, aoFloor, 1.0);
        smoothAo = evalSmoothAo4(aoS00, aoS10, aoS11, aoS01, localFrac);
    }
    surface.ao = smoothAo;

    let lightSampleCoord = select(isMatEmissive, float2(15.0, 15.0), float2(surface.blockLight, surface.skyLight));
    let litAoColor = uLightmap.SampleLevel(lightCoordsToLightmapUv(lightSampleCoord), 0.0).rgb * surface.ao;

    let shading = uShading;
    let dirShade = directionalShade(dir, shading);
    var shaded = pack0Albedo * litAoColor * dirShade;
    shaded = applyVanillaFog(shaded, camRelPos, shading);

    uOutColor[pixelCoord] = float4(shaded, 1.0);
    uOutDepth[pixelCoord] = revZ;
}
