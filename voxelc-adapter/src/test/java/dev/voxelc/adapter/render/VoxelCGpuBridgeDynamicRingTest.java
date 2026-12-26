package dev.voxelc.adapter.render;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.dynamic.DynamicFrameCaptureSession;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.core.telemetry.TransferStatsLedger;
import dev.voxelc.core.vulkan.runtime.VulkanDynamicQuadRing;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

/**
 * Behavioral regression tests for Stream 2 dynamic quad ring integration: ReBAR zero-copy wiring,
 * single-upload preservation of pending staging copies until GPU dispatch, and cross-world stale
 * quad prevention on skipped-capture frames.
 */
final class VoxelCGpuBridgeDynamicRingTest {

    private static final BindlessTextureRegistry.BindlessBackend NO_OP_BINDLESS =
            (slot, view, sampler) -> {};

    @Test
    void normalWorldCaptureBeginsFrameBeforeFlushUploadsOnceAndPreservesPendingCopyForDispatch() {
        int capacityQuads = 16;
        int slotBytes = capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer[] stagingMem = allocateDirectSlots(slotBytes);
        List<String> events = new ArrayList<>();
        List<String> recordedCopies = new ArrayList<>();

        VulkanDynamicQuadRing.SlotTestHarness harness =
                newHarness(stagingMem, false, recordedCopies);
        try (VulkanDynamicQuadRing vulkanRing =
                VulkanDynamicQuadRing.forTesting(
                        capacityQuads, new TransferStatsLedger(), harness)) {
            AtomicInteger uploadCalls = new AtomicInteger();
            DynamicQuadRingBuffer.DynamicQuadRingBackend spyBackend =
                    new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
                        @Override
                        public void beginFrame(long frameIndex) {
                            events.add("beginFrame:" + frameIndex);
                            vulkanRing.beginFrame(frameIndex);
                        }

                        @Override
                        public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                            return vulkanRing.mapSlot(ringSlot, capacityBytes);
                        }

                        @Override
                        public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                            events.add("uploadSlot:" + ringSlot + ":" + byteLength);
                            uploadCalls.incrementAndGet();
                            vulkanRing.uploadSlot(ringSlot, src, byteLength);
                        }

                        @Override
                        public void uploadSlotRange(
                                int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
                            events.add(
                                    "uploadSlotRange:"
                                            + ringSlot
                                            + ":"
                                            + byteOffset
                                            + ":"
                                            + byteLength);
                            vulkanRing.uploadSlotRange(ringSlot, src, byteOffset, byteLength);
                        }
                    };

            VoxelCRegistrySync sync = new VoxelCRegistrySync();
            sync.attachBindlessBackend(NO_OP_BINDLESS);
            sync.attachDynamicBackend(spyBackend);
            DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();

            long frameIndex = 7L; // slot 1
            assertTrue(session.beginWorld3D(sync, frameIndex, true, true, true, false));
            appendDummyQuad(sync, 12.5f);
            appendDummyQuad(sync, 24.5f);
            assertEquals(2 * GeneralQuadLayout.BYTE_SIZE, session.finishWorld3DAndUpload());

            // executeFrame runs AFTER finishWorld3DAndUpload: MUST NOT re-beginFrame or
            // double-upload!
            int dispatchQuadCount =
                    GpuRenderSession.prepareFrameDynamicQuads(frameIndex, sync, spyBackend);
            assertEquals(2, dispatchQuadCount);
            assertEquals(
                    1,
                    uploadCalls.get(),
                    "Stream 2 must upload world quads exactly once per frame");
            assertEquals(
                    List.of("beginFrame:7", "uploadSlot:1:160"),
                    events,
                    "backend.beginFrame must run BEFORE uploadSlot and never re-run after upload");

            // Pending staging copy MUST still be intact when GPU preBarrierTransfers flushes it
            assertTrue(
                    vulkanRing.flushPendingCopyForTesting(),
                    "Pending copy region must survive until GPU dispatch flushPendingCopy");
            assertEquals(List.of("101->301@0:160"), recordedCopies);
            assertEquals(
                    12.5f, stagingMem[1].getFloat(0), "Mapped slot write must land at offset 0");
            assertEquals(
                    24.5f,
                    stagingMem[1].getFloat(GeneralQuadLayout.BYTE_SIZE),
                    "Second quad must land at offset 80");
        }
    }

    @Test
    void reBarDirectMappedWiringUsesZeroStagingCopies() {
        int capacityQuads = 16;
        int slotBytes = capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer[] barMem = allocateDirectSlots(slotBytes);
        List<String> recordedCopies = new ArrayList<>();
        TransferStatsLedger ledger = new TransferStatsLedger();

        VulkanDynamicQuadRing.SlotTestHarness harness = newHarness(barMem, true, recordedCopies);
        try (VulkanDynamicQuadRing vulkanRing =
                VulkanDynamicQuadRing.forTesting(capacityQuads, ledger, harness)) {
            VoxelCRegistrySync sync = new VoxelCRegistrySync();
            sync.attachBindlessBackend(NO_OP_BINDLESS);
            sync.attachDynamicBackend(vulkanRing);

            sync.beginDynamicFrame(5L); // slot 2
            appendDummyQuad(sync, 99.0f);
            assertEquals(GeneralQuadLayout.BYTE_SIZE, sync.endDynamicFrameAndUpload());

            assertEquals(1, GpuRenderSession.prepareFrameDynamicQuads(5L, sync, vulkanRing));
            assertEquals(
                    99.0f,
                    barMem[2].getFloat(0),
                    "ReBAR rebindBackend must write directly into BAR slot 2");
            assertFalse(
                    vulkanRing.flushPendingCopyForTesting(),
                    "Direct BAR path must enqueue zero vkCmdCopyBuffer copies");
            assertTrue(recordedCopies.isEmpty());
        }
    }

    @Test
    void skippedCaptureAfterWorldUnloadResetsQuadCountAdvancesSlotAndUploadsZeroStaleQuads() {
        int capacityQuads = 16;
        int slotBytes = capacityQuads * GeneralQuadLayout.BYTE_SIZE;
        ByteBuffer[] stagingMem = allocateDirectSlots(slotBytes);
        List<String> recordedCopies = new ArrayList<>();

        VulkanDynamicQuadRing.SlotTestHarness harness =
                newHarness(stagingMem, false, recordedCopies);
        try (VulkanDynamicQuadRing vulkanRing =
                VulkanDynamicQuadRing.forTesting(
                        capacityQuads, new TransferStatsLedger(), harness)) {
            VoxelCRegistrySync sync = new VoxelCRegistrySync();
            sync.attachBindlessBackend(NO_OP_BINDLESS);
            sync.attachDynamicBackend(vulkanRing);
            DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();

            // World A captures 1 quad on frame 3 (slot 0) and is aborted / unloaded before next
            // world
            assertTrue(session.beginWorld3D(sync, 3L, true, true, true, false));
            appendDummyQuad(sync, 77.0f);
            session.finishWorld3DAndUpload();
            assertEquals(1, sync.lastDynamicQuadCount());
            assertEquals(300L, vulkanRing.activeDeviceBufferHandle());

            // Simulate world unload teardown (session abort + registry clearOnWorldUnload)
            session.endFrameOrAbort();
            sync.clearOnWorldUnload(3L, 0x100L, 0x200L);
            assertEquals(0, sync.dynamicQuadRing().quadCount());
            assertEquals(0, sync.lastDynamicQuadCount());
            assertEquals(0, sync.lastDynamicUploadBytes());

            // World B Frame 1 (frameIndex=4 -> slot 1): Stream 2 capture skipped
            // (takeoverReady=false)
            assertFalse(session.beginWorld3D(sync, 4L, true, false, true, false));
            // Also discard any stale World-A slot-0 copy and verify frame 4 advances slot to 1 with
            // 0 quads
            vulkanRing.flushPendingCopyForTesting();
            recordedCopies.clear();

            int dynamicQuadCount = GpuRenderSession.prepareFrameDynamicQuads(4L, sync, vulkanRing);
            assertEquals(
                    0, dynamicQuadCount, "Skipped-capture frame must dispatch 0 dynamic quads");
            assertEquals(0, sync.dynamicQuadRing().quadCount());
            assertEquals(0, sync.lastDynamicQuadCount());
            assertEquals(
                    301L,
                    vulkanRing.activeDeviceBufferHandle(),
                    "Skipped-capture frame must still advance activeSlot to frameIndex % 3");
            assertFalse(
                    vulkanRing.flushPendingCopyForTesting(),
                    "Skipped-capture frame must not flush any stale World-A staging copy");
            assertTrue(recordedCopies.isEmpty());
        }
    }

    private static ByteBuffer[] allocateDirectSlots(int slotBytes) {
        ByteBuffer[] slots = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = ByteBuffer.allocateDirect(slotBytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        return slots;
    }

    private static VulkanDynamicQuadRing.SlotTestHarness newHarness(
            ByteBuffer[] memSlots, boolean directBar, List<String> recordedCopies) {
        return new VulkanDynamicQuadRing.SlotTestHarness() {
            @Override
            public long stagingBuffer(int slot) {
                return directBar ? 0L : 100L + slot;
            }

            @Override
            public long stagingAllocation(int slot) {
                return directBar ? 0L : 200L + slot;
            }

            @Override
            public long mappedPtr(int slot) {
                return MemoryUtil.memAddress(memSlots[slot]);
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
                return directBar;
            }

            @Override
            public void flushAllocation(long allocation, long offset, long size) {}

            @Override
            public void recordCopyRegions(
                    long srcBuf, long dstBuf, long[] offsets, long[] sizes, int count) {
                for (int i = 0; i < count; i++) {
                    recordedCopies.add(srcBuf + "->" + dstBuf + "@" + offsets[i] + ":" + sizes[i]);
                }
            }
        };
    }

    private static void appendDummyQuad(VoxelCRegistrySync sync, float ox) {
        sync.dynamicQuadRing()
                .appendQuadRaw(
                        ox, 0f, 0f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
    }
}
