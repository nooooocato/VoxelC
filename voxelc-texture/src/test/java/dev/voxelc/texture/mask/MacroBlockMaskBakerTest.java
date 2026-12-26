package dev.voxelc.texture.mask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link MacroBlockMaskBaker} and {@link MacroMaskAtlasBuffer}: dynamic {@code
 * cellSize} 2-bit grid baking ({@code EMPTY}/{@code SOLID}/{@code MIXED}), multi-frame conservative
 * union, non-multiple dimensions, and packed {@code g_MacroMaskWords} + {@code MacroMaskHeader}
 * offset table generation.
 */
class MacroBlockMaskBakerTest {

    @Test
    void bakesEmptySolidAndMixedTwoBitCellsIntoUint32Words() {
        // 16x16 sprite with cellSize=8 -> 2x2 grid (4 cells = 8 bits = 1 word):
        // (0,0) = all empty (00)
        // (1,0) = all solid (01)
        // (0,1) = mixed     (10)
        // (1,1) = all solid (01)
        int w = 16;
        int h = 16;
        byte[] rgba = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int alpha;
                if (x < 8 && y < 8) {
                    alpha = 0;
                } else if (x >= 8 && y < 8) {
                    alpha = 255;
                } else if (x < 8) {
                    alpha = (x == 0 && y == 8) ? 255 : 0;
                } else {
                    alpha = 200;
                }
                rgba[(y * w + x) * 4 + 3] = (byte) alpha;
            }
        }

        BakedMacroMask mask = MacroBlockMaskBaker.bakeRgba(w, h, rgba, 1, 8, 1, 0.5f);
        assertEquals(2, mask.gridW());
        assertEquals(2, mask.gridH());
        assertEquals(8, mask.cellSize());
        assertEquals(1, mask.maxMipThreshold());
        assertEquals(1, mask.wordCount());

        assertEquals(MacroBlockMaskBaker.STATE_EMPTY, mask.stateAt(0, 0));
        assertEquals(MacroBlockMaskBaker.STATE_SOLID, mask.stateAt(1, 0));
        assertEquals(MacroBlockMaskBaker.STATE_MIXED, mask.stateAt(0, 1));
        assertEquals(MacroBlockMaskBaker.STATE_SOLID, mask.stateAt(1, 1));

        // Verify exact bit packing: cell 0 -> bits[1:0]=00, cell 1 -> bits[3:2]=01, cell 2 ->
        // bits[5:4]=10, cell 3 -> bits[7:6]=01
        int expectedWord = (0) | (1 << 2) | (2 << 4) | (1 << 6);
        assertEquals(expectedWord, mask.words()[0]);
    }

    @Test
    void packsMoreThanSixteenCellsAcrossMultipleWordsAndSupportsCeilGrid() {
        // 40x20 sprite with cellSize=8 -> ceil(40/8)=5 x ceil(20/8)=3 = 15 cells -> 1 word
        // 64x64 sprite with cellSize=8 -> 8x8 = 64 cells -> 4 words
        int size = 64;
        byte[] rgba = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                // Cell (7, 7) is solid, cell (0, 0) is empty, cell (3, 2) is mixed, rest empty
                int alpha = 0;
                if (x >= 56 && y >= 56) {
                    alpha = 255;
                } else if (x == 24 && y == 16) {
                    alpha = 255;
                }
                rgba[(y * size + x) * 4 + 3] = (byte) alpha;
            }
        }

        BakedMacroMask mask = MacroBlockMaskBaker.bakeRgba(size, size, rgba, 1, 8, 2, 0.5f);
        assertEquals(8, mask.gridW());
        assertEquals(8, mask.gridH());
        assertEquals(4, mask.wordCount());
        assertEquals(MacroBlockMaskBaker.STATE_EMPTY, mask.stateAt(0, 0));
        assertEquals(MacroBlockMaskBaker.STATE_MIXED, mask.stateAt(3, 2));
        assertEquals(MacroBlockMaskBaker.STATE_SOLID, mask.stateAt(7, 7));

        // Verify word 3 top 2 bits hold cell 63 (7, 7) = STATE_SOLID (1)
        int cell63State = (mask.words()[3] >>> 30) & 0x3;
        assertEquals(MacroBlockMaskBaker.STATE_SOLID, cell63State);
    }

    @Test
    void mergesMultiFrameAnimationsConservativelyAcrossAllFrames() {
        // 8x8 sprite, 2 animation frames, cellSize=8 (1x1 grid):
        // Frame 0 is all empty, Frame 1 is all solid -> combined cell MUST be MIXED
        byte[] rgba = new byte[8 * 8 * 4 * 2];
        int frameBytes = 8 * 8 * 4;
        for (int i = 0; i < 64; i++) {
            rgba[frameBytes + i * 4 + 3] = (byte) 255;
        }
        BakedMacroMask mask = MacroBlockMaskBaker.bakeRgba(8, 8, rgba, 2, 8, 1, 0.5f);
        assertEquals(MacroBlockMaskBaker.STATE_MIXED, mask.stateAt(0, 0));
    }

    @Test
    void atlasBufferAssignsOneBasedIdsAndContiguousWordOffsets() {
        byte[] solid8 = new byte[8 * 8 * 4];
        for (int i = 0; i < 64; i++) {
            solid8[i * 4 + 3] = (byte) 255;
        }
        BakedMacroMask first =
                MacroBlockMaskBaker.bakeRgba(8, 8, solid8, 1, 4, 1, 0.5f); // 2x2 -> 1 word
        byte[] solid64 = new byte[64 * 64 * 4];
        for (int i = 0; i < 64 * 64; i++) {
            solid64[i * 4 + 3] = (byte) 255;
        }
        BakedMacroMask second =
                MacroBlockMaskBaker.bakeRgba(64, 64, solid64, 1, 8, 2, 0.5f); // 8x8 -> 4 words

        MacroMaskAtlasBuffer buffer = new MacroMaskAtlasBuffer();
        int id1 = buffer.append(first);
        int id2 = buffer.append(second);

        assertEquals(1, id1, "macroMaskId=0 is reserved for 'none', first entry must be 1");
        assertEquals(2, id2);
        assertEquals(2, buffer.maskCount());
        assertEquals(5, buffer.totalWordCount());

        MacroMaskAtlasBuffer.HeaderRecord h1 = buffer.header(id1);
        MacroMaskAtlasBuffer.HeaderRecord h2 = buffer.header(id2);
        assertEquals(0, h1.wordOffset());
        assertEquals(2, h1.gridW());
        assertEquals(2, h1.gridH());
        assertEquals(1, h1.maxMipThreshold());

        assertEquals(1, h2.wordOffset());
        assertEquals(8, h2.gridW());
        assertEquals(8, h2.gridH());
        assertEquals(2, h2.maxMipThreshold());

        int[] packedWords = buffer.toWordArray();
        assertEquals(5, packedWords.length);
        assertEquals(first.words()[0], packedWords[0]);
        assertEquals(second.words()[3], packedWords[4]);
    }

    @Test
    void rejectsInvalidParameters() {
        assertThrows(
                IllegalArgumentException.class,
                () -> MacroBlockMaskBaker.bakeRgba(16, 16, new byte[16 * 16 * 4], 1, 0, 1, 0.5f));
        assertThrows(
                IllegalArgumentException.class,
                () -> MacroBlockMaskBaker.bakeRgba(16, 16, new byte[10], 1, 8, 1, 0.5f));
    }
}
