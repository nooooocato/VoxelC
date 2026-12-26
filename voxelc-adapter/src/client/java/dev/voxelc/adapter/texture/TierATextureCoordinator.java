package dev.voxelc.adapter.texture;

import dev.voxelc.adapter.lod.FenceLod1SpriteBaker;
import dev.voxelc.adapter.world.BlockMaterialRegistry;
import dev.voxelc.api.SpriteRegistration;
import dev.voxelc.api.TextureRegistryApi;
import dev.voxelc.api.contract.PackedTextureHandle;
import dev.voxelc.core.layout.DynamicAnimFrameLayout;
import dev.voxelc.core.layout.MacroMaskHeaderLayout;
import dev.voxelc.core.material.DynamicAnimRegistry;
import dev.voxelc.core.material.GpuTextureFormatNegotiator;
import dev.voxelc.core.material.MacroMaskRegistry;
import dev.voxelc.core.material.TierATextureArrayPoolManager;
import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.texture.cache.AsyncTextureCompiler;
import dev.voxelc.texture.cache.CompiledTextureArtifact;
import dev.voxelc.texture.cache.PackTextureDiskCache;
import dev.voxelc.texture.cache.SpriteCompileInput;
import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.codec.TextureTranscodeTarget;
import dev.voxelc.texture.codec.TranscodedMip;
import dev.voxelc.texture.codec.TranscodedTexture;
import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.rule.ResolvedTextureRule;
import dev.voxelc.texture.rule.TextureRuleConfig;
import dev.voxelc.texture.rule.TextureRuleResolver;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
    private static final byte[] EMPTY_BYTES = new byte[0];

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
            int height) {}

    /** Summary of one resource-pack load batch pre-cache pass. */
    public record PrewarmSummary(
            int totalDiscovered,
            int prewarmedCount,
            int cacheHits,
            int freshlyEncoded,
            int skippedSidecars,
            int skippedIneligible,
            long elapsedMs) {}

    /**
     * Off-main-thread prepared reload snapshot produced by {@link #prepareResourceReload} on
     * Minecraft's {@code backgroundExecutor} and swapped atomically in {@link
     * #applyPreparedResourceReload}. Implements {@link AutoCloseable} so abandoned or cancelled
     * reload futures cleanly close their worker thread pool without leaking threads.
     */
    public static final class PreparedReload implements AutoCloseable {
        private static final PrewarmSummary EMPTY_SUMMARY =
                new PrewarmSummary(0, 0, 0, 0, 0, 0, 0L);

        final long prepareGen;
        final PackTextureDiskCache diskCache;
        final AsyncTextureCompiler compiler;
        final Map<String, CompiledTextureArtifact> artifacts;
        final Map<String, SpriteMcmetaAnimationSpec> animSpecs;
        private final PrewarmSummary summary;
        private final AtomicBoolean ownershipClaimedOrClosed = new AtomicBoolean(false);

        PreparedReload(
                long prepareGen,
                PackTextureDiskCache diskCache,
                AsyncTextureCompiler compiler,
                Map<String, CompiledTextureArtifact> artifacts,
                Map<String, SpriteMcmetaAnimationSpec> animSpecs,
                PrewarmSummary summary) {
            this.prepareGen = prepareGen;
            this.diskCache = diskCache;
            this.compiler = compiler;
            this.artifacts = artifacts;
            this.animSpecs = animSpecs;
            this.summary = summary;
        }

        /** Returns a zero-thread, zero-compiler, zero-disk-cache no-op {@link PreparedReload}. */
        public static PreparedReload emptyNoOp() {
            return new PreparedReload(0L, null, null, Map.of(), Map.of(), EMPTY_SUMMARY);
        }

        /** Returns the pre-cache statistics gathered during the off-thread prepare phase. */
        public PrewarmSummary summary() {
            return summary;
        }

        boolean claimOwnership() {
            return ownershipClaimedOrClosed.compareAndSet(false, true);
        }

        @Override
        public void close() {
            if (ownershipClaimedOrClosed.compareAndSet(false, true) && compiler != null) {
                compiler.close();
            }
        }
    }

    private record MaterialSpriteBinding(int materialId, int[] variantIndices) {}

    private record AnimatedTierASprite(
            String spriteKey, int animSlot, SpriteMcmetaAnimationSpec spec) {}

    private record SpritePrepareOutcome(
            CompiledTextureArtifact artifact,
            SpriteMcmetaAnimationSpec animSpec,
            boolean skippedIneligible) {
        static SpritePrepareOutcome ineligible() {
            return new SpritePrepareOutcome(null, null, true);
        }
    }

    private final Path cacheRootDir;
    private final int workerThreads;
    private final AtomicLong reloadGeneration = new AtomicLong(1L);
    private final AtomicLong prepareGeneration = new AtomicLong(0L);
    private final AtomicBoolean launchGenerationCounted = new AtomicBoolean(false);
    private final AtomicBoolean fatalLinkageDisabled = new AtomicBoolean(false);
    private final Map<String, SpriteRegistration> modRegistrations = new ConcurrentHashMap<>();
    private final Map<String, Long> submittedGenerationByKey = new ConcurrentHashMap<>();
    private final Map<String, CompiledTextureArtifact> prewarmedArtifacts =
            new ConcurrentHashMap<>();
    private final Set<String> queuedPrewarmKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, SpriteMcmetaAnimationSpec> animSpecsByKey = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<CompiledTextureArtifact> readyPrewarmQueue =
            new ConcurrentLinkedQueue<>();
    private final Map<String, PromotedSprite> promotedSprites = new ConcurrentHashMap<>();
    private final Map<String, List<MaterialSpriteBinding>> materialBindingsByKey =
            new ConcurrentHashMap<>();
    private final Map<String, AnimatedTierASprite> animatedSprites = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<CompiledTextureArtifact>> pendingFutures =
            new ConcurrentHashMap<>();

    private volatile boolean streamingCompilationEnabled = true;
    private volatile Runnable pngDecodeObserver;
    private volatile PackTextureDiskCache diskCache;
    private volatile AsyncTextureCompiler compiler;
    private volatile TierATextureArrayPoolManager poolManager;
    private volatile TierAMipUploadSink mipUploadSink;
    private static final AnimatedTierASprite[] EMPTY_ANIMATED_SPRITES = new AnimatedTierASprite[0];
    private volatile AnimatedTierASprite[] animatedSpritesSnapshot = EMPTY_ANIMATED_SPRITES;
    private volatile GpuTextureFormatNegotiator formatNegotiator =
            new GpuTextureFormatNegotiator(
                    GpuTextureFormatNegotiator.CompressionCapabilities.UNCOMPRESSED);
    private volatile boolean closed;

    /**
     * Creates a coordinator using conservative default concurrency (3 threads) and {@code
     * cacheRootDir}.
     */
    public TierATextureCoordinator(Path cacheRootDir) {
        this(
                cacheRootDir,
                Math.min(
                        AsyncTextureCompiler.DEFAULT_WORKER_THREADS,
                        Math.max(1, Runtime.getRuntime().availableProcessors())));
    }

    /** Creates a coordinator with an explicit disk cache directory and worker thread count. */
    public TierATextureCoordinator(Path cacheRootDir, int workerThreads) {
        this.cacheRootDir =
                cacheRootDir != null
                        ? cacheRootDir.toAbsolutePath().normalize()
                        : Path.of(System.getProperty("java.io.tmpdir"), "voxelc-texture-cache")
                                .toAbsolutePath()
                                .normalize();
        this.workerThreads = Math.max(1, workerThreads);
    }

    private AsyncTextureCompiler ensureCompilerInitialized() {
        AsyncTextureCompiler active = this.compiler;
        if (active != null) {
            return active;
        }
        synchronized (this) {
            if (closed || fatalLinkageDisabled.get()) {
                return null;
            }
            if (this.compiler == null) {
                initCompiler(TextureRuleConfig.defaults(), DEFAULT_PACK_SCOPE);
            }
            return this.compiler;
        }
    }

    /**
     * Returns whether Tier A was permanently disabled for this session due to a fatal {@link
     * LinkageError}.
     */
    public boolean isFatalLinkageDisabled() {
        return fatalLinkageDisabled.get();
    }

    private void disableOnFatalLinkageError(Throwable error, String context) {
        Throwable root = TierAPrewarmCircuitBreaker.unwrap(error);
        if (fatalLinkageDisabled.compareAndSet(false, true)) {
            LOGGER.error(
                    "VoxelC Tier A permanently disabled due to fatal linkage error during {}; falling back to Tier B block atlas.",
                    context,
                    root);
        }
    }

    private PackTextureDiskCache createDiskCache(String packScope) {
        PackTextureDiskCache cache = new PackTextureDiskCache(cacheRootDir, packScope);
        if (launchGenerationCounted.compareAndSet(false, true)) {
            cache.beginLaunch();
        }
        return cache;
    }

    private synchronized void initCompiler(TextureRuleConfig rules, String packScope) {
        AsyncTextureCompiler prev = this.compiler;
        if (prev != null) {
            prev.close();
        }
        PackTextureDiskCache cache = createDiskCache(packScope);
        this.diskCache = cache;
        this.compiler =
                new AsyncTextureCompiler(cache, new TextureRuleResolver(rules), workerThreads);
    }

    /**
     * Enables or disables post-load streaming compilation (prewarmed cache entries still promote).
     */
    public void setStreamingCompilationEnabled(boolean enabled) {
        this.streamingCompilationEnabled = enabled;
    }

    /** Returns whether runtime streaming compilation for uncached sprites is enabled. */
    public boolean isStreamingCompilationEnabled() {
        return streamingCompilationEnabled;
    }

    /**
     * Attaches live GPU Tier A pool management, mip upload sink, and hardware format negotiator.
     */
    public synchronized void attachGpuBackend(
            TierATextureArrayPoolManager poolManager,
            TierAMipUploadSink mipUploadSink,
            GpuTextureFormatNegotiator formatNegotiator) {
        this.poolManager = Objects.requireNonNull(poolManager, "poolManager");
        this.mipUploadSink = Objects.requireNonNull(mipUploadSink, "mipUploadSink");
        this.formatNegotiator = Objects.requireNonNull(formatNegotiator, "formatNegotiator");
    }

    /**
     * Detaches GPU pool management during shutdown so closed Vulkan handles are never referenced.
     */
    public synchronized void detachGpuBackend() {
        this.poolManager = null;
        this.mipUploadSink = null;
    }

    /** Returns whether {@code width x height} is power-of-two and within Tier A pooling bounds. */
    public static boolean isTierAEligibleDimensions(int width, int height) {
        return width >= MIN_TIER_A_DIM
                && width <= MAX_TIER_A_DIM
                && height >= MIN_TIER_A_DIM
                && height <= MAX_TIER_A_DIM
                && (width & (width - 1)) == 0
                && (height & (height - 1)) == 0;
    }

    /**
     * Returns {@code true} if {@code path} is a LabPBR/OptiFine sidecar map ({@code _n/_s/_e.png}).
     */
    public static boolean isLabPbrSidecarPath(String path) {
        return ResourcePackSpriteDecoder.isLabPbrSidecarPath(path);
    }

    /**
     * Checks whether all 4 corners of an affine quad UV footprint stay within single-sprite atlas
     * bounds {@code [sU0..sU1, sV0..sV1]}. Escaping UVs automatically fall back to Tier B.
     */
    public static boolean isUvInsideSingleSpriteBounds(
            float u0,
            float v0,
            float duU,
            float dvU,
            float duV,
            float dvV,
            float sU0,
            float sV0,
            float sU1,
            float sV1) {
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
        return !closed && !fatalLinkageDisabled.get();
    }

    @Override
    public boolean registerSprite(SpriteRegistration registration) {
        Objects.requireNonNull(registration, "registration");
        if (closed
                || fatalLinkageDisabled.get()
                || !isTierAEligibleDimensions(registration.width(), registration.height())) {
            return false;
        }
        modRegistrations.put(registration.key(), registration);
        boolean isCutout =
                ResourcePackSpriteDecoder.isCutoutAlphaProfile(registration.rgba8Pixels());
        SpriteCompileInput input =
                SpriteCompileInput.fromRegistration(registration, isCutout, null);
        return submitSpriteForTierA(input) != null;
    }

    @Override
    public boolean isRegistered(String key) {
        return key != null
                && (modRegistrations.containsKey(key)
                        || promotedSprites.containsKey(key)
                        || prewarmedArtifacts.containsKey(key));
    }

    /**
     * Returns the number of block sprites pre-cached in memory/disk for the active reload
     * generation.
     */
    public int prewarmedCount() {
        return prewarmedArtifacts.size();
    }

    /**
     * Parallel batch pre-encoding executed during resource-pack loading so eligible block sprites
     * are KTX2-encoded and persisted to disk before gameplay starts (warm reloads hit disk cache
     * via compressed-PNG hash without invoking {@code ImageIO.read}).
     */
    public PrewarmSummary prewarmFromResourceManager(ResourceManager resourceManager) {
        if (closed || fatalLinkageDisabled.get() || resourceManager == null) {
            return PreparedReload.EMPTY_SUMMARY;
        }
        AsyncTextureCompiler activeCompiler = ensureCompilerInitialized();
        PackTextureDiskCache activeCache = this.diskCache;
        if (activeCache == null || activeCompiler == null) {
            return PreparedReload.EMPTY_SUMMARY;
        }
        long gen = reloadGeneration.get();
        Map<String, CompiledTextureArtifact> localArtifacts = new ConcurrentHashMap<>();
        TierAPrewarmCircuitBreaker breaker = new TierAPrewarmCircuitBreaker();
        PrewarmSummary summary =
                prewarmInto(
                        resourceManager,
                        activeCache,
                        activeCompiler,
                        localArtifacts,
                        animSpecsByKey,
                        0L,
                        breaker);
        if (breaker.isLinkageErrorTripped()) {
            fatalLinkageDisabled.set(true);
        }
        if (summary.freshlyEncoded() > 0) {
            activeCache.flushManifest();
        }
        prewarmedArtifacts.putAll(localArtifacts);
        for (String key : localArtifacts.keySet()) {
            submittedGenerationByKey.put(key, gen);
        }
        return summary;
    }

    /**
     * Off-main-thread resource reload preparation (intended for Minecraft's {@code
     * backgroundExecutor}). Discovers block PNGs, performs compressed-PNG-hash {@code index.txt}
     * lookups before any {@code ImageIO.read} decode, and compiles cache misses in bounded
     * low-priority batches without mutating live render-thread state. Aborts promptly if superseded
     * by a newer reload or closed.
     */
    public PreparedReload prepareResourceReload(
            ResourceManager resourceManager, Path userRulesPath) {
        if (closed || fatalLinkageDisabled.get()) {
            return PreparedReload.emptyNoOp();
        }
        // Only real ResourceManager reloads advance prepareGeneration; Stage-0 atlas-diff fallbacks
        // (resourceManager == null) must never invalidate an in-flight PreparableReloadListener
        // prepare.
        long myPrepareGen = resourceManager != null ? prepareGeneration.incrementAndGet() : 0L;
        TierAPrewarmCircuitBreaker breaker = new TierAPrewarmCircuitBreaker();
        AsyncTextureCompiler preparedCompiler = null;
        try {
            TextureRuleConfig rules =
                    ResourcePackSpriteDecoder.loadRulesConfig(resourceManager, userRulesPath);
            PackTextureDiskCache preparedCache = createDiskCache(DEFAULT_PACK_SCOPE);
            preparedCompiler =
                    new AsyncTextureCompiler(
                            preparedCache, new TextureRuleResolver(rules), workerThreads);
            Map<String, CompiledTextureArtifact> preparedArtifacts = new ConcurrentHashMap<>();
            Map<String, SpriteMcmetaAnimationSpec> preparedAnimSpecs = new ConcurrentHashMap<>();

            PrewarmSummary summary;
            if (resourceManager != null) {
                summary =
                        prewarmInto(
                                resourceManager,
                                preparedCache,
                                preparedCompiler,
                                preparedArtifacts,
                                preparedAnimSpecs,
                                myPrepareGen,
                                breaker);
            } else {
                summary = PreparedReload.EMPTY_SUMMARY;
            }
            if (breaker.isTripped() || isPrepareAborted(myPrepareGen)) {
                if (breaker.isLinkageErrorTripped()) {
                    fatalLinkageDisabled.set(true);
                }
                preparedCompiler.close();
                return PreparedReload.emptyNoOp();
            }
            persistOrPruneCache(preparedCache, resourceManager != null);
            return new PreparedReload(
                    myPrepareGen,
                    preparedCache,
                    preparedCompiler,
                    preparedArtifacts,
                    preparedAnimSpecs,
                    summary);
        } catch (Throwable t) {
            if (breaker.recordFailure(t)) {
                Throwable root = TierAPrewarmCircuitBreaker.unwrap(t);
                if (TierAPrewarmCircuitBreaker.isFatalLinkageError(root)) {
                    fatalLinkageDisabled.set(true);
                }
                LOGGER.error(
                        "VoxelC Tier A prepareResourceReload failed; falling back to Tier B block atlas.",
                        root);
            }
            if (preparedCompiler != null) {
                try {
                    preparedCompiler.close();
                } catch (Throwable _) {
                    // Best-effort compiler teardown on error path.
                }
            }
            return PreparedReload.emptyNoOp();
        }
    }

    private boolean isPrepareAborted(long expectedPrepareGen) {
        return closed
                || Thread.currentThread().isInterrupted()
                || (expectedPrepareGen > 0L && prepareGeneration.get() != expectedPrepareGen);
    }

    /**
     * Atomically applies an off-thread {@link PreparedReload} on {@code gameExecutor}, retiring old
     * Tier A GPU pools, swapping prepared artifacts/animation specs, and re-submitting mod sprites.
     * Stale or cancelled {@link PreparedReload} instances are closed and ignored safely.
     *
     * @return {@code true} if applied, {@code false} if skipped as closed/stale/duplicate
     */
    public synchronized boolean applyPreparedResourceReload(
            long frameIndex, PreparedReload prepared) {
        if (prepared == null) {
            return false;
        }
        boolean stale = prepared.prepareGen > 0L && prepared.prepareGen != prepareGeneration.get();
        if (closed || stale || prepared.compiler == null || !prepared.claimOwnership()) {
            prepared.close();
            return false;
        }
        long gen = reloadGeneration.incrementAndGet();
        promotedSprites.clear();
        prewarmedArtifacts.clear();
        queuedPrewarmKeys.clear();
        animSpecsByKey.clear();
        readyPrewarmQueue.clear();
        submittedGenerationByKey.clear();
        materialBindingsByKey.clear();
        animatedSprites.clear();
        animatedSpritesSnapshot = EMPTY_ANIMATED_SPRITES;
        pendingFutures.clear();

        TierATextureArrayPoolManager activePools = this.poolManager;
        if (activePools != null) {
            activePools.resetOnResourceReload(frameIndex);
        }

        AsyncTextureCompiler prevCompiler = this.compiler;
        this.diskCache = prepared.diskCache;
        this.compiler = prepared.compiler;
        if (prevCompiler != null) {
            prevCompiler.close();
        }

        prewarmedArtifacts.putAll(prepared.artifacts);
        animSpecsByKey.putAll(prepared.animSpecs);
        for (String key : prepared.artifacts.keySet()) {
            submittedGenerationByKey.put(key, gen);
        }

        for (SpriteRegistration reg : modRegistrations.values()) {
            boolean isCutout = ResourcePackSpriteDecoder.isCutoutAlphaProfile(reg.rgba8Pixels());
            submitSpriteForTierA(SpriteCompileInput.fromRegistration(reg, isCutout, null));
        }
        return true;
    }

    /**
     * Clears GPU-bound promoted sprite handles, animation slot bindings, and Tier-A pools while
     * preserving active prewarmed artifacts/compiler. Must be called whenever {@code
     * VoxelCRegistrySync.clearOnResourceReload} wipes {@link DynamicAnimRegistry} without a full
     * {@link #applyPreparedResourceReload} swap (e.g., stale prepared reload or fallback reset).
     */
    public synchronized void resetGpuStateForRegistryClear(long frameIndex) {
        if (closed) {
            return;
        }
        long gen = reloadGeneration.incrementAndGet();
        promotedSprites.clear();
        queuedPrewarmKeys.clear();
        readyPrewarmQueue.clear();
        materialBindingsByKey.clear();
        animatedSprites.clear();
        animatedSpritesSnapshot = EMPTY_ANIMATED_SPRITES;
        pendingFutures.clear();
        submittedGenerationByKey.clear();
        for (String key : prewarmedArtifacts.keySet()) {
            submittedGenerationByKey.put(key, gen);
        }
        TierATextureArrayPoolManager activePools = this.poolManager;
        if (activePools != null) {
            activePools.resetOnResourceReload(frameIndex);
        }
    }

    /**
     * Returns whether a structured progress milestone log should be emitted for freshly encoded
     * sprites.
     */
    static boolean shouldEmitProgressMilestone(
            int freshlyEncoded, int totalCandidates, int lastLoggedEncoded, int lastLoggedDecile) {
        if (freshlyEncoded <= 0 || totalCandidates <= 0) {
            return false;
        }
        int currentDecile = (int) ((freshlyEncoded * 10L) / totalCandidates);
        boolean decileCrossed = currentDecile > lastLoggedDecile && currentDecile <= 10;
        boolean countCrossed = (freshlyEncoded - lastLoggedEncoded) >= 200;
        return decileCrossed || countCrossed;
    }

    private PrewarmSummary prewarmInto(
            ResourceManager resourceManager,
            PackTextureDiskCache activeCache,
            AsyncTextureCompiler activeCompiler,
            Map<String, CompiledTextureArtifact> artifactsOut,
            Map<String, SpriteMcmetaAnimationSpec> animSpecsOut,
            long expectedPrepareGen,
            TierAPrewarmCircuitBreaker breaker) {
        long startNanos = System.nanoTime();
        Map<Identifier, Resource> resources =
                resourceManager.listResources(
                        "textures/block", id -> id.getPath().endsWith(".png"));
        List<Map.Entry<Identifier, Resource>> candidates = new ArrayList<>(resources.size());
        int skippedSidecars = 0;
        for (Map.Entry<Identifier, Resource> entry : resources.entrySet()) {
            if (isLabPbrSidecarPath(entry.getKey().getPath())) {
                skippedSidecars++;
            } else {
                candidates.add(entry);
            }
        }

        int totalCandidates = candidates.size();
        int batchSize = Math.max(workerThreads * 16, 48);
        int cacheHits = 0;
        int freshlyEncoded = 0;
        int skippedIneligible = 0;
        int lastLoggedEncoded = 0;
        int lastLoggedDecile = 0;

        for (int start = 0; start < totalCandidates; start += batchSize) {
            if (breaker.isTripped() || isPrepareAborted(expectedPrepareGen)) {
                break;
            }
            int end = Math.min(totalCandidates, start + batchSize);
            List<CompletableFuture<SpritePrepareOutcome>> batchFutures =
                    new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                Map.Entry<Identifier, Resource> entry = candidates.get(i);
                batchFutures.add(
                        activeCompiler.submitWorkerTask(() ->
                                runWorkerSpritePrepare(
                                        resourceManager,
                                        entry.getKey(),
                                        entry.getValue(),
                                        activeCache,
                                        activeCompiler,
                                        expectedPrepareGen,
                                        breaker)));
            }
            // Drain every future submitted in this batch before exiting so no worker is mid-read
            // on ZipFileSystem when prepareResourceReload closes preparedCompiler.
            for (CompletableFuture<SpritePrepareOutcome> future : batchFutures) {
                SpritePrepareOutcome outcome = joinBatchOutcome(future, breaker);
                if (outcome.skippedIneligible() || outcome.artifact() == null) {
                    skippedIneligible++;
                    continue;
                }
                CompiledTextureArtifact artifact = outcome.artifact();
                artifactsOut.put(artifact.spriteKey(), artifact);
                if (outcome.animSpec() != null && outcome.animSpec().isAnimated()) {
                    animSpecsOut.put(artifact.spriteKey(), outcome.animSpec());
                }
                if (artifact.cacheHit()) {
                    cacheHits++;
                } else {
                    freshlyEncoded++;
                    if (shouldEmitProgressMilestone(
                            freshlyEncoded, totalCandidates, lastLoggedEncoded, lastLoggedDecile)) {
                        lastLoggedEncoded = freshlyEncoded;
                        lastLoggedDecile = (int) ((freshlyEncoded * 10L) / totalCandidates);
                        int percent =
                                Math.min(100, (int) ((freshlyEncoded * 100L) / totalCandidates));
                        LOGGER.info(
                                "VoxelC Tier A pre-cache progress: [{}/{}] {}%, threads={}",
                                freshlyEncoded, totalCandidates, percent, workerThreads);
                    }
                }
            }
            if (breaker.isTripped()) {
                break;
            }
        }

        if (breaker.suppressedCount() > 0) {
            LOGGER.warn(
                    "VoxelC Tier A pre-cache suppressed {} duplicate worker error(s) after circuit-breaker trip.",
                    breaker.suppressedCount());
        }

        long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
        PrewarmSummary summary =
                new PrewarmSummary(
                        resources.size(),
                        cacheHits + freshlyEncoded,
                        cacheHits,
                        freshlyEncoded,
                        skippedSidecars,
                        skippedIneligible,
                        elapsedMs);
        LOGGER.info(
                "VoxelC Tier A pre-cache complete: {}/{} block sprites cached (hits={}, encoded={}, skippedSidecars={}, skippedIneligible={}, threads={}) in {} ms.",
                summary.prewarmedCount(),
                summary.totalDiscovered(),
                summary.cacheHits(),
                summary.freshlyEncoded(),
                summary.skippedSidecars(),
                summary.skippedIneligible(),
                workerThreads,
                summary.elapsedMs());
        return summary;
    }

    private SpritePrepareOutcome runWorkerSpritePrepare(
            ResourceManager resourceManager,
            Identifier pngId,
            Resource pngResource,
            PackTextureDiskCache activeCache,
            AsyncTextureCompiler activeCompiler,
            long expectedPrepareGen,
            TierAPrewarmCircuitBreaker breaker) {
        if (breaker.isTripped() || isPrepareAborted(expectedPrepareGen)) {
            return SpritePrepareOutcome.ineligible();
        }
        try {
            return prepareSingleResourceSprite(
                    resourceManager, pngId, pngResource, activeCache, activeCompiler);
        } catch (Throwable t) {
            if (breaker.recordFailure(t)) {
                Throwable root = TierAPrewarmCircuitBreaker.unwrap(t);
                if (TierAPrewarmCircuitBreaker.isFatalLinkageError(root)) {
                    fatalLinkageDisabled.set(true);
                }
                LOGGER.error(
                        "VoxelC Tier A pre-cache aborted on sprite '{}' due to fatal error; falling back to Tier B block atlas.",
                        pngId,
                        root);
            }
            return SpritePrepareOutcome.ineligible();
        }
    }

    private SpritePrepareOutcome joinBatchOutcome(
            CompletableFuture<SpritePrepareOutcome> future, TierAPrewarmCircuitBreaker breaker) {
        try {
            SpritePrepareOutcome outcome = future.join();
            return outcome != null ? outcome : SpritePrepareOutcome.ineligible();
        } catch (Throwable t) {
            if (breaker.recordFailure(t)) {
                Throwable root = TierAPrewarmCircuitBreaker.unwrap(t);
                if (TierAPrewarmCircuitBreaker.isFatalLinkageError(root)) {
                    fatalLinkageDisabled.set(true);
                }
                LOGGER.error(
                        "VoxelC Tier A pre-cache worker failed unexpectedly; falling back to Tier B block atlas.",
                        root);
            }
            return SpritePrepareOutcome.ineligible();
        }
    }

    private SpritePrepareOutcome prepareSingleResourceSprite(
            ResourceManager resourceManager,
            Identifier pngId,
            Resource pngResource,
            PackTextureDiskCache activeCache,
            AsyncTextureCompiler activeCompiler) {
        ResourcePackSpriteDecoder.PreparedSpriteCandidate candidate =
                ResourcePackSpriteDecoder.inspectResourceHeader(
                        resourceManager, pngId, pngResource);
        if (candidate == null) {
            return SpritePrepareOutcome.ineligible();
        }
        TextureRuleResolver resolver = activeCompiler.ruleResolver();
        ResolvedTextureRule opaqueRule =
                resolver.resolve(
                        candidate.spriteKey(),
                        candidate.frameWidth(),
                        candidate.frameHeight(),
                        false);
        ResolvedTextureRule cutoutRule =
                resolver.resolve(
                        candidate.spriteKey(),
                        candidate.frameWidth(),
                        candidate.frameHeight(),
                        true);
        String sourceKey =
                PackTextureDiskCache.computeCompressedSourceKey(
                        candidate.spriteKey(),
                        candidate.frameWidth(),
                        candidate.frameHeight(),
                        candidate.animFrames(),
                        candidate.pngBytes(),
                        candidate.mcmetaBytes(),
                        opaqueRule,
                        cutoutRule,
                        Ktx2TextureCodec.ENCODER_VERSION);

        Optional<PackTextureDiskCache.SourceIndexHit> cachedOpt =
                activeCache.lookupSourceIndex(sourceKey);
        if (cachedOpt.isPresent()) {
            PackTextureDiskCache.SourceIndexHit hit = cachedOpt.get();
            ResolvedTextureRule effectiveRule = hit.isCutout() ? cutoutRule : opaqueRule;
            CompiledTextureArtifact artifact =
                    new CompiledTextureArtifact(
                            candidate.spriteKey(),
                            hit.cacheKey(),
                            hit.width(),
                            hit.height(),
                            hit.animFrames(),
                            effectiveRule,
                            EMPTY_BYTES,
                            null,
                            hit.macroMask(),
                            true);
            return new SpritePrepareOutcome(artifact, candidate.animSpec(), false);
        }

        SpriteCompileInput input =
                ResourcePackSpriteDecoder.decodeCandidateToCompileInput(
                        candidate, pngDecodeObserver);
        if (input == null) {
            return SpritePrepareOutcome.ineligible();
        }
        CompiledTextureArtifact compiled =
                activeCompiler.compileSingleWithSourceKey(input, sourceKey);
        return new SpritePrepareOutcome(compiled, candidate.animSpec(), false);
    }

    private static void persistOrPruneCache(
            PackTextureDiskCache activeCache, boolean hasResourceManager) {
        if (activeCache == null) {
            return;
        }
        try {
            if (hasResourceManager) {
                activeCache.pruneOrphans(ORPHAN_GC_LAUNCH_WINDOW);
            } else {
                activeCache.flushManifest();
            }
        } catch (RuntimeException ex) {
            LOGGER.warn("VoxelC Tier A disk cache manifest/prune skipped: {}", ex.getMessage());
        }
    }

    /**
     * Pre-encodes an explicit batch of {@link SpriteCompileInput}s synchronously across worker
     * threads.
     */
    public PrewarmSummary prewarmBatch(List<SpriteCompileInput> inputs) {
        Objects.requireNonNull(inputs, "inputs");
        long startNanos = System.nanoTime();
        List<SpriteCompileInput> eligible = new ArrayList<>(inputs.size());
        int skipped = 0;
        for (SpriteCompileInput in : inputs) {
            if (in != null && isTierAEligibleDimensions(in.width(), in.height())) {
                if (in.mcmetaBytes().length > 0) {
                    animSpecsByKey.put(
                            in.spriteKey(),
                            SpriteMcmetaAnimationSpec.parse(in.mcmetaBytes(), in.animFrames()));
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
        if (closed || fatalLinkageDisabled.get() || inputs.isEmpty()) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new PrewarmSummary(
                    totalDiscovered, 0, 0, 0, skippedSidecars, skippedIneligible, elapsedMs);
        }
        AsyncTextureCompiler activeCompiler = ensureCompilerInitialized();
        if (activeCompiler == null) {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            return new PrewarmSummary(
                    totalDiscovered, 0, 0, 0, skippedSidecars, skippedIneligible, elapsedMs);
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
                totalDiscovered,
                compiled.size(),
                hits,
                encoded,
                skippedSidecars,
                skippedIneligible,
                elapsedMs);
    }

    /**
     * Submits a sprite for non-blocking progressive Tier A KTX2 encoding. Returns {@code null} if
     * the sprite is ineligible (e.g., non-PoT dimensions), signaling automatic Tier B fallback.
     */
    public CompletableFuture<CompiledTextureArtifact> submitSpriteForTierA(
            SpriteCompileInput input) {
        Objects.requireNonNull(input, "input");
        if (closed
                || fatalLinkageDisabled.get()
                || !isTierAEligibleDimensions(input.width(), input.height())) {
            return null;
        }
        long gen = reloadGeneration.get();
        String key = input.spriteKey();
        if (promotedSprites.containsKey(key)) {
            return null;
        }
        CompiledTextureArtifact prewarmed = prewarmedArtifacts.get(key);
        if (prewarmed != null) {
            if (queuedPrewarmKeys.add(key)) {
                readyPrewarmQueue.add(prewarmed);
            }
            return CompletableFuture.completedFuture(prewarmed);
        }
        if (!streamingCompilationEnabled) {
            return null;
        }
        if (input.mcmetaBytes().length > 0) {
            animSpecsByKey.putIfAbsent(
                    key, SpriteMcmetaAnimationSpec.parse(input.mcmetaBytes(), input.animFrames()));
        }
        Long prevGen = submittedGenerationByKey.putIfAbsent(key, gen);
        if (prevGen != null && prevGen == gen) {
            return pendingFutures.get(key);
        }
        submittedGenerationByKey.put(key, gen);
        AsyncTextureCompiler activeCompiler = ensureCompilerInitialized();
        if (activeCompiler == null) {
            return null;
        }
        CompletableFuture<CompiledTextureArtifact> future;
        try {
            future = activeCompiler.submitProgressive(input);
        } catch (RejectedExecutionException _) {
            submittedGenerationByKey.remove(key, gen);
            return null;
        } catch (LinkageError err) {
            submittedGenerationByKey.remove(key, gen);
            disableOnFatalLinkageError(err, "submitSpriteForTierA(" + key + ")");
            return null;
        }
        pendingFutures.put(key, future);
        future.whenComplete((_, err) -> {
            pendingFutures.remove(key, future);
            if (err != null && TierAPrewarmCircuitBreaker.isFatalLinkageError(err)) {
                disableOnFatalLinkageError(err, "progressive compile(" + key + ")");
            }
        });
        return future;
    }

    /**
     * Resolves the current {@link PackedTextureHandle} for {@code spriteKey}: returns Tier A when
     * promoted and UV-contained, otherwise falls back cleanly to Tier B {@code uBlockAtlas}.
     */
    public PackedTextureHandle resolveHandleForSprite(
            String spriteKey, boolean uvInsideSingleSpriteBounds) {
        if (!uvInsideSingleSpriteBounds || spriteKey == null) {
            return PackedTextureHandle.blockAtlas();
        }
        PromotedSprite promoted = promotedSprites.get(spriteKey);
        return promoted != null ? promoted.colorHandle() : PackedTextureHandle.blockAtlas();
    }

    /**
     * Returns the promoted Tier A metadata for {@code spriteKey}, or {@code null} if still Tier B.
     */
    public PromotedSprite promotedSprite(String spriteKey) {
        return spriteKey != null ? promotedSprites.get(spriteKey) : null;
    }

    /**
     * Associates a {@link BlockMaterialRegistry} entry and its variant indices with {@code
     * spriteKey} so Stage-0 drain atomically promotes them from Tier B to Tier A once encoding
     * completes.
     */
    public void bindMaterialToSprite(String spriteKey, int materialId, int[] variantIndices) {
        if (spriteKey == null || materialId <= 0 || variantIndices == null) {
            return;
        }
        int[] copy = variantIndices.clone();
        materialBindingsByKey
                .computeIfAbsent(spriteKey, _ -> new CopyOnWriteArrayList<>())
                .add(new MaterialSpriteBinding(materialId, copy));
    }

    /**
     * Ingests a reload-baked synthetic cutout sprite (e.g., {@code K3a} {@code #fence_lod1} wooden
     * fence panels from {@link dev.voxelc.adapter.lod.FenceLod1SpriteBaker}) for Tier-A pooling and
     * atomic Stage-0 material promotion.
     */
    public void ingestSyntheticCutoutSprite(
            String key,
            TextureAtlasSprite sourcePlankSprite,
            int fallbackArgb,
            int width,
            int height,
            byte[] fallbackRgba8Pixels,
            int materialId,
            int[] variantIndices,
            BlockMaterialRegistry blockMaterials) {
        if (closed
                || fatalLinkageDisabled.get()
                || key == null
                || key.isEmpty()
                || fallbackRgba8Pixels == null
                || materialId <= 0
                || !isTierAEligibleDimensions(width, height)) {
            return;
        }
        bindMaterialToSprite(key, materialId, variantIndices);
        PromotedSprite existing = promotedSprites.get(key);
        if (existing != null) {
            if (blockMaterials != null) {
                blockMaterials.upgradeMaterialToTierA(
                        materialId,
                        variantIndices,
                        existing.colorHandle(),
                        existing.alphaHandle(),
                        existing.animSlot(),
                        existing.macroMaskId());
            }
            return;
        }
        long gen = reloadGeneration.get();
        Long submitted = submittedGenerationByKey.get(key);
        if (submitted != null && submitted == gen) {
            return;
        }
        byte[] finalRgba = fallbackRgba8Pixels;
        if (sourcePlankSprite != null && sourcePlankSprite.contents() != null) {
            int sw = sourcePlankSprite.contents().width();
            int sh = sourcePlankSprite.contents().height();
            byte[] plankRgba =
                    ResourcePackSpriteDecoder.extractSpriteRgba8(
                            sourcePlankSprite.contents(), sw, sh);
            if (plankRgba != null) {
                finalRgba =
                        FenceLod1SpriteBaker.bakePanel(key, plankRgba, sw, sh, fallbackArgb)
                                .rgbaBase();
            }
        }
        submitSpriteForTierA(
                new SpriteCompileInput(key, width, height, 1, finalRgba, null, true, null));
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
        if (closed
                || fatalLinkageDisabled.get()
                || sprite == null
                || sprite.contents() == null
                || materialId <= 0) {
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
                        materialId,
                        variantIndices,
                        existing.colorHandle(),
                        existing.alphaHandle(),
                        existing.animSlot(),
                        existing.macroMaskId());
            }
            return;
        }
        CompiledTextureArtifact prewarmed = prewarmedArtifacts.get(key);
        if (prewarmed != null) {
            if (queuedPrewarmKeys.add(key)) {
                readyPrewarmQueue.add(prewarmed);
            }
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
        byte[] rgba = ResourcePackSpriteDecoder.extractSpriteRgba8(contents, width, height);
        if (rgba == null) {
            return;
        }
        int frameBytes = width * height * 4;
        int animFrames = Math.max(1, rgba.length / frameBytes);
        boolean effectiveCutout = isCutout || ResourcePackSpriteDecoder.isCutoutAlphaProfile(rgba);
        submitSpriteForTierA(
                new SpriteCompileInput(
                        key, width, height, animFrames, rgba, null, effectiveCutout, null));
    }

    /**
     * Stage-0 frame-boundary drain: transcodes prewarmed and completed KTX2 artifacts to native GPU
     * UNORM LDR color + alpha formats, allocates Tier A array pool layers, enqueues batched mip
     * uploads, registers prebaked macro-masks and Plan-A animation slots, and atomically upgrades
     * bound {@link BlockMaterialRegistry} entries.
     */
    public int drainAndPromoteAtStage0(
            long frameIndex,
            int maxPromotions,
            BlockMaterialRegistry blockMaterials,
            MacroMaskRegistry macroMaskRegistry,
            DynamicAnimRegistry dynamicAnimRegistry) {
        AsyncTextureCompiler activeCompiler = this.compiler;
        TierATextureArrayPoolManager activePools = this.poolManager;
        TierAMipUploadSink activeSink = this.mipUploadSink;
        if (closed
                || fatalLinkageDisabled.get()
                || activeCompiler == null
                || activePools == null
                || activeSink == null
                || maxPromotions <= 0) {
            return 0;
        }
        if (readyPrewarmQueue.isEmpty() && !activeCompiler.hasCompleted()) {
            activePools.setCurrentFrame(frameIndex);
            return 0;
        }
        synchronized (this) {
            activeCompiler = this.compiler;
            activePools = this.poolManager;
            activeSink = this.mipUploadSink;
            if (closed
                    || fatalLinkageDisabled.get()
                    || activeCompiler == null
                    || activePools == null
                    || activeSink == null) {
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
                        artifact,
                        activePools,
                        activeSink,
                        blockMaterials,
                        macroMaskRegistry,
                        dynamicAnimRegistry)) {
                    promotedCount++;
                }
            }
            return promotedCount;
        }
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
        byte[] colorKtx2 = artifact.colorKtx2();
        byte[] alphaKtx2 = artifact.alphaKtx2();
        if (colorKtx2.length == 0) {
            PackTextureDiskCache activeCache = this.diskCache;
            Optional<PackTextureDiskCache.CachedEntry> loaded =
                    activeCache != null
                            ? activeCache.read(key, artifact.cacheKey())
                            : Optional.empty();
            if (loaded.isEmpty()) {
                prewarmedArtifacts.remove(key);
                queuedPrewarmKeys.remove(key);
                submittedGenerationByKey.remove(key);
                return false;
            }
            colorKtx2 = loaded.get().colorKtx2();
            alphaKtx2 = loaded.get().alphaKtx2();
        }
        GpuTextureFormatNegotiator neg = this.formatNegotiator;
        int semanticColorVkFormat =
                neg.negotiateColorFormat(artifact.effectiveRule().colorProfile());
        // VoxelC's vanilla-parity LDR pipeline samples sRGB-encoded UNORM values (matching
        // uBlockAtlas)
        // and writes UNORM directly to uOutColor without linear->sRGB output encoding.
        int poolColorVkFormat =
                GpuTextureFormatNegotiator.toUnormColorFormat(semanticColorVkFormat);
        TextureTranscodeTarget colorTarget =
                TextureTranscodeTarget.fromVkFormat(semanticColorVkFormat);
        TranscodedTexture colorTex;
        try {
            colorTex = Ktx2TextureCodec.transcode(colorKtx2, colorTarget);
        } catch (LinkageError err) {
            disableOnFatalLinkageError(err, "transcode(" + key + ")");
            return false;
        }

        Optional<TierATextureArrayPoolManager.LayerAllocation> colorAllocOpt =
                activePools.tryAllocateLayers(
                        TierATextureArrayPoolManager.PoolKind.COLOR,
                        colorTex.baseWidth(),
                        colorTex.baseHeight(),
                        poolColorVkFormat,
                        colorTex.layerCount());
        if (colorAllocOpt.isEmpty()) {
            return false;
        }
        TierATextureArrayPoolManager.LayerAllocation colorAlloc = colorAllocOpt.get();

        PackedTextureHandle alphaHandle = PackedTextureHandle.alphaNone();
        TierATextureArrayPoolManager.LayerAllocation alphaAlloc = null;
        TranscodedTexture alphaTex = null;
        if (alphaKtx2 != null) {
            int alphaVkFormat = neg.negotiateAlphaFormat(artifact.effectiveRule().alphaProfile());
            TextureTranscodeTarget alphaTarget = TextureTranscodeTarget.fromVkFormat(alphaVkFormat);
            try {
                alphaTex = Ktx2TextureCodec.transcode(alphaKtx2, alphaTarget);
            } catch (LinkageError err) {
                activePools.releaseLayers(TierATextureArrayPoolManager.PoolKind.COLOR, colorAlloc);
                disableOnFatalLinkageError(err, "transcodeAlpha(" + key + ")");
                return false;
            }
            Optional<TierATextureArrayPoolManager.LayerAllocation> alphaAllocOpt =
                    activePools.tryAllocateLayers(
                            TierATextureArrayPoolManager.PoolKind.ALPHA,
                            alphaTex.baseWidth(),
                            alphaTex.baseHeight(),
                            alphaVkFormat,
                            alphaTex.layerCount());
            if (alphaAllocOpt.isEmpty()) {
                activePools.releaseLayers(TierATextureArrayPoolManager.PoolKind.COLOR, colorAlloc);
                return false;
            }
            alphaAlloc = alphaAllocOpt.get();
            alphaHandle = alphaAlloc.textureHandle();
        }

        enqueueTranscodedTexture(
                activePools,
                activeSink,
                TierATextureArrayPoolManager.PoolKind.COLOR,
                colorAlloc,
                colorTex);
        if (alphaAlloc != null && alphaTex != null) {
            enqueueTranscodedTexture(
                    activePools,
                    activeSink,
                    TierATextureArrayPoolManager.PoolKind.ALPHA,
                    alphaAlloc,
                    alphaTex);
        }

        int macroMaskId = registerMacroMask(artifact, macroMaskRegistry);
        int animSlot = registerAnimationSlot(artifact, dynamicAnimRegistry);
        PromotedSprite promoted =
                new PromotedSprite(
                        colorAlloc.textureHandle(),
                        alphaHandle,
                        animSlot,
                        macroMaskId,
                        artifact.animFrames(),
                        artifact.width(),
                        artifact.height());
        promotedSprites.put(key, promoted);
        prewarmedArtifacts.remove(key);
        queuedPrewarmKeys.remove(key);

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

    private static int registerMacroMask(
            CompiledTextureArtifact artifact, MacroMaskRegistry macroMaskRegistry) {
        BakedMacroMask mask = artifact.macroMask();
        if (mask == null || macroMaskRegistry == null) {
            return 0;
        }
        MacroMaskHeaderLayout.MacroMaskEntry temp =
                new MacroMaskHeaderLayout.MacroMaskEntry(
                        new MacroMaskHeaderLayout.MacroMaskHeader(
                                0, mask.gridW(), mask.gridH(), mask.maxMipThreshold()),
                        mask.words());
        int alphaCutoffMode =
                artifact.effectiveRule().alphaCutoff() <= 0.25f
                        ? GeneralQuadLayout.ALPHA_CUTOFF_0_1
                        : GeneralQuadLayout.ALPHA_CUTOFF_0_5;
        synchronized (macroMaskRegistry) {
            return macroMaskRegistry.registerPrebaked(
                    artifact.spriteKey(),
                    alphaCutoffMode,
                    mask.gridW(),
                    mask.gridH(),
                    mask.maxMipThreshold(),
                    mask.cellSize(),
                    mask.words(),
                    temp.opaqueRatio());
        }
    }

    private int registerAnimationSlot(
            CompiledTextureArtifact artifact, DynamicAnimRegistry dynamicAnimRegistry) {
        if (artifact.animFrames() <= 1 || dynamicAnimRegistry == null) {
            return 0;
        }
        SpriteMcmetaAnimationSpec spec =
                animSpecsByKey.computeIfAbsent(
                        artifact.spriteKey(),
                        _ -> SpriteMcmetaAnimationSpec.defaultSequential(artifact.animFrames()));
        DynamicAnimFrameLayout.DynamicAnimFrame initial = spec.evaluateAt(0.0f);
        int slot;
        synchronized (dynamicAnimRegistry) {
            slot = dynamicAnimRegistry.register(artifact.spriteKey(), initial);
        }
        animatedSprites.put(
                artifact.spriteKey(), new AnimatedTierASprite(artifact.spriteKey(), slot, spec));
        animatedSpritesSnapshot = animatedSprites.values().toArray(EMPTY_ANIMATED_SPRITES);
        return slot;
    }

    private void applyBindings(
            String key, PromotedSprite promoted, BlockMaterialRegistry blockMaterials) {
        if (blockMaterials == null) {
            return;
        }
        List<MaterialSpriteBinding> bindings = materialBindingsByKey.get(key);
        if (bindings == null || bindings.isEmpty()) {
            return;
        }
        // Iterate CopyOnWriteArrayList lock-free to avoid AB-BA deadlock with BlockMaterialRegistry
        // (mesher holds BlockMaterialRegistry -> calls bindMaterialToSprite; render thread promotes
        // -> upgrades registry).
        for (MaterialSpriteBinding b : bindings) {
            blockMaterials.upgradeMaterialToTierA(
                    b.materialId(), b.variantIndices(),
                    promoted.colorHandle(), promoted.alphaHandle(),
                    promoted.animSlot(), promoted.macroMaskId());
        }
    }

    /**
     * Advances all active Tier A animated sprites in {@link DynamicAnimRegistry} via Plan A layer
     * mode.
     */
    public void advanceAnimations(float elapsedSeconds, DynamicAnimRegistry dynamicAnimRegistry) {
        if (closed || fatalLinkageDisabled.get() || dynamicAnimRegistry == null) {
            return;
        }
        AnimatedTierASprite[] snapshot = this.animatedSpritesSnapshot;
        if (snapshot.length == 0) {
            return;
        }
        synchronized (dynamicAnimRegistry) {
            for (int i = 0; i < snapshot.length; i++) {
                AnimatedTierASprite anim = snapshot[i];
                anim.spec()
                        .updateLayerFrameAt(elapsedSeconds, dynamicAnimRegistry, anim.animSlot());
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
     * Synchronous resource reload wrapper combining {@link #prepareResourceReload} and {@link
     * #applyPreparedResourceReload} (used by Stage-0 fallback reloads and headless tests).
     */
    public void onResourceReload(
            long frameIndex, ResourceManager resourceManager, Path userRulesPath) {
        if (closed) {
            return;
        }
        PreparedReload prepared = prepareResourceReload(resourceManager, userRulesPath);
        applyPreparedResourceReload(frameIndex, prepared);
    }

    /** Installs a test observer invoked strictly when {@code ImageIO.read} PNG decoding runs. */
    void setPngDecodeObserverForTest(Runnable observer) {
        this.pngDecodeObserver = observer;
    }

    /** Queues a prewarmed sprite directly for Stage-0 promotion (package-private test helper). */
    void queuePrewarmedForPromotionForTest(String spriteKey) {
        CompiledTextureArtifact prewarmed = prewarmedArtifacts.get(spriteKey);
        if (prewarmed != null && queuedPrewarmKeys.add(spriteKey)) {
            readyPrewarmQueue.add(prewarmed);
        }
    }

    /**
     * Waits for currently in-flight background texture compilations (package-private test helper).
     */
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
        queuedPrewarmKeys.clear();
        animSpecsByKey.clear();
        readyPrewarmQueue.clear();
        submittedGenerationByKey.clear();
        materialBindingsByKey.clear();
        animatedSprites.clear();
        animatedSpritesSnapshot = EMPTY_ANIMATED_SPRITES;
        pendingFutures.clear();
    }
}
