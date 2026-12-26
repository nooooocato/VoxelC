package dev.voxelc.core.vulkan.runtime;

import dev.voxelc.core.rendergraph.DeferredCloseQueue;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToLongFunction;
import org.lwjgl.system.MemoryUtil;

/**
 * Triple-buffered persistent mapped staging belt (FR-3) replacing per-write {@code
 * vmaCreateBuffer}/{@code vmaDestroyBuffer} staging allocations.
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
    public record SlabBuffer(long buffer, long allocation, ByteBuffer mapped, long byteSize) {}

    /** Single {@code VkBufferCopy} region. */
    public record CopyRegion(long srcOffset, long dstOffset, long size) {}

    /** Native Vulkan/VMA operations abstracted for headless unit testing. */
    public interface SlabOps {
        SlabBuffer createSlab(long byteSize);

        SlabBuffer createOverflowBuffer(ByteBuffer src);

        void destroyBuffer(SlabBuffer buffer);

        void flushSlabRange(SlabBuffer slab, long offset, long size);

        void cmdCopyRegions(long srcBuffer, long dstBuffer, List<CopyRegion> regions);

        /** Zero-allocation primitive-array overload for production Vulkan copy submission. */
        default void cmdCopyRegions(
                long srcBuffer,
                long dstBuffer,
                long[] srcOffsets,
                long[] dstOffsets,
                long[] sizes,
                int count) {
            List<CopyRegion> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                list.add(new CopyRegion(srcOffsets[i], dstOffsets[i], sizes[i]));
            }
            cmdCopyRegions(srcBuffer, dstBuffer, list);
        }
    }

    private record OverflowCopy(long srcBuffer, long dstBuffer, CopyRegion region) {}

    @FunctionalInterface
    private interface SliceReplacer<T> {
        T replace(T template, long srcOffset, long dstOffset, long size);
    }

    private static final class DstRegionList {
        long[] srcOffsets = new long[8];
        long[] dstOffsets = new long[8];
        long[] sizes = new long[8];
        int count;
        long maxDstEnd;

        void clear() {
            count = 0;
            maxDstEnd = 0L;
        }

        void ensureCapacity(int minCap) {
            if (minCap <= srcOffsets.length) {
                return;
            }
            int next = Math.max(minCap, srcOffsets.length << 1);
            srcOffsets = Arrays.copyOf(srcOffsets, next);
            dstOffsets = Arrays.copyOf(dstOffsets, next);
            sizes = Arrays.copyOf(sizes, next);
        }

        void append(long srcOff, long dstOff, long len) {
            ensureCapacity(count + 1);
            int idx = count++;
            srcOffsets[idx] = srcOff;
            dstOffsets[idx] = dstOff;
            sizes[idx] = len;
        }

        void insertAt(int idx, long srcOff, long dstOff, long len) {
            ensureCapacity(count + 1);
            int tail = count - idx;
            if (tail > 0) {
                System.arraycopy(srcOffsets, idx, srcOffsets, idx + 1, tail);
                System.arraycopy(dstOffsets, idx, dstOffsets, idx + 1, tail);
                System.arraycopy(sizes, idx, sizes, idx + 1, tail);
            }
            srcOffsets[idx] = srcOff;
            dstOffsets[idx] = dstOff;
            sizes[idx] = len;
            count++;
        }

        void removeAt(int idx) {
            int last = --count;
            int tail = last - idx;
            if (tail > 0) {
                System.arraycopy(srcOffsets, idx + 1, srcOffsets, idx, tail);
                System.arraycopy(dstOffsets, idx + 1, dstOffsets, idx, tail);
                System.arraycopy(sizes, idx + 1, sizes, idx, tail);
            }
        }
    }

    private final long slabBytes;
    private final SlabOps ops;
    private final SlabBuffer[] slabs = new SlabBuffer[FRAMES_IN_FLIGHT];
    private long[] dstBufferHandles = new long[16];
    private DstRegionList[] dstRegionLists = new DstRegionList[16];
    private int dstCount;
    private final List<OverflowCopy> overflowCopies = new ArrayList<>();
    private final List<SlabBuffer> activeOverflowBuffers = new ArrayList<>();
    private final DeferredCloseQueue<AutoCloseable> retiredOverflow =
            new DeferredCloseQueue<>(FRAMES_IN_FLIGHT);

    private int activeSlot;
    private long headOffset;
    private long pendingBytes;
    private long lastFlushedBytes;
    private int lastFlushedOverflowCount;
    private long overlapScanCount;
    private long currentFlushOverlapScanCount;
    private long lastFlushedOverlapScanCount;
    private boolean closed;

    /**
     * Creates a 3-frame ring staging belt with {@code slabBytes} per frame slot.
     *
     * @param slabBytes per-frame slab capacity in bytes ({@code > 0})
     * @param ops Vulkan/VMA slab backend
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

    /** Stages {@code src.remaining()} bytes for copy to {@code (dstBuffer, dstOffset)}. */
    public void stage(long dstBuffer, long dstOffset, ByteBuffer src) {
        ensureOpen();
        Objects.requireNonNull(src, "src");
        int len = src.remaining();
        if (len == 0) {
            return;
        }
        long dstEnd = dstOffset + len;
        long alignedHead = alignUp(headOffset, ALIGNMENT);
        if (len <= slabBytes && alignedHead + len <= slabBytes) {
            SlabBuffer slab = slabs[activeSlot];
            ByteBuffer mapped = slab.mapped();
            if (mapped.isDirect() && src.isDirect()) {
                MemoryUtil.memCopy(
                        MemoryUtil.memAddress(src),
                        MemoryUtil.memAddress(mapped) + alignedHead,
                        len);
            } else {
                mapped.put((int) alignedHead, src, src.position(), len);
            }
            headOffset = alignedHead + len;
            if (!overflowCopies.isEmpty()) {
                carveOutOverflowOverlap(dstBuffer, dstOffset, dstEnd);
            }
            addCoalescedRegion(dstBuffer, alignedHead, dstOffset, len);
        } else {
            int dstIdx = findDstIndex(dstBuffer);
            if (dstIdx >= 0) {
                DstRegionList list = dstRegionLists[dstIdx];
                if (dstOffset < list.maxDstEnd) {
                    carveOutOverlap(list, dstOffset, dstEnd);
                    if (list.count == 0) {
                        list.maxDstEnd = 0L;
                    }
                }
            }
            if (!overflowCopies.isEmpty()) {
                carveOutOverflowOverlap(dstBuffer, dstOffset, dstEnd);
            }
            SlabBuffer overflow = ops.createOverflowBuffer(src);
            activeOverflowBuffers.add(overflow);
            overflowCopies.add(
                    new OverflowCopy(
                            overflow.buffer(), dstBuffer, new CopyRegion(0L, dstOffset, len)));
        }
        pendingBytes += len;
    }

    /**
     * Flushes all staged writes for the active frame slot and returns the number of {@code
     * vkCmdCopyBuffer} submissions emitted.
     *
     * @param frameIndex monotonic render frame index
     * @return number of copy commands emitted
     */
    public int flush(long frameIndex) {
        ensureOpen();
        retiredOverflow.drainExpired(frameIndex);
        lastFlushedBytes = pendingBytes;
        lastFlushedOverflowCount = activeOverflowBuffers.size();
        lastFlushedOverlapScanCount = currentFlushOverlapScanCount;
        currentFlushOverlapScanCount = 0L;
        if (dstCount == 0 && overflowCopies.isEmpty() && activeOverflowBuffers.isEmpty()) {
            pendingBytes = 0L;
            return 0;
        }

        int copyCommands = 0;
        if (dstCount > 0) {
            SlabBuffer slab = slabs[activeSlot];
            if (headOffset > 0L) {
                ops.flushSlabRange(slab, 0L, headOffset);
            }
            for (int i = 0; i < dstCount; i++) {
                DstRegionList list = dstRegionLists[i];
                if (list.count > 0) {
                    ops.cmdCopyRegions(
                            slab.buffer(),
                            dstBufferHandles[i],
                            list.srcOffsets,
                            list.dstOffsets,
                            list.sizes,
                            list.count);
                    copyCommands++;
                }
            }
            clearSlabCopies();
        }

        for (OverflowCopy oc : overflowCopies) {
            ops.cmdCopyRegions(oc.srcBuffer(), oc.dstBuffer(), List.of(oc.region()));
            copyCommands++;
        }
        overflowCopies.clear();

        for (SlabBuffer buf : activeOverflowBuffers) {
            retiredOverflow.retire(() -> ops.destroyBuffer(buf), frameIndex);
        }
        activeOverflowBuffers.clear();

        headOffset = 0L;
        pendingBytes = 0L;
        activeSlot = (activeSlot + 1) % FRAMES_IN_FLIGHT;
        return copyCommands;
    }

    /** Returns the total bytes flushed in the most recent {@link #flush(long)} call. */
    public long lastFlushedBytes() {
        return lastFlushedBytes;
    }

    /**
     * Returns the number of elastic overflow buffers flushed in the most recent {@link
     * #flush(long)} call.
     */
    public int lastFlushedOverflowCount() {
        return lastFlushedOverflowCount;
    }

    /**
     * Returns the cumulative number of {@code carveOutOverlap} scans invoked across this belt's
     * lifetime.
     */
    public long overlapScanCount() {
        return overlapScanCount;
    }

    /**
     * Returns the number of {@code carveOutOverlap} scans invoked during the most recent {@link
     * #flush(long)} cycle.
     */
    public long lastFlushedOverlapScanCount() {
        return lastFlushedOverlapScanCount;
    }

    private int findDstIndex(long dstBuffer) {
        long[] handles = this.dstBufferHandles;
        int n = this.dstCount;
        for (int i = 0; i < n; i++) {
            if (handles[i] == dstBuffer) {
                return i;
            }
        }
        return -1;
    }

    private DstRegionList getOrCreateDstList(long dstBuffer) {
        int idx = findDstIndex(dstBuffer);
        if (idx >= 0) {
            return dstRegionLists[idx];
        }
        int n = dstCount;
        if (n == dstBufferHandles.length) {
            int nextCap = n << 1;
            dstBufferHandles = Arrays.copyOf(dstBufferHandles, nextCap);
            dstRegionLists = Arrays.copyOf(dstRegionLists, nextCap);
        }
        DstRegionList list = dstRegionLists[n];
        if (list == null) {
            list = new DstRegionList();
            dstRegionLists[n] = list;
        } else {
            list.clear();
        }
        dstBufferHandles[n] = dstBuffer;
        dstCount = n + 1;
        return list;
    }

    private void clearSlabCopies() {
        for (int i = 0; i < dstCount; i++) {
            dstRegionLists[i].clear();
        }
        dstCount = 0;
    }

    private void addCoalescedRegion(long dstBuffer, long srcOffset, long dstOffset, long len) {
        DstRegionList list = getOrCreateDstList(dstBuffer);
        long dstEnd = dstOffset + len;
        if (dstOffset < list.maxDstEnd) {
            carveOutOverlap(list, dstOffset, dstEnd);
        }
        int n = list.count;
        if (n > 0) {
            int last = n - 1;
            long prevSize = list.sizes[last];
            if (list.srcOffsets[last] + prevSize == srcOffset
                    && list.dstOffsets[last] + prevSize == dstOffset) {
                list.sizes[last] = prevSize + len;
                if (dstEnd > list.maxDstEnd) {
                    list.maxDstEnd = dstEnd;
                }
                return;
            }
        }
        list.append(srcOffset, dstOffset, len);
        if (dstEnd > list.maxDstEnd) {
            list.maxDstEnd = dstEnd;
        }
    }

    private void carveOutOverlap(DstRegionList list, long cutStart, long cutEnd) {
        overlapScanCount++;
        currentFlushOverlapScanCount++;
        for (int i = 0; i < list.count; ) {
            long rStart = list.dstOffsets[i];
            long rEnd = rStart + list.sizes[i];
            if (rEnd <= cutStart || rStart >= cutEnd) {
                i++;
                continue;
            }
            long rSrc = list.srcOffsets[i];
            boolean hasLeft = rStart < cutStart;
            boolean hasRight = rEnd > cutEnd;
            if (hasLeft && hasRight) {
                list.sizes[i] = cutStart - rStart;
                list.insertAt(i + 1, rSrc + (cutEnd - rStart), cutEnd, rEnd - cutEnd);
                i += 2;
            } else if (hasLeft) {
                list.sizes[i] = cutStart - rStart;
                i++;
            } else if (hasRight) {
                list.srcOffsets[i] = rSrc + (cutEnd - rStart);
                list.dstOffsets[i] = cutEnd;
                list.sizes[i] = rEnd - cutEnd;
                i++;
            } else {
                list.removeAt(i);
            }
        }
    }

    private void carveOutOverflowOverlap(long dstBuffer, long cutStart, long cutEnd) {
        overlapScanCount++;
        currentFlushOverlapScanCount++;
        carveOutIntervals(
                overflowCopies,
                dstBuffer,
                cutStart,
                cutEnd,
                OverflowCopy::dstBuffer,
                OverflowCopy::region,
                (oc, srcOff, dstOff, size) ->
                        new OverflowCopy(
                                oc.srcBuffer(), dstBuffer, new CopyRegion(srcOff, dstOff, size)));
    }

    private static <T> void carveOutIntervals(
            List<T> items,
            long filterDstBuffer,
            long cutStart,
            long cutEnd,
            ToLongFunction<T> dstExtractor,
            Function<T, CopyRegion> regionExtractor,
            SliceReplacer<T> replacer) {
        for (int i = 0; i < items.size(); ) {
            T item = items.get(i);
            if (dstExtractor != null && dstExtractor.applyAsLong(item) != filterDstBuffer) {
                i++;
                continue;
            }
            CopyRegion r = regionExtractor.apply(item);
            long rStart = r.dstOffset();
            long rEnd = rStart + r.size();
            if (rEnd <= cutStart || rStart >= cutEnd) {
                i++;
                continue;
            }
            boolean hasLeft = rStart < cutStart;
            boolean hasRight = rEnd > cutEnd;
            if (hasLeft && hasRight) {
                items.set(i, replacer.replace(item, r.srcOffset(), rStart, cutStart - rStart));
                items.add(
                        i + 1,
                        replacer.replace(
                                item, r.srcOffset() + (cutEnd - rStart), cutEnd, rEnd - cutEnd));
                i += 2;
            } else if (hasLeft) {
                items.set(i, replacer.replace(item, r.srcOffset(), rStart, cutStart - rStart));
                i++;
            } else if (hasRight) {
                items.set(
                        i,
                        replacer.replace(
                                item, r.srcOffset() + (cutEnd - rStart), cutEnd, rEnd - cutEnd));
                i++;
            } else {
                items.remove(i);
            }
        }
    }

    /**
     * @return per-frame slab capacity in bytes.
     */
    public long slabCapacityBytes() {
        return slabBytes;
    }

    /**
     * @return bytes written into the active frame's ring slab so far.
     */
    public long usedSlabBytes() {
        return headOffset;
    }

    /**
     * @return {@code true} if any slab or elastic overflow writes are staged and awaiting {@link
     *     #flush(long)}.
     */
    public boolean hasPendingWrites() {
        return pendingBytes > 0L;
    }

    /**
     * @return remaining byte capacity in the active frame's ring slab before overflow.
     */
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
        clearSlabCopies();
        for (SlabBuffer buf : activeOverflowBuffers) {
            ops.destroyBuffer(buf);
        }
        activeOverflowBuffers.clear();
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
