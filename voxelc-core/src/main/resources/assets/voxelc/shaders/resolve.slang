module resolve;

// Pass 6: Fullscreen 3-vertex triangle hardware resolve into mainTarget (Spec 3.4 & 4.4).
// Compiled to GLSL 460 for Renderpearl graphics pipeline.
// Define VOXELC_WRITE_DEPTH for shaded modes (depthWrite=true, ALWAYS_PASS).

[[vk::binding(0, 0)]] Sampler2D<float4> InColorSampler;

#ifdef VOXELC_WRITE_DEPTH
[[vk::binding(1, 0)]] Sampler2D<float> InDepthSampler;
#endif

struct VSOut
{
    float4 pos : SV_Position;
    float2 uv  : TEXCOORD0;
};

struct FSOut
{
    float4 color : SV_Target0;
#ifdef VOXELC_WRITE_DEPTH
    float depth  : SV_Depth;
#endif
};

[shader("vertex")]
VSOut vertexMain(uint vid : SV_VertexID)
{
    VSOut o;
    let uv = float2((vid << 1u) & 2u, vid & 2u);
    o.uv = uv;
    o.pos = float4(uv * 2.0 - 1.0, 0.0, 1.0);
    return o;
}

[shader("fragment")]
FSOut fragmentMain(VSOut input)
{
    let color = InColorSampler.Sample(input.uv);
    if (color.a <= 0.001)
    {
        discard;
    }

    FSOut o;
    o.color = color;
#ifdef VOXELC_WRITE_DEPTH
    // Renderpearl mainRenderTarget uses Forward-Z [0, 1] (near=0, far=1); convert from Reversed-Z.
    o.depth = 1.0 - saturate(InDepthSampler.Sample(input.uv));
#endif
    return o;
}
