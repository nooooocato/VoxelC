package dev.voxelc.debug.core.capture;

import dev.voxelc.core.rendergraph.ComputeOutputTarget;
import dev.voxelc.core.rendergraph.PassBoundaryCaptureHook;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.rendergraph.resource.ResourceKind;
import dev.voxelc.core.rendergraph.resource.ViewportSizing;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Cold-path {@link PassBoundaryCaptureHook} implementation that queries live layouts/stages from
 * {@link RuntimeResourceStateTracker}, emits all {@code TRANSFER_READ} and restore barriers
 * strictly via {@link RenderGraphCommandSink#emitSync2Barriers} ({@code -> VulkanSync2}), and
 * records buffer/image staging copies for World + Hand stages and Phase 1/2 snapshots.
 */
public final class FrameCaptureCommandSink implements PassBoundaryCaptureHook {

    private static final EngineGraphResource[] HAND_SCATTER_COUNTER_BUFFERS = {
        EngineGraphResource.SETUP_COUNT_BUF,
        EngineGraphResource.INDIRECT_ARGS,
        EngineGraphResource.TILE_COUNTS,
        EngineGraphResource.TILE_TOTAL_COUNTS,
        EngineGraphResource.OCCLUDED_LIST
    };

    private static final EngineGraphResource[] PHASE_COUNTER_BUFFERS = {
        EngineGraphResource.SETUP_COUNT_BUF,
        EngineGraphResource.INDIRECT_ARGS,
        EngineGraphResource.TILE_COUNTS,
        EngineGraphResource.TILE_TOTAL_COUNTS,
        EngineGraphResource.OCCLUDED_LIST,
        EngineGraphResource.DIAG_COUNTERS
    };

    /** Pluggable copy command recorder decoupling Vulkan command buffers for L0 unit testing. */
    public interface CopyRecorder {
        void copyBuffer(long srcBuffer, long srcOffset, long dstBuffer, long dstOffset, long size);

        void copyImageMipsToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                int width,
                int height,
                int mipLevels,
                int bytesPerTexel,
                int aspectMask);

        /**
         * Copies a single image mip level into {@code dstBuffer} at {@code dstOffset} (zero-alloc
         * burst readback).
         */
        default void copyImageSingleMipToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                long dstOffset,
                int mipLevel,
                int mipW,
                int mipH,
                int aspectMask) {}

        /** Optional cold-path hook for per-pass World + Hand hardware GPU timestamps. */
        default void onPassTimestamp(String passId, boolean begin, boolean isHand) {}
    }

    /**
     * Production LWJGL Vulkan {@link CopyRecorder} issuing {@code vkCmdCopyBuffer} / {@code
     * vkCmdCopyImageToBuffer}.
     */
    public static final class VulkanCopyRecorder implements CopyRecorder {
        private VkCommandBuffer cmd;
        private CapturePassTimestampRecorder passTimestamps;

        public void bind(VkCommandBuffer cmd) {
            bind(cmd, null);
        }

        void bind(VkCommandBuffer cmd, CapturePassTimestampRecorder passTimestamps) {
            this.cmd = Objects.requireNonNull(cmd, "cmd");
            this.passTimestamps = passTimestamps;
        }

        public void unbind() {
            this.cmd = null;
            this.passTimestamps = null;
        }

        @Override
        public void onPassTimestamp(String passId, boolean begin, boolean isHand) {
            if (passTimestamps != null) {
                passTimestamps.onPassBoundary(cmd, passId, begin, isHand);
            }
        }

        @Override
        public void copyBuffer(
                long srcBuffer, long srcOffset, long dstBuffer, long dstOffset, long size) {
            if (cmd == null || srcBuffer == 0L || dstBuffer == 0L || size <= 0L) {
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
                region.get(0).set(srcOffset, dstOffset, size);
                VK10.vkCmdCopyBuffer(cmd, srcBuffer, dstBuffer, region);
            }
        }

        @Override
        public void copyImageMipsToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                int width,
                int height,
                int mipLevels,
                int bytesPerTexel,
                int aspectMask) {
            if (cmd == null
                    || srcImage == 0L
                    || dstBuffer == 0L
                    || width <= 0
                    || height <= 0
                    || mipLevels <= 0) {
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferImageCopy.Buffer regions = VkBufferImageCopy.calloc(mipLevels, stack);
                long offset = 0L;
                for (int mip = 0; mip < mipLevels; mip++) {
                    int mipW = ViewportSizing.mipDim(width, mip);
                    int mipH = ViewportSizing.mipDim(height, mip);
                    VkBufferImageCopy r = regions.get(mip);
                    r.bufferOffset(offset).bufferRowLength(0).bufferImageHeight(0);
                    r.imageSubresource()
                            .aspectMask(aspectMask)
                            .mipLevel(mip)
                            .baseArrayLayer(0)
                            .layerCount(1);
                    r.imageOffset().set(0, 0, 0);
                    r.imageExtent().set(mipW, mipH, 1);
                    offset += (long) mipW * mipH * bytesPerTexel;
                }
                VK10.vkCmdCopyImageToBuffer(cmd, srcImage, srcLayout, dstBuffer, regions);
            }
        }

        @Override
        public void copyImageSingleMipToBuffer(
                long srcImage,
                int srcLayout,
                long dstBuffer,
                long dstOffset,
                int mipLevel,
                int mipW,
                int mipH,
                int aspectMask) {
            if (cmd == null || srcImage == 0L || dstBuffer == 0L || mipW <= 0 || mipH <= 0) {
                return;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
                VkBufferImageCopy r = region.get(0);
                r.bufferOffset(dstOffset).bufferRowLength(0).bufferImageHeight(0);
                r.imageSubresource()
                        .aspectMask(aspectMask)
                        .mipLevel(mipLevel)
                        .baseArrayLayer(0)
                        .layerCount(1);
                r.imageOffset().set(0, 0, 0);
                r.imageExtent().set(mipW, mipH, 1);
                VK10.vkCmdCopyImageToBuffer(cmd, srcImage, srcLayout, dstBuffer, region);
            }
        }
    }

    private final CaptureStagingPool stagingPool;
    private CaptureSession session;
    private ViewportSizing sizing;
    private ComputeOutputTarget target;
    private CopyRecorder copyRecorder;

    public FrameCaptureCommandSink(CaptureStagingPool stagingPool) {
        this.stagingPool = Objects.requireNonNull(stagingPool, "stagingPool");
    }

    void bind(
            CaptureSession session,
            ViewportSizing sizing,
            ComputeOutputTarget target,
            CopyRecorder copyRecorder) {
        this.session = Objects.requireNonNull(session, "session");
        this.sizing = Objects.requireNonNull(sizing, "sizing");
        this.target = Objects.requireNonNull(target, "target");
        this.copyRecorder = Objects.requireNonNull(copyRecorder, "copyRecorder");
    }

    void unbind() {
        this.session = null;
        this.sizing = null;
        this.target = null;
        this.copyRecorder = null;
    }

    @Override
    public void onPassBoundary(
            String passId,
            boolean begin,
            boolean isHand,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        if (session == null || copyRecorder == null || sizing == null || target == null) {
            return;
        }
        CaptureRequest req = session.request();
        if (!isHand || req.includeHand()) {
            copyRecorder.onPassTimestamp(passId, begin, isHand);
        }
        if (req.preset() == CapturePreset.PROFILE_ONLY) {
            if (!begin && !isHand && "phase2_tile_scatter".equals(passId)) {
                session.markPhase2Executed();
            } else if (begin
                    && isHand
                    && req.includeHand()
                    && "present_transition".equals(passId)) {
                session.markHandCaptured();
            }
            return;
        }
        if (req.preset() == CapturePreset.RAW_SLICE) {
            if ((!isHand || req.includeHand())
                    && !begin
                    && !session.hasRawSlice()
                    && passId.equals(req.rawSlicePassId())) {
                if (req.rawSliceResource() != null) {
                    captureRawSlice(req, tracker, sink);
                }
                if (!req.extraSlices().isEmpty()) {
                    captureExtraSlices(req.extraSlices(), tracker, sink);
                }
            }
            return;
        }

        if (isHand) {
            if (!req.includeHand()) {
                return;
            }
            if (!begin && "hand_tile_scatter".equals(passId)) {
                captureHandBuffers(HAND_SCATTER_COUNTER_BUFFERS, tracker, sink);
            } else if (begin && "present_transition".equals(passId)) {
                session.markHandCaptured();
                captureColorAndDepthStage(CaptureStage.AFTER_HAND, tracker, sink);
                captureHandBuffers(
                        new EngineGraphResource[] {EngineGraphResource.DIAG_COUNTERS},
                        tracker,
                        sink);
            }
            return;
        }

        boolean stageStrip = req.preset() == CapturePreset.STAGE_STRIP;
        if (begin) {
            if (stageStrip
                    && "blit_voxel".equals(passId)
                    && !session.hasStageColor(CaptureStage.AFTER_SEED)) {
                captureColorAndDepthStage(CaptureStage.AFTER_SEED, tracker, sink);
            } else if ("present_transition".equals(passId)) {
                if (!session.hasStageColor(CaptureStage.AFTER_TRANSLUCENT)) {
                    captureColorAndDepthStage(CaptureStage.AFTER_TRANSLUCENT, tracker, sink);
                }
                if (stageStrip && !session.hasVisBuffer()) {
                    captureVisBuffer(tracker, sink);
                }
                if (stageStrip && !session.hasHiZ()) {
                    captureHiZPyramid(tracker, sink);
                }
                if (!req.extraSlices().isEmpty() && !session.hasExtraSlices()) {
                    captureExtraSlices(req.extraSlices(), tracker, sink);
                }
            }
            return;
        }

        switch (passId) {
            case "phase1_tile_scatter" -> capturePhaseBuffers(true, tracker, sink);
            case "phase2_tile_scatter" -> {
                session.markPhase2Executed();
                capturePhaseBuffers(false, tracker, sink);
            }
            case "seed_vanilla_solid" -> {
                if (stageStrip) {
                    captureColorAndDepthStage(CaptureStage.AFTER_SEED, tracker, sink);
                }
            }
            case "blit_voxel" -> {
                if (stageStrip) {
                    captureColorAndDepthStage(CaptureStage.AFTER_BLIT_OPAQUE, tracker, sink);
                    captureVisBuffer(tracker, sink);
                }
            }
            case "blit_general" -> {
                if (stageStrip) {
                    captureColorAndDepthStage(CaptureStage.AFTER_BLIT_OPAQUE, tracker, sink);
                    if (!session.hasVisBuffer()) {
                        captureVisBuffer(tracker, sink);
                    }
                }
            }
            case "env_sky_clouds" -> {
                if (stageStrip) {
                    captureColorAndDepthStage(CaptureStage.AFTER_SKY_CLOUDS, tracker, sink);
                }
            }
            case "raster_translucent" -> {
                captureColorAndDepthStage(CaptureStage.AFTER_TRANSLUCENT, tracker, sink);
                if (stageStrip && !session.hasVisBuffer()) {
                    captureVisBuffer(tracker, sink);
                }
                if (stageStrip && !session.hasHiZ()) {
                    captureHiZPyramid(tracker, sink);
                }
            }
            default -> {}
        }
    }

    private void capturePhaseBuffers(
            boolean isPhase1, RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        for (EngineGraphResource res : PHASE_COUNTER_BUFFERS) {
            long byteSize = res.computeByteSize(sizing);
            long srcHandle = handles.handle(res.ordinal());
            if (byteSize <= 0L || srcHandle == 0L) {
                continue;
            }
            CaptureStagingPool.StagingBuffer staging =
                    isPhase1
                            ? session.acquirePhase1BufferStaging(res, byteSize, stagingPool)
                            : session.acquirePhase2BufferStaging(res, byteSize, stagingPool);
            tracker.emitBufferReadbackPreBarrier(sink, handles, res);
            copyRecorder.copyBuffer(srcHandle, 0L, staging.bufferHandle(), 0L, byteSize);
        }
    }

    private void captureHandBuffers(
            EngineGraphResource[] resources,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        for (EngineGraphResource res : resources) {
            long byteSize = res.computeByteSize(sizing);
            long srcHandle = handles.handle(res.ordinal());
            if (byteSize <= 0L || srcHandle == 0L) {
                continue;
            }
            CaptureStagingPool.StagingBuffer staging =
                    session.acquireHandBufferStaging(res, byteSize, stagingPool);
            tracker.emitBufferReadbackPreBarrier(sink, handles, res);
            copyRecorder.copyBuffer(srcHandle, 0L, staging.bufferHandle(), 0L, byteSize);
        }
    }

    private void captureColorAndDepthStage(
            CaptureStage stage, RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        int colorBpp =
                target.colorPrecision() == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F ? 8 : 4;
        long colorBytes = (long) sizing.width() * sizing.height() * colorBpp;
        long depthBytes = (long) sizing.width() * sizing.height() * Float.BYTES;

        captureImageResource(
                EngineGraphResource.OUT_COLOR,
                1,
                colorBpp,
                colorBytes,
                () -> session.acquireStageColorStaging(stage, colorBytes, stagingPool),
                tracker,
                sink);
        captureImageResource(
                EngineGraphResource.OUT_DEPTH,
                1,
                Float.BYTES,
                depthBytes,
                () -> session.acquireStageDepthStaging(stage, depthBytes, stagingPool),
                tracker,
                sink);
    }

    private void captureVisBuffer(
            RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        long srcHandle = handles.handle(EngineGraphResource.VIS_BUFFER.ordinal());
        long byteSize = sizing.visBufferBytes();
        if (srcHandle == 0L || byteSize <= 0L) {
            return;
        }
        CaptureStagingPool.StagingBuffer staging =
                session.acquireVisBufferStaging(byteSize, stagingPool);
        tracker.emitBufferReadbackPreBarrier(sink, handles, EngineGraphResource.VIS_BUFFER);
        copyRecorder.copyBuffer(srcHandle, 0L, staging.bufferHandle(), 0L, byteSize);
    }

    private void captureHiZPyramid(
            RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        int mips = sizing.hiZMipCount();
        long totalBytes = computeMipChainBytes(sizing.width(), sizing.height(), mips, Float.BYTES);
        captureImageResource(
                EngineGraphResource.HIZ_PYRAMID,
                mips,
                Float.BYTES,
                totalBytes,
                () -> session.acquireHiZStaging(totalBytes, stagingPool),
                tracker,
                sink);
    }

    private void captureRawSlice(
            CaptureRequest req, RuntimeResourceStateTracker tracker, RenderGraphCommandSink sink) {
        EngineGraphResource res = req.rawSliceResource();
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        long srcHandle = handles.handle(res.ordinal());
        if (srcHandle == 0L) {
            return;
        }
        if (res.kind() == ResourceKind.BUFFER) {
            long fullSize = res.computeByteSize(sizing);
            long offset = req.rawSliceByteOffset();
            if (offset < 0L || (fullSize > 0L && offset >= fullSize)) {
                return;
            }
            long len =
                    req.rawSliceByteLength() > 0L
                            ? req.rawSliceByteLength()
                            : (fullSize > 0L ? fullSize - offset : 0L);
            if (fullSize > 0L) {
                len = Math.min(len, fullSize - offset);
            }
            if (len <= 0L) {
                return;
            }
            CaptureStagingPool.StagingBuffer staging =
                    session.acquireRawSliceStaging(len, stagingPool);
            tracker.emitBufferReadbackPreBarrier(sink, handles, res);
            copyRecorder.copyBuffer(srcHandle, offset, staging.bufferHandle(), 0L, len);
        } else {
            int mips = res.computeMipCount(sizing);
            int bpp = resolveImageBytesPerTexel(res, target.colorPrecision());
            long totalBytes = computeMipChainBytes(sizing.width(), sizing.height(), mips, bpp);
            captureImageResource(
                    res,
                    mips,
                    bpp,
                    totalBytes,
                    () -> session.acquireRawSliceStaging(totalBytes, stagingPool),
                    tracker,
                    sink);
        }
    }

    static int resolveImageBytesPerTexel(
            EngineGraphResource res, ComputeOutputTarget.ColorPrecision colorPrecision) {
        if (res == EngineGraphResource.OUT_COLOR
                && colorPrecision == ComputeOutputTarget.ColorPrecision.HDR_RGBA16F) {
            return 8;
        }
        return switch (res.defaultFormat()) {
            case VK10.VK_FORMAT_R32G32_UINT,
                    VK10.VK_FORMAT_R32G32_SINT,
                    VK10.VK_FORMAT_R32G32_SFLOAT,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    VK10.VK_FORMAT_R16G16B16A16_UNORM,
                    VK10.VK_FORMAT_R16G16B16A16_UINT ->
                    8;
            case VK10.VK_FORMAT_R32G32B32A32_SFLOAT,
                    VK10.VK_FORMAT_R32G32B32A32_UINT,
                    VK10.VK_FORMAT_R32G32B32A32_SINT ->
                    16;
            default -> 4;
        };
    }

    private void captureExtraSlices(
            List<CaptureRequest.BufferSliceSpec> slices,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        for (CaptureRequest.BufferSliceSpec spec : slices) {
            EngineGraphResource res = spec.resource();
            if (res.kind() != ResourceKind.BUFFER) {
                continue;
            }
            long srcHandle = handles.handle(res.ordinal());
            long offset = spec.byteOffset();
            if (srcHandle == 0L || spec.byteLength() <= 0L || offset < 0L) {
                continue;
            }
            long fullSize = res.computeByteSize(sizing);
            if (fullSize > 0L && offset >= fullSize) {
                continue;
            }
            long len = spec.byteLength();
            if (fullSize > 0L) {
                len = Math.min(len, fullSize - offset);
            }
            if (len <= 0L) {
                continue;
            }
            CaptureStagingPool.StagingBuffer staging =
                    session.acquireExtraSliceStaging(spec.key(), len, stagingPool);
            tracker.emitBufferReadbackPreBarrier(sink, handles, res);
            copyRecorder.copyBuffer(srcHandle, offset, staging.bufferHandle(), 0L, len);
        }
    }

    private void captureImageResource(
            EngineGraphResource res,
            int mipLevels,
            int bytesPerTexel,
            long totalBytes,
            Supplier<CaptureStagingPool.StagingBuffer> stagingSupplier,
            RuntimeResourceStateTracker tracker,
            RenderGraphCommandSink sink) {
        RuntimeResourceStateTracker.ResourceHandleTable handles = sink.handleTable();
        int ord = res.ordinal();
        long srcHandle = handles.handle(ord);
        if (srcHandle == 0L || totalBytes <= 0L) {
            return;
        }
        long prevStage = tracker.currentStageMask(res);
        long prevAccess = tracker.currentAccessMask(res);
        boolean prevWasWrite = tracker.wasWrite(res);
        int prevLayout = tracker.emitImageReadbackPreBarrier(sink, handles, res);
        if (prevLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
            return;
        }
        CaptureStagingPool.StagingBuffer staging = stagingSupplier.get();
        copyRecorder.copyImageMipsToBuffer(
                srcHandle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                staging.bufferHandle(),
                sizing.width(),
                sizing.height(),
                mipLevels,
                bytesPerTexel,
                handles.aspectMask(ord));
        tracker.restoreImageAfterReadback(
                sink, handles, res, prevLayout, prevStage, prevAccess, prevWasWrite);
    }

    /** Computes tightly-packed byte count across {@code mipLevels} of a 2D image. */
    public static long computeMipChainBytes(
            int width, int height, int mipLevels, int bytesPerTexel) {
        long total = 0L;
        for (int m = 0; m < mipLevels; m++) {
            total +=
                    (long) ViewportSizing.mipDim(width, m)
                            * ViewportSizing.mipDim(height, m)
                            * bytesPerTexel;
        }
        return total;
    }
}
