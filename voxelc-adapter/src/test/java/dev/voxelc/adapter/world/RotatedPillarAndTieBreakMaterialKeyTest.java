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
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Red-lock contract tests for RF-19 ({@code [R18-B1]}): deterministic {@link
 * VclodCodec.MaterialKey} winner tie-break ensuring default upright rotated pillars and default
 * unlit side faces win regardless of {@link BlockState} or {@link QuadDirection} registration
 * order, while tinted variants continue to outrank untinted variants.
 */
final class RotatedPillarAndTieBreakMaterialKeyTest {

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

    private static Map<QuadDirection, Integer> registerOakLogFaces(
            BlockMaterialRegistry registry,
            BlockState state,
            boolean ringsOnXAxis,
            TextureAtlasSprite ringsSprite,
            TextureAtlasSprite barkSprite,
            QuadDirection... directions) {
        Map<QuadDirection, Integer> ids = new EnumMap<>(QuadDirection.class);
        for (QuadDirection dir : directions) {
            boolean isRings =
                    ringsOnXAxis
                            ? (dir == QuadDirection.EAST || dir == QuadDirection.WEST)
                            : (dir == QuadDirection.UP || dir == QuadDirection.DOWN);
            int id =
                    registerFaceWithVariantSprite(
                            registry,
                            state,
                            dir,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            isRings ? ringsSprite : barkSprite);
            ids.put(dir, id);
        }
        return ids;
    }

    @Test
    void oakLogDefaultUprightAxisWinsOverAxisXRegardlessOfRegistrationOrder() {
        BlockState oakLogDefault = Blocks.OAK_LOG.defaultBlockState();
        BlockState oakLogAxisX = oakLogDefault.setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
        assertEquals(
                Direction.Axis.Y,
                oakLogDefault.getValue(RotatedPillarBlock.AXIS),
                "Blocks.OAK_LOG defaultBlockState() must be upright axis=y");
        assertNotEquals(oakLogDefault, oakLogAxisX);

        VclodCodec.MaterialKey sideKey =
                new VclodCodec.MaterialKey("minecraft:oak_log", VclodCodec.MaterialKey.ROLE_SIDE);
        VclodCodec.MaterialKey topKey =
                new VclodCodec.MaterialKey("minecraft:oak_log", VclodCodec.MaterialKey.ROLE_TOP);
        VclodCodec.MaterialKey bottomKey =
                new VclodCodec.MaterialKey("minecraft:oak_log", VclodCodec.MaterialKey.ROLE_BOTTOM);

        QuadDirection[] allDirs = QuadDirection.values();

        try (TextureAtlasSprite ringsSprite = new TestAtlasSprite("minecraft:block/oak_log_top");
                TextureAtlasSprite barkSprite = new TestAtlasSprite("minecraft:block/oak_log");
                TextureAtlasSprite altPackBarkSprite =
                        new TestAtlasSprite("minecraft:block/oak_log_alt_pack")) {

            // Registry A: axis=x registered first (mimicking Block.BLOCK_STATE_REGISTRY order),
            // then defaultBlockState() axis=y.
            BlockMaterialRegistry registryA = new BlockMaterialRegistry();
            Map<QuadDirection, Integer> axisXIdsA =
                    registerOakLogFaces(
                            registryA, oakLogAxisX, true, ringsSprite, barkSprite, allDirs);
            Map<QuadDirection, Integer> axisYIdsA =
                    registerOakLogFaces(
                            registryA, oakLogDefault, false, ringsSprite, barkSprite, allDirs);

            // Registry B: defaultBlockState() axis=y registered first, then axis=x.
            BlockMaterialRegistry registryB = new BlockMaterialRegistry();
            Map<QuadDirection, Integer> axisYIdsB =
                    registerOakLogFaces(
                            registryB, oakLogDefault, false, ringsSprite, barkSprite, allDirs);
            Map<QuadDirection, Integer> axisXIdsB =
                    registerOakLogFaces(
                            registryB, oakLogAxisX, true, ringsSprite, barkSprite, allDirs);

            int axisYEastA = axisYIdsA.get(QuadDirection.EAST);
            int axisXEastA = axisXIdsA.get(QuadDirection.EAST);
            int axisYUpA = axisYIdsA.get(QuadDirection.UP);
            int axisXUpA = axisXIdsA.get(QuadDirection.UP);
            int axisYDownA = axisYIdsA.get(QuadDirection.DOWN);
            int axisXDownA = axisXIdsA.get(QuadDirection.DOWN);

            int resolvedSideA = registryA.resolveMaterialIdByStableKey(sideKey);
            int resolvedTopA = registryA.resolveMaterialIdByStableKey(topKey);
            int resolvedBottomA = registryA.resolveMaterialIdByStableKey(bottomKey);
            assertEquals(
                    axisYEastA,
                    resolvedSideA,
                    "Registry A (axis=x first): ROLE_SIDE must resolve to upright axis=y EAST bark"
                            + " ID");
            assertNotEquals(
                    axisXEastA,
                    resolvedSideA,
                    "Registry A: ROLE_SIDE must not resolve to horizontal axis=x EAST rings ID");
            assertEquals(
                    axisYUpA,
                    resolvedTopA,
                    "Registry A (axis=x first): ROLE_TOP must resolve to upright axis=y UP rings"
                            + " ID");
            assertNotEquals(
                    axisXUpA,
                    resolvedTopA,
                    "Registry A: ROLE_TOP must not resolve to horizontal axis=x UP bark ID");
            assertEquals(
                    axisYDownA,
                    resolvedBottomA,
                    "Registry A (axis=x first): ROLE_BOTTOM must resolve to upright axis=y DOWN"
                            + " rings ID");
            assertNotEquals(
                    axisXDownA,
                    resolvedBottomA,
                    "Registry A: ROLE_BOTTOM must not resolve to horizontal axis=x DOWN bark ID");

            int axisYEastB = axisYIdsB.get(QuadDirection.EAST);
            int axisXEastB = axisXIdsB.get(QuadDirection.EAST);
            int axisYUpB = axisYIdsB.get(QuadDirection.UP);
            int axisXUpB = axisXIdsB.get(QuadDirection.UP);
            int axisYDownB = axisYIdsB.get(QuadDirection.DOWN);
            int axisXDownB = axisXIdsB.get(QuadDirection.DOWN);

            int resolvedSideB = registryB.resolveMaterialIdByStableKey(sideKey);
            int resolvedTopB = registryB.resolveMaterialIdByStableKey(topKey);
            int resolvedBottomB = registryB.resolveMaterialIdByStableKey(bottomKey);
            assertEquals(
                    axisYEastB,
                    resolvedSideB,
                    "Registry B (axis=y first): ROLE_SIDE must resolve to upright axis=y EAST bark"
                            + " ID");
            assertNotEquals(
                    axisXEastB,
                    resolvedSideB,
                    "Registry B: ROLE_SIDE must not resolve to horizontal axis=x EAST rings ID");
            assertEquals(
                    axisYUpB,
                    resolvedTopB,
                    "Registry B (axis=y first): ROLE_TOP must resolve to upright axis=y UP rings"
                            + " ID");
            assertNotEquals(
                    axisXUpB,
                    resolvedTopB,
                    "Registry B: ROLE_TOP must not resolve to horizontal axis=x UP bark ID");
            assertEquals(
                    axisYDownB,
                    resolvedBottomB,
                    "Registry B (axis=y first): ROLE_BOTTOM must resolve to upright axis=y DOWN"
                            + " rings ID");
            assertNotEquals(
                    axisXDownB,
                    resolvedBottomB,
                    "Registry B: ROLE_BOTTOM must not resolve to horizontal axis=x DOWN bark ID");

            long hashA = registryA.computeResourcePackHash();
            long hashB = registryB.computeResourcePackHash();
            assertNotEquals(0L, hashA, "Registry A resource pack hash must be non-zero");
            assertNotEquals(0L, hashB, "Registry B resource pack hash must be non-zero");
            assertEquals(
                    hashA,
                    hashB,
                    "computeResourcePackHash() must be identical regardless of axis=x vs axis=y"
                            + " registration order");

            // Registry C: alternate resource pack bark sprite must produce a distinct pack hash.
            BlockMaterialRegistry registryC = new BlockMaterialRegistry();
            registerOakLogFaces(
                    registryC, oakLogAxisX, true, ringsSprite, altPackBarkSprite, allDirs);
            registerOakLogFaces(
                    registryC, oakLogDefault, false, ringsSprite, altPackBarkSprite, allDirs);
            long hashC = registryC.computeResourcePackHash();
            assertNotEquals(0L, hashC, "Registry C resource pack hash must be non-zero");
            assertNotEquals(
                    hashA,
                    hashC,
                    "Different resource pack bark sprite must produce a different"
                            + " computeResourcePackHash()");
        }
    }

    @Test
    void furnaceDefaultStateAndEastSideWinOverLitAndNorthFrontRegardlessOfOrder() {
        BlockState furnaceDefault = Blocks.FURNACE.defaultBlockState();
        BlockState furnaceLit = furnaceDefault.setValue(BlockStateProperties.LIT, true);
        assertEquals(
                Direction.NORTH,
                furnaceDefault.getValue(BlockStateProperties.HORIZONTAL_FACING),
                "Blocks.FURNACE defaultBlockState() must face NORTH");
        assertEquals(
                Boolean.FALSE,
                furnaceDefault.getValue(BlockStateProperties.LIT),
                "Blocks.FURNACE defaultBlockState() must be unlit");
        assertNotEquals(furnaceDefault, furnaceLit);

        VclodCodec.MaterialKey sideKey =
                new VclodCodec.MaterialKey("minecraft:furnace", VclodCodec.MaterialKey.ROLE_SIDE);

        try (TextureAtlasSprite litFrontSprite =
                        new TestAtlasSprite("minecraft:block/furnace_front_on");
                TextureAtlasSprite litSideSprite =
                        new TestAtlasSprite("minecraft:block/furnace_side_lit");
                TextureAtlasSprite frontSprite =
                        new TestAtlasSprite("minecraft:block/furnace_front");
                TextureAtlasSprite sideSprite =
                        new TestAtlasSprite("minecraft:block/furnace_side")) {

            // Registry A: lit=true + NORTH front registered before defaultBlockState() + EAST side.
            BlockMaterialRegistry registryA = new BlockMaterialRegistry();
            int litNorthA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceLit,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            litFrontSprite);
            int litEastA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceLit,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            litSideSprite);
            int defaultNorthA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceDefault,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            frontSprite);
            int defaultSouthA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceDefault,
                            QuadDirection.SOUTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);
            int defaultWestA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceDefault,
                            QuadDirection.WEST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);
            int defaultEastA =
                    registerFaceWithVariantSprite(
                            registryA,
                            furnaceDefault,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);

            // Registry B: defaultBlockState() + EAST side registered before NORTH front and lit.
            BlockMaterialRegistry registryB = new BlockMaterialRegistry();
            int defaultEastB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceDefault,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);
            int defaultWestB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceDefault,
                            QuadDirection.WEST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);
            int defaultSouthB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceDefault,
                            QuadDirection.SOUTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            sideSprite);
            int defaultNorthB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceDefault,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            frontSprite);
            int litEastB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceLit,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            litSideSprite);
            int litNorthB =
                    registerFaceWithVariantSprite(
                            registryB,
                            furnaceLit,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            litFrontSprite);

            int resolvedSideA = registryA.resolveMaterialIdByStableKey(sideKey);
            assertEquals(
                    defaultEastA,
                    resolvedSideA,
                    "Registry A (lit + NORTH first): ROLE_SIDE must resolve to defaultBlockState()"
                            + " EAST (dir=0) side material ID");
            assertNotEquals(
                    litNorthA,
                    resolvedSideA,
                    "Registry A: ROLE_SIDE must not resolve to lit=true NORTH front ID");
            assertNotEquals(
                    litEastA,
                    resolvedSideA,
                    "Registry A: ROLE_SIDE must not resolve to lit=true EAST side ID");
            assertNotEquals(
                    defaultNorthA,
                    resolvedSideA,
                    "Registry A: ROLE_SIDE must not resolve to defaultBlockState() NORTH front ID");
            assertNotEquals(defaultSouthA, resolvedSideA);
            assertNotEquals(defaultWestA, resolvedSideA);

            int resolvedSideB = registryB.resolveMaterialIdByStableKey(sideKey);
            assertEquals(
                    defaultEastB,
                    resolvedSideB,
                    "Registry B (default + EAST first): ROLE_SIDE must resolve to"
                            + " defaultBlockState() EAST (dir=0) side material ID");
            assertNotEquals(
                    litNorthB,
                    resolvedSideB,
                    "Registry B: ROLE_SIDE must not resolve to lit=true NORTH front ID");
            assertNotEquals(
                    litEastB,
                    resolvedSideB,
                    "Registry B: ROLE_SIDE must not resolve to lit=true EAST side ID");
            assertNotEquals(
                    defaultNorthB,
                    resolvedSideB,
                    "Registry B: ROLE_SIDE must not resolve to defaultBlockState() NORTH front ID");
            assertNotEquals(defaultSouthB, resolvedSideB);
            assertNotEquals(defaultWestB, resolvedSideB);

            long hashA = registryA.computeResourcePackHash();
            long hashB = registryB.computeResourcePackHash();
            assertNotEquals(0L, hashA, "Furnace Registry A resource pack hash must be non-zero");
            assertEquals(
                    hashA,
                    hashB,
                    "Furnace computeResourcePackHash() must be identical across lit+NORTH-first"
                            + " and default+EAST-first registration orders");
        }
    }

    @Test
    void tintedNonDefaultOrDefaultVariantStillBeatsUntintedVariant() {
        BlockState defaultGrass = Blocks.GRASS_BLOCK.defaultBlockState();
        BlockState snowyGrass = defaultGrass.setValue(BlockStateProperties.SNOWY, true);
        assertEquals(
                Boolean.FALSE,
                defaultGrass.getValue(BlockStateProperties.SNOWY),
                "Blocks.GRASS_BLOCK defaultBlockState() must have snowy=false");
        assertNotEquals(defaultGrass, snowyGrass);

        VclodCodec.MaterialKey grassTopKey =
                new VclodCodec.MaterialKey(
                        "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_TOP);
        VclodCodec.MaterialKey grassSideKey =
                new VclodCodec.MaterialKey(
                        "minecraft:grass_block", VclodCodec.MaterialKey.ROLE_SIDE);

        try (TextureAtlasSprite snowTopSprite = new TestAtlasSprite("minecraft:block/snow");
                TextureAtlasSprite grassTopSprite =
                        new TestAtlasSprite("minecraft:block/grass_block_top");
                TextureAtlasSprite untintedSideSprite =
                        new TestAtlasSprite("minecraft:block/grass_block_snow");
                TextureAtlasSprite tintedSideSprite =
                        new TestAtlasSprite("minecraft:block/grass_block_side")) {

            // Case 1: snowy=true (untinted, non-default) registered before defaultBlockState()
            // (snowy=false, tinted TINT_GRASS) — tinted default must win ROLE_TOP.
            BlockMaterialRegistry regSnowyFirst = new BlockMaterialRegistry();
            int snowyTopId =
                    registerFaceWithVariantSprite(
                            regSnowyFirst,
                            snowyGrass,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            snowTopSprite);
            int defaultTopId =
                    registerFaceWithVariantSprite(
                            regSnowyFirst,
                            defaultGrass,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            grassTopSprite);
            assertTrue(snowyTopId > 0 && defaultTopId > 0);
            int resolvedTopA = regSnowyFirst.resolveMaterialIdByStableKey(grassTopKey);
            assertEquals(
                    defaultTopId,
                    resolvedTopA,
                    "Tinted defaultBlockState() must beat prior untinted snowy=true for ROLE_TOP");
            assertEquals(
                    MaterialEntryLayout.TINT_GRASS,
                    regSnowyFirst.entry(resolvedTopA).tintType(),
                    "Winning ROLE_TOP entry must remain TINT_GRASS");

            BlockMaterialRegistry regDefaultFirst = new BlockMaterialRegistry();
            int defaultTopFirstId =
                    registerFaceWithVariantSprite(
                            regDefaultFirst,
                            defaultGrass,
                            QuadDirection.UP,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            grassTopSprite);
            registerFaceWithVariantSprite(
                    regDefaultFirst,
                    snowyGrass,
                    QuadDirection.UP,
                    MaterialEntryLayout.TINT_NONE,
                    -1,
                    snowTopSprite);
            assertEquals(
                    defaultTopFirstId,
                    regDefaultFirst.resolveMaterialIdByStableKey(grassTopKey),
                    "Subsequent untinted snowy=true must not displace tinted defaultBlockState()");
            assertEquals(
                    regSnowyFirst.computeResourcePackHash(),
                    regDefaultFirst.computeResourcePackHash(),
                    "Grass ROLE_TOP pack hash must be invariant to registration order");

            // Case 2: tinted non-default variant (snowy=true, NORTH dir=5, TINT_GRASS) vs untinted
            // default variant (snowy=false, EAST dir=0, TINT_NONE) — Priority 1 (tinted >
            // untinted) must still beat Priority 2 (defaultBlockState) and Priority 3 (lower dir)
            // in BOTH registration orders.
            BlockMaterialRegistry regUntintedDefaultFirst = new BlockMaterialRegistry();
            int untintedDefaultEastA =
                    registerFaceWithVariantSprite(
                            regUntintedDefaultFirst,
                            defaultGrass,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            untintedSideSprite);
            int tintedNonDefaultNorthA =
                    registerFaceWithVariantSprite(
                            regUntintedDefaultFirst,
                            snowyGrass,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            tintedSideSprite);
            int resolvedSideA = regUntintedDefaultFirst.resolveMaterialIdByStableKey(grassSideKey);
            assertEquals(
                    tintedNonDefaultNorthA,
                    resolvedSideA,
                    "Tinted non-default variant must beat untinted defaultBlockState() EAST even"
                            + " when untinted default registers first");
            assertNotEquals(untintedDefaultEastA, resolvedSideA);
            assertEquals(
                    MaterialEntryLayout.TINT_GRASS,
                    regUntintedDefaultFirst.entry(resolvedSideA).tintType());

            BlockMaterialRegistry regTintedNonDefaultFirst = new BlockMaterialRegistry();
            int tintedNonDefaultNorthB =
                    registerFaceWithVariantSprite(
                            regTintedNonDefaultFirst,
                            snowyGrass,
                            QuadDirection.NORTH,
                            MaterialEntryLayout.TINT_GRASS,
                            0,
                            tintedSideSprite);
            int untintedDefaultEastB =
                    registerFaceWithVariantSprite(
                            regTintedNonDefaultFirst,
                            defaultGrass,
                            QuadDirection.EAST,
                            MaterialEntryLayout.TINT_NONE,
                            -1,
                            untintedSideSprite);
            int resolvedSideB = regTintedNonDefaultFirst.resolveMaterialIdByStableKey(grassSideKey);
            assertEquals(
                    tintedNonDefaultNorthB,
                    resolvedSideB,
                    "Untinted defaultBlockState() EAST must not overwrite tinted non-default"
                            + " variant");
            assertNotEquals(untintedDefaultEastB, resolvedSideB);
            assertEquals(
                    regUntintedDefaultFirst.computeResourcePackHash(),
                    regTintedNonDefaultFirst.computeResourcePackHash(),
                    "Tinted non-default vs untinted default pack hash must be invariant to"
                            + " registration order");
        }
    }
}
