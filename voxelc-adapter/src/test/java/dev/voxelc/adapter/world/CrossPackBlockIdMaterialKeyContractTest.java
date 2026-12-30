package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.core.layout.MaterialEntryLayout;
import dev.voxelc.core.material.MaterialTable;
import dev.voxelc.lod.VclodCodec;
import dev.voxelc.schema.layout.QuadDirection;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Red-lock contract tests for cross-resource-pack canonical Block-ID {@link VclodCodec.MaterialKey}
 * stability, {@link VclodCodec.MaterialKey#ROLE_BOTTOM} separation, graceful role fallback, and
 * {@code #fence_lod1} / beacon anchoring.
 */
final class CrossPackBlockIdMaterialKeyContractTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final class TestAtlasSprite extends TextureAtlasSprite {
        TestAtlasSprite(String spriteName) {
            super(
                    Identifier.fromNamespaceAndPath("minecraft", "textures/atlas/blocks.png"),
                    new SpriteContents(
                            Identifier.parse(spriteName),
                            new FrameSize(1, 1),
                            new NativeImage(1, 1, true)),
                    16,
                    16,
                    0,
                    0,
                    0);
        }
    }

    private static int registerFaceWithVariantSprite(
            BlockMaterialRegistry registry,
            BlockState state,
            QuadDirection dir,
            int tintType,
            int tintIndex,
            TextureAtlasSprite sprite) {
        try {
            Class<?> keyClass = Class.forName("dev.voxelc.adapter.world.BlockMaterialRegistry$Key");
            Constructor<?> keyCtor = keyClass.getDeclaredConstructor(BlockState.class, int.class);
            keyCtor.setAccessible(true);
            Object key = keyCtor.newInstance(state, dir.dir());

            Class<?> resolvedClass =
                    Class.forName(
                            "dev.voxelc.adapter.world.BlockMaterialRegistry$ResolvedFaceMaterial");
            Constructor<?> resolvedCtor =
                    resolvedClass.getDeclaredConstructor(
                            int.class,
                            int.class,
                            boolean.class,
                            int.class,
                            List.class,
                            float[].class,
                            TextureAtlasSprite.class,
                            List.class);
            resolvedCtor.setAccessible(true);
            List<MaterialTable.WeightedVariantInput> variants =
                    List.of(
                            MaterialTable.WeightedVariantInput.blockAtlas(
                                    sprite.getU0(),
                                    sprite.getV0(),
                                    sprite.getU1(),
                                    sprite.getV1(),
                                    0,
                                    1));
            Object resolved =
                    resolvedCtor.newInstance(
                            tintType, tintIndex, false, 0, variants, null, null, List.of(sprite));

            Method registerOrGet =
                    BlockMaterialRegistry.class.getDeclaredMethod(
                            "registerOrGet", keyClass, resolvedClass);
            registerOrGet.setAccessible(true);
            return (Integer) registerOrGet.invoke(registry, key, resolved);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(
                    "Failed to invoke BlockMaterialRegistry.registerOrGet seam for variant sprite",
                    e);
        }
    }

    @Test
    void grassBlockTopBottomSideAndFluidGetDistinctCanonicalBlockIdMaterialKeys() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState water = Blocks.WATER.defaultBlockState();

        int topId = registry.resolveMaterialId(grass, QuadDirection.UP);
        int bottomId = registry.resolveMaterialId(grass, QuadDirection.DOWN);
        int sideId = registry.resolveMaterialId(grass, QuadDirection.EAST);
        int waterId = registry.resolveMaterialId(water, QuadDirection.UP);

        assertTrue(topId > 0, "Grass UP must resolve to a valid material ID");
        assertTrue(bottomId > 0, "Grass DOWN must resolve to a valid material ID");
        assertTrue(sideId > 0, "Grass EAST must resolve to a valid material ID");
        assertTrue(waterId > 0, "Water UP must resolve to a valid material ID");

        VclodCodec.MaterialKey expectedTop =
                new VclodCodec.MaterialKey(
                        "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_TOP);
        VclodCodec.MaterialKey expectedBottom =
                new VclodCodec.MaterialKey(
                        "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_BOTTOM);
        VclodCodec.MaterialKey expectedWater =
                new VclodCodec.MaterialKey("minecraft:water", VclodCodec.MaterialKey.ROLE_FLUID);

        assertEquals(
                expectedTop,
                registry.stableKeyForMaterialId(topId),
                "Grass UP must anchor to canonical Block-ID with ROLE_TOP");
        assertEquals(
                expectedBottom,
                registry.stableKeyForMaterialId(bottomId),
                "Grass DOWN must anchor to canonical Block-ID with ROLE_BOTTOM (not ROLE_TOP)");

        VclodCodec.MaterialKey sideKey = registry.stableKeyForMaterialId(sideId);
        assertEquals(
                "minecraft:grass_block",
                sideKey.spriteKey(),
                "Grass EAST must anchor to canonical Block-ID minecraft:grass_block");
        assertTrue(
                sideKey.faceRole() == VclodCodec.MaterialKey.ROLE_SIDE
                        || sideKey.faceRole() == VclodCodec.MaterialKey.ROLE_OVERLAY,
                "Grass EAST must use ROLE_SIDE or ROLE_OVERLAY, got " + sideKey.faceRole());

        assertEquals(
                expectedWater,
                registry.stableKeyForMaterialId(waterId),
                "Pure fluid Water UP must anchor to canonical Block-ID with ROLE_FLUID");

        int resolvedTop = registry.resolveMaterialIdByStableKey(expectedTop);
        int resolvedBottom = registry.resolveMaterialIdByStableKey(expectedBottom);
        assertEquals(topId, resolvedTop, "ROLE_TOP lookup must resolve to grass top material ID");
        assertEquals(
                bottomId,
                resolvedBottom,
                "ROLE_BOTTOM lookup must resolve to grass bottom material ID");
        assertNotEquals(
                resolvedTop,
                resolvedBottom,
                "Grass ROLE_TOP and ROLE_BOTTOM must never collide to the same material ID");
    }

    @Test
    void customPackPrivateVariantSpriteNamesDoNotLeakIntoPersistentMaterialKeys() {
        BlockMaterialRegistry customPackRegistry = new BlockMaterialRegistry();
        BlockMaterialRegistry vanillaPackRegistry = new BlockMaterialRegistry();
        BlockMaterialRegistry vanillaReorderedRegistry = new BlockMaterialRegistry();

        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState grass = Blocks.GRASS_BLOCK.defaultBlockState();

        try (TextureAtlasSprite customStoneSprite =
                        new TestAtlasSprite("minecraft:block/stone_05_random_04");
                TextureAtlasSprite customGrassTopSprite =
                        new TestAtlasSprite("minecraft:block/grass_block_top_05_random_04");
                TextureAtlasSprite vanillaStoneSprite =
                        new TestAtlasSprite("minecraft:block/stone");
                TextureAtlasSprite vanillaGrassTopSprite =
                        new TestAtlasSprite("minecraft:block/grass_block_top")) {

            int customStoneId =
                    registerFaceWithVariantSprite(
                            customPackRegistry,
                            stone,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            customStoneSprite);
            int customGrassTopId =
                    registerFaceWithVariantSprite(
                            customPackRegistry,
                            grass,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            customGrassTopSprite);

            int vanillaStoneId =
                    registerFaceWithVariantSprite(
                            vanillaPackRegistry,
                            stone,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            vanillaStoneSprite);
            int vanillaGrassTopId =
                    registerFaceWithVariantSprite(
                            vanillaPackRegistry,
                            grass,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            vanillaGrassTopSprite);

            registerFaceWithVariantSprite(
                    vanillaReorderedRegistry,
                    grass,
                    QuadDirection.UP,
                    MaterialEntryLayout.TINT_GRASS,
                    0,
                    vanillaGrassTopSprite);
            registerFaceWithVariantSprite(
                    vanillaReorderedRegistry,
                    stone,
                    QuadDirection.UP,
                    MaterialEntryLayout.TINT_NONE,
                    -1,
                    vanillaStoneSprite);

            VclodCodec.MaterialKey expectedStoneKey =
                    new VclodCodec.MaterialKey("minecraft:stone", VclodCodec.MaterialKey.ROLE_TOP);
            VclodCodec.MaterialKey expectedGrassTopKey =
                    new VclodCodec.MaterialKey(
                            "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_TOP);

            VclodCodec.MaterialKey customStoneKey =
                    customPackRegistry.stableKeyForMaterialId(customStoneId);
            VclodCodec.MaterialKey customGrassTopKey =
                    customPackRegistry.stableKeyForMaterialId(customGrassTopId);

            assertEquals(
                    expectedStoneKey,
                    customStoneKey,
                    "Custom resource pack private variant sprite must not leak into MaterialKey");
            assertNotEquals(
                    "minecraft:block/stone_05_random_04",
                    customStoneKey.spriteKey(),
                    "Private CTM/random sprite name must never persist as MaterialKey.spriteKey");
            assertEquals(
                    expectedGrassTopKey,
                    customGrassTopKey,
                    "Custom grass variant sprite must canonicalize to minecraft:grass_block");

            int crossPackStoneId = vanillaPackRegistry.resolveMaterialIdByStableKey(customStoneKey);
            assertTrue(
                    crossPackStoneId > 0,
                    "MaterialKey extracted from custom pack must resolve on vanilla registry");
            assertEquals(
                    vanillaStoneId,
                    crossPackStoneId,
                    "Cross-pack stone MaterialKey must resolve to vanilla stone material ID");

            int crossPackGrassId =
                    vanillaPackRegistry.resolveMaterialIdByStableKey(customGrassTopKey);
            assertEquals(
                    vanillaGrassTopId,
                    crossPackGrassId,
                    "Cross-pack grass MaterialKey must resolve to vanilla grass top material ID");

            assertNotEquals(
                    customPackRegistry.computeResourcePackHash(),
                    vanillaPackRegistry.computeResourcePackHash(),
                    "Distinct packs with different underlying sprite names must produce different"
                            + " computeResourcePackHash() so STALE_OPTICAL_POLICY rebake triggers");
            assertEquals(
                    vanillaPackRegistry.computeResourcePackHash(),
                    vanillaReorderedRegistry.computeResourcePackHash(),
                    "computeResourcePackHash() must remain invariant to registration order");
        }

        // Positive control: explicitSpriteKey test-only path used by registerFaceForTest remains
        // intact.
        BlockMaterialRegistry explicitRegistry = new BlockMaterialRegistry();
        int explicitId =
                explicitRegistry.registerFaceForTest(
                        stone,
                        QuadDirection.UP,
                        MaterialEntryLayout.TINT_NONE,
                        -1,
                        "minecraft:block/explicit_test_override");
        assertEquals(
                new VclodCodec.MaterialKey(
                        "minecraft:block/explicit_test_override", VclodCodec.MaterialKey.ROLE_TOP),
                explicitRegistry.stableKeyForMaterialId(explicitId),
                "Explicit sprite key override path for registerFaceForTest must be preserved");
    }

    @Test
    void resolveMaterialIdByStableKeyGracefullyFallsBackBottomToTopAndOverlayToSide() {
        BlockMaterialRegistry registry = new BlockMaterialRegistry();

        // Register ONLY ROLE_TOP for oak_leaves (singleFaceProxy style, no ROLE_BOTTOM entry).
        int oakLeavesTopId =
                registry.resolveMaterialId(Blocks.OAK_LEAVES.defaultBlockState(), QuadDirection.UP);
        assertTrue(oakLeavesTopId > 0);
        assertEquals(
                new VclodCodec.MaterialKey("minecraft:oak_leaves", VclodCodec.MaterialKey.ROLE_TOP),
                registry.stableKeyForMaterialId(oakLeavesTopId));

        int fallbackBottomId =
                registry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "minecraft:oak_leaves", VclodCodec.MaterialKey.ROLE_BOTTOM));
        assertTrue(
                fallbackBottomId > 0,
                "ROLE_BOTTOM lookup must fall back to ROLE_TOP when only ROLE_TOP is registered");
        assertEquals(
                oakLeavesTopId,
                fallbackBottomId,
                "ROLE_BOTTOM fallback must return the registered ROLE_TOP material ID");

        // Register ONLY ROLE_SIDE for grass_block (headless has no overlayUv -> no ROLE_OVERLAY).
        int grassSideId =
                registry.resolveMaterialId(
                        Blocks.GRASS_BLOCK.defaultBlockState(), QuadDirection.EAST);
        assertTrue(grassSideId > 0);
        assertEquals(
                new VclodCodec.MaterialKey(
                        "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_SIDE),
                registry.stableKeyForMaterialId(grassSideId));

        int fallbackOverlayId =
                registry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_OVERLAY));
        assertTrue(
                fallbackOverlayId > 0,
                "ROLE_OVERLAY lookup must fall back to ROLE_SIDE when pack omits side overlay");
        assertEquals(
                grassSideId,
                fallbackOverlayId,
                "ROLE_OVERLAY fallback must return the registered ROLE_SIDE material ID");

        // Negative control: genuinely unknown block ID must still return -1.
        assertEquals(
                -1,
                registry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "mod_removed:nonexistent_block", VclodCodec.MaterialKey.ROLE_TOP)),
                "Unknown block ROLE_TOP must return -1");
        assertEquals(
                -1,
                registry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "mod_removed:nonexistent_block",
                                VclodCodec.MaterialKey.ROLE_BOTTOM)),
                "Unknown block ROLE_BOTTOM must return -1");
        assertEquals(
                -1,
                registry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "mod_removed:nonexistent_block",
                                VclodCodec.MaterialKey.ROLE_OVERLAY)),
                "Unknown block ROLE_OVERLAY must return -1");
        assertEquals(
                0,
                registry.resolveMaterialIdByStableKey(VclodCodec.MaterialKey.SENTINEL),
                "Sentinel key must still resolve to material ID 0");
    }

    @Test
    void fenceLod1KeyAnchorsToCanonicalBlockIdAcrossResourcePacks() {
        BlockMaterialRegistry customPackRegistry = new BlockMaterialRegistry();
        BlockMaterialRegistry vanillaRegistry = new BlockMaterialRegistry();
        BlockState oakFence = Blocks.OAK_FENCE.defaultBlockState();
        BlockState whiteConcrete = Blocks.CONCRETE.white().defaultBlockState();

        try (TextureAtlasSprite customPlanksSprite =
                        new TestAtlasSprite("minecraft:block/oak_planks_05_random_04");
                TextureAtlasSprite vanillaPlanksSprite =
                        new TestAtlasSprite("minecraft:block/oak_planks");
                TextureAtlasSprite customConcreteSprite =
                        new TestAtlasSprite("minecraft:block/white_concrete_05_random_02")) {

            // Simulate live custom resource pack where OAK_FENCE EAST resolves to a private
            // plank variant sprite before #fence_lod1 material registration.
            registerFaceWithVariantSprite(
                    customPackRegistry,
                    oakFence,
                    QuadDirection.EAST,
                    MaterialEntryLayout.TINT_NONE,
                    -1,
                    customPlanksSprite);
            int customFenceLod1Id = customPackRegistry.resolveFenceLod1MaterialId(oakFence, null);
            assertTrue(customFenceLod1Id > 0, "Oak fence LOD1 must resolve to valid material ID");

            VclodCodec.MaterialKey expectedFenceKey =
                    new VclodCodec.MaterialKey(
                            "minecraft:oak_fence#fence_lod1", VclodCodec.MaterialKey.ROLE_SIDE);
            VclodCodec.MaterialKey actualFenceKey =
                    customPackRegistry.stableKeyForMaterialId(customFenceLod1Id);
            assertEquals(
                    expectedFenceKey,
                    actualFenceKey,
                    "Fence LOD1 MaterialKey must anchor to canonical block ID"
                            + " minecraft:oak_fence#fence_lod1 (not private plank sprite)");

            registerFaceWithVariantSprite(
                    vanillaRegistry,
                    oakFence,
                    QuadDirection.EAST,
                    MaterialEntryLayout.TINT_NONE,
                    -1,
                    vanillaPlanksSprite);
            int vanillaFenceLod1Id = vanillaRegistry.resolveFenceLod1MaterialId(oakFence, null);
            int crossPackFenceId = vanillaRegistry.resolveMaterialIdByStableKey(actualFenceKey);
            assertTrue(
                    crossPackFenceId > 0,
                    "Fence LOD1 MaterialKey from custom pack must resolve cleanly on vanilla"
                            + " registry");
            assertEquals(
                    vanillaFenceLod1Id,
                    crossPackFenceId,
                    "Cross-pack fence LOD1 MaterialKey must match vanilla oak_fence#fence_lod1 ID");

            // Horizon beacon beam lookup: white_concrete anchors to canonical block ID regardless
            // of custom sprite variant.
            int customConcreteId =
                    registerFaceWithVariantSprite(
                            customPackRegistry,
                            whiteConcrete,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            customConcreteSprite);
            VclodCodec.MaterialKey expectedConcreteKey =
                    new VclodCodec.MaterialKey(
                            "minecraft:white_concrete", VclodCodec.MaterialKey.ROLE_TOP);
            assertEquals(
                    expectedConcreteKey,
                    customPackRegistry.stableKeyForMaterialId(customConcreteId),
                    "White concrete with custom sprite must anchor to minecraft:white_concrete");
        }

        // Fresh headless registry lookup for horizon beacon beam material.
        BlockMaterialRegistry beaconRegistry = new BlockMaterialRegistry();
        int whiteConcreteId = beaconRegistry.resolveMaterialId(whiteConcrete, QuadDirection.UP);
        assertTrue(whiteConcreteId > 0);
        int resolvedBeaconId =
                beaconRegistry.resolveMaterialIdByStableKey(
                        new VclodCodec.MaterialKey(
                                "minecraft:white_concrete", VclodCodec.MaterialKey.ROLE_TOP));
        assertEquals(
                whiteConcreteId,
                resolvedBeaconId,
                "Horizon beacon lookup by canonical minecraft:white_concrete must resolve");
    }
}
