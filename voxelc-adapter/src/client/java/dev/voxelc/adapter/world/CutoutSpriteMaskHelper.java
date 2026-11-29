package dev.voxelc.adapter.world;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/**
 * Pure UV-alignment, animation-safety, and sprite-alpha extraction helpers for wiring
 * {@link CutoutAlphaMaskRegistry} into {@link MinecraftSubchunkSource}.
 */
public final class CutoutSpriteMaskHelper {

    /** Allowed UV tolerance when verifying full unrotated sprite coverage. */
    public static final float UV_EPSILON = 1e-4f;

    private static final ConcurrentHashMap<String, byte[]> SPRITE_ALPHA_CACHE = new ConcurrentHashMap<>();
    private static final byte[] NO_ALPHA = new byte[0];
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    private CutoutSpriteMaskHelper() {
    }

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    /** Clears cached sprite alpha arrays on resource-pack reload. */
    public static void clearCache() {
        SPRITE_ALPHA_CACHE.clear();
    }

    /**
     * Returns {@code true} only when {@code animated} is {@code false} and the quad's affine UV
     * basis {@code (u0, v0) + s*(duU, dvU) + t*(duV, dvV)} maps {@code [0,1]^2} strictly onto the
     * full unrotated, uncropped sprite rectangle {@code [spriteU0, spriteU1] x [spriteV0, spriteV1]}.
     */
    public static boolean isFullUnrotatedStaticSpriteUv(
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            float spriteU0,
            float spriteV0,
            float spriteU1,
            float spriteV1,
            boolean animated
    ) {
        if (animated) {
            return false;
        }
        float spanU = spriteU1 - spriteU0;
        float spanV = spriteV1 - spriteV0;
        if (spanU <= UV_EPSILON || spanV <= UV_EPSILON) {
            return false;
        }
        return Math.abs(u0 - spriteU0) <= UV_EPSILON
                && Math.abs(v0 - spriteV0) <= UV_EPSILON
                && Math.abs(duU - spanU) <= UV_EPSILON
                && Math.abs(dvU) <= UV_EPSILON
                && Math.abs(duV) <= UV_EPSILON
                && Math.abs(dvV - spanV) <= UV_EPSILON;
    }

    /**
     * Resolves a 1-based {@code cutoutMaskId} for {@code quad} when it is a {@code LAYER_CUTOUT}
     * quad using an unrotated, uncropped, non-animated sprite; returns {@code 0} otherwise so
     * sub-rect, rotated, or animated quads safely fall back to exact {@code SampleGrad}.
     */
    public static int resolveCutoutMaskId(
            BakedQuad quad,
            int quadLayer,
            boolean fullBright,
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            CutoutAlphaMaskRegistry registry
    ) {
        if (quadLayer != GeneralQuadLayout.LAYER_CUTOUT || registry == null || quad == null) {
            return 0;
        }
        TextureAtlasSprite sprite = quad.materialInfo().sprite();
        if (sprite == null) {
            return 0;
        }
        SpriteContents contents = sprite.contents();
        if (contents == null || contents.isAnimated()) {
            return 0;
        }
        if (!isFullUnrotatedStaticSpriteUv(
                u0, v0, duU, dvU, duV, dvV,
                sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(),
                false)) {
            return 0;
        }
        int width = contents.width();
        int height = contents.height();
        if (width < CutoutAlphaMaskLayout.GRID_SIZE || height < CutoutAlphaMaskLayout.GRID_SIZE) {
            return 0;
        }
        String spriteKey = contents.name().toString();
        byte[] alphaBytes = getOrExtractAlphaBytes(spriteKey, contents, width, height);
        if (alphaBytes.length < width * height) {
            return 0;
        }
        int cutoffMode = fullBright ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5;
        return registry.registerOrGet(spriteKey, cutoffMode, width, height, alphaBytes, false);
    }

    private static byte[] getOrExtractAlphaBytes(
            String spriteKey,
            SpriteContents contents,
            int width,
            int height
    ) {
        byte[] cached = SPRITE_ALPHA_CACHE.get(spriteKey);
        if (cached != null) {
            return cached;
        }
        byte[] extracted = extractAlphaBytes(contents, width, height);
        byte[] existing = SPRITE_ALPHA_CACHE.putIfAbsent(spriteKey, extracted);
        return existing != null ? existing : extracted;
    }

    private static byte[] extractAlphaBytes(SpriteContents contents, int width, int height) {
        if (ORIGINAL_IMAGE_FIELD == null) {
            return NO_ALPHA;
        }
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return NO_ALPHA;
            }
            if (img.getWidth() < width || img.getHeight() < height) {
                return NO_ALPHA;
            }
            byte[] alpha = new byte[width * height];
            for (int y = 0; y < height; y++) {
                int row = y * width;
                for (int x = 0; x < width; x++) {
                    alpha[row + x] = (byte) ((img.getPixel(x, y) >>> 24) & 0xFF);
                }
            }
            return alpha;
        } catch (ReflectiveOperationException ignored) {
            return NO_ALPHA;
        }
    }
}
