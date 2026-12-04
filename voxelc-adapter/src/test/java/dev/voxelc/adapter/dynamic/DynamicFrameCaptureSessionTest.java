package dev.voxelc.adapter.dynamic;

import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Red/Green TDD suite locking down Phase 2 Task 1:
 * <ul>
 *   <li>Complete {@link DynamicFrameCaptureSession} real-world FSM transition table</li>
 *   <li>{@link Stream2ConsumerPool} {@code (RenderType, BatchConfig)} isolation &amp; ring rebinding</li>
 *   <li>{@link Stream2PipelineClassifier} {@code (RenderType, RendererOverrideKind)} cache hits</li>
 *   <li>{@link VoxelCRegistrySync#attachDynamicBackend} forwarding {@code mapSlot(int, int)} for ReBAR</li>
 * </ul>
 */
final class DynamicFrameCaptureSessionTest {

    private static final Unsafe UNSAFE = resolveUnsafe();

    private static Unsafe resolveUnsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RenderType newDummyRenderType() {
        try {
            return (RenderType) UNSAFE.allocateInstance(RenderType.class);
        } catch (InstantiationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class RecordingBindlessBackend implements BindlessTextureRegistry.BindlessBackend {
        @Override public void updateDescriptorSlot(int slot, long imageViewHandle, long samplerHandle) { }
        @Override public void updateColorArrayPool(int poolId, long imageViewHandle, long samplerHandle) { }
        @Override public void updateAlphaArrayPool(int poolId, long imageViewHandle, long samplerHandle) { }
    }

    private static final class FakeHeapRingBackend implements DynamicQuadRingBuffer.DynamicQuadRingBackend {
        final List<Integer> uploadedSizes = new ArrayList<>();

        @Override
        public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
            uploadedSizes.add(byteLength);
        }

        @Override
        public void uploadSlotRange(int ringSlot, ByteBuffer src, int byteOffset, int byteLength) {
            uploadedSizes.add(byteLength);
        }
    }

    @Test
    void happyPathTransitionsIdleWorld3dWorldFlushedHandIdle() {
        FakeHeapRingBackend backend = new FakeHeapRingBackend();
        VoxelCRegistrySync sync = new VoxelCRegistrySync(backend);
        sync.attachBindlessBackend(new RecordingBindlessBackend());
        DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();

        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());

        // Guards keep FSM in IDLE when preconditions fail
        assertFalse(session.beginWorld3D(sync, 1L, true, false, true, false));
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
        assertFalse(session.beginWorld3D(sync, 1L, true, true, false, false));
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
        assertFalse(session.beginWorld3D(sync, 1L, true, true, true, true)); // iconified
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());

        // IDLE -> WORLD_3D -> append 1 quad -> WORLD_FLUSHED
        assertTrue(session.beginWorld3D(sync, 10L, true, true, true, false));
        assertEquals(DynamicFrameCaptureSession.State.WORLD_3D, session.state());
        appendDummyQuad(sync);
        int worldBytes = session.finishWorld3DAndUpload();
        assertEquals(GeneralQuadLayout.BYTE_SIZE, worldBytes);
        assertEquals(DynamicFrameCaptureSession.State.WORLD_FLUSHED, session.state());

        // WORLD_FLUSHED -> FIRST_PERSON_HAND -> append 1 hand quad -> IDLE
        assertTrue(session.beginFirstPersonHand(sync, 10L, true, true));
        assertEquals(DynamicFrameCaptureSession.State.FIRST_PERSON_HAND, session.state());
        appendDummyQuad(sync);
        Stream2ConsumerPool.HandCaptureRange hand = session.finishHandAndUpload();
        assertEquals(new Stream2ConsumerPool.HandCaptureRange(1, 1), hand);
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
    }

    @Test
    void nonF10DebugModeAndFrame1ReadyGuardAndAbortRecoverCleanly() {
        FakeHeapRingBackend backend = new FakeHeapRingBackend();
        VoxelCRegistrySync sync = new VoxelCRegistrySync(backend);
        sync.attachBindlessBackend(new RecordingBindlessBackend());
        DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();

        // IDLE --finishWorld3DIfActive()--> IDLE (0 quads)
        assertEquals(0, session.finishWorld3DIfActive());
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());

        // IDLE --beginFirstPersonHand()--> IDLE graceful reject (post-world-switch frame-1 mid-frame guard)
        assertFalse(session.beginFirstPersonHand(sync, 1L, true, true));
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
        assertEquals(Stream2ConsumerPool.HandCaptureRange.EMPTY, session.finishHandIfActive());
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());

        // F8 debug view without F10: WORLD_3D -> WORLD_FLUSHED, hand skipped -> finishHandIfActive() -> IDLE
        assertTrue(session.beginWorld3D(sync, 11L, false, true, true, false));
        appendDummyQuad(sync);
        session.finishWorld3DAndUpload();
        assertEquals(DynamicFrameCaptureSession.State.WORLD_FLUSHED, session.state());
        int uploadsBefore = backend.uploadedSizes.size();
        assertFalse(session.beginFirstPersonHand(sync, 999L, true, true)); // frame mismatch must refuse
        assertEquals(Stream2ConsumerPool.HandCaptureRange.EMPTY, session.finishHandIfActive());
        assertEquals(uploadsBefore, backend.uploadedSizes.size());
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());

        // Any active state supports endFrameOrAbort() -> IDLE cleanly (protecting 2D HUD / ScreenEffectRenderer)
        assertTrue(session.beginWorld3D(sync, 12L, true, true, true, false));
        session.endFrameOrAbort();
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
    }

    @Test
    void trueIllegalReentrancyThrowsIllegalStateException() {
        FakeHeapRingBackend backend = new FakeHeapRingBackend();
        VoxelCRegistrySync sync = new VoxelCRegistrySync(backend);
        sync.attachBindlessBackend(new RecordingBindlessBackend());
        DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();

        assertTrue(session.beginWorld3D(sync, 20L, true, true, true, false));
        assertThrows(IllegalStateException.class,
                () -> session.beginWorld3D(sync, 20L, true, true, true, false));
        assertThrows(IllegalStateException.class,
                () -> session.beginFirstPersonHand(sync, 20L, true, true));

        session.finishWorld3DAndUpload();
        assertTrue(session.beginFirstPersonHand(sync, 20L, true, true));
        assertThrows(IllegalStateException.class,
                () -> session.beginWorld3D(sync, 21L, true, true, true, false));
        assertThrows(IllegalStateException.class,
                () -> session.beginFirstPersonHand(sync, 20L, true, true));

        session.endFrameOrAbort();
        assertEquals(DynamicFrameCaptureSession.State.IDLE, session.state());
    }

    @Test
    void consumerPoolIsolatesByRenderTypeAndBatchConfig() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        Stream2ConsumerPool pool = new Stream2ConsumerPool();
        RenderType rt = newDummyRenderType();
        Stream2PipelineClassifier.BatchConfig cfgA = new Stream2PipelineClassifier.BatchConfig(
                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, false, 1, 0);
        Stream2PipelineClassifier.BatchConfig cfgB = new Stream2PipelineClassifier.BatchConfig(
                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false, false, true, 2, 2);

        MinecraftDynamicVertexConsumer cA1 = pool.acquire(rt, cfgA, null, sync.dynamicQuadRing());
        MinecraftDynamicVertexConsumer cB = pool.acquire(rt, cfgB, null, sync.dynamicQuadRing());
        MinecraftDynamicVertexConsumer cA2 = pool.acquire(rt, cfgA, null, sync.dynamicQuadRing());

        assertNotSame(cA1, cB, "Same RenderType with different BatchConfig must get isolated consumers");
        assertSame(cA1, cA2, "Same (RenderType, BatchConfig) within a frame must reuse the same consumer");
        pool.endFrame();
    }

    @Test
    void classifierKeysByRenderTypeAndOverrideKindWithZeroRepeatCompute() {
        Stream2PipelineClassifier classifier = new Stream2PipelineClassifier();
        RenderType rt = newDummyRenderType();
        AtomicInteger computeCount = new AtomicInteger();

        Stream2PipelineClassifier.BatchConfig defaultCfg = classifier.classifyCached(
                1L, Stream2PipelineClassifier.RendererOverrideKind.DEFAULT, rt,
                _ -> {
                    computeCount.incrementAndGet();
                    return new Stream2PipelineClassifier.BatchConfig(
                            0, 0, false, false, false, 1, 0);
                });
        Stream2PipelineClassifier.BatchConfig flameCfg = classifier.classifyCached(
                1L, Stream2PipelineClassifier.RendererOverrideKind.FLAME, rt,
                _ -> {
                    computeCount.incrementAndGet();
                    return new Stream2PipelineClassifier.BatchConfig(
                            1, 1, true, true, true, 2, 0);
                });
        Stream2PipelineClassifier.BatchConfig shadowCfg = classifier.classifyCached(
                1L, Stream2PipelineClassifier.RendererOverrideKind.SHADOW, rt,
                _ -> {
                    computeCount.incrementAndGet();
                    return new Stream2PipelineClassifier.BatchConfig(
                            2, 0, false, true, false, 3, 2);
                });

        assertEquals(3, computeCount.get());
        assertNotSame(defaultCfg, flameCfg);
        assertNotSame(flameCfg, shadowCfg);

        // Repeat lookups across frames must hit cache cleanly with zero recomputation
        for (int i = 0; i < 5; i++) {
            assertSame(defaultCfg, classifier.classifyCached(
                    1L, Stream2PipelineClassifier.RendererOverrideKind.DEFAULT, rt,
                    _ -> { throw new AssertionError("DEFAULT must hit cache"); }));
            assertSame(flameCfg, classifier.classifyCached(
                    1L, Stream2PipelineClassifier.RendererOverrideKind.FLAME, rt,
                    _ -> { throw new AssertionError("FLAME must hit cache"); }));
            assertSame(shadowCfg, classifier.classifyCached(
                    1L, Stream2PipelineClassifier.RendererOverrideKind.SHADOW, rt,
                    _ -> { throw new AssertionError("SHADOW must hit cache"); }));
        }
        assertEquals(3, computeCount.get());
    }

    @Test
    void attachDynamicBackendForwardsMapSlotAndActivatesZeroCopyReBar() {
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        DynamicQuadRingBuffer preAttachRing = sync.dynamicQuadRing();

        AtomicInteger mapSlotCalls = new AtomicInteger();
        AtomicInteger uploadSlotCalls = new AtomicInteger();
        ByteBuffer[] mappedSlices = new ByteBuffer[DynamicQuadRingBuffer.FRAMES_IN_FLIGHT];

        sync.attachDynamicBackend(new DynamicQuadRingBuffer.DynamicQuadRingBackend() {
            @Override
            public ByteBuffer mapSlot(int ringSlot, int capacityBytes) {
                mapSlotCalls.incrementAndGet();
                mappedSlices[ringSlot] = ByteBuffer.allocateDirect(capacityBytes)
                        .order(ByteOrder.LITTLE_ENDIAN);
                return mappedSlices[ringSlot];
            }

            @Override
            public void uploadSlot(int ringSlot, ByteBuffer src, int byteLength) {
                uploadSlotCalls.incrementAndGet();
            }
        });

        assertEquals(DynamicQuadRingBuffer.FRAMES_IN_FLIGHT, mapSlotCalls.get(),
                "attachDynamicBackend must forward mapSlot for all 3 ring slots");
        assertNotSame(preAttachRing, sync.dynamicQuadRing(),
                "attachDynamicBackend must reconstruct DynamicQuadRingBuffer with ReBAR mapped slots");

        sync.beginDynamicFrame(0L);
        appendDummyQuad(sync);
        int uploaded = sync.endDynamicFrameAndUpload();
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploaded);
        assertEquals(1, uploadSlotCalls.get());
        assertEquals(Float.floatToRawIntBits(1.0f), mappedSlices[0].getInt(0),
                "DynamicQuadRingBuffer must write quads directly into ReBAR mapped buffer slice");
    }

    private static void appendDummyQuad(VoxelCRegistrySync sync) {
        sync.dynamicQuadRing().appendQuadRaw(
                1f, 0f, 0f, 0,
                1f, 0f, 0f, -1,
                0f, 1f, 0f, 0,
                0f, 0f, 1f, 0f, 0f, 1f, 0, 0);
    }
}
