module sky_types;

// --- 2.9 SkyAndCloudUniforms (320 Bytes = 20 x vec4, std430 ArrayStride = 320) ---
public static const uint SKY_MODE_NONE = 0u;
public static const uint SKY_MODE_OVERWORLD = 1u;
public static const uint SKY_MODE_END = 2u;
public static const uint SKY_MODE_DISABLED = 3u;

public static const uint SKY_FLAG_DARK_DISC = 1u << 0u;
public static const uint SKY_FLAG_CLOUDS_ENABLED = 1u << 1u;
public static const uint SKY_FLAG_CLOUDS_FANCY = 1u << 2u;
public static const uint SKY_NO_TEX_SLOT = 0xFFFFFFFFu;

public struct SkyAndCloudUniforms
{
    public float4x4 invCamRelViewProj;
    public float4 skyColorAndMode;         // rgb = skyColor, asuint(w) = skyMode
    public float4 sunriseColor;            // rgba = dawn/dusk horizon glow
    public float4 sunDirAndRain;           // xyz = normalized sun dir, w = rainBrightness (1.0 - rainLevel: 1=clear, 0=rain)
    public float4 moonDirAndPhase;         // xyz = normalized moon dir, asuint(w) = moonPhase
    public float4 starRightAndBright;      // xyz = rotated star X axis, w = starBrightness
    public float4 starUpAndHorizon;        // xyz = rotated star Y axis, w = horizonBias
    public float4 starFwdAndFlags;         // xyz = rotated star Z axis, asuint(w) = flags
    public float4 cloudColor;              // rgba = unpacked linear cloud tint + alpha
    public float4 cloudParams;             // x = cloudHeight, y = camPosY, z = wrapX (texels), w = wrapZ (texels)
    public float4 cloudGridAndDist;        // x = texW, y = texH, z = cloudMaxDistBlocks, w = endFlashIntensity
    public float4 endFlashDirAndSunAngle;  // xyz = endFlashDir, w = sunAngleRad
    public float4 sunUvRect;               // (u0, v0, u1, v1) in celestials atlas
    public float4 moonUvRect;              // (u0, v0, u1, v1) for current moon phase
    public float4 endFlashUvRect;          // (u0, v0, u1, v1) in celestials atlas
    public uint4 texSlots;                 // x = celestialsSlot, y = endSkySlot, z = cloudsTexSlot, w = cloudEarlyOutRevZBits (asfloat: 0=off, <0=frustum disjoint, >0=max revZ)
    public float4 cloudGeomParams;         // x = cellSize, y = thickness, z = sunHalfExtent, w = moonHalfExtent
};
