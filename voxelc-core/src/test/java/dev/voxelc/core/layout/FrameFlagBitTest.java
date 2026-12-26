package dev.voxelc.core.layout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * L0 unit tests for {@link FrameFlagBit}: validates bit-index range {@code [0..15]}, uniqueness,
 * non-collision with {@code heavyTileChunkQuads} {@code [16..31]}, and Slang parity.
 */
class FrameFlagBitTest {

    @Test
    void flagBitsAreUniqueWithinLowerSixteenBitsAndMatchSlangConstants() throws IOException {
        Set<Integer> seenBits = new HashSet<>();
        int combinedMask = 0;
        String v2Types =
                Files.readString(
                        Path.of("src/main/resources/assets/voxelc/shaders/common/v2_types.slang"),
                        StandardCharsets.UTF_8);

        for (FrameFlagBit bit : FrameFlagBit.values()) {
            assertTrue(
                    bit.bitIndex() >= 0 && bit.bitIndex() < FrameFlagBit.MAX_FLAG_BITS,
                    "Bit index out of [0, 15] for " + bit + ": " + bit.bitIndex());
            assertTrue(seenBits.add(bit.bitIndex()), "Duplicate bit index: " + bit);
            assertEquals(1 << bit.bitIndex(), bit.mask());
            assertEquals(
                    0,
                    bit.mask() & 0xFFFF_0000,
                    "FrameFlagBit must never collide with upper 16-bit heavyTileChunkQuads");
            combinedMask |= bit.mask();

            String expectedDecl =
                    "public static const uint "
                            + bit.slangConstantName()
                            + " = 1u << "
                            + bit.bitIndex()
                            + "u;";
            assertTrue(
                    v2Types.contains(expectedDecl),
                    "v2_types.slang missing matching declaration: " + expectedDecl);

            int flags = FrameUniformsLayout.packFrameFlags(256);
            assertFalse(bit.isSet(flags));
            int withBit = bit.set(flags, true);
            assertTrue(bit.isSet(withBit));
            assertEquals(256, FrameUniformsLayout.decodeHeavyTileChunkQuads(withBit));
            assertEquals(flags, bit.set(withBit, false));
        }

        assertEquals(FrameFlagBit.values().length, Integer.bitCount(combinedMask));
        assertEquals(
                FrameFlagBit.CLOUD_LAYER_ACTIVE.mask(),
                FrameUniformsLayout.FRAME_FLAG_CLOUD_LAYER_ACTIVE);
        assertEquals(
                FrameFlagBit.NETHER_ENTITY_LIGHT.mask(),
                FrameUniformsLayout.FRAME_FLAG_NETHER_ENTITY_LIGHT);
        assertEquals(
                FrameFlagBit.VANILLA_SOLID_FALLBACK.mask(),
                FrameUniformsLayout.FRAME_FLAG_VANILLA_SOLID_FALLBACK);
        assertEquals(
                FrameFlagBit.TILE_ROI_ACTIVE.mask(),
                FrameUniformsLayout.FRAME_FLAG_TILE_ROI_ACTIVE);
        assertEquals(
                FrameFlagBit.CAMERA_SUBMERGED.mask(),
                FrameUniformsLayout.FRAME_FLAG_CAMERA_SUBMERGED);
        assertTrue(FrameUniformsLayout.isCameraSubmerged(FrameFlagBit.CAMERA_SUBMERGED.mask()));
        assertFalse(FrameUniformsLayout.isCameraSubmerged(0));
    }
}
