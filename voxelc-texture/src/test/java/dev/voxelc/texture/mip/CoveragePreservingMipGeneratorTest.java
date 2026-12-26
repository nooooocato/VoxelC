package dev.voxelc.texture.mip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link CoveragePreservingMipGenerator}: full mip-chain generation down to 1x1,
 * cutout alpha coverage preservation across mip levels, alpha-weighted RGB bleed suppression, and
 * R8 standalone alpha extraction.
 */
class CoveragePreservingMipGeneratorTest {

    @Test
    void generatesFullMipChainDownToOneByOneForNonSquareSprites() {
        int w = 16;
        int h = 8;
        byte[] rgba = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            rgba[i * 4] = (byte) 200;
            rgba[i * 4 + 1] = (byte) 100;
            rgba[i * 4 + 2] = (byte) 50;
            rgba[i * 4 + 3] = (byte) 255;
        }

        MipChain chain = CoveragePreservingMipGenerator.generateRgbaMips(w, h, rgba, false, 0.5f);
        assertEquals(5, chain.levelCount(), "16x8 -> 8x4 -> 4x2 -> 2x1 -> 1x1 = 5 levels");
        assertEquals(16, chain.level(0).width());
        assertEquals(8, chain.level(0).height());
        assertEquals(8, chain.level(1).width());
        assertEquals(4, chain.level(1).height());
        assertEquals(2, chain.level(3).width());
        assertEquals(1, chain.level(3).height());
        assertEquals(1, chain.level(4).width());
        assertEquals(1, chain.level(4).height());
        assertEquals(4, chain.channels());
    }

    @Test
    void preservesFoliageCutoutAlphaCoverageAcrossMips() {
        // 64x64 foliage-like pattern: alternating horizontal/vertical 1-texel stems + sparse opaque
        // patches (~37.5% coverage)
        // Standard naive box filtering dilutes sparse foliage below 0.5 cutoff so foliage
        // disappears at mip 2-3.
        int size = 64;
        byte[] rgba = new byte[size * size * 4];
        int opaqueCount = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean leaf = ((x % 4 == 0) || (y % 4 == 0)) && ((x + y) % 3 != 0);
                int idx = (y * size + x) * 4;
                if (leaf) {
                    rgba[idx] = (byte) 40;
                    rgba[idx + 1] = (byte) 180;
                    rgba[idx + 2] = (byte) 35;
                    rgba[idx + 3] = (byte) 255;
                    opaqueCount++;
                } else {
                    // Black transparent background to also test color-bleed prevention
                    rgba[idx] = 0;
                    rgba[idx + 1] = 0;
                    rgba[idx + 2] = 0;
                    rgba[idx + 3] = 0;
                }
            }
        }
        double baseCoverage = (double) opaqueCount / (size * size);
        float cutoff = 0.5f;

        MipChain cutoutChain =
                CoveragePreservingMipGenerator.generateRgbaMips(size, size, rgba, true, cutoff);
        assertEquals(7, cutoutChain.levelCount());

        // Verify coverage stays close to baseCoverage across Mip 1, 2, 3 (instead of collapsing to
        // ~0%)
        for (int mip = 1; mip <= 3; mip++) {
            double mipCoverage =
                    CoveragePreservingMipGenerator.measureCoverage(cutoutChain.level(mip), cutoff);
            assertEquals(
                    baseCoverage,
                    mipCoverage,
                    0.08,
                    "Mip " + mip + " coverage should preserve base foliage density");
        }

        // Verify alpha-weighted RGB prevents transparent black texels from darkening green foliage
        // at Mip 1
        MipLevel mip1 = cutoutChain.level(1);
        byte[] mip1Data = mip1.data();
        int nonZeroGreenPixels = 0;
        for (int i = 0; i < mip1.width() * mip1.height(); i++) {
            int a = mip1Data[i * 4 + 3] & 0xFF;
            if (a > 0) {
                int g = mip1Data[i * 4 + 1] & 0xFF;
                assertTrue(
                        g >= 170,
                        "Alpha-weighted mip should keep foliage green bright, got g=" + g);
                nonZeroGreenPixels++;
            }
        }
        assertTrue(nonZeroGreenPixels > 0);
    }

    @Test
    void extractsStandaloneR8AlphaMipChainMatchingRgbaAlphaChannel() {
        int size = 32;
        byte[] rgba = new byte[size * size * 4];
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                int idx = (y * size + x) * 4;
                rgba[idx] = (byte) 128;
                rgba[idx + 1] = (byte) 128;
                rgba[idx + 2] = (byte) 128;
                rgba[idx + 3] = (byte) ((x < 16) ? 255 : 0);
            }
        }

        MipChain rgbaChain =
                CoveragePreservingMipGenerator.generateRgbaMips(size, size, rgba, true, 0.5f);
        MipChain alphaChain = CoveragePreservingMipGenerator.extractAlphaMipChain(rgbaChain);

        assertEquals(1, alphaChain.channels());
        assertEquals(rgbaChain.levelCount(), alphaChain.levelCount());
        for (int m = 0; m < rgbaChain.levelCount(); m++) {
            MipLevel colorMip = rgbaChain.level(m);
            MipLevel alphaMip = alphaChain.level(m);
            assertEquals(colorMip.width(), alphaMip.width());
            assertEquals(colorMip.height(), alphaMip.height());
            byte[] cBytes = colorMip.data();
            byte[] aBytes = alphaMip.data();
            assertEquals(colorMip.width() * colorMip.height(), aBytes.length);
            for (int p = 0; p < aBytes.length; p++) {
                assertEquals(cBytes[p * 4 + 3], aBytes[p]);
            }
        }
    }

    @Test
    void rejectsInvalidDimensionsOrBufferLength() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        CoveragePreservingMipGenerator.generateRgbaMips(
                                0, 16, new byte[0], true, 0.5f));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        CoveragePreservingMipGenerator.generateRgbaMips(
                                16, 16, new byte[10], true, 0.5f));
    }
}
