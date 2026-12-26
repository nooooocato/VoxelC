package dev.voxelc.adapter.baker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.adapter.world.BlockStateDescriptorBaker;
import dev.voxelc.adapter.world.DecoArchetypeClassifier;
import dev.voxelc.adapter.world.ResourcePackAssetContext;
import dev.voxelc.lod.BakeDictionaryCodec;
import dev.voxelc.lod.Stream1LodConfig;
import dev.voxelc.schema.world.BlockStateDescriptorTable;
import dev.voxelc.schema.world.DecoArchetype;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.RailBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RailShape;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.block.state.properties.WallSide;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * L0 tests verifying online ({@link BlockStateDescriptorBaker}) vs offline ({@link
 * BakeDictionaryExporter} -> {@link BakeDictionaryCodec} v3) parity for {@link DecoArchetype}
 * packing and wall/fence/redstone/rail {@code connMask} extraction.
 */
final class DecoArchetypeAndConnMaskParityTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void classifiesAllSixDecoArchetypesAndMatchesOnlineOfflineConnMaskParity() {
        ResourcePackAssetContext assets = ResourcePackAssetContext.createDefault();
        BlockStateDescriptorTable onlineTable =
                BlockStateDescriptorBaker.bakeFromRegistry(
                        assets.blockMaterials(),
                        null,
                        Stream1LodConfig.DEFAULTS,
                        assets.blockStateLookups());

        Block whiteCarpet =
                BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace("white_carpet"));
        assertArchetype(onlineTable, Blocks.WHEAT.defaultBlockState(), DecoArchetype.SURFACE_COVER);
        assertArchetype(onlineTable, whiteCarpet.defaultBlockState(), DecoArchetype.SURFACE_COVER);
        assertArchetype(onlineTable, Blocks.SNOW.defaultBlockState(), DecoArchetype.SURFACE_COVER);
        assertArchetype(
                onlineTable, Blocks.MOSS_CARPET.defaultBlockState(), DecoArchetype.SURFACE_COVER);
        assertArchetype(
                onlineTable, Blocks.MOSS_BLOCK.defaultBlockState(), DecoArchetype.SURFACE_COVER);

        BlockState railEw =
                Blocks.RAIL.defaultBlockState().setValue(RailBlock.SHAPE, RailShape.EAST_WEST);
        BlockState redstoneSw =
                Blocks.REDSTONE_WIRE
                        .defaultBlockState()
                        .setValue(RedstoneWireBlock.EAST, RedstoneSide.SIDE)
                        .setValue(RedstoneWireBlock.WEST, RedstoneSide.UP);
        BlockState fenceNs =
                Blocks.OAK_FENCE
                        .defaultBlockState()
                        .setValue(FenceBlock.NORTH, Boolean.TRUE)
                        .setValue(FenceBlock.SOUTH, Boolean.TRUE);
        BlockState wallNe =
                Blocks.COBBLESTONE_WALL
                        .defaultBlockState()
                        .setValue(WallBlock.NORTH, WallSide.LOW)
                        .setValue(WallBlock.EAST, WallSide.TALL);

        assertArchetype(onlineTable, railEw, DecoArchetype.LINEAR_INFRASTRUCTURE);
        assertFalse(
                DecoArchetype.isLinearRedstone(
                        onlineTable.flags(Block.BLOCK_STATE_REGISTRY.getId(railEw))));
        assertArchetype(onlineTable, redstoneSw, DecoArchetype.LINEAR_INFRASTRUCTURE);
        assertTrue(
                DecoArchetype.isLinearRedstone(
                        onlineTable.flags(Block.BLOCK_STATE_REGISTRY.getId(redstoneSw))));
        assertArchetype(onlineTable, fenceNs, DecoArchetype.CONNECTED_PROP);
        assertArchetype(onlineTable, wallNe, DecoArchetype.CONNECTED_PROP);
        assertArchetype(
                onlineTable, Blocks.STONE_BUTTON.defaultBlockState(), DecoArchetype.MICRO_ABSORB);
        assertArchetype(onlineTable, Blocks.BEACON.defaultBlockState(), DecoArchetype.MICRO_ABSORB);

        assertEquals(0b1100, DecoArchetypeClassifier.extractHorizontalConnMask(railEw));
        assertEquals(0b1100, DecoArchetypeClassifier.extractHorizontalConnMask(redstoneSw));
        assertEquals(0b0011, DecoArchetypeClassifier.extractHorizontalConnMask(fenceNs));
        assertEquals(0b0101, DecoArchetypeClassifier.extractHorizontalConnMask(wallNe));

        byte[] dictBytes =
                BakeDictionaryCodec.encode(
                        BakeDictionaryExporter.buildFromLiveRegistries(
                                null, onlineTable, assets.blockMaterials(), 0x1234L, 0x5678L));
        BakeDictionaryCodec.BakedDictionary offlineDict =
                BakeDictionaryCodec.decode(dictBytes, 0x1234L);
        BlockStateDescriptorTable offlineTable = offlineDict.toDescriptorTable();

        int offFenceId =
                offlineDict.resolveStateId(
                        "minecraft:oak_fence",
                        Map.of(
                                "east",
                                "false",
                                "north",
                                "true",
                                "south",
                                "true",
                                "waterlogged",
                                "false",
                                "west",
                                "false"));
        int offWallId =
                offlineDict.resolveStateId(
                        "minecraft:cobblestone_wall",
                        Map.of(
                                "east",
                                "tall",
                                "north",
                                "low",
                                "south",
                                "none",
                                "up",
                                "true",
                                "waterlogged",
                                "false",
                                "west",
                                "none"));
        int offRedstoneId =
                offlineDict.resolveStateId(
                        "minecraft:redstone_wire",
                        Map.of(
                                "east", "side", "north", "none", "power", "0", "south", "none",
                                "west", "up"));

        assertTrue(offFenceId > 0 && offWallId > 0 && offRedstoneId > 0);
        assertEquals(0b0011, offlineTable.connectionMask(offFenceId));
        assertEquals(0b0101, offlineTable.connectionMask(offWallId));
        assertEquals(0b1100, offlineTable.connectionMask(offRedstoneId));
        assertEquals(DecoArchetype.CONNECTED_PROP, offlineTable.decoArchetype(offFenceId));
        assertEquals(DecoArchetype.CONNECTED_PROP, offlineTable.decoArchetype(offWallId));
        assertEquals(
                DecoArchetype.LINEAR_INFRASTRUCTURE, offlineTable.decoArchetype(offRedstoneId));
    }

    private static void assertArchetype(
            BlockStateDescriptorTable table, BlockState bs, DecoArchetype expected) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(bs);
        assertEquals(expected, table.decoArchetype(id), "Unexpected DecoArchetype for " + bs);
    }
}
