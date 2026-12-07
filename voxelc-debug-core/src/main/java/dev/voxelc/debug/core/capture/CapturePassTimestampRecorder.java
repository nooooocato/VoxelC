package dev.voxelc.debug.core.capture;

import java.nio.LongBuffer;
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
 * Cold-path per-pass Vulkan hardware timestamp recorder covering ALL executed World (~26 passes,
 * splitting Opaque vs Cutout raster, Hi-Z Stage A vs B, and all 8 Phase 2 sub-passes) and
 * First-Person Hand (10 passes) RenderGraph nodes.
 *
 * <p>Allocated lazily only during an armed cold-path capture ({@code 0 B} heap allocation and zero
 * GPU timestamp queries on the normal hot path) and destroyed cleanly on coordinator close.
 */
final class CapturePassTimestampRecorder implements AutoCloseable {

    private static final int MAX_PAIRS = 64;
    private static final int MAX_QUERIES = MAX_PAIRS * 2;

    /** Separated World and Hand per-pass GPU durations in milliseconds. */
    record PassTimings(Map<String, Double> worldMs, Map<String, Double> handMs) {
        static final PassTimings EMPTY = new PassTimings(Map.of(), Map.of());
    }

    private record RecordedPass(String passId, boolean isHand, int slot) {
    }

    private final List<RecordedPass> recordedPasses = new ArrayList<>(MAX_PAIRS);
    private VkDevice device;
    private long queryPool = VK10.VK_NULL_HANDLE;
    private double timestampPeriodNs = 1.0;
    private String openPassId;
    private int openSlot = -1;
    private boolean hasRecordedData;

    /** Resets the cold-path query pool once at the start of an armed World capture frame. */
    void beginWorldFrame(VkCommandBuffer cmd) {
        if (cmd == null) {
            return;
        }
        ensurePool(cmd.getDevice());
        recordedPasses.clear();
        openPassId = null;
        openSlot = -1;
        hasRecordedData = false;
        if (queryPool != VK10.VK_NULL_HANDLE) {
            VK10.vkCmdResetQueryPool(cmd, queryPool, 0, MAX_QUERIES);
        }
    }

    /** Records begin/end hardware timestamps around every real World or Hand RenderGraph pass. */
    void onPassBoundary(VkCommandBuffer cmd, String passId, boolean begin, boolean isHand) {
        if (cmd == null || queryPool == VK10.VK_NULL_HANDLE || passId == null || "present_transition".equals(passId)) {
            return;
        }
        if (begin) {
            if (recordedPasses.size() >= MAX_PAIRS) {
                return;
            }
            int slot = recordedPasses.size();
            recordedPasses.add(new RecordedPass(passId, isHand, slot));
            openPassId = passId;
            openSlot = slot;
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, queryPool, slot * 2);
        } else if (openSlot >= 0 && passId.equals(openPassId)) {
            VK10.vkCmdWriteTimestamp(cmd, VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queryPool, openSlot * 2 + 1);
            openPassId = null;
            openSlot = -1;
            hasRecordedData = true;
        }
    }

    /** Reads back World + Hand per-pass GPU durations in milliseconds once N+3 frames have elapsed. */
    PassTimings readTimings() {
        if (!hasRecordedData || queryPool == VK10.VK_NULL_HANDLE || device == null || recordedPasses.isEmpty()) {
            return PassTimings.EMPTY;
        }
        int pairCount = recordedPasses.size();
        int queryCount = pairCount * 2;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer buf = stack.mallocLong(queryCount);
            int rc = VK10.vkGetQueryPoolResults(
                    device, queryPool, 0, queryCount, buf, Long.BYTES,
                    VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WAIT_BIT);
            if (rc != VK10.VK_SUCCESS) {
                return PassTimings.EMPTY;
            }
            Map<String, Double> world = new LinkedHashMap<>();
            Map<String, Double> hand = new LinkedHashMap<>();
            for (RecordedPass rp : recordedPasses) {
                long start = buf.get(rp.slot() * 2);
                long end = buf.get(rp.slot() * 2 + 1);
                double ms = end >= start ? ((end - start) * timestampPeriodNs * 1e-6) : 0.0;
                (rp.isHand() ? hand : world).put(rp.passId(), ms);
            }
            return new PassTimings(
                    world.isEmpty() ? Map.of() : Collections.unmodifiableMap(world),
                    hand.isEmpty() ? Map.of() : Collections.unmodifiableMap(hand));
        } finally {
            hasRecordedData = false;
        }
    }

    private void ensurePool(VkDevice dev) {
        if (dev == null) {
            return;
        }
        if (queryPool != VK10.VK_NULL_HANDLE && device == dev) {
            return;
        }
        close();
        this.device = dev;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(dev.getPhysicalDevice(), props);
            float period = props.limits().timestampPeriod();
            this.timestampPeriodNs = period > 0.0f ? period : 1.0;

            VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
                    .queryType(VK10.VK_QUERY_TYPE_TIMESTAMP)
                    .queryCount(MAX_QUERIES);
            LongBuffer pPool = stack.mallocLong(1);
            if (VK10.vkCreateQueryPool(dev, info, null, pPool) == VK10.VK_SUCCESS) {
                this.queryPool = pPool.get(0);
            }
        }
    }

    @Override
    public void close() {
        if (queryPool != VK10.VK_NULL_HANDLE && device != null) {
            VK10.vkDestroyQueryPool(device, queryPool, null);
        }
        queryPool = VK10.VK_NULL_HANDLE;
        device = null;
        recordedPasses.clear();
        openPassId = null;
        openSlot = -1;
        hasRecordedData = false;
    }
}
