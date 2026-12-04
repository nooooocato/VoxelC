package dev.voxelc.adapter.dynamic;

import dev.voxelc.adapter.port.DynamicSubmissionPort;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.testutil.FakeDynamicQuadRingBackend;
import dev.voxelc.testutil.RecordingBindlessBackend;
import dev.voxelc.testutil.RecordingSubmitNodeCollector;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Headless unit tests for {@link DynamicCollectionController}, {@link DynamicVertexConsumer},
 * and {@link DynamicTextureResolver} (Spec Sections 4.3 & 5.3).
 */
final class DynamicPipelineTest {

    @Test
    void collectionControllerScopes3DOnlyAndHonorsPerCategoryToggles() {
        FakeDynamicQuadRingBackend backend = new FakeDynamicQuadRingBackend();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 64);
        DynamicCollectionController controller =
                new DynamicCollectionController(ring, (cat, del) -> "wrapped:" + cat + ":" + del);

        String vanillaDelegate = "gui-collector";
        // Outside 3D world window: 2D GUI/HUD is never intercepted.
        assertFalse(controller.isInWorld3D());
        assertSame(vanillaDelegate,
                controller.interceptCollector(DynamicSubmissionPort.Category.ENTITY, vanillaDelegate));

        controller.beginWorld3D(7L);
        assertTrue(controller.isInWorld3D());
        Object wrapped = controller.interceptCollector(DynamicSubmissionPort.Category.ENTITY, vanillaDelegate);
        assertNotSame(vanillaDelegate, wrapped);
        assertEquals("wrapped:ENTITY:gui-collector", wrapped);

        // Per-category volatile A/B toggle restores vanilla immediately.
        controller.setEntitiesEnabled(false);
        assertSame(vanillaDelegate,
                controller.interceptCollector(DynamicSubmissionPort.Category.ENTITY, vanillaDelegate));
        assertNotSame(vanillaDelegate,
                controller.interceptCollector(DynamicSubmissionPort.Category.PARTICLE, vanillaDelegate));

        controller.setDynamicStreamEnabled(false);
        assertSame(vanillaDelegate,
                controller.interceptCollector(DynamicSubmissionPort.Category.PARTICLE, vanillaDelegate));

        // 0 quads recorded -> upload skipped (0 bytes).
        assertEquals(0, controller.endWorld3DAndUpload());
        assertFalse(controller.isInWorld3D());
        assertEquals(0, backend.uploads().size());
    }

    @Test
    void vertexConsumerResetsNoOverlayRollsBackDegenerateQuadsAndPacksStream2Meta() {
        FakeDynamicQuadRingBackend backend = new FakeDynamicQuadRingBackend();
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer(backend, 64);
        RecordingSubmitNodeCollector recorder = new RecordingSubmitNodeCollector();
        ring.beginFrame(0L);

        DynamicVertexConsumer consumer = new DynamicVertexConsumer(
                ring,
                q -> recorder.record("ENTITY", GeneralQuadLayout.textureSlot(q.packedMeta()), 3, q),
                recorder::recordRollback);

        assertEquals(DynamicVertexConsumer.NO_OVERLAY_U, consumer.currentOverlayU());
        assertEquals(DynamicVertexConsumer.NO_OVERLAY_V, consumer.currentOverlayV());

        // 1. Valid quad with hurt flash (overlayV=3) and depthBiasTier=3.
        consumer.configureBatch(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                false, false, 12, 3, 0);
        consumer.addVertex(0f, 0f, 0f, 255, 255, 255, 255, 0f, 0f, 0, DynamicVertexConsumer.HURT_OVERLAY_V, 10, 15)
                .addVertex(1f, 0f, 0f, 255, 255, 255, 255, 1f, 0f, 0, DynamicVertexConsumer.HURT_OVERLAY_V, 10, 15)
                .addVertex(1f, 1f, 0f, 255, 255, 255, 255, 1f, 1f, 0, DynamicVertexConsumer.HURT_OVERLAY_V, 10, 15)
                .addVertex(0f, 1f, 0f, 255, 255, 255, 255, 0f, 1f, 0, DynamicVertexConsumer.HURT_OVERLAY_V, 10, 15);

        assertEquals(1, ring.quadCount());
        assertEquals(DynamicVertexConsumer.NO_OVERLAY_U, consumer.currentOverlayU(),
                "Overlay U must reset to NO_OVERLAY after quad flush");
        assertEquals(DynamicVertexConsumer.NO_OVERLAY_V, consumer.currentOverlayV(),
                "Overlay V must reset to NO_OVERLAY (10) after quad flush");

        GeneralQuadLayout.GeneralQuad q1 = recorder.submissions().getFirst().quad();
        assertTrue(GeneralQuadLayout.isCameraRelative(q1.packedMeta()));
        assertFalse(GeneralQuadLayout.useSmoothLightGrid(q1.packedMeta()));
        assertEquals(GeneralQuadLayout.NORMAL_DIR_HINT_OCT16, GeneralQuadLayout.normalDirHint(q1.packedMeta()));
        assertEquals(12, GeneralQuadLayout.textureSlot(q1.packedMeta()));
        int overlayFlags = GeneralQuadLayout.overlayFlags(q1.auxFlags());
        assertTrue((overlayFlags & GeneralQuadLayout.OVERLAY_HURT_FLASH) != 0);
        assertEquals(3, GeneralQuadLayout.depthBiasTier(q1.auxFlags()), "depthBiasTier must pack into auxFlags[27:24]");

        // 2. Degenerate collinear quad (crossLenSq == 0 <= 1e-12) must trigger rollback without harming q1.
        consumer.addVertex(0f, 0f, 0f, 255, 255, 255, 255, 0f, 0f, 0, 10, 0, 15)
                .addVertex(1f, 0f, 0f, 255, 255, 255, 255, 1f, 0f, 0, 10, 0, 15)
                .addVertex(2f, 0f, 0f, 255, 255, 255, 255, 1f, 1f, 0, 10, 0, 15)
                .addVertex(3f, 0f, 0f, 255, 255, 255, 255, 0f, 1f, 0, 10, 0, 15);

        assertEquals(1, ring.quadCount(), "Degenerate quad must roll back cleanly");
        assertEquals(1, recorder.rollbackCount());
    }

    @Test
    void textureResolverLocatesSampler0ExplicitlyAndRejectsZeroHandlesWithoutPoisoningCache() {
        RecordingBindlessBackend backend = new RecordingBindlessBackend();
        BindlessTextureRegistry registry = new BindlessTextureRegistry(backend);
        DynamicTextureResolver resolver = new DynamicTextureResolver(registry);

        // Sampler1 (overlay) placed FIRST; Sampler0 placed SECOND (MC 26.3 PreparedRenderType order).
        List<DynamicTextureResolver.SamplerBinding> bindings = List.of(
                new DynamicTextureResolver.SamplerBinding("Sampler1", "minecraft:overlay", 111L, 222L),
                new DynamicTextureResolver.SamplerBinding("Sampler0", "minecraft:entity/zombie", 333L, 444L)
        );
        int slot = resolver.resolveSampler0Slot(bindings);
        assertEquals(1, slot, "Must bind Sampler0, never getFirst() (Sampler1)");

        // 0L handle must fall back to slot 0 without poisoning the cache for that texture key.
        List<DynamicTextureResolver.SamplerBinding> zeroHandle = List.of(
                new DynamicTextureResolver.SamplerBinding("Sampler0", "minecraft:entity/creeper", 0L, 555L)
        );
        assertEquals(BindlessTextureRegistry.BLOCK_ATLAS_SLOT, resolver.resolveSampler0Slot(zeroHandle));

        List<DynamicTextureResolver.SamplerBinding> validHandle = List.of(
                new DynamicTextureResolver.SamplerBinding("Sampler0", "minecraft:entity/creeper", 666L, 555L)
        );
        assertEquals(2, resolver.resolveSampler0Slot(validHandle),
                "Previously rejected 0L key must register normally once valid handles arrive");
    }
}
