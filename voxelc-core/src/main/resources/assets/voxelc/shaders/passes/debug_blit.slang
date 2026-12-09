module debug_blit;

import common.config;
import common.v2_types;
import common.visibility;
import common.packing;
import common.quad_math;
import common.cutout_lod;
import common.material_eval;
import common.shading_common;
import common.debug_shading;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 4c: Debug view blit covering Modes 1, 2, 3, 6 (SECTION_BOUNDARY),
// 7 (UV_AO with fixed CCW unpackCornerAo), 8 (HIZ_PYRAMID), 9 (WIREFRAME),
// 11 (TEXTURE_MIP_LOD), and 12 (GEOMETRY_LOD) (Spec 3.2, 3.4, FR-4.1, FR-5).

[[vk::binding(0, 1)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(2, 1)]] Sampler2D<float> uHiZSampler;
[[vk::binding(3, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(4, 1)]] RWTexture2D<float> uOutDepth;

static const uint kClipmapRingRgba[4] = {
    0xFF8CC726u, // LOD 0: cyan-green (1m)
    0xFF38DB6Bu, // LOD 1: lime-green (2m)
    0xFF29D1F2u, // LOD 2: gold (4m)
    0xFF1F7AF5u  // LOD 3: orange (8m)
};

void queryTextureDims(
    uint texHandle,
    bool staticPass,
    out uint texW,
    out uint texH,
    out uint mipCount,
    out bool isTierA)
{
    texW = 1u;
    texH = 1u;
    mipCount = 1u;
    if (kEnableTierATextures != 0u && !isTierBHandle(texHandle))
    {
        isTierA = true;
        let poolId = getTierAPoolId(texHandle);
        __target_switch
        {
        case spirv:
            uint layers = 1u;
            if (WaveActiveAllEqual(poolId))
            {
                g_ColorArrays[WaveReadLaneFirst(poolId)].GetDimensions(0u, texW, texH, layers, mipCount);
            }
            else
            {
                g_ColorArrays[NonUniformResourceIndex(poolId)].GetDimensions(0u, texW, texH, layers, mipCount);
            }
            break;
        default:
            // CUDA PTX proxy lacks SPIR-V OpImageQuerySizeLod/OpImageQueryLevels on combined samplers;
            // retain uniform-warp poolId dependency for ptxas register/spill analysis.
            texW = 256u + (poolId & 1u);
            texH = 256u;
            mipCount = 9u;
            break;
        }
        return;
    }
    isTierA = false;
    let slot = getTierBBindlessSlot(texHandle);
    __target_switch
    {
    case spirv:
        if ((staticPass && kEnableStaticBindless == 0u) || slot == 0u)
        {
            uBlockAtlas.GetDimensions(0u, texW, texH, mipCount);
            return;
        }
        if (WaveActiveAllEqual(slot))
        {
            g_Textures[WaveReadLaneFirst(slot)].GetDimensions(0u, texW, texH, mipCount);
        }
        else
        {
            g_Textures[NonUniformResourceIndex(slot)].GetDimensions(0u, texW, texH, mipCount);
        }
        break;
    default:
        texW = 1024u + (slot & 1u);
        texH = 1024u;
        mipCount = 5u;
        break;
    }
}

float computeIsotropicMipLod(float2 dUvDx, float2 dUvDy, uint texW, uint texH)
{
    let texDim = float2(float(max(texW, 1u)), float(max(texH, 1u)));
    let dTx = dUvDx * texDim;
    let dTy = dUvDy * texDim;
    let rhoSq = max(dot(dTx, dTx), dot(dTy, dTy));
    return 0.5 * log2(max(rhoSq, 1.0e-12));
}

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void debugBlitMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame;
    let viewportAndTiles = frame.viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let roi = decodeFrameTileRoi(frame);
    let px = (roi.x << kTileWShift) + tid.x;
    let py = (roi.y << kTileHShift) + tid.y;
    let maxPx = min(width, (roi.z + 1u) << kTileWShift);
    let maxPy = min(height, (roi.w + 1u) << kTileHShift);
    if (px >= maxPx || py >= maxPy)
    {
        return;
    }
    let pixelCoord = uint2(px, py);

    let mode = frame.binAndDebug.y;
    let uvScreen = (float2(pixelCoord) + float2(0.5, 0.5)) / float2(float(width), float(height));

    // Mode 8: HIZ_PYRAMID (World only; Hand sub-frame leaves transparent so World's Hi-Z shows cleanly).
    if (mode == DEBUG_MODE_HIZ_PYRAMID)
    {
        if ((frame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) != 0u)
        {
            return;
        }
        var mip = 0.0;
        var sampleUv = uvScreen;
        if (uvScreen.x >= 0.8)
        {
            let band = min(3u, uint(uvScreen.y * 4.0));
            mip = min(float(band + 1u), float(max(frame.hiZParams.y, 1u) - 1u));
            sampleUv = float2((uvScreen.x - 0.8) * 5.0, frac(uvScreen.y * 4.0));
        }
        let d = uHiZSampler.SampleLevel(sampleUv, mip);
        let vis = saturate(log2(1.0 + d * 64.0) / 6.0);
        uOutColor[pixelCoord] = float4(heatRamp(vis) * 0.9, 0.9);
        uOutDepth[pixelCoord] = d;
        return;
    }

    // Mode 3: TILE_HEATMAP (32x32 tile quad count ramp with non-linear sensitivity).
    let tileIdx = (py >> kTileHShift) * viewportAndTiles.z + (px >> kTileWShift);
    if (mode == DEBUG_MODE_TILE_HEATMAP)
    {
        let rawTileTotal = uTileTotalCounts[tileIdx];
        let tileCount = unpackTileQuadCount(rawTileTotal);
        let hasMicro = hasTileMicroFlag(rawTileTotal);
        let border = ((px & (kTileW - 1u)) == 0u) || ((py & (kTileH - 1u)) == 0u);
        if (tileCount == 0u)
        {
            if (hasMicro)
            {
                var microCol = float3(0.08, 0.24, 0.36);
                if (border)
                {
                    microCol = lerp(microCol, float3(1.0, 1.0, 1.0), 0.25);
                }
                let hit = !isSkyVis(readVisPixel(uVisBuffer, pixelCoord, width));
                let a = hit ? 0.45 : 0.25;
                uOutColor[pixelCoord] = float4(microCol * a, a);
                uOutDepth[pixelCoord] = 0.0;
                return;
            }
            uOutColor[pixelCoord] = border ? float4(float3(0.18, 0.22, 0.28) * 0.25, 0.25) : float4(0.0, 0.0, 0.0, 0.0);
            uOutDepth[pixelCoord] = 0.0;
            return;
        }
        let norm = saturate(log2(1.0 + float(tileCount)) / log2(1.0 + 512.0));
        var col = heatRamp(norm);
        if (border)
        {
            col = lerp(col, float3(1.0, 1.0, 1.0), 0.35);
        }
        let hit = !isSkyVis(readVisPixel(uVisBuffer, pixelCoord, width));
        let a = hit ? 0.72 : 0.45;
        uOutColor[pixelCoord] = float4(col * a, a);
        uOutDepth[pixelCoord] = 0.0;
        return;
    }

    let packed = readVisPixel(uVisBuffer, pixelCoord, width);
    if (isSkyVis(packed))
    {
        uOutColor[pixelCoord] = float4(0.0, 0.0, 0.0, 0.0);
        uOutDepth[pixelCoord] = 0.0;
        return;
    }

    let revZ = unpackVisRevZ(packed);
    let payload40 = unpackVisPayload40(packed);
    let streamType = unpackPayloadStreamType(payload40.y);
    var outRgb = float3(0.5, 0.5, 0.5);
    var mipSampleDx = float2(0.0, 0.0);
    var mipSampleDy = float2(0.0, 0.0);
    var mipTexHandle = 0u;
    var mipStaticPass = false;
    var mipTierBUvSpan = float2(1.0, 1.0);

    if (mode == DEBUG_MODE_REVERSED_Z_DEPTH)
    {
        let v = saturate(log2(1.0 + revZ * 128.0) / 7.0);
        outRgb = float3(v, v, v);
    }
    else if (mode == DEBUG_MODE_SECTION_BOUNDARY)
    {
        if (streamType == PRIM_STREAM_DYNAMIC_GENERAL)
        {
            let gq = uDynamicGeneralQuads[unpackPayloadDynamicIndex(payload40.x)];
            let normal = decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);
            outRgb = float3(0.20, 0.82, 0.96) * entityDualLightShade(normal);
        }
        else
        {
            let slot = unpackPayloadOwnerSlot(payload40.x, payload40.y);
            let meta = uSectionMetas[slot];
            let secHash = uint(meta.sectionCoord.x * 73856093)
                    ^ uint(meta.sectionCoord.y * 19349663)
                    ^ uint(meta.sectionCoord.z * 83492791)
                    ^ (slot * 2654435761u);
            let secCol = hashMaterialColor(secHash);
            let secRel = float3((meta.sectionCoord - uFrame.camSectionAndSlots.xyz) * 16) - uFrame.camFracAndMaxDist.xyz;
            var onBoundary = false;
            var shade = 0.85;
            if (streamType == PRIM_STREAM_STATIC_VOXEL)
            {
                let q = uQuads[meta.voxelQuadOffset + unpackPayloadLocalIndex(payload40.x)];
                let dir = unpackQuadDir(q);
                let basis = buildPlaneBasis(dir);
                let sectionLod = getSectionLod(meta);
                let lodScale = float(1u << sectionLod);
                let localOrigin = float3(unpackQuadPos(q));
                let size = float2(unpackQuadSize(q));
                var quadOrigin = secRel + (localOrigin + basis.originOffset) * lodScale;
                quadOrigin.y -= select(dir == 2u, evalQuadTopDropMeters(q, sectionLod), 0.0);
                float3 invH0, invH1, invH2;
                computeInvScreenHomography(
                    quadOrigin, basis.tU * lodScale, basis.tV * lodScale,
                    uFrame.camRelViewProj, float2(float(width), float(height)),
                    invH0, invH1, invH2);
                float2 dUvDx, dUvDy;
                let uvPlane = clamp(
                    solveScreenToPlaneUv(invH0, invH1, invH2, float2(pixelCoord) + float2(0.5, 0.5), dUvDx, dUvDy),
                    float2(0.0, 0.0), size);
                let localHit = (localOrigin + basis.tU * uvPlane.x + basis.tV * uvPlane.y) * lodScale;
                let edgeDist = min(min(localHit.x, 16.0 - localHit.x),
                    min(min(localHit.y, 16.0 - localHit.y), min(localHit.z, 16.0 - localHit.z)));
                onBoundary = edgeDist < 0.08;
                shade = dirHintShade(dir);
            }
            else
            {
                let gq = uStaticGeneralQuads[meta.generalQuadOffset + unpackPayloadLocalIndex(payload40.x)];
                shade = dirHintShade(getGeneralNormalDirHint(gq));
            }
            outRgb = onBoundary ? float3(1.0, 0.98, 0.85) : secCol * shade;
        }
    }
    else if (mode == DEBUG_MODE_GEOMETRY_LOD)
    {
        if (streamType == PRIM_STREAM_DYNAMIC_GENERAL)
        {
            outRgb = float3(0.68, 0.74, 0.82);
        }
        else
        {
            let slot = unpackPayloadOwnerSlot(payload40.x, payload40.y);
            let meta = uSectionMetas[slot];
            let localIdx = unpackPayloadLocalIndex(payload40.x);
            var ringCol = unpackRgba8(kClipmapRingRgba[min(getSectionLod(meta), 3u)]).rgb;
            var dirHint = 2u;
            if (streamType == PRIM_STREAM_STATIC_VOXEL)
            {
                dirHint = unpackQuadDir(uQuads[meta.voxelQuadOffset + localIdx]);
            }
            else
            {
                let gqIdx = meta.generalQuadOffset + localIdx;
                let gq = uStaticGeneralQuads[gqIdx];
                dirHint = getGeneralNormalDirHint(gq);
                let stripe = ((gq.packedMeta >> 13u) & 1u) & uint(((pixelCoord.x + pixelCoord.y) & 7u) < 2u);
                if (stripe != 0u)
                {
                    let lodProfile = uStaticGeneralLodSidecars[gqIdx].lodMeta & 0xFu;
                    ringCol = lerp(ringCol, select(lodProfile > 0u, float3(1.0), float3(0.12)), 0.55);
                }
            }
            outRgb = ringCol * (0.55 + 0.45 * dirHintShade(dirHint));
        }
    }
    else if (streamType == PRIM_STREAM_STATIC_VOXEL)
    {
        let slot = unpackPayloadOwnerSlot(payload40.x, payload40.y);
        let localIdx = unpackPayloadLocalIndex(payload40.x);
        let meta = uSectionMetas[slot];
        let q = uQuads[meta.voxelQuadOffset + localIdx];
        let dir = unpackQuadDir(q);
        let basis = buildPlaneBasis(dir);
        if (mode == DEBUG_MODE_NORMAL_MATERIAL)
        {
            outRgb = lerp(basis.normal * 0.5 + 0.5, hashMaterialColor(unpackQuadMaterialId(q)), 0.35);
        }
        else
        {
            // Shared plane-space homography for UV_AO, TEXTURE_MIP_LOD, and WIREFRAME (avoids triple-inlining).
            let secRel = float3((meta.sectionCoord - uFrame.camSectionAndSlots.xyz) * 16) - uFrame.camFracAndMaxDist.xyz;
            let sectionLod = getSectionLod(meta);
            let lodScale = float(1u << sectionLod);
            let pos = float3(unpackQuadPos(q));
            let size = float2(unpackQuadSize(q));
            var quadOrigin = secRel + (pos + basis.originOffset) * lodScale;
            quadOrigin.y -= select(dir == 2u, evalQuadTopDropMeters(q, sectionLod), 0.0);
            float3 invH0, invH1, invH2;
            computeInvScreenHomography(
                quadOrigin, basis.tU * lodScale, basis.tV * lodScale,
                uFrame.camRelViewProj, float2(float(width), float(height)),
                invH0, invH1, invH2);
            float2 dUvDx, dUvDy;
            let uvPlane = solveScreenToPlaneUv(invH0, invH1, invH2, float2(pixelCoord) + float2(0.5, 0.5), dUvDx, dUvDy);
            if (mode == DEBUG_MODE_UV_AO)
            {
                let tiledUv = clamp(uvPlane, float2(0.0, 0.0), size);
                let quadUv = tiledUv / size;
                let st = frac(tiledUv);
                let ao = evalBilinearCornerAo(unpackQuadCornerAoBits(q), quadUv);
                let texelGrid = (frac(st.x * 16.0) < 0.08) || (frac(st.y * 16.0) < 0.08);
                var uvAoCol = float3(st.x, st.y, ao);
                if (texelGrid)
                {
                    uvAoCol *= 0.82;
                }
                outRgb = uvAoCol;
            }
            else if (mode == DEBUG_MODE_TEXTURE_MIP_LOD)
            {
                let tiledUv = clamp(uvPlane, float2(0.0, 0.0), size);
                let voxelCell = min(floor(tiledUv), size - float2(1.0, 1.0));
                let localVoxel = int3(pos + basis.tU * voxelCell.x + basis.tV * voxelCell.y);
                let worldVoxel = meta.sectionCoord * 16 + (localVoxel << sectionLod);
                let mat = uMaterials[unpackQuadMaterialId(q)];
                let varIdx = selectVariantIndex(mat.variantOffset, mat.variantCount, worldVoxel);
                let variant = uMaterialVariants[varIdx];
                float2 d4Uv;
                applyD4UvAndDerivs(
                    float2(0.5, 0.5), basis.stSign * dUvDx, basis.stSign * dUvDy,
                    variant.uvTransform, d4Uv, mipSampleDx, mipSampleDy);
                mipTexHandle = variant.colorTexHandle;
                mipStaticPass = true;
                mipTierBUvSpan = variant.uvMax - variant.uvMin;
            }
            else
            {
                // Mode 9: WIREFRAME (perspective-correct edge distance in pixels).
                let pxScaleU = max(length(float2(dUvDx.x, dUvDy.x)), 1.0e-5);
                let pxScaleV = max(length(float2(dUvDx.y, dUvDy.y)), 1.0e-5);
                let minSpanPx = min(size.x / pxScaleU, size.y / pxScaleV);
                let fade = saturate((minSpanPx - 2.0) / 3.0);
                let distU = min(uvPlane.x, size.x - uvPlane.x);
                let distV = min(uvPlane.y, size.y - uvPlane.y);
                let edgePx = min(distU / pxScaleU, distV / pxScaleV);
                let wire = (1.0 - smoothstep(0.0, 1.0, edgePx)) * fade;
                let pastel = lerp(float3(0.42, 0.44, 0.48), hashMaterialColor(payload40.x ^ (payload40.y * 2654435761u)), 0.55)
                    * (0.55 + 0.45 * dirHintShade(dir));
                outRgb = lerp(pastel, float3(0.98, 0.98, 0.90), wire);
            }
        }
    }
    else
    {
        ScreenInvHomography invH;
        let resolved = resolveGeneralQuadAndInvH(
            payload40, float2(float(width), float(height)), invH);
        float2 dUvDx, dUvDy;
        let uvC = clamp(
            solveScreenToPlaneUv(
                invH.row0, invH.row1, invH.row2, float2(pixelCoord) + float2(0.5, 0.5), dUvDx, dUvDy),
            float2(0.0, 0.0), float2(1.0, 1.0));
        if (mode == DEBUG_MODE_TEXTURE_MIP_LOD)
        {
            var evalDuvDx = dUvDx;
            var evalDuvDy = dUvDy;
            let hasTileRepeat = !resolved.isDynamic
                && (resolved.gq.packedMeta & 0x800u) == 0u
                && (resolved.gq.bakedShadeOrAux & 0xFFFFu) != 0u;
            let hasTileSpan = !resolved.isDynamic
                && (resolved.chainTileSpan.x > 1.0 || resolved.chainTileSpan.y > 1.0);
            if (hasTileRepeat || hasTileSpan)
            {
                let baseSpan = hasTileRepeat
                    ? float2(float(resolved.gq.bakedShadeOrAux & 0xFFu), float((resolved.gq.bakedShadeOrAux >> 8u) & 0xFFu))
                    : float2(1.0, 1.0);
                let tileSpan = baseSpan * (hasTileSpan ? resolved.chainTileSpan : float2(1.0, 1.0));
                evalDuvDx = dUvDx * tileSpan;
                evalDuvDy = dUvDy * tileSpan;
            }
            mipTexHandle = resolveGeneralTexHandle(resolved.gq, uMaterials);
            mipStaticPass = !resolved.isDynamic;
            if (kEnableTierATextures != 0u && !isTierBHandle(mipTexHandle))
            {
                mipSampleDx = evalDuvDx;
                mipSampleDy = evalDuvDy;
            }
            else
            {
                mipSampleDx = resolved.gq.uvAxisU * evalDuvDx.x + resolved.gq.uvAxisV * evalDuvDx.y;
                mipSampleDy = resolved.gq.uvAxisU * evalDuvDy.x + resolved.gq.uvAxisV * evalDuvDy.y;
            }
        }
        else
        {
            let uvDebug = (mode == DEBUG_MODE_UV_AO
                && (resolved.chainTileSpan.x > 1.0 || resolved.chainTileSpan.y > 1.0))
                ? frac(uvC * resolved.chainTileSpan)
                : uvC;
            outRgb = evalGeneralQuadDebugColor(
                mode, resolved.gq, payload40, revZ, uvDebug, dUvDx, dUvDy, resolved.isDynamic, false).rgb;
        }
    }

    if (mode == DEBUG_MODE_TEXTURE_MIP_LOD)
    {
        uint texW, texH, mipCount;
        bool isTierA;
        queryTextureDims(mipTexHandle, mipStaticPass, texW, texH, mipCount, isTierA);
        if (!isTierA)
        {
            mipSampleDx *= mipTierBUvSpan;
            mipSampleDy *= mipTierBUvSpan;
        }
        let lod = computeIsotropicMipLod(mipSampleDx, mipSampleDy, texW, texH);
        outRgb = evalTextureMipLodHeatmap(lod, mipCount, isTierA, pixelCoord);
    }

    uOutColor[pixelCoord] = float4(outRgb * 0.85, 0.85);
    uOutDepth[pixelCoord] = revZ;
}
