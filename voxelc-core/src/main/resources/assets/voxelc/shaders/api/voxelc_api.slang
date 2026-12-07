module voxelc_api;

__exported import common.config;
__exported import common.v2_types;
__exported import common.visibility;
__exported import common.packing;
__exported import common.quad_math;
__exported import common.light_sampling;
__exported import common.shading_common;

// ============================================================================
// Public VoxelC Shader Pack SDK (Layered Contract)
// ============================================================================
// Layer 1 (Default Stable Capability Accessors):
//   Prefer voxelcGetFrame(), voxelcReadVisBuffer(), voxelcSampleLightGrid(),
//   and voxelcQueryHiZ(). These delegate to the active BackendProfile
//   interfaces (ActiveVisBuffer, ActiveHiZQuery, ActiveLightGrid) so packs
//   inherit hardware specializations automatically without modification.
//
// Layer 2 (Minimal Storage-Stable Low-Level Escape Hatch):
//   g_Textures (bindless set=1), g_CustomColortex[8], G-Buffer targets,
//   g_SceneColor, and g_SceneDepth. Internal mutable storage buffers
//   (visBuffer / LightGrid word layout) are intentionally abstracted behind
//   Layer 1 accessors.
// ============================================================================

[[vk::binding(0, 0)]] public StructuredBuffer<FrameUniforms> g_Frame;
[[vk::binding(1, 0)]] public StructuredBuffer<ShadingUniforms> g_Shading;
[[vk::binding(2, 0)]] public VisBufferRW g_VisBuffer;

// Storage-stable G-Buffer & Scene targets
[[vk::binding(3, 0)]] public RWTexture2D<float4> g_GBufferAlbedo;
[[vk::binding(4, 0)]] public RWTexture2D<float4> g_GBufferNormal;
[[vk::binding(5, 0)]] public RWTexture2D<float2> g_GBufferLight;
[[vk::binding(6, 0)]] public RWTexture2D<uint> g_GBufferMaterial;

[[vk::binding(7, 0)]] public RWTexture2D<float4> g_SceneColor;
[[vk::binding(8, 0)]] public RWTexture2D<float> g_SceneDepth;
[[vk::binding(9, 0)]] public StructuredBuffer<uint> g_TileLightList;
[[vk::binding(10, 0)]] public RWTexture2D<float4> g_CustomColortex[8];
[[vk::binding(11, 0)]] public Sampler2D<float> g_HiZPyramid;
[[vk::binding(12, 0)]] public StructuredBuffer<uint> g_LightGridWords;

// Bindless texture array (set=1, binding=0; slot 0 = block atlas)
[[vk::binding(0, 1)]] public Sampler2D<float4> g_Textures[];

// ----------------------------------------------------------------------------
// Layer 1: Stable Capability Accessors
// ----------------------------------------------------------------------------

public FrameUniforms voxelcGetFrame()
{
    return g_Frame[0];
}

public ShadingUniforms voxelcGetShading()
{
    return g_Shading[0];
}

public uint64_t voxelcReadVisBuffer(uint2 pixelCoord)
{
    let width = g_Frame[0].viewportAndTiles.x;
    return readVisPixelRW(g_VisBuffer, pixelCoord, width);
}

public bool voxelcIsSky(uint2 pixelCoord)
{
    return isSkyVis(voxelcReadVisBuffer(pixelCoord));
}

public float voxelcReadVisDepth(uint2 pixelCoord)
{
    let packed = voxelcReadVisBuffer(pixelCoord);
    return isSkyVis(packed) ? 0.0 : unpackVisRevZ(packed);
}

public uint voxelcReadVisPrimId(uint2 pixelCoord)
{
    let packed = voxelcReadVisBuffer(pixelCoord);
    return isSkyVis(packed) ? EMPTY_PRIM_ID : unpackVisPrimId(packed);
}

public uint voxelcSampleLightGrid(uint byteOffset)
{
    let word = g_LightGridWords[byteOffset >> 2u];
    return (word >> ((byteOffset & 3u) * 8u)) & 0xFFu;
}

public bool voxelcQueryHiZ(float2 minPx, float2 maxPx, float maxRevZ)
{
    return isScreenRectOccludedByHiZ(
        g_HiZPyramid,
        g_Frame[0].hiZParams,
        minPx,
        maxPx,
        maxRevZ);
}
