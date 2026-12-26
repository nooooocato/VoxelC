package dev.voxelc.adapter.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * TDD tests for the compact data-driven rendering architecture: {@link BlockRenderProfile}, {@link
 * BlockProfileRegistry}, and {@link VoxelCRenderWiring} Composition Root.
 */
@Tag("contract")
final class RenderRegistryArchitectureTest {

    @Test
    void blockRenderProfileEncapsulatesPerFaceTintWithoutScatteredConditionals() {
        BlockRenderProfile grass =
                new BlockRenderProfile(
                        BlockRenderProfile.StreamRoute.STREAM0_SOLID,
                        GeneralQuadLayout.LAYER_OPAQUE,
                        BlockRenderProfile.TintChannel.GRASS_SIDE_OVERLAY,
                        false,
                        true,
                        false,
                        false);

        assertEquals(MaterialEntryLayout.TINT_GRASS, grass.tintTypeForDirection(QuadDirection.UP));
        assertEquals(
                MaterialEntryLayout.TINT_GRASS_SIDE,
                grass.tintTypeForDirection(QuadDirection.NORTH));
        assertEquals(MaterialEntryLayout.TINT_NONE, grass.tintTypeForDirection(QuadDirection.DOWN));
        assertTrue(grass.isTintedFace(QuadDirection.UP));
        assertTrue(grass.isTintedFace(QuadDirection.EAST));
        assertFalse(grass.isTintedFace(QuadDirection.DOWN));
        assertFalse(grass.isFoliageTint());

        BlockRenderProfile leaves =
                new BlockRenderProfile(
                        BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                        GeneralQuadLayout.LAYER_CUTOUT,
                        BlockRenderProfile.TintChannel.FOLIAGE,
                        false,
                        true,
                        false,
                        false);
        assertEquals(
                MaterialEntryLayout.TINT_FOLIAGE, leaves.tintTypeForDirection(QuadDirection.DOWN));
        assertTrue(leaves.isFoliageTint());
    }

    @Test
    void blockProfileRegistryCachesResolvedProfilesAndSupportsCustomRuleOverrideAndClear() {
        AtomicInteger evaluations = new AtomicInteger();
        BlockRenderProfile customProfile =
                new BlockRenderProfile(
                        BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                        GeneralQuadLayout.LAYER_TRANSLUCENT,
                        BlockRenderProfile.TintChannel.NONE,
                        true,
                        false,
                        true,
                        false);

        BlockProfileRegistry registry = new BlockProfileRegistry();
        registry.registerRule((state, fluid) -> {
            evaluations.incrementAndGet();
            return customProfile;
        });

        BlockRenderProfile first =
                registry.resolveOrCompute(
                        "minecraft:beacon",
                        () -> {
                            evaluations.incrementAndGet();
                            return customProfile;
                        });
        BlockRenderProfile second =
                registry.resolveOrCompute(
                        "minecraft:beacon",
                        () -> {
                            evaluations.incrementAndGet();
                            return customProfile;
                        });
        assertSame(
                first,
                second,
                "Flat cache must return identical cached BlockRenderProfile instance");
        assertEquals(1, evaluations.get(), "Rule must evaluate only once per cached key");

        registry.clearCache();
        registry.resolveOrCompute(
                "minecraft:beacon",
                () -> {
                    evaluations.incrementAndGet();
                    return customProfile;
                });
        assertEquals(
                2,
                evaluations.get(),
                "clearCache() must invalidate cached profiles on resource reload");
    }

    @Test
    void renderWiringCompositionRootAppliesCustomModulesCleanly() {
        List<String> registered = new ArrayList<>();
        VoxelCRenderModule customModule =
                new VoxelCRenderModule() {
                    @Override
                    public void registerBlockRules(BlockProfileRegistry blockProfiles) {
                        registered.add("blockRules");
                    }
                };

        BlockProfileRegistry registry = BlockProfileRegistry.create(List.of(customModule));
        assertEquals(List.of("blockRules"), registered);
        assertEquals(0, registry.cachedCount());
    }

    @Test
    void identityProfileTableHandlesGrowthAndCollisionsWaitFree() {
        BlockProfileRegistry.IdentityProfileTable table =
                BlockProfileRegistry.IdentityProfileTable.EMPTY;
        Object[] keys = new Object[96];
        BlockRenderProfile[] vals = new BlockRenderProfile[96];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = new Object();
            vals[i] =
                    new BlockRenderProfile(
                            BlockRenderProfile.StreamRoute.STREAM0_SOLID,
                            GeneralQuadLayout.LAYER_OPAQUE,
                            BlockRenderProfile.TintChannel.NONE,
                            (i & 1) == 0,
                            true,
                            false,
                            false);
            table = table.with(keys[i], vals[i]);
        }
        assertEquals(keys.length, table.size());
        for (int i = 0; i < keys.length; i++) {
            assertSame(vals[i], table.get(keys[i]));
        }
        assertSame(null, table.get(new Object()));
    }
}
