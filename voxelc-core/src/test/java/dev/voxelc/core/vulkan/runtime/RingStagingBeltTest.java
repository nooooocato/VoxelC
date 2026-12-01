package dev.voxelc.core.vulkan.runtime;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Red-phase tests for {@link RingStagingBelt} (FR-3: 3-frame persistent ring staging,
 * per-target {@code VkBufferCopy} coalescing, elastic overflow fallback, and 3-frame reclamation).
 */
final class RingStagingBeltTest {

    @Test
    void coalescesContiguousAndBatchesSamePoolCopiesIntoMinimalCommands() {
        List<String> recordedCopies = new ArrayList<>();
        AtomicInteger tempBuffersCreated = new AtomicInteger();
        AtomicInteger tempBuffersDestroyed = new AtomicInteger();

        RingStagingBelt.SlabOps ops = new RingStagingBelt.SlabOps() {
            @Override
            public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                ByteBuffer mem = ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN);
                return new RingStagingBelt.SlabBuffer(0x1000L, 0x2000L, mem, byteSize);
            }

            @Override
            public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                tempBuffersCreated.incrementAndGet();
                return new RingStagingBelt.SlabBuffer(0x9000L, 0x9001L, src, src.remaining());
            }

            @Override
            public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
                tempBuffersDestroyed.incrementAndGet();
            }

            @Override
            public void flushSlabRange(RingStagingBelt.SlabBuffer slab, long offset, long size) {
            }

            @Override
            public void cmdCopyRegions(
                    long srcBuffer, long dstBuffer, List<RingStagingBelt.CopyRegion> regions) {
                recordedCopies.add(Long.toHexString(srcBuffer) + "->" + Long.toHexString(dstBuffer)
                        + "x" + regions.size());
            }
        };

        try (RingStagingBelt belt = new RingStagingBelt(4096, ops)) {
            ByteBuffer a = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer b = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer c = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);

            // Two contiguous writes to pool 0xAA + one write to pool 0xBB -> only 2 copy commands!
            belt.stage(0xAAL, 0L, a);
            belt.stage(0xAAL, 64L, b);
            belt.stage(0xBBL, 128L, c);

            int copyCommands = belt.flush(0L);
            assertEquals(2, copyCommands, "must batch per destination buffer into 1 vkCmdCopyBuffer each");
            assertEquals(2, recordedCopies.size());
            assertEquals(0, tempBuffersCreated.get(), "normal writes must stay inside the ring slab");
        }
    }

    @Test
    void overflowsElasticallyAndRetiresOverflowBuffersAfterThreeFrames() {
        AtomicInteger tempCreated = new AtomicInteger();
        AtomicInteger tempDestroyed = new AtomicInteger();

        RingStagingBelt.SlabOps ops = new RingStagingBelt.SlabOps() {
            private long nextId = 1;

            @Override
            public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                return new RingStagingBelt.SlabBuffer(
                        nextId++, nextId++, ByteBuffer.allocate((int) byteSize), byteSize);
            }

            @Override
            public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                tempCreated.incrementAndGet();
                return new RingStagingBelt.SlabBuffer(0x8000L + nextId++, 0x8100L, src, src.remaining());
            }

            @Override
            public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
                tempDestroyed.incrementAndGet();
            }

            @Override
            public void flushSlabRange(RingStagingBelt.SlabBuffer slab, long offset, long size) {
            }

            @Override
            public void cmdCopyRegions(
                    long srcBuffer, long dstBuffer, List<RingStagingBelt.CopyRegion> regions) {
            }
        };

        try (RingStagingBelt belt = new RingStagingBelt(256, ops)) {
            // 512B write exceeds 256B slab -> elastic overflow buffer.
            belt.stage(0xAAL, 0L, ByteBuffer.allocate(512));
            assertEquals(1, belt.flush(10L));
            assertEquals(1, tempCreated.get());
            assertEquals(0, tempDestroyed.get());

            // Still in-flight at frames 11 and 12.
            belt.flush(11L);
            belt.flush(12L);
            assertEquals(0, tempDestroyed.get(), "overflow buffer must survive 3 frames");

            // Destroyed once frame 13 arrives.
            belt.flush(13L);
            assertEquals(1, tempDestroyed.get(), "overflow buffer must be reclaimed after 3 frames");
        }
    }

    @Test
    void reportsUsedAndRemainingSlabBytesAcrossStagingAndFlush() {
        RingStagingBelt.SlabOps ops = new RingStagingBelt.SlabOps() {
            @Override
            public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                return new RingStagingBelt.SlabBuffer(
                        0x1000L, 0x2000L, ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN), byteSize);
            }

            @Override
            public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                return new RingStagingBelt.SlabBuffer(0x9000L, 0x9001L, src, src.remaining());
            }

            @Override
            public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
            }

            @Override
            public void flushSlabRange(RingStagingBelt.SlabBuffer slab, long offset, long size) {
            }

            @Override
            public void cmdCopyRegions(long srcBuffer, long dstBuffer, List<RingStagingBelt.CopyRegion> regions) {
            }
        };

        try (RingStagingBelt belt = new RingStagingBelt(1024, ops)) {
            assertEquals(1024L, belt.slabCapacityBytes());
            assertEquals(0L, belt.usedSlabBytes());
            assertEquals(1024L, belt.remainingSlabBytes());

            belt.stage(0xAAL, 0L, ByteBuffer.allocate(300));
            assertEquals(300L, belt.usedSlabBytes());
            assertEquals(724L, belt.remainingSlabBytes());

            belt.flush(0L);
            assertEquals(0L, belt.usedSlabBytes());
            assertEquals(1024L, belt.remainingSlabBytes());
        }
    }
}
