module seed_vanilla_solid;

import common.config;
import common.frame_bindings;

// Pass 4-pre: Seeds uOutColor and uOutDepth from Minecraft's mainTarget after Vanilla's
// executeSolid fallback prepass (End Portal, End Gateway, custom mod solid BlockEntities)
// so blit_voxel, blit_general, env_sky_clouds, and raster_translucent depth-test and blend
// cleanly against Vanilla solid geometry. Dispatched only when Vanilla solid fallback exists.

[[vk::binding(0, 1)]] Sampler2D<float4> uVanillaSolidColor;
[[vk::binding(1, 1)]] Sampler2D<float> uVanillaSolidDepth;
[[vk::binding(2, 1)]] RWTexture2D<float4> uOutColor;
[[vk::binding(3, 1)]] RWTexture2D<float> uOutDepth;

[shader("compute")]
[numthreads(kRasterLocalX, kRasterLocalY, 1)]
void seedVanillaSolidMain(uint3 tid : SV_DispatchThreadID)
{
    let viewport = uFrame[0].viewportAndTiles.xy;
    if (tid.x >= viewport.x || tid.y >= viewport.y)
    {
        return;
    }

    let uv = (float2(tid.xy) + 0.5) / float2(float(viewport.x), float(viewport.y));
    let depth = uVanillaSolidDepth.SampleLevel(uv, 0.0);
    if (depth > 0.0)
    {
        let color = uVanillaSolidColor.SampleLevel(uv, 0.0);
        uOutColor[tid.xy] = float4(color.rgb, 1.0);
        uOutDepth[tid.xy] = saturate(depth);
    }
    else
    {
        uOutColor[tid.xy] = float4(0.0, 0.0, 0.0, 0.0);
        uOutDepth[tid.xy] = 0.0;
    }
}
