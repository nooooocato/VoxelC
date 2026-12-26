package dev.voxelc.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.schema.layout.PackedNodeKey;
import dev.voxelc.schema.layout.ResidencyTier;
import dev.voxelc.schema.layout.SectionMetaLayout;
import dev.voxelc.schema.world.BlockStateFlagBit;
import org.junit.jupiter.api.Test;

/**
 * L0 contract tests freezing Track {@code L-0} {@code C-0} schema invariants for Wave 1 tracks
 * ({@code T-1}, {@code L-1a}, {@code L-1b}, {@code L-2}, {@code L-3}) with zero runtime behavior
 * change.
 */
final class C0SchemaContractTest {

    @Test
    void packedNodeKeyResidencyTierBitsRoundTripAndPreserveL0LiveIdentity() {
        assertEquals(0, ResidencyTier.L0_LIVE.bits());
        assertEquals(1, ResidencyTier.L1_1M.bits());
        assertEquals(2, ResidencyTier.L1_2M.bits());
        assertEquals(3, ResidencyTier.SUPER.bits());
        assertEquals(55, PackedNodeKey.TIER_BIT_OFFSET);
        assertEquals(0x3L, PackedNodeKey.TIER_MASK);
        assertEquals(0x3L << 55, PackedNodeKey.TIER_BITS);
        assertEquals(~(0x3L << 55), PackedNodeKey.SPATIAL_KEY_MASK);

        long[] sampleKeys = {
            PackedNodeKey.pack(0, 0, 0, 0),
            PackedNodeKey.pack(
                    0, PackedNodeKey.MIN_NXZ, PackedNodeKey.MAX_NXZ, PackedNodeKey.MIN_NY),
            PackedNodeKey.pack(
                    4, PackedNodeKey.MAX_NXZ, PackedNodeKey.MIN_NXZ, PackedNodeKey.MAX_NY),
            PackedNodeKey.fromSection(2, -137, -19, 421)
        };

        for (long base : sampleKeys) {
            // Backward identity: untiered PackedNodeKey has tier == L0_LIVE (0).
            assertEquals(PackedNodeKey.TIER_L0_LIVE, PackedNodeKey.tier(base));
            assertEquals(ResidencyTier.L0_LIVE, PackedNodeKey.residencyTier(base));
            assertEquals(base, PackedNodeKey.withTier(base, ResidencyTier.L0_LIVE));
            assertEquals(base, PackedNodeKey.withTier(base, PackedNodeKey.TIER_L0_LIVE));
            assertEquals(base, PackedNodeKey.stripTier(base));

            int expectedShift = PackedNodeKey.nodeShift(base);
            int expectedNx = PackedNodeKey.nx(base);
            int expectedNz = PackedNodeKey.nz(base);
            int expectedNy = PackedNodeKey.ny(base);

            for (ResidencyTier tier : ResidencyTier.values()) {
                long tiered = PackedNodeKey.withTier(base, tier);
                assertEquals(tier.bits(), PackedNodeKey.tier(tiered));
                assertEquals(tier, PackedNodeKey.residencyTier(tiered));
                assertEquals(base, PackedNodeKey.stripTier(tiered));
                assertEquals(expectedShift, PackedNodeKey.nodeShift(tiered));
                assertEquals(expectedNx, PackedNodeKey.nx(tiered));
                assertEquals(expectedNz, PackedNodeKey.nz(tiered));
                assertEquals(expectedNy, PackedNodeKey.ny(tiered));
            }
        }

        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.withTier(0L, -1));
        assertThrows(IllegalArgumentException.class, () -> PackedNodeKey.withTier(0L, 4));
        assertThrows(IllegalArgumentException.class, () -> ResidencyTier.fromBits(-1));
        assertThrows(IllegalArgumentException.class, () -> ResidencyTier.fromBits(4));
    }

    @Test
    void sectionMetaAnisoScaleConstantsReserveBits13To8WithoutAlteringLivePacking() {
        assertEquals(8, SectionMetaLayout.ANISO_SCALE_XZ_SHIFT_OFFSET);
        assertEquals(0x7, SectionMetaLayout.ANISO_SCALE_XZ_SHIFT_MASK);
        assertEquals(11, SectionMetaLayout.ANISO_SCALE_Y_SHIFT_OFFSET);
        assertEquals(0x7, SectionMetaLayout.ANISO_SCALE_Y_SHIFT_MASK);
        assertEquals(0x3F << 8, SectionMetaLayout.ANISO_SCALE_BITS_MASK);

        int lowerActiveBits =
                SectionMetaLayout.LOD_MASK
                        | SectionMetaLayout.FLAG_ACTIVE
                        | SectionMetaLayout.FLAG_HAS_TRANSLUCENT
                        | SectionMetaLayout.FLAG_HAS_STREAM1_BOUNDS
                        | SectionMetaLayout.FLAG_UNIFORM_LIGHT
                        | SectionMetaLayout.FLAG_CONTINUATION_SLICE;
        assertEquals(0xFF, lowerActiveBits);
        assertEquals(
                0,
                lowerActiveBits & SectionMetaLayout.ANISO_SCALE_BITS_MASK,
                "Reserved [13:8] scale bits must not collide with active [7:0] lodAndFlags");

        // Runtime NODE_SHIFT [10:8] and FLAG_FINE_1M_CELLS (bit 11) remain 100% unchanged in
        // L-0..L-2.
        assertEquals(8, SectionMetaLayout.NODE_SHIFT_BIT_OFFSET);
        assertEquals(1 << 11, SectionMetaLayout.FLAG_FINE_1M_CELLS);
        int liveFine1m =
                SectionMetaLayout.packLodAndFlags(1, true, false, false, false, false, 0, true);
        assertTrue(SectionMetaLayout.isFine1mCells(liveFine1m));
        assertEquals(0, SectionMetaLayout.unpackNodeShift(liveFine1m));
        assertEquals(0, liveFine1m >>> 12, "Bits [31:12] must remain clear during L-0..L-2");

        int liveSuper =
                SectionMetaLayout.packLodAndFlags(4, true, false, false, false, false, 4, false);
        assertFalse(SectionMetaLayout.isFine1mCells(liveSuper));
        assertEquals(4, SectionMetaLayout.unpackNodeShift(liveSuper));
        assertEquals(0, liveSuper >>> 11);
    }

    @Test
    void blockStateFlagBitOrdinalsStayBelow36LeavingUpper28BitsReservedForDecoArchetype() {
        assertEquals(36, BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_SHIFT);
        assertEquals(0xFFFF_FFF0_0000_0000L, BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK);
        assertEquals(36, BlockStateFlagBit.MAX_ORDINAL_EXCLUSIVE);
        assertEquals(~((1L << 36) - 1L), BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK);

        for (BlockStateFlagBit bit : BlockStateFlagBit.values()) {
            assertTrue(
                    bit.ordinal() < BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_SHIFT,
                    "BlockStateFlagBit."
                            + bit.name()
                            + " ordinal "
                            + bit.ordinal()
                            + " encroaches on reserved flags64[63:36]");
            assertEquals(
                    0L,
                    bit.mask() & BlockStateFlagBit.DECO_ARCHETYPE_RESERVED_MASK,
                    "BlockStateFlagBit." + bit.name() + " mask collides with flags64[63:36]");
        }
    }
}
