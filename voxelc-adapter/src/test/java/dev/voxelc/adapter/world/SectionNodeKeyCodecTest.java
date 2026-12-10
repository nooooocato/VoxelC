package dev.voxelc.adapter.world;

import dev.voxelc.core.streaming.NodeKey;
import net.minecraft.core.SectionPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * L0 unit tests for explicit {@link SectionPos} {@code <->} {@link NodeKey} adapter conversions.
 */
final class SectionNodeKeyCodecTest {

    @Test
    void convertsBetweenMinecraftSectionPosAndNodeKeyExplicitlyWithoutBitAliasing() {
        int[][] coords = {
                {-1_875_000, -4, -1_875_000},
                {-12, 0, 34},
                {1_874_999, 19, -512}
        };
        for (int[] c : coords) {
            SectionPos pos = SectionPos.of(c[0], c[1], c[2]);
            long nodeKey = SectionNodeKeyCodec.fromSectionPos(pos);
            assertNotEquals(pos.asLong(), nodeKey, "NodeKey must never alias SectionPos.asLong()");
            assertEquals(pos, SectionNodeKeyCodec.toLod0SectionPos(nodeKey));
            assertEquals(nodeKey, SectionNodeKeyCodec.fromSectionLong(pos.asLong()));

            long lod2Key = SectionNodeKeyCodec.fromSectionPos(2, pos);
            assertEquals(2, NodeKey.nodeShift(lod2Key));
            assertEquals(c[0] >> 2, NodeKey.nx(lod2Key));
            assertEquals(c[1] >> 2, NodeKey.ny(lod2Key));
            assertEquals(c[2] >> 2, NodeKey.nz(lod2Key));
            assertThrows(IllegalArgumentException.class, () -> SectionNodeKeyCodec.toLod0SectionPos(lod2Key));
        }
    }
}
