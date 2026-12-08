module lighting_fog;

import common.config;
import common.v2_types;

// Unified directional shading, entity dual-light, vanilla fog, dynamic overlays,
// debug hash colors, and ACES filmic tone mapping (Spec 6.1).

public int3 faceNormalIvec(uint dir)
{
    switch (dir)
    {
        case 0u: return int3(1, 0, 0);
        case 1u: return int3(-1, 0, 0);
        case 2u: return int3(0, 1, 0);
        case 3u: return int3(0, -1, 0);
        case 4u: return int3(0, 0, 1);
        default: return int3(0, 0, -1);
    }
}

public float3 faceDirNormal(uint dir)
{
    return float3(faceNormalIvec(dir));
}

public float directionalShade(uint dir, ShadingUniforms uShading)
{
    switch (dir)
    {
        case 0u: return uShading.shadeXY.x;
        case 1u: return uShading.shadeXY.y;
        case 2u: return uShading.shadeXY.z;
        case 3u: return uShading.shadeXY.w;
        case 4u: return uShading.shadeZAndDepth.x;
        default: return uShading.shadeZAndDepth.y;
    }
}

public float directionalShadeFromNormal(float3 n, ShadingUniforms uShading)
{
    let n2 = n * n;
    let sx = n.x >= 0.0 ? uShading.shadeXY.x : uShading.shadeXY.y;
    let sy = n.y >= 0.0 ? uShading.shadeXY.z : uShading.shadeXY.w;
    let sz = n.z >= 0.0 ? uShading.shadeZAndDepth.x : uShading.shadeZAndDepth.y;
    return clamp(n2.x * sx + n2.y * sy + n2.z * sz, uShading.shadeZAndDepth.w, 1.0);
}

// Exact Minecraft 26.3 light.glsl minecraft_mix_light formula for dynamic entities
// (Overworld light1.y = +1.0; Nether light1.y = -1.0 from below).
public float entityDualLightShade(float3 n, bool netherLight = false)
{
    let light0 = normalize(float3(0.2, 1.0, -0.7));
    let light1 = netherLight
        ? normalize(float3(-0.2, -1.0, 0.7))
        : normalize(float3(-0.2, 1.0, 0.7));
    let d0 = max(0.0, dot(n, light0));
    let d1 = max(0.0, dot(n, light1));
    return min(1.0, (d0 + d1) * 0.6 + 0.4);
}

public float linearFogValue(float dist, float fogStart, float fogEnd)
{
    if (dist <= fogStart)
    {
        return 0.0;
    }
    if (dist >= fogEnd)
    {
        return 1.0;
    }
    let span = max(fogEnd - fogStart, 1e-4);
    return saturate((dist - fogStart) / span);
}

// Matches Minecraft 26.3 fog.glsl: spherical distance for environmental fog,
// cylindrical max(length(xz), abs(y)) distance for render-distance fog.
// Bit-exact squared-distance early-out: since cylindricalDist <= sphericalDist always,
// sphSq <= min(envStart, renderStart)^2 guarantees fogFactor == 0 while bypassing 2x MUFU.RSQ + 2x FDiv.
public float3 applyVanillaFog(float3 rgb, float3 camRelPos, ShadingUniforms uShading)
{
    let fogAlphaF = uShading.fogColor.a;
    let sphSq = dot(camRelPos, camRelPos);
    let minStart = min(uShading.fogDistances.x, uShading.fogDistances.z);
    if ((fogAlphaF <= 0.0) | ((minStart > 0.0) & (sphSq <= minStart * minStart)))
    {
        return rgb;
    }
    let sphericalDist = sqrt(sphSq);
    let cylindricalDist = max(length(camRelPos.xz), abs(camRelPos.y));
    let envFog = fast_half(linearFogValue(sphericalDist, uShading.fogDistances.x, uShading.fogDistances.y));
    let renderFog = fast_half(linearFogValue(cylindricalDist, uShading.fogDistances.z, uShading.fogDistances.w));
    let fogFactor = max(envFog, renderFog);
    let fogRgb = fast_half3(uShading.fogColor.rgb);
    let fogAlpha = fast_half(fogAlphaF);
    return float3(lerp(fast_half3(rgb), fogRgb, fogFactor * fogAlpha));
}

// Stream 2 overlayFlags: bit 0 HURT_FLASH, bit 1 WHITE_FLASH, bit 2 ENCHANT_GLINT;
// whiteFlashIntensity [3:0] = GeneralQuad.auxFlags[23:20] white-flash intensity 0..15 (Spec 2.4).
public float3 applyDynamicOverlay(
    float3 color,
    uint overlayFlags,
    uint whiteFlashIntensity,
    float elapsedSeconds)
{
    var result = color;
    if ((overlayFlags & 0x1u) != 0u)
    {
        // Exact MC 26.3 OverlayTexture hurt flash (v < 8): ARGB 0xB2FF0000 (a = 178/255 -> 77/255 toward red).
        result = lerp(result, float3(1.0, 0.0, 0.0), 77.0 / 255.0);
    }
    else if ((overlayFlags & 0x2u) != 0u)
    {
        // Exact MC 26.3 OverlayTexture white flash (v >= 8): aByte = floor((1 - (u/15)*0.75) * 255).
        let u = float(whiteFlashIntensity & 0xFu);
        let overlayAlpha = floor((1.0 - u * (0.75 / 15.0)) * 255.0) * (1.0 / 255.0);
        result = lerp(float3(1.0, 1.0, 1.0), result, overlayAlpha);
    }
    if ((overlayFlags & 0x4u) != 0u)
    {
        let pulse = 0.25 + 0.15 * sin(elapsedSeconds * 4.0);
        result = saturate(result + float3(0.55, 0.20, 0.90) * pulse);
    }
    return result;
}

public float3 hashMaterialColor(uint materialId)
{
    uint h = materialId * 747796405u + 2891336453u;
    h = ((h >> ((h >> 28u) + 4u)) ^ h) * 277803737u;
    h = (h >> 22u) ^ h;
    return float3(
        float(h & 0xFFu),
        float((h >> 8u) & 0xFFu),
        float((h >> 16u) & 0xFFu)
    ) * (1.0 / 255.0);
}

public float3 acesFilmicToneMap(float3 x)
{
    let a = 2.51;
    let b = 0.03;
    let c = 2.43;
    let d = 0.59;
    let e = 0.14;
    return saturate((x * (a * x + b)) / (x * (c * x + d) + e));
}
