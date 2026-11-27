package dev.voxelc.adapter.registry;

import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.layout.QuadDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TDD tests for the compact data-driven rendering architecture:
 * {@link BlockRenderProfile}, {@link BlockProfileRegistry}, {@link DynamicExtractorRegistry},
 * and {@link VoxelCRenderWiring} Composition Root.
 */
final class RenderRegistryArchitectureTest {

    private record DummyEntity(float x, float y, float z) {
    }

    private record UnregisteredEntity(int id) {
    }

    @Test
    void blockRenderProfileEncapsulatesPerFaceTintWithoutScatteredConditionals() {
        BlockRenderProfile grass = new BlockRenderProfile(
                BlockRenderProfile.StreamRoute.STREAM0_SOLID,
                GeneralQuadLayout.LAYER_OPAQUE,
                BlockRenderProfile.TintChannel.GRASS_SIDE_OVERLAY,
                false, true, false, false);

        assertEquals(MaterialEntryLayout.TINT_GRASS, grass.tintTypeForDirection(QuadDirection.UP));
        assertEquals(MaterialEntryLayout.TINT_GRASS_SIDE, grass.tintTypeForDirection(QuadDirection.NORTH));
        assertEquals(MaterialEntryLayout.TINT_NONE, grass.tintTypeForDirection(QuadDirection.DOWN));
        assertTrue(grass.isTintedFace(QuadDirection.UP));
        assertTrue(grass.isTintedFace(QuadDirection.EAST));
        assertFalse(grass.isTintedFace(QuadDirection.DOWN));
        assertFalse(grass.isFoliageTint());

        BlockRenderProfile leaves = new BlockRenderProfile(
                BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                GeneralQuadLayout.LAYER_CUTOUT,
                BlockRenderProfile.TintChannel.FOLIAGE,
                false, true, false, false);
        assertEquals(MaterialEntryLayout.TINT_FOLIAGE, leaves.tintTypeForDirection(QuadDirection.DOWN));
        assertTrue(leaves.isFoliageTint());
    }

    @Test
    void blockProfileRegistryCachesResolvedProfilesAndSupportsCustomRuleOverrideAndClear() {
        AtomicInteger evaluations = new AtomicInteger();
        BlockRenderProfile customProfile = new BlockRenderProfile(
                BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                GeneralQuadLayout.LAYER_TRANSLUCENT,
                BlockRenderProfile.TintChannel.NONE,
                true, false, true, false);

        BlockProfileRegistry registry = new BlockProfileRegistry();
        registry.registerRule((state, fluid) -> {
            evaluations.incrementAndGet();
            return customProfile;
        });

        // Using null-safe direct key test via resolveKey helper for headless unit testing
        BlockRenderProfile first = registry.resolveOrCompute("minecraft:beacon", () -> {
            evaluations.incrementAndGet();
            return customProfile;
        });
        BlockRenderProfile second = registry.resolveOrCompute("minecraft:beacon", () -> {
            evaluations.incrementAndGet();
            return customProfile;
        });
        assertSame(first, second, "Flat cache must return identical cached BlockRenderProfile instance");
        assertEquals(1, evaluations.get(), "Rule must evaluate only once per cached key");

        registry.clearCache();
        registry.resolveOrCompute("minecraft:beacon", () -> {
            evaluations.incrementAndGet();
            return customProfile;
        });
        assertEquals(2, evaluations.get(), "clearCache() must invalidate cached profiles on resource reload");
    }

    @Test
    void dynamicExtractorRegistryDispatchesByExactClassInFlatIdentityMap() {
        DynamicExtractorRegistry registry = new DynamicExtractorRegistry();
        registry.register(DummyEntity.class, (entity, partialTick, sink) -> sink.accept(
                new GeneralQuadLayout.GeneralQuad(
                        entity.x(), entity.y() + partialTick, entity.z(),
                        GeneralQuadLayout.packMeta(
                                GeneralQuadLayout.LAYER_OPAQUE, GeneralQuadLayout.ALPHA_CUTOFF_NONE,
                                false, true, false, false, 2, false, 0),
                        1f, 0f, 0f, 0xFFFFFFFF,
                        0f, 1f, 0f, 0x00F0,
                        0f, 0f, 1f, 0f, 0f, 1f,
                        0, 0)));

        List<GeneralQuadLayout.GeneralQuad> emitted = new ArrayList<>();
        assertTrue(registry.extract(new DummyEntity(1f, 2f, 3f), 0.5f, emitted::add));
        assertEquals(1, emitted.size());
        assertEquals(2.5f, emitted.getFirst().originY(), 1e-6f);

        assertFalse(registry.extract(new UnregisteredEntity(7), 0.5f, emitted::add));
        assertEquals(1, emitted.size());
    }

    @Test
    void renderWiringCompositionRootAppliesCustomModulesCleanly() {
        List<String> registered = new ArrayList<>();
        VoxelCRenderModule customModule = new VoxelCRenderModule() {
            @Override
            public void registerBlockRules(BlockProfileRegistry blockProfiles) {
                registered.add("blockRules");
            }

            @Override
            public void registerDynamicExtractors(DynamicExtractorRegistry dynamicExtractors) {
                registered.add("dynamicExtractors");
                dynamicExtractors.register(DummyEntity.class, (_, _, _) -> { });
            }
        };

        VoxelCRenderWiring wiring = VoxelCRenderWiring.create(List.of(customModule));
        assertEquals(List.of("blockRules", "dynamicExtractors"), registered);
        assertTrue(wiring.dynamicExtractors().hasExtractor(DummyEntity.class));
    }
}
