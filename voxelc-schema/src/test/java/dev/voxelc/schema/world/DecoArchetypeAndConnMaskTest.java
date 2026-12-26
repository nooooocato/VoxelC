package dev.voxelc.schema.world;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * L0 contract tests for {@link DecoArchetype} packing inside {@code flags64[63:36]} and {@link
 * BlockStateDescriptorTable} baked horizontal {@code connMask} lookup (Track {@code L-2} {@code
 * FR-2}).
 */
final class DecoArchetypeAndConnMaskTest {

    @Test
    void packsAndUnpacksAllSixDecoArchetypesInReservedUpperBitsWithoutCollidingWithFlagBits() {
        assertEquals(
                6,
                DecoArchetype.values().length,
                "Exactly 6 DecoArchetype classifications required");
        long lowerAll = (1L << BlockStateFlagBit.MAX_ORDINAL_EXCLUSIVE) - 1L;
        for (DecoArchetype archetype : DecoArchetype.values()) {
            long packed = DecoArchetype.packIntoFlags(lowerAll, archetype);
            assertEquals(
                    lowerAll,
                    packed & ~BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK,
                    "Packing DecoArchetype must preserve all BlockStateFlagBit ordinals [0..35]");
            assertEquals(archetype, DecoArchetype.fromFlags(packed));

            long redstonePacked = DecoArchetype.packLinearRedstone(packed, true);
            assertEquals(archetype, DecoArchetype.fromFlags(redstonePacked));
            assertTrue(DecoArchetype.isLinearRedstone(redstonePacked));
            assertEquals(
                    lowerAll, redstonePacked & ~BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK);
        }
    }

    @Test
    void extractsHorizontalConnMaskForFencesWallsRedstoneAndRails() {
        assertEquals(
                0b0101,
                DecoArchetype.extractHorizontalConnMask("north", "true")
                        | DecoArchetype.extractHorizontalConnMask("east", "true"));
        assertEquals(
                0b1010,
                DecoArchetype.extractHorizontalConnMask("south", "low")
                        | DecoArchetype.extractHorizontalConnMask("west", "tall"));
        assertEquals(
                0b1111,
                DecoArchetype.extractHorizontalConnMask("north", "side")
                        | DecoArchetype.extractHorizontalConnMask("south", "up")
                        | DecoArchetype.extractHorizontalConnMask("east", "side")
                        | DecoArchetype.extractHorizontalConnMask("west", "up"));
        assertEquals(0, DecoArchetype.extractHorizontalConnMask("north", "none"));
        assertEquals(0, DecoArchetype.extractHorizontalConnMask("north", "false"));
        assertEquals(0b0011, DecoArchetype.extractHorizontalConnMask("shape", "north_south"));
        assertEquals(0b1100, DecoArchetype.extractHorizontalConnMask("shape", "east_west"));
        assertEquals(0b0110, DecoArchetype.extractHorizontalConnMask("shape", "south_east"));
        assertEquals(0, DecoArchetype.extractHorizontalConnMask("shape", "straight"));
    }

    @Test
    void descriptorTableTracksBakedConnectionMaskSeparatelyFromUnsetDefault() {
        BlockStateDescriptorTable.Builder b = new BlockStateDescriptorTable.Builder(4);
        long fenceFlags =
                DecoArchetype.packIntoFlags(
                        BlockStateFlagBit.WOODEN_FENCE.mask(), DecoArchetype.CONNECTED_PROP);
        b.set(1, fenceFlags, 0, 0, 0.5f, 10, 0, 0xFFA2824E, 0f, 0f);
        b.setConnectionMask(1, 0b0100); // east=true only
        b.set(2, BlockStateFlagBit.WOODEN_FENCE.mask(), 0, 0, 0.5f, 10, 0, 0xFFA2824E, 0f, 0f);
        // State 3: explicitly isolated fence (connMask == 0 baked)
        b.set(3, fenceFlags, 0, 0, 0.5f, 10, 0, 0xFFA2824E, 0f, 0f);
        b.setConnectionMask(3, 0);

        BlockStateDescriptorTable table = b.build();
        assertTrue(table.hasBakedConnectionMask(1));
        assertEquals(0b0100, table.connectionMask(1));
        assertEquals(DecoArchetype.CONNECTED_PROP, table.decoArchetype(1));
        assertFalse(table.hasBakedConnectionMask(2));
        assertEquals(0, table.connectionMask(2));
        assertTrue(table.hasBakedConnectionMask(3));
        assertEquals(0, table.connectionMask(3));
    }
}
