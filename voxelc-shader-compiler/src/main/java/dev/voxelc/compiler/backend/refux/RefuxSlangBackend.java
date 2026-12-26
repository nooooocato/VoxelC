package dev.voxelc.compiler.backend.refux;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompilationException;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.api.ShaderStage;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import io.github.refux.slang.ComponentType;
import io.github.refux.slang.EntryPoint;
import io.github.refux.slang.GlobalSession;
import io.github.refux.slang.Module;
import io.github.refux.slang.Session;
import io.github.refux.slang.Slang;
import io.github.refux.slang.SlangException;
import io.github.refux.slang.Stage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@link ShaderCompilerBackend} implementation backed by {@code io.github.refux:slang-java}.
 *
 * <p>All {@code io.github.refux.slang.*} types are strictly confined to this package.
 */
public final class RefuxSlangBackend implements ShaderCompilerBackend {

    /** Name of the single compilation worker thread (upstream native thread-safety limit). */
    public static final String COMPILER_THREAD_NAME = "VoxelC-Slang-Parallel";

    private static final Pattern SLANG_IMPORT_PATTERN =
            Pattern.compile(
                    "(?m)^\\s*(?:(?:__exported|public)\\s+)?import\\s+([A-Za-z0-9_./]+)\\s*;");
    private static final Pattern SLANG_INCLUDE_PATTERN =
            Pattern.compile("(?m)^\\s*#include\\s+\"([^\"]+)\"");

    private final GlobalSession globalSession;
    private final ClassLoader classLoader;
    private final String resourceRoot;
    private final SlangSessionPool sessionPool;
    private final ShaderArtifactCache artifactCache;
    private final String gpuIdentity;
    private final ExecutorService compileExecutor;
    private volatile Map<String, byte[]> cachedBaseSources;
    private final ConcurrentHashMap<String, String> moduleDigestCache = new ConcurrentHashMap<>();
    private final AtomicLong sourceCacheGeneration = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates a backend using the default classpath shader root with no on-disk cache. */
    public RefuxSlangBackend() {
        this(
                RefuxSlangBackend.class.getClassLoader(),
                ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                null,
                "none");
    }

    /**
     * Creates a backend with an explicit class loader and shader resource root.
     *
     * @param classLoader class loader used to resolve shader resources
     * @param resourceRoot classpath prefix (e.g. {@code "assets/voxelc/shaders/"})
     */
    public RefuxSlangBackend(ClassLoader classLoader, String resourceRoot) {
        this(classLoader, resourceRoot, null, "none");
    }

    /**
     * Creates a backend with an optional on-disk artifact cache and GPU identity.
     *
     * @param classLoader class loader used to resolve shader resources
     * @param resourceRoot classpath prefix
     * @param artifactCache on-disk cache, or {@code null} to disable caching
     * @param gpuIdentity stable GPU/driver identity folded into the cache key
     */
    public RefuxSlangBackend(
            ClassLoader classLoader,
            String resourceRoot,
            ShaderArtifactCache artifactCache,
            String gpuIdentity) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = Objects.requireNonNull(resourceRoot, "resourceRoot");
        this.globalSession = Slang.createGlobalSession();
        this.sessionPool =
                new SlangSessionPool(
                        (options, fileSystem, diagnostics) ->
                                SlangSessionPool.defaultSessionFactory(
                                        globalSession, options, fileSystem, diagnostics),
                        overlay ->
                                new ClasspathSlangFileSystem(
                                        this.classLoader, this.resourceRoot, overlay));
        this.artifactCache = artifactCache;
        this.gpuIdentity = gpuIdentity == null || gpuIdentity.isBlank() ? "none" : gpuIdentity;
        ThreadPoolExecutor exec =
                new ThreadPoolExecutor(
                        1,
                        1,
                        5L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(),
                        runnable -> {
                            Thread thread = new Thread(runnable, COMPILER_THREAD_NAME);
                            thread.setDaemon(true);
                            return thread;
                        });
        exec.allowCoreThreadTimeOut(true);
        this.compileExecutor = exec;
    }

    @Override
    public String backendId() {
        return "refux-slang";
    }

    @Override
    public String compilerVersionTag() {
        ensureOpen();
        return globalSession.buildTagString();
    }

    @Override
    public CompiledArtifact compile(CompileRequest request) {
        Objects.requireNonNull(request, "request");
        ensureOpen();

        if (request.inlineSource() != null) {
            List<String> diagnostics = new ArrayList<>();
            return compileInline(
                    request.moduleName(),
                    request.inlineSource(),
                    request.entryPoint(),
                    request.stage(),
                    request.options(),
                    diagnostics);
        }

        ShaderCacheKey cacheKey =
                cacheKeyFor(request.moduleName(), request.entryPoint(), request.options());
        if (artifactCache != null && cacheKey != null) {
            var cached = artifactCache.loadShader(cacheKey);
            if (cached.isPresent()) {
                return new CompiledArtifact(
                        request.moduleName(),
                        request.entryPoint(),
                        request.options().target(),
                        cached.get(),
                        List.of(),
                        ShaderReflection.empty());
            }
        }

        List<String> diagnostics = new ArrayList<>();
        CompiledArtifact compiled =
                compilePooled(
                        request.moduleName(),
                        request.entryPoint(),
                        request.stage(),
                        request.options(),
                        diagnostics);

        if (artifactCache != null && cacheKey != null) {
            try {
                artifactCache.storeShader(cacheKey, compiled.bytecode(), diagnostics);
            } catch (IOException _) {
                // Broken disk cache must never fail compilation.
            }
        }
        return compiled;
    }

    @Override
    public List<CompiledArtifact> compileBatch(List<CompileRequest> requests) {
        Objects.requireNonNull(requests, "requests");
        ensureOpen();
        if (requests.isEmpty()) {
            return List.of();
        }
        List<Future<CompiledArtifact>> futures = new ArrayList<>(requests.size());
        for (CompileRequest request : requests) {
            futures.add(
                    compileExecutor.submit(() -> {
                        if (closed.get()) {
                            throw new IllegalStateException("RefuxSlangBackend has been closed");
                        }
                        return compile(request);
                    }));
        }
        List<CompiledArtifact> results = new ArrayList<>(requests.size());
        try {
            for (Future<CompiledArtifact> future : futures) {
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException e) {
            CompileExecutorLifecycle.cancelPendingWithoutInterrupt(futures);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while compiling a shader batch", e);
        } catch (ExecutionException e) {
            CompileExecutorLifecycle.cancelPendingWithoutInterrupt(futures);
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Shader batch compilation failed", e.getCause());
        }
    }

    @Override
    public long cacheHitCount() {
        return artifactCache != null ? artifactCache.hitCount() : 0L;
    }

    @Override
    public long cacheMissCount() {
        return artifactCache != null ? artifactCache.missCount() : 0L;
    }

    /**
     * @return number of Slang sessions currently pooled.
     */
    public int pooledSessionCount() {
        return sessionPool.sessionsCreated();
    }

    /**
     * @return number of distinct session configurations seen.
     */
    public int sessionBucketCount() {
        return sessionPool.bucketCount();
    }

    @Override
    public void invalidateSourceCaches() {
        ensureOpen();
        sourceCacheGeneration.incrementAndGet();
        cachedBaseSources = null;
        moduleDigestCache.clear();
        Runnable evictAndReset =
                () -> {
                    sourceCacheGeneration.incrementAndGet();
                    cachedBaseSources = null;
                    moduleDigestCache.clear();
                    sessionPool.evictIdleSessions();
                };
        if (COMPILER_THREAD_NAME.equals(Thread.currentThread().getName())) {
            evictAndReset.run();
            return;
        }
        try {
            compileExecutor.submit(evictAndReset).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while invalidating Slang source caches", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(
                    "Failed to invalidate Slang source caches", e.getCause());
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            CompileExecutorLifecycle.shutdownGracefullyWithoutInterrupt(
                    compileExecutor, 5, TimeUnit.SECONDS);
            sessionPool.close();
            globalSession.close();
        }
    }

    private CompiledArtifact compilePooled(
            String moduleName,
            String entryPoint,
            ShaderStage stage,
            ShaderCompileOptions options,
            List<String> diagnostics) {
        SlangSessionPool.Lease lease = sessionPool.borrow(options);
        try (lease) {
            List<String> sessionDiagnostics = lease.diagnostics();
            try (Module module = lease.session().loadModule(moduleName)) {
                CompiledArtifact compiled =
                        linkAndEmit(
                                lease.session(),
                                module,
                                moduleName,
                                entryPoint,
                                stage,
                                options,
                                sessionDiagnostics);
                diagnostics.addAll(sessionDiagnostics);
                return compiled;
            } catch (ShaderCompilationException e) {
                diagnostics.addAll(sessionDiagnostics);
                throw e;
            } catch (SlangException e) {
                diagnostics.addAll(sessionDiagnostics);
                throw new ShaderCompilationException(
                        moduleName, e.getMessage(), String.join("\n", diagnostics), e);
            }
        }
    }

    private CompiledArtifact compileInline(
            String moduleName,
            String source,
            String entryPoint,
            ShaderStage stage,
            ShaderCompileOptions options,
            List<String> diagnostics) {
        VirtualShaderOverlay combinedOverlay =
                options.overlay().withFile(moduleName + ".slang", source);
        ClasspathSlangFileSystem fileSystem =
                new ClasspathSlangFileSystem(classLoader, resourceRoot, combinedOverlay);
        Session session =
                SlangSessionPool.defaultSessionFactory(
                        globalSession, options, fileSystem, diagnostics);
        try (session) {
            Module module = session.loadModuleFromSource(moduleName, source);
            try (module) {
                return linkAndEmit(
                        session, module, moduleName, entryPoint, stage, options, diagnostics);
            }
        } catch (ShaderCompilationException e) {
            throw e;
        } catch (SlangException e) {
            throw new ShaderCompilationException(
                    moduleName, e.getMessage(), String.join("\n", diagnostics), e);
        }
    }

    private CompiledArtifact linkAndEmit(
            Session session,
            Module module,
            String moduleName,
            String entryPointName,
            ShaderStage stage,
            ShaderCompileOptions options,
            List<String> diagnostics) {
        Stage refuxStage = toRefuxStage(stage);
        try (EntryPoint entryPoint =
                        refuxStage == null
                                ? module.entryPoint(entryPointName)
                                : module.entryPoint(entryPointName, refuxStage);
                ComponentType composed = session.composite(module, entryPoint);
                ComponentType linked = composed.link()) {
            byte[] code = linked.entryPointCode(0, 0);
            if (code == null || code.length == 0) {
                throw new ShaderCompilationException(
                        moduleName,
                        "Entry point '" + entryPointName + "' produced empty output",
                        String.join("\n", diagnostics));
            }
            return new CompiledArtifact(
                    moduleName,
                    entryPointName,
                    options.target(),
                    code,
                    diagnostics,
                    ShaderReflection.empty());
        }
    }

    private ShaderCacheKey cacheKeyFor(
            String moduleName, String entryPoint, ShaderCompileOptions options) {
        String digest = sourceDigestForModule(moduleName);
        if (digest == null) {
            return null;
        }
        return ShaderCacheKey.forArtifact(
                compilerVersionTag(),
                options.target().name(),
                options.profile(),
                options.capabilities(),
                options.defines(),
                digest,
                options.overlay().contentDigest(),
                gpuIdentity,
                moduleName,
                entryPoint,
                options.optimizationLevel().name(),
                options.matrixLayout().name());
    }

    /**
     * Computes a fine-grained SHA-256 digest of all base shader sources relevant to {@code
     * moduleName}: the target module itself (if present), all shared non-{@code passes/} modules,
     * and any transitive {@code import}/{@code #include} targets. Falls back to hashing all sources
     * when {@code moduleName} is not a base source (e.g. overlay-only module).
     *
     * @param moduleName module name (e.g. {@code "passes/clear"} or {@code "passes/clear.slang"})
     * @param allSources map of relative {@code .slang} paths to raw source bytes
     * @return lowercase hex SHA-256 digest, or {@code null} if {@code allSources} is empty
     */
    public static String computeModuleSourceDigest(
            String moduleName, Map<String, byte[]> allSources) {
        if (allSources == null || allSources.isEmpty()) {
            return null;
        }
        TreeMap<String, byte[]> sortedAll = new TreeMap<>(allSources);
        String normalized = normalizeModulePath(moduleName);
        Set<String> relevant;
        if (normalized != null && sortedAll.containsKey(normalized)) {
            relevant = new LinkedHashSet<>();
            Queue<String> queue = new ArrayDeque<>();
            relevant.add(normalized);
            queue.add(normalized);
            for (String path : sortedAll.keySet()) {
                if (!path.startsWith("passes/") && relevant.add(path)) {
                    queue.add(path);
                }
            }
            while (!queue.isEmpty()) {
                String current = queue.poll();
                byte[] raw = sortedAll.get(current);
                if (raw == null) {
                    continue;
                }
                String text = new String(raw, StandardCharsets.UTF_8);
                enqueueReferencedModules(
                        SLANG_IMPORT_PATTERN.matcher(text), true, sortedAll, relevant, queue);
                enqueueReferencedModules(
                        SLANG_INCLUDE_PATTERN.matcher(text), false, sortedAll, relevant, queue);
            }
        } else {
            relevant = sortedAll.keySet();
        }

        StringBuilder sb = new StringBuilder();
        for (String path : sortedAll.keySet()) {
            if (!relevant.contains(path)) {
                continue;
            }
            sb.append(path)
                    .append(':')
                    .append(
                            HexFormat.of()
                                    .formatHex(ShaderCacheKey.sha256Bytes(sortedAll.get(path))))
                    .append('\n');
        }
        return ShaderCacheKey.sha256Hex(sb.toString());
    }

    private static void enqueueReferencedModules(
            Matcher matcher,
            boolean dottedImport,
            Map<String, byte[]> allSources,
            Set<String> relevant,
            Queue<String> queue) {
        while (matcher.find()) {
            String ref = matcher.group(1);
            String candidate = dottedImport ? ref.replace('.', '/') : ref;
            String normalized = normalizeModulePath(candidate);
            if (normalized != null
                    && allSources.containsKey(normalized)
                    && relevant.add(normalized)) {
                queue.add(normalized);
            }
        }
    }

    private static String normalizeModulePath(String moduleName) {
        if (moduleName == null || moduleName.isBlank()) {
            return null;
        }
        String cleaned = moduleName.replace('\\', '/');
        while (cleaned.startsWith("./")) {
            cleaned = cleaned.substring(2);
        }
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.endsWith(".slang") ? cleaned : cleaned + ".slang";
    }

    /**
     * Returns the SHA-256 digest across all discovered base shader sources.
     *
     * @return hex digest, or {@code null} if no base sources were found
     */
    public String baseSourceDigest() {
        return sourceDigestForModule("*");
    }

    private String sourceDigestForModule(String moduleName) {
        String key = moduleName == null ? "*" : moduleName;
        long gen = sourceCacheGeneration.get();
        String cached = moduleDigestCache.get(key);
        if (cached != null && sourceCacheGeneration.get() == gen) {
            return cached;
        }
        Map<String, byte[]> sources = loadBaseSources(gen);
        if (sources == null || sources.isEmpty()) {
            return null;
        }
        String digest = computeModuleSourceDigest(key, sources);
        if (digest != null && sourceCacheGeneration.get() == gen) {
            moduleDigestCache.putIfAbsent(key, digest);
        }
        return digest;
    }

    private Map<String, byte[]> loadBaseSources(long expectedGen) {
        Map<String, byte[]> cached = cachedBaseSources;
        if (cached != null && sourceCacheGeneration.get() == expectedGen) {
            return cached;
        }
        try {
            Map<String, byte[]> sources =
                    new ClasspathSlangFileSystem(
                                    classLoader, resourceRoot, VirtualShaderOverlay.empty())
                            .listBaseShaderSources();
            if (sources.isEmpty()) {
                return null;
            }
            Map<String, byte[]> immutable = Map.copyOf(sources);
            if (sourceCacheGeneration.get() == expectedGen) {
                cachedBaseSources = immutable;
            }
            return immutable;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    private static Stage toRefuxStage(ShaderStage stage) {
        if (stage == null) {
            return null;
        }
        return switch (stage) {
            case COMPUTE -> Stage.COMPUTE;
            case VERTEX -> Stage.VERTEX;
            case FRAGMENT -> Stage.FRAGMENT;
            case GEOMETRY -> Stage.GEOMETRY;
            case TESSELLATION_CONTROL -> Stage.HULL;
            case TESSELLATION_EVALUATION -> Stage.DOMAIN;
            case RAYGEN -> Stage.RAY_GENERATION;
            case INTERSECTION -> Stage.INTERSECTION;
            case ANY_HIT -> Stage.ANY_HIT;
            case CLOSEST_HIT -> Stage.CLOSEST_HIT;
            case MISS -> Stage.MISS;
            case CALLABLE -> Stage.CALLABLE;
        };
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("RefuxSlangBackend has been closed");
        }
    }
}
