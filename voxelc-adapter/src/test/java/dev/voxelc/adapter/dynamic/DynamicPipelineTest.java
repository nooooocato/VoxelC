package dev.voxelc.adapter.dynamic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.render.VoxelCRegistrySync;
import dev.voxelc.core.arena.DynamicQuadRingBuffer;
import dev.voxelc.core.material.BindlessTextureRegistry;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.testutil.FakeDynamicQuadRingBackend;
import dev.voxelc.testutil.RecordingBindlessBackend;
import dev.voxelc.testutil.RecordingSubmitNodeCollector;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Headless unit tests for {@link DynamicCollectionController}, {@link DynamicVertexConsumer}, and
 * {@link DynamicTextureResolver} (Spec Sections 4.3 & 5.3).
 */
@Tag("integration")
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
        assertSame(
                vanillaDelegate,
                controller.interceptCollector(DynamicCategory.ENTITY, vanillaDelegate));

        controller.beginWorld3D(7L);
        assertTrue(controller.isInWorld3D());
        Object wrapped = controller.interceptCollector(DynamicCategory.ENTITY, vanillaDelegate);
        assertNotSame(vanillaDelegate, wrapped);
        assertEquals("wrapped:ENTITY:gui-collector", wrapped);

        // Per-category volatile A/B toggle restores vanilla immediately.
        controller.setEntitiesEnabled(false);
        assertSame(
                vanillaDelegate,
                controller.interceptCollector(DynamicCategory.ENTITY, vanillaDelegate));
        assertNotSame(
                vanillaDelegate,
                controller.interceptCollector(DynamicCategory.PARTICLE, vanillaDelegate));

        controller.setDynamicStreamEnabled(false);
        assertSame(
                vanillaDelegate,
                controller.interceptCollector(DynamicCategory.PARTICLE, vanillaDelegate));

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

        DynamicVertexConsumer consumer =
                new DynamicVertexConsumer(
                        ring,
                        q ->
                                recorder.record(
                                        "ENTITY",
                                        GeneralQuadLayout.textureSlot(q.packedMeta()),
                                        3,
                                        q),
                        recorder::recordRollback);

        assertEquals(DynamicVertexConsumer.NO_OVERLAY_U, consumer.currentOverlayU());
        assertEquals(DynamicVertexConsumer.NO_OVERLAY_V, consumer.currentOverlayV());

        // 1. Valid quad with hurt flash (overlayV=3) and depthBiasTier=3.
        consumer.configureBatch(
                GeneralQuadLayout.LAYER_CUTOUT,
                GeneralQuadLayout.ALPHA_CUTOFF_0_1,
                false,
                false,
                12,
                3,
                0);
        consumer.addVertex(
                        0f,
                        0f,
                        0f,
                        255,
                        255,
                        255,
                        255,
                        0f,
                        0f,
                        0,
                        DynamicVertexConsumer.HURT_OVERLAY_V,
                        10,
                        15)
                .addVertex(
                        1f,
                        0f,
                        0f,
                        255,
                        255,
                        255,
                        255,
                        1f,
                        0f,
                        0,
                        DynamicVertexConsumer.HURT_OVERLAY_V,
                        10,
                        15)
                .addVertex(
                        1f,
                        1f,
                        0f,
                        255,
                        255,
                        255,
                        255,
                        1f,
                        1f,
                        0,
                        DynamicVertexConsumer.HURT_OVERLAY_V,
                        10,
                        15)
                .addVertex(
                        0f,
                        1f,
                        0f,
                        255,
                        255,
                        255,
                        255,
                        0f,
                        1f,
                        0,
                        DynamicVertexConsumer.HURT_OVERLAY_V,
                        10,
                        15);

        assertEquals(1, ring.quadCount());
        assertEquals(
                DynamicVertexConsumer.NO_OVERLAY_U,
                consumer.currentOverlayU(),
                "Overlay U must reset to NO_OVERLAY after quad flush");
        assertEquals(
                DynamicVertexConsumer.NO_OVERLAY_V,
                consumer.currentOverlayV(),
                "Overlay V must reset to NO_OVERLAY (10) after quad flush");

        GeneralQuadLayout.GeneralQuad q1 = recorder.submissions().getFirst().quad();
        assertTrue(GeneralQuadLayout.isCameraRelative(q1.packedMeta()));
        assertFalse(GeneralQuadLayout.useSmoothLightGrid(q1.packedMeta()));
        assertEquals(
                GeneralQuadLayout.NORMAL_DIR_HINT_OCT16,
                GeneralQuadLayout.normalDirHint(q1.packedMeta()));
        assertEquals(12, GeneralQuadLayout.textureSlot(q1.packedMeta()));
        int overlayFlags = GeneralQuadLayout.overlayFlags(q1.auxFlags());
        assertTrue((overlayFlags & GeneralQuadLayout.OVERLAY_HURT_FLASH) != 0);
        assertEquals(
                3,
                GeneralQuadLayout.depthBiasTier(q1.auxFlags()),
                "depthBiasTier must pack into auxFlags[27:24]");

        // 2. Degenerate collinear quad (crossLenSq == 0 <= 1e-12) must trigger rollback without
        // harming q1.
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

        // Sampler1 (overlay) placed FIRST; Sampler0 placed SECOND (MC 26.3 PreparedRenderType
        // order).
        List<DynamicTextureResolver.SamplerBinding> bindings =
                List.of(
                        new DynamicTextureResolver.SamplerBinding(
                                "Sampler1", "minecraft:overlay", 111L, 222L),
                        new DynamicTextureResolver.SamplerBinding(
                                "Sampler0", "minecraft:entity/zombie", 333L, 444L));
        int slot = resolver.resolveSampler0Slot(bindings);
        assertEquals(1, slot, "Must bind Sampler0, never getFirst() (Sampler1)");

        // 0L handle or absent Sampler0 must return INVALID_SLOT (-1) without poisoning the cache.
        List<DynamicTextureResolver.SamplerBinding> zeroHandle =
                List.of(
                        new DynamicTextureResolver.SamplerBinding(
                                "Sampler0", "minecraft:entity/creeper", 0L, 555L));
        assertEquals(
                BindlessTextureRegistry.INVALID_SLOT, resolver.resolveSampler0Slot(zeroHandle));
        assertEquals(BindlessTextureRegistry.INVALID_SLOT, resolver.resolveSampler0Slot(List.of()));

        List<DynamicTextureResolver.SamplerBinding> validHandle =
                List.of(
                        new DynamicTextureResolver.SamplerBinding(
                                "Sampler0", "minecraft:entity/creeper", 666L, 555L));
        assertEquals(
                2,
                resolver.resolveSampler0Slot(validHandle),
                "Previously rejected 0L key must register normally once valid handles arrive");
    }

    @Test
    void configureBatchRejectsNegativeAndOutOfBoundsTextureSlots() {
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((_, _, _) -> {}, 16);
        DynamicVertexConsumer consumer = new DynamicVertexConsumer(ring);

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        consumer.configureBatch(
                                GeneralQuadLayout.LAYER_OPAQUE,
                                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                                false,
                                false,
                                -1,
                                0,
                                0));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        consumer.configureBatch(
                                GeneralQuadLayout.LAYER_OPAQUE,
                                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                                false,
                                false,
                                BindlessTextureRegistry.MAX_SLOTS,
                                0,
                                0));
    }

    @Test
    void stream2FeatureCaptureGuardsHandUploadAndPhaseTransitions() {
        FakeDynamicQuadRingBackend dynamicBackend = new FakeDynamicQuadRingBackend();
        VoxelCRegistrySync sync = new VoxelCRegistrySync(dynamicBackend);
        sync.attachBindlessBackend(new RecordingBindlessBackend());
        DynamicFrameCaptureSession session = new DynamicFrameCaptureSession();
        try {
            session.reset();

            // Simulate world 3D capture recording 1 quad and closing before GPU execution.
            session.beginWorld3D(sync, 10L, true, true, true, false);
            assertTrue(session.isCaptureActive());
            sync.dynamicQuadRing()
                    .appendQuadRaw(
                            0f, 0f, 0f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0,
                            0);
            session.finishWorld3DAndUpload();
            assertFalse(session.isCaptureActive());

            // Non-suppressed debug view skips beginFirstPersonHand(): finishHandIfActive() MUST be
            // a no-op
            // and must NOT re-upload world quads [0..1) as hand geometry.
            int uploadsBefore = dynamicBackend.uploads().size();
            Stream2ConsumerPool.HandCaptureRange skipped = session.finishHandIfActive();
            assertEquals(Stream2ConsumerPool.HandCaptureRange.EMPTY, skipped);
            assertEquals(uploadsBefore, dynamicBackend.uploads().size());

            // Calling finishHandIfActive() during WORLD_3D must also be a no-op without mutating
            // phase.
            session.beginWorld3D(sync, 11L, true, true, true, false);
            assertEquals(Stream2ConsumerPool.HandCaptureRange.EMPTY, session.finishHandIfActive());
            assertTrue(
                    session.isCaptureActive(),
                    "WORLD_3D capture state must not be cleared by a stray finishHandIfActive() call");
            session.finishWorld3DAndUpload();

            // beginFirstPersonHand() MUST refuse to open when frameIndex does not match last
            // beginWorld3D()
            assertFalse(session.beginFirstPersonHand(sync, 12L, true, true));
            assertFalse(session.isCaptureActive());

            // Matching frameIndex opens FIRST_PERSON_HAND, and captureParticles() MUST reject
            // FIRST_PERSON_HAND.
            sync.dynamicQuadRing()
                    .appendQuadRaw(
                            0f, 0f, 0f, 0, 1f, 0f, 0f, -1, 0f, 1f, 0f, 0, 0f, 0f, 1f, 0f, 0f, 1f, 0,
                            0);
            assertTrue(session.beginFirstPersonHand(sync, 11L, true, true));
            assertTrue(session.isCaptureActive());
            assertFalse(
                    session.captureParticles(
                            List.of(new QuadParticleFeatureRenderer.Submit(null, false))));
            Stream2ConsumerPool.HandCaptureRange handRange = session.finishHandAndUpload();
            assertEquals(new Stream2ConsumerPool.HandCaptureRange(1, 0), handRange);
            assertFalse(session.isCaptureActive());
        } finally {
            session.reset();
        }
    }

    @Test
    void dynamicVertexConsumerAveragesPerVertexColorAndLightInsteadOfLockingToVertexZero() {
        DynamicQuadRingBuffer ring = new DynamicQuadRingBuffer((_, _, _) -> {}, 16);
        List<GeneralQuadLayout.GeneralQuad> emitted = new ArrayList<>();
        DynamicVertexConsumer consumer = new DynamicVertexConsumer(ring, emitted::add, null);
        consumer.configureBatch(
                GeneralQuadLayout.LAYER_OPAQUE,
                GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                false,
                true,
                0,
                0,
                0);

        // Vertex 0 is in a dark AO corner (80, 80, 80, light 0/0); vertices 1..3 are fully lit.
        consumer.addVertex(0f, 0f, 0f, 80, 80, 80, 255, 0f, 0f, 0, 10, 0, 0)
                .addVertex(1f, 0f, 0f, 240, 240, 240, 255, 1f, 0f, 0, 10, 12, 12)
                .addVertex(1f, 1f, 0f, 240, 240, 240, 255, 1f, 1f, 0, 10, 12, 12)
                .addVertex(0f, 1f, 0f, 240, 240, 240, 255, 0f, 1f, 0, 10, 12, 12);

        assertEquals(1, ring.quadCount());
        GeneralQuadLayout.GeneralQuad quad = emitted.getFirst();
        int avgR = quad.packedColor() & 0xFF;
        int avgG = (quad.packedColor() >>> 8) & 0xFF;
        int avgB = (quad.packedColor() >>> 16) & 0xFF;
        int avgA = (quad.packedColor() >>> 24) & 0xFF;
        assertEquals(200, avgR);
        assertEquals(200, avgG);
        assertEquals(200, avgB);
        assertEquals(255, avgA);
        assertEquals(9, quad.packedLight() & 0xFF, "Average block light of (0,12,12,12) must be 9");
        assertEquals(
                9,
                (quad.packedLight() >>> 8) & 0xFF,
                "Average sky light of (0,12,12,12) must be 9");
    }

    @Test
    void directionalShadingFollowsVanillaRenderPipelineLightingContract() {
        // core/entity (NORMAL + BindGroupLayouts.LIGHTING, no NO_CARDINAL_LIGHTING) -> entity dual
        // light enabled
        assertFalse(
                Stream2PipelineClassifier.shouldDisableDirectionalShading(
                        false, Set.of("PER_FACE_LIGHTING"), true, true));
        // core/block moving blocks (no NORMAL, no LIGHTING UBO; ModelBlockRenderer bakes cardinal
        // shade) -> disabled
        assertTrue(
                Stream2PipelineClassifier.shouldDisableDirectionalShading(
                        false, Set.of(), false, false));
        // core/entity with NO_CARDINAL_LIGHTING -> disabled
        assertTrue(
                Stream2PipelineClassifier.shouldDisableDirectionalShading(
                        false, Set.of("NO_CARDINAL_LIGHTING"), true, true));
        // Emissive pipelines -> disabled
        assertTrue(
                Stream2PipelineClassifier.shouldDisableDirectionalShading(
                        true, Set.of(), true, true));
    }

    @Test
    void depthBiasTierBiasesCoplanarBlendedEntityOverlaysWithoutOverridingShadows() {
        assertEquals(
                0,
                Stream2PipelineClassifier.resolveDepthBiasTier(false, false, false, false),
                "Opaque/cutout base entity geometry stays at depthBiasTier 0");
        assertEquals(
                1,
                Stream2PipelineClassifier.resolveDepthBiasTier(false, false, false, true),
                "Blended entity overlays (e.g., HorseMarkingLayer entity_translucent) must receive tier 1 bias");
        assertEquals(
                1,
                Stream2PipelineClassifier.resolveDepthBiasTier(false, false, true, false),
                "Polygon-offset decals receive tier 1 bias");
        assertEquals(
                2,
                Stream2PipelineClassifier.resolveDepthBiasTier(true, false, false, true),
                "Ground shadows stay on tier 2 above regular overlays");
        assertEquals(
                2,
                Stream2PipelineClassifier.resolveDepthBiasTier(false, true, false, false),
                "Explicit LayeringTransform overlays stay on tier 2");
    }
}
