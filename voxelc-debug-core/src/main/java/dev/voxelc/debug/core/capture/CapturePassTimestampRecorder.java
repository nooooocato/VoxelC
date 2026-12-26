package dev.voxelc.debug.core.capture;

import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

/**
 * Cold-path per-pass Vulkan hardware timestamp recorder covering ALL executed World (~26 passes)
 * and First-Person Hand (2 or 10 passes) RenderGraph nodes.
 *
 * <p>Uses a pool of dedicated per-session {@code VkQueryPool} slots so concurrent in-flight
 * captures (e.g. {@code profile-passes --samples 5}) never overwrite each other's query pools.
 * Completed {@code (begin, end)} pairs are read with {@code VK_QUERY_RESULT_WITH_AVAILABILITY_BIT}
 * (never blocking on unwritten end queries), and retired pools are released via {@link
 * CaptureStagingPool#retireResource} when destroyed mid-run.
 */
final class CapturePassTimestampRecorder implements AutoCloseable {

    private static final int MAX_PAIRS = 64;
    private static final int MAX_QUERIES = MAX_PAIRS * 2;

    /** Separated World and Hand per-pass GPU durations in milliseconds. */
    record PassTimings(Map<String, Double> worldMs, Map<String, Double> handMs) {
        static final PassTimings EMPTY = new PassTimings(Map.of(), Map.of());
    }

    private record RecordedPass(String passId, boolean isHand, int slot) {}

    /**
     * Dedicated query-pool slot bound to at most one in-flight {@link CaptureSession} at a time.
     */
    static final class TimestampSlot {
        private final VkDevice device;
        private final long queryPool;
        private final double timestampPeriodNs;
        private final List<RecordedPass> completedPasses = new ArrayList<>(MAX_PAIRS);
        private int nextPairIndex;
        private String openPassId;
        private int openPairIndex = -1;
        private boolean openIsHand;

        TimestampSlot(VkDevice device, long queryPool, double timestampPeriodNs) {
            this.device = device;
            this.queryPool = queryPool;
            this.timestampPeriodNs = timestampPeriodNs;
        }

        void resetForFrame(VkCommandBuffer cmd) {
            completedPasses.clear();
            nextPairIndex = 0;
            openPassId = null;
            openPairIndex = -1;
            openIsHand = false;
            if (cmd != null && queryPool != VK10.VK_NULL_HANDLE) {
                VK10.vkCmdResetQueryPool(cmd, queryPool, 0, MAX_QUERIES);
            }
        }

        void recordBoundary(VkCommandBuffer cmd, String passId, boolean begin, boolean isHand) {
            if (cmd == null
                    || queryPool == VK10.VK_NULL_HANDLE
                    || passId == null
                    || "present_transition".equals(passId)) {
                return;
            }
            if (begin) {
                if (nextPairIndex >= MAX_PAIRS) {
                    return;
                }
                int pairIdx = nextPairIndex;
                openPassId = passId;
                openPairIndex = pairIdx;
                openIsHand = isHand;
                VK10.vkCmdWriteTimestamp(
                        cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, pairIdx * 2);
            } else if (openPairIndex >= 0 && passId.equals(openPassId)) {
                VK10.vkCmdWriteTimestamp(
                        cmd,
                        VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                        queryPool,
                        openPairIndex * 2 + 1);
                completedPasses.add(new RecordedPass(passId, openIsHand, openPairIndex));
                nextPairIndex++;
                openPassId = null;
                openPairIndex = -1;
            }
        }

        PassTimings readTimings() {
            if (queryPool == VK10.VK_NULL_HANDLE || device == null || completedPasses.isEmpty()) {
                return PassTimings.EMPTY;
            }
            int queryCount = nextPairIndex * 2;
            if (queryCount <= 0) {
                return PassTimings.EMPTY;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                // Each query writes [uint64 timestamp, uint64 availability] -> 2 longs per query.
                LongBuffer buf = stack.mallocLong(queryCount * 2);
                int rc =
                        VK10.vkGetQueryPoolResults(
                                device,
                                queryPool,
                                0,
                                queryCount,
                                buf,
                                2L * Long.BYTES,
                                VK10.VK_QUERY_RESULT_64_BIT
                                        | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
                if (rc != VK10.VK_SUCCESS && rc != VK10.VK_NOT_READY) {
                    return PassTimings.EMPTY;
                }
                Map<String, Double> world = new LinkedHashMap<>();
                Map<String, Double> hand = new LinkedHashMap<>();
                for (RecordedPass rp : completedPasses) {
                    int startBase = rp.slot() * 4;
                    int endBase = startBase + 2;
                    long startAvail = buf.get(startBase + 1);
                    long endAvail = buf.get(endBase + 1);
                    if (startAvail == 0L || endAvail == 0L) {
                        continue;
                    }
                    long start = buf.get(startBase);
                    long end = buf.get(endBase);
                    double ms = end >= start ? ((end - start) * timestampPeriodNs * 1e-6) : 0.0;
                    (rp.isHand() ? hand : world).put(rp.passId(), ms);
                }
                return new PassTimings(
                        world.isEmpty() ? Map.of() : Collections.unmodifiableMap(world),
                        hand.isEmpty() ? Map.of() : Collections.unmodifiableMap(hand));
            }
        }

        void clearRecorded() {
            completedPasses.clear();
            nextPairIndex = 0;
            openPassId = null;
            openPairIndex = -1;
        }

        AutoCloseable destroyAction() {
            long pool = queryPool;
            VkDevice dev = device;
            return () -> {
                if (pool != VK10.VK_NULL_HANDLE && dev != null) {
                    VK10.vkDestroyQueryPool(dev, pool, null);
                }
            };
        }
    }

    private final ArrayDeque<TimestampSlot> freeSlots = new ArrayDeque<>();
    private final List<TimestampSlot> allSlots = new ArrayList<>();
    private VkDevice activeDevice;
    private double activeTimestampPeriodNs = 1.0;
    private TimestampSlot currentRecordingSlot;

    /** Acquires an exclusive query-pool slot for a new armed World capture frame and resets it. */
    synchronized TimestampSlot beginWorldFrame(
            VkCommandBuffer cmd, CaptureStagingPool stagingPool, long frameIndex) {
        if (cmd == null) {
            currentRecordingSlot = null;
            return null;
        }
        VkDevice dev = cmd.getDevice();
        if (dev == null) {
            currentRecordingSlot = null;
            return null;
        }
        if (activeDevice != null && activeDevice != dev) {
            retireAllSlots(stagingPool, frameIndex);
        }
        if (activeDevice != dev) {
            activeDevice = dev;
            activeTimestampPeriodNs = queryTimestampPeriodNs(dev);
        }
        TimestampSlot slot = freeSlots.pollFirst();
        if (slot == null) {
            slot = createSlot(dev, activeTimestampPeriodNs);
            if (slot != null) {
                allSlots.add(slot);
            }
        }
        currentRecordingSlot = slot;
        if (slot != null) {
            slot.resetForFrame(cmd);
        }
        return slot;
    }

    /** Re-attaches an active World capture's query-pool slot for its matching Hand sub-frame. */
    synchronized void bindHandSubFrameSlot(TimestampSlot slot) {
        currentRecordingSlot = slot;
    }

    /** Detaches the active recording slot once World or Hand command recording finishes. */
    synchronized void unbindRecordingSlot() {
        currentRecordingSlot = null;
    }

    /** Records begin/end hardware timestamps on the currently bound recording slot. */
    void onPassBoundary(VkCommandBuffer cmd, String passId, boolean begin, boolean isHand) {
        TimestampSlot slot = currentRecordingSlot;
        if (slot != null) {
            slot.recordBoundary(cmd, passId, begin, isHand);
        }
    }

    /** Reads timings from {@code slot} at N+3 and returns {@code slot} to the free pool. */
    synchronized PassTimings readAndRelease(
            TimestampSlot slot, CaptureStagingPool stagingPool, long currentFrameIndex) {
        if (slot == null) {
            return PassTimings.EMPTY;
        }
        PassTimings timings = slot.readTimings();
        releaseSlotLocked(slot, stagingPool, currentFrameIndex);
        return timings;
    }

    /** Releases {@code slot} without reading results (e.g., on capture cancellation). */
    synchronized void releaseWithoutRead(
            TimestampSlot slot, CaptureStagingPool stagingPool, long currentFrameIndex) {
        if (slot == null) {
            return;
        }
        releaseSlotLocked(slot, stagingPool, currentFrameIndex);
    }

    private void releaseSlotLocked(
            TimestampSlot slot, CaptureStagingPool stagingPool, long currentFrameIndex) {
        if (currentRecordingSlot == slot) {
            currentRecordingSlot = null;
        }
        slot.clearRecorded();
        if (slot.device == activeDevice && allSlots.contains(slot)) {
            if (!freeSlots.contains(slot)) {
                freeSlots.addLast(slot);
            }
        } else if (stagingPool != null) {
            stagingPool.retireResource(slot.destroyAction(), currentFrameIndex);
        }
    }

    /** Retires all created query pools through {@code stagingPool}'s deferred close queue. */
    synchronized void retireAllSlots(CaptureStagingPool stagingPool, long currentFrameIndex) {
        currentRecordingSlot = null;
        freeSlots.clear();
        for (TimestampSlot slot : allSlots) {
            if (stagingPool != null) {
                stagingPool.retireResource(slot.destroyAction(), currentFrameIndex);
            } else {
                try {
                    slot.destroyAction().close();
                } catch (Exception _) {
                    // Best-effort cleanup.
                }
            }
        }
        allSlots.clear();
        activeDevice = null;
    }

    @Override
    public synchronized void close() {
        retireAllSlots(null, Long.MAX_VALUE);
    }

    private static double queryTimestampPeriodNs(VkDevice dev) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(dev.getPhysicalDevice(), props);
            float period = props.limits().timestampPeriod();
            return period > 0.0f ? period : 1.0;
        }
    }

    private static TimestampSlot createSlot(VkDevice dev, double periodNs) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkQueryPoolCreateInfo info =
                    VkQueryPoolCreateInfo.calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                            .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                            .queryCount(MAX_QUERIES);
            LongBuffer pPool = stack.mallocLong(1);
            if (VK10.vkCreateQueryPool(dev, info, null, pPool) == VK10.VK_SUCCESS) {
                return new TimestampSlot(dev, pPool.get(0), periodNs);
            }
            return null;
        }
    }
}
