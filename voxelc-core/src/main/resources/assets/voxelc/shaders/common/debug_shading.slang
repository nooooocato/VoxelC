module debug_shading;

import common.config;
import common.v2_types;
import common.packing;
import common.shading_common;

// Shared debug view shading helpers used by both Pass 4c (debug_blit) and Pass 5 (raster_translucent)
// so debug modes are defined in a single place without duplicating mode branches across passes.

public float3 heatRamp(float t)
{
    let x = saturate(t);
    return saturate(float3(
        min(1.0, x * 2.5),
        x < 0.5 ? (x * 2.0) : (2.0 - x * 2.0),
        max(0.0, 1.0 - x * 2.5)
    ));
}

public float dirHintShade(uint dir)
{
    return dir == 2u ? 1.0 : (dir == 3u ? 0.5 : (dir <= 1u ? 0.6 : 0.8));
}

public float evalGeneralQuadWireframe(GeneralQuad gq, float2 uvC, float2 dUvDx, float2 dUvDy)
{
    let pxScaleU = max(length(float2(dUvDx.x, dUvDy.x)), 1.0e-5);
    let pxScaleV = max(length(float2(dUvDx.y, dUvDy.y)), 1.0e-5);
    let minSpanPx = min(rcp(pxScaleU), rcp(pxScaleV));
    let fade = saturate((minSpanPx - 0.5) / 1.5);
    var edgePx = min(min(uvC.x, 1.0 - uvC.x) / pxScaleU, min(uvC.y, 1.0 - uvC.y) / pxScaleV);
    if (isGeneralTriangle(gq))
    {
        let distDiag = max(0.0, 1.0 - uvC.x - uvC.y);
        let pxScaleDiag = max(length(float2(dUvDx.x + dUvDx.y, dUvDy.x + dUvDy.y)), 1.0e-5);
        edgePx = min(min(uvC.x / pxScaleU, uvC.y / pxScaleV), distDiag / pxScaleDiag);
    }
    return (1.0 - smoothstep(0.0, 1.0, edgePx)) * fade;
}

public float4 evalGeneralQuadDebugColor(
    uint mode,
    GeneralQuad gq,
    uint2 payload40,
    float fragDepth,
    float2 uvC,
    float2 dUvDx,
    float2 dUvDy,
    bool isDynamic,
    bool translucent)
{
    let dirHint = getGeneralNormalDirHint(gq);
    let normal = dirHint < 6u ? faceDirNormal(dirHint) : decodeOct16Normal((gq.packedLight >> 16u) & 0xFFFFu);
    let defaultAlpha = translucent ? 0.65 : 0.85;

    if (mode == DEBUG_MODE_WIREFRAME)
    {
        let wire = evalGeneralQuadWireframe(gq, uvC, dUvDx, dUvDy);
        let wireCol = isDynamic
            ? float3(1.00, 0.60, 0.25)
            : (isGeneralTriangle(gq) ? float3(1.00, 0.85, 0.20) : float3(0.35, 1.00, 0.65));
        if (translucent)
        {
            let fillCol = isDynamic ? float3(0.28, 0.42, 0.58) : float3(0.15, 0.55, 0.85);
            return float4(lerp(fillCol, wireCol, wire), lerp(0.30, 0.95, wire));
        }
        let shade = isDynamic ? entityDualLightShade(normal) : dirHintShade(dirHint);
        let baseCol = isDynamic
            ? float3(0.26, 0.34, 0.44)
            : lerp(float3(0.42, 0.44, 0.48), hashMaterialColor(payload40.x ^ (payload40.y * 2654435761u)), 0.55);
        let pastel = baseCol * (0.55 + 0.45 * shade);
        return float4(lerp(pastel, wireCol, wire), 0.85);
    }
    if (mode == DEBUG_MODE_NORMAL_MATERIAL)
    {
        return float4(normal * 0.5 + 0.5, defaultAlpha);
    }
    if (mode == DEBUG_MODE_REVERSED_Z_DEPTH)
    {
        let v = saturate(log2(1.0 + fragDepth * 128.0) / 7.0);
        return float4(v, v, v, defaultAlpha);
    }
    if (mode == DEBUG_MODE_UV_AO)
    {
        return float4(uvC.x, uvC.y, 1.0, defaultAlpha);
    }
    if (isDynamic)
    {
        let shade = entityDualLightShade(normal);
        return float4(float3(0.20, 0.82, 0.96) * shade, translucent ? 0.55 : 0.85);
    }
    let slot = unpackPayloadOwnerSlot(payload40.x, payload40.y);
    return float4(hashMaterialColor(slot * 2654435761u), translucent ? 0.55 : 0.85);
}
