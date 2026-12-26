package dev.voxelc.texture.mip;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Generates full mipmap chains down to {@code 1x1} with:
 *
 * <ul>
 *   <li>Alpha-weighted linear sRGB RGB downsampling (eliminating dark halos around cutout
 *       leaves/grass)
 *   <li>Binary-search coverage-preserving alpha rescaling for cutout textures so distant foliage
 *       maintains its base-mip silhouette density under alpha testing
 *   <li>Standalone {@code R8} alpha mip-chain extraction for Tier A {@code g_AlphaArrays} pools
 * </ul>
 */
public final class CoveragePreservingMipGenerator {

    private static final int COVERAGE_SEARCH_STEPS = 14;
    private static final float[] SRGB_TO_LINEAR = buildSrgbToLinearLut();

    /**
     * Pair of K3a color RGBA8 mip chain (2-pass 1.0x dilated RGB on {@code alpha == 0} texels) and
     * R8 alpha mip chain extracted prior to RGB dilation for bit-identical {@code TierA=0} parity.
     */
    public record CutoutMipPair(MipChain colorChain, MipChain alphaChain) {
        public CutoutMipPair {
            Objects.requireNonNull(colorChain, "colorChain");
            Objects.requireNonNull(alphaChain, "alphaChain");
        }
    }

    private CoveragePreservingMipGenerator() {}

    /**
     * Generates a complete RGBA8 mip chain down to {@code 1x1}.
     *
     * @param width base width in texels ({@code > 0})
     * @param height base height in texels ({@code > 0})
     * @param baseRgba8 tightly packed RGBA8 base level ({@code width * height * 4} bytes)
     * @param preserveAlphaCover when {@code true}, rescales each downsampled mip's alpha to
     *     preserve base-mip coverage at {@code alphaCutoff}
     * @param alphaCutoff cutout alpha threshold in {@code (0, 1]}
     * @return full {@link MipChain} from {@code width x height} down to {@code 1x1}
     */
    public static MipChain generateRgbaMips(
            int width,
            int height,
            byte[] baseRgba8,
            boolean preserveAlphaCover,
            float alphaCutoff) {
        MipChain rawChain =
                generateRawRgbaMips(width, height, baseRgba8, preserveAlphaCover, alphaCutoff);
        if (!preserveAlphaCover) {
            return rawChain;
        }
        return dilateColorChain2Pass(rawChain);
    }

    /**
     * Generates a K3a cutout mip pair: builds the coverage-preserved mip chain, extracts the
     * standalone {@code R8} alpha mip chain first (keeping {@code RGBA8} alpha bit-identical for
     * {@code TierA=0} parity), and dilates {@code alpha == 0} RGB texels with 2-pass {@code 1.0x}
     * nearest-opaque RGB without darkening.
     */
    public static CutoutMipPair generateCutoutMipsK3a(
            int width, int height, byte[] baseRgba8, float alphaCutoff) {
        MipChain rawChain = generateRawRgbaMips(width, height, baseRgba8, true, alphaCutoff);
        MipChain alphaChain = extractAlphaMipChain(rawChain);
        MipChain dilatedColor = dilateColorChain2Pass(rawChain);
        return new CutoutMipPair(dilatedColor, alphaChain);
    }

    private static MipChain generateRawRgbaMips(
            int width,
            int height,
            byte[] baseRgba8,
            boolean preserveAlphaCover,
            float alphaCutoff) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException(
                    "Texture dimensions must be positive: " + width + "x" + height);
        }
        Objects.requireNonNull(baseRgba8, "baseRgba8");
        int expected = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        if (baseRgba8.length != expected) {
            throw new IllegalArgumentException(
                    "baseRgba8 length must equal " + expected + ", got " + baseRgba8.length);
        }
        if (!Float.isFinite(alphaCutoff) || alphaCutoff <= 0.0f || alphaCutoff > 1.0f) {
            throw new IllegalArgumentException("alphaCutoff must be in (0, 1], got " + alphaCutoff);
        }

        int totalMips = MipChain.mipCountFor(width, height);
        List<MipLevel> levels = new ArrayList<>(totalMips);
        MipLevel mip0 = new MipLevel(width, height, 4, baseRgba8);
        levels.add(mip0);

        double targetCoverage = preserveAlphaCover ? measureCoverage(mip0, alphaCutoff) : 0.0;

        byte[] prevBytes = mip0.rawData();
        int prevW = width;
        int prevH = height;

        for (int mip = 1; mip < totalMips; mip++) {
            int nextW = Math.max(1, prevW >>> 1);
            int nextH = Math.max(1, prevH >>> 1);
            byte[] nextBytes = new byte[nextW * nextH * 4];
            float[] rawAlpha = new float[nextW * nextH];

            downsampleBoxRgba(prevBytes, prevW, prevH, nextBytes, rawAlpha, nextW, nextH);

            if (preserveAlphaCover) {
                applyCoveragePreservingAlpha(nextBytes, rawAlpha, targetCoverage, alphaCutoff);
            } else {
                for (int i = 0; i < rawAlpha.length; i++) {
                    nextBytes[i * 4 + 3] = floatToByte(rawAlpha[i]);
                }
            }

            MipLevel level = new MipLevel(nextW, nextH, 4, nextBytes);
            levels.add(level);
            prevBytes = level.rawData();
            prevW = nextW;
            prevH = nextH;
        }

        return new MipChain(width, height, 4, levels);
    }

    /**
     * Extracts a single-channel {@code R8} alpha mip chain directly from an RGBA8 {@link MipChain}.
     *
     * @param rgbaChain 4-channel RGBA8 mip chain
     * @return matching 1-channel R8 alpha mip chain
     */
    public static MipChain extractAlphaMipChain(MipChain rgbaChain) {
        Objects.requireNonNull(rgbaChain, "rgbaChain");
        if (rgbaChain.channels() != 4) {
            throw new IllegalArgumentException(
                    "Expected 4-channel RGBA8 MipChain, got " + rgbaChain.channels());
        }
        List<MipLevel> alphaLevels = new ArrayList<>(rgbaChain.levelCount());
        for (MipLevel level : rgbaChain.levels()) {
            byte[] src = level.rawData();
            int pixelCount = level.width() * level.height();
            byte[] alpha = new byte[pixelCount];
            for (int i = 0; i < pixelCount; i++) {
                alpha[i] = src[i * 4 + 3];
            }
            alphaLevels.add(new MipLevel(level.width(), level.height(), 1, alpha));
        }
        return new MipChain(rgbaChain.baseWidth(), rgbaChain.baseHeight(), 1, alphaLevels);
    }

    /**
     * Measures the fraction of texels in {@code level} whose normalized alpha is {@code >=
     * alphaCutoff}.
     *
     * @param level RGBA8 or R8 mip level
     * @param alphaCutoff threshold in {@code (0, 1]}
     * @return passing coverage fraction in {@code [0, 1]}
     */
    public static double measureCoverage(MipLevel level, float alphaCutoff) {
        Objects.requireNonNull(level, "level");
        byte[] bytes = level.rawData();
        int pixelCount = level.width() * level.height();
        int stride = level.channels();
        int alphaOffset = (stride == 4) ? 3 : 0;
        int passCount = 0;
        for (int i = 0; i < pixelCount; i++) {
            float a = (bytes[i * stride + alphaOffset] & 0xFF) * (1.0f / 255.0f);
            if (a >= alphaCutoff) {
                passCount++;
            }
        }
        return (double) passCount / pixelCount;
    }

    private static void downsampleBoxRgba(
            byte[] src, int srcW, int srcH, byte[] dst, float[] dstAlpha, int dstW, int dstH) {
        for (int y = 0; y < dstH; y++) {
            int sy0 = y * 2;
            int sy1 = Math.min(srcH - 1, sy0 + 1);
            for (int x = 0; x < dstW; x++) {
                int sx0 = x * 2;
                int sx1 = Math.min(srcW - 1, sx0 + 1);

                int i00 = (sy0 * srcW + sx0) * 4;
                int i10 = (sy0 * srcW + sx1) * 4;
                int i01 = (sy1 * srcW + sx0) * 4;
                int i11 = (sy1 * srcW + sx1) * 4;

                float a00 = (src[i00 + 3] & 0xFF) * (1.0f / 255.0f);
                float a10 = (src[i10 + 3] & 0xFF) * (1.0f / 255.0f);
                float a01 = (src[i01 + 3] & 0xFF) * (1.0f / 255.0f);
                float a11 = (src[i11 + 3] & 0xFF) * (1.0f / 255.0f);

                float avgA = 0.25f * (a00 + a10 + a01 + a11);
                float weightSum = a00 + a10 + a01 + a11;

                float linR;
                float linG;
                float linB;
                if (weightSum > 1e-6f) {
                    float invW = 1.0f / weightSum;
                    linR =
                            (srgbToLinear(src[i00]) * a00
                                            + srgbToLinear(src[i10]) * a10
                                            + srgbToLinear(src[i01]) * a01
                                            + srgbToLinear(src[i11]) * a11)
                                    * invW;
                    linG =
                            (srgbToLinear(src[i00 + 1]) * a00
                                            + srgbToLinear(src[i10 + 1]) * a10
                                            + srgbToLinear(src[i01 + 1]) * a01
                                            + srgbToLinear(src[i11 + 1]) * a11)
                                    * invW;
                    linB =
                            (srgbToLinear(src[i00 + 2]) * a00
                                            + srgbToLinear(src[i10 + 2]) * a10
                                            + srgbToLinear(src[i01 + 2]) * a01
                                            + srgbToLinear(src[i11 + 2]) * a11)
                                    * invW;
                } else {
                    linR =
                            0.25f
                                    * (srgbToLinear(src[i00])
                                            + srgbToLinear(src[i10])
                                            + srgbToLinear(src[i01])
                                            + srgbToLinear(src[i11]));
                    linG =
                            0.25f
                                    * (srgbToLinear(src[i00 + 1])
                                            + srgbToLinear(src[i10 + 1])
                                            + srgbToLinear(src[i01 + 1])
                                            + srgbToLinear(src[i11 + 1]));
                    linB =
                            0.25f
                                    * (srgbToLinear(src[i00 + 2])
                                            + srgbToLinear(src[i10 + 2])
                                            + srgbToLinear(src[i01 + 2])
                                            + srgbToLinear(src[i11 + 2]));
                }

                int outPixel = y * dstW + x;
                int outIdx = outPixel * 4;
                dst[outIdx] = linearToSrgbByte(linR);
                dst[outIdx + 1] = linearToSrgbByte(linG);
                dst[outIdx + 2] = linearToSrgbByte(linB);
                dstAlpha[outPixel] = avgA;
            }
        }
    }

    private static void applyCoveragePreservingAlpha(
            byte[] dstRgba, float[] rawAlpha, double targetCoverage, float alphaCutoff) {
        if (targetCoverage <= 0.0) {
            for (int i = 0; i < rawAlpha.length; i++) {
                dstRgba[i * 4 + 3] = 0;
            }
            return;
        }
        if (targetCoverage >= 1.0) {
            for (int i = 0; i < rawAlpha.length; i++) {
                dstRgba[i * 4 + 3] = (byte) 255;
            }
            return;
        }
        if (rawAlpha.length == 1) {
            float a =
                    (targetCoverage >= 0.5)
                            ? Math.max(rawAlpha[0], alphaCutoff)
                            : Math.min(rawAlpha[0], alphaCutoff * 0.5f);
            dstRgba[3] = floatToByte(a);
            return;
        }

        float lo = 0.0f;
        float hi = 8.0f;
        float bestScale = 1.0f;
        double bestErr = Double.MAX_VALUE;
        for (int iter = 0; iter < COVERAGE_SEARCH_STEPS; iter++) {
            float mid = 0.5f * (lo + hi);
            double cov = evaluateScaledCoverage(rawAlpha, mid, alphaCutoff);
            double err = Math.abs(cov - targetCoverage);
            if (err < bestErr) {
                bestErr = err;
                bestScale = mid;
            }
            if (cov < targetCoverage) {
                lo = mid;
            } else {
                hi = mid;
            }
        }

        for (int i = 0; i < rawAlpha.length; i++) {
            dstRgba[i * 4 + 3] = floatToByte(rawAlpha[i] * bestScale);
        }
    }

    private static double evaluateScaledCoverage(float[] rawAlpha, float scale, float alphaCutoff) {
        int pass = 0;
        for (float a : rawAlpha) {
            float scaled = Math.min(1.0f, a * scale);
            if (scaled >= alphaCutoff) {
                pass++;
            }
        }
        return (double) pass / rawAlpha.length;
    }

    private static float srgbToLinear(byte srgbByte) {
        return SRGB_TO_LINEAR[srgbByte & 0xFF];
    }

    private static byte linearToSrgbByte(float linear) {
        float c = Math.clamp(linear, 0.0f, 1.0f);
        float srgb =
                (c <= 0.0031308f)
                        ? (12.92f * c)
                        : (1.055f * (float) Math.pow(c, 1.0 / 2.4) - 0.055f);
        return floatToByte(srgb);
    }

    private static byte floatToByte(float v) {
        int clamped = Math.round(Math.clamp(v, 0.0f, 1.0f) * 255.0f);
        return (byte) clamped;
    }

    private static float[] buildSrgbToLinearLut() {
        float[] lut = new float[256];
        for (int i = 0; i < 256; i++) {
            double s = i / 255.0;
            lut[i] = (float) ((s <= 0.04045) ? (s / 12.92) : Math.pow((s + 0.055) / 1.055, 2.4));
        }
        return lut;
    }

    private static MipChain dilateColorChain2Pass(MipChain rawChain) {
        List<MipLevel> outLevels = new ArrayList<>(rawChain.levelCount());
        for (MipLevel level : rawChain.levels()) {
            byte[] dilated = level.rawData().clone();
            dilateTransparentRgb2Pass(dilated, level.width(), level.height());
            outLevels.add(new MipLevel(level.width(), level.height(), 4, dilated));
        }
        return new MipChain(rawChain.baseWidth(), rawChain.baseHeight(), 4, outLevels);
    }

    private static void dilateTransparentRgb2Pass(byte[] rgba, int width, int height) {
        int pixelCount = width * height;
        boolean[] validRgb = new boolean[pixelCount];
        boolean[] nextValidRgb = new boolean[pixelCount];
        for (int p = 0; p < pixelCount; p++) {
            boolean hasColor = (rgba[p * 4 + 3] & 0xFF) != 0;
            validRgb[p] = hasColor;
            nextValidRgb[p] = hasColor;
        }
        byte[] work = rgba.clone();
        byte[] src = rgba;
        byte[] dst = work;
        for (int pass = 0; pass < 2; pass++) {
            boolean anyChanged = false;
            for (int y = 0; y < height; y++) {
                int yMin = Math.max(0, y - 1);
                int yMax = Math.min(height - 1, y + 1);
                for (int x = 0; x < width; x++) {
                    int p = y * width + x;
                    int idx = p * 4;
                    if (validRgb[p]) {
                        dst[idx] = src[idx];
                        dst[idx + 1] = src[idx + 1];
                        dst[idx + 2] = src[idx + 2];
                        dst[idx + 3] = src[idx + 3];
                        nextValidRgb[p] = true;
                        continue;
                    }
                    int xMin = Math.max(0, x - 1);
                    int xMax = Math.min(width - 1, x + 1);
                    int rSum = 0;
                    int gSum = 0;
                    int bSum = 0;
                    int count = 0;
                    for (int ny = yMin; ny <= yMax; ny++) {
                        int rowBase = ny * width;
                        for (int nx = xMin; nx <= xMax; nx++) {
                            if (nx == x && ny == y) {
                                continue;
                            }
                            int np = rowBase + nx;
                            if (validRgb[np]) {
                                int nIdx = np * 4;
                                rSum += src[nIdx] & 0xFF;
                                gSum += src[nIdx + 1] & 0xFF;
                                bSum += src[nIdx + 2] & 0xFF;
                                count++;
                            }
                        }
                    }
                    if (count > 0) {
                        dst[idx] = (byte) ((rSum + (count >>> 1)) / count);
                        dst[idx + 1] = (byte) ((gSum + (count >>> 1)) / count);
                        dst[idx + 2] = (byte) ((bSum + (count >>> 1)) / count);
                        dst[idx + 3] = 0;
                        nextValidRgb[p] = true;
                        anyChanged = true;
                    } else {
                        dst[idx] = src[idx];
                        dst[idx + 1] = src[idx + 1];
                        dst[idx + 2] = src[idx + 2];
                        dst[idx + 3] = 0;
                        nextValidRgb[p] = false;
                    }
                }
            }
            if (pass == 0) {
                src = work;
                dst = rgba;
                System.arraycopy(nextValidRgb, 0, validRgb, 0, pixelCount);
            }
            if (!anyChanged) {
                if (pass == 0) {
                    System.arraycopy(work, 0, rgba, 0, rgba.length);
                }
                return;
            }
        }
    }
}
