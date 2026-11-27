package dev.voxelc.core.vulkan.compute;

import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * Reusable zero-heap-allocation fluent compute pass recorder that validates Set 0 push descriptors,
 * optional Set 1 bindless descriptor binding, push constant sizes, timestamps, dispatch geometry,
 * and post-dispatch compute barriers against a {@link ComputePipelineHandle}'s {@link DescriptorPlan}
 * (Spec Section 6.2).
 */
public final class ComputePassRecorder {

    /**
     * Low-level command sink decoupled from live Vulkan devices for zero-alloc recording and GPU-free testing.
     */
    public interface ComputeCommandSink {
        /**
         * Writes a timestamp query marker (optional; negative query indices are ignored).
         *
         * @param queryIndex timestamp query index in the active frame slot
         */
        void writeTimestamp(int queryIndex);

        /**
         * Binds the active compute pipeline.
         *
         * @param handle compute pipeline handle
         */
        void bindPipeline(ComputePipelineHandle handle);

        /**
         * Pushes contiguous Set 0 descriptors in strict {@code [SSBOs, Samplers, StorageImages]} order.
         *
         * @param handle           pipeline handle
         * @param ssboHandles      array of {@code VkBuffer} handles (length >= {@code ssboCount})
         * @param ssboCount        number of SSBO bindings
         * @param samplerViews     array of {@code VkImageView} handles for samplers
         * @param samplerHandles   array of {@code VkSampler} handles
         * @param samplerCount     number of sampler bindings
         * @param storageImgViews  array of {@code VkImageView} handles for storage images
         * @param storageImgCount  number of storage image bindings
         */
        void pushDescriptorsSet0(
                ComputePipelineHandle handle,
                long[] ssboHandles,
                int ssboCount,
                long[] samplerViews,
                long[] samplerHandles,
                int samplerCount,
                long[] storageImgViews,
                int storageImgCount
        );

        /**
         * Binds the Vulkan 1.2 bindless descriptor set at {@code set=1}.
         *
         * @param handle            pipeline handle
         * @param bindlessSetHandle native {@code VkDescriptorSet} handle for Set 1
         */
        void bindBindlessSet1(ComputePipelineHandle handle, long bindlessSetHandle);

        /**
         * Uploads compute push constants.
         *
         * @param handle pipeline handle
         * @param data   push constant bytes (position..limit must match {@code pushConstantBytes})
         */
        void pushConstants(ComputePipelineHandle handle, ByteBuffer data);

        /**
         * Records a direct {@code vkCmdDispatch(groupCountX, groupCountY, groupCountZ)}.
         *
         * @param groupCountX X workgroup count
         * @param groupCountY Y workgroup count
         * @param groupCountZ Z workgroup count
         */
        void dispatch(int groupCountX, int groupCountY, int groupCountZ);

        /**
         * Records an indirect {@code vkCmdDispatchIndirect(indirectBuffer, byteOffset)}.
         *
         * @param indirectBuffer native {@code VkBuffer} handle holding {@code IndirectDispatchArgs}
         * @param byteOffset     byte offset into {@code indirectBuffer}
         */
        void dispatchIndirect(long indirectBuffer, long byteOffset);

        /**
         * Emits a compute-to-compute memory barrier after the pass.
         */
        void computeMemoryBarrier();
    }

    private static final int MAX_BINDINGS = 32;

    private final ComputeCommandSink sink;
    private final long[] ssboHandles = new long[MAX_BINDINGS];
    private final long[] samplerViews = new long[MAX_BINDINGS];
    private final long[] samplerHandles = new long[MAX_BINDINGS];
    private final long[] storageImgViews = new long[MAX_BINDINGS];

    private ComputePipelineHandle activeHandle;
    private int ssboCount;
    private int samplerCount;
    private int storageImgCount;
    private long bindlessSet1Handle;
    private ByteBuffer pushConstants;
    private int startTimestampQuery = -1;
    private int endTimestampQuery = -1;
    private boolean emitBarrierAfter;

    /**
     * Creates a reusable recorder bound to {@code sink}.
     *
     * @param sink command dispatch sink
     */
    public ComputePassRecorder(ComputeCommandSink sink) {
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Begins recording a new compute pass, resetting all internal scratch counters with zero heap allocations.
     *
     * @param handle target compute pipeline handle
     * @return this recorder
     */
    public ComputePassRecorder begin(ComputePipelineHandle handle) {
        this.activeHandle = Objects.requireNonNull(handle, "handle");
        this.ssboCount = 0;
        this.samplerCount = 0;
        this.storageImgCount = 0;
        this.bindlessSet1Handle = 0L;
        this.pushConstants = null;
        this.startTimestampQuery = -1;
        this.endTimestampQuery = -1;
        this.emitBarrierAfter = false;
        return this;
    }

    /**
     * Appends an SSBO binding to Set 0.
     *
     * @param bufferHandle native {@code VkBuffer} handle
     * @return this recorder
     */
    public ComputePassRecorder ssbo(long bufferHandle) {
        if (samplerCount > 0 || storageImgCount > 0) {
            throw new IllegalStateException("SSBOs must be bound before samplers and storage images");
        }
        ssboHandles[ssboCount++] = bufferHandle;
        return this;
    }

    /**
     * Appends a combined image sampler binding to Set 0.
     *
     * @param imageViewHandle native {@code VkImageView} handle
     * @param samplerHandle   native {@code VkSampler} handle
     * @return this recorder
     */
    public ComputePassRecorder sampler(long imageViewHandle, long samplerHandle) {
        if (storageImgCount > 0) {
            throw new IllegalStateException("Samplers must be bound before storage images");
        }
        samplerViews[samplerCount] = imageViewHandle;
        samplerHandles[samplerCount] = samplerHandle;
        samplerCount++;
        return this;
    }

    /**
     * Appends a storage image binding to Set 0.
     *
     * @param imageViewHandle native {@code VkImageView} handle
     * @return this recorder
     */
    public ComputePassRecorder storageImage(long imageViewHandle) {
        storageImgViews[storageImgCount++] = imageViewHandle;
        return this;
    }

    /**
     * Attaches the Vulkan 1.2 bindless descriptor set at {@code set=1}.
     *
     * @param descriptorSetHandle native {@code VkDescriptorSet} handle
     * @return this recorder
     */
    public ComputePassRecorder bindlessSet1(long descriptorSetHandle) {
        this.bindlessSet1Handle = descriptorSetHandle;
        return this;
    }

    /**
     * Supplies push constant bytes matching {@link DescriptorPlan#pushConstantBytes()}.
     *
     * @param data byte buffer whose remaining bytes equal {@code pushConstantBytes}
     * @return this recorder
     */
    public ComputePassRecorder pushConstants(ByteBuffer data) {
        this.pushConstants = Objects.requireNonNull(data, "data");
        return this;
    }

    /**
     * Configures optional start/end GPU timestamp query indices bracketing this dispatch.
     *
     * @param startQuery start query index (negative to disable)
     * @param endQuery   end query index (negative to disable)
     * @return this recorder
     */
    public ComputePassRecorder timestamps(int startQuery, int endQuery) {
        this.startTimestampQuery = startQuery;
        this.endTimestampQuery = endQuery;
        return this;
    }

    /**
     * Configures whether a compute memory barrier is emitted immediately after dispatch.
     *
     * @param emitBarrier {@code true} to emit a compute barrier
     * @return this recorder
     */
    public ComputePassRecorder barrierAfter(boolean emitBarrier) {
        this.emitBarrierAfter = emitBarrier;
        return this;
    }

    /**
     * Validates all bindings against {@link DescriptorPlan} and records a direct dispatch.
     *
     * @param groupCountX X workgroup count ({@code > 0})
     * @param groupCountY Y workgroup count ({@code > 0})
     * @param groupCountZ Z workgroup count ({@code > 0})
     */
    public void dispatch(int groupCountX, int groupCountY, int groupCountZ) {
        if (groupCountX <= 0 || groupCountY <= 0 || groupCountZ <= 0) {
            throw new IllegalArgumentException(
                    "Direct dispatch counts must be positive, got ("
                            + groupCountX + ", " + groupCountY + ", " + groupCountZ + ")"
            );
        }
        recordPrologue();
        sink.dispatch(groupCountX, groupCountY, groupCountZ);
        recordEpilogue();
    }

    /**
     * Validates all bindings against {@link DescriptorPlan} and records an indirect dispatch.
     *
     * @param indirectBuffer native {@code VkBuffer} handle
     * @param byteOffset     byte offset into {@code indirectBuffer} ({@code >= 0}, multiple of 4)
     */
    public void dispatchIndirect(long indirectBuffer, long byteOffset) {
        if (byteOffset < 0L || (byteOffset % 4L) != 0L) {
            throw new IllegalArgumentException("Indirect byteOffset must be >= 0 and 4-byte aligned, got " + byteOffset);
        }
        recordPrologue();
        sink.dispatchIndirect(indirectBuffer, byteOffset);
        recordEpilogue();
    }

    private void recordPrologue() {
        ComputePipelineHandle handle = Objects.requireNonNull(activeHandle, "begin() must be called before dispatch");
        DescriptorPlan plan = handle.descriptorPlan();

        if (ssboCount != plan.ssboCount()
                || samplerCount != plan.samplerCount()
                || storageImgCount != plan.storageImageCount()) {
            throw new IllegalStateException(
                    "Descriptor count mismatch for " + handle.passId()
                            + ": expected (" + plan.ssboCount() + " SSBO, " + plan.samplerCount()
                            + " Sampler, " + plan.storageImageCount() + " Image), got ("
                            + ssboCount + ", " + samplerCount + ", " + storageImgCount + ")"
            );
        }

        if (plan.pushConstantBytes() > 0) {
            if (pushConstants == null || pushConstants.remaining() != plan.pushConstantBytes()) {
                int actual = pushConstants == null ? 0 : pushConstants.remaining();
                throw new IllegalStateException(
                        "Push constant size mismatch for " + handle.passId()
                                + ": expected " + plan.pushConstantBytes() + "B, got " + actual + "B"
                );
            }
        } else if (pushConstants != null) {
            throw new IllegalStateException(
                    "Pass " + handle.passId() + " declares 0B push constants but pushConstants was provided"
            );
        }

        if (startTimestampQuery >= 0) {
            sink.writeTimestamp(startTimestampQuery);
        }
        sink.bindPipeline(handle);
        sink.pushDescriptorsSet0(
                handle,
                ssboHandles, ssboCount,
                samplerViews, samplerHandles, samplerCount,
                storageImgViews, storageImgCount
        );
        if (plan.usesBindlessSet1() && bindlessSet1Handle != 0L) {
            sink.bindBindlessSet1(handle, bindlessSet1Handle);
        }
        if (pushConstants != null) {
            sink.pushConstants(handle, pushConstants);
        }
    }

    private void recordEpilogue() {
        if (endTimestampQuery >= 0) {
            sink.writeTimestamp(endTimestampQuery);
        }
        if (emitBarrierAfter) {
            sink.computeMemoryBarrier();
        }
        activeHandle = null;
    }
}
