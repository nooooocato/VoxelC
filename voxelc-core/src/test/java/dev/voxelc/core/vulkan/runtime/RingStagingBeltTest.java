package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Red-phase tests for {@link RingStagingBelt} (FR-3: 3-frame persistent ring staging, per-target
 * {@code VkBufferCopy} coalescing, elastic overflow fallback, and 3-frame reclamation).
 */
final class RingStagingBeltTest {

    @Test
    void coalescesContiguousAndBatchesSamePoolCopiesIntoMinimalCommands() {
        List<String> recordedCopies = new ArrayList<>();
        AtomicInteger tempBuffersCreated = new AtomicInteger();
        AtomicInteger tempBuffersDestroyed = new AtomicInteger();

        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        ByteBuffer mem =
                                ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN);
                        return new RingStagingBelt.SlabBuffer(0x1000L, 0x2000L, mem, byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        tempBuffersCreated.incrementAndGet();
                        return new RingStagingBelt.SlabBuffer(
                                0x9000L, 0x9001L, src, src.remaining());
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
                        tempBuffersDestroyed.incrementAndGet();
                    }

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {}

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {
                        recordedCopies.add(
                                Long.toHexString(srcBuffer)
                                        + "->"
                                        + Long.toHexString(dstBuffer)
                                        + "x"
                                        + regions.size());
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
            assertEquals(
                    2,
                    copyCommands,
                    "must batch per destination buffer into 1 vkCmdCopyBuffer each");
            assertEquals(2, recordedCopies.size());
            assertEquals(
                    0, tempBuffersCreated.get(), "normal writes must stay inside the ring slab");
        }
    }

    @Test
    void overflowsElasticallyAndRetiresOverflowBuffersAfterThreeFrames() {
        AtomicInteger tempCreated = new AtomicInteger();
        AtomicInteger tempDestroyed = new AtomicInteger();

        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    private long nextId = 1;

                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        return new RingStagingBelt.SlabBuffer(
                                nextId++, nextId++, ByteBuffer.allocate((int) byteSize), byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        tempCreated.incrementAndGet();
                        return new RingStagingBelt.SlabBuffer(
                                0x8000L + nextId++, 0x8100L, src, src.remaining());
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
                        tempDestroyed.incrementAndGet();
                    }

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {}

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {}
                };

        try (RingStagingBelt belt = new RingStagingBelt(256, ops)) {
            // 512B write exceeds 256B slab -> elastic overflow buffer.
            belt.stage(0xAAL, 0L, ByteBuffer.allocate(512));
            assertEquals(1, belt.flush(10L));
            assertEquals(
                    1,
                    belt.lastFlushedOverflowCount(),
                    "flush must report overflow buffer count for closed-loop AIMD telemetry");
            assertEquals(1, tempCreated.get());
            assertEquals(0, tempDestroyed.get());

            // Clean slab-only flush resets lastFlushedOverflowCount back to 0.
            belt.stage(0xAAL, 0L, ByteBuffer.allocate(64));
            assertEquals(1, belt.flush(11L));
            assertEquals(
                    0,
                    belt.lastFlushedOverflowCount(),
                    "clean slab flush must reset lastFlushedOverflowCount to 0");

            // Empty flush also keeps lastFlushedOverflowCount at 0; overflow still survives 3
            // frames.
            belt.flush(12L);
            assertEquals(0, belt.lastFlushedOverflowCount());
            assertEquals(0, tempDestroyed.get(), "overflow buffer must survive 3 frames");

            // Destroyed once frame 13 arrives.
            belt.flush(13L);
            assertEquals(
                    1, tempDestroyed.get(), "overflow buffer must be reclaimed after 3 frames");
        }
    }

    @Test
    void reportsUsedAndRemainingSlabBytesAcrossStagingAndFlush() {
        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        return new RingStagingBelt.SlabBuffer(
                                0x1000L,
                                0x2000L,
                                ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN),
                                byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        return new RingStagingBelt.SlabBuffer(
                                0x9000L, 0x9001L, src, src.remaining());
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {}

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {}

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {}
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

    @Test
    void reportsPendingWritesForOversizedEightMiBOverflowOnlyUploadWhileSlabRemainsUnused() {
        AtomicInteger overflowCreated = new AtomicInteger();
        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        return new RingStagingBelt.SlabBuffer(
                                0x1000L,
                                0x2000L,
                                ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN),
                                byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        overflowCreated.incrementAndGet();
                        return new RingStagingBelt.SlabBuffer(
                                0x9000L, 0x9001L, src, src.remaining());
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {}

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {}

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {}
                };

        int overflowSize = (int) RingStagingBelt.DEFAULT_SLAB_BYTES + 16;
        try (RingStagingBelt belt = new RingStagingBelt(RingStagingBelt.DEFAULT_SLAB_BYTES, ops)) {
            assertFalse(belt.hasPendingWrites());
            belt.stage(0xAAL, 0L, ByteBuffer.allocate(overflowSize));

            assertEquals(1, overflowCreated.get());
            assertEquals(
                    0L,
                    belt.usedSlabBytes(),
                    "overflow-only write must not advance ring slab head");
            assertTrue(
                    belt.hasPendingWrites(),
                    "hasPendingWrites() must detect >8 MiB overflow-only writes for Phase2SkipPolicy");

            assertEquals(1, belt.flush(0L));
            assertFalse(belt.hasPendingWrites());
            assertEquals(overflowSize, belt.lastFlushedBytes());
        }
    }

    @Test
    void deduplicatesAndCarvesOverlappingDestinationRangesWithLastWriteWins() {
        byte[] dstMem = new byte[256];
        byte[] expected = new byte[256];
        List<RingStagingBelt.CopyRegion> flushedRegions = new ArrayList<>();

        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    private ByteBuffer activeSlabMem;

                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        ByteBuffer mem =
                                ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN);
                        return new RingStagingBelt.SlabBuffer(0x1000L, 0x2000L, mem, byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        throw new AssertionError("unexpected overflow");
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {}

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {
                        activeSlabMem = slab.mapped();
                    }

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {
                        flushedRegions.addAll(regions);
                        for (RingStagingBelt.CopyRegion r : regions) {
                            for (int i = 0; i < r.size(); i++) {
                                dstMem[(int) r.dstOffset() + i] =
                                        activeSlabMem.get((int) r.srcOffset() + i);
                            }
                        }
                    }
                };

        try (RingStagingBelt belt = new RingStagingBelt(4096, ops)) {
            // Exact duplicate overwrite [0, 32)
            byte[] first32 = filledBytes(32, 1);
            byte[] second32 = filledBytes(32, 2);
            stageAndApplyExpected(belt, 0xAAL, 0, first32, expected);
            stageAndApplyExpected(belt, 0xAAL, 0, second32, expected);

            // Broad write [0, 128), then middle punch [32, 96), left trim [0, 16), right extend
            // [112, 160)
            stageAndApplyExpected(belt, 0xAAL, 0, sequentialBytes(128, 10), expected);
            stageAndApplyExpected(belt, 0xAAL, 32, sequentialBytes(64, 90), expected);
            stageAndApplyExpected(belt, 0xAAL, 0, filledBytes(16, 7), expected);
            stageAndApplyExpected(belt, 0xAAL, 112, filledBytes(48, 8), expected);

            int copyCommands = belt.flush(0L);
            assertEquals(1, copyCommands);
            assertTrue(
                    belt.lastFlushedOverlapScanCount() > 0L,
                    "Overlapping writes must increment lastFlushedOverlapScanCount");
            assertTrue(belt.overlapScanCount() >= belt.lastFlushedOverlapScanCount());
            assertRegionsDisjoint(flushedRegions);
            assertArrayEquals(expected, dstMem);
        }
    }

    @Test
    void resolvesOverlapsBetweenSlabAndOverflowAndRetiresShadowedOverflow() {
        byte[] dstMem = new byte[512];
        byte[] expected = new byte[512];
        List<RingStagingBelt.CopyRegion> allRegions = new ArrayList<>();
        AtomicInteger overflowCreated = new AtomicInteger();
        AtomicInteger overflowDestroyed = new AtomicInteger();
        Map<Long, ByteBuffer> buffers = new HashMap<>();

        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    private long nextOverflow = 0x8000L;

                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        ByteBuffer mem =
                                ByteBuffer.allocate((int) byteSize).order(ByteOrder.LITTLE_ENDIAN);
                        long h = 0x1000L;
                        buffers.put(h, mem);
                        return new RingStagingBelt.SlabBuffer(h, 0x2000L, mem, byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        overflowCreated.incrementAndGet();
                        ByteBuffer copy = ByteBuffer.allocate(src.remaining());
                        copy.put(src.slice());
                        copy.flip();
                        long h = nextOverflow++;
                        buffers.put(h, copy);
                        return new RingStagingBelt.SlabBuffer(h, 0x2100L, copy, copy.remaining());
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {
                        overflowDestroyed.incrementAndGet();
                    }

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {
                        buffers.put(slab.buffer(), slab.mapped());
                    }

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {
                        ByteBuffer srcMem = buffers.get(srcBuffer);
                        allRegions.addAll(regions);
                        for (RingStagingBelt.CopyRegion r : regions) {
                            for (int i = 0; i < r.size(); i++) {
                                dstMem[(int) r.dstOffset() + i] =
                                        srcMem.get((int) r.srcOffset() + i);
                            }
                        }
                    }
                };

        try (RingStagingBelt belt = new RingStagingBelt(256, ops)) {
            // Overflow [0, 300) fully shadowed by subsequent overflow [0, 320), then partially
            // overwritten by slab [64, 128)
            stageAndApplyExpected(belt, 0xAAL, 0, sequentialBytes(300, 1), expected);
            stageAndApplyExpected(belt, 0xAAL, 0, sequentialBytes(320, 40), expected);
            stageAndApplyExpected(belt, 0xAAL, 64, filledBytes(64, 99), expected);
            // Slab [350, 414) overwritten in middle by overflow [360, 660 -> clipped? keep within
            // 512]: [200, 500)
            stageAndApplyExpected(belt, 0xAAL, 350, filledBytes(64, 55), expected);
            stageAndApplyExpected(belt, 0xAAL, 200, sequentialBytes(300, 120), expected);

            belt.flush(10L);
            assertRegionsDisjoint(allRegions);
            assertArrayEquals(expected, dstMem);
            assertEquals(3, overflowCreated.get());
            assertEquals(0, overflowDestroyed.get());

            belt.flush(11L);
            belt.flush(12L);
            belt.flush(13L);
            assertEquals(
                    3,
                    overflowDestroyed.get(),
                    "all overflow buffers including fully shadowed ones must be retired and destroyed");
        }
    }

    @Test
    void stagesDirectBuffersViaZeroAllocMemCopyWithoutMutatingSourcePosition() {
        ByteBuffer[] capturedSlab = new ByteBuffer[1];
        RingStagingBelt.SlabOps ops =
                new RingStagingBelt.SlabOps() {
                    @Override
                    public RingStagingBelt.SlabBuffer createSlab(long byteSize) {
                        ByteBuffer direct =
                                ByteBuffer.allocateDirect((int) byteSize)
                                        .order(ByteOrder.LITTLE_ENDIAN);
                        if (capturedSlab[0] == null) {
                            capturedSlab[0] = direct;
                        }
                        return new RingStagingBelt.SlabBuffer(0x1000L, 0x2000L, direct, byteSize);
                    }

                    @Override
                    public RingStagingBelt.SlabBuffer createOverflowBuffer(ByteBuffer src) {
                        throw new AssertionError("unexpected overflow");
                    }

                    @Override
                    public void destroyBuffer(RingStagingBelt.SlabBuffer buffer) {}

                    @Override
                    public void flushSlabRange(
                            RingStagingBelt.SlabBuffer slab, long offset, long size) {}

                    @Override
                    public void cmdCopyRegions(
                            long srcBuffer,
                            long dstBuffer,
                            List<RingStagingBelt.CopyRegion> regions) {}
                };

        try (RingStagingBelt belt = new RingStagingBelt(4096, ops)) {
            ByteBuffer directSrc = ByteBuffer.allocateDirect(64).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 64; i++) {
                directSrc.put(i, (byte) (i + 11));
            }
            directSrc.position(8).limit(40); // 32-byte window
            belt.stage(0xAAL, 0L, directSrc);
            assertEquals(
                    8, directSrc.position(), "stage() must preserve source ByteBuffer position");
            assertEquals(40, directSrc.limit(), "stage() must preserve source ByteBuffer limit");

            ByteBuffer heapSrc =
                    ByteBuffer.wrap(sequentialBytes(48, 3))
                            .position(16)
                            .limit(48); // 32-byte window
            belt.stage(0xAAL, 32L, heapSrc);
            assertEquals(
                    16,
                    heapSrc.position(),
                    "stage() must preserve heap source ByteBuffer position");
            assertEquals(48, heapSrc.limit(), "stage() must preserve heap source ByteBuffer limit");

            // First 32 bytes at offset 0..31, next 32 bytes aligned to 32..63
            for (int i = 0; i < 32; i++) {
                assertEquals((byte) (8 + i + 11), capturedSlab[0].get(i));
                assertEquals(heapSrc.get(16 + i), capturedSlab[0].get(32 + i));
            }
            assertEquals(1, belt.flush(0L));
        }
    }

    private static void stageAndApplyExpected(
            RingStagingBelt belt, long dst, int offset, byte[] data, byte[] expected) {
        System.arraycopy(data, 0, expected, offset, data.length);
        belt.stage(dst, offset, ByteBuffer.wrap(data));
    }

    private static byte[] filledBytes(int len, int value) {
        byte[] out = new byte[len];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static byte[] sequentialBytes(int len, int seed) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) (seed + i * 7);
        }
        return out;
    }

    private static void assertRegionsDisjoint(List<RingStagingBelt.CopyRegion> regions) {
        List<RingStagingBelt.CopyRegion> sorted = new ArrayList<>(regions);
        sorted.sort(Comparator.comparingLong(RingStagingBelt.CopyRegion::dstOffset));
        long prevEnd = 0L;
        for (RingStagingBelt.CopyRegion r : sorted) {
            assertTrue(r.size() > 0L, "Region size must be > 0");
            assertTrue(
                    r.dstOffset() >= prevEnd,
                    "Overlapping destination regions detected: prevEnd="
                            + prevEnd
                            + ", region="
                            + r);
            prevEnd = r.dstOffset() + r.size();
        }
    }
}
