package dev.voxelc.testutil;

import dev.voxelc.api.GpuPassId;
import dev.voxelc.core.rendergraph.RenderGraphCommandSink;
import dev.voxelc.core.rendergraph.RuntimeResourceStateTracker;
import dev.voxelc.core.rendergraph.resource.EngineGraphResource;
import dev.voxelc.core.vulkan.compute.ComputePassId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Headless {@link RenderGraphCommandSink} recording executed passes, Synchronization2 barriers,
 * exact per-resource image layout transitions, dispatches, push constants, and timestamps for
 * tests.
 */
public final class RecordingRenderGraphCommandSink implements RenderGraphCommandSink {

    /**
     * Recorded Vulkan Synchronization2 buffer barrier emitted before a RenderGraph pass.
     *
     * @param bufferHandle target buffer handle
     * @param srcStageMask source {@code VkPipelineStageFlags2}
     * @param srcAccessMask source {@code VkAccessFlags2}
     * @param dstStageMask destination {@code VkPipelineStageFlags2}
     * @param dstAccessMask destination {@code VkAccessFlags2}
     */
    public record RecordedBufferBarrier(
            long bufferHandle,
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask) {}

    public record RecordedImageBarrier(
            long imageHandle,
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask,
            int oldLayout,
            int newLayout) {}

    public record RecordedCommand(
            String type, String passId, ComputePassId computePassId, long arg0, long arg1) {}

    private final List<String> executedPasses = new ArrayList<>();
    private final Map<String, Integer> barriersBeforePass = new LinkedHashMap<>();
    private final Map<String, Integer> barrierCallsBeforePass = new LinkedHashMap<>();
    private final Map<String, List<RecordedBufferBarrier>> bufferBarriersByPass =
            new LinkedHashMap<>();
    private final Map<String, List<RecordedImageBarrier>> imageBarriersByPass =
            new LinkedHashMap<>();
    private final List<GpuPassId> recordedTimestamps = new ArrayList<>();
    private final List<String> timestampTimeline = new ArrayList<>();
    private final List<RecordedCommand> commands = new ArrayList<>();
    private String currentPassId;
    private boolean fastCleared;
    private boolean phase2Transferred;
    private long visBufferHandleOverride;

    private final RuntimeResourceStateTracker.ResourceHandleTable handleTable =
            new RuntimeResourceStateTracker.ResourceHandleTable() {
                @Override
                public long handle(int resourceOrdinal) {
                    if (resourceOrdinal == EngineGraphResource.VIS_BUFFER.ordinal()
                            && visBufferHandleOverride != 0L) {
                        return visBufferHandleOverride;
                    }
                    return 0x10000L + resourceOrdinal;
                }

                @Override
                public int mipLevels(int resourceOrdinal) {
                    return EngineGraphResource.values()[resourceOrdinal].mipmapped() ? 11 : 1;
                }

                @Override
                public int aspectMask(int resourceOrdinal) {
                    return 1; // VK_IMAGE_ASPECT_COLOR_BIT
                }
            };

    public void setVisBufferHandle(long visBufferHandle) {
        this.visBufferHandleOverride = visBufferHandle;
    }

    public void reset() {
        executedPasses.clear();
        barriersBeforePass.clear();
        barrierCallsBeforePass.clear();
        bufferBarriersByPass.clear();
        imageBarriersByPass.clear();
        recordedTimestamps.clear();
        timestampTimeline.clear();
        commands.clear();
        currentPassId = null;
        fastCleared = false;
        phase2Transferred = false;
    }

    @Override
    public RuntimeResourceStateTracker.ResourceHandleTable handleTable() {
        return handleTable;
    }

    @Override
    public void emitSync2Barriers(
            int bufCount,
            long[] bufHandles,
            long[] bufSrcStage,
            long[] bufSrcAccess,
            long[] bufDstStage,
            long[] bufDstAccess,
            int imgCount,
            long[] imgHandles,
            long[] imgSrcStage,
            long[] imgSrcAccess,
            long[] imgDstStage,
            long[] imgDstAccess,
            int[] imgOldLayout,
            int[] imgNewLayout,
            int[] imgMipLevels,
            int[] imgAspectMasks) {
        if (currentPassId == null) {
            return;
        }
        barrierCallsBeforePass.merge(currentPassId, 1, Integer::sum);
        barriersBeforePass.merge(currentPassId, bufCount + imgCount, Integer::sum);
        if (bufCount > 0) {
            List<RecordedBufferBarrier> list =
                    bufferBarriersByPass.computeIfAbsent(currentPassId, _ -> new ArrayList<>());
            for (int i = 0; i < bufCount; i++) {
                list.add(
                        new RecordedBufferBarrier(
                                bufHandles[i],
                                bufSrcStage[i],
                                bufSrcAccess[i],
                                bufDstStage[i],
                                bufDstAccess[i]));
            }
        }
        if (imgCount > 0) {
            List<RecordedImageBarrier> list =
                    imageBarriersByPass.computeIfAbsent(currentPassId, _ -> new ArrayList<>());
            for (int i = 0; i < imgCount; i++) {
                list.add(
                        new RecordedImageBarrier(
                                imgHandles[i],
                                imgSrcStage[i],
                                imgSrcAccess[i],
                                imgDstStage[i],
                                imgDstAccess[i],
                                imgOldLayout[i],
                                imgNewLayout[i]));
            }
        }
    }

    @Override
    public void onPassBoundary(String passId, boolean begin) {
        if (begin) {
            currentPassId = passId;
            if (!"present_transition".equals(passId)) {
                executedPasses.add(passId);
            }
            timestampTimeline.add("PASS:" + passId);
            barriersBeforePass.putIfAbsent(passId, 0);
            barrierCallsBeforePass.putIfAbsent(passId, 0);
        } else {
            currentPassId = null;
        }
    }

    @Override
    public void timestamp(GpuPassId pass, boolean isStart) {
        timestampTimeline.add((isStart ? "TS_BEGIN:" : "TS_END:") + pass.name());
        if (isStart) {
            recordedTimestamps.add(pass);
        }
    }

    @Override
    public void performPreFrameTransfers(boolean isHand) {
        commands.add(
                new RecordedCommand("PRE_TRANSFER", currentPassId, null, isHand ? 1L : 0L, 0L));
    }

    @Override
    public void performPhase2Transfers() {
        phase2Transferred = true;
        commands.add(new RecordedCommand("PHASE2_TRANSFER", currentPassId, null, 0L, 0L));
    }

    @Override
    public void fastClearColorAndDepth(long colorImage, long depthImage) {
        fastCleared = true;
        commands.add(
                new RecordedCommand("FAST_CLEAR", currentPassId, null, colorImage, depthImage));
    }

    @Override
    public void pushDescriptors(ComputePassId passId, int hiZStage, int hiZSamplerLayout) {
        commands.add(
                new RecordedCommand(
                        "PUSH_DESC", currentPassId, passId, hiZStage, hiZSamplerLayout));
    }

    @Override
    public void pushConstants2i(ComputePassId passId, int p0, int p1) {
        commands.add(new RecordedCommand("PUSH_CONST_2I", currentPassId, passId, p0, p1));
    }

    @Override
    public void pushConstants6i(
            ComputePassId passId, int p0, int p1, int p2, int p3, int p4, int p5) {
        commands.add(new RecordedCommand("PUSH_CONST_6I", currentPassId, passId, p0, p3));
    }

    @Override
    public void dispatch(int x, int y, int z) {
        commands.add(new RecordedCommand("DISPATCH", currentPassId, null, x, y));
    }

    @Override
    public void dispatchIndirect(long indirectBuffer, long byteOffset) {
        commands.add(
                new RecordedCommand(
                        "DISPATCH_INDIRECT", currentPassId, null, indirectBuffer, byteOffset));
    }

    public List<String> executedPasses() {
        return List.copyOf(executedPasses);
    }

    public int barrierCountBefore(String passId) {
        return barriersBeforePass.getOrDefault(passId, 0);
    }

    public int barrierCallCountBefore(String passId) {
        return barrierCallsBeforePass.getOrDefault(passId, 0);
    }

    public List<String> timestampTimeline() {
        return List.copyOf(timestampTimeline);
    }

    public boolean fastClearedOutput() {
        return fastCleared;
    }

    public boolean phase2Transferred() {
        return phase2Transferred;
    }

    public List<GpuPassId> recordedTimestampPasses() {
        return List.copyOf(recordedTimestamps);
    }

    public List<RecordedCommand> commands() {
        return List.copyOf(commands);
    }

    public int imageOldLayoutBefore(String passId, EngineGraphResource resource) {
        return findImageBarrier(passId, resource).oldLayout();
    }

    public int imageNewLayoutBefore(String passId, EngineGraphResource resource) {
        return findImageBarrier(passId, resource).newLayout();
    }

    /**
     * Returns the first recorded buffer barrier for {@code resource} emitted before {@code passId},
     * or {@code null} if none was recorded.
     */
    public RecordedBufferBarrier findBufferBarrierOrNull(
            String passId, EngineGraphResource resource) {
        long expectedHandle = handleTable.handle(resource.ordinal());
        List<RecordedBufferBarrier> list = bufferBarriersByPass.getOrDefault(passId, List.of());
        for (RecordedBufferBarrier b : list) {
            if (b.bufferHandle() == expectedHandle) {
                return b;
            }
        }
        return null;
    }

    /**
     * Returns the first recorded buffer barrier for {@code resource} emitted before {@code passId}.
     *
     * @param passId pass identifier
     * @param resource target graph resource
     * @return recorded buffer barrier
     */
    public RecordedBufferBarrier findBufferBarrier(String passId, EngineGraphResource resource) {
        RecordedBufferBarrier found = findBufferBarrierOrNull(passId, resource);
        if (found != null) {
            return found;
        }
        List<RecordedBufferBarrier> list = bufferBarriersByPass.getOrDefault(passId, List.of());
        throw new AssertionError(
                "No buffer barrier for "
                        + resource
                        + " before pass "
                        + passId
                        + " (found: "
                        + list
                        + ")");
    }

    /** Returns the first recorded {@code DISPATCH} command emitted for {@code passId}. */
    public RecordedCommand findDispatch(String passId) {
        for (RecordedCommand cmd : commands) {
            if ("DISPATCH".equals(cmd.type()) && passId.equals(cmd.passId())) {
                return cmd;
            }
        }
        throw new AssertionError("No DISPATCH command recorded for pass " + passId);
    }

    /** Returns all recorded image barriers emitted under {@code passId}. */
    public List<RecordedImageBarrier> imageBarriersBefore(String passId) {
        return List.copyOf(imageBarriersByPass.getOrDefault(passId, List.of()));
    }

    /**
     * Returns the first recorded image barrier for {@code resource} emitted before {@code passId}.
     */
    public RecordedImageBarrier findImageBarrier(String passId, EngineGraphResource resource) {
        long expectedHandle = handleTable.handle(resource.ordinal());
        List<RecordedImageBarrier> list = imageBarriersByPass.getOrDefault(passId, List.of());
        for (RecordedImageBarrier b : list) {
            if (b.imageHandle() == expectedHandle) {
                return b;
            }
        }
        throw new AssertionError(
                "No image barrier for "
                        + resource
                        + " before pass "
                        + passId
                        + " (found: "
                        + list
                        + ")");
    }
}
