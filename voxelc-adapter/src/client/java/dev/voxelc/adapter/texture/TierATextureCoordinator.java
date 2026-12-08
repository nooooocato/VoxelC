package dev.voxelc.adapter.texture;

import com.mojang.blaze3d.platform.NativeImage;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.api.SpriteRegistration;
import dev.voxelc.api.TextureRegistryApi;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.GeneralQuadLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.texture.cache.AsyncTextureCompiler;
import dev.voxelc.texture.cache.CompiledTextureArtifact;
import dev.voxelc.texture.cache.PackTextureDiskCache;
import dev.voxelc.texture.cache.SpriteCompileInput;
import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.codec.TextureTranscodeTarget;
import dev.voxelc.texture.codec.TranscodedMip;
import dev.voxelc.texture.codec.TranscodedTexture;
import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.rule.TextureRuleConfig;
import dev.voxelc.texture.rule.TextureRuleResolver;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates Tier A bindless texture array compilation, resource-load parallel batch pre-caching,
 * KTX2 transcoding (in UNORM LDR color space matching Minecraft's {@code uBlockAtlas} gamma),
 * Stage-0 atomic Tier B-to-Tier A handle promotion, Plan-A {@code .mcmeta} layer-mode sprite
 * animation ticking, and the public {@link TextureRegistryApi} Mod API bridge.
 */
public final class TierATextureCoordinator implements TextureRegistryApi, AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger("VoxelC-TextureTierA");
    private static final int MIN_TIER_A_DIM = 4;
    private static final int MAX_TIER_A_DIM = 4_096;
    private static final float UV_BOUNDS_EPSILON = 1e-4f;
    private static final int ORPHAN_GC_LAUNCH_WINDOW = 5;
    private static final String DEFAULT_PACK_SCOPE = "default-pack";
    private static final Identifier PACK_RULES_RESOURCE =
            Identifier.fromNamespaceAndPath("voxelc", "texture_rules.json");
    private static final Field ORIGINAL_IMAGE_FIELD = findOriginalImageField();

    /** Relative user config path for Tier 3 texture rule overrides. */
    public static final String USER_RULES_RELATIVE_PATH = "config/voxelc_texture_rules.json";

    /** Functional sink receiving transcoded mip payloads for deferred GPU transfer. */
    @FunctionalInterface
    public interface TierAMipUploadSink {
        void enqueueLayerMipUpload(
                long poolImageHandle,
                int layerIndex,
                int mipLevel,
                int mipWidth,
                int mipHeight,
                ByteBuffer mipBytes);
    }

    /** Immutable GPU handle tuple for a sprite promoted into Tier A pools. */
    public record PromotedSprite(
            PackedTextureHandle colorHandle,
            PackedTextureHandle alphaHandle,
            int animSlot,
            int macroMaskId,
            int animFrames,
            int width,
            int height
    ) {
    }

    /** Summary of one resource-pack load batch pre-cache pass. */
    public record PrewarmSummary(
            int totalDiscovered,
            int prewarmedCount,
            int cacheHits,
            int freshlyEncoded,
            int skippedSidecars,
            int skippedIneligible,
            long elapsedMs
    ) {
    }

    private record MaterialSpriteBinding(int materialId, int[] variantIndices) {
    }

    private record AnimatedTierASprite(String spriteKey, int animSlot, SpriteMcmetaAnimationSpec spec) {
    }

    private static Field findOriginalImageField() {
        try {
            Field f = SpriteContents.class.getDeclaredField("originalImage");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException _) {
            return null;
        }
    }

    private final Path cacheRootDir;
    private final int workerThreads;
    private final AtomicLong reloadGeneration = new AtomicLong(1L);
    private final Map<String, SpriteRegistration> modRegistrations = new ConcurrentHashMap<>();
    private final Map<String, Long> submittedGenerationByKey = new ConcurrentHashMap<>();
    private final Map<String, CompiledTextureArtifact> prewarmedArtifacts = new ConcurrentHashMap<>();
    private final Map<String, SpriteMcmetaAnimationSpec> animSpecsByKey = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<CompiledTextureArtifact> readyPrewarmQueue = new ConcurrentLinkedQueue<>();
    private final Map<String, PromotedSprite> promotedSprites = new ConcurrentHashMap<>();
    private final Map<String, List<MaterialSpriteBinding>> materialBindingsByKey = new ConcurrentHashMap<>();
    private final Map<String, AnimatedTierASprite> animatedSprites = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<CompiledTextureArtifact>> pendingFutures = new ConcurrentHashMap<>();

    private volatile boolean streamingCompilationEnabled = true;
    private boolean launchGenerationCounted;
    private volatile PackTextureDiskCache diskCache;
    private volatile AsyncTextureCompiler compiler;
    private volatile TierATextureArrayPoolManager poolManager;
    private volatile TierAMipUploadSink mipUploadSink;
    private volatile GpuTextureFormatNegotiator formatNegotiator =
            new GpuTextureFormatNegotiator(GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED);
    private volatile boolean closed;

    /** Creates a coordinator using conservative default concurrency (3 threads) and {@code cacheRootDir}. */
    public TierATextureCoordinator(Path cacheRootDir) {
        this(cacheRootDir,
                Math.min(AsyncTextureCompiler.DEFAULT_WORKER_THREADS, Math.max(1, Runtime.getRuntime().availableProcessors())));
    }

    /** Creates a coordinator with an explicit disk cache directory and worker thread count. */
    public TierATextureCoordinator(Path cacheRootDir, int workerThreads) {
        this.cacheRootDir = cacheRootDir != null
                ? cacheRootDir.toAbsolutePath().normalize()
                : Path.of(System.getProperty("java.io.tmpdir"), "voxelc-texture-cache").toAbsolutePath().normalize();
        this.workerThreads = Math.max(1, workerThreads);
        initCompiler(TextureRuleConfig.defaults(), DEFAULT_PACK_SCOPE);
    }

    private synchronized void initCompiler(TextureRuleConfig rules, String packScope) {
        AsyncTextureCompiler prev = this.compiler;
        if (prev != null) {
            prev.close();
        }
        PackTextureDiskCache cache = new PackTextureDiskCache(cacheRootDir, packScope);
        if (!launchGenerationCounted) {
            cache.beginLaunch();
            launchGenerationCounted = true;
        }
        this.diskCache = cache;
        this.compiler = new AsyncTextureCompiler(cache, new TextureRuleResolver(rules), workerThreads);
    }

    /** Enables or disables post-load streaming compilation (prewarmed cache entries still promote). */
    public void setStreamingCompilationEnabled(boolean enabled) {
        this.streamingCompilationEnabled = enabled;
    }

    /** Returns whether runtime streaming compilation for uncached sprites is enabled. */
    public boolean isStreamingCompilationEnabled() {
        return streamingCompilationEnabled;
    }

    /** Attaches live GPU Tier A pool management, mip upload sink, and hardware format negotiator. */
    public synchronized void attachGpuBackend(
            TierATextureArrayPoolManager poolManager,
            TierAMipUploadSink mipUploadSink,
            GpuTextureFormatNegotiator formatNegotiator) {
        this.poolManager = Objects.requireNonNull(poolManager, "poolManager");
        this.mipUploadSink = Objects.requireNonNull(mipUploadSink, "mipUploadSink");
        this.formatNegotiator = Objects.requireNonNull(formatNegotiator, "formatNegotiator");
    }

    /** Detaches GPU pool management during shutdown so closed Vulkan handles are never referenced. */
    public synchronized void detachGpuBackend() {
        this.poolManager = null;
        this.mipUploadSink = null;
    }

    /** Returns whether {@code width x height} is power-of-two and within Tier A pooling bounds. */
    public static boolean isTierAEligibleDimensions(int width, int height) {
        return width >= MIN_TIER_A_DIM && width <= MAX_TIER_A_DIM
                && height >= MIN_TIER_A_DIM && height <= MAX_TIER_A_DIM
                && (width & (width - 1)) == 0
                && (height & (height - 1)) == 0;
    }

    /** Returns {@code true} if {@code path} is a LabPBR/OptiFine sidecar map ({@code _n/_s/_e.png}). */
    public static boolean isLabPbrSidecarPath(String path) {
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith("_n.png") || lower.endsWith("_s.png") || lower.endsWith("_e.png");
    }

    /**
     * Checks whether all 4 corners of an affine quad UV footprint stay within single-sprite atlas
     * bounds {@code [sU0..sU1, sV0..sV1]}. Escaping UVs automatically fall back to Tier B.
     */
    public static boolean isUvInsideSingleSpriteBounds(
            float u0, float v0, float duU, float dvU, float duV, float dvV,
            float sU0, float sV0, float sU1, float sV1) {
        float minU = Math.min(sU0, sU1) - UV_BOUNDS_EPSILON;
        float maxU = Math.max(sU0, sU1) + UV_BOUNDS_EPSILON;
        float minV = Math.min(sV0, sV1) - UV_BOUNDS_EPSILON;
        float maxV = Math.max(sV0, sV1) + UV_BOUNDS_EPSILON;
        float[] us = {u0, u0 + duU, u0 + duV, u0 + duU + duV};
        float[] vs = {v0, v0 + dvU, v0 + dvV, v0 + dvU + dvV};
        for (int i = 0; i < 4; i++) {
            if (us[i] < minU || us[i] > maxU || vs[i] < minV || vs[i] > maxV) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean isEnabled() {
        return !closed;
    }

    @Override
    public boolean registerSprite(SpriteRegistration registration) {
        Objects.requireNonNull(registration, "registration");
        if (closed || !isTierAEligibleDimensions(registration.width(), registration.height())) {
            return false;
        }
        modRegistrations.put(registration.key(), registration);
        boolean isCutout = hasPartialAlpha(registration.rgba8Pixels());
        SpriteCompileInput input = SpriteCompileInput.fromRegistration(registration, isCutout, null);
        return submitSpriteForTierA(input) != null;
    }

    @Override
    public boolean isRegistered(String key) {
        return key != null && (modRegistrations.containsKey(key)
                || promotedSprites.containsKey(key)
                || prewarmedArtifacts.containsKey(key));
    }

    /** Returns the number of block sprites pre-cached in memory/disk for the active reload generation. */
    public int prewarmedCount() {
        return prewarmedArtifacts.size();
    }

    /**
     * Parallel batch pre-encoding executed during resource-pack loading so eligible block sprites
     * are KTX2-encoded and persisted to disk before gameplay starts (warm reloads hit disk cache).
     */
    public PrewarmSummary prewarmFromResourceManager(ResourceManager resourceManager) {
        if (closed || resourceManager == null) {
            return new PrewarmSummary(0, 0, 0, 0, 0, 0, 0L);
        }
        long startNanos = System.nanoTime();
        Map<Identifier, Resource> resources = resourceManager.listResources(
                "textures/block", id -> id.getPath().endsWith(".png"));
        List<SpriteCompileInput> inputs = new ArrayList<>();
        int skippedSidecars = 0;
        int skippedIneligible = 0;

        for (Map.Entry<Identifier, Resource> entry : resources.entrySet()) {
            Identifier id = entry.getKey();
            String path = id.getPath();
            if (isLabPbrSidecarPath(path)) {
                skippedSidecars++;
                continue;
            }
            SpriteCompileInput parsed = decodeResourceSprite(resourceManager, id, entry.getValue());
            if (parsed == null) {
                skippedIneligible++;
                continue;
            }
            inputs.add(parsed);
        }

        PrewarmSummary summary = compilePrewarmBatch(inputs, resources.size(), skippedSidecars, skippedIneligible, startNanos);
        LOGGER.info(
                "VoxelC Tier A pre-cache complete: {}/{} block sprites cached (hits={}, encoded={}, skippedSidecars={}, skippedIneligible={}, threads={}) in {} ms.",
                summary.prewarmedCount(), summary.totalDiscovered(),
                summary.cacheHits(), summary.freshlyEncoded(),
                summary.skippedSidecars(), summary.skippedIneligible(), workerThreads, summary.elapsedMs());
        return summary;
    }

    /** Pre-encodes an explicit batch of {@link SpriteCompileInput}s synchronously across worker threads. */
    public PrewarmSummary prewarmBatch(List<SpriteCompileInput> inputs) {
        Objects.requireNonNull(inputs, "inputs");
        long startNanos = System.nanoTime();
        List<SpriteCompileInput> eligible = new ArrayList<>(inputs.size());
        int skipped = 0;
        for (SpriteCompileInput in : inputs) {
            if (in != null && isTierAEligibleDimensions(in.width(), in.height())) {
                if (in.mcmetaBytes().length > 0) {
                    animSpecsByKey.put(in.spriteKey(), SpriteMcmetaAnimationSpec.parse(in.mcmetaBytes(), in.animFrames()));
                }
                eligible.add(in);
            } else {
                skipped++;
            }
        }
        return compilePrewarmBatch(eligible, inputs.size(), 0, skipped, startNanos);
    }

    private PrewarmSummary compilePrewarmBatch(
            List<SpriteCompileInput> inputs,
            int totalDiscovered,
            int skippedSidecars,
            int skippedIneligible,
            long startNanos) {
        AsyncTextureCompiler activeCompiler = this.compiler;
        if (activeCompiler == null || inputs.isEmpty()) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new PrewarmSummary(totalDiscovered, 0, 0, 0, skippedSidecars, skippedIneligible, elapsedMs);
        }
        long gen = reloadGeneration.get();
        List<CompiledTextureArtifact> compiled = activeCompiler.compileBatchAndWait(inputs);
        int hits = 0;
        int encoded = 0;
        for (CompiledTextureArtifact artifact : compiled) {
            if (artifact.cacheHit()) {
                hits++;
            } else {
                encoded++;
            }
            prewarmedArtifacts.put(artifact.spriteKey(), artifact);
            submittedGenerationByKey.put(artifact.spriteKey(), gen);
        }
        long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        return new PrewarmSummary(
                totalDiscovered, compiled.size(), hits, encoded, skippedSidecars, skippedIneligible, elapsedMs);
    }

    private SpriteCompileInput decodeResourceSprite(
            ResourceManager resourceManager, Identifier pngId, Resource pngResource) {
        try (InputStream in = pngResource.open()) {
            BufferedImage img = ImageIO.read(in);
            if (img == null) {
                return null;
            }
            int imgW = img.getWidth();
            int imgH = img.getHeight();
            if (imgW <= 0 || imgH <= 0) {
                return null;
            }
            byte[] mcmetaBytes = readOptionalMcmeta(resourceManager, pngId);
            int rawAnimGuess = (mcmetaBytes != null && imgH >= imgW && (imgH % imgW) == 0) ? (imgH / imgW) : 1;
            SpriteMcmetaAnimationSpec spec = SpriteMcmetaAnimationSpec.parse(mcmetaBytes, rawAnimGuess);

            int frameW = spec.isAnimated() && spec.frameWidthOverride() > 0 ? spec.frameWidthOverride() : imgW;
            int frameH = spec.isAnimated()
                    ? (spec.frameHeightOverride() > 0 ? spec.frameHeightOverride() : frameW)
                    : imgH;
            if (!isTierAEligibleDimensions(frameW, frameH) || imgW < frameW || imgH < frameH) {
                return null;
            }
            int animFrames = spec.isAnimated() ? Math.max(1, imgH / frameH) : 1;
            if (spec.isAnimated()) {
                spec = SpriteMcmetaAnimationSpec.parse(mcmetaBytes, animFrames);
            }
            String spriteKey = toSpriteKey(pngId);
            if (spec.isAnimated()) {
                animSpecsByKey.put(spriteKey, spec);
            }

            int totalH = animFrames * frameH;
            byte[] rgba = new byte[frameW * totalH * 4];
            int outIdx = 0;
            boolean cutout = false;
            for (int y = 0; y < totalH; y++) {
                for (int x = 0; x < frameW; x++) {
                    int argb = img.getRGB(x, y);
                    int a = (argb >>> 24) & 0xFF;
                    if (a < 255) {
                        cutout = true;
                    }
                    rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                    rgba[outIdx++] = (byte) (argb & 0xFF);
                    rgba[outIdx++] = (byte) a;
                }
            }
            return new SpriteCompileInput(spriteKey, frameW, frameH, animFrames, rgba, mcmetaBytes, cutout, null);
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static byte[] readOptionalMcmeta(ResourceManager resourceManager, Identifier pngId) {
        Identifier mcmetaId = Identifier.fromNamespaceAndPath(pngId.getNamespace(), pngId.getPath() + ".mcmeta");
        try {
            Optional<Resource> res = resourceManager.getResource(mcmetaId);
            if (res.isEmpty()) {
                return null;
            }
            try (InputStream in = res.get().open()) {
                return in.readAllBytes();
            }
        } catch (IOException _) {
            return null;
        }
    }

    private static String toSpriteKey(Identifier pngId) {
        String p = pngId.getPath();
        if (p.startsWith("textures/")) {
            p = p.substring("textures/".length());
        }
        if (p.endsWith(".png")) {
            p = p.substring(0, p.length() - 4);
        }
        return pngId.getNamespace() + ":" + p;
    }

    /**
     * Submits a sprite for non-blocking progressive Tier A KTX2 encoding. Returns {@code null} if
     * the sprite is ineligible (e.g., non-PoT dimensions), signaling automatic Tier B fallback.
     */
    public CompletableFuture<CompiledTextureArtifact> submitSpriteForTierA(SpriteCompileInput input) {
        Objects.requireNonNull(input, "input");
        if (closed || !isTierAEligibleDimensions(input.width(), input.height())) {
            return null;
        }
        long gen = reloadGeneration.get();
        String key = input.spriteKey();
        if (promotedSprites.containsKey(key)) {
            return null;
        }
        CompiledTextureArtifact prewarmed = prewarmedArtifacts.get(key);
        if (prewarmed != null) {
            readyPrewarmQueue.add(prewarmed);
            return CompletableFuture.completedFuture(prewarmed);
        }
        if (!streamingCompilationEnabled) {
            return null;
        }
        if (input.mcmetaBytes().length > 0) {
            animSpecsByKey.putIfAbsent(key, SpriteMcmetaAnimationSpec.parse(input.mcmetaBytes(), input.animFrames()));
        }
        Long prevGen = submittedGenerationByKey.putIfAbsent(key, gen);
        if (prevGen != null && prevGen == gen) {
            return pendingFutures.get(key);
        }
        submittedGenerationByKey.put(key, gen);
        AsyncTextureCompiler activeCompiler = this.compiler;
        if (activeCompiler == null) {
            return null;
        }
        CompletableFuture<CompiledTextureArtifact> future = activeCompiler.submitProgressive(input);
        pendingFutures.put(key, future);
        future.whenComplete((_, _) -> pendingFutures.remove(key, future));
        return future;
    }

    /**
     * Resolves the current {@link PackedTextureHandle} for {@code spriteKey}: returns Tier A when
     * promoted and UV-contained, otherwise falls back cleanly to Tier B {@code uBlockAtlas}.
     */
    public PackedTextureHandle resolveHandleForSprite(String spriteKey, boolean uvInsideSingleSpriteBounds) {
        if (!uvInsideSingleSpriteBounds || spriteKey == null) {
            return PackedTextureHandle.blockAtlas();
        }
        PromotedSprite promoted = promotedSprites.get(spriteKey);
        return promoted != null ? promoted.colorHandle() : PackedTextureHandle.blockAtlas();
    }

    /** Returns the promoted Tier A metadata for {@code spriteKey}, or {@code null} if still Tier B. */
    public PromotedSprite promotedSprite(String spriteKey) {
        return spriteKey != null ? promotedSprites.get(spriteKey) : null;
    }

    /**
     * Associates a {@link BlockMaterialRegistry} entry and its variant indices with {@code spriteKey}
     * so Stage-0 drain atomically promotes them from Tier B to Tier A once encoding completes.
     */
    public void bindMaterialToSprite(String spriteKey, int materialId, int[] variantIndices) {
        if (spriteKey == null || materialId <= 0 || variantIndices == null) {
            return;
        }
        int[] copy = variantIndices.clone();
        materialBindingsByKey.computeIfAbsent(spriteKey, _ -> java.util.Collections.synchronizedList(new ArrayList<>()))
                .add(new MaterialSpriteBinding(materialId, copy));
    }

    /**
     * Ingests a live Minecraft {@link TextureAtlasSprite} non-blockingly for Tier A pooling and
     * binds {@code (materialId, variantIndices)} for atomic Stage-0 promotion (or immediate
     * promotion if already resident in Tier A). Ineligible/non-PoT sprites safely remain on Tier B.
     */
    public void ingestAtlasSprite(
            TextureAtlasSprite sprite,
            int materialId,
            int[] variantIndices,
            boolean isCutout,
            BlockMaterialRegistry blockMaterials) {
        if (closed || sprite == null || sprite.contents() == null || materialId <= 0) {
            return;
        }
        SpriteContents contents = sprite.contents();
        String key = contents.name().toString();
        int width = contents.width();
        int height = contents.height();
        if (!isTierAEligibleDimensions(width, height)) {
            return;
        }
        bindMaterialToSprite(key, materialId, variantIndices);
        PromotedSprite existing = promotedSprites.get(key);
        if (existing != null) {
            if (blockMaterials != null) {
                blockMaterials.upgradeMaterialToTierA(
                        materialId, variantIndices,
                        existing.colorHandle(), existing.alphaHandle(),
                        existing.animSlot(), existing.macroMaskId());
            }
            return;
        }
        CompiledTextureArtifact prewarmed = prewarmedArtifacts.get(key);
        if (prewarmed != null) {
            readyPrewarmQueue.add(prewarmed);
            return;
        }
        if (!streamingCompilationEnabled) {
            return;
        }
        long gen = reloadGeneration.get();
        Long submitted = submittedGenerationByKey.get(key);
        if (submitted != null && submitted == gen) {
            return;
        }
        byte[] rgba = extractSpriteRgba8(contents, width, height);
        if (rgba == null) {
            return;
        }
        int frameBytes = width * height * 4;
        int animFrames = Math.max(1, rgba.length / frameBytes);
        boolean effectiveCutout = isCutout || hasPartialAlpha(rgba);
        submitSpriteForTierA(new SpriteCompileInput(
                key, width, height, animFrames, rgba, null, effectiveCutout, null));
    }

    private static byte[] extractSpriteRgba8(SpriteContents contents, int frameW, int frameH) {
        if (ORIGINAL_IMAGE_FIELD == null) {
            return null;
        }
        try {
            if (!(ORIGINAL_IMAGE_FIELD.get(contents) instanceof NativeImage img)) {
                return null;
            }
            int imgW = img.getWidth();
            int imgH = img.getHeight();
            if (imgW < frameW || imgH < frameH) {
                return null;
            }
            int animFrames = Math.max(1, imgH / frameH);
            int totalHeight = animFrames * frameH;
            byte[] rgba = new byte[frameW * totalHeight * 4];
            int outIdx = 0;
            for (int y = 0; y < totalHeight; y++) {
                for (int x = 0; x < frameW; x++) {
                    int argb = img.getPixel(x, y);
                    rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                    rgba[outIdx++] = (byte) (argb & 0xFF);
                    rgba[outIdx++] = (byte) ((argb >>> 24) & 0xFF);
                }
            }
            return rgba;
        } catch (Throwable _) {
            return null;
        }
    }

    /**
     * Stage-0 frame-boundary drain: transcodes prewarmed and completed KTX2 artifacts to native GPU
     * UNORM LDR color + alpha formats, allocates Tier A array pool layers, enqueues batched mip
     * uploads, registers prebaked macro-masks and Plan-A animation slots, and atomically upgrades
     * bound {@link BlockMaterialRegistry} entries.
     */
    public synchronized int drainAndPromoteAtStage0(
            long frameIndex,
            int maxPromotions,
            BlockMaterialRegistry blockMaterials,
            MacroMaskRegistry macroMaskRegistry,
            DynamicAnimRegistry dynamicAnimRegistry) {
        AsyncTextureCompiler activeCompiler = this.compiler;
        TierATextureArrayPoolManager activePools = this.poolManager;
        TierAMipUploadSink activeSink = this.mipUploadSink;
        if (closed || activeCompiler == null || activePools == null || activeSink == null || maxPromotions <= 0) {
            return 0;
        }
        activePools.setCurrentFrame(frameIndex);
        long currentGen = reloadGeneration.get();
        List<CompiledTextureArtifact> ready = new ArrayList<>(Math.min(maxPromotions, 32));
        while (ready.size() < maxPromotions) {
            CompiledTextureArtifact prewarmed = readyPrewarmQueue.poll();
            if (prewarmed == null) {
                break;
            }
            ready.add(prewarmed);
        }
        int remaining = maxPromotions - ready.size();
        if (remaining > 0) {
            ready.addAll(activeCompiler.drainCompleted(remaining));
        }

        int promotedCount = 0;
        for (CompiledTextureArtifact artifact : ready) {
            Long gen = submittedGenerationByKey.get(artifact.spriteKey());
            if (gen == null || gen != currentGen) {
                continue;
            }
            if (promoteSingleArtifact(
                    artifact, activePools, activeSink, blockMaterials, macroMaskRegistry, dynamicAnimRegistry)) {
                promotedCount++;
            }
        }
        return promotedCount;
    }

    private boolean promoteSingleArtifact(
            CompiledTextureArtifact artifact,
            TierATextureArrayPoolManager activePools,
            TierAMipUploadSink activeSink,
            BlockMaterialRegistry blockMaterials,
            MacroMaskRegistry macroMaskRegistry,
            DynamicAnimRegistry dynamicAnimRegistry) {
        String key = artifact.spriteKey();
        if (promotedSprites.containsKey(key)) {
            return false;
        }
        GpuTextureFormatNegotiator neg = this.formatNegotiator;
        int semanticColorVkFormat = neg.negotiateColorFormat(artifact.effectiveRule().colorProfile());
        // VoxelC's vanilla-parity LDR pipeline samples sRGB-encoded UNORM values (matching uBlockAtlas)
        // and writes UNORM directly to uOutColor without linear->sRGB output encoding.
        int poolColorVkFormat = GpuTextureFormatNegotiator.toUnormColorFormat(semanticColorVkFormat);
        TextureTranscodeTarget colorTarget = TextureTranscodeTarget.fromVkFormat(semanticColorVkFormat);
        TranscodedTexture colorTex = Ktx2TextureCodec.transcode(artifact.colorKtx2(), colorTarget);

        Optional<TierATextureArrayPoolManager.LayerAllocation> colorAllocOpt = activePools.tryAllocateLayers(
                TierATextureArrayPoolManager.PoolKind.COLOR,
                colorTex.baseWidth(), colorTex.baseHeight(), poolColorVkFormat, colorTex.layerCount());
        if (colorAllocOpt.isEmpty()) {
            return false;
        }
        TierATextureArrayPoolManager.LayerAllocation colorAlloc = colorAllocOpt.get();

        PackedTextureHandle alphaHandle = PackedTextureHandle.alphaNone();
        TierATextureArrayPoolManager.LayerAllocation alphaAlloc = null;
        TranscodedTexture alphaTex = null;
        byte[] alphaKtx2 = artifact.alphaKtx2();
        if (alphaKtx2 != null) {
            int alphaVkFormat = neg.negotiateAlphaFormat(artifact.effectiveRule().alphaProfile());
            TextureTranscodeTarget alphaTarget = TextureTranscodeTarget.fromVkFormat(alphaVkFormat);
            alphaTex = Ktx2TextureCodec.transcode(alphaKtx2, alphaTarget);
            Optional<TierATextureArrayPoolManager.LayerAllocation> alphaAllocOpt = activePools.tryAllocateLayers(
                    TierATextureArrayPoolManager.PoolKind.ALPHA,
                    alphaTex.baseWidth(), alphaTex.baseHeight(), alphaVkFormat, alphaTex.layerCount());
            if (alphaAllocOpt.isEmpty()) {
                activePools.releaseLayers(TierATextureArrayPoolManager.PoolKind.COLOR, colorAlloc);
                return false;
            }
            alphaAlloc = alphaAllocOpt.get();
            alphaHandle = alphaAlloc.textureHandle();
        }

        enqueueTranscodedTexture(activePools, activeSink, TierATextureArrayPoolManager.PoolKind.COLOR, colorAlloc, colorTex);
        if (alphaAlloc != null && alphaTex != null) {
            enqueueTranscodedTexture(activePools, activeSink, TierATextureArrayPoolManager.PoolKind.ALPHA, alphaAlloc, alphaTex);
        }

        int macroMaskId = registerMacroMask(artifact, macroMaskRegistry);
        int animSlot = registerAnimationSlot(artifact, dynamicAnimRegistry);
        PromotedSprite promoted = new PromotedSprite(
                colorAlloc.textureHandle(), alphaHandle, animSlot, macroMaskId,
                artifact.animFrames(), artifact.width(), artifact.height());
        promotedSprites.put(key, promoted);

        applyBindings(key, promoted, blockMaterials);
        return true;
    }

    private static void enqueueTranscodedTexture(
            TierATextureArrayPoolManager pools,
            TierAMipUploadSink sink,
            TierATextureArrayPoolManager.PoolKind kind,
            TierATextureArrayPoolManager.LayerAllocation alloc,
            TranscodedTexture tex) {
        TierATextureArrayPoolManager.PoolGpuHandle poolGpu = pools.poolHandle(kind, alloc.poolId());
        if (poolGpu == null) {
            return;
        }
        for (int layer = 0; layer < tex.layerCount(); layer++) {
            for (int mip = 0; mip < tex.mipLevels(); mip++) {
                TranscodedMip sub = tex.mip(layer, mip);
                sink.enqueueLayerMipUpload(
                        poolGpu.imageHandle(),
                        alloc.baseLayer() + layer,
                        sub.mipLevel(),
                        sub.width(),
                        sub.height(),
                        ByteBuffer.wrap(sub.bytes()));
            }
        }
    }

    private static int registerMacroMask(CompiledTextureArtifact artifact, MacroMaskRegistry macroMaskRegistry) {
        BakedMacroMask mask = artifact.macroMask();
        if (mask == null || macroMaskRegistry == null) {
            return 0;
        }
        MacroMaskHeaderLayout.MacroMaskEntry temp = new MacroMaskHeaderLayout.MacroMaskEntry(
                new MacroMaskHeaderLayout.MacroMaskHeader(0, mask.gridW(), mask.gridH(), mask.maxMipThreshold()),
                mask.words());
        int alphaCutoffMode = artifact.effectiveRule().alphaCutoff() <= 0.25f
                ? GeneralQuadLayout.ALPHA_CUTOFF_0_1
                : GeneralQuadLayout.ALPHA_CUTOFF_0_5;
        synchronized (macroMaskRegistry) {
            return macroMaskRegistry.registerPrebaked(
                    artifact.spriteKey(), alphaCutoffMode, mask.gridW(), mask.gridH(),
                    mask.maxMipThreshold(), mask.words(), temp.opaqueRatio());
        }
    }

    private int registerAnimationSlot(CompiledTextureArtifact artifact, DynamicAnimRegistry dynamicAnimRegistry) {
        if (artifact.animFrames() <= 1 || dynamicAnimRegistry == null) {
            return 0;
        }
        SpriteMcmetaAnimationSpec spec = animSpecsByKey.computeIfAbsent(
                artifact.spriteKey(), _ -> SpriteMcmetaAnimationSpec.defaultSequential(artifact.animFrames()));
        DynamicAnimFrameLayout.DynamicAnimFrame initial = spec.evaluateAt(0.0f);
        int slot;
        synchronized (dynamicAnimRegistry) {
            slot = dynamicAnimRegistry.register(artifact.spriteKey(), initial);
        }
        animatedSprites.put(artifact.spriteKey(), new AnimatedTierASprite(artifact.spriteKey(), slot, spec));
        return slot;
    }

    private void applyBindings(String key, PromotedSprite promoted, BlockMaterialRegistry blockMaterials) {
        if (blockMaterials == null) {
            return;
        }
        List<MaterialSpriteBinding> bindings = materialBindingsByKey.get(key);
        if (bindings == null) {
            return;
        }
        synchronized (bindings) {
            for (MaterialSpriteBinding b : bindings) {
                blockMaterials.upgradeMaterialToTierA(
                        b.materialId(), b.variantIndices(),
                        promoted.colorHandle(), promoted.alphaHandle(),
                        promoted.animSlot(), promoted.macroMaskId());
            }
        }
    }

    /** Advances all active Tier A animated sprites in {@link DynamicAnimRegistry} via Plan A layer mode. */
    public void advanceAnimations(float elapsedSeconds, DynamicAnimRegistry dynamicAnimRegistry) {
        if (closed || dynamicAnimRegistry == null || animatedSprites.isEmpty()) {
            return;
        }
        synchronized (dynamicAnimRegistry) {
            for (AnimatedTierASprite anim : animatedSprites.values()) {
                dynamicAnimRegistry.updateFrame(anim.animSlot(), anim.spec().evaluateAt(elapsedSeconds));
            }
        }
    }

    /**
     * Preserves resource-pack-scoped Tier A pools and promoted sprites on world unload / dimension
     * switch (never retiring Tier A GPU pools outside resource-pack reloads).
     */
    public void onWorldUnload() {
        // Intentionally preserve Tier A resource-pack pools across world switches.
    }

    /**
     * Retires old Tier A pools, reloads 3-tier JSON texture rules, clears pack-scoped sprite state,
     * prunes orphaned cache generations, runs parallel batch pre-caching of all eligible block
     * sprites from {@code resourceManager}, and re-submits explicitly registered mod sprites.
     */
    public synchronized void onResourceReload(long frameIndex, ResourceManager resourceManager, Path userRulesPath) {
        if (closed) {
            return;
        }
        reloadGeneration.incrementAndGet();
        promotedSprites.clear();
        prewarmedArtifacts.clear();
        animSpecsByKey.clear();
        readyPrewarmQueue.clear();
        submittedGenerationByKey.clear();
        materialBindingsByKey.clear();
        animatedSprites.clear();
        pendingFutures.clear();

        TierATextureArrayPoolManager activePools = this.poolManager;
        if (activePools != null) {
            activePools.resetOnResourceReload(frameIndex);
        }

        TextureRuleConfig rules = loadRulesConfig(resourceManager, userRulesPath);
        initCompiler(rules, DEFAULT_PACK_SCOPE);

        if (resourceManager != null) {
            prewarmFromResourceManager(resourceManager);
        }

        for (SpriteRegistration reg : modRegistrations.values()) {
            boolean isCutout = hasPartialAlpha(reg.rgba8Pixels());
            submitSpriteForTierA(SpriteCompileInput.fromRegistration(reg, isCutout, null));
        }

        PackTextureDiskCache activeCache = this.diskCache;
        if (activeCache != null) {
            try {
                if (resourceManager != null) {
                    activeCache.pruneOrphans(ORPHAN_GC_LAUNCH_WINDOW);
                } else {
                    activeCache.flushManifest();
                }
            } catch (RuntimeException ex) {
                LOGGER.warn("VoxelC Tier A disk cache manifest/prune skipped: {}", ex.getMessage());
            }
        }
    }

    private static TextureRuleConfig loadRulesConfig(ResourceManager resourceManager, Path userRulesPath) {
        if (userRulesPath != null && Files.isRegularFile(userRulesPath)) {
            try {
                return TextureRuleConfig.parseJsonOrDefault(Files.readString(userRulesPath, StandardCharsets.UTF_8));
            } catch (IOException ex) {
                LOGGER.warn("Failed reading user texture rules {}: {}", userRulesPath, ex.getMessage());
            }
        }
        if (resourceManager != null) {
            try {
                Optional<Resource> res = resourceManager.getResource(PACK_RULES_RESOURCE);
                if (res.isPresent()) {
                    try (InputStream in = res.get().open()) {
                        return TextureRuleConfig.parseJsonOrDefault(
                                new String(in.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ex) {
                LOGGER.warn("Failed reading pack texture rules {}: {}", PACK_RULES_RESOURCE, ex.getMessage());
            }
        }
        return TextureRuleConfig.defaults();
    }

    private static boolean hasPartialAlpha(byte[] rgba8) {
        for (int i = 3; i < rgba8.length; i += 4) {
            if ((rgba8[i] & 0xFF) < 255) {
                return true;
            }
        }
        return false;
    }

    /** Waits for currently in-flight background texture compilations (package-private test helper). */
    void awaitPendingForTest(long timeout, TimeUnit unit) throws Exception {
        for (CompletableFuture<CompiledTextureArtifact> f : List.copyOf(pendingFutures.values())) {
            f.get(timeout, unit);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        detachGpuBackend();
        PackTextureDiskCache activeCache = this.diskCache;
        if (activeCache != null) {
            try {
                activeCache.flushManifest();
            } catch (RuntimeException ex) {
                LOGGER.warn("VoxelC Tier A disk cache manifest flush skipped: {}", ex.getMessage());
            }
        }
        AsyncTextureCompiler activeCompiler = this.compiler;
        this.compiler = null;
        if (activeCompiler != null) {
            activeCompiler.close();
        }
        promotedSprites.clear();
        prewarmedArtifacts.clear();
        animSpecsByKey.clear();
        readyPrewarmQueue.clear();
        submittedGenerationByKey.clear();
        materialBindingsByKey.clear();
        animatedSprites.clear();
        pendingFutures.clear();
    }
}
