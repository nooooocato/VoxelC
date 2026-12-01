package dev.voxelc.core.vulkan.runtime;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Triple-buffered persistent mapped staging belt (FR-3) replacing per-write
 * {@code vmaCreateBuffer}/{@code vmaDestroyBuffer} staging allocations.
 *
 * <p>Each frame slot owns a persistent host-mapped slab. Writes append linearly with 16-byte
 * alignment and are grouped per destination {@code VkBuffer} (coalescing contiguous regions) into
 * minimal {@code vkCmdCopyBuffer} submissions. Oversized writes or slab overflows fall back
 * elastically to temporary staging buffers retired via a 3-frame {@link DeferredCloseQueue}.
 */
public final class RingStagingBelt implements AutoCloseable {

    /** Triple-buffered ring depth matching {@code FRAMES_IN_FLIGHT = 3}. */
    public static final int FRAMES_IN_FLIGHT = 3;

    /** Default per-frame slab size (8 MiB, 24 MiB total across 3 frames). */
    public static final long DEFAULT_SLAB_BYTES = 8L << 20;

    private static final long ALIGNMENT = 16L;

    /** Native slab / overflow buffer handle + mapped view. */
    public record SlabBuffer(long buffer, long allocation, ByteBuffer mapped, long byteSize) {
    }

    /** Single {@code VkBufferCopy} region. */
    public record CopyRegion(long srcOffset, long dstOffset, long size) {
    }

    /** Native Vulkan/VMA operations abstracted for headless unit testing. */
    public interface SlabOps {
        SlabBuffer createSlab(long byteSize);

        SlabBuffer createOverflowBuffer(ByteBuffer src);

        void destroyBuffer(SlabBuffer buffer);

        void flushSlabRange(SlabBuffer slab, long offset, long size);

        void cmdCopyRegions(long srcBuffer, long dstBuffer, List<CopyRegion> regions);
    }

    private record OverflowCopy(SlabBuffer buffer, long dstBuffer, long dstOffset, long size) {
    }

    private final long slabBytes;
    private final SlabOps ops;
    private final SlabBuffer[] slabs = new SlabBuffer[FRAMES_IN_FLIGHT];
    private final Map<Long, List<CopyRegion>> slabCopiesByDst = new LinkedHashMap<>();
    private final List<OverflowCopy> overflowCopies = new ArrayList<>();
    private final DeferredCloseQueue<AutoCloseable> retiredOverflow = new DeferredCloseQueue<>(FRAMES_IN_FLIGHT);

    private int activeSlot;
    private long headOffset;
    private long pendingBytes;
    private long lastFlushedBytes;
    private boolean closed;

    /**
     * Creates a 3-frame ring staging belt with {@code slabBytes} per frame slot.
     *
     * @param slabBytes per-frame slab capacity in bytes ({@code > 0})
     * @param ops       Vulkan/VMA slab backend
     */
    public RingStagingBelt(long slabBytes, SlabOps ops) {
        if (slabBytes <= 0L) {
            throw new IllegalArgumentException("slabBytes must be > 0, got " + slabBytes);
        }
        this.slabBytes = slabBytes;
        this.ops = Objects.requireNonNull(ops, "ops");
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            slabs[i] = ops.createSlab(slabBytes);
        }
    }

    /**
     * Stages {@code src.remaining()} bytes for copy to {@code (dstBuffer, dstOffset)}.
     */
    public void stage(long dstBuffer, long dstOffset, ByteBuffer src) {
        ensureOpen();
        Objects.requireNonNull(src, "src");
        int len = src.remaining();
        if (len == 0) {
            return;
        }
        long alignedHead = alignUp(headOffset, ALIGNMENT);
        if (len <= slabBytes && alignedHead + len <= slabBytes) {
            SlabBuffer slab = slabs[activeSlot];
            ByteBuffer mapped = slab.mapped();
            ByteBuffer dstSlice = mapped.duplicate();
            dstSlice.position((int) alignedHead);
            dstSlice.put(src.slice());
            headOffset = alignedHead + len;
            addCoalescedRegion(dstBuffer, alignedHead, dstOffset, len);
        } else {
            SlabBuffer overflow = ops.createOverflowBuffer(src);
            overflowCopies.add(new OverflowCopy(overflow, dstBuffer, dstOffset, len));
        }
        pendingBytes += len;
    }

    /**
     * Flushes all staged writes for the active frame slot and returns the number of
     * {@code vkCmdCopyBuffer} submissions emitted.
     *
     * @param frameIndex monotonic render frame index
     * @return number of copy commands emitted
     */
    public int flush(long frameIndex) {
        ensureOpen();
        retiredOverflow.drainExpired(frameIndex);
        lastFlushedBytes = pendingBytes;
        if (slabCopiesByDst.isEmpty() && overflowCopies.isEmpty()) {
            pendingBytes = 0L;
            return 0;
        }

        int copyCommands = 0;
        if (!slabCopiesByDst.isEmpty()) {
            SlabBuffer slab = slabs[activeSlot];
            if (headOffset > 0L) {
                ops.flushSlabRange(slab, 0L, headOffset);
            }
            for (Map.Entry<Long, List<CopyRegion>> entry : slabCopiesByDst.entrySet()) {
                ops.cmdCopyRegions(slab.buffer(), entry.getKey(), entry.getValue());
                copyCommands++;
            }
            slabCopiesByDst.clear();
        }

        for (OverflowCopy oc : overflowCopies) {
            ops.cmdCopyRegions(
                    oc.buffer().buffer(),
                    oc.dstBuffer(),
                    List.of(new CopyRegion(0L, oc.dstOffset(), oc.size())));
            retiredOverflow.retire(() -> ops.destroyBuffer(oc.buffer()), frameIndex);
            copyCommands++;
        }
        overflowCopies.clear();

        headOffset = 0L;
        pendingBytes = 0L;
        activeSlot = (activeSlot + 1) % FRAMES_IN_FLIGHT;
        return copyCommands;
    }

    /** Returns the total bytes flushed in the most recent {@link #flush(long)} call. */
    public long lastFlushedBytes() {
        return lastFlushedBytes;
    }

    private void addCoalescedRegion(long dstBuffer, long srcOffset, long dstOffset, long len) {
        List<CopyRegion> regions = slabCopiesByDst.computeIfAbsent(dstBuffer, _ -> new ArrayList<>());
        if (!regions.isEmpty()) {
            CopyRegion prev = regions.get(regions.size() - 1);
            if (prev.srcOffset() + prev.size() == srcOffset
                    && prev.dstOffset() + prev.size() == dstOffset) {
                regions.set(regions.size() - 1,
                        new CopyRegion(prev.srcOffset(), prev.dstOffset(), prev.size() + len));
                return;
            }
        }
        regions.add(new CopyRegion(srcOffset, dstOffset, len));
    }

    /** @return per-frame slab capacity in bytes. */
    public long slabCapacityBytes() {
        return slabBytes;
    }

    /** @return bytes written into the active frame's ring slab so far. */
    public long usedSlabBytes() {
        return headOffset;
    }

    /** @return remaining byte capacity in the active frame's ring slab before overflow. */
    public long remainingSlabBytes() {
        return Math.max(0L, slabBytes - headOffset);
    }

    private static long alignUp(long value, long alignment) {
        return (value + alignment - 1L) & ~(alignment - 1L);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("RingStagingBelt is closed");
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        slabCopiesByDst.clear();
        for (OverflowCopy oc : overflowCopies) {
            ops.destroyBuffer(oc.buffer());
        }
        overflowCopies.clear();
        retiredOverflow.close();
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            if (slabs[i] != null) {
                ops.destroyBuffer(slabs[i]);
                slabs[i] = null;
            }
        }
    }
}
