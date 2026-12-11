module blit_general;

import common.config;
import common.v2_types;
import common.visibility;
import common.quad_math;
import common.material_eval;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Pass 4b: Shaded blit for Stream 1 (static general) & Stream 2 (dynamic general)
// using persistent Set 0 globals, minimal Set 1 push bindings, and Dual-Tier bindless Set 2.

[[vk::binding(0, 1)]] VisBufferRO uVisBuffer;
[[vk::binding(1, 1)]] StructuredBuffer<uint> uTileTotalCounts;
[[vk::binding(2, 1)]] StructuredBuffer<TileMeta> uTileMeta;
[[vk::binding(3, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(4, 1)]] RWTexture2D<float> uOutDepth;

[shader("compute")]
[numthreads(64, 1, 1)]
void blitGeneralMain(uint3 wgid : SV_GroupID, uint gtid : SV_GroupIndex)
{
    let frame = uFrame;
    let viewportAndTiles = frame.viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let localCoord = swizzleQuad8x4(gtid);
    let isHandRoi = (frame.binAndDebug.z & FRAME_FLAG_TILE_ROI_ACTIVE) != 0u;

    uint px;
    uint py;
    bool inBounds;
    var uniformGeneralTile = false;
    uint2 payload40 = uint2(0u, 0u);
    float revZ = 0.0;
    var isGeneralPixel = false;

    if (isHandRoi)
    {
        let roi = decodeFrameTileRoi(frame);
        px = (roi.x << kTileWShift) + (wgid.x << 3u) + localCoord.x;
        py = (roi.y << kTileHShift) + (wgid.y << 3u) + localCoord.y;
        let maxPx = min(width, (roi.z + 1u) << kTileWShift);
        let maxPy = min(height, (roi.w + 1u) << kTileHShift);
        inBounds = (px < maxPx && py < maxPy);
        if (inBounds)
        {
            let tileIdx = (py >> kTileHShift) * viewportAndTiles.z + (px >> kTileWShift);
            if (hasTileGeneralFlag(uTileTotalCounts[tileIdx]))
            {
                let packed = readVisPixel(uVisBuffer, uint2(px, py), width);
                if (!isSkyVis(packed))
                {
                    payload40 = unpackVisPayload40(packed);
                    let streamType = unpackPayloadStreamType(payload40.y);
                    isGeneralPixel = (streamType == PRIM_STREAM_STATIC_GENERAL || streamType == PRIM_STREAM_DYNAMIC_GENERAL);
                    revZ = unpackVisRevZ(packed);
                }
            }
        }
    }
    else
    {
        let totalTiles8 = ((width + 7u) >> 3u) * ((height + 7u) >> 3u);
        let tileMeta = uTileMeta[totalTiles8 + wgid.x];
        let tile8x8 = unpackTileMetaCoord8x8(tileMeta);
        px = (tile8x8.x << 3u) + localCoord.x;
        py = (tile8x8.y << 3u) + localCoord.y;
        inBounds = (px < width && py < height);
        uniformGeneralTile = isTileMetaUniformGeneral(tileMeta);
        if (inBounds)
        {
            if (uniformGeneralTile)
            {
                payload40 = uint2(tileMeta.uniformPayloadLo32, unpackTileMetaPayloadHi8(tileMeta));
                isGeneralPixel = true;
            }
            else
            {
                let packed = readVisPixel(uVisBuffer, uint2(px, py), width);
                if (!isSkyVis(packed))
                {
                    payload40 = unpackVisPayload40(packed);
                    let streamType = unpackPayloadStreamType(payload40.y);
                    isGeneralPixel = (streamType == PRIM_STREAM_STATIC_GENERAL || streamType == PRIM_STREAM_DYNAMIC_GENERAL);
                    revZ = unpackVisRevZ(packed);
                    if (isGeneralPixel
                        && (frame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
                        && revZ < uOutDepth[uint2(px, py)])
                    {
                        isGeneralPixel = false;
                    }
                }
            }
        }
    }

    let pixelCoord = uint2(px, py);

    if (!WaveActiveAnyTrue(isGeneralPixel))
    {
        return;
    }
    if (!isGeneralPixel)
    {
        return;
    }

    let viewportSize = float2(float(width), float(height));
    ResolvedGeneralQuad resolved;
    ScreenInvHomography invH;

    let uniformPrim = uniformGeneralTile
        || (WaveActiveAllEqual(payload40.x) && WaveActiveAllEqual(payload40.y));
    if (!uniformPrim || WaveIsFirstLane())
    {
        resolved = resolveGeneralQuadAndInvH(payload40, viewportSize, invH);
    }
    if (uniformPrim)
    {
        waveBroadcastResolvedQuad(resolved, invH);
    }

    float2 duvDx;
    float2 duvDy;
    let rawUv = solveScreenToPlaneUv(
        invH.row0, invH.row1, invH.row2,
        float2(float(px) + 0.5, float(py) + 0.5), duvDx, duvDy);
    let uv = clamp(rawUv, float2(0.0, 0.0), float2(0.9999, 0.9999));

    let gq = resolved.gq;
    let camRelPos = resolved.originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y;
    if (uniformGeneralTile)
    {
        let clipHit = mul(frame.camRelViewProj, float4(camRelPos, 1.0));
        revZ = clamp(clipHit.z / max(clipHit.w, 1e-6), 0.0, 1.0);
        let biasTier = getGeneralDepthBiasTier(gq);
        if (biasTier != 0u)
        {
            revZ = clamp(revZ * (1.0 + float(biasTier) * 5e-4), 0.0, 1.0);
        }
        if ((frame.binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
            && revZ < uOutDepth[pixelCoord])
        {
            return;
        }
    }

    GeneralQuadPixelInput pixel = {
        uv,
        duvDx,
        duvDy,
        camRelPos,
        gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y
    };
    let matBinding = resolveGeneralMaterialBinding(gq, uMaterials);
    let shaded = shadeGeneralQuadPixelCore(
        resolved,
        pixel,
        EngineFrameShadingEnv(),
        BindlessAlbedoSampler<TieredBindlessMode>(matBinding),
        OpaqueAndCutoutLayerPolicy());

    uOutColor[pixelCoord] = float4(shaded.rgb, 1.0);
    uOutDepth[pixelCoord] = revZ;
}
