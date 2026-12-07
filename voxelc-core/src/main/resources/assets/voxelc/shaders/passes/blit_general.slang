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
[[vk::binding(2, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(3, 1)]] RWTexture2D<float> uOutDepth;

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void blitGeneralMain(uint3 tid : SV_DispatchThreadID)
{
    let viewportAndTiles = uFrame[0].viewportAndTiles;
    let width = viewportAndTiles.x;
    let height = viewportAndTiles.y;
    let inBounds = (tid.x < width && tid.y < height);

    var isGeneralPixel = false;
    uint64_t packed = 0ULL;
    uint2 payload40 = uint2(0u, 0u);
    if (inBounds)
    {
        let tileIdx = (tid.y >> kTileHShift) * viewportAndTiles.z + (tid.x >> kTileWShift);
        if (hasTileGeneralFlag(uTileTotalCounts[tileIdx]))
        {
            packed = readVisPixel(uVisBuffer, tid.xy, width);
            if (!isSkyVis(packed))
            {
                payload40 = unpackVisPayload40(packed);
                let streamType = unpackPayloadStreamType(payload40.y);
                isGeneralPixel = (streamType == PRIM_STREAM_STATIC_GENERAL || streamType == PRIM_STREAM_DYNAMIC_GENERAL);
                if (isGeneralPixel
                    && (uFrame[0].binAndDebug.z & FRAME_FLAG_VANILLA_SOLID_FALLBACK) != 0u
                    && unpackVisRevZ(packed) < uOutDepth[tid.xy])
                {
                    isGeneralPixel = false;
                }
            }
        }
    }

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

    let uniformPrim = WaveActiveAllEqual(payload40.x) && WaveActiveAllEqual(payload40.y);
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
    let uv = solveScreenToPlaneUv(
        invH.row0, invH.row1, invH.row2,
        float2(float(tid.x) + 0.5, float(tid.y) + 0.5), duvDx, duvDy);

    let gq = resolved.gq;
    GeneralQuadPixelInput pixel = {
        uv,
        duvDx,
        duvDy,
        resolved.originCamRel + gq.edgeU * uv.x + gq.edgeV * uv.y,
        gq.origin + gq.edgeU * uv.x + gq.edgeV * uv.y
    };
    let matBinding = resolveGeneralMaterialBinding(gq, uMaterials);
    let shaded = shadeGeneralQuadPixelCore(
        resolved,
        pixel,
        EngineFrameShadingEnv(),
        BindlessAlbedoSampler<TieredBindlessMode>(matBinding),
        OpaqueAndCutoutLayerPolicy());

    uOutColor[tid.xy] = float4(shaded.rgb, 1.0);
    uOutDepth[tid.xy] = unpackVisRevZ(packed);
}
