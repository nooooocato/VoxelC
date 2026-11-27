package dev.voxelc.core.arena;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Triple-buffered host-visible staging ring (4 MiB initial capacity per slot, doubling on demand)
 * for batched GPU uploads (Spec Section 4.2).
 */
public final class StagingTransferBuffer {

    /** Number of frames in flight. */
    public static final int FRAMES_IN_FLIGHT = 3;
    /** Default initial staging slot size (4 MiB). */
    public static final int DEFAULT_INITIAL_CAPACITY = 4 * 1024 * 1024;

    private record PendingTransfer(ArenaPoolId targetPool, long dstByteOffset, int srcOffset, int byteLength) {
    }

    private final ByteBuffer[] slots = new ByteBuffer[FRAMES_IN_FLIGHT];
    private final List<PendingTransfer> pending = new ArrayList<>();
    private int currentSlot;
    private int writeOffset;

    /** Creates a staging transfer ring with the default 4 MiB per-slot initial capacity. */
    public StagingTransferBuffer() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    /**
     * Creates a staging transfer ring with a custom initial per-slot capacity.
     *
     * @param initialSlotCapacity initial bytes per ring slot ({@code > 0})
     */
    public StagingTransferBuffer(int initialSlotCapacity) {
        if (initialSlotCapacity <= 0) {
            throw new IllegalArgumentException("initialSlotCapacity must be > 0, got " + initialSlotCapacity);
        }
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            slots[i] = ByteBuffer.allocate(initialSlotCapacity).order(ByteOrder.LITTLE_ENDIAN);
        }
    }

    /**
     * Begins staging for {@code frameIndex}, selecting its ring slot and resetting write cursor.
     *
     * @param frameIndex monotonic frame counter
     */
    public void beginFrame(long frameIndex) {
        currentSlot = Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
        writeOffset = 0;
        pending.clear();
    }

    /**
     * Stages a copy into the current ring slot, doubling the slot buffer on demand.
     *
     * @param targetPool    destination arena pool
     * @param dstByteOffset destination byte offset within {@code targetPool}
     * @param src           source bytes to copy (reads from {@code position()} to {@code limit()})
     */
    public void stage(ArenaPoolId targetPool, long dstByteOffset, ByteBuffer src) {
        Objects.requireNonNull(targetPool, "targetPool");
        Objects.requireNonNull(src, "src");
        int len = src.remaining();
        if (len == 0) {
            return;
        }
        ensureCapacity(writeOffset + len);
        ByteBuffer slotBuf = slots[currentSlot];
        int srcOffset = writeOffset;
        slotBuf.position(srcOffset);
        slotBuf.put(src.slice());
        writeOffset += len;
        pending.add(new PendingTransfer(targetPool, dstByteOffset, srcOffset, len));
    }

    private void ensureCapacity(int requiredBytes) {
        ByteBuffer buf = slots[currentSlot];
        if (requiredBytes <= buf.capacity()) {
            return;
        }
        int newCap = buf.capacity();
        while (newCap < requiredBytes) {
            newCap = Math.multiplyExact(newCap, 2);
        }
        ByteBuffer grown = ByteBuffer.allocate(newCap).order(ByteOrder.LITTLE_ENDIAN);
        if (writeOffset > 0) {
            grown.put(buf.slice(0, writeOffset));
        }
        slots[currentSlot] = grown;
    }

    /**
     * Flushes all staged transfers for the current frame to {@code backend}.
     *
     * @param backend target arena pool backend
     * @return total bytes flushed
     */
    public long flush(ArenaPoolBackend backend) {
        Objects.requireNonNull(backend, "backend");
        ByteBuffer slotBuf = slots[currentSlot];
        long totalBytes = 0L;
        for (PendingTransfer transfer : pending) {
            ByteBuffer view = slotBuf.slice(transfer.srcOffset(), transfer.byteLength())
                    .order(ByteOrder.LITTLE_ENDIAN);
            backend.writePool(transfer.targetPool(), transfer.dstByteOffset(), view);
            totalBytes += transfer.byteLength();
        }
        pending.clear();
        writeOffset = 0;
        return totalBytes;
    }

    /** @return byte capacity of the active ring slot. */
    public int currentSlotCapacity() {
        return slots[currentSlot].capacity();
    }

    /** @return active ring slot index in {@code [0, 2]}. */
    public int currentSlotIndex() {
        return currentSlot;
    }
}
