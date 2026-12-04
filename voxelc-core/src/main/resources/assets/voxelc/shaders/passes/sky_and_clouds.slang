module sky_and_clouds;

import common.config;
import common.v2_types;
import common.sky_types;
import common.shading_common;

// Dedicated GPU skybox (Overworld/End/Nether) + 2D/3D cloud raymarch compute pass.
// Executes after blit_voxel + blit_general and before raster_translucent so clouds occlude
// behind closer mountains while water and stained glass blend cleanly over both sky and clouds.

[[vk::binding(0, 0)]] StructuredBuffer<FrameUniforms> uFrame;
[[vk::binding(1, 0)]] StructuredBuffer<ShadingUniforms> uShading;
[[vk::binding(2, 0)]] StructuredBuffer<SkyAndCloudUniforms> uSkyCloud;
[[vk::binding(3, 0)]] RWTexture2D<float4> uOutColor;
[[vk::binding(4, 0)]] RWTexture2D<float> uOutDepth;

[[vk::binding(0, 1)]] Sampler2D<float4> g_Textures[];

float4 sampleBindlessLevel(uint slot, float2 uv)
{
    if (slot == SKY_NO_TEX_SLOT)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    return g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uv, 0.0);
}

bool sampleCloudCellSolid(uint slot, int2 cellCoord, int2 texDim)
{
    if (slot == SKY_NO_TEX_SLOT || texDim.x <= 0 || texDim.y <= 0)
    {
        return false;
    }
    int wx = ((cellCoord.x % texDim.x) + texDim.x) % texDim.x;
    int wz = ((cellCoord.y % texDim.y) + texDim.y) % texDim.y;
    float2 uv = (float2(wx, wz) + 0.5) / float2(texDim);
    float alpha = g_Textures[NonUniformResourceIndex(slot)].SampleLevel(uv, 0.0).a;
    return alpha > 0.04;
}

float3 reconstructViewRay(float4x4 invCamRelViewProj, float2 ndcXY, float revZ, out float3 hitCamRel)
{
    float4 hNear = mul(invCamRelViewProj, float4(ndcXY, 1.0, 1.0));
    float4 hFar = mul(invCamRelViewProj, float4(ndcXY, 0.001, 1.0));
    float3 pNear = hNear.xyz * rcp(max(abs(hNear.w), 1e-6)) * (hNear.w < 0.0 ? -1.0 : 1.0);
    float3 pFar = hFar.xyz * rcp(max(abs(hFar.w), 1e-6)) * (hFar.w < 0.0 ? -1.0 : 1.0);
    if (revZ > 0.0)
    {
        float4 hHit = mul(invCamRelViewProj, float4(ndcXY, revZ, 1.0));
        hitCamRel = hHit.xyz * rcp(max(abs(hHit.w), 1e-6)) * (hHit.w < 0.0 ? -1.0 : 1.0);
    }
    else
    {
        hitCamRel = float3(0.0, 0.0, 0.0);
    }
    return normalize(pFar - pNear);
}

uint hashUint3(uint3 v)
{
    uint h = v.x * 0x27d4eb2du ^ v.y * 0x165667b1u ^ v.z * 0x9e3779b1u;
    h ^= h >> 15u;
    h *= 0x85ebca6bu;
    h ^= h >> 13u;
    return h;
}

float evalStarsMask(float3 rd, SkyAndCloudUniforms sky)
{
    float starBright = sky.starRightAndBright.w;
    if (starBright <= 0.001 || rd.y <= -0.05)
    {
        return 0.0;
    }
    float3 localDir = float3(
        dot(rd, sky.starRightAndBright.xyz),
        dot(rd, sky.starUpAndHorizon.xyz),
        dot(rd, sky.starFwdAndFlags.xyz));
    float3 absDir = abs(localDir);
    float maxAxis = max(absDir.x, max(absDir.y, absDir.z));
    float3 cube = localDir * rcp(max(maxAxis, 1e-5));

    uint faceId = 0u;
    float2 uv = float2(0.0, 0.0);
    if (absDir.x >= absDir.y && absDir.x >= absDir.z)
    {
        faceId = localDir.x >= 0.0 ? 0u : 1u;
        uv = cube.yz;
    }
    else if (absDir.y >= absDir.x && absDir.y >= absDir.z)
    {
        faceId = localDir.y >= 0.0 ? 2u : 3u;
        uv = cube.xz;
    }
    else
    {
        faceId = localDir.z >= 0.0 ? 4u : 5u;
        uv = cube.xy;
    }

    float gridScale = 44.0;
    float2 gridPos = (uv * 0.5 + 0.5) * gridScale;
    int2 cell = int2(floor(gridPos));
    uint h = hashUint3(uint3(uint(cell.x), uint(cell.y), faceId));
    if ((h & 31u) != 0u)
    {
        return 0.0;
    }
    float2 center = float2(float((h >> 8u) & 255u), float((h >> 16u) & 255u)) / 255.0;
    center = 0.25 + center * 0.5;
    float2 delta = frac(gridPos) - center;
    float radius = 0.08 + float((h >> 5u) & 7u) * 0.015;
    float mask = step(dot(delta, delta), radius * radius);
    float horizonFade = smoothstep(-0.02, 0.25, rd.y);
    return mask * horizonFade * starBright;
}

float4 sampleCelestialBillboard(
    float3 rd,
    float3 dir,
    float3 orthoAxis,
    float halfExtent,
    float4 uvRect,
    uint celestialsSlot)
{
    if (celestialsSlot == SKY_NO_TEX_SLOT || halfExtent <= 0.0)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    float cosTheta = dot(rd, dir);
    if (cosTheta <= 0.0)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    float3 rawRight = cross(orthoAxis, dir);
    float rightLenSq = dot(rawRight, rawRight);
    if (rightLenSq < 1e-6)
    {
        float3 fallbackAxis = abs(dir.x) < 0.9 ? float3(1.0, 0.0, 0.0) : float3(0.0, 1.0, 0.0);
        rawRight = cross(fallbackAxis, dir);
        rightLenSq = dot(rawRight, rawRight);
    }
    float3 right = rawRight * rsqrt(max(rightLenSq, 1e-12));
    float3 up = cross(dir, right);
    float3 proj = rd * rcp(cosTheta) - dir;
    float2 localUv = float2(dot(proj, right), dot(proj, up)) * rcp(halfExtent) * 0.5 + 0.5;
    if (localUv.x < 0.0 || localUv.x > 1.0 || localUv.y < 0.0 || localUv.y > 1.0)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    float2 atlasUv = lerp(uvRect.xy, uvRect.zw, localUv);
    return sampleBindlessLevel(celestialsSlot, atlasUv);
}

float3 evaluateOverworldSky(float3 rd, SkyAndCloudUniforms sky, ShadingUniforms shading)
{
    float fogSkyEnd = max(shading.fogAndSky.x, 1.0);
    float3 fogRgb = shading.fogColor.rgb;
    float3 skyRgb = sky.skyColorAndMode.rgb;
    uint flags = asuint(sky.starFwdAndFlags.w);

    float3 col;
    if (rd.y >= 0.0)
    {
        float rCyl = min(16.0 * rcp(max(rd.y, 1e-4)), 512.0);
        float skyFog = saturate(rCyl * rcp(fogSkyEnd));
        col = lerp(skyRgb, fogRgb, skyFog);
    }
    else if ((flags & SKY_FLAG_DARK_DISC) != 0u)
    {
        float rCyl = min(16.0 * rcp(max(-rd.y, 1e-4)), 512.0);
        float voidFog = saturate(rCyl * rcp(fogSkyEnd));
        col = lerp(float3(0.0, 0.0, 0.0), fogRgb, voidFog);
    }
    else
    {
        col = fogRgb;
    }

    // Twilight / dawn horizon fan glow centered on sun azimuth.
    if (sky.sunriseColor.a > 0.001)
    {
        float3 sunH = float3(sky.sunDirAndRain.x, 0.0, sky.sunDirAndRain.z);
        float sunLen = length(sunH);
        if (sunLen > 1e-4)
        {
            float rdHorizLenSq = dot(rd.xz, rd.xz);
            if (rdHorizLenSq > 1e-8)
            {
                float2 rdH = rd.xz * rsqrt(rdHorizLenSq);
                float azim = saturate(dot(rdH, sunH.xz * rcp(sunLen)));
                float elev = saturate(1.0 - abs(rd.y) * 2.4);
                if (azim > 1e-5 && elev > 1e-5)
                {
                    float fan = pow(azim, 1.6) * pow(elev, 1.8) * sky.sunriseColor.a;
                    col = lerp(col, sky.sunriseColor.rgb, fan);
                }
            }
        }
    }

    float weatherAtten = saturate(1.0 - sky.sunDirAndRain.w);
    float horizonVis = smoothstep(-0.08, 0.08, rd.y);
    float starVis = evalStarsMask(rd, sky);
    col += float3(starVis, starVis, starVis) * horizonVis;

    float3 orthoRef = sky.starRightAndBright.xyz;
    float4 sunSample = sampleCelestialBillboard(
        rd, sky.sunDirAndRain.xyz, orthoRef, sky.cloudGeomParams.z, sky.sunUvRect, sky.texSlots.x);
    col += sunSample.rgb * (sunSample.a * weatherAtten * horizonVis);

    float4 moonSample = sampleCelestialBillboard(
        rd, sky.moonDirAndPhase.xyz, orthoRef, sky.cloudGeomParams.w, sky.moonUvRect, sky.texSlots.x);
    col += moonSample.rgb * (moonSample.a * weatherAtten * horizonVis);

    return col;
}

float3 evaluateEndSky(float3 rd, SkyAndCloudUniforms sky)
{
    float3 absDir = abs(rd);
    float maxAxis = max(absDir.x, max(absDir.y, absDir.z));
    float3 cube = rd * rcp(max(maxAxis, 1e-5));
    float2 faceUv;
    if (absDir.x >= absDir.y && absDir.x >= absDir.z)
    {
        faceUv = cube.yz * 0.5 + 0.5;
    }
    else if (absDir.y >= absDir.x && absDir.y >= absDir.z)
    {
        faceUv = cube.xz * 0.5 + 0.5;
    }
    else
    {
        faceUv = cube.xy * 0.5 + 0.5;
    }
    float2 tiledUv = frac(faceUv * 16.0);
    float3 col = sampleBindlessLevel(sky.texSlots.y, tiledUv).rgb * (40.0 / 255.0);

    float flash = sky.cloudGridAndDist.w;
    if (flash > 1e-5)
    {
        float4 flashSample = sampleCelestialBillboard(
            rd, sky.endFlashDirAndSunAngle.xyz, float3(0.0, 1.0, 0.0), 0.60, sky.endFlashUvRect, sky.texSlots.x);
        col += flashSample.rgb * (flashSample.a * flash);
    }
    return col;
}

float4 marchCloudLayer(float3 rd, float opaqueDist, SkyAndCloudUniforms sky, ShadingUniforms shading)
{
    uint flags = asuint(sky.starFwdAndFlags.w);
    if ((flags & SKY_FLAG_CLOUDS_ENABLED) == 0u || sky.cloudColor.a <= 0.001 || sky.texSlots.z == SKY_NO_TEX_SLOT)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }

    bool isFancy = (flags & SKY_FLAG_CLOUDS_FANCY) != 0u;
    float yBot = sky.cloudParams.x - sky.cloudParams.y;
    float thickness = isFancy ? max(sky.cloudGeomParams.y, 0.1) : 0.05;
    float yTop = yBot + thickness;
    float maxDist = min(opaqueDist, max(sky.cloudGridAndDist.z, 1.0));

    float tMin = 0.0;
    float tMax = maxDist;
    if (abs(rd.y) < 1e-5)
    {
        if (0.0 < yBot || 0.0 > yTop)
        {
            return float4(0.0, 0.0, 0.0, 0.0);
        }
    }
    else
    {
        float invY = rcp(rd.y);
        float t0 = yBot * invY;
        float t1 = yTop * invY;
        tMin = max(0.0, min(t0, t1));
        tMax = min(tMax, max(t0, t1));
    }
    if (tMin >= tMax)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }

    float cellSize = max(sky.cloudGeomParams.x, 1.0);
    int2 texDim = int2(int(sky.cloudGridAndDist.x + 0.5), int(sky.cloudGridAndDist.y + 0.5));
    float2 cloudOriginTexels = sky.cloudParams.zw;

    // Flat (FAST) mode: single-plane intersection at yBot.
    if (!isFancy)
    {
        float2 pXZ = (rd.xz * tMin) * rcp(cellSize) + cloudOriginTexels;
        int2 cXZ = int2(floor(pXZ));
        if (!sampleCloudCellSolid(sky.texSlots.z, cXZ, texDim))
        {
            return float4(0.0, 0.0, 0.0, 0.0);
        }
        float fogVal = saturate(tMin * rcp(max(shading.fogAndSky.y, 1.0)));
        return float4(sky.cloudColor.rgb, sky.cloudColor.a * (1.0 - fogVal));
    }

    // Fancy 3D clouds: 2D DDA through 12x4x12 cloud grid slab [tMin, tMax].
    float2 posGrid = (rd.xz * tMin) * rcp(cellSize) + cloudOriginTexels;
    int2 cell = int2(floor(posGrid));
    float entryY = rd.y * tMin;
    bool hit = false;
    float hitT = tMin;
    float shade = 1.0;

    if (sampleCloudCellSolid(sky.texSlots.z, cell, texDim))
    {
        hit = true;
        if (tMin > 1e-4)
        {
            shade = entryY >= (yBot + thickness * 0.5) ? 1.0 : 0.7;
        }
        else
        {
            // Camera inside cloud cell: find interior exit face or use top tint above bottom.
            shade = 1.0;
        }
    }
    else
    {
        float2 rayXZ = rd.xz * rcp(cellSize);
        int2 stepDir = int2(rayXZ.x >= 0.0 ? 1 : -1, rayXZ.y >= 0.0 ? 1 : -1);
        float2 tDelta = float2(
            abs(rayXZ.x) > 1e-7 ? abs(rcp(rayXZ.x)) : 1e20,
            abs(rayXZ.y) > 1e-7 ? abs(rcp(rayXZ.y)) : 1e20);
        float2 fracCell = posGrid - float2(cell);
        float2 distToNext = float2(
            stepDir.x > 0 ? (1.0 - fracCell.x) : fracCell.x,
            stepDir.y > 0 ? (1.0 - fracCell.y) : fracCell.y);
        float2 tNext = tMin + distToNext * tDelta;

        [loop]
        for (int stepIdx = 0; stepIdx < 48; ++stepIdx)
        {
            bool xFirst = tNext.x < tNext.y;
            float nextT = xFirst ? tNext.x : tNext.y;
            if (nextT >= tMax)
            {
                break;
            }
            if (xFirst)
            {
                cell.x += stepDir.x;
                tNext.x += tDelta.x;
            }
            else
            {
                cell.y += stepDir.y;
                tNext.y += tDelta.y;
            }
            if (sampleCloudCellSolid(sky.texSlots.z, cell, texDim))
            {
                hit = true;
                hitT = nextT;
                shade = xFirst ? 0.9 : 0.8;
                break;
            }
        }
    }

    if (!hit)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    float fogVal = saturate(hitT * rcp(max(shading.fogAndSky.y, 1.0)));
    return float4(sky.cloudColor.rgb * shade, sky.cloudColor.a * (1.0 - fogVal));
}

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void skyAndCloudsMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame[0];
    let sky = uSkyCloud[0];
    let shading = uShading[0];

    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    let skyMode = asuint(sky.skyColorAndMode.w);
    if (skyMode == SKY_MODE_DISABLED || tid.x >= width || tid.y >= height)
    {
        return;
    }

    let opaqueRevZ = uOutDepth[tid.xy];
    let isSky = opaqueRevZ <= 0.0;
    let flags = asuint(sky.starFwdAndFlags.w);
    let cloudsEnabled = (flags & SKY_FLAG_CLOUDS_ENABLED) != 0u
        && sky.cloudColor.a > 0.001
        && sky.texSlots.z != SKY_NO_TEX_SLOT;

    if (!cloudsEnabled && !WaveActiveAnyTrue(isSky))
    {
        return;
    }
    if (!isSky && !cloudsEnabled)
    {
        return;
    }

    let ndcXY = ((float2(tid.xy) + 0.5) / float2(float(width), float(height))) * 2.0 - 1.0;
    float3 hitCamRel;
    let rd = reconstructViewRay(sky.invCamRelViewProj, ndcXY, opaqueRevZ, hitCamRel);
    let opaqueDist = isSky ? 1e6 : length(hitCamRel);

    var cloud = float4(0.0, 0.0, 0.0, 0.0);
    if (cloudsEnabled)
    {
        cloud = marchCloudLayer(rd, opaqueDist, sky, shading);
    }

    if (isSky)
    {
        var skyRgb = shading.fogColor.rgb;
        if (skyMode == SKY_MODE_OVERWORLD)
        {
            skyRgb = evaluateOverworldSky(rd, sky, shading);
        }
        else if (skyMode == SKY_MODE_END)
        {
            skyRgb = evaluateEndSky(rd, sky);
        }
        var bgColor = float4(skyRgb, 1.0);
        if (cloud.a > 0.001)
        {
            bgColor.rgb = lerp(bgColor.rgb, cloud.rgb, cloud.a);
        }
        uOutColor[tid.xy] = bgColor;
    }
    else if (cloud.a > 0.001)
    {
        var prev = uOutColor[tid.xy];
        prev.rgb = lerp(prev.rgb, cloud.rgb, cloud.a);
        uOutColor[tid.xy] = prev;
    }
}
