package dev.voxelc.texture.mip;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for Track U2b FR-2 K3a {@link CoveragePreservingMipGenerator}: R8 alpha mip extraction
 * first, bit-identical RGBA8 alpha parity for {@code TierA=0}, and 2-pass {@code 1.0x}
 * nearest-opaque RGB dilation across transparent texels with zero {@code 0.62x} darkening.
 */
final class CoveragePreservingMipDilationTest {

    @Test
    void extractsR8AlphaFirstKeepsAlphaBitIdenticalAndDilatesTransparentRgbAtOneX() {
        int size = 16;
        byte[] rgba = new byte[size * size * 4];
        // Center 4x4 opaque leaf block in bright green (64, 200, 48, 255); exterior transparent
        // black (0, 0, 0, 0).
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int idx = (y * size + x) * 4;
                if (x >= 6 && x < 10 && y >= 6 && y < 10) {
                    rgba[idx] = 64;
                    rgba[idx + 1] = (byte) 200;
                    rgba[idx + 2] = 48;
                    rgba[idx + 3] = (byte) 255;
                }
            }
        }

        byte[] origAlpha0 = new byte[size * size];
        for (int i = 0; i < size * size; i++) {
            origAlpha0[i] = rgba[i * 4 + 3];
        }

        CoveragePreservingMipGenerator.CutoutMipPair pair =
                CoveragePreservingMipGenerator.generateCutoutMipsK3a(size, size, rgba, 0.5f);
        MipChain colorChain = pair.colorChain();
        MipChain alphaChain = pair.alphaChain();

        assertEquals(colorChain.levelCount(), alphaChain.levelCount());
        for (int m = 0; m < colorChain.levelCount(); m++) {
            byte[] c = colorChain.level(m).data();
            byte[] a = alphaChain.level(m).data();
            for (int p = 0; p < a.length; p++) {
                assertEquals(
                        c[p * 4 + 3],
                        a[p],
                        "Alpha byte in RGBA8 must stay bit-identical to extracted R8 alpha at mip "
                                + m);
            }
        }
        // Check mip 0 alpha matches input bit-for-bit:
        assertArrayEquals(origAlpha0, alphaChain.level(0).data());

        // Check 2-pass 1.0x nearest-opaque RGB dilation on mip 0 around the 4x4 opaque leaf:
        // Pass 1 fills (5,6) and (10,6); Pass 2 fills (4,6) and (11,6) at 1.0x green (200), NOT
        // 0.62x (124) or 0!
        byte[] mip0 = colorChain.level(0).data();
        int ring1Idx = (6 * size + 5) * 4;
        int ring2Idx = (6 * size + 4) * 4;
        assertEquals(0, mip0[ring1Idx + 3] & 0xFF);
        assertEquals(0, mip0[ring2Idx + 3] & 0xFF);
        assertTrue(
                (mip0[ring1Idx + 1] & 0xFF) >= 195,
                "Pass-1 dilated RGB must stay 1.0x nearest-opaque (~200), not darkened 0.62x; got g="
                        + (mip0[ring1Idx + 1] & 0xFF));
        assertTrue(
                (mip0[ring2Idx + 1] & 0xFF) >= 195,
                "Pass-2 dilated RGB must reach 2-texel halo at 1.0x (~200); got g="
                        + (mip0[ring2Idx + 1] & 0xFF));
    }
}
