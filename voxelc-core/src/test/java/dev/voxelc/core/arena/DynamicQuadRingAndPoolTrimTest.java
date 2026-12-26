package dev.voxelc.core.arena;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.testutil.RecordingArenaPoolBackend;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Red-phase tests for FR-3:
 *
 * <ul>
 *   <li>{@link DynamicQuadRingBuffer} zero-heap direct mapped slot writing
 *   <li>{@link VmaRegionArena} {@code OCCUPANCY_BITMAP} on-demand gating
 * </ul>
 */
final class DynamicQuadRingAndPoolTrimTest {

    @Test
    void dynamicQuadRingWritesDirectlyIntoMappedSlotWhenBackendSupportsMapping() {
        ByteBuffer[] mappedSlots = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < mappedSlots.length; i++) {
            mappedSlots[i] =
                    ByteBuffer.allocateDirect(4 * GeneralQuadLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
        }
        int[] uploadedBytes = new int[1];

        DynamicQuadRingBuffer.DynamicQuadRingBackend backend =
                new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                    @Override
                    public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                        return mappedSlots[ringSlot];
                    }

                    @Override
                    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                        uploadedBytes[0] = byteLength;
                    }
                };

        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 4);
        ring.beginFrame(1L);
        int idx =
                ring.appendQuad(
                        new GeneralQuadLayout.GeneralQuad(
                                0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        assertEquals(0, idx);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, ring.flushAndUpload());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploadedBytes[0]);
    }

    @Test
    void vmaRegionArenaAllocatesZeroDeadOccupancyPoolAndWritesZeroReservedOffset() {
        RecordingArenaPoolBackend backend = new RecordingArenaPoolBackend();
        VmaRegionArena arena = new VmaRegionArena(backend, 64, 16);
        assertEquals(
                10,
                backend.allocatedSizes().size(),
                "Dead OCCUPANCY_BITMAP & retired sidecar pools must not be allocated (10 active pools)");

        ByteBuffer lightGrid = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer biome = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        arena.uploadSection(
                SectionUploadPayload.builder(
                                new VmaRegionArena.SectionKey(0, 0, 0), 1L, _ -> true, _ -> 0)
                        .voxelQuads(ByteBuffer.allocate(0), 0)
                        .generalQuads(ByteBuffer.allocate(0), 0)
                        .lightGrid(lightGrid)
                        .biomePalette(biome)
                        .build());
        assertEquals(
                SectionMetaLayout.packModifyStamps(1, 1),
                backend.poolBuffer(ArenaPoolId.SECTION_META)
                        .getInt(SectionMetaLayout.OFFSET_PACKED_MODIFY_STAMPS));
    }

    @Test
    void rebindBackendSwitchesFromHeapFallbackToMappedSlots() {
        ByteBuffer[] mappedSlots = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < mappedSlots.length; i++) {
            mappedSlots[i] =
                    ByteBuffer.allocateDirect(4 * GeneralQuadLayout.BYTE_SIZE)
                            .order(ByteOrder.LITTLE_ENDIAN);
        }
        AtomicReference<DynamicQuadRingBuffer.DynamicQuadRingBackend> live =
                new AtomicReference<>();
        DynamicQuadRingBuffer.DynamicQuadRingBackend delegating =
                new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                    @Override
                    public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                        var b = live.get();
                        return b != null ? b.mapSlot(ringSlot, capacityBytes) : null;
                    }

                    @Override
                    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                        var b = live.get();
                        if (b != null) {
                            b.uploadSlot(ringSlot, src, byteLength);
                        }
                    }
                };

        // Constructed before backend attaches -> initially no mapped slots
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(delegating, 4);
        ring.beginFrame(0L);
        ring.appendQuadRaw(
                1f, 2f, 3f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 7, 9);
        assertEquals(0.0f, mappedSlots[0].getFloat(0));

        // Attach mapped backend and rebind -> writes go straight into mapped direct buffer
        List<ByteBuffer> uploadedSrcs = new ArrayList<>();
        live.set(
                new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                    @Override
                    public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                        return mappedSlots[ringSlot];
                    }

                    @Override
                    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                        uploadedSrcs.add(src);
                    }
                });
        ring.rebindBackend();
        ring.beginFrame(0L);
        ring.appendQuadRaw(
                42f, 2f, 3f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 7, 9);
        assertEquals(42f, mappedSlots[0].getFloat(0));
        ring.flushAndUpload();
        assertEquals(1, uploadedSrcs.size());
        assertTrue(uploadedSrcs.getFirst().isDirect());
    }

    @Test
    void
            vulkanDynamicQuadRingQueuesMultiRegionCopiesCopiesExternalDirectBuffersAndAdvancesOnBeginFrame() {
        int slotBytes = 8 * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer[] stagingMem = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < stagingMem.length; i++) {
            stagingMem[i] = ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        List<String> recordedCopies = new ArrayList<>();
        List<String> flushedAllocs = new ArrayList<>();

        VulkanDynamicQuadRing.SlotTestHarness harness =
                new VulkanDynamicQuadRing.SlotTestHarness() {
                    @Override
                    public long stagingBuffer(int slot) {
                        return 100L + slot;
                    }

                    @Override
                    public long stagingAllocation(int slot) {
                        return 200L + slot;
                    }

                    @Override
                    public long mappedPtr(int slot) {
                        return MemoryUtil.memAddress(stagingMem[slot]);
                    }

                    @Override
                    public long deviceBuffer(int slot) {
                        return 300L + slot;
                    }

                    @Override
                    public long deviceAllocation(int slot) {
                        return 400L + slot;
                    }

                    @Override
                    public boolean isDirectBar(int slot) {
                        return false;
                    }

                    @Override
                    public void flushAllocation(long allocation, long offset, long size) {
                        flushedAllocs.add(allocation + ":" + offset + ":" + size);
                    }

                    @Override
                    public void recordCopyRegions(
                            long srcBuf, long dstBuf, long[] offsets, long[] sizes, int count) {
                        for (int i = 0; i < count; i++) {
                            recordedCopies.add(
                                    srcBuf + "->" + dstBuf + "@" + offsets[i] + ":" + sizes[i]);
                        }
                    }
                };

        try (VulkanDynamicQuadRing ring =
                VulkanDynamicQuadRing.forTesting(8, new TransferStatsLedger(), harness)) {
            // 1. beginFrame(1) advances activeSlot to 1 even with 0 quads, clearing stale pending
            // copies
            ring.beginFrame(1L);
            assertEquals(301L, ring.activeDeviceBufferHandle());

            // 2. External direct ByteBuffer (different native address from mappedPtr) MUST be
            // copied
            ByteBuffer extDirect1 = ByteBuffer.allocateDirect(160).order(ByteOrder.LITTLE_ENDIAN);
            extDirect1.putFloat(0, 99.5f);
            ByteBuffer extDirect2 = ByteBuffer.allocateDirect(80).order(ByteOrder.LITTLE_ENDIAN);
            extDirect2.putFloat(0, 77.25f);

            // 3. Back-to-back uploadSlotRange (World + Hand) on same slot queues BOTH regions!
            ring.uploadSlotRange(1, extDirect1, 0, 160);
            ring.uploadSlotRange(1, extDirect2, 160, 80);

            assertEquals(
                    99.5f,
                    stagingMem[1].getFloat(0),
                    "External direct ByteBuffer must be copied at offset 0");
            assertEquals(
                    77.25f,
                    stagingMem[1].getFloat(160),
                    "External direct ByteBuffer must be copied at offset 160");

            assertTrue(ring.flushPendingCopyForTesting());
            assertEquals(List.of("101->301@0:160", "101->301@160:80"), recordedCopies);

            // 4. Stale un-flushed region on slot 2 is cleared by beginFrame(2) on 0-quad frame
            recordedCopies.clear();
            ring.uploadSlotRange(2, extDirect2, 0, 80);
            ring.beginFrame(2L);
            assertEquals(302L, ring.activeDeviceBufferHandle());
            assertFalse(ring.flushPendingCopyForTesting());
            assertTrue(recordedCopies.isEmpty());
        }
    }

    @Test
    void dynamicQuadRingForwardsBeginFrameToBackendBeforeUploadAndResetClearsQuadCount() {
        List<String> events = new ArrayList<>();
        DynamicQuadRingBuffer.DynamicQuadRingBackend backend =
                new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                    @Override
                    public void beginFrame(long frameIndex) {
                        events.add("beginFrame:" + frameIndex);
                    }

                    @Override
                    public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                        events.add("uploadSlot:" + ringSlot + ":" + byteLength);
                    }
                };

        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 8);
        ring.beginFrame(4L);
        ring.appendQuadRaw(
                1f, 2f, 3f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
        assertEquals(GeneralQuadLayout.BYTE_SIZE, ring.flushAndUpload());
        assertEquals(List.of("beginFrame:4", "uploadSlot:1:80"), events);

        events.clear();
        ring.reset();
        assertEquals(0, ring.quadCount());
        assertEquals(0, ring.flushAndUpload());
        assertTrue(
                events.isEmpty(),
                "reset() must prevent subsequent flushAndUpload from uploading stale quads");
    }
}
