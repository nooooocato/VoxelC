// L1 contract fixture verifying external Shader Packs compile cleanly when importing ONLY api.voxelc_api.
import api.voxelc_api;

[[vk::binding(0, 1)]] VisBufferRO g_VisBuffer;
[[vk::binding(0, 3)]] RWTexture2D<float4> g_PackOut;

[shader("compute")]
[numthreads(8, 8, 1)]
void packMain(uint3 tid : SV_DispatchThreadID)
{
    let frame = voxelcGetFrame();
    if (tid.x >= frame.viewportAndTiles.x || tid.y >= frame.viewportAndTiles.y)
    {
        return;
    }
    VisPayload payload = voxelcReadVisPayload(g_VisBuffer, tid.xy);
    if (voxelcIsSkyPayload(payload))
    {
        let sky = voxelcGetSkyCloud();
        g_PackOut[tid.xy] = float4(sky.skyColorAndMode.rgb, 1.0);
        return;
    }
    let uv = float2(tid.xy) / max(float2(frame.viewportAndTiles.xy), float2(1.0, 1.0));
    let atlasSample = voxelcSampleBlockAtlas(uv, 0.0);
    let smoothLight = voxelcSampleSmoothLight(0u, float3(8.0, 8.0, 8.0), float3(0.0, 1.0, 0.0), 0.0);
    let lm = voxelcSampleLightmap(smoothLight);
    g_PackOut[tid.xy] = float4(atlasSample.rgb * lm.rgb, 1.0);
}
