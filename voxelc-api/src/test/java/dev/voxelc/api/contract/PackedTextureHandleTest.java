package dev.voxelc.api.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link PackedTextureHandle} private-constructor encapsulation, bit-layout bounds,
 * wire-bit validation, and {@link PackedTextureHandle#requireColorHandle()} sentinel rejection.
 */
final class PackedTextureHandleTest {

    @Test
    void constructorIsPrivateToPreventRawIntAliasing() {
        Constructor<?>[] ctors = PackedTextureHandle.class.getDeclaredConstructors();
        assertEquals(1, ctors.length);
        assertTrue(
                Modifier.isPrivate(ctors[0].getModifiers()),
                "PackedTextureHandle constructor must be private");
    }

    @Test
    void tierAFactoryValidatesSixBitPoolIdAnd24BitBaseLayer() {
        PackedTextureHandle h = PackedTextureHandle.tierA(7, 1234);
        assertTrue(h.isTierA());
        assertFalse(h.isTierB());
        assertFalse(h.isAlphaNone());
        assertEquals(7, h.tierAPoolId());
        assertEquals(1234, h.tierABaseLayer());
        assertEquals((7 << 24) | 1234, h.wireBits());
        assertSame(h, h.requireColorHandle());
        assertEquals(h, PackedTextureHandle.fromWireBits(h.wireBits()));
        assertThrows(IllegalStateException.class, h::tierBBindlessSlot);

        PackedTextureHandle max = PackedTextureHandle.tierA(63, 0x00FF_FFFF);
        assertEquals(63, max.tierAPoolId());
        assertEquals(0x00FF_FFFF, max.tierABaseLayer());
        assertEquals(max, PackedTextureHandle.fromWireBits(max.wireBits()));

        assertThrows(IllegalArgumentException.class, () -> PackedTextureHandle.tierA(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> PackedTextureHandle.tierA(64, 0));
        assertThrows(IllegalArgumentException.class, () -> PackedTextureHandle.tierA(0, -1));
        assertThrows(
                IllegalArgumentException.class, () -> PackedTextureHandle.tierA(0, 0x0100_0000));
    }

    @Test
    void tierBAndBlockAtlasValidateBindlessSlotBounds() {
        PackedTextureHandle atlas = PackedTextureHandle.blockAtlas();
        assertSame(atlas, PackedTextureHandle.tierB(0));
        assertTrue(atlas.isTierB());
        assertFalse(atlas.isTierA());
        assertFalse(atlas.isAlphaNone());
        assertEquals(0, atlas.tierBBindlessSlot());
        assertEquals(0x8000_0000, atlas.wireBits());
        assertSame(atlas, atlas.requireColorHandle());
        assertThrows(IllegalStateException.class, atlas::tierAPoolId);
        assertThrows(IllegalStateException.class, atlas::tierABaseLayer);

        PackedTextureHandle slot = PackedTextureHandle.tierB(4095);
        assertEquals(4095, slot.tierBBindlessSlot());
        assertEquals(slot, PackedTextureHandle.fromWireBits(slot.wireBits()));

        assertThrows(IllegalArgumentException.class, () -> PackedTextureHandle.tierB(-1));
        assertThrows(IllegalArgumentException.class, () -> PackedTextureHandle.tierB(4096));
    }

    @Test
    void alphaNoneIsRejectedAsColorHandleAndFromWireBitsRejectsMalformedReservedBits() {
        PackedTextureHandle none = PackedTextureHandle.alphaNone();
        assertTrue(none.isAlphaNone());
        assertFalse(none.isTierA());
        assertFalse(none.isTierB());
        assertEquals(0xFFFF_FFFF, none.wireBits());
        assertSame(none, PackedTextureHandle.fromWireBits(0xFFFF_FFFF));
        assertThrows(IllegalArgumentException.class, none::requireColorHandle);
        assertThrows(IllegalStateException.class, none::tierBBindlessSlot);

        // Tier A with reserved bit 30 set must fail.
        assertThrows(
                IllegalArgumentException.class,
                () -> PackedTextureHandle.fromWireBits(0x4000_0001));
        // Tier B with bits [30:24] non-zero (and != 0xFFFFFFFF) must fail.
        assertThrows(
                IllegalArgumentException.class,
                () -> PackedTextureHandle.fromWireBits(0x8100_0001));
        assertThrows(
                IllegalArgumentException.class,
                () -> PackedTextureHandle.fromWireBits(0xC000_0001));
        // Tier B with out-of-range slot >= 4096 must fail.
        assertThrows(
                IllegalArgumentException.class,
                () -> PackedTextureHandle.fromWireBits(0x8000_1000));
    }
}
