package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for an isolated Stream 2 First-Person Hand
 * compute sub-frame recorded by {@link VulkanFrameExecutor#recordHandSubFrame(HandSubFrameRequest)}.
 *
 * @param cmd                      active Vulkan command buffer
 * @param pipelines                compiled compute pipeline set
 * @param runtime                  active VMA Vulkan runtime
 * @param mode                     debug/shading view mode
 * @param handFrameUniformsBytes   192-byte little-endian hand {@code FrameUniforms} payload
 * @param handShadingUniformsBytes 80-byte little-endian hand {@code ShadingUniforms} payload
 * @param blockAtlasView           block texture atlas {@code VkImageView} handle
 * @param blockAtlasSampler        block texture atlas {@code VkSampler} handle
 * @param lightmapView             lightmap {@code VkImageView} handle
 * @param lightmapSampler          lightmap {@code VkSampler} handle
 * @param dynamicQuadsBuffer       device-local dynamic quad SSBO handle
 * @param dynamicQuadOffset        starting quad index in {@code dynamicQuadsBuffer}
 * @param dynamicQuadCount         number of hand quads to rasterize
 * @param bindlessDescriptorSet    bindless {@code set=1} {@code VkDescriptorSet} handle
 * @param outputTarget             color/depth compute output target and layout contract
 * @param strategies               backend execution strategies
 * @param preBarrierTransfers      optional callback recording pre-barrier transfer commands
 * @param timestampSink            optional GPU pass timestamp callback
 */
public record HandSubFrameRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        ByteBuffer handFrameUniformsBytes,
        ByteBuffer handShadingUniformsBytes,
        long blockAtlasView,
        long blockAtlasSampler,
        long lightmapView,
        long lightmapSampler,
        long dynamicQuadsBuffer,
        int dynamicQuadOffset,
        int dynamicQuadCount,
        long bindlessDescriptorSet,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink
) {
    public HandSubFrameRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(handFrameUniformsBytes, "handFrameUniformsBytes");
        Objects.requireNonNull(handShadingUniformsBytes, "handShadingUniformsBytes");
        Objects.requireNonNull(outputTarget, "outputTarget");
        Objects.requireNonNull(strategies, "strategies");
    }
}
