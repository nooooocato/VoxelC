package dev.voxelc.adapter.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.BlockStateFlagBit;
import dev.voxelc.schema.world.DecoArchetype;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BambooLeaves;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.SlabType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link BlockStateDescriptorBaker} across the entire bootstrapped Minecraft {@link
 * Block#BLOCK_STATE_REGISTRY} including dynamic-shape blocks (ShulkerBox, MovingPiston,
 * Scaffolding) to guard against {@code null} {@code BlockGetter}/{@code BlockPos} NPEs.
 */
final class BlockStateDescriptorBakerTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void bakesEntireMinecraftBlockStateRegistryIncludingDynamicShapeBlocksWithoutNpe() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());
        assertTrue(
                table.size() > 1000,
                "Expected full bootstrapped BlockState registry, got " + table.size());

        int airId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
        assertTrue(table.hasFlag(airId, BlockStateFlagBit.AIR));
        assertTrue(table.hasFlag(airId, BlockStateFlagBit.LIGHT_PERMEABLE));
        assertFalse(table.hasFlag(airId, BlockStateFlagBit.FULL_OPAQUE_CUBE));
        assertFalse(table.hasFlag(airId, BlockStateFlagBit.BLOCKS_MOTION));

        int stoneId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.STONE.defaultBlockState());
        assertTrue(table.hasFlag(stoneId, BlockStateFlagBit.FULL_OPAQUE_CUBE));
        assertTrue(table.hasFlag(stoneId, BlockStateFlagBit.FLUID_SOLID_OCCLUDES));
        assertTrue(table.hasFlag(stoneId, BlockStateFlagBit.BLOCKS_MOTION));
        assertFalse(table.hasFlag(stoneId, BlockStateFlagBit.LIGHT_PERMEABLE));
        assertFalse(table.hasFlag(stoneId, BlockStateFlagBit.BLOCK_ENTITY));
        assertFalse(table.hasFlag(stoneId, BlockStateFlagBit.EMISSIVE_RENDERING));
        assertEquals(0, table.lightEmission(stoneId));

        int shulkerId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SHULKER_BOX.defaultBlockState());
        assertTrue(table.hasFlag(shulkerId, BlockStateFlagBit.STATIC_BE_PROXY));
        assertTrue(table.hasFlag(shulkerId, BlockStateFlagBit.BLOCK_ENTITY));
        assertTrue(table.requiresFrapiEmit(shulkerId));

        int magmaId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.MAGMA_BLOCK.defaultBlockState());
        assertTrue(table.hasFlag(magmaId, BlockStateFlagBit.EMISSIVE_RENDERING));
        assertEquals(3, table.lightEmission(magmaId));

        int shortGrassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SHORT_GRASS.defaultBlockState());
        assertTrue(table.hasFlag(shortGrassId, BlockStateFlagBit.LIGHT_PERMEABLE));
        assertFalse(table.hasFlag(shortGrassId, BlockStateFlagBit.BLOCKS_MOTION));
        assertFalse(table.hasFlag(shortGrassId, BlockStateFlagBit.FLUID_SOLID_OCCLUDES));

        int glowstoneId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.GLOWSTONE.defaultBlockState());
        assertEquals(15, table.lightEmission(glowstoneId));

        int grassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.GRASS_BLOCK.defaultBlockState());
        assertTrue(table.hasFlag(grassId, BlockStateFlagBit.GRASS_SIDE_OVERLAY));
        assertTrue(table.hasFlag(grassId, BlockStateFlagBit.BIOME_TINTED));

        int leavesId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.OAK_LEAVES.defaultBlockState());
        assertTrue(table.hasFlag(leavesId, BlockStateFlagBit.FOLIAGE_CANOPY));
        assertTrue(table.hasFlag(leavesId, BlockStateFlagBit.CUTOUT));
        var leavesProfile = assets.blockProfiles().resolve(Blocks.OAK_LEAVES.defaultBlockState());
        assertEquals(
                BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                leavesProfile.streamRoute(),
                "OAK_LEAVES must route to STREAM1_STATIC_MODEL");
        assertEquals(
                GeneralQuadLayout.LAYER_CUTOUT,
                leavesProfile.renderLayer(),
                "OAK_LEAVES BlockRenderProfile must resolve to LAYER_CUTOUT (canOcclude="
                        + Blocks.OAK_LEAVES.defaultBlockState().canOcclude()
                        + ")");
        assertTrue(
                Blocks.OAK_LEAVES
                        .defaultBlockState()
                        .isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                "OAK_LEAVES must have full collision cube");
        assertTrue(
                Blocks.SPRUCE_LEAVES
                        .defaultBlockState()
                        .isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
                "SPRUCE_LEAVES must have full collision cube");
        assertTrue(
                Block.shouldRenderFace(
                        Blocks.OAK_LEAVES.defaultBlockState(),
                        Blocks.OAK_LEAVES.defaultBlockState(),
                        Direction.EAST),
                "OAK_LEAVES -> OAK_LEAVES shouldRenderFace");

        int portalId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.NETHER_PORTAL.defaultBlockState());
        assertTrue(table.hasFlag(portalId, BlockStateFlagBit.PORTAL_EMISSIVE));
        assertEquals(11, table.lightEmission(portalId));

        int bambooId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.BAMBOO.defaultBlockState());
        assertTrue(
                table.hasFlag(bambooId, BlockStateFlagBit.VERTICAL_COLUMN),
                "BambooStalkBlock must be classified as VERTICAL_COLUMN (never fall through BLOCKS_MOTION gap)");
        assertTrue(table.hasFlag(bambooId, BlockStateFlagBit.CUTOUT));

        int leafyBambooId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.BAMBOO
                                .defaultBlockState()
                                .setValue(BambooStalkBlock.LEAVES, BambooLeaves.LARGE));
        assertTrue(table.hasFlag(leafyBambooId, BlockStateFlagBit.VERTICAL_COLUMN));
        assertTrue(
                table.hasFlag(leafyBambooId, BlockStateFlagBit.FOLIAGE_CANOPY),
                "Leafy BambooStalkBlock must also carry FOLIAGE_CANOPY");

        int bambooSaplingId =
                Block.BLOCK_STATE_REGISTRY.getId(Blocks.BAMBOO_SAPLING.defaultBlockState());
        assertTrue(table.hasFlag(bambooSaplingId, BlockStateFlagBit.SURFACE_FLORA));

        int vineId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.VINE.defaultBlockState());
        assertTrue(
                table.hasFlag(vineId, BlockStateFlagBit.FOLIAGE_CANOPY),
                "Hanging VineBlock curtains must contribute to FOLIAGE_CANOPY at LOD 1..2");
        assertTrue(table.hasFlag(vineId, BlockStateFlagBit.CUTOUT));

        // Track U3 FR-2 (Revised K1): NATURAL_LEAVES distinguishes persistent=false vs
        // persistent=true,
        // VERTICAL_LOG marks axis=Y logs, and VERTICAL_COLUMN is restricted to non-cube stalks.
        int naturalOakLeavesId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_LEAVES
                                .defaultBlockState()
                                .setValue(LeavesBlock.PERSISTENT, false));
        int persistentOakLeavesId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_LEAVES
                                .defaultBlockState()
                                .setValue(LeavesBlock.PERSISTENT, true));
        assertTrue(
                table.hasFlag(naturalOakLeavesId, BlockStateFlagBit.NATURAL_LEAVES),
                "Natural (persistent=false) leaves must set NATURAL_LEAVES");
        assertFalse(
                table.hasFlag(persistentOakLeavesId, BlockStateFlagBit.NATURAL_LEAVES),
                "Player-placed (persistent=true) leaves must NOT set NATURAL_LEAVES");

        int verticalOakLogId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_LOG
                                .defaultBlockState()
                                .setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y));
        int horizontalOakLogId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_LOG
                                .defaultBlockState()
                                .setValue(RotatedPillarBlock.AXIS, Direction.Axis.X));
        assertTrue(
                table.hasFlag(verticalOakLogId, BlockStateFlagBit.VERTICAL_LOG),
                "Vertical (axis=Y) log must set VERTICAL_LOG");
        assertFalse(
                table.hasFlag(verticalOakLogId, BlockStateFlagBit.VERTICAL_COLUMN),
                "Full-cube logs must NOT set non-cube VERTICAL_COLUMN");
        assertFalse(
                table.hasFlag(horizontalOakLogId, BlockStateFlagBit.VERTICAL_LOG),
                "Horizontal (axis=X) log must NOT set VERTICAL_LOG");

        int stoneBrickId =
                Block.BLOCK_STATE_REGISTRY.getId(Blocks.STONE_BRICKS.defaultBlockState());
        assertTrue(
                table.hasFlag(stoneBrickId, BlockStateFlagBit.STRUCTURE),
                "Stone bricks must carry STRUCTURE flag for 2.5x anti-baldness vote boost");

        int tallGrassUpperId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.TALL_GRASS
                                .defaultBlockState()
                                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER));
        assertTrue(
                table.hasFlag(tallGrassUpperId, BlockStateFlagBit.DOUBLE_PLANT_UPPER),
                "Upper half of DoublePlantBlock must carry DOUBLE_PLANT_UPPER for single-column dedup");
    }

    @Test
    void surfaceFloraAndVerticalColumnSugarCaneResolveNonZeroProxyMaterials() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        int shortGrassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SHORT_GRASS.defaultBlockState());
        assertTrue(table.hasFlag(shortGrassId, BlockStateFlagBit.SURFACE_FLORA));
        assertTrue(
                table.lodProxyMaterialId(shortGrassId) > 0,
                "SHORT_GRASS must resolve a non-zero proxy material ID so LOD 1 P3 flora cards emit");
        assertEquals(
                table.lodProxyMaterialId(shortGrassId),
                table.sideProxyMaterialId(shortGrassId),
                "Pure SURFACE_FLORA should reuse topMatId for sideMatId to keep MaterialTable compact");

        int tallLowerId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.TALL_GRASS
                                .defaultBlockState()
                                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER));
        int tallUpperId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.TALL_GRASS
                                .defaultBlockState()
                                .setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER));
        assertTrue(
                table.lodProxyMaterialId(tallLowerId) > 0,
                "TALL_GRASS[lower] must have non-zero matId");
        assertTrue(
                table.lodProxyMaterialId(tallUpperId) > 0,
                "TALL_GRASS[upper] must have non-zero matId");
        assertTrue(
                table.lodProxyMaterialId(tallLowerId) != table.lodProxyMaterialId(tallUpperId),
                "TALL_GRASS lower and upper halves must resolve distinct proxy material entries");

        int poppyId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.POPPY.defaultBlockState());
        assertTrue(
                table.lodProxyMaterialId(poppyId) > 0,
                "POPPY must resolve a non-zero proxy material ID");

        int wheatAge0Id =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 0));
        int wheatAge7Id =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 7));
        assertTrue(
                table.lodProxyMaterialId(wheatAge0Id) > 0
                        && table.lodProxyMaterialId(wheatAge7Id) > 0,
                "WHEAT stages must resolve non-zero proxy material IDs");
        assertTrue(
                table.lodProxyMaterialId(wheatAge0Id) != table.lodProxyMaterialId(wheatAge7Id),
                "Mature WHEAT[age=7] must resolve its own proxy material distinct from seedling age=0");

        int sugarCaneId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SUGAR_CANE.defaultBlockState());
        assertTrue(
                table.hasFlag(sugarCaneId, BlockStateFlagBit.VERTICAL_COLUMN),
                "SUGAR_CANE must be classified as VERTICAL_COLUMN");
        assertFalse(
                table.hasFlag(sugarCaneId, BlockStateFlagBit.SURFACE_FLORA),
                "VERTICAL_COLUMN SUGAR_CANE must not fall into the SURFACE_FLORA catch-all");
        assertTrue(
                table.lodProxyMaterialId(sugarCaneId) > 0,
                "SUGAR_CANE must resolve a non-zero proxy material ID so LOD 1/2 P2 cards never emit missingno");
    }

    @Test
    void bakes64BitFlagsSixCardinalFaceMatsModelMask4x4x4AndClearsOnReload() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        assets.reload(null, null);
        BlockStateDescriptorTable table = assets.blockStateDescriptors();

        int airId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
        int stoneId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.STONE.defaultBlockState());
        int grassId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.GRASS_BLOCK.defaultBlockState());
        int bottomSlabId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_SLAB
                                .defaultBlockState()
                                .setValue(SlabBlock.TYPE, SlabType.BOTTOM));
        int topSlabId =
                Block.BLOCK_STATE_REGISTRY.getId(
                        Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP));
        int snowLayerId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.SNOW.defaultBlockState());
        int lanternId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.LANTERN.defaultBlockState());
        int farmlandId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.FARMLAND.defaultBlockState());
        int doorId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.OAK_DOOR.defaultBlockState());
        int oakLeavesId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.OAK_LEAVES.defaultBlockState());

        // 64-bit U3.1 flags
        assertTrue(table.hasFlag(lanternId, BlockStateFlagBit.EMISSIVE_FIXTURE));
        assertFalse(table.hasFlag(stoneId, BlockStateFlagBit.EMISSIVE_FIXTURE));
        assertTrue(table.hasFlag(stoneId, BlockStateFlagBit.THIN_SHELL_CANDIDATE));
        assertTrue(table.hasFlag(doorId, BlockStateFlagBit.THIN_SHELL_CANDIDATE));
        assertFalse(table.hasFlag(oakLeavesId, BlockStateFlagBit.THIN_SHELL_CANDIDATE));
        assertTrue(table.hasFlag(farmlandId, BlockStateFlagBit.SOIL_SUPPORT));

        // 6-cardinal faceMat6 & faceTintMask6
        for (int d = 0; d < 6; d++) {
            assertTrue(table.faceMat(grassId, d) > 0, "Grass faceMat[" + d + "] must be non-zero");
        }
        assertTrue(
                table.isFaceTinted(grassId, QuadDirection.UP),
                "Grass UP face must be tinted in faceTintMask6");
        assertFalse(
                table.isFaceTinted(grassId, QuadDirection.DOWN),
                "Grass DOWN face must NOT be tinted in faceTintMask6");

        // 4x4x4 modelMask4x4x4 occupancy
        assertEquals(0L, table.modelMask4x4x4(airId));
        assertEquals(-1L, table.modelMask4x4x4(stoneId));
        assertEquals(0x0000_0000_FFFF_FFFFL, table.modelMask4x4x4(bottomSlabId));
        assertEquals(0xFFFF_FFFF_0000_0000L, table.modelMask4x4x4(topSlabId));
        assertEquals(0x0000_0000_0000_FFFFL, table.modelMask4x4x4(snowLayerId));
        assertTrue(table.modelMask4x4x4(lanternId) != 0L && table.modelMask4x4x4(lanternId) != -1L);

        // F3+T reload clears cached profiles & rebakes BlockStateDescriptorTable + modelMask4x4x4
        long genBefore = assets.reloadGeneration();
        assets.reload(null, null);
        assertEquals(genBefore + 1L, assets.reloadGeneration());
        assertEquals(
                0x0000_0000_FFFF_FFFFL,
                assets.blockStateDescriptors().modelMask4x4x4(bottomSlabId));
    }

    @Test
    void snowyGrassBlockClearsGrassSideOverlayAndLeavesHorizontalSidesUntinted() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable withMaterials =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());
        BlockStateDescriptorTable withoutMaterials =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        null, null, assets.activeStream1LodConfig(), assets.blockStateLookups());

        BlockState dryGrass =
                Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, false);
        BlockState snowyGrass =
                Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        int dryId = Block.BLOCK_STATE_REGISTRY.getId(dryGrass);
        int snowyId = Block.BLOCK_STATE_REGISTRY.getId(snowyGrass);
        int upMask = 1 << QuadDirection.UP.dir();

        for (BlockStateDescriptorTable table :
                new BlockStateDescriptorTable[] {withMaterials, withoutMaterials}) {
            assertTrue(table.hasFlag(dryId, BlockStateFlagBit.BIOME_TINTED));
            assertTrue(
                    table.hasFlag(dryId, BlockStateFlagBit.GRASS_SIDE_OVERLAY),
                    "grass_block[snowy=false] must keep GRASS_SIDE_OVERLAY");
            assertTrue(
                    table.isFaceTinted(dryId, QuadDirection.UP),
                    "grass_block[snowy=false] UP face must remain tinted");
            assertFalse(
                    table.isFaceTinted(dryId, QuadDirection.DOWN),
                    "grass_block[snowy=false] DOWN face must remain untinted");

            assertTrue(
                    table.hasFlag(snowyId, BlockStateFlagBit.BIOME_TINTED),
                    "grass_block[snowy=true] must keep BIOME_TINTED for top grass face");
            assertFalse(
                    table.hasFlag(snowyId, BlockStateFlagBit.GRASS_SIDE_OVERLAY),
                    "grass_block[snowy=true] must NOT set GRASS_SIDE_OVERLAY (white snowy sides must stay untinted)");
            assertEquals(
                    upMask,
                    table.faceTintMask6(snowyId),
                    "grass_block[snowy=true] must only tint UP in faceTintMask6");
            assertTrue(table.isFaceTinted(snowyId, QuadDirection.UP));
            assertFalse(table.isFaceTinted(snowyId, QuadDirection.EAST));
            assertFalse(table.isFaceTinted(snowyId, QuadDirection.WEST));
            assertFalse(table.isFaceTinted(snowyId, QuadDirection.NORTH));
            assertFalse(table.isFaceTinted(snowyId, QuadDirection.SOUTH));
            assertFalse(table.isFaceTinted(snowyId, QuadDirection.DOWN));
            assertEquals(
                    0,
                    table.overlayMaterialId(snowyId),
                    "grass_block[snowy=true] must not attach a green grass side overlay material");
        }
    }

    @Test
    void iceAndTranslucentGlassClassifyAsTranslucentAndNeverVolumetricPerforatedSolid() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        var profiles = assets.blockProfiles();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        BlockState ice = Blocks.ICE.defaultBlockState();
        BlockState frostedIce = Blocks.FROSTED_ICE.defaultBlockState();
        BlockState packedIce = Blocks.PACKED_ICE.defaultBlockState();
        BlockState blueIce = Blocks.BLUE_ICE.defaultBlockState();
        BlockState slime = Blocks.SLIME_BLOCK.defaultBlockState();
        BlockState honey = Blocks.HONEY_BLOCK.defaultBlockState();
        BlockState stainedGlass =
                BuiltInRegistries.BLOCK
                        .getValue(Identifier.withDefaultNamespace("blue_stained_glass"))
                        .defaultBlockState();
        BlockState stainedPane =
                BuiltInRegistries.BLOCK
                        .getValue(Identifier.withDefaultNamespace("blue_stained_glass_pane"))
                        .defaultBlockState();
        BlockState tintedGlass = Blocks.TINTED_GLASS.defaultBlockState();
        BlockState portal = Blocks.NETHER_PORTAL.defaultBlockState();
        BlockState clearGlass = Blocks.GLASS.defaultBlockState();
        BlockState clearPane = Blocks.GLASS_PANE.defaultBlockState();
        BlockState copperGrate =
                BuiltInRegistries.BLOCK
                        .getValue(Identifier.withDefaultNamespace("copper_grate"))
                        .defaultBlockState();
        BlockState oakLeaves = Blocks.OAK_LEAVES.defaultBlockState();

        for (BlockState translucent :
                new BlockState[] {
                    ice, frostedIce, slime, honey, stainedGlass, stainedPane, tintedGlass, portal
                }) {
            BlockRenderProfile p = profiles.resolve(translucent);
            assertEquals(
                    BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                    p.streamRoute(),
                    translucent + " must route to STREAM1_STATIC_MODEL");
            assertEquals(
                    GeneralQuadLayout.LAYER_TRANSLUCENT,
                    p.renderLayer(),
                    translucent + " must classify as LAYER_TRANSLUCENT");
        }

        for (BlockState solidIce : new BlockState[] {packedIce, blueIce}) {
            BlockRenderProfile p = profiles.resolve(solidIce);
            assertEquals(
                    BlockRenderProfile.StreamRoute.STREAM0_SOLID,
                    p.streamRoute(),
                    solidIce + " must remain STREAM0_SOLID");
            assertEquals(
                    GeneralQuadLayout.LAYER_OPAQUE,
                    p.renderLayer(),
                    solidIce + " must remain LAYER_OPAQUE");
        }

        for (BlockState cutout : new BlockState[] {clearGlass, clearPane, copperGrate, oakLeaves}) {
            BlockRenderProfile p = profiles.resolve(cutout);
            assertEquals(
                    BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL,
                    p.streamRoute(),
                    cutout + " must remain STREAM1_STATIC_MODEL");
            assertEquals(
                    GeneralQuadLayout.LAYER_CUTOUT,
                    p.renderLayer(),
                    cutout + " must remain LAYER_CUTOUT");
        }

        int iceId = Block.BLOCK_STATE_REGISTRY.getId(ice);
        int frostedIceId = Block.BLOCK_STATE_REGISTRY.getId(frostedIce);
        int clearGlassId = Block.BLOCK_STATE_REGISTRY.getId(clearGlass);
        int stainedGlassId = Block.BLOCK_STATE_REGISTRY.getId(stainedGlass);
        int slimeId = Block.BLOCK_STATE_REGISTRY.getId(slime);
        int honeyId = Block.BLOCK_STATE_REGISTRY.getId(honey);
        int packedIceId = Block.BLOCK_STATE_REGISTRY.getId(packedIce);
        int copperGrateId = Block.BLOCK_STATE_REGISTRY.getId(copperGrate);
        int leavesId = Block.BLOCK_STATE_REGISTRY.getId(oakLeaves);

        // Ice unifies cleanly into Stream 0 across LOD 1..4 (eliminating mixed ice/packed_ice/water
        // P0 seams)
        // while retaining LAYER_TRANSLUCENT and FM-1a CUBE_GLASS inner-wall culling at L0.
        assertFalse(
                table.hasFlag(iceId, BlockStateFlagBit.GLASS_SHELL),
                "ICE must NOT carry GLASS_SHELL (unifies into Stream 0 across LOD 1..4)");
        assertFalse(
                table.hasFlag(frostedIceId, BlockStateFlagBit.GLASS_SHELL),
                "FROSTED_ICE must NOT carry GLASS_SHELL");
        assertTrue(
                table.hasFlag(iceId, BlockStateFlagBit.TRANSLUCENT), "ICE must keep TRANSLUCENT");
        assertTrue(
                table.hasFlag(iceId, BlockStateFlagBit.BLOCKS_MOTION),
                "ICE must keep BLOCKS_MOTION");
        assertTrue(
                table.opaqueRatio(iceId) >= 0.45f,
                "ICE opaqueRatio must be >= 0.45f so MacroCellAggregator routes it to Stream 0");
        assertTrue(
                BlockStateDescriptorBaker.isStrictFullCubeGlass(ice),
                "ICE must keep FM-1a isStrictFullCubeGlass for L0 CUBE_GLASS inner-wall culling");
        assertFalse(
                table.hasFlag(iceId, BlockStateFlagBit.PERFORATED_SOLID),
                "ICE must NOT carry PERFORATED_SOLID");
        assertFalse(
                table.hasFlag(iceId, BlockStateFlagBit.VOLUMETRIC_HIGH_FILL_CUTOUT),
                "ICE must NOT carry VOLUMETRIC_HIGH_FILL_CUTOUT");
        assertFalse(
                BlockStateDescriptorBaker.isVolumetricHighFillCutout(
                        ice, profiles.resolve(ice), table.flags(iceId), 1.0f),
                "ICE must never be classified as VOLUMETRIC_HIGH_FILL_CUTOUT");

        assertTrue(
                table.hasFlag(clearGlassId, BlockStateFlagBit.GLASS_SHELL),
                "GLASS must carry GLASS_SHELL");
        assertTrue(
                table.hasFlag(stainedGlassId, BlockStateFlagBit.GLASS_SHELL),
                "STAINED_GLASS must carry GLASS_SHELL");
        assertTrue(
                table.hasFlag(slimeId, BlockStateFlagBit.GLASS_SHELL),
                "SLIME_BLOCK must carry GLASS_SHELL");
        assertTrue(
                table.hasFlag(honeyId, BlockStateFlagBit.GLASS_SHELL),
                "HONEY_BLOCK must carry GLASS_SHELL");
        assertFalse(
                table.hasFlag(clearGlassId, BlockStateFlagBit.PERFORATED_SOLID),
                "GLASS must NOT carry PERFORATED_SOLID");
        assertFalse(
                BlockStateDescriptorBaker.isVolumetricHighFillCutout(
                        clearGlass, profiles.resolve(clearGlass), table.flags(clearGlassId), 1.0f),
                "Clear GLASS (CUTOUT + full cube) must never be classified as VOLUMETRIC_HIGH_FILL_CUTOUT");

        assertTrue(table.hasFlag(packedIceId, BlockStateFlagBit.FULL_OPAQUE_CUBE));
        assertFalse(table.hasFlag(packedIceId, BlockStateFlagBit.GLASS_SHELL));
        assertFalse(table.hasFlag(packedIceId, BlockStateFlagBit.PERFORATED_SOLID));

        assertTrue(
                table.hasFlag(copperGrateId, BlockStateFlagBit.PERFORATED_SOLID),
                "COPPER_GRATE must keep PERFORATED_SOLID");
        assertTrue(
                table.hasFlag(copperGrateId, BlockStateFlagBit.STRUCTURAL_LATTICE),
                "COPPER_GRATE must keep STRUCTURAL_LATTICE");
        assertTrue(
                table.hasFlag(leavesId, BlockStateFlagBit.PERFORATED_SOLID),
                "OAK_LEAVES must keep PERFORATED_SOLID");
        assertTrue(
                BlockStateDescriptorBaker.isVolumetricHighFillCutout(
                        oakLeaves, profiles.resolve(oakLeaves), table.flags(leavesId), 0.70f),
                "OAK_LEAVES must remain VOLUMETRIC_HIGH_FILL_CUTOUT");
    }

    @Test
    void resolveFallbackArgbPreservesRealSpriteAlphaForTranslucentSolidsLikeIce() {
        long iceFlags =
                BlockStateFlagBit.TRANSLUCENT.mask()
                        | BlockStateFlagBit.BLOCKS_MOTION.mask()
                        | BlockStateFlagBit.LIGHT_PERMEABLE.mask();
        int sampledIceSprite = 0xBE92B8FE; // vanilla ice.png alpha=190 (0xBE), RGB=(146,184,254)
        assertEquals(
                sampledIceSprite,
                BlockStateDescriptorBaker.resolveFallbackArgb(
                        Blocks.ICE, iceFlags, sampledIceSprite),
                "Stream-0 translucent solid (ICE) must preserve real sprite alpha 0xBE for L0/L1 optical matching");

        int headlessIceFallback =
                BlockStateDescriptorBaker.resolveFallbackArgb(Blocks.ICE, iceFlags, 0);
        assertEquals(
                0xBE,
                (headlessIceFallback >>> 24) & 0xFF,
                "Headless ICE fallback without sprite must default to vanilla 0xBE translucency");

        long glassFlags =
                BlockStateFlagBit.TRANSLUCENT.mask() | BlockStateFlagBit.GLASS_SHELL.mask();
        assertEquals(
                0x55FFFFFF,
                BlockStateDescriptorBaker.resolveFallbackArgb(Blocks.GLASS, glassFlags, 0x30FFFFFF),
                "GLASS_SHELL must continue using 0x55 alpha");

        long stoneFlags =
                BlockStateFlagBit.FULL_OPAQUE_CUBE.mask() | BlockStateFlagBit.BLOCKS_MOTION.mask();
        assertEquals(
                0xFF7F7F7F,
                BlockStateDescriptorBaker.resolveFallbackArgb(Blocks.STONE, stoneFlags, 0x807F7F7F),
                "Opaque blocks must continue forcing 0xFF alpha");
    }

    @Test
    void powderSnowClassifiesAsFullOpaqueCubeAndNeverSurfaceFloraOrTallRibbon() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable table =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        assets.activeStream1LodConfig(),
                        assets.blockStateLookups());

        int powderSnowId = Block.BLOCK_STATE_REGISTRY.getId(Blocks.POWDER_SNOW.defaultBlockState());
        assertTrue(
                table.hasFlag(powderSnowId, BlockStateFlagBit.FULL_OPAQUE_CUBE),
                "POWDER_SNOW is a full 1x1x1 opaque snow cube and must set FULL_OPAQUE_CUBE");
        assertTrue(
                table.hasFlag(powderSnowId, BlockStateFlagBit.FLUID_SOLID_OCCLUDES),
                "POWDER_SNOW must set FLUID_SOLID_OCCLUDES");
        assertTrue(
                table.hasFlag(powderSnowId, BlockStateFlagBit.SOIL_SUPPORT),
                "POWDER_SNOW must set SOIL_SUPPORT");
        assertFalse(
                table.hasFlag(powderSnowId, BlockStateFlagBit.SURFACE_FLORA),
                "POWDER_SNOW must NEVER fall into the SURFACE_FLORA catch-all (causes white snow X-sheets)");
        assertFalse(
                table.hasFlag(powderSnowId, BlockStateFlagBit.CUTOUT),
                "POWDER_SNOW must NEVER carry CUTOUT");
        assertEquals(
                DecoArchetype.NONE,
                DecoArchetype.fromFlags(table.flags(powderSnowId)),
                "POWDER_SNOW must classify as DecoArchetype.NONE, never TALL_RIBBON");
        assertEquals(
                1.0f,
                table.opaqueRatio(powderSnowId),
                1e-4f,
                "POWDER_SNOW must have opaqueRatio == 1.0f");
        assertEquals(
                -1L,
                table.modelMask4x4x4(powderSnowId),
                "POWDER_SNOW must have full 4x4x4 model mask (-1L) to avoid snowy-slope strata breaks");
        assertEquals(
                0,
                table.faceTintMask6(powderSnowId),
                "POWDER_SNOW must remain untinted across all 6 faces");
        for (int d = 0; d < 6; d++) {
            assertTrue(
                    table.faceMat(powderSnowId, d) > 0,
                    "POWDER_SNOW faceMat[" + d + "] must resolve to non-zero powder_snow sprite");
        }
    }
}
