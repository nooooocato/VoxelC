module voxelc_api;

__exported import common.config;
__exported import common.v2_types;
__exported import common.visibility;
__exported import common.packing;
__exported import common.light_sampling;
__exported import common.shading_common;

// Public VoxelC Shader Pack SDK canonical bindings (Spec 3.4 & 6.1).
// Set 0: canonical V-Buffer, G-Buffer, SceneColor/Depth, TileLightList, and CustomColortex[8].
// Set 1: Vulkan 1.2 bindless texture array (slot 0 = uBlockAtlas).

[[vk::binding(0, 0)]] public StructuredBuffer<FrameUniforms> g_Frame;
[[vk::binding(1, 0)]] public StructuredBuffer<ShadingUniforms> g_Shading;
[[vk::binding(2, 0)]] public RWStructuredBuffer<uint64_t> g_VisBuffer;

[[vk::binding(3, 0)]] public RWTexture2D<float4> g_GBufferAlbedo;
[[vk::binding(4, 0)]] public RWTexture2D<float4> g_GBufferNormal;
[[vk::binding(5, 0)]] public RWTexture2D<float2> g_GBufferLight;
[[vk::binding(6, 0)]] public RWTexture2D<uint> g_GBufferMaterial;

[[vk::binding(7, 0)]] public RWTexture2D<float4> g_SceneColor;
[[vk::binding(8, 0)]] public RWTexture2D<float> g_SceneDepth;
[[vk::binding(9, 0)]] public StructuredBuffer<uint> g_TileLightList;
[[vk::binding(10, 0)]] public RWTexture2D<float4> g_CustomColortex[8];

[[vk::binding(0, 1)]] public Sampler2D<float4> g_Textures[];

public uint64_t voxelcReadVisBuffer(uint2 pixelCoord)
{
    let width = g_Frame[0].viewportAndTiles.x;
    return g_VisBuffer[pixelCoord.y * width + pixelCoord.x];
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
