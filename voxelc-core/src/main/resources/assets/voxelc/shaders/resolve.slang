module resolve;

// Pass 6: Fullscreen 3-vertex triangle hardware resolve into mainTarget (Spec 3.4 & 4.4).
// Compiled to GLSL 460 for Renderpearl graphics pipeline.
// Define VOXELC_WRITE_DEPTH for shaded modes (depthWrite=true, ALWAYS_PASS).

[[vk::binding(0, 0)]] Sampler2D<float4> InColorSampler;

#ifdef VOXELC_WRITE_DEPTH
[[vk::binding(1, 0)]] Sampler2D<float> InDepthSampler;
#elif defined(VOXELC_DIFF_COMPARE)
[[vk::binding(1, 0)]] Sampler2D<float4> VanillaColorSampler;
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

    FSOut o;
#ifdef VOXELC_DIFF_COMPARE
    let van = VanillaColorSampler.Sample(input.uv);
    let bgLuma = dot(van.rgb, float3(0.299, 0.587, 0.114)) * 0.28;
    let bg = float3(bgLuma, bgLuma, bgLuma);
    let diff = color.rgb - van.rgb;
    let absDiff = abs(diff);
    let maxErr = max(absDiff.r, max(absDiff.g, absDiff.b));
    let maskA = color.a > 0.001 ? 1.0 : 0.0;
    if (maxErr <= (3.0 / 255.0))
    {
        o.color = float4(bg, maskA);
    }
    else
    {
        let signedLuma = (diff.r + diff.g + diff.b) * (1.0 / 3.0);
        let intensity = saturate((maxErr - (3.0 / 255.0)) * 10.0);
        // Red = VoxelC brighter than Vanilla; Green = VoxelC darker than Vanilla.
        let brighterCol = lerp(float3(0.85, 0.05, 0.05), float3(1.0, 0.15, 0.35), intensity);
        let darkerCol   = lerp(float3(0.05, 0.75, 0.15), float3(0.20, 1.0, 0.35), intensity);
        let tint = signedLuma >= 0.0 ? brighterCol : darkerCol;
        o.color = float4(lerp(bg, tint, 0.55 + 0.45 * intensity), maskA);
    }
#else
    if (color.a <= 0.001)
    {
        discard;
    }
    o.color = color;
#ifdef VOXELC_WRITE_DEPTH
    // Renderpearl mainRenderTarget uses native Reversed-Z [1=near, 0=far].
    o.depth = saturate(InDepthSampler.Sample(input.uv));
#endif
#endif
    return o;
}
