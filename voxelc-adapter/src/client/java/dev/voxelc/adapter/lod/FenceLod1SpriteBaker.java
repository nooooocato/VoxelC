package dev.voxelc.adapter.lod;

import dev.voxelc.lod.MacroCard16;
import dev.voxelc.lod.VclodCodec;

/**
 * {@code K3a} reload-time {@code 1.0 m} wooden fence panel sprite baker ({@code FR-2b}):
 * synthesizes an alpha-preserving {@code 16×16} RGBA8 cutout fence panel (two vertical posts + two
 * horizontal rails) keyed under {@code MaterialKey("<plankSprite>#fence_lod1", ROLE_SIDE)} with
 * exact {@code opaqueRatio = 136 / 256 = 0.53125} (yielding unified physics {@code d_max ≈ 390 m}
 * at {@code 1440p 1×} / {@code ~3.9 km} at {@code 10×} Spyglass).
 */
public final class FenceLod1SpriteBaker {

    /** Base synthesized panel width/height in texels. */
    public static final int BASE_DIM = 16;

    /**
     * Exact opaque texel coverage of the 2-post + 2-rail 16x16 cutout panel ({@code 136 / 256 =
     * 0.53125}).
     */
    public static final float FENCE_PANEL_OPAQUE_RATIO = 136.0f / 256.0f;

    /** Baked RGBA8 base sprite plus alpha-preserving mip chain and measured opaque ratio. */
    public record BakedFencePanel(
            VclodCodec.MaterialKey materialKey,
            int width,
            int height,
            byte[] rgbaBase,
            byte[][] rgbaMips,
            float opaqueRatio) {}

    private FenceLod1SpriteBaker() {}

    /**
     * Returns the canonical {@link VclodCodec.MaterialKey} for a wooden fence {@code #fence_lod1}
     * panel.
     */
    public static VclodCodec.MaterialKey materialKeyForPlankSprite(String baseSpriteKey) {
        String prefix =
                (baseSpriteKey == null || baseSpriteKey.isEmpty())
                        ? "minecraft:block/oak_planks"
                        : baseSpriteKey;
        if (!prefix.endsWith(MacroCard16.FENCE_LOD1_SUFFIX)) {
            prefix = prefix + MacroCard16.FENCE_LOD1_SUFFIX;
        }
        return new VclodCodec.MaterialKey(prefix, VclodCodec.MaterialKey.ROLE_SIDE);
    }

    /**
     * Synthesizes a {@code 16×16} RGBA8 wooden fence panel cutout texture and its {@code K3a}
     * alpha-preserving mip chain from an optional source plank RGBA8 buffer (or fallback ARGB8
     * tint).
     */
    public static BakedFencePanel bakePanel(
            String baseSpriteKey, byte[] sourcePlankRgba, int srcW, int srcH, int fallbackArgb) {
        byte[] rgba = new byte[BASE_DIM * BASE_DIM * 4];
        int fr = (fallbackArgb >>> 16) & 0xFF;
        int fg = (fallbackArgb >>> 8) & 0xFF;
        int fb = fallbackArgb & 0xFF;
        if ((fr | fg | fb) == 0) {
            fr = 0xA2;
            fg = 0x82;
            fb = 0x4E;
        }
        boolean hasSrc =
                sourcePlankRgba != null
                        && srcW > 0
                        && srcH > 0
                        && sourcePlankRgba.length >= srcW * srcH * 4;
        int opaqueTexels = 0;
        for (int y = 0; y < BASE_DIM; y++) {
            boolean onRail = (y >= 2 && y <= 4) || (y >= 9 && y <= 11);
            for (int x = 0; x < BASE_DIM; x++) {
                boolean onPost = (x <= 1) || (x >= 14);
                int dstOff = (y * BASE_DIM + x) * 4;
                if (!onPost && !onRail) {
                    // Transparent cutout gap (alpha=0), keep RGB seeded for linear filtering bleed
                    // prevention.
                    rgba[dstOff] = (byte) fr;
                    rgba[dstOff + 1] = (byte) fg;
                    rgba[dstOff + 2] = (byte) fb;
                    rgba[dstOff + 3] = 0;
                    continue;
                }
                int r = fr, g = fg, b = fb;
                if (hasSrc) {
                    int sx = Math.min(srcW - 1, (x * srcW) / BASE_DIM);
                    int sy = Math.min(srcH - 1, (y * srcH) / BASE_DIM);
                    int srcOff = (sy * srcW + sx) * 4;
                    r = sourcePlankRgba[srcOff] & 0xFF;
                    g = sourcePlankRgba[srcOff + 1] & 0xFF;
                    b = sourcePlankRgba[srcOff + 2] & 0xFF;
                }
                // Slight post shadow contrast so distant fence rhythm reads cleanly.
                if (onPost && !onRail) {
                    r = (r * 235) >>> 8;
                    g = (g * 235) >>> 8;
                    b = (b * 235) >>> 8;
                }
                rgba[dstOff] = (byte) r;
                rgba[dstOff + 1] = (byte) g;
                rgba[dstOff + 2] = (byte) b;
                rgba[dstOff + 3] = (byte) 255;
                opaqueTexels++;
            }
        }
        float measuredRatio = (float) opaqueTexels / (float) (BASE_DIM * BASE_DIM);
        byte[][] mips = buildAlphaPreservingMips(rgba, BASE_DIM, BASE_DIM, measuredRatio);
        return new BakedFencePanel(
                materialKeyForPlankSprite(baseSpriteKey),
                BASE_DIM,
                BASE_DIM,
                rgba,
                mips,
                measuredRatio);
    }

    /**
     * Generates {@code K3a} coverage-preserving mip levels ({@code 8×8, 4×4, 2×2, 1×1}) scaling mip
     * alpha so alpha-tested ({@code 0.5}) fence silhouettes do not thin out and vanish at
     * mid-range.
     */
    static byte[][] buildAlphaPreservingMips(
            byte[] baseRgba, int baseW, int baseH, float targetCoverage) {
        int levels = Integer.numberOfTrailingZeros(Math.min(baseW, baseH));
        byte[][] mips = new byte[levels][];
        byte[] prev = baseRgba;
        int pw = baseW;
        int ph = baseH;
        for (int lvl = 0; lvl < levels; lvl++) {
            int nw = Math.max(1, pw >>> 1);
            int nh = Math.max(1, ph >>> 1);
            byte[] next = new byte[nw * nh * 4];
            float[] rawAlpha = new float[nw * nh];
            int passedAtHalf = 0;
            for (int y = 0; y < nh; y++) {
                for (int x = 0; x < nw; x++) {
                    int rSum = 0, gSum = 0, bSum = 0, aSum = 0, wSum = 0;
                    for (int dy = 0; dy < 2; dy++) {
                        int sy = Math.min(ph - 1, y * 2 + dy);
                        for (int dx = 0; dx < 2; dx++) {
                            int sx = Math.min(pw - 1, x * 2 + dx);
                            int o = (sy * pw + sx) * 4;
                            int a = prev[o + 3] & 0xFF;
                            aSum += a;
                            if (a > 0) {
                                rSum += (prev[o] & 0xFF) * a;
                                gSum += (prev[o + 1] & 0xFF) * a;
                                bSum += (prev[o + 2] & 0xFF) * a;
                                wSum += a;
                            }
                        }
                    }
                    int outOff = (y * nw + x) * 4;
                    float avgA = aSum / (4.0f * 255.0f);
                    rawAlpha[y * nw + x] = avgA;
                    if (avgA >= 0.5f) {
                        passedAtHalf++;
                    }
                    int r = wSum > 0 ? Math.clamp(rSum / wSum, 0, 255) : 160;
                    int g = wSum > 0 ? Math.clamp(gSum / wSum, 0, 255) : 130;
                    int b = wSum > 0 ? Math.clamp(bSum / wSum, 0, 255) : 78;
                    next[outOff] = (byte) r;
                    next[outOff + 1] = (byte) g;
                    next[outOff + 2] = (byte) b;
                }
            }
            float curCov = (float) passedAtHalf / (float) (nw * nh);
            float alphaGain =
                    (curCov < targetCoverage * 0.90f && nw > 1)
                            ? Math.clamp(targetCoverage / Math.max(0.15f, curCov), 1.0f, 1.85f)
                            : 1.0f;
            for (int i = 0; i < nw * nh; i++) {
                int scaledA = Math.clamp(Math.round(rawAlpha[i] * alphaGain * 255.0f), 0, 255);
                next[i * 4 + 3] = (byte) scaledA;
            }
            mips[lvl] = next;
            prev = next;
            pw = nw;
            ph = nh;
        }
        return mips;
    }
}
