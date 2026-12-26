package dev.voxelc.texture.codec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.api.SpriteCompressionProfile;
import dev.voxelc.texture.mip.CoveragePreservingMipGenerator;
import dev.voxelc.texture.mip.MipChain;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.ktx.KTX;

/**
 * Unit tests for {@link Ktx2TextureCodec} and {@link TextureTranscodeTarget}: Basis Universal
 * {@code UASTC} (+ Zstd), {@code ETC1S}, and {@code LOSSLESS} encoding with full mip chains down to
 * {@code 1x1}, multi-frame animation arrays, and multi-platform transcoding to {@code BC7_SRGB},
 * {@code BC4_UNORM}, {@code ASTC_4x4_SRGB}, {@code EAC_R11_UNORM}, {@code RGBA8_SRGB}, and {@code
 * R8_UNORM}.
 */
class Ktx2TextureCodecTest {

    @Test
    void encodesUastcWithZstdAndTranscodesColorToBc7AstcEtc2AndRgba8() {
        MipChain mips = makeColorMipChain(32, 32, 0);
        byte[] ktx2 = Ktx2TextureCodec.encodeColor(mips, SpriteCompressionProfile.UASTC);

        assertTrue(Ktx2TextureCodec.hasValidKtx2Magic(ktx2));
        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(ktx2);
        assertEquals(32, info.baseWidth());
        assertEquals(32, info.baseHeight());
        assertEquals(1, info.layerCount());
        assertEquals(6, info.mipLevels(), "32x32 full mip chain must have 6 levels down to 1x1");
        assertEquals(
                KTX.KTX_SS_ZSTD,
                info.supercompressionScheme(),
                "UASTC must use Zstd supercompression");
        assertTrue(info.needsTranscoding());

        for (TextureTranscodeTarget target :
                List.of(
                        TextureTranscodeTarget.BC7_SRGB,
                        TextureTranscodeTarget.ASTC_4x4_SRGB,
                        TextureTranscodeTarget.ETC2_RGBA_SRGB,
                        TextureTranscodeTarget.RGBA8_SRGB)) {
            TranscodedTexture decoded = Ktx2TextureCodec.transcode(ktx2, target);
            assertEquals(32, decoded.baseWidth());
            assertEquals(32, decoded.baseHeight());
            assertEquals(1, decoded.layerCount());
            assertEquals(6, decoded.mipLevels());
            assertEquals(target, decoded.target());

            for (int level = 0; level < 6; level++) {
                int mw = Math.max(1, 32 >>> level);
                int mh = Math.max(1, 32 >>> level);
                TranscodedMip mip = decoded.mip(0, level);
                assertEquals(mw, mip.width());
                assertEquals(mh, mip.height());
                assertEquals(
                        target.expectedMipByteSize(mw, mh),
                        mip.bytes().length,
                        "Unexpected transcoded mip size for " + target + " mip " + level);
            }
        }
    }

    @Test
    void encodesEtc1sColorAndTranscodesAcrossDesktopAndMobileTargets() {
        MipChain mips = makeColorMipChain(64, 64, 17);
        byte[] ktx2 = Ktx2TextureCodec.encodeColor(mips, SpriteCompressionProfile.ETC1S);

        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(ktx2);
        assertEquals(64, info.baseWidth());
        assertEquals(64, info.baseHeight());
        assertEquals(7, info.mipLevels());
        assertEquals(KTX.KTX_SS_BASIS_LZ, info.supercompressionScheme());
        assertTrue(info.needsTranscoding());

        TranscodedTexture bc7 = Ktx2TextureCodec.transcode(ktx2, TextureTranscodeTarget.BC7_SRGB);
        assertEquals(7, bc7.mipLevels());
        assertEquals(
                TextureTranscodeTarget.BC7_SRGB.expectedMipByteSize(64, 64),
                bc7.mip(0, 0).bytes().length);

        TranscodedTexture astc =
                Ktx2TextureCodec.transcode(ktx2, TextureTranscodeTarget.ASTC_4x4_SRGB);
        assertEquals(
                TextureTranscodeTarget.ASTC_4x4_SRGB.expectedMipByteSize(64, 64),
                astc.mip(0, 0).bytes().length);
    }

    @Test
    void encodesCutoutAlphaAndTranscodesToBc4EacR11AstcAndR8() {
        MipChain colorMips = makeCutoutMipChain(32, 32);
        MipChain alphaMips = CoveragePreservingMipGenerator.extractAlphaMipChain(colorMips);

        byte[] uastcAlpha = Ktx2TextureCodec.encodeAlpha(alphaMips, SpriteCompressionProfile.UASTC);
        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(uastcAlpha);
        assertEquals(32, info.baseWidth());
        assertEquals(32, info.baseHeight());
        assertEquals(6, info.mipLevels());
        assertEquals(KTX.KTX_SS_ZSTD, info.supercompressionScheme());
        assertTrue(info.needsTranscoding());

        for (TextureTranscodeTarget target :
                List.of(
                        TextureTranscodeTarget.BC4_UNORM,
                        TextureTranscodeTarget.EAC_R11_UNORM,
                        TextureTranscodeTarget.ASTC_4x4_UNORM,
                        TextureTranscodeTarget.R8_UNORM)) {
            TranscodedTexture decoded = Ktx2TextureCodec.transcode(uastcAlpha, target);
            assertEquals(6, decoded.mipLevels());
            for (int level = 0; level < 6; level++) {
                int mw = Math.max(1, 32 >>> level);
                int mh = Math.max(1, 32 >>> level);
                assertEquals(
                        target.expectedMipByteSize(mw, mh),
                        decoded.mip(0, level).bytes().length,
                        "Unexpected alpha mip size for " + target + " mip " + level);
            }
        }

        // Verify R8_UNORM transcoded alpha roughly matches original opaque vs transparent regions
        TranscodedTexture r8 =
                Ktx2TextureCodec.transcode(uastcAlpha, TextureTranscodeTarget.R8_UNORM);
        byte[] mip0 = r8.mip(0, 0).bytes();
        assertTrue((mip0[0] & 0xFF) > 200, "Opaque left half should stay near 255 after UASTC->R8");
        assertTrue(
                (mip0[31] & 0xFF) < 40,
                "Transparent right half should stay near 0 after UASTC->R8");
    }

    @Test
    void encodesLosslessRgba8AndR8BitExactWithoutLossyCompression() {
        MipChain colorMips = makeColorMipChain(16, 16, 3);
        MipChain alphaMips =
                CoveragePreservingMipGenerator.extractAlphaMipChain(makeCutoutMipChain(16, 16));

        byte[] losslessColor =
                Ktx2TextureCodec.encodeColor(colorMips, SpriteCompressionProfile.LOSSLESS);
        Ktx2HeaderInfo colorInfo = Ktx2TextureCodec.inspectHeader(losslessColor);
        assertFalse(colorInfo.needsTranscoding());
        assertEquals(TextureTranscodeTarget.RGBA8_SRGB.vkFormat(), colorInfo.vkFormat());
        TranscodedTexture decodedColor =
                Ktx2TextureCodec.transcode(losslessColor, TextureTranscodeTarget.RGBA8_SRGB);
        for (int m = 0; m < colorMips.levelCount(); m++) {
            assertArrayEquals(colorMips.level(m).data(), decodedColor.mip(0, m).bytes());
        }

        byte[] losslessAlpha =
                Ktx2TextureCodec.encodeAlpha(alphaMips, SpriteCompressionProfile.LOSSLESS);
        Ktx2HeaderInfo alphaInfo = Ktx2TextureCodec.inspectHeader(losslessAlpha);
        assertFalse(alphaInfo.needsTranscoding());
        assertEquals(TextureTranscodeTarget.R8_UNORM.vkFormat(), alphaInfo.vkFormat());
        TranscodedTexture decodedAlpha =
                Ktx2TextureCodec.transcode(losslessAlpha, TextureTranscodeTarget.R8_UNORM);
        for (int m = 0; m < alphaMips.levelCount(); m++) {
            assertArrayEquals(alphaMips.level(m).data(), decodedAlpha.mip(0, m).bytes());
        }
    }

    @Test
    void encodesMultiFrameAnimatedSpriteArrayAndPreservesAllLayers() {
        List<MipChain> frames =
                List.of(
                        makeColorMipChain(16, 16, 0),
                        makeColorMipChain(16, 16, 60),
                        makeColorMipChain(16, 16, 120));
        byte[] ktx2 = Ktx2TextureCodec.encodeColorFrames(frames, SpriteCompressionProfile.UASTC);
        Ktx2HeaderInfo info = Ktx2TextureCodec.inspectHeader(ktx2);
        assertEquals(3, info.layerCount());
        assertEquals(5, info.mipLevels());

        TranscodedTexture bc7 = Ktx2TextureCodec.transcode(ktx2, TextureTranscodeTarget.BC7_SRGB);
        assertEquals(3, bc7.layerCount());
        assertEquals(5, bc7.mipLevels());
        for (int layer = 0; layer < 3; layer++) {
            for (int level = 0; level < 5; level++) {
                int mw = Math.max(1, 16 >>> level);
                assertEquals(
                        TextureTranscodeTarget.BC7_SRGB.expectedMipByteSize(mw, mw),
                        bc7.mip(layer, level).bytes().length);
            }
        }
    }

    @Test
    void rejectsCorruptedBytesAndMapsVkFormats() {
        assertFalse(Ktx2TextureCodec.hasValidKtx2Magic(new byte[] {1, 2, 3, 4}));
        assertThrows(
                IllegalArgumentException.class,
                () -> Ktx2TextureCodec.inspectHeader(new byte[] {1, 2, 3, 4}));
        assertEquals(TextureTranscodeTarget.BC7_SRGB, TextureTranscodeTarget.fromVkFormat(146));
        assertEquals(TextureTranscodeTarget.BC4_UNORM, TextureTranscodeTarget.fromVkFormat(139));
        assertEquals(
                TextureTranscodeTarget.ASTC_4x4_SRGB, TextureTranscodeTarget.fromVkFormat(158));
        assertEquals(
                TextureTranscodeTarget.EAC_R11_UNORM, TextureTranscodeTarget.fromVkFormat(153));
        assertEquals(TextureTranscodeTarget.RGBA8_SRGB, TextureTranscodeTarget.fromVkFormat(43));
        assertEquals(TextureTranscodeTarget.R8_UNORM, TextureTranscodeTarget.fromVkFormat(9));
    }

    private static MipChain makeColorMipChain(int w, int h, int seed) {
        byte[] rgba = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = (y * w + x) * 4;
                rgba[idx] = (byte) ((x * 7 + seed) & 0xFF);
                rgba[idx + 1] = (byte) ((y * 11 + seed) & 0xFF);
                rgba[idx + 2] = (byte) (((x ^ y) * 5 + seed) & 0xFF);
                rgba[idx + 3] = (byte) 255;
            }
        }
        return CoveragePreservingMipGenerator.generateRgbaMips(w, h, rgba, false, 0.5f);
    }

    private static MipChain makeCutoutMipChain(int w, int h) {
        byte[] rgba = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = (y * w + x) * 4;
                boolean opaque = x < (w / 2);
                rgba[idx] = (byte) (opaque ? 50 : 0);
                rgba[idx + 1] = (byte) (opaque ? 180 : 0);
                rgba[idx + 2] = (byte) (opaque ? 40 : 0);
                rgba[idx + 3] = (byte) (opaque ? 255 : 0);
            }
        }
        return CoveragePreservingMipGenerator.generateRgbaMips(w, h, rgba, true, 0.5f);
    }
}
