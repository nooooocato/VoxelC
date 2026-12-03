package dev.voxelc.adapter.world;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.layout.CutoutAlphaMaskLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.CutoutAlphaMaskRegistry;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Pure UV-alignment, animation-safety, and sprite-alpha extraction helpers for wiring
 * {@link CutoutAlphaMaskRegistry} into {@link MinecraftSubchunkSource}.
 */
public final class CutoutSpriteMaskHelper {

    /** Allowed UV tolerance when verifying full unrotated sprite coverage. */
    public static final float UV_EPSILON = 1e-4f;

    private record CacheGeneration(
            CutoutAlphaMaskRegistry registry,
            ConcurrentHashMap<SpriteContents, AtomicIntegerArray> resolvedMasks,
            ConcurrentHashMap<BlockState, Boolean> volumetricCutouts
    ) {
    }

    private static final Direction[] ALL_DIRECTIONS = Direction.values();
    private static final ConcurrentHashMap<String, byte[]> SPRITE_ALPHA_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<SpriteContents, Boolean> SPRITE_NO_ZERO_ALPHA_CACHE =
            new ConcurrentHashMap<>();
    private static final AtomicReference<CacheGeneration> CACHE_GEN = new AtomicReference<>();
    private static final Object CACHE_GEN_LOCK = new Object();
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
            org.slf4j.LoggerFactory.getLogger(CutoutSpriteMaskHelper.class)
                    .warn("SpriteContents.originalImage unavailable; cutout alpha mask fast path disabled.");
            return null;
        }
    }

    /** Clears cached sprite alpha arrays and registry-bound caches on resource-pack reload. */
    public static void clearCache() {
        SPRITE_ALPHA_CACHE.clear();
        SPRITE_NO_ZERO_ALPHA_CACHE.clear();
        synchronized (CACHE_GEN_LOCK) {
            CACHE_GEN.set(null);
        }
    }

    private static CacheGeneration generationFor(CutoutAlphaMaskRegistry registry) {
        CacheGeneration gen = CACHE_GEN.get();
        if (gen != null && gen.registry() == registry) {
            return gen;
        }
        synchronized (CACHE_GEN_LOCK) {
            gen = CACHE_GEN.get();
            if (gen != null && gen.registry() == registry) {
                return gen;
            }
            CacheGeneration fresh = new CacheGeneration(
                    registry, new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
            CACHE_GEN.set(fresh);
            return fresh;
        }
    }

    /**
     * Resolves and caches whether {@code state} is a Volumetric High-Fill Cutout block (full-cube
     * collision shape, {@code LAYER_CUTOUT}, non-emissive, and {@code opaqueRatio >= 0.55}).
     */
    public static boolean isVolumetricHighFillCutout(
            BlockState state,
            BlockRenderProfile profile,
            BlockGetter level,
            BlockPos pos,
            BlockStateModelSet modelSet,
            CutoutAlphaMaskRegistry registry,
            RandomSource random,
            List<BlockStateModelPart> scratchParts
    ) {
        if (state == null
                || profile == null
                || modelSet == null
                || registry == null
                || profile.streamRoute() != BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || profile.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT
                || profile.emissive()
                || profile.cutoutLodTagOverride() >= 0) {
            return false;
        }
        CacheGeneration gen = generationFor(registry);
        Boolean cached = gen.volumetricCutouts().get(state);
        if (cached != null) {
            return cached;
        }
        boolean result = computeVolumetricHighFillCutout(
                state, level, pos, modelSet, registry, random, scratchParts);
        gen.volumetricCutouts().putIfAbsent(state, result);
        return result;
    }

    private static boolean computeVolumetricHighFillCutout(
            BlockState state,
            BlockGetter level,
            BlockPos pos,
            BlockStateModelSet modelSet,
            CutoutAlphaMaskRegistry registry,
            RandomSource random,
            List<BlockStateModelPart> scratchParts
    ) {
        if (!state.isCollisionShapeFullBlock(level, pos)) {
            return false;
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return false;
        }
        scratchParts.clear();
        random.setSeed(state.getSeed(pos));
        model.collectParts(random, scratchParts);
        if (scratchParts.isEmpty()) {
            return false;
        }
        float ratioSum = 0.0f;
        int ratioCount = 0;
        for (BlockStateModelPart part : scratchParts) {
            // Inspect both unculled (cullface == null) and cardinal-face quads so custom/mod leaf
            // cube models without cullface still classify accurately.
            for (int d = -1; d < ALL_DIRECTIONS.length; d++) {
                Direction dir = d < 0 ? null : ALL_DIRECTIONS[d];
                for (BakedQuad q : part.getQuads(dir)) {
                    if (q.materialInfo().layer() != null
                            && q.materialInfo().layer() != ChunkSectionLayer.CUTOUT) {
                        continue;
                    }
                    long uv0 = q.packedUV0();
                    long uv1 = q.packedUV(1);
                    long uv3 = q.packedUV(3);
                    float u0 = UVPair.unpackU(uv0);
                    float v0 = UVPair.unpackV(uv0);
                    int maskId = resolveCutoutMaskId(
                            q,
                            GeneralQuadLayout.LAYER_CUTOUT,
                            false,
                            u0,
                            v0,
                            UVPair.unpackU(uv1) - u0,
                            UVPair.unpackV(uv1) - v0,
                            UVPair.unpackU(uv3) - u0,
                            UVPair.unpackV(uv3) - v0,
                            registry);
                    if (maskId > 0) {
                        ratioSum += opaqueRatio(registry, maskId);
                        ratioCount++;
                    }
                }
            }
        }
        return ratioCount > 0
                && PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(ratioSum / ratioCount);
    }

    /**
     * Returns the O(1) opaque cell ratio ({@code [0.0, 1.0]}) for {@code cutoutMaskId}, or
     * {@code 0.0f} if {@code registry} is {@code null} or {@code cutoutMaskId <= 0}.
     */
    public static float opaqueRatio(CutoutAlphaMaskRegistry registry, int cutoutMaskId) {
        return registry != null ? registry.opaqueRatio(cutoutMaskId) : 0.0f;
    }

    /** Orientation of a full-sprite static UV mapping relative to {@code quadUv}. */
    public enum UvOrientation {
        NONE,
        IDENTITY,
        TRANSPOSED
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
        return classifyFullStaticSpriteUv(
                u0, v0, duU, dvU, duV, dvV, spriteU0, spriteV0, spriteU1, spriteV1, animated)
                == UvOrientation.IDENTITY;
    }

    /**
     * Classifies whether a quad's affine UV basis maps {@code [0,1]^2} strictly onto the full
     * static sprite rectangle in either {@link UvOrientation#IDENTITY} or
     * {@link UvOrientation#TRANSPOSED} (Minecraft {@code BakedQuad} corner order) orientation.
     */
    public static UvOrientation classifyFullStaticSpriteUv(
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
            return UvOrientation.NONE;
        }
        float spanU = spriteU1 - spriteU0;
        float spanV = spriteV1 - spriteV0;
        if (spanU <= UV_EPSILON || spanV <= UV_EPSILON) {
            return UvOrientation.NONE;
        }
        if (Math.abs(u0 - spriteU0) > UV_EPSILON || Math.abs(v0 - spriteV0) > UV_EPSILON) {
            return UvOrientation.NONE;
        }
        if (Math.abs(duU - spanU) <= UV_EPSILON
                && Math.abs(dvU) <= UV_EPSILON
                && Math.abs(duV) <= UV_EPSILON
                && Math.abs(dvV - spanV) <= UV_EPSILON) {
            return UvOrientation.IDENTITY;
        }
        if (Math.abs(duU) <= UV_EPSILON
                && Math.abs(dvU - spanV) <= UV_EPSILON
                && Math.abs(duV - spanU) <= UV_EPSILON
                && Math.abs(dvV) <= UV_EPSILON) {
            return UvOrientation.TRANSPOSED;
        }
        return UvOrientation.NONE;
    }

    /**
     * Returns whether every texel across {@code sprite}'s source image has non-zero alpha ({@code >= 1}),
     * allowing Stream 1 {@code LAYER_TRANSLUCENT} quads (such as ice or tinted glass) to skip Stage 2
     * K-buffer alpha pruning while preserving exact pruning for custom textures with alpha=0 holes.
     */
    public static boolean hasNoZeroAlpha(TextureAtlasSprite sprite) {
        if (sprite == null || ORIGINAL_IMAGE_FIELD == null) {
            return false;
        }
        SpriteContents contents = sprite.contents();
        if (contents == null) {
            return false;
        }
        Boolean cached = SPRITE_NO_ZERO_ALPHA_CACHE.get(contents);
        if (cached != null) {
            return cached;
        }
        boolean computed = computeHasNoZeroAlpha(contents);
        Boolean prev = SPRITE_NO_ZERO_ALPHA_CACHE.putIfAbsent(contents, computed);
        return prev != null ? prev : computed;
    }

    private static boolean computeHasNoZeroAlpha(SpriteContents contents) {
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return false;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= 0) {
                return false;
            }
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if (((img.getPixel(x, y) >>> 24) & 0xFF) == 0) {
                        return false;
                    }
                }
            }
            return true;
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    /**
     * Resolves a 1-based {@code cutoutMaskId} for {@code quad} when it is a {@code LAYER_CUTOUT}
     * quad using an unrotated, uncropped, non-animated sprite, or returns
     * {@link GeneralQuadLayout#TRANSLUCENT_NO_ZERO_ALPHA_TAG} for {@code LAYER_TRANSLUCENT} quads
     * whose sprite contains zero transparent holes.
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
        if (quad == null) {
            return 0;
        }
        if (quadLayer == GeneralQuadLayout.LAYER_TRANSLUCENT) {
            return hasNoZeroAlpha(quad.materialInfo().sprite())
                    ? GeneralQuadLayout.TRANSLUCENT_NO_ZERO_ALPHA_TAG
                    : 0;
        }
        if (quadLayer != GeneralQuadLayout.LAYER_CUTOUT || registry == null) {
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
        UvOrientation orientation = classifyFullStaticSpriteUv(
                u0, v0, duU, dvU, duV, dvV,
                sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(),
                false);
        if (orientation == UvOrientation.NONE) {
            return 0;
        }
        int width = contents.width();
        int height = contents.height();
        if (width < CutoutAlphaMaskLayout.GRID_SIZE || height < CutoutAlphaMaskLayout.GRID_SIZE) {
            return 0;
        }
        boolean transposed = orientation == UvOrientation.TRANSPOSED;
        int slot = (transposed ? 2 : 0) | (fullBright ? 1 : 0);
        CacheGeneration gen = generationFor(registry);
        if (registry.size() > 0) {
            AtomicIntegerArray cachedIds = gen.resolvedMasks().get(contents);
            if (cachedIds != null) {
                int cachedId = cachedIds.get(slot);
                if (cachedId >= 0) {
                    return cachedId;
                }
            }
        }
        String spriteKey = transposed ? contents.name().toString() + "#T" : contents.name().toString();
        byte[] alphaBytes = getOrExtractAlphaBytes(spriteKey, contents, width, height, transposed);
        int maskW = transposed ? height : width;
        int maskH = transposed ? width : height;
        if (alphaBytes.length < maskW * maskH) {
            return 0;
        }
        int cutoffMode = fullBright ? GeneralQuadLayout.ALPHA_CUTOFF_0_1 : GeneralQuadLayout.ALPHA_CUTOFF_0_5;
        int maskId = registry.registerOrGet(spriteKey, cutoffMode, maskW, maskH, alphaBytes, false);
        AtomicIntegerArray ids = gen.resolvedMasks().computeIfAbsent(
                contents, _ -> new AtomicIntegerArray(new int[]{-1, -1, -1, -1}));
        ids.set(slot, maskId);
        return maskId;
    }

    private static byte[] getOrExtractAlphaBytes(
            String spriteKey,
            SpriteContents contents,
            int width,
            int height,
            boolean transposed
    ) {
        byte[] cached = SPRITE_ALPHA_CACHE.get(spriteKey);
        if (cached != null) {
            return cached;
        }
        byte[] extracted = extractAlphaBytes(contents, width, height, transposed);
        byte[] existing = SPRITE_ALPHA_CACHE.putIfAbsent(spriteKey, extracted);
        return existing != null ? existing : extracted;
    }

    private static byte[] extractAlphaBytes(
            SpriteContents contents,
            int width,
            int height,
            boolean transposed
    ) {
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
            if (!transposed) {
                for (int y = 0; y < height; y++) {
                    int row = y * width;
                    for (int x = 0; x < width; x++) {
                        alpha[row + x] = (byte) ((img.getPixel(x, y) >>> 24) & 0xFF);
                    }
                }
            } else {
                for (int x = 0; x < width; x++) {
                    int row = x * height;
                    for (int y = 0; y < height; y++) {
                        alpha[row + y] = (byte) ((img.getPixel(x, y) >>> 24) & 0xFF);
                    }
                }
            }
            return alpha;
        } catch (ReflectiveOperationException ignored) {
            return NO_ALPHA;
        }
    }
}
