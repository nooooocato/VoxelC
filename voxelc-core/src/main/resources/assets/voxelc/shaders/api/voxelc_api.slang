module voxelc_api;

__exported import common.config;
import common.v2_types;
__exported import common.sky_types;
__exported import common.visibility;
__exported import common.packing;
__exported import common.quad_math;
__exported import common.light_sampling;
import common.chain_lod;
import common.frame_bindings;

// ============================================================================
// Public VoxelC Shader Pack SDK (One-Shot Frozen Contract — Track 0)
// ============================================================================
// Descriptor Set Ownership (Zero Collisions Across Engine & Shader Packs):
//   Set 0: Engine persistent read-only globals (accessed exclusively via the
//          stable voxelcGet*/voxelcSample* accessors below backed by
//          uFrame, uShading, uSkyCloud, uLightGridWords, uBlockAtlas=16, uLightmap=17).
//   Set 1: Pass-local push descriptors (0 hardcoded globals in this SDK!).
//          Shader packs declare pass-local targets/buffers on Set 1 or Set 3.
//   Set 2: Reserved for engine Vulkan 1.2 bindless texture arrays
//          (g_Textures[]=0, g_ColorArrays[]=1, g_AlphaArrays[]=2; internal-only).
//          Note: Tier-A material sampling (common.material_eval) is engine-internal; public
//          material access becomes available in Stage 3 via CanvasSurface / voxelcSampleMaterial.
//   Set 3+: Reserved exclusively for external Shader Pack custom resources.
//
// Stability Guarantees:
//   - Always read engine uniforms via voxelcGetFrame() / voxelcGetShading() /
//     voxelcGetSkyCloud() backed by Set 0 ConstantBuffer<T> (UBO) bindings.
//   - Always inspect VisBuffer64 entries via opaque struct VisPayload { lo32; hi8; }
//     encoding Stage 1+ revZ24 + 40-bit payload (2b stream + 22b owner + 16b local).
// ============================================================================

/// Opaque visibility-buffer primitive payload shielded against 32-bit -> 40-bit
/// payload expansion (Stage 1 revZ24 + 40-bit payload: 2b stream + 22b owner + 16b local).
public struct VisPayload
{
    public uint lo32;
    public uint hi8;
};

// ----------------------------------------------------------------------------
// Layer 1: Stable Engine Uniform & Resource Accessors (Set 0)
// ----------------------------------------------------------------------------

public FrameUniforms voxelcGetFrame()
{
    return uFrame;
}

public ShadingUniforms voxelcGetShading()
{
    return uShading;
}

public SkyAndCloudUniforms voxelcGetSkyCloud()
{
    return uSkyCloud;
}

public float4 voxelcSampleBlockAtlas(float2 uv, float lod = 0.0)
{
    return uBlockAtlas.SampleLevel(uv, lod);
}

public float4 voxelcSampleLightmap(float2 blockSkyLight)
{
    return uLightmap.SampleLevel(lightCoordsToLightmapUv(blockSkyLight), 0.0);
}

public uint voxelcSampleLightGridByte(uint byteOffset)
{
    let word = uLightGridWords[byteOffset >> 2u];
    return (word >> ((byteOffset & 3u) * 8u)) & 0xFFu;
}

/// Evaluates VoxelC's C1-continuous 3x3 Quadratic B-Spline smooth light coordinates
/// `(blockLight, skyLight)` in `[0, 15]` from Set 0 `uLightGridWords`.
public float2 voxelcSampleSmoothLight(
    uint lightGridSlot,
    float3 sectionLocalPos,
    float3 normal,
    float minBlockEmit = 0.0)
{
    return sampleSurfaceBSpline3x3Light(
        uLightGridWords,
        lightGridSlot,
        sectionLocalPos,
        normal,
        minBlockEmit);
}

/// Evaluates the clamped Band-1 live detail factor {@code [0..1]} for wind/POM effects
/// using {@code min(fadeEndMeters * lodFocalGain, 0.85 * R_live)}; strictly {@code 0.0} for {@code LOD >= 1}.
public float voxelcEvalLiveDetailFactor(float dist, float fadeEndMeters = 96.0, uint sectionLod = 0u)
{
    return evalLiveDetailFactor(
        dist,
        decodeFrameLodFocalGain(uFrame),
        decodeFrameLiveLod0Radius(uFrame),
        fadeEndMeters,
        sectionLod);
}

// ----------------------------------------------------------------------------
// Layer 2: Opaque VisPayload & Pass-Local Target Helpers (Zero Set 1 Globals)
// ----------------------------------------------------------------------------

public VisPayload voxelcUnpackVisPayload(uint64_t packedVis)
{
    VisPayload payload;
    if (isSkyVis(packedVis))
    {
        payload.lo32 = EMPTY_PRIM_ID;
        payload.hi8 = EMPTY_PAYLOAD_HI8;
    }
    else
    {
        payload.lo32 = unpackVisPayloadLo32(packedVis);
        payload.hi8 = unpackVisPayloadHi8(packedVis);
    }
    return payload;
}

public bool voxelcIsSkyPayload(VisPayload payload)
{
    return payload.lo32 == EMPTY_PRIM_ID && payload.hi8 == EMPTY_PAYLOAD_HI8;
}

public VisPayload voxelcReadVisPayload(VisBufferRO visBuffer, uint2 pixelCoord)
{
    let width = uFrame.viewportAndTiles.x;
    return voxelcUnpackVisPayload(readVisPixel(visBuffer, pixelCoord, width));
}

public bool voxelcIsSky(VisBufferRO visBuffer, uint2 pixelCoord)
{
    let width = uFrame.viewportAndTiles.x;
    return isSkyVis(readVisPixel(visBuffer, pixelCoord, width));
}

public float voxelcReadVisDepth(VisBufferRO visBuffer, uint2 pixelCoord)
{
    let width = uFrame.viewportAndTiles.x;
    let packed = readVisPixel(visBuffer, pixelCoord, width);
    return isSkyVis(packed) ? 0.0 : unpackVisRevZ(packed);
}

public bool voxelcQueryHiZ(
    Sampler2D<float> hiZSampler,
    float2 minPx,
    float2 maxPx,
    float maxRevZ)
{
    return isScreenRectOccludedByHiZ(
        hiZSampler,
        uFrame.hiZParams,
        minPx,
        maxPx,
        maxRevZ);
}
