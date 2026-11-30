package dev.voxelc.core.vulkan.compute;

import dev.voxelc.core.layout.PrimId;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * Maintains front-to-back distance-sorted resident section slot indices for {@code quad_setup}
 * to maximize Read-Before-Atomic Early-Z rejection on the 64-bit {@code visBuffer} (Spec Sections 4.4 &amp; 5.3).
 *
 * <p>Key invariants:
 * <ul>
 *   <li>Hard resident section ceiling: {@link PrimId#MAX_RESIDENT_SECTIONS} (16,384).</li>
 *   <li>16-block camera movement hysteresis before re-sorting.</li>
 *   <li>256-slot active slot bound growth threshold before re-sorting.</li>
 *   <li>Uploads via 16 KiB ({@code 4096} uint32) {@code vkCmdUpdateBuffer} chunks, each inside an
 *       isolated pushed/popped {@link MemoryStack} frame to prevent 64 KiB thread stack overflow.</li>
 * </ul>
 */
public final class SectionSortOrder {

    /** Hard ceiling enforced by 14-bit {@link PrimId#ownerSlot}. */
    public static final int MAX_RESIDENT_SECTIONS = PrimId.MAX_RESIDENT_SECTIONS;
    /** Camera movement hysteresis in blocks before triggering a re-sort. */
    public static final double HYSTERESIS_BLOCKS = 16.0;
    private static final double HYSTERESIS_BLOCKS_SQ = HYSTERESIS_BLOCKS * HYSTERESIS_BLOCKS;
    /** Resident slot-bound change threshold before triggering a re-sort. */
    public static final int SLOT_GROWTH_THRESHOLD = 256;
    /** Maximum {@code uint32} entries uploaded per 16 KiB {@code vkCmdUpdateBuffer} chunk. */
    public static final int CHUNK_INTS = 4096;
    /** Chunk byte size (16 KiB). */
    public static final int CHUNK_BYTES = CHUNK_INTS * Integer.BYTES;

    /**
     * Read-only view of resident section metadata needed for distance sorting.
     */
    public interface ResidentSectionSource {
        /** Returns whether {@code slot} currently holds a live resident section. */
        boolean isActive(int slot);

        /** Returns the world section X coordinate of {@code slot}. */
        int sectionX(int slot);

        /** Returns the world section Y coordinate of {@code slot}. */
        int sectionY(int slot);

        /** Returns the world section Z coordinate of {@code slot}. */
        int sectionZ(int slot);
    }

    /**
     * Sink for chunked 16 KiB buffer uploads (real {@code vkCmdUpdateBuffer} or headless test recorder).
     */
    @FunctionalInterface
    public interface ChunkUploadSink {
        /**
         * Uploads one chunk of little-endian sorted slot indices into {@code dstBuffer} at {@code dstOffsetBytes}.
         *
         * @param dstBuffer      target {@code VkBuffer} handle
         * @param dstOffsetBytes byte offset in {@code dstBuffer}
         * @param chunkData      stack-allocated little-endian {@link ByteBuffer} (size &lt;= 16 KiB)
         */
        void updateBuffer(long dstBuffer, long dstOffsetBytes, ByteBuffer chunkData);

        /**
         * Wraps this sink so every uploaded chunk is also reported to {@code ledger} as one PCIe
         * transfer, keeping {@code vkCmdUpdateBuffer} bandwidth visible without touching call sites.
         *
         * @param ledger transfer statistics ledger owned by the Vulkan runtime
         * @return recording sink
         */
        default ChunkUploadSink recordingTo(TransferStatsLedger ledger) {
            Objects.requireNonNull(ledger, "ledger");
            return (dstBuffer, dstOffsetBytes, chunkData) -> {
                int byteLength = chunkData.remaining();
                updateBuffer(dstBuffer, dstOffsetBytes, chunkData);
                ledger.recordUpload(byteLength, 1);
            };
        }
    }

    private int[] sortedSlots = new int[0];
    private long[] sortKeys = new long[0];
    private int sortedSlotCount;
    private boolean hasSorted;
    private double lastSortCamX;
    private double lastSortCamY;
    private double lastSortCamZ;
    private int lastSortedSlotBound;

    /**
     * Evaluates whether a re-sort is required given the current camera block position and active slot bound.
     *
     * @param camBlockX       camera world X in blocks
     * @param camBlockY       camera world Y in blocks
     * @param camBlockZ       camera world Z in blocks
     * @param activeSlotBound current upper bound of active section slots in {@code [0, 16_384]}
     * @param forceResort     {@code true} to bypass hysteresis and growth thresholds
     * @return {@code true} if {@link #updateAndUpload} should re-sort and upload
     */
    public boolean needsResort(
            double camBlockX,
            double camBlockY,
            double camBlockZ,
            int activeSlotBound,
            boolean forceResort
    ) {
        validateSlotBound(activeSlotBound);
        if (activeSlotBound == 0) {
            return false;
        }
        if (forceResort || !hasSorted) {
            return true;
        }
        if (Math.abs(activeSlotBound - lastSortedSlotBound) >= SLOT_GROWTH_THRESHOLD
                || activeSlotBound > sortedSlotCount) {
            return true;
        }
        double dx = camBlockX - lastSortCamX;
        double dy = camBlockY - lastSortCamY;
        double dz = camBlockZ - lastSortCamZ;
        return (dx * dx + dy * dy + dz * dz) >= HYSTERESIS_BLOCKS_SQ;
    }

    /**
     * Re-sorts resident slots front-to-back if needed and uploads them to {@code sectionOrderBuffer}
     * via isolated 16 KiB {@link MemoryStack} frames calling {@link VK10#vkCmdUpdateBuffer}.
     *
     * @param commandBuffer      active Vulkan command buffer
     * @param sectionOrderBuffer destination {@code sectionOrder} {@code VkBuffer} handle
     * @param camBlockX          camera world X in blocks
     * @param camBlockY          camera world Y in blocks
     * @param camBlockZ          camera world Z in blocks
     * @param activeSlotBound    active section slot upper bound in {@code [0, 16_384]}
     * @param source             resident section metadata source
     * @param forceResort        {@code true} to force immediate re-sort and upload
     * @return {@code true} if a sort + upload was performed
     */
    public boolean updateAndUpload(
            VkCommandBuffer commandBuffer,
            long sectionOrderBuffer,
            double camBlockX,
            double camBlockY,
            double camBlockZ,
            int activeSlotBound,
            ResidentSectionSource source,
            boolean forceResort
    ) {
        return updateAndUpload(
                sectionOrderBuffer,
                camBlockX,
                camBlockY,
                camBlockZ,
                activeSlotBound,
                source,
                forceResort,
                (dstBuf, dstOff, data) -> VK10.vkCmdUpdateBuffer(commandBuffer, dstBuf, dstOff, data)
        );
    }

    /**
     * Re-sorts resident slots front-to-back if needed and uploads via {@code uploadSink} in isolated
     * 16 KiB {@link MemoryStack} frames (Spec Section 5.3).
     *
     * @param sectionOrderBuffer destination {@code VkBuffer} handle
     * @param camBlockX          camera world X in blocks
     * @param camBlockY          camera world Y in blocks
     * @param camBlockZ          camera world Z in blocks
     * @param activeSlotBound    active section slot upper bound in {@code [0, 16_384]}
     * @param source             resident section metadata source
     * @param forceResort        {@code true} to force immediate re-sort and upload
     * @param uploadSink         chunk upload sink
     * @return {@code true} if a sort + upload was performed
     */
    public boolean updateAndUpload(
            long sectionOrderBuffer,
            double camBlockX,
            double camBlockY,
            double camBlockZ,
            int activeSlotBound,
            ResidentSectionSource source,
            boolean forceResort,
            ChunkUploadSink uploadSink
    ) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(uploadSink, "uploadSink");
        if (!needsResort(camBlockX, camBlockY, camBlockZ, activeSlotBound, forceResort)) {
            return false;
        }

        sortSlots(camBlockX, camBlockY, camBlockZ, activeSlotBound, source);
        uploadInIsolatedChunks(sectionOrderBuffer, activeSlotBound, uploadSink);

        this.hasSorted = true;
        this.lastSortCamX = camBlockX;
        this.lastSortCamY = camBlockY;
        this.lastSortCamZ = camBlockZ;
        this.lastSortedSlotBound = activeSlotBound;
        return true;
    }

    /**
     * Uploads a pre-filtered compact array of resident section slots via {@link VK10#vkCmdUpdateBuffer}
     * in isolated 16 KiB {@link MemoryStack} frames.
     *
     * @param commandBuffer      active Vulkan command buffer
     * @param sectionOrderBuffer destination {@code sectionOrder} {@code VkBuffer} handle
     * @param slots              pre-filtered slot array (front-to-back ordered)
     * @param count              number of valid entries in {@code slots} ({@code [0, MAX_RESIDENT_SECTIONS]})
     * @return {@code count}
     */
    public int uploadFilteredSlots(
            VkCommandBuffer commandBuffer,
            long sectionOrderBuffer,
            int[] slots,
            int count
    ) {
        return uploadFilteredSlots(
                sectionOrderBuffer,
                slots,
                count,
                (dstBuf, dstOff, data) -> VK10.vkCmdUpdateBuffer(commandBuffer, dstBuf, dstOff, data)
        );
    }

    /**
     * Uploads a pre-filtered compact array of resident section slots via {@code uploadSink}
     * in isolated 16 KiB {@link MemoryStack} frames.
     *
     * @param sectionOrderBuffer destination {@code VkBuffer} handle
     * @param slots              pre-filtered slot array (front-to-back ordered)
     * @param count              number of valid entries in {@code slots} ({@code [0, MAX_RESIDENT_SECTIONS]})
     * @param uploadSink         chunk upload sink
     * @return {@code count}
     */
    public int uploadFilteredSlots(
            long sectionOrderBuffer,
            int[] slots,
            int count,
            ChunkUploadSink uploadSink
    ) {
        Objects.requireNonNull(slots, "slots");
        Objects.requireNonNull(uploadSink, "uploadSink");
        validateSlotBound(count);
        if (count > slots.length) {
            throw new IllegalArgumentException("count (" + count + ") exceeds slots.length (" + slots.length + ")");
        }
        if (sortedSlots.length < count) {
            sortedSlots = new int[count];
        }
        if (count > 0) {
            System.arraycopy(slots, 0, sortedSlots, 0, count);
            uploadInIsolatedChunks(sectionOrderBuffer, count, uploadSink);
        }
        this.sortedSlotCount = count;
        this.hasSorted = false;
        this.lastSortedSlotBound = count;
        return count;
    }

    /**
     * Returns a defensive copy of the most recently sorted section slot order.
     *
     * @return sorted slot array of length {@link #sortedSlotCount()}
     */
    public int[] sortedSlotsSnapshot() {
        return Arrays.copyOf(sortedSlots, sortedSlotCount);
    }

    /**
     * Returns the number of slots currently represented in {@link #sortedSlotsSnapshot()}.
     *
     * @return sorted slot count
     */
    public int sortedSlotCount() {
        return sortedSlotCount;
    }

    /**
     * Resets cached hysteresis state (e.g. on world switch or arena reset).
     */
    public void reset() {
        hasSorted = false;
        sortedSlotCount = 0;
        lastSortedSlotBound = 0;
    }

    private void sortSlots(
            double camBlockX,
            double camBlockY,
            double camBlockZ,
            int activeSlotBound,
            ResidentSectionSource source
    ) {
        if (sortedSlots.length < activeSlotBound) {
            sortedSlots = new int[activeSlotBound];
            sortKeys = new long[activeSlotBound];
        }

        // Pack (inactiveFlag[62] | quantizedDistSq[61:14] | slot[13:0]) into an unsigned-monotonic signed long.
        // Active sections always precede inactive/empty slots; ties break by ascending slot index.
        final long maxDistKey = (1L << 48) - 1L;
        for (int slot = 0; slot < activeSlotBound; slot++) {
            long key;
            if (!source.isActive(slot)) {
                key = (1L << 62) | (long) slot;
            } else {
                double centerX = source.sectionX(slot) * 16.0 + 8.0;
                double centerY = source.sectionY(slot) * 16.0 + 8.0;
                double centerZ = source.sectionZ(slot) * 16.0 + 8.0;
                double dx = centerX - camBlockX;
                double dy = centerY - camBlockY;
                double dz = centerZ - camBlockZ;
                long distSq = Math.min(maxDistKey, Math.round(dx * dx + dy * dy + dz * dz));
                key = (distSq << PrimId.OWNER_SLOT_BITS) | (long) slot;
            }
            sortKeys[slot] = key;
        }

        Arrays.sort(sortKeys, 0, activeSlotBound);
        for (int i = 0; i < activeSlotBound; i++) {
            sortedSlots[i] = (int) (sortKeys[i] & PrimId.MAX_OWNER_SLOT);
        }
        sortedSlotCount = activeSlotBound;
    }

    private void uploadInIsolatedChunks(
            long sectionOrderBuffer,
            int activeSlotBound,
            ChunkUploadSink uploadSink
    ) {
        int offsetInts = 0;
        while (offsetInts < activeSlotBound) {
            int countInts = Math.min(CHUNK_INTS, activeSlotBound - offsetInts);
            int byteSize = countInts * Integer.BYTES;
            long byteOffset = (long) offsetInts * Integer.BYTES;

            // Isolate every 16 KiB chunk in its own MemoryStack frame (Spec Section 5.3).
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer chunk = stack.malloc(byteSize).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < countInts; i++) {
                    chunk.putInt(i * Integer.BYTES, sortedSlots[offsetInts + i]);
                }
                chunk.position(0).limit(byteSize);
                uploadSink.updateBuffer(sectionOrderBuffer, byteOffset, chunk);
            }
            offsetInts += countInts;
        }
    }

    private static void validateSlotBound(int activeSlotBound) {
        if (activeSlotBound < 0 || activeSlotBound > MAX_RESIDENT_SECTIONS) {
            throw new IllegalArgumentException(
                    "activeSlotBound must be in [0, " + MAX_RESIDENT_SECTIONS + "], got " + activeSlotBound
            );
        }
    }
}
