package dev.voxelc.adapter.world;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.registry.BlockRenderProfile;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.material.MacroMaskRegistry;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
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
import org.slf4j.LoggerFactory;

/**
 * Instance-scoped cache for extracted cutout sprite alpha masks, translucent zero-alpha checks,
 * and volumetric high-fill cutout block classifications, owned by {@link ResourcePackAssetContext}.
 */
public final class CutoutSpriteMaskCache {

    private record CacheGeneration(
            MacroMaskRegistry registry,
            ConcurrentHashMap<SpriteContents, AtomicIntegerArray> resolvedMasks,
            ConcurrentHashMap<BlockState, Boolean> volumetricCutouts
    ) {
    }

    private static final Direction[] ALL_DIRECTIONS = Direction.values();
    private static final byte[] NO_ALPHA = new byte[0];
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    private final ConcurrentHashMap<String, byte[]> spriteAlphaCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SpriteContents, Boolean> spriteNoZeroAlphaCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SpriteContents, Float> spriteOpaqueRatioCache = new ConcurrentHashMap<>();
    private final AtomicReference<CacheGeneration> cacheGen = new AtomicReference<>();
    private final AtomicLong volumetricLookupCounter = new AtomicLong();
    private final Object cacheGenLock = new Object();

    /** Returns the number of runtime volumetric cutout CHM lookups executed against this cache. */
    public long volumetricLookupCount() {
        return volumetricLookupCounter.get();
    }

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            LoggerFactory.getLogger(CutoutSpriteMaskCache.class)
                    .warn("SpriteContents.originalImage unavailable; cutout alpha mask fast path disabled.");
            return null;
        }
    }

    /** Clears all sprite alpha arrays and registry-bound caches on resource-pack reload. */
    public void clearCache() {
        spriteAlphaCache.clear();
        spriteNoZeroAlphaCache.clear();
        spriteOpaqueRatioCache.clear();
        synchronized (cacheGenLock) {
            cacheGen.set(null);
        }
    }

    /** Returns the number of cached sprite alpha entries (for isolation tests). */
    public int cachedSpriteAlphaCount() {
        return spriteAlphaCache.size();
    }

    private CacheGeneration generationFor(MacroMaskRegistry registry) {
        CacheGeneration gen = cacheGen.get();
        if (gen != null && gen.registry() == registry) {
            return gen;
        }
        synchronized (cacheGenLock) {
            gen = cacheGen.get();
            if (gen != null && gen.registry() == registry) {
                return gen;
            }
            CacheGeneration fresh = new CacheGeneration(
                    registry, new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
            cacheGen.set(fresh);
            return fresh;
        }
    }

    /**
     * Resolves and caches whether {@code state} is a Volumetric High-Fill Cutout block (full-cube
     * collision shape, {@code LAYER_CUTOUT}, non-emissive, and {@code opaqueRatio >= 0.55}).
     */
    public boolean isVolumetricHighFillCutout(
            BlockState state,
            BlockRenderProfile profile,
            BlockGetter level,
            BlockPos pos,
            BlockStateModelSet modelSet,
            MacroMaskRegistry registry,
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
        volumetricLookupCounter.incrementAndGet();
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

    private boolean computeVolumetricHighFillCutout(
            BlockState state,
            BlockGetter level,
            BlockPos pos,
            BlockStateModelSet modelSet,
            MacroMaskRegistry registry,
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
                        ratioSum += CutoutSpriteMaskHelper.opaqueRatio(registry, maskId);
                        ratioCount++;
                    }
                }
            }
        }
        return ratioCount > 0
                && PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(ratioSum / ratioCount);
    }

    /**
     * Reload-time direct volumetric high-fill cutout classification (zero {@link MacroMaskRegistry}
     * dependency) baked into {@link dev.voxelc.core.world.BlockStateFlagBit#VOLUMETRIC_HIGH_FILL_CUTOUT}.
     */
    boolean bakeVolumetricHighFillCutout(
            BlockState state,
            BlockRenderProfile profile,
            BlockStateModelSet modelSet,
            RandomSource random,
            List<BlockStateModelPart> scratchParts
    ) {
        if (state == null
                || profile == null
                || modelSet == null
                || profile.streamRoute() != BlockRenderProfile.StreamRoute.STREAM1_STATIC_MODEL
                || profile.renderLayer() != GeneralQuadLayout.LAYER_CUTOUT
                || profile.emissive()
                || profile.cutoutLodTagOverride() >= 0
                || !state.isCollisionShapeFullBlock(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO)) {
            return false;
        }
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return false;
        }
        scratchParts.clear();
        random.setSeed(42L);
        model.collectParts(random, scratchParts);
        if (scratchParts.isEmpty()) {
            return false;
        }
        float ratioSum = 0.0f;
        int ratioCount = 0;
        for (BlockStateModelPart part : scratchParts) {
            for (int d = -1; d < ALL_DIRECTIONS.length; d++) {
                Direction dir = d < 0 ? null : ALL_DIRECTIONS[d];
                for (BakedQuad q : part.getQuads(dir)) {
                    if (q.materialInfo().layer() != null
                            && q.materialInfo().layer() != ChunkSectionLayer.CUTOUT) {
                        continue;
                    }
                    TextureAtlasSprite sprite = q.materialInfo().sprite();
                    if (sprite == null || sprite.contents() == null || sprite.contents().isAnimated()) {
                        continue;
                    }
                    float ratio = spriteOpaqueRatio(sprite.contents());
                    if (ratio >= 0.0f) {
                        ratioSum += ratio;
                        ratioCount++;
                    }
                }
            }
        }
        return ratioCount > 0 && PhysicalCutoutLodClassifier.isVolumetricHighFillRatio(ratioSum / ratioCount);
    }

    private float spriteOpaqueRatio(SpriteContents contents) {
        Float cached = spriteOpaqueRatioCache.get(contents);
        if (cached != null) {
            return cached;
        }
        float ratio = computeSpriteOpaqueRatio(contents);
        spriteOpaqueRatioCache.putIfAbsent(contents, ratio);
        return ratio;
    }

    private static float computeSpriteOpaqueRatio(SpriteContents contents) {
        if (ORIGINAL_IMAGE_FIELD == null) {
            return -1.0f;
        }
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return -1.0f;
            }
            int w = Math.min(contents.width(), img.getWidth());
            int h = Math.min(contents.height(), img.getHeight());
            if (w <= 0 || h <= 0) {
                return -1.0f;
            }
            int opaque = 0;
            int total = w * h;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if (((img.getPixel(x, y) >>> 24) & 0xFF) >= 128) {
                        opaque++;
                    }
                }
            }
            return (float) opaque / (float) total;
        } catch (ReflectiveOperationException _) {
            return -1.0f;
        }
    }

    /**
     * Returns whether every texel across {@code sprite}'s source image has non-zero alpha ({@code >= 1}),
     * allowing Stream 1 {@code LAYER_TRANSLUCENT} quads to skip Stage 2 K-buffer alpha pruning.
     */
    public boolean hasNoZeroAlpha(TextureAtlasSprite sprite) {
        if (sprite == null || ORIGINAL_IMAGE_FIELD == null) {
            return false;
        }
        SpriteContents contents = sprite.contents();
        if (contents == null) {
            return false;
        }
        Boolean cached = spriteNoZeroAlphaCache.get(contents);
        if (cached != null) {
            return cached;
        }
        boolean computed = computeHasNoZeroAlpha(contents);
        Boolean prev = spriteNoZeroAlphaCache.putIfAbsent(contents, computed);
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
        } catch (ReflectiveOperationException _) {
            return false;
        }
    }

    /**
     * Resolves a 1-based {@code cutoutMaskId} for {@code quad} when it is a {@code LAYER_CUTOUT}
     * quad using an unrotated, uncropped, non-animated sprite, or returns
     * {@link GeneralQuadLayout#TRANSLUCENT_NO_ZERO_ALPHA_TAG} for hole-free translucent sprites.
     */
    public int resolveCutoutMaskId(
            BakedQuad quad,
            int quadLayer,
            boolean fullBright,
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            MacroMaskRegistry registry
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
        CutoutSpriteMaskHelper.UvOrientation orientation = CutoutSpriteMaskHelper.classifyFullStaticSpriteUv(
                u0, v0, duU, dvU, duV, dvV,
                sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(),
                false);
        if (orientation == CutoutSpriteMaskHelper.UvOrientation.NONE) {
            return 0;
        }
        int width = contents.width();
        int height = contents.height();
        if (width <= 0 || height <= 0) {
            return 0;
        }
        boolean transposed = orientation == CutoutSpriteMaskHelper.UvOrientation.TRANSPOSED;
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

    private byte[] getOrExtractAlphaBytes(
            String spriteKey,
            SpriteContents contents,
            int width,
            int height,
            boolean transposed
    ) {
        byte[] cached = spriteAlphaCache.get(spriteKey);
        if (cached != null) {
            return cached;
        }
        byte[] extracted = extractAlphaBytes(contents, width, height, transposed);
        byte[] existing = spriteAlphaCache.putIfAbsent(spriteKey, extracted);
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
        } catch (ReflectiveOperationException _) {
            return NO_ALPHA;
        }
    }
}
