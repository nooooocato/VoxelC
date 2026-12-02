module debug_blit;

import common.config;
import common.v2_types;
import common.visibility;
import common.packing;
import common.quad_math;
import common.cutout_lod;
import common.shading_common;
import common.debug_shading;

// Pass 4c: Debug view blit covering Modes 1, 2, 3, 6 (SECTION_BOUNDARY),
// 7 (UV_AO with fixed CCW unpackCornerAo), 8 (HIZ_PYRAMID), and 9 (WIREFRAME)
// (Spec 3.2, 3.4, 5.1 #3).

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<SectionMeta> uSectionMetas;
[[vk::binding(2, 0)]] StructuredBuffer<QuadData> uQuads;
[[vk::binding(3, 0)]] VisBufferRO uVisBuffer;
[[vk::binding(4, 0)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(5, 0)]] StructuredBuffer<GeneralQuad> uStaticGeneralQuads;
[[vk::binding(6, 0)]] StructuredBuffer<GeneralQuad> uDynamicGeneralQuads;
[[vk::binding(7, 0)]] Sampler2D<float> uHiZSampler;
[[vk::binding(8, 0)]] RWTexture2D<float4> uOutColor;
[[vk::binding(9, 0)]] RWTexture2D<float> uOutDepth;

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void debugBlitMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame[0];
    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    if (tid.x >= width || tid.y >= height)
    {
        return;
    }

    let mode = frame.binAndDebug.y;
    let uvScreen = (float2(tid.xy) + float2(0.5, 0.5)) / float2(float(width), float(height));

    // Mode 8: HIZ_PYRAMID (Mip 0 main + right 20% 4-band inset for Mips 1..4).
    if (mode == DEBUG_MODE_HIZ_PYRAMID)
    {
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
        uOutColor[tid.xy] = float4(heatRamp(vis), 0.9);
        uOutDepth[tid.xy] = d;
        return;
    }

    // Mode 3: TILE_HEATMAP (32x32 tile quad count ramp with non-linear sensitivity).
    let tileIdx = (tid.y >> kTileHShift) * frame.viewportAndTiles.z + (tid.x >> kTileWShift);
    if (mode == DEBUG_MODE_TILE_HEATMAP)
    {
        let rawTileTotal = uTileTotalCounts[tileIdx];
        let tileCount = unpackTileQuadCount(rawTileTotal);
        let hasMicro = hasTileMicroFlag(rawTileTotal);
        let border = ((tid.x & (kTileW - 1u)) == 0u) || ((tid.y & (kTileH - 1u)) == 0u);
        if (tileCount == 0u)
        {
            if (hasMicro)
            {
                var microCol = float3(0.08, 0.24, 0.36);
                if (border)
                {
                    microCol = lerp(microCol, float3(1.0, 1.0, 1.0), 0.25);
                }
                let hit = !isSkyVis(readVisPixel(uVisBuffer, tid.xy, width));
                uOutColor[tid.xy] = float4(microCol, hit ? 0.45 : 0.25);
                uOutDepth[tid.xy] = 0.0;
                return;
            }
            uOutColor[tid.xy] = border ? float4(0.18, 0.22, 0.28, 0.25) : float4(0.0, 0.0, 0.0, 0.0);
            uOutDepth[tid.xy] = 0.0;
            return;
        }
        let norm = saturate(log2(1.0 + float(tileCount)) / log2(1.0 + 512.0));
        var col = heatRamp(norm);
        if (border)
        {
            col = lerp(col, float3(1.0, 1.0, 1.0), 0.35);
        }
        let hit = !isSkyVis(readVisPixel(uVisBuffer, tid.xy, width));
        uOutColor[tid.xy] = float4(col, hit ? 0.72 : 0.45);
        uOutDepth[tid.xy] = 0.0;
        return;
    }

    let packed = readVisPixel(uVisBuffer, tid.xy, width);
    if (isSkyVis(packed))
    {
        uOutColor[tid.xy] = float4(0.0, 0.0, 0.0, 0.0);
        uOutDepth[tid.xy] = 0.0;
        return;
    }

    let revZ = unpackVisRevZ(packed);
    let primId = unpackVisPrimId(packed);
    let streamType = unpackPrimStreamType(primId);
    var outRgb = float3(0.5, 0.5, 0.5);

    if (mode == DEBUG_MODE_REVERSED_Z_DEPTH)
    {
        let v = saturate(log2(1.0 + revZ * 128.0) / 7.0);
        outRgb = float3(v, v, v);
    }
    else if (mode == DEBUG_MODE_SECTION_BOUNDARY)
    {
        if (streamType == PRIM_STREAM_DYNAMIC_GENERAL)
        {
            let gq = uDynamicGeneralQuads[unpackPrimDynamicIndex(primId)];
            let normal = decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);
            outRgb = float3(0.20, 0.82, 0.96) * entityDualLightShade(normal);
        }
        else
        {
            let slot = unpackPrimOwnerSlot(primId);
            let meta = uSectionMetas[slot];
            let secHash = uint(meta.sectionCoord.x * 73856093)
                    ^ uint(meta.sectionCoord.y * 19349663)
                    ^ uint(meta.sectionCoord.z * 83492791)
                    ^ (slot * 2654435761u);
            let secCol = hashMaterialColor(secHash);
            let secRel = float3((meta.sectionCoord - frame.camSectionAndSlots.xyz) * 16) - frame.camFracAndMaxDist.xyz;
            var onBoundary = false;
            var shade = 0.85;
            if (streamType == PRIM_STREAM_STATIC_VOXEL)
            {
                let q = uQuads[meta.voxelQuadOffset + unpackPrimLocalIndex(primId)];
                let dir = unpackQuadDir(q);
                let basis = buildPlaneBasis(dir);
                let localOrigin = float3(unpackQuadPos(q));
                let size = float2(unpackQuadSize(q));
                float3 invH0, invH1, invH2;
                computeInvScreenHomography(
                    secRel + localOrigin + basis.originOffset, basis.tU, basis.tV,
                    frame.camRelViewProj, float2(float(width), float(height)),
                    invH0, invH1, invH2);
                float2 dUvDx, dUvDy;
                let uvPlane = clamp(
                    solveScreenToPlaneUv(invH0, invH1, invH2, float2(tid.xy) + float2(0.5, 0.5), dUvDx, dUvDy),
                    float2(0.0, 0.0), size);
                let localHit = localOrigin + basis.tU * uvPlane.x + basis.tV * uvPlane.y;
                let edgeDist = min(
                    min(min(localHit.x, 16.0 - localHit.x), min(localHit.y, 16.0 - localHit.y)),
                    min(localHit.z, 16.0 - localHit.z));
                onBoundary = edgeDist < 0.08;
                shade = dirHintShade(dir);
            }
            else
            {
                let gq = uStaticGeneralQuads[meta.generalQuadOffset + unpackPrimLocalIndex(primId)];
                shade = dirHintShade(getGeneralNormalDirHint(gq));
            }
            outRgb = onBoundary ? float3(1.0, 0.98, 0.85) : secCol * shade;
        }
    }
    else if (streamType == PRIM_STREAM_STATIC_VOXEL)
    {
        let slot = unpackPrimOwnerSlot(primId);
        let localIdx = unpackPrimLocalIndex(primId);
        let meta = uSectionMetas[slot];
        let q = uQuads[meta.voxelQuadOffset + localIdx];
        let dir = unpackQuadDir(q);
        let basis = buildPlaneBasis(dir);
        if (mode == DEBUG_MODE_NORMAL_MATERIAL)
        {
            outRgb = lerp(basis.normal * 0.5 + 0.5, hashMaterialColor(unpackQuadMaterialId(q)), 0.35);
        }
        else if (mode == DEBUG_MODE_UV_AO)
        {
            let secRel = float3((meta.sectionCoord - frame.camSectionAndSlots.xyz) * 16) - frame.camFracAndMaxDist.xyz;
            let pos = float3(unpackQuadPos(q));
            let size = float2(unpackQuadSize(q));
            let quadOrigin = secRel + pos + basis.originOffset;
            float3 invH0, invH1, invH2;
            computeInvScreenHomography(
                quadOrigin, basis.tU * size.x, basis.tV * size.y,
                frame.camRelViewProj, float2(float(width), float(height)),
                invH0, invH1, invH2);
            float2 dUvDx, dUvDy;
            let quadUv = clamp(
                solveScreenToPlaneUv(invH0, invH1, invH2, float2(tid.xy) + float2(0.5, 0.5), dUvDx, dUvDy),
                float2(0.0, 0.0), float2(1.0, 1.0));
            let st = frac(quadUv * size);
            let ao = evalBilinearCornerAo(unpackQuadCornerAoBits(q), quadUv);
            let texelGrid = (frac(st.x * 16.0) < 0.08) || (frac(st.y * 16.0) < 0.08);
            var uvAoCol = float3(st.x, st.y, ao);
            if (texelGrid)
            {
                uvAoCol *= 0.82;
            }
            outRgb = uvAoCol;
        }
        else
        {
            // Mode 9: WIREFRAME (perspective-correct edge distance in pixels).
            let secRel = float3((meta.sectionCoord - frame.camSectionAndSlots.xyz) * 16) - frame.camFracAndMaxDist.xyz;
            let pos = float3(unpackQuadPos(q));
            let size = float2(unpackQuadSize(q));
            let quadOrigin = secRel + pos + basis.originOffset;
            float3 invH0, invH1, invH2;
            computeInvScreenHomography(
                quadOrigin, basis.tU, basis.tV,
                frame.camRelViewProj, float2(float(width), float(height)),
                invH0, invH1, invH2);
            float2 dUvDx, dUvDy;
            let uvPlane = solveScreenToPlaneUv(invH0, invH1, invH2, float2(tid.xy) + float2(0.5, 0.5), dUvDx, dUvDy);
            let pxScaleU = max(length(float2(dUvDx.x, dUvDy.x)), 1.0e-5);
            let pxScaleV = max(length(float2(dUvDx.y, dUvDy.y)), 1.0e-5);
            let minSpanPx = min(size.x / pxScaleU, size.y / pxScaleV);
            let fade = saturate((minSpanPx - 2.0) / 3.0);
            let distU = min(uvPlane.x, size.x - uvPlane.x);
            let distV = min(uvPlane.y, size.y - uvPlane.y);
            let edgePx = min(distU / pxScaleU, distV / pxScaleV);
            let wire = (1.0 - smoothstep(0.0, 1.0, edgePx)) * fade;
            let pastel = lerp(float3(0.42, 0.44, 0.48), hashMaterialColor(primId), 0.55)
                * (0.55 + 0.45 * dirHintShade(dir));
            outRgb = lerp(pastel, float3(0.98, 0.98, 0.90), wire);
        }
    }
    else
    {
        let isDynamic = streamType == PRIM_STREAM_DYNAMIC_GENERAL;
        var gq = isDynamic
            ? uDynamicGeneralQuads[unpackPrimDynamicIndex(primId)]
            : uStaticGeneralQuads[uSectionMetas[unpackPrimOwnerSlot(primId)].generalQuadOffset + unpackPrimLocalIndex(primId)];
        var originCamRel = gq.origin;
        var edgeU = gq.edgeU;
        var edgeV = gq.edgeV;
        if (!isDynamic)
        {
            let slot = unpackPrimOwnerSlot(primId);
            let meta = uSectionMetas[slot];
            let secRel = float3((meta.sectionCoord - frame.camSectionAndSlots.xyz) * 16) - frame.camFracAndMaxDist.xyz;
            originCamRel = isGeneralCameraRelative(gq) ? gq.origin : (secRel + gq.origin);
            let lodTag = getGeneralLodProfileId(gq);
            if (lodTag == CUTOUT_LOD_VINE || lodTag == LOD_PROFILE_CROSS_CHAIN_1D)
            {
                evalVineLodStretch(frame, slot, gq, originCamRel, originCamRel, edgeU, edgeV);
            }
        }
        float3 invH0, invH1, invH2;
        computeInvScreenHomography(
            originCamRel, edgeU, edgeV,
            frame.camRelViewProj, float2(float(width), float(height)),
            invH0, invH1, invH2);
        float2 dUvDx, dUvDy;
        let uvC = clamp(
            solveScreenToPlaneUv(invH0, invH1, invH2, float2(tid.xy) + float2(0.5, 0.5), dUvDx, dUvDy),
            float2(0.0, 0.0), float2(1.0, 1.0));
        outRgb = evalGeneralQuadDebugColor(
            mode, gq, primId, revZ, uvC, dUvDx, dUvDy, isDynamic, false).rgb;
    }

    uOutColor[tid.xy] = float4(outRgb, 0.85);
    uOutDepth[tid.xy] = revZ;
}
