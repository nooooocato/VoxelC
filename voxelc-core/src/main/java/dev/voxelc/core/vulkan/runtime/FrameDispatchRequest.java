package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for one World compute frame recorded by
 * {@link VulkanFrameExecutor#recordFrame(FrameDispatchRequest)}.
 *
 * @param cmd                   active Vulkan command buffer
 * @param pipelines             compiled compute pipeline set
 * @param runtime               active VMA Vulkan runtime
 * @param mode                  debug/shading view mode
 * @param activeSectionSlots    number of active section slots to dispatch
 * @param frameUniformsBytes    192-byte little-endian {@code FrameUniforms} payload
 * @param shadingUniformsBytes  80-byte little-endian {@code ShadingUniforms} payload
 * @param skyCloudUniformsBytes optional 320-byte {@code SkyAndCloudUniforms} payload, or {@code null}
 * @param blockAtlasView        block texture atlas {@code VkImageView} handle
 * @param blockAtlasSampler     block texture atlas {@code VkSampler} handle
 * @param lightmapView          lightmap {@code VkImageView} handle
 * @param lightmapSampler       lightmap {@code VkSampler} handle
 * @param dynamicQuadsBuffer    device-local dynamic quad SSBO handle
 * @param dynamicQuadCount      number of Stream 2 dynamic quads in this frame
 * @param hasStaticGeneralQuads whether static Stream 1 general quads are resident
 * @param bindlessDescriptorSet bindless {@code set=1} {@code VkDescriptorSet} handle
 * @param outputTarget          color/depth compute output target and layout contract
 * @param strategies            backend execution strategies
 * @param preBarrierTransfers   optional callback recording pre-barrier transfer commands
 * @param timestampSink         optional GPU pass timestamp callback
 */
public record FrameDispatchRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        int activeSectionSlots,
        ByteBuffer frameUniformsBytes,
        ByteBuffer shadingUniformsBytes,
        ByteBuffer skyCloudUniformsBytes,
        long blockAtlasView,
        long blockAtlasSampler,
        long lightmapView,
        long lightmapSampler,
        long dynamicQuadsBuffer,
        int dynamicQuadCount,
        boolean hasStaticGeneralQuads,
        long bindlessDescriptorSet,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink
) {
    public FrameDispatchRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(frameUniformsBytes, "frameUniformsBytes");
        Objects.requireNonNull(shadingUniformsBytes, "shadingUniformsBytes");
        Objects.requireNonNull(strategies, "strategies");
    }
}
