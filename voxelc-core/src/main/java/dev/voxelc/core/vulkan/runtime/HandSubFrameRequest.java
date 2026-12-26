package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.HandTileRoi;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Immutable request DTO encapsulating all parameters for an isolated Stream 2 First-Person Hand
 * compute sub-frame recorded by {@link
 * VulkanFrameExecutor#recordHandSubFrame(HandSubFrameRequest)}.
 *
 * @param cmd active Vulkan command buffer
 * @param pipelines compiled compute pipeline set
 * @param runtime active VMA Vulkan runtime
 * @param mode debug/shading view mode
 * @param uniforms serialized 272-byte hand {@code FrameUniforms} and 80-byte hand {@code
 *     ShadingUniforms}
 * @param externalTextures block atlas, lightmap, and bindless Set 2 descriptor handles
 * @param dynamicStream Stream 2 dynamic hand quad buffer, offset, and count
 * @param outputTarget color/depth compute output target and layout contract
 * @param strategies backend execution strategies
 * @param preBarrierTransfers optional callback recording pre-barrier transfer commands
 * @param timestampSink optional GPU pass timestamp callback
 */
public record HandSubFrameRequest(
        VkCommandBuffer cmd,
        VulkanComputePipelineSet pipelines,
        VmaVulkanRuntime runtime,
        DebugViewMode mode,
        FrameDispatchRequest.UniformPayloads uniforms,
        FrameDispatchRequest.ExternalTextures externalTextures,
        FrameDispatchRequest.DynamicStreamInput dynamicStream,
        ComputeOutputTarget outputTarget,
        BackendStrategyBundle strategies,
        Runnable preBarrierTransfers,
        VulkanFrameExecutor.PassTimestampSink timestampSink,
        HandTileRoi handTileRoi) {
    public HandSubFrameRequest {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(pipelines, "pipelines");
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(uniforms, "uniforms");
        Objects.requireNonNull(externalTextures, "externalTextures");
        Objects.requireNonNull(dynamicStream, "dynamicStream");
        Objects.requireNonNull(outputTarget, "outputTarget");
        Objects.requireNonNull(strategies, "strategies");
    }

    public HandSubFrameRequest(
            VkCommandBuffer cmd,
            VulkanComputePipelineSet pipelines,
            VmaVulkanRuntime runtime,
            DebugViewMode mode,
            FrameDispatchRequest.UniformPayloads uniforms,
            FrameDispatchRequest.ExternalTextures externalTextures,
            FrameDispatchRequest.DynamicStreamInput dynamicStream,
            ComputeOutputTarget outputTarget,
            BackendStrategyBundle strategies,
            Runnable preBarrierTransfers,
            VulkanFrameExecutor.PassTimestampSink timestampSink) {
        this(
                cmd,
                pipelines,
                runtime,
                mode,
                uniforms,
                externalTextures,
                dynamicStream,
                outputTarget,
                strategies,
                preBarrierTransfers,
                timestampSink,
                null);
    }

    public ByteBuffer handFrameUniformsBytes() {
        return uniforms.frameUniformsBytes();
    }

    public ByteBuffer handShadingUniformsBytes() {
        return uniforms.shadingUniformsBytes();
    }

    public long blockAtlasView() {
        return externalTextures.blockAtlasView();
    }

    public long blockAtlasSampler() {
        return externalTextures.blockAtlasSampler();
    }

    public long lightmapView() {
        return externalTextures.lightmapView();
    }

    public long lightmapSampler() {
        return externalTextures.lightmapSampler();
    }

    public long bindlessDescriptorSet() {
        return externalTextures.bindlessDescriptorSet();
    }

    public long dynamicQuadsBuffer() {
        return dynamicStream.dynamicQuadsBuffer();
    }

    public int dynamicQuadOffset() {
        return dynamicStream.dynamicQuadOffset();
    }

    public int dynamicQuadCount() {
        return dynamicStream.dynamicQuadCount();
    }

    /** Starts a fluent builder for {@link HandSubFrameRequest}. */
    public static Builder builder() {
        return new Builder();
    }

    /** Fluent builder for {@link HandSubFrameRequest}. */
    public static final class Builder {
        private VkCommandBuffer cmd;
        private VulkanComputePipelineSet pipelines;
        private VmaVulkanRuntime runtime;
        private DebugViewMode mode;
        private FrameDispatchRequest.UniformPayloads uniforms;
        private FrameDispatchRequest.ExternalTextures externalTextures =
                FrameDispatchRequest.ExternalTextures.NONE;
        private FrameDispatchRequest.DynamicStreamInput dynamicStream =
                FrameDispatchRequest.DynamicStreamInput.EMPTY;
        private ComputeOutputTarget outputTarget;
        private BackendStrategyBundle strategies = BackendStrategyBundle.BASELINE;
        private Runnable preBarrierTransfers;
        private VulkanFrameExecutor.PassTimestampSink timestampSink;
        private HandTileRoi handTileRoi;

        public Builder cmd(VkCommandBuffer cmd) {
            this.cmd = cmd;
            return this;
        }

        public Builder pipelines(VulkanComputePipelineSet pipelines) {
            this.pipelines = pipelines;
            return this;
        }

        public Builder runtime(VmaVulkanRuntime runtime) {
            this.runtime = runtime;
            return this;
        }

        public Builder mode(DebugViewMode mode) {
            this.mode = mode;
            return this;
        }

        public Builder uniforms(ByteBuffer handFrame, ByteBuffer handShading) {
            this.uniforms = new FrameDispatchRequest.UniformPayloads(handFrame, handShading);
            return this;
        }

        public Builder externalTextures(FrameDispatchRequest.ExternalTextures textures) {
            this.externalTextures = textures;
            return this;
        }

        public Builder dynamicStream(long buffer, int offset, int count) {
            this.dynamicStream =
                    new FrameDispatchRequest.DynamicStreamInput(buffer, offset, count, false);
            return this;
        }

        public Builder outputTarget(ComputeOutputTarget target) {
            this.outputTarget = target;
            return this;
        }

        public Builder strategies(BackendStrategyBundle strategies) {
            this.strategies = strategies;
            return this;
        }

        public Builder preBarrierTransfers(Runnable callback) {
            this.preBarrierTransfers = callback;
            return this;
        }

        public Builder timestampSink(VulkanFrameExecutor.PassTimestampSink sink) {
            this.timestampSink = sink;
            return this;
        }

        public Builder handTileRoi(HandTileRoi roi) {
            this.handTileRoi = roi;
            return this;
        }

        public HandSubFrameRequest build() {
            return new HandSubFrameRequest(
                    cmd,
                    pipelines,
                    runtime,
                    mode,
                    uniforms,
                    externalTextures,
                    dynamicStream,
                    outputTarget,
                    strategies,
                    preBarrierTransfers,
                    timestampSink,
                    handTileRoi);
        }
    }
}
