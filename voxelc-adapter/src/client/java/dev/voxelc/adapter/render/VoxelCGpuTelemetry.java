package dev.voxelc.adapter.render;

import dev.voxelc.api.DebugViewMode;
import dev.voxelc.api.DiagnosticsSpi;
import dev.voxelc.api.FrameTelemetryRecord;
import dev.voxelc.api.GpuPassId;
import dev.voxelc.api.HardwareSnapshot;
import dev.voxelc.core.VoxelCCore;
import dev.voxelc.core.layout.GpuDiagnosticCountersLayout;
import dev.voxelc.core.telemetry.CounterReadbackLedger;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.core.telemetry.VulkanTimestampProfiler;
import dev.voxelc.core.vulkan.runtime.VmaVulkanRuntime;
import dev.voxelc.core.vulkan.runtime.VulkanDebugUtils;
import dev.voxelc.core.vulkan.runtime.VulkanSync2;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.client.Minecraft;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferMemoryBarrier2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages triple-buffered Vulkan GPU timestamp queries ({@link VulkanTimestampProfiler}) and
 * 80-byte {@code GpuDiagnosticCounters} host-visible readback ({@link CounterReadbackLedger}),
 * emitting structured diagnostic logs when GPU counters are read back or anomalous (0 visible
 * sections / 0 emitted quads despite resident sections).
 */
final class VoxelCGpuTelemetry implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VoxelCCore.modId());
    private static final int FRAMES_IN_FLIGHT = CounterReadbackLedger.FRAMES_IN_FLIGHT;

    private final CounterReadbackLedger counterLedger = new CounterReadbackLedger();
    private final long[] readbackBuffers = new long[FRAMES_IN_FLIGHT];
    private final long[] readbackAllocations = new long[FRAMES_IN_FLIGHT];
    private final ByteBuffer[] readbackMapped = new ByteBuffer[FRAMES_IN_FLIGHT];

    private VkDevice device;
    private long vmaAllocator;
    private long queryPool;
    private VulkanTimestampProfiler timestampProfiler;
    private TransferStatsLedger transferStats = new TransferStatsLedger();

    private CounterReadbackLedger.ReadbackResult lastCounters =
            CounterReadbackLedger.ReadbackResult.UNAVAILABLE;
    private VulkanTimestampProfiler.Snapshot lastTimings = VulkanTimestampProfiler.Snapshot.EMPTY;
    private int loggedCounterSamples;
    private VoxelCPerfLogWriter perfLogWriter;
    private boolean closed;

    void ensureReady(VmaVulkanRuntime runtime) {
        Objects.requireNonNull(runtime, "runtime");
        if (closed || this.device != null) {
            return;
        }
        this.device = runtime.device();
        this.vmaAllocator = runtime.allocatorHandle();
        this.transferStats = runtime.transferStats();

        float periodNs = 1.0f;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
            float reported = props.limits().timestampPeriod();
            if (Float.isFinite(reported) && reported > 0.0f) {
                periodNs = reported;
            }

            VkQueryPoolCreateInfo qpInfo =
                    VkQueryPoolCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                            .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                            .queryCount(VulkanTimestampProfiler.TOTAL_QUERIES);
            LongBuffer pPool = stack.mallocLong(1);
            int err = VK10.vkCreateQueryPool(device, qpInfo, null, pPool);
            if (err == VK10.VK_SUCCESS) {
                this.queryPool = pPool.get(0);
            } else {
                LOGGER.warn(
                        "VoxelC vkCreateQueryPool failed (VkResult {}); GPU timestamps unavailable.",
                        err);
            }

            for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
                VkBufferCreateInfo bInfo =
                        VkBufferCreateInfo.calloc(stack)
                                .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                                .size(GpuDiagnosticCountersLayout.BYTE_SIZE)
                                .usage(VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
                VmaAllocationCreateInfo aInfo =
                        VmaAllocationCreateInfo.calloc(stack)
                                .usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_HOST)
                                .flags(
                                        Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                                                | Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
                LongBuffer pBuf = stack.mallocLong(1);
                PointerBuffer pAlloc = stack.mallocPointer(1);
                VmaAllocationInfo allocOut = VmaAllocationInfo.calloc(stack);
                int bErr = Vma.vmaCreateBuffer(vmaAllocator, bInfo, aInfo, pBuf, pAlloc, allocOut);
                if (bErr == VK10.VK_SUCCESS && allocOut.pMappedData() != 0L) {
                    readbackBuffers[i] = pBuf.get(0);
                    VulkanDebugUtils.nameBuffer(
                            device, readbackBuffers[i], "telemetryReadback[" + i + "]");
                    readbackAllocations[i] = pAlloc.get(0);
                    readbackMapped[i] =
                            MemoryUtil.memByteBuffer(
                                            allocOut.pMappedData(),
                                            GpuDiagnosticCountersLayout.BYTE_SIZE)
                                    .order(ByteOrder.LITTLE_ENDIAN);
                } else {
                    LOGGER.warn(
                            "VoxelC VMA readback slot {} allocation failed (VkResult {}).",
                            i,
                            bErr);
                }
            }
        }
        this.timestampProfiler = new VulkanTimestampProfiler(periodNs);
        LOGGER.info(
                "VoxelC GPU telemetry initialized (timestampPeriod={} ns, queryPool=0x{}).",
                periodNs,
                Long.toHexString(queryPool));
    }

    /**
     * Polls completed {@code frameIndex - 3} timestamps &amp; diagnostic counters before resetting
     * the current ring slot for {@code frameIndex}.
     */
    void pollAndBeginFrame(
            VkCommandBuffer cmd, long frameIndex, DebugViewMode mode, int residentSections) {
        if (closed || device == null || frameIndex < 0L) {
            return;
        }
        if (timestampProfiler != null && queryPool != 0L) {
            VulkanTimestampProfiler.Snapshot snap =
                    timestampProfiler.readback(
                            frameIndex,
                            (firstQuery, queryCount, flags, out) -> {
                                int res =
                                        VK10.vkGetQueryPoolResults(
                                                device,
                                                queryPool,
                                                firstQuery,
                                                queryCount,
                                                out,
                                                Long.BYTES * 2L,
                                                flags);
                                return res == VK10.VK_SUCCESS || res == VK10.VK_NOT_READY;
                            });
            if (snap.readbackFrameIndex() >= 0L) {
                lastTimings = snap;
            }
            timestampProfiler.beginFrame(frameIndex, mode.isEnabled());
            int base = VulkanTimestampProfiler.baseQueryIndex(frameIndex);
            VK10.vkCmdResetQueryPool(
                    cmd, queryPool, base, VulkanTimestampProfiler.QUERIES_PER_FRAME);
            if (mode.isEnabled()) {
                VK10.vkCmdWriteTimestamp(
                        cmd,
                        VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                        queryPool,
                        VulkanTimestampProfiler.startQueryIndex(frameIndex, GpuPassId.FRAME_SPAN));
            }
        }

        CounterReadbackLedger.ReadbackResult rb =
                counterLedger.readback(
                        frameIndex,
                        slot -> {
                            ByteBuffer mapped = readbackMapped[slot];
                            if (mapped == null) {
                                return null;
                            }
                            mapped.position(0).limit(GpuDiagnosticCountersLayout.BYTE_SIZE);
                            return mapped;
                        });
        if (rb.activeFrame() && rb.counters() != null) {
            lastCounters = rb;
            logCountersIfNeeded(rb, residentSections);
        }
    }

    /** Records a start or end GPU timestamp query for a single compute/resolve pass. */
    void recordPassTimestamp(
            VkCommandBuffer cmd, long frameIndex, GpuPassId pass, boolean isStart) {
        if (closed
                || device == null
                || timestampProfiler == null
                || queryPool == 0L
                || frameIndex < 0L
                || pass == null
                || !pass.hasHardwareQueries()) {
            return;
        }
        int stage =
                isStart
                        ? VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
                        : VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
        int queryIdx =
                isStart
                        ? VulkanTimestampProfiler.startQueryIndex(frameIndex, pass)
                        : VulkanTimestampProfiler.endQueryIndex(frameIndex, pass);
        VK10.vkCmdWriteTimestamp(cmd, stage, queryPool, queryIdx);
        if (!isStart) {
            timestampProfiler.markPassWritten(frameIndex, pass);
        }
    }

    /**
     * Records end-of-frame GPU timestamp and copies the 80-byte {@code diagCounters} SSBO to the
     * host-visible readback slot for {@code frameIndex}.
     */
    void recordEndAndCounterCopy(
            VkCommandBuffer cmd, long frameIndex, long srcDiagCountersBuffer, DebugViewMode mode) {
        if (closed || device == null || frameIndex < 0L) {
            return;
        }
        boolean active = mode.isEnabled();
        counterLedger.recordFrameSubmission(frameIndex, mode, active);
        if (!active) {
            return;
        }

        if (timestampProfiler != null && queryPool != 0L) {
            VK10.vkCmdWriteTimestamp(
                    cmd,
                    VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    queryPool,
                    VulkanTimestampProfiler.endQueryIndex(frameIndex, GpuPassId.FRAME_SPAN));
            timestampProfiler.markPassWritten(frameIndex, GpuPassId.FRAME_SPAN);
        }

        int slot = CounterReadbackLedger.slotIndex(frameIndex);
        long dstBuf = readbackBuffers[slot];
        if (srcDiagCountersBuffer != 0L && dstBuf != 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferMemoryBarrier2.Buffer barrier =
                        VkBufferMemoryBarrier2.calloc(1, stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER_2)
                                .srcStageMask(VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                                .srcAccessMask(VK13.VK_ACCESS_2_SHADER_WRITE_BIT)
                                .dstStageMask(VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT)
                                .dstAccessMask(VK13.VK_ACCESS_2_TRANSFER_READ_BIT)
                                .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                                .buffer(srcDiagCountersBuffer)
                                .offset(0L)
                                .size(GpuDiagnosticCountersLayout.BYTE_SIZE);
                VkDependencyInfo dep =
                        VkDependencyInfo.calloc(stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                                .pBufferMemoryBarriers(barrier);
                VulkanSync2.cmdPipelineBarrier2(cmd, dep);

                VkBufferCopy.Buffer copy =
                        VkBufferCopy.calloc(1, stack)
                                .srcOffset(0L)
                                .dstOffset(0L)
                                .size(GpuDiagnosticCountersLayout.BYTE_SIZE);
                VK10.vkCmdCopyBuffer(cmd, srcDiagCountersBuffer, dstBuf, copy);
                transferStats.recordReadback(GpuDiagnosticCountersLayout.BYTE_SIZE, 1);
            }
        }
    }

    /** Records an {@code OFF}-mode frame into the ledger so stale ring slots are isolated. */
    void recordInactiveFrame(long frameIndex) {
        counterLedger.recordFrameSubmission(frameIndex, DebugViewMode.OFF, false);
        if (timestampProfiler != null && frameIndex >= 0L) {
            timestampProfiler.beginFrame(frameIndex, false);
        }
        transferStats.beginFrame();
    }

    /**
     * @return bytes uploaded host-to-device during the current frame.
     */
    long stagingUploadBytes() {
        return transferStats.uploadBytes();
    }

    /**
     * Starts PCIe transfer accounting for {@code frameIndex}.
     *
     * <p>Must be called at the very top of the frame step, <em>before</em> any {@code
     * vkCmdUpdateBuffer}/{@code vkCmdCopyBuffer} is recorded — {@code sectionOrder} uploads, the
     * Stream 2 ring copy, uniform updates and the diagnostic readback all land in this frame.
     */
    void beginTransferFrame() {
        transferStats.beginFrame();
    }

    /**
     * @return bytes read back device-to-host during the current frame.
     */
    long pcieReadbackBytes() {
        return transferStats.readbackBytes();
    }

    /**
     * @return {@code vkCmdCopyBuffer}/{@code vkCmdUpdateBuffer} upload submissions recorded this
     *     frame.
     */
    int pcieCopyCount() {
        return transferStats.uploadCopyCount();
    }

    /**
     * @return device-to-host readback copy submissions recorded this frame.
     */
    int pcieReadbackCopyCount() {
        return transferStats.readbackCopyCount();
    }

    /**
     * Returns the disjoint GPU pass sum published as {@code gpuTotalMs}.
     *
     * <p>Prefers the profiler's disjoint sum ({@code Snapshot#gpuTotalMs}) so the value is
     * consistent with {@link #passTimingsMs()} and leaves a non-zero {@code unattributedGpuMs}
     * whenever the enclosing {@code FRAME_SPAN} exceeds it. Falling back to the enclosing span here
     * would silently collapse {@code gpuTotalMs} into {@code gpuSpanMs} and pin {@code
     * unattributedGpuMs} to {@code 0}, which the Honest Metrics guideline forbids.
     *
     * @return disjoint GPU pass sum in milliseconds, or {@code NaN} when no pass was measured
     */
    double gpuTotalMs() {
        double disjoint = lastTimings.gpuTotalMs();
        if (Double.isFinite(disjoint)) {
            return disjoint;
        }
        double span = lastTimings.gpuSpanMs();
        return Double.isFinite(span) ? span : Double.NaN;
    }

    double gpuSpanMs() {
        return lastTimings.gpuSpanMs();
    }

    int measuredPassesMask() {
        return lastTimings.measuredPassesMask();
    }

    double[] passTimingsMs() {
        return lastTimings.passTimingsMs();
    }

    int[] diagnosticCountersArray() {
        int[] out = new int[FrameTelemetryRecord.DIAGNOSTIC_COUNTER_COUNT];
        fillDiagnosticCounters(lastCounters, out);
        return out;
    }

    boolean rasterCountersAvailable() {
        return lastCounters.rasterCountersAvailable();
    }

    static void fillDiagnosticCounters(CounterReadbackLedger.ReadbackResult rb, int[] out) {
        if (rb == null || !rb.activeFrame() || rb.counters() == null) {
            Arrays.fill(out, 0);
            return;
        }
        GpuDiagnosticCountersLayout.GpuDiagnosticCounters c = rb.counters();
        out[0] = (int) c.binIndexOverflows();
        out[1] = (int) c.visibleSections();
        out[2] = (int) c.culledSections();
        out[3] = (int) c.binnedQuads();
        out[4] = (int) c.rasterizedQuads();
        out[5] = (int) c.maxTileQuads();
        out[6] = (int) c.activeTiles();
        out[7] = (int) c.totalTileQuadsSum();
        out[8] = (int) c.hiZCulledSections();
        out[9] = (int) c.hiZResurrectedSections();
        out[10] = (int) c.setupOverflows();
        out[11] = (int) c.microRasterizedQuads();
        out[12] = (int) c.splitHeavyTiles();
        out[13] = (int) c.cutoutMaskHits();
        out[14] = (int) c.subblockEarlyZPruned();
        out[15] = (int) c.minActiveTileQuads();
        out[16] = c.heaviestTileId();
        out[17] = (int) c.rasterSharedAtomics();
        out[18] = (int) c.subblockSlotsTested();
        out[19] = (int) c.subblockSlotsAccepted();
    }

    private void logCountersIfNeeded(
            CounterReadbackLedger.ReadbackResult rb, int residentSections) {
        GpuDiagnosticCountersLayout.GpuDiagnosticCounters c = rb.counters();
        boolean zeroVisibleAnomaly =
                residentSections > 0
                        && c.visibleSections() == 0
                        && c.microRasterizedQuads() == 0
                        && c.rasterizedQuads() == 0;
        if (loggedCounterSamples < 3
                || (rb.readbackFrameIndex() % 120L == 0L)
                || (zeroVisibleAnomaly && loggedCounterSamples < 10)) {
            loggedCounterSamples++;
            if (zeroVisibleAnomaly) {
                LOGGER.warn(
                        "VoxelC GPU counters [frame={}, residentSections={}]: visibleSections=0, culledSections={}, hiZCulled={}, microQuads=0, rasterQuads=0 (check camera/frustum/sectionOrder).",
                        rb.readbackFrameIndex(),
                        residentSections,
                        c.culledSections(),
                        c.hiZCulledSections());
            } else {
                String line =
                        String.format(
                                "frame=%d gpuSpanMs=%s resident=%d visibleSections=%d culled=%d hiZCulled=%d microQuads=%d rasterQuads=%d binnedQuads=%d activeTiles=%d overflows=(%d,%d)",
                                rb.readbackFrameIndex(),
                                Double.isFinite(lastTimings.gpuSpanMs())
                                        ? String.format("%.3f", lastTimings.gpuSpanMs())
                                        : "n/a",
                                residentSections,
                                c.visibleSections(),
                                c.culledSections(),
                                c.hiZCulledSections(),
                                c.microRasterizedQuads(),
                                c.rasterizedQuads(),
                                c.binnedQuads(),
                                c.activeTiles(),
                                c.setupOverflows(),
                                c.binIndexOverflows());
                getOrCreatePerfLogWriter().appendLine(line);
            }
        }
    }

    void publishIfAttached(
            long frameIndex,
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            int dispatchedSlotBound,
            HardwareSnapshot liveHw) {
        publishIfAttached(
                frameIndex,
                mode,
                frameIntervalMs,
                cpuMs,
                viewportWidth,
                viewportHeight,
                residentSectionsValue,
                dispatchedSlotBound,
                liveHw,
                0,
                0);
    }

    void publishIfAttached(
            long frameIndex,
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            int dispatchedSlotBound,
            HardwareSnapshot liveHw,
            int dynamicQuadCount,
            int handQuadCount) {
        if (!DiagnosticsSpi.isAgentAttached()) {
            return;
        }
        DiagnosticsSpi.telemetrySink()
                .recordFrame(
                        buildTelemetryRecord(
                                frameIndex,
                                mode,
                                frameIntervalMs,
                                cpuMs,
                                viewportWidth,
                                viewportHeight,
                                residentSectionsValue,
                                dispatchedSlotBound,
                                stagingUploadBytes(),
                                pcieCopyCount(),
                                pcieReadbackCopyCount(),
                                pcieReadbackBytes(),
                                liveHw,
                                dynamicQuadCount,
                                handQuadCount));
    }

    FrameTelemetryRecord buildTelemetryRecord(
            long frameIndex,
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            int dispatchedSlotBound,
            long stagingUploadBytes,
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes,
            HardwareSnapshot liveHw) {
        return buildTelemetryRecord(
                frameIndex,
                mode,
                frameIntervalMs,
                cpuMs,
                viewportWidth,
                viewportHeight,
                residentSectionsValue,
                dispatchedSlotBound,
                stagingUploadBytes,
                pcieCopyCount,
                pcieReadbackCopyCount,
                pcieReadbackBytes,
                liveHw,
                0,
                0);
    }

    FrameTelemetryRecord buildTelemetryRecord(
            long frameIndex,
            DebugViewMode mode,
            double frameIntervalMs,
            double cpuMs,
            int viewportWidth,
            int viewportHeight,
            int residentSectionsValue,
            int dispatchedSlotBound,
            long stagingUploadBytes,
            int pcieCopyCount,
            int pcieReadbackCopyCount,
            long pcieReadbackBytes,
            HardwareSnapshot liveHw,
            int dynamicQuadCount,
            int handQuadCount) {
        return new FrameTelemetryRecord(
                frameIndex,
                mode,
                frameIntervalMs,
                Double.isFinite(cpuMs) ? cpuMs : 0.0,
                measuredPassesMask(),
                passTimingsMs(),
                diagnosticCountersArray(),
                gpuTotalMs(),
                gpuSpanMs(),
                Math.max(0, viewportWidth),
                Math.max(0, viewportHeight),
                residentSectionsValue,
                dispatchedSlotBound,
                stagingUploadBytes,
                pcieCopyCount,
                pcieReadbackCopyCount,
                pcieReadbackBytes,
                rasterCountersAvailable(),
                liveHw,
                Math.max(0, dynamicQuadCount),
                Math.max(0, handQuadCount));
    }

    private VoxelCPerfLogWriter getOrCreatePerfLogWriter() {
        if (perfLogWriter == null) {
            Minecraft mc = Minecraft.getInstance();
            Path gameDir =
                    (mc != null && mc.gameDirectory != null)
                            ? mc.gameDirectory.toPath()
                            : Path.of(".");
            perfLogWriter = VoxelCPerfLogWriter.forGameDirectory(gameDir);
        }
        return perfLogWriter;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (perfLogWriter != null) {
            perfLogWriter.close();
            perfLogWriter = null;
        }
        if (device != null && queryPool != 0L) {
            VK10.vkDestroyQueryPool(device, queryPool, null);
            queryPool = 0L;
        }
        if (vmaAllocator != 0L) {
            for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
                if (readbackBuffers[i] != 0L && readbackAllocations[i] != 0L) {
                    Vma.vmaDestroyBuffer(vmaAllocator, readbackBuffers[i], readbackAllocations[i]);
                    readbackBuffers[i] = 0L;
                    readbackAllocations[i] = 0L;
                    readbackMapped[i] = null;
                }
            }
        }
    }
}
