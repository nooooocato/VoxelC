package dev.voxelc.texture.cache;

import dev.voxelc.texture.codec.Ktx2TextureCodec;
import dev.voxelc.texture.mask.BakedMacroMask;
import dev.voxelc.texture.mask.MacroBlockMaskBaker;
import dev.voxelc.texture.mip.CoveragePreservingMipGenerator;
import dev.voxelc.texture.mip.MipChain;
import dev.voxelc.texture.rule.ResolvedTextureRule;
import dev.voxelc.texture.rule.TextureRuleResolver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Multithreaded asynchronous texture compiler supporting:
 *
 * <ul>
 *   <li>Startup / resource-reload parallel batch pre-encoding with incremental disk cache reuse
 *   <li>Progressive non-blocking on-demand compilation queued into a frame-boundary drain queue so
 *       cold HD packs display immediate Tier B / raw fallbacks and atomically swap to Tier A
 *   <li>Automatic in-flight deduplication by GPU-agnostic SHA-256 {@code cacheKey}
 * </ul>
 */
public final class AsyncTextureCompiler implements AutoCloseable {

    /** Conservative default worker thread budget to avoid starving the OS, UI, or audio thread. */
    public static final int DEFAULT_WORKER_THREADS = 3;

    private final PackTextureDiskCache diskCache;
    private final TextureRuleResolver ruleResolver;
    private final ExecutorService executor;
    private final ConcurrentHashMap<String, CompletableFuture<CompiledTextureArtifact>> inFlight =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<CompiledTextureArtifact> completedProgressiveQueue =
            new ConcurrentLinkedQueue<>();

    private final AtomicLong cacheHitCount = new AtomicLong();
    private final AtomicLong cacheMissCount = new AtomicLong();
    private final AtomicInteger pendingCount = new AtomicInteger();
    private final AtomicBoolean manifestDirty = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Creates an async texture compiler using a conservative default of up to {@value
     * #DEFAULT_WORKER_THREADS} daemon workers (clamped to available processors).
     */
    public AsyncTextureCompiler(PackTextureDiskCache diskCache, TextureRuleResolver ruleResolver) {
        this(
                diskCache,
                ruleResolver,
                Math.min(
                        DEFAULT_WORKER_THREADS,
                        Math.max(1, Runtime.getRuntime().availableProcessors())));
    }

    /** Creates an async texture compiler with an explicit worker thread count. */
    public AsyncTextureCompiler(
            PackTextureDiskCache diskCache, TextureRuleResolver ruleResolver, int workerThreads) {
        this.diskCache = Objects.requireNonNull(diskCache, "diskCache");
        this.ruleResolver = Objects.requireNonNull(ruleResolver, "ruleResolver");
        if (workerThreads < 1) {
            throw new IllegalArgumentException("workerThreads must be >= 1, got " + workerThreads);
        }
        ThreadFactory factory =
                Thread.ofPlatform()
                        .daemon(true)
                        .priority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1))
                        .name("voxelc-texture-compiler-", 1)
                        .factory();
        ThreadPoolExecutor pool =
                new ThreadPoolExecutor(
                        workerThreads,
                        workerThreads,
                        5L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(),
                        factory);
        pool.allowCoreThreadTimeOut(true);
        this.executor = pool;
    }

    /** Returns the number of cache hits served since this compiler was created. */
    public long cacheHits() {
        return cacheHitCount.get();
    }

    /** Returns the number of cache misses (fresh KTX2 encodes) performed since creation. */
    public long cacheMisses() {
        return cacheMissCount.get();
    }

    /** Returns the number of currently active/queued background compilation tasks. */
    public int pendingCount() {
        return pendingCount.get();
    }

    /** Returns the rule resolver used by this compiler. */
    public TextureRuleResolver ruleResolver() {
        return ruleResolver;
    }

    /** Returns whether this compiler has been closed. */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Submits an arbitrary pre-cache task onto this compiler's low-priority worker pool so
     * cache-miss PNG decoding and KTX2 encoding stay bounded to the configured worker thread
     * budget.
     */
    public <T> CompletableFuture<T> submitWorkerTask(Supplier<T> task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            return cancelledFuture();
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                if (closed.get()) {
                    future.cancel(false);
                    return;
                }
                try {
                    future.complete(task.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException ex) {
            if (closed.get()) {
                future.cancel(false);
            } else {
                future.completeExceptionally(ex);
            }
        }
        return future;
    }

    /**
     * Compiles (or loads from disk cache) a single sprite on the calling thread and binds its
     * optional compressed-PNG {@code sourceKey} in {@code index.txt} for zero-decode warm reloads.
     */
    public CompiledTextureArtifact compileSingleWithSourceKey(
            SpriteCompileInput input, String sourceKey) {
        Objects.requireNonNull(input, "input");
        ResolvedTextureRule rule = resolveRule(input);
        String cacheKey = computeCacheKey(input, rule);
        return compileOrLoad(input, rule, cacheKey, sourceKey);
    }

    /** Submits a batch of sprites for parallel asynchronous pre-encoding (or cache loading). */
    public List<CompletableFuture<CompiledTextureArtifact>> compileBatchAsync(
            List<SpriteCompileInput> inputs) {
        Objects.requireNonNull(inputs, "inputs");
        List<CompletableFuture<CompiledTextureArtifact>> futures = new ArrayList<>(inputs.size());
        for (SpriteCompileInput input : inputs) {
            futures.add(submitInternal(Objects.requireNonNull(input, "input"), false));
        }
        return futures;
    }

    /** Compiles a batch of sprites in parallel and waits for all results in input order. */
    public List<CompiledTextureArtifact> compileBatchAndWait(List<SpriteCompileInput> inputs) {
        List<CompletableFuture<CompiledTextureArtifact>> futures = compileBatchAsync(inputs);
        List<CompiledTextureArtifact> results = new ArrayList<>(futures.size());
        for (CompletableFuture<CompiledTextureArtifact> future : futures) {
            results.add(future.join());
        }
        manifestDirty.set(false);
        diskCache.flushManifest();
        return results;
    }

    /**
     * Submits a single sprite for non-blocking progressive compilation. When complete, the artifact
     * is pushed onto the frame-boundary drain queue retrievable via {@link #drainCompleted(int)}.
     */
    public CompletableFuture<CompiledTextureArtifact> submitProgressive(SpriteCompileInput input) {
        return submitInternal(Objects.requireNonNull(input, "input"), true);
    }

    /**
     * Returns {@code true} iff at least one progressive artifact awaits frame-boundary promotion.
     */
    public boolean hasCompleted() {
        return !completedProgressiveQueue.isEmpty();
    }

    /**
     * Drains up to {@code maxCount} completed progressive compilation artifacts without blocking,
     * intended to be called at Stage-0 frame boundaries for atomic Tier B → Tier A handle swaps.
     */
    public List<CompiledTextureArtifact> drainCompleted(int maxCount) {
        if (maxCount <= 0 || completedProgressiveQueue.isEmpty()) {
            return List.of();
        }
        List<CompiledTextureArtifact> drained = new ArrayList<>(Math.min(maxCount, 32));
        for (int i = 0; i < maxCount; i++) {
            CompiledTextureArtifact next = completedProgressiveQueue.poll();
            if (next == null) {
                break;
            }
            drained.add(next);
        }
        return drained;
    }

    private CompletableFuture<CompiledTextureArtifact> submitInternal(
            SpriteCompileInput input, boolean enqueueOnCompletion) {
        if (closed.get()) {
            return cancelledFuture();
        }
        ResolvedTextureRule rule = resolveRule(input);
        String cacheKey = computeCacheKey(input, rule);

        CompletableFuture<CompiledTextureArtifact> sharedFuture =
                inFlight.computeIfAbsent(
                        cacheKey,
                        _ -> {
                            pendingCount.incrementAndGet();
                            CompletableFuture<CompiledTextureArtifact> created =
                                    new CompletableFuture<>();
                            CompletableFuture<CompiledTextureArtifact> tracked =
                                    created.whenComplete((_, _) -> {
                                        inFlight.remove(cacheKey);
                                        if (pendingCount.decrementAndGet() == 0
                                                && manifestDirty.compareAndSet(true, false)) {
                                            diskCache.flushManifest();
                                        }
                                    });
                            try {
                                executor.execute(() -> {
                                    if (closed.get()) {
                                        created.cancel(false);
                                        return;
                                    }
                                    try {
                                        created.complete(
                                                compileOrLoad(input, rule, cacheKey, null));
                                    } catch (CancellationException _) {
                                        created.cancel(false);
                                    } catch (Throwable t) {
                                        created.completeExceptionally(t);
                                    }
                                });
                            } catch (RejectedExecutionException ex) {
                                if (closed.get()) {
                                    created.cancel(false);
                                } else {
                                    created.completeExceptionally(ex);
                                }
                            }
                            return tracked;
                        });

        CompletableFuture<CompiledTextureArtifact> perSpriteFuture =
                sharedFuture.thenApply(artifact ->
                        artifact.spriteKey().equals(input.spriteKey())
                                ? artifact
                                : new CompiledTextureArtifact(
                                        input.spriteKey(),
                                        artifact.cacheKey(),
                                        artifact.width(),
                                        artifact.height(),
                                        artifact.animFrames(),
                                        artifact.effectiveRule(),
                                        artifact.rawColorKtx2(),
                                        artifact.rawAlphaKtx2(),
                                        artifact.macroMask(),
                                        artifact.cacheHit()));

        if (enqueueOnCompletion) {
            return perSpriteFuture.thenApply(artifact -> {
                completedProgressiveQueue.add(artifact);
                return artifact;
            });
        }
        return perSpriteFuture;
    }

    private ResolvedTextureRule resolveRule(SpriteCompileInput input) {
        return ruleResolver.resolve(
                input.spriteKey(),
                input.width(),
                input.height(),
                input.isCutout(),
                input.profileHint());
    }

    private static String computeCacheKey(SpriteCompileInput input, ResolvedTextureRule rule) {
        return PackTextureDiskCache.computeCacheKey(
                input.width(),
                input.height(),
                input.animFrames(),
                input.isCutout(),
                input.rawPixels(),
                input.rawMcmeta(),
                rule,
                Ktx2TextureCodec.ENCODER_VERSION);
    }

    private CompiledTextureArtifact compileOrLoad(
            SpriteCompileInput input, ResolvedTextureRule rule, String cacheKey, String sourceKey) {
        if (closed.get()) {
            throw new CancellationException("AsyncTextureCompiler is closed");
        }
        Optional<PackTextureDiskCache.CachedEntry> cached =
                diskCache.read(input.spriteKey(), cacheKey);
        if (cached.isPresent()) {
            cacheHitCount.incrementAndGet();
            if (sourceKey != null && !sourceKey.isEmpty()) {
                diskCache.bindSourceKey(cacheKey, sourceKey, input.isCutout());
                manifestDirty.set(true);
            }
            PackTextureDiskCache.CachedEntry entry = cached.get();
            return new CompiledTextureArtifact(
                    input.spriteKey(),
                    cacheKey,
                    entry.width(),
                    entry.height(),
                    entry.animFrames(),
                    rule,
                    entry.colorKtx2(),
                    entry.alphaKtx2(),
                    entry.macroMask(),
                    true);
        }

        if (closed.get()) {
            throw new CancellationException("AsyncTextureCompiler is closed");
        }
        cacheMissCount.incrementAndGet();
        byte[] allPixels = input.rawPixels();
        int frameBytes = input.width() * input.height() * 4;
        List<MipChain> colorFrames = new ArrayList<>(input.animFrames());
        List<MipChain> alphaFrames = input.isCutout() ? new ArrayList<>(input.animFrames()) : null;

        for (int f = 0; f < input.animFrames(); f++) {
            byte[] frameSlice =
                    (input.animFrames() == 1)
                            ? allPixels
                            : Arrays.copyOfRange(allPixels, f * frameBytes, (f + 1) * frameBytes);
            if (alphaFrames != null) {
                CoveragePreservingMipGenerator.CutoutMipPair pair =
                        CoveragePreservingMipGenerator.generateCutoutMipsK3a(
                                input.width(), input.height(), frameSlice, rule.alphaCutoff());
                colorFrames.add(pair.colorChain());
                alphaFrames.add(pair.alphaChain());
            } else {
                colorFrames.add(
                        CoveragePreservingMipGenerator.generateRgbaMips(
                                input.width(),
                                input.height(),
                                frameSlice,
                                false,
                                rule.alphaCutoff()));
            }
        }

        byte[] colorKtx2 = Ktx2TextureCodec.encodeColorFrames(colorFrames, rule.colorProfile());
        byte[] alphaKtx2 =
                (alphaFrames != null)
                        ? Ktx2TextureCodec.encodeAlphaFrames(alphaFrames, rule.alphaProfile())
                        : null;
        BakedMacroMask macroMask =
                rule.macroBlockEnabled()
                        ? MacroBlockMaskBaker.bakeRgba(
                                input.width(),
                                input.height(),
                                allPixels,
                                input.animFrames(),
                                rule.macroBlockCellSize(),
                                rule.macroBlockMaxMipThreshold(),
                                rule.alphaCutoff())
                        : null;

        diskCache.write(
                input.spriteKey(),
                cacheKey,
                sourceKey,
                input.isCutout(),
                new PackTextureDiskCache.CachedEntry(
                        input.width(),
                        input.height(),
                        input.animFrames(),
                        colorKtx2,
                        alphaKtx2,
                        macroMask));
        manifestDirty.set(true);
        if ((cacheMissCount.get() & 0xFL) == 0L && manifestDirty.compareAndSet(true, false)) {
            diskCache.flushManifest();
        }

        return new CompiledTextureArtifact(
                input.spriteKey(),
                cacheKey,
                input.width(),
                input.height(),
                input.animFrames(),
                rule,
                colorKtx2,
                alphaKtx2,
                macroMask,
                false);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            executor.shutdown();
            diskCache.flushManifest();
        }
    }

    private static <T> CompletableFuture<T> cancelledFuture() {
        CompletableFuture<T> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);
        return cancelled;
    }
}
