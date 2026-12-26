package dev.voxelc.adapter.dynamic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MinecraftDynamicVertexConsumerTest {

    @Test
    void streamsFourMinecraftVerticesIntoCameraRelativeGeneralQuad() {
        List<GeneralQuadLayout.GeneralQuad> emitted = new ArrayList<>();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((slot, src, len) -> {}, 64);
        ring.beginFrame(1L);
        DynamicVertexConsumer inner = new DynamicVertexConsumer(ring, emitted::add, null);
        MinecraftDynamicVertexConsumer consumer = new MinecraftDynamicVertexConsumer(inner);

        consumer.beginBatch(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                true,
                false,
                7,
                2,
                0,
                null);

        consumer.addVertex(0f, 0f, 0f)
                .setColor(200, 150, 100, 255)
                .setUv(0.0f, 0.0f)
                .setUv1(0, DynamicVertexConsumer.HURT_OVERLAY_V)
                .setUv2(12 << 4, 14 << 4)
                .setNormal(0f, 0f, 1f);
        consumer.addVertex(1f, 0f, 0f)
                .setColor(200, 150, 100, 255)
                .setUv(1.0f, 0.0f)
                .setUv1(0, DynamicVertexConsumer.HURT_OVERLAY_V)
                .setUv2(12 << 4, 14 << 4)
                .setNormal(0f, 0f, 1f);
        consumer.addVertex(1f, 1f, 0f)
                .setColor(200, 150, 100, 255)
                .setUv(1.0f, 1.0f)
                .setUv1(0, DynamicVertexConsumer.HURT_OVERLAY_V)
                .setUv2(12 << 4, 14 << 4)
                .setNormal(0f, 0f, 1f);
        consumer.addVertex(0f, 1f, 0f)
                .setColor(200, 150, 100, 255)
                .setUv(0.0f, 1.0f)
                .setUv1(0, DynamicVertexConsumer.HURT_OVERLAY_V)
                .setUv2(12 << 4, 14 << 4)
                .setNormal(0f, 0f, 1f);
        consumer.flushPendingVertex();

        assertEquals(1, emitted.size());
        assertEquals(1, ring.quadCount());
        GeneralQuadLayout.GeneralQuad q = emitted.getFirst();
        assertEquals(GeneralQuadLayout.LAYER_CUTOUT, GeneralQuadLayout.renderLayer(q.packedMeta()));
        assertEquals(
                GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                GeneralQuadLayout.alphaCutoffMode(q.packedMeta()));
        assertTrue(GeneralQuadLayout.isDoubleSided(q.packedMeta()));
        assertTrue(GeneralQuadLayout.isCameraRelative(q.packedMeta()));
        assertFalse(GeneralQuadLayout.disableDirShade(q.packedMeta()));
        assertEquals(7, GeneralQuadLayout.textureSlot(q.packedMeta()));
        assertEquals(12, q.packedLight() & 0xFF);
        assertEquals(14, (q.packedLight() >>> 8) & 0xFF);
        int overlayFlags = GeneralQuadLayout.overlayFlags(q.auxFlags());
        assertTrue((overlayFlags & GeneralQuadLayout.OVERLAY_HURT_FLASH) != 0);
        assertEquals(2, GeneralQuadLayout.depthBiasTier(q.auxFlags()));
    }

    @Test
    void teesVerticesToVanillaDelegateAndFlushesAcrossBatchSwitch() {
        List<GeneralQuadLayout.GeneralQuad> emitted = new ArrayList<>();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((slot, src, len) -> {}, 64);
        ring.beginFrame(2L);
        MinecraftDynamicVertexConsumer consumer =
                new MinecraftDynamicVertexConsumer(
                        new DynamicVertexConsumer(ring, emitted::add, null));

        AtomicInteger vanillaVertexCount = new AtomicInteger();
        VertexConsumer vanillaStub =
                new VertexConsumer() {
                    @Override
                    public VertexConsumer addVertex(float x, float y, float z) {
                        vanillaVertexCount.incrementAndGet();
                        return this;
                    }

                    @Override
                    public VertexConsumer setColor(int r, int g, int b, int a) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setColor(int argb) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setUv(float u, float v) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setUv1(int u, int v) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setUv2(int u, int v) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setUv3(float u, float v) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setNormal(float nx, float ny, float nz) {
                        return this;
                    }

                    @Override
                    public VertexConsumer setLineWidth(float width) {
                        return this;
                    }
                };

        consumer.beginBatch(
                GeneralQuadLayout.LAYER_OPAQUE,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false,
                false,
                3,
                0,
                0,
                vanillaStub);
        consumer.addVertex(0f, 0f, 0f).setColor(0xFFFFFFFF).setUv(0f, 0f).setUv2(0, 15 << 4);
        consumer.addVertex(1f, 0f, 0f).setColor(0xFFFFFFFF).setUv(1f, 0f).setUv2(0, 15 << 4);
        consumer.addVertex(1f, 1f, 0f).setColor(0xFFFFFFFF).setUv(1f, 1f).setUv2(0, 15 << 4);
        consumer.addVertex(0f, 1f, 0f).setColor(0xFFFFFFFF).setUv(0f, 1f).setUv2(0, 15 << 4);

        // Switching batches must commit the 4th vertex of batch 1 automatically.
        consumer.beginBatch(
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                true,
                true,
                9,
                0,
                0,
                null);
        assertEquals(1, emitted.size());
        assertEquals(4, vanillaVertexCount.get());
        assertEquals(3, GeneralQuadLayout.textureSlot(emitted.getFirst().packedMeta()));
    }

    @Test
    void registrySyncPinsAtlasAndUploadsAttachedDynamicBackend() {
        AtomicInteger uploadedBytes = new AtomicInteger();
        AtomicInteger pinnedSlots = new AtomicInteger();
        VoxelCRegistrySync sync = new VoxelCRegistrySync();
        assertFalse(sync.isBindlessBackendAttached());

        sync.attachDynamicBackend((slot, src, len) -> uploadedBytes.addAndGet(len));
        sync.attachBindlessBackend((slot, view, sampler) -> {
            if (slot == BindlessTextureRegistry.BLOCK_ATLAS_SLOT) {
                pinnedSlots.incrementAndGet();
            }
        });
        assertTrue(sync.isBindlessBackendAttached());

        sync.syncBlockAtlasPin(1L, 0x1111L, 0x2222L);
        sync.syncBlockAtlasPin(2L, 0x1111L, 0x2222L);
        assertEquals(1, pinnedSlots.get());

        sync.beginDynamicFrame(5L);
        MinecraftDynamicVertexConsumer consumer =
                new MinecraftDynamicVertexConsumer(sync.dynamicQuadRing());
        consumer.beginBatch(
                GeneralQuadLayout.LAYER_OPAQUE,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false,
                false,
                0,
                0,
                0,
                null);
        consumer.addVertex(0f, 0f, 0f)
                .addVertex(1f, 0f, 0f)
                .addVertex(1f, 1f, 0f)
                .addVertex(0f, 1f, 0f);
        consumer.flushPendingVertex();

        int bytes = sync.endDynamicFrameAndUpload();
        assertEquals(GeneralQuadLayout.BYTE_SIZE, bytes);
        assertEquals(1, sync.lastDynamicQuadCount());
        assertEquals(GeneralQuadLayout.BYTE_SIZE, uploadedBytes.get());
    }

    @Test
    void encodesExactVanillaOverlayFlagsWithMutualExclusion() {
        List<GeneralQuadLayout.GeneralQuad> emitted = new ArrayList<>();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((slot, src, len) -> {}, 64);
        ring.beginFrame(3L);
        MinecraftDynamicVertexConsumer consumer =
                new MinecraftDynamicVertexConsumer(
                        new DynamicVertexConsumer(ring, emitted::add, null));

        // 1. Hurt flash row (v < 8) must set OVERLAY_HURT_FLASH only, ignoring U (mutual
        // exclusion).
        emitUnitQuadWithOverlay(consumer, 15, 3);
        int flags1 = GeneralQuadLayout.overlayFlags(emitted.getLast().auxFlags());
        assertTrue((flags1 & GeneralQuadLayout.OVERLAY_HURT_FLASH) != 0);
        assertEquals(0, flags1 & GeneralQuadLayout.OVERLAY_WHITE_FLASH);
        assertEquals(0, GeneralQuadLayout.whiteFlashIntensity(emitted.getLast().auxFlags()));

        // 2. Any row v < 8 (e.g. v = 0, u = 0) must set OVERLAY_HURT_FLASH.
        emitUnitQuadWithOverlay(consumer, 0, 0);
        int flags2 = GeneralQuadLayout.overlayFlags(emitted.getLast().auxFlags());
        assertTrue((flags2 & GeneralQuadLayout.OVERLAY_HURT_FLASH) != 0);
        assertEquals(0, flags2 & GeneralQuadLayout.OVERLAY_WHITE_FLASH);

        // 3. TNT white flash (u = 15, v = 10) must set OVERLAY_WHITE_FLASH with intensity 15.
        emitUnitQuadWithOverlay(consumer, 15, 10);
        int flags3 = GeneralQuadLayout.overlayFlags(emitted.getLast().auxFlags());
        assertEquals(0, flags3 & GeneralQuadLayout.OVERLAY_HURT_FLASH);
        assertTrue((flags3 & GeneralQuadLayout.OVERLAY_WHITE_FLASH) != 0);
        assertEquals(15, GeneralQuadLayout.whiteFlashIntensity(emitted.getLast().auxFlags()));

        // 4. NO_OVERLAY (0, 10) must set neither flag.
        emitUnitQuadWithOverlay(consumer, 0, 10);
        int flags4 = GeneralQuadLayout.overlayFlags(emitted.getLast().auxFlags());
        assertEquals(
                0,
                flags4
                        & (GeneralQuadLayout.OVERLAY_HURT_FLASH
                                | GeneralQuadLayout.OVERLAY_WHITE_FLASH));
    }

    private static void emitUnitQuadWithOverlay(
            MinecraftDynamicVertexConsumer consumer, int u, int v) {
        consumer.beginBatch(
                GeneralQuadLayout.LAYER_OPAQUE,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false,
                false,
                0,
                0,
                0,
                null);
        consumer.addVertex(0f, 0f, 0f).setUv1(u, v).setUv2(15 << 4, 15 << 4);
        consumer.addVertex(1f, 0f, 0f).setUv1(u, v).setUv2(15 << 4, 15 << 4);
        consumer.addVertex(1f, 1f, 0f).setUv1(u, v).setUv2(15 << 4, 15 << 4);
        consumer.addVertex(0f, 1f, 0f).setUv1(u, v).setUv2(15 << 4, 15 << 4);
        consumer.flushPendingVertex();
    }
}
