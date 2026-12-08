module sky_and_clouds;

import common.config;
import common.v2_types;
import common.sky_types;
import common.shading_common;
import common.frame_bindings;
import common.bindless_bindings;

// Dedicated GPU skybox (Overworld/End/Nether) + 2D/3D cloud raymarch compute pass.
// Executes after blit_voxel + blit_general and before raster_translucent so clouds occlude
// behind closer mountains while water and stained glass blend cleanly over both sky and clouds.

[[vk::binding(0, 1)]] StructuredBuffer<uint> uTileCounts;
[[vk::binding(1, 1)]] Sampler2D<float> uOutDepth;
[[vk::binding(2, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(3, 1)]] RWTexture2D<uint2> uCloudLayer;

static const float kCloudAlphaThreshold = 0.04;
static const float kInvProjMinAbsW = 1e-6;
static const float kRayFarRevZ = 0.001;
static const float kMinAlphaVisible = 0.001;
static const float kOpaqueSkyFallbackDist = 1e6;

static const float kStarMinDirY = -0.05;
static const float kStarGridScale = 44.0;
static const uint kStarCellHashMask = 31u;
static const float kStarMinRadius = 0.08;
static const float kStarRadiusStep = 0.015;
static const float kStarFadeLow = -0.02;
static const float kStarFadeHigh = 0.25;

static const float kHorizonFadeLow = -0.08;
static const float kHorizonFadeHigh = 0.08;
static const float kSkyFloorHeight = 16.0;
static const float kSkyMaxCylDist = 512.0;
static const float kTwilightElevScale = 2.4;
static const float kTwilightAzimPow = 1.6;
static const float kTwilightElevPow = 1.8;

static const float kEndSkyTileScale = 16.0;
static const float kEndSkyTint = 40.0 / 255.0;
static const float kEndFlashHalfExtent = 0.60;

static const float kCloudShadeTop = 1.0;
static const float kCloudShadeBottom = 0.7;
static const float kCloudShadeSideX = 0.9;
static const float kCloudShadeSideZ = 0.8;
static const float kCloudInteriorEps = 1e-4;
static const float kCloudAxisEps = 1e-5;
static const float kCloudRayInf = 1e20;
static const int kCloudMaxDdaSteps = 128;

float4 sampleBindlessLevel(uint slot, float2 uv)
{
    if (slot == SKY_NO_TEX_SLOT)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    // sky.texSlots is a dispatch-uniform UBO constant; omit NonUniformResourceIndex to avoid driver waterfalling.
    return g_Textures[slot].SampleLevel(uv, 0.0);
}

// Relies on SkyAndCloudExtractor forcing VK_SAMPLER_ADDRESS_MODE_REPEAT (nearestRepeat) on voxelc:sky/clouds
// so the 128-step cloud DDA uses a single FMA with hoisted invTexDim instead of 4 integer modulos + FDiv per step.
bool sampleCloudCellSolid(uint slot, int2 cellCoord, float2 invTexDim)
{
    float2 uv = (float2(cellCoord) + 0.5) * invTexDim;
    float alpha = g_Textures[slot].SampleLevel(uv, 0.0).a;
    return alpha > kCloudAlphaThreshold;
}

float3 perspectiveDivideSafe(float4 h)
{
    return h.xyz * rcp(max(abs(h.w), kInvProjMinAbsW)) * (h.w < 0.0 ? -1.0 : 1.0);
}

float3 reconstructViewRay(float4x4 invCamRelViewProj, float2 ndcXY, float revZ, out float3 hitCamRel)
{
    float4 base = mul(invCamRelViewProj, float4(ndcXY, 0.0, 1.0));
    float4 colZ = float4(
        invCamRelViewProj[0][2],
        invCamRelViewProj[1][2],
        invCamRelViewProj[2][2],
        invCamRelViewProj[3][2]);
    float3 pNear = perspectiveDivideSafe(base + colZ);
    float3 pFar = perspectiveDivideSafe(base + colZ * kRayFarRevZ);
    hitCamRel = revZ > 0.0 ? perspectiveDivideSafe(base + colZ * revZ) : float3(0.0, 0.0, 0.0);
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
    float horizonY = rd.y - sky.starUpAndHorizon.w;
    if (starBright <= kMinAlphaVisible || horizonY <= kStarMinDirY)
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

    float2 gridPos = (uv * 0.5 + 0.5) * kStarGridScale;
    int2 cell = int2(floor(gridPos));
    uint h = hashUint3(uint3(uint(cell.x), uint(cell.y), faceId));
    if ((h & kStarCellHashMask) != 0u)
    {
        return 0.0;
    }
    float2 center = float2(float((h >> 8u) & 255u), float((h >> 16u) & 255u)) / 255.0;
    center = 0.25 + center * 0.5;
    float2 delta = frac(gridPos) - center;
    float radius = kStarMinRadius + float((h >> 5u) & 7u) * kStarRadiusStep;
    float mask = step(dot(delta, delta), radius * radius);
    float horizonFade = smoothstep(kStarFadeLow, kStarFadeHigh, horizonY);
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

    float horizonRdY = rd.y - sky.starUpAndHorizon.w;
    float3 col;
    if (horizonRdY >= 0.0)
    {
        float rCyl = min(kSkyFloorHeight * rcp(max(horizonRdY, kCloudInteriorEps)), kSkyMaxCylDist);
        float skyFog = saturate(rCyl * rcp(fogSkyEnd));
        col = lerp(skyRgb, fogRgb, skyFog);
    }
    else if ((flags & SKY_FLAG_DARK_DISC) != 0u)
    {
        float rCyl = min(kSkyFloorHeight * rcp(max(-horizonRdY, kCloudInteriorEps)), kSkyMaxCylDist);
        float voidFog = saturate(rCyl * rcp(fogSkyEnd));
        col = lerp(float3(0.0, 0.0, 0.0), fogRgb, voidFog);
    }
    else
    {
        col = fogRgb;
    }

    // Twilight / dawn horizon fan glow centered on sun azimuth.
    if (sky.sunriseColor.a > kMinAlphaVisible)
    {
        float3 sunH = float3(sky.sunDirAndRain.x, 0.0, sky.sunDirAndRain.z);
        float sunLen = length(sunH);
        if (sunLen > kCloudInteriorEps)
        {
            float rdHorizLenSq = dot(rd.xz, rd.xz);
            if (rdHorizLenSq > 1e-8)
            {
                float2 rdH = rd.xz * rsqrt(rdHorizLenSq);
                float azim = saturate(dot(rdH, sunH.xz * rcp(sunLen)));
                float elev = saturate(1.0 - abs(horizonRdY) * kTwilightElevScale);
                if (azim > 1e-5 && elev > 1e-5)
                {
                    float fan = pow(azim, kTwilightAzimPow) * pow(elev, kTwilightElevPow) * sky.sunriseColor.a;
                    col = lerp(col, sky.sunriseColor.rgb, fan);
                }
            }
        }
    }

    // SkyRenderState.rainBrightness is already (1.0 - rainLevel): 1.0 when clear, 0.0 in heavy rain.
    float weatherAtten = saturate(sky.sunDirAndRain.w);
    float horizonVis = smoothstep(kHorizonFadeLow, kHorizonFadeHigh, horizonRdY);
    float starVis = evalStarsMask(rd, sky);
    col += float3(starVis, starVis, starVis) * horizonVis;

    float3 orthoRef = sky.starRightAndBright.xyz;
    float4 sunSample = sampleCelestialBillboard(
        rd, sky.sunDirAndRain.xyz, orthoRef, sky.cloudGeomParams.z, sky.sunUvRect, sky.texSlots.x);
    col += sunSample.rgb * (sunSample.a * weatherAtten * horizonVis);

    float4 moonSample = sampleCelestialBillboard(
        rd, sky.moonDirAndPhase.xyz, orthoRef, sky.cloudGeomParams.w, sky.moonUvRect, sky.texSlots.x);
    col += moonSample.rgb * (moonSample.a * weatherAtten * horizonVis);

    // Clamp to [0, 1] before cloud alpha blending to match Vanilla's RGBA8 sky+celestials pass
    // and keep direct cloud blending consistent with uCloudLayer deferred blending.
    return saturate(col);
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
    float2 tiledUv = frac(faceUv * kEndSkyTileScale);
    float3 col = sampleBindlessLevel(sky.texSlots.y, tiledUv).rgb * kEndSkyTint;

    float flash = sky.cloudGridAndDist.w;
    if (flash > kCloudAxisEps)
    {
        float4 flashSample = sampleCelestialBillboard(
            rd, sky.endFlashDirAndSunAngle.xyz, float3(0.0, 1.0, 0.0),
            kEndFlashHalfExtent, sky.endFlashUvRect, sky.texSlots.x);
        col += flashSample.rgb * (flashSample.a * flash);
    }
    return saturate(col);
}

float4 marchCloudLayer(float3 rd, float opaqueDist, SkyAndCloudUniforms sky, ShadingUniforms shading, out float cloudHitT)
{
    cloudHitT = 0.0;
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
    if (sky.cloudGridAndDist.x < 1.0 || sky.cloudGridAndDist.y < 1.0)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    float2 invTexDim = rcp(floor(sky.cloudGridAndDist.xy + 0.5));
    float2 cloudOriginTexels = sky.cloudParams.zw;

    // Flat (FAST) mode: single-plane intersection at yBot.
    if (!isFancy)
    {
        float2 pXZ = (rd.xz * tMin) * rcp(cellSize) + cloudOriginTexels;
        int2 cXZ = int2(floor(pXZ));
        if (!sampleCloudCellSolid(sky.texSlots.z, cXZ, invTexDim))
        {
            return float4(0.0, 0.0, 0.0, 0.0);
        }
        float fogVal = saturate(tMin * rcp(max(shading.fogAndSky.y, 1.0)));
        cloudHitT = tMin;
        return float4(sky.cloudColor.rgb, sky.cloudColor.a * (1.0 - fogVal));
    }

    // Fancy 3D clouds: 2D DDA through 12x4x12 cloud grid slab [tMin, tMax].
    float2 posGrid = (rd.xz * tMin) * rcp(cellSize) + cloudOriginTexels;
    int2 cell = int2(floor(posGrid));
    float entryY = rd.y * tMin;
    bool hit = false;
    float hitT = tMin;
    float shade = kCloudShadeTop;

    float2 rayXZ = rd.xz * rcp(cellSize);
    int2 stepDir = int2(rayXZ.x >= 0.0 ? 1 : -1, rayXZ.y >= 0.0 ? 1 : -1);
    float2 tDelta = float2(
        abs(rayXZ.x) > 1e-7 ? abs(rcp(rayXZ.x)) : kCloudRayInf,
        abs(rayXZ.y) > 1e-7 ? abs(rcp(rayXZ.y)) : kCloudRayInf);
    float2 fracCell = posGrid - float2(cell);
    float2 distToNext = float2(
        stepDir.x > 0 ? (1.0 - fracCell.x) : fracCell.x,
        stepDir.y > 0 ? (1.0 - fracCell.y) : fracCell.y);
    float2 tNext = tMin + distToNext * tDelta;

    if (sampleCloudCellSolid(sky.texSlots.z, cell, invTexDim))
    {
        hit = true;
        if (tMin > kCloudInteriorEps)
        {
            shade = entryY >= (yBot + thickness * 0.5) ? kCloudShadeTop : kCloudShadeBottom;
        }
        else
        {
            // Camera inside cloud cell: shade by whichever boundary face the ray exits first.
            float tY = kCloudRayInf;
            float yFaceShade = kCloudShadeTop;
            if (rd.y > kCloudAxisEps)
            {
                tY = max(0.0, yTop * rcp(rd.y));
                yFaceShade = kCloudShadeTop;
            }
            else if (rd.y < -kCloudAxisEps)
            {
                tY = max(0.0, yBot * rcp(rd.y));
                yFaceShade = kCloudShadeBottom;
            }
            float tSide = min(tNext.x, tNext.y);
            if (tY <= tSide)
            {
                shade = yFaceShade;
            }
            else
            {
                shade = tNext.x < tNext.y ? kCloudShadeSideX : kCloudShadeSideZ;
            }
        }
    }
    else
    {
        float2 spanXZ = abs(rayXZ) * max(tMax - tMin, 0.0);
        int maxSteps = clamp(int(ceil(spanXZ.x + spanXZ.y)) + 2, 1, kCloudMaxDdaSteps);
        [loop]
        for (int stepIdx = 0; stepIdx < maxSteps; ++stepIdx)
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
            if (sampleCloudCellSolid(sky.texSlots.z, cell, invTexDim))
            {
                hit = true;
                hitT = nextT;
                shade = xFirst ? kCloudShadeSideX : kCloudShadeSideZ;
                break;
            }
        }
    }

    if (!hit)
    {
        return float4(0.0, 0.0, 0.0, 0.0);
    }
    cloudHitT = hitT;
    float fogVal = saturate(hitT * rcp(max(shading.fogAndSky.y, 1.0)));
    return float4(sky.cloudColor.rgb * shade, sky.cloudColor.a * (1.0 - fogVal));
}

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void skyAndCloudsMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = uFrame;
    let sky = uSkyCloud;
    let shading = uShading;

    let width = frame.viewportAndTiles.x;
    let height = frame.viewportAndTiles.y;
    if (tid.x >= width || tid.y >= height)
    {
        return;
    }
    let tileId = (tid.y >> 5u) * frame.viewportAndTiles.z + (tid.x >> 5u);
    let totalTiles = frame.viewportAndTiles.z * frame.viewportAndTiles.w;
    let hasTranslucentTile = uTileCounts[totalTiles + tileId] != 0u;
    let skyMode = asuint(sky.skyColorAndMode.w);
    if (skyMode == SKY_MODE_DISABLED)
    {
        if (hasTranslucentTile)
        {
            uCloudLayer[tid.xy] = uint2(0u, 0u);
        }
        return;
    }

    let opaqueRevZ = uOutDepth.Load(int3(int2(tid.xy), 0));
    let isSky = opaqueRevZ <= 0.0;
    let flags = asuint(sky.starFwdAndFlags.w);
    let cloudEarlyOutRevZ = asfloat(sky.texSlots.w);
    let cloudsEnabled = (flags & SKY_FLAG_CLOUDS_ENABLED) != 0u
        && sky.cloudColor.a > kMinAlphaVisible
        && sky.texSlots.z != SKY_NO_TEX_SLOT
        && cloudEarlyOutRevZ >= 0.0;

    let opaqueCloserThanClouds = !isSky && cloudEarlyOutRevZ > 0.0 && opaqueRevZ > cloudEarlyOutRevZ;
    let needsPixelWork = isSky || (cloudsEnabled && !opaqueCloserThanClouds);
    if (!WaveActiveAnyTrue(needsPixelWork) || !needsPixelWork)
    {
        if (hasTranslucentTile)
        {
            uCloudLayer[tid.xy] = uint2(0u, 0u);
        }
        return;
    }

    let ndcXY = ((float2(tid.xy) + 0.5) / float2(float(width), float(height))) * 2.0 - 1.0;
    float3 hitCamRel;
    let rd = reconstructViewRay(sky.invCamRelViewProj, ndcXY, opaqueRevZ, hitCamRel);
    let opaqueDist = isSky ? kOpaqueSkyFallbackDist : length(hitCamRel);

    var cloudHitT = 0.0;
    var cloud = float4(0.0, 0.0, 0.0, 0.0);
    if (cloudsEnabled)
    {
        cloud = marchCloudLayer(rd, opaqueDist, sky, shading, cloudHitT);
    }

    var skyRgb = shading.fogColor.rgb;
    if (isSky)
    {
        if (skyMode == SKY_MODE_OVERWORLD)
        {
            skyRgb = evaluateOverworldSky(rd, sky, shading);
        }
        else if (skyMode == SKY_MODE_END)
        {
            skyRgb = evaluateEndSky(rd, sky);
        }
    }

    let cloudVisible = cloud.a > kMinAlphaVisible;
    if (hasTranslucentTile)
    {
        if (isSky)
        {
            uOutColor[tid.xy] = float4(skyRgb, 1.0);
        }
        let cClip = mul(frame.camRelViewProj, float4(rd * cloudHitT, 1.0));
        let cloudRevZ = clamp(cClip.z * rcp(max(cClip.w, kInvProjMinAbsW)), 0.0, 1.0);
        uCloudLayer[tid.xy] = cloudVisible
            ? uint2(asuint(cloudRevZ), packUnorm4x8Bits(cloud))
            : uint2(0u, 0u);
        return;
    }

    if (isSky)
    {
        var bgColor = float4(skyRgb, 1.0);
        if (cloudVisible)
        {
            bgColor.rgb = lerp(bgColor.rgb, cloud.rgb, cloud.a);
        }
        uOutColor[tid.xy] = bgColor;
    }
    else if (cloudVisible)
    {
        var prev = uOutColor[tid.xy];
        prev.rgb = lerp(prev.rgb, cloud.rgb, cloud.a);
        uOutColor[tid.xy] = prev;
    }
}
