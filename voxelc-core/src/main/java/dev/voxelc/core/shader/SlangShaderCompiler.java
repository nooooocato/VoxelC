package dev.voxelc.core.shader;

import io.github.refux.slang.ComponentType;
import io.github.refux.slang.EntryPoint;
import io.github.refux.slang.GlobalSession;
import io.github.refux.slang.Module;
import io.github.refux.slang.Session;
import io.github.refux.slang.Slang;
import io.github.refux.slang.SlangException;
import io.github.refux.slang.Stage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Runtime Slang shader compiler backed by {@code io.github.refux:slang-java}.
 *
 * <p>Compiles VoxelC Slang modules from classpath resources ({@code assets/voxelc/shaders/})
 * or in-memory sources into SPIR-V 1.5 (or GLSL 460) with explicit capability atoms,
 * column-major matrix layout, and specialization macros.
 *
 * <p>Performance properties currently delivered (Spec FR-1):
 * <ul>
 *   <li>Passes sharing one macro set reuse a single Slang {@link Session} from
 *       {@link SlangSessionPool}, so shared modules are parsed once instead of once per pass.</li>
 *   <li>When an {@link ShaderArtifactCache} is configured, an artifact already on disk is returned
 *       without invoking Slang at all, and new results are persisted for the next launch.</li>
 * </ul>
 *
 * <h2>UPSTREAM LIMITATION: compilation is serial, not parallel</h2>
 *
 * <p>FR-1 also asks for concurrent compilation of different macro sets. That is
 * <b>deliberately not implemented</b> because the current binding cannot do it safely:
 * {@code slang-compiler.dll} accessed through {@code io.github.refux:slang-java 0.0.12} faults the
 * whole JVM with {@code EXCEPTION_ACCESS_VIOLATION} when two threads call
 * {@code ISession.loadModule} on sessions sharing one {@link GlobalSession}. This was observed in a
 * real test run, with four {@code VoxelC-Slang-Parallel} threads inside
 * {@code slang-compiler.dll} at the moment of the crash.
 *
 * <p>Compilation therefore runs on a single worker thread ({@link #COMPILER_THREAD_NAME}). The
 * session pool still pays off, because each distinct macro set keeps its parsed common modules
 * across passes. When a binding or compiler version that documents thread-safe concurrent session
 * use becomes available, {@link #compileBatch} is the single place to change: its signature and
 * ordering guarantees already fit an asynchronous implementation.
 *
 * @see #compileBatch(List)
 */
public final class SlangShaderCompiler implements AutoCloseable {

    /**
     * Name of the single compilation worker thread.
     *
     * <p>One thread by design, not by accident: see the class-level upstream limitation note.
     */
    public static final String COMPILER_THREAD_NAME = "VoxelC-Slang-Parallel";

    private final GlobalSession globalSession;
    private final ClassLoader classLoader;
    private final String resourceRoot;
    private final SlangSessionPool sessionPool;
    private final ShaderArtifactCache artifactCache;
    private final String gpuIdentity;
    private final ExecutorService compileExecutor;
    private volatile String cachedSourceDigest;
    private boolean closed;

    /**
     * Creates a new compiler using the default classpath shader root
     * ({@code assets/voxelc/shaders/}) with no on-disk cache.
     */
    public SlangShaderCompiler() {
        this(SlangShaderCompiler.class.getClassLoader(),
                ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                null,
                "none");
    }

    /**
     * Creates a new compiler with an explicit class loader and shader resource root.
     *
     * @param classLoader  class loader used to resolve shader resources
     * @param resourceRoot classpath prefix (e.g. {@code "assets/voxelc/shaders/"})
     */
    public SlangShaderCompiler(ClassLoader classLoader, String resourceRoot) {
        this(classLoader, resourceRoot, null, "none");
    }

    /**
     * Creates a compiler with an optional on-disk artifact cache and GPU identity.
     *
     * @param classLoader   class loader used to resolve shader resources
     * @param resourceRoot  classpath prefix (e.g. {@code "assets/voxelc/shaders/"})
     * @param artifactCache on-disk cache, or {@code null} to disable caching
     * @param gpuIdentity   stable GPU/driver identity folded into the cache key
     */
    public SlangShaderCompiler(
            ClassLoader classLoader,
            String resourceRoot,
            ShaderArtifactCache artifactCache,
            String gpuIdentity) {
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
        this.resourceRoot = Objects.requireNonNull(resourceRoot, "resourceRoot");
        this.globalSession = Slang.createGlobalSession();
        this.sessionPool = new SlangSessionPool(
                (options, fileSystem, diagnostics) -> SlangSessionPool.defaultSessionFactory(
                        globalSession, options, fileSystem, diagnostics),
                new ClasspathSlangFileSystem(classLoader, resourceRoot));
        this.artifactCache = artifactCache;
        this.gpuIdentity = gpuIdentity == null || gpuIdentity.isBlank() ? "none" : gpuIdentity;
        this.compileExecutor = Executors.newSingleThreadExecutor(runnable -> {
            // Single thread: slang-compiler.dll is not safe to drive from several threads through
            // one GlobalSession. See the class-level UPSTREAM LIMITATION note; when a thread-safe
            // binding exists, change this factory to a fixed pool and compileBatch starts running
            // genuinely in parallel with no call-site changes.
            Thread thread = new Thread(runnable, COMPILER_THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Compiles a module whose entry point declares its stage with a {@code [shader(...)]} attribute.
     *
     * <p>Every VoxelC pass uses the attribute, so callers never need to name a
     * {@link io.github.refux.slang.Stage}; this overload also keeps that type off their compile
     * path entirely.
     *
     * @param moduleName classpath-relative module name (e.g. {@code "passes/clear"})
     * @param entryPoint shader entry point function name
     * @param options    compilation options
     * @return compiled shader bytecode and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    public CompiledShader compileModule(
            String moduleName,
            String entryPoint,
            ShaderCompileOptions options) {
        return compileModule(moduleName, entryPoint, null, options);
    }

    /**
     * Compiles a classpath Slang module and entry point using the provided options.
     *
     * @param moduleName classpath-relative module name (e.g. {@code "passes/clear"})
     * @param entryPoint shader entry point function name
     * @param stage      shader stage (or {@code null} to use the {@code [shader(...)]} attribute)
     * @param options    compilation options
     * @return compiled shader bytecode and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    public CompiledShader compileModule(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options) {
        return executeCompile(
                moduleName,
                entryPoint,
                stage,
                options,
                Map.of(),
                (session, name) -> session.loadModule(name));
    }

    /**
     * Compiles an in-memory Slang source module that may import classpath common modules.
     *
     * @param moduleName logical module name
     * @param source     Slang source code
     * @param entryPoint shader entry point function name
     * @param stage      shader stage (or {@code null} to use the {@code [shader(...)]} attribute)
     * @param options    compilation options
     * @return compiled shader bytecode and diagnostics
     * @throws ShaderCompilationException if compilation or linking fails
     */
    public CompiledShader compileSource(
            String moduleName,
            String source,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options) {
        Objects.requireNonNull(source, "source");
        return executeCompile(
                moduleName,
                entryPoint,
                stage,
                options,
                Map.of(moduleName + ".slang", source),
                (session, name) -> session.loadModuleFromSource(name, source));
    }

    /**
     * Compiles several modules, reusing pooled sessions so shared modules are parsed only once.
     *
     * <p><b>Runs sequentially.</b> FR-1 asks for concurrent compilation of different macro sets;
     * that is blocked upstream (see the class-level note) and this method is the single place that
     * would change if it became possible. The signature already returns an ordered list, which is
     * what an asynchronous implementation would need, so callers stay untouched.
     *
     * <p>Results come back in request order. A list rather than a map is deliberate: several passes
     * legitimately compile the <em>same</em> module with different macros (the two
     * {@code raster_larrabee} variants), so the module name is not a unique key.
     *
     * <p>Any failure is rethrown to the caller, so a partial batch can never be mistaken for a
     * complete one.
     *
     * @param requests modules to compile, each carrying its own options
     * @return compiled shaders in the same order as {@code requests}
     * @throws ShaderCompilationException if any module fails to compile
     */
    public List<CompiledShader> compileBatch(List<CompileRequest> requests) {
        Objects.requireNonNull(requests, "requests");
        ensureOpen();
        if (requests.isEmpty()) {
            return List.of();
        }
        List<Future<CompiledShader>> futures = new ArrayList<>(requests.size());
        for (CompileRequest request : requests) {
            futures.add(compileExecutor.submit(() -> compileModule(
                    request.moduleName(), request.entryPoint(), null, request.options())));
        }
        List<CompiledShader> results = new ArrayList<>(requests.size());
        try {
            for (Future<CompiledShader> future : futures) {
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException e) {
            futures.forEach(f -> f.cancel(true));
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while compiling a shader batch", e);
        } catch (java.util.concurrent.ExecutionException e) {
            futures.forEach(f -> f.cancel(true));
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Shader batch compilation failed", cause);
        }
    }

    /**
     * One module to compile within a {@link #compileBatch}.
     *
     * <p>The shader stage is deliberately not a parameter: every VoxelC pass declares it with a
     * {@code [shader("compute")]} attribute, and keeping {@code Stage} out of this record means
     * callers in modules without a slang-java dependency (such as the Minecraft adapter) can build
     * requests without pulling the Slang type hierarchy onto their compile path.
     *
     * @param moduleName classpath-relative module name
     * @param entryPoint entry point function name
     * @param options    compilation options for this module
     */
    public record CompileRequest(
            String moduleName,
            String entryPoint,
            ShaderCompileOptions options) {
        public CompileRequest {
            Objects.requireNonNull(moduleName, "moduleName");
            Objects.requireNonNull(entryPoint, "entryPoint");
            Objects.requireNonNull(options, "options");
        }
    }

    @FunctionalInterface
    private interface ModuleLoader {
        Module load(Session session, String moduleName);
    }

    private CompiledShader executeCompile(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options,
            Map<String, String> overlay,
            ModuleLoader moduleLoader) {
        Objects.requireNonNull(moduleName, "moduleName");
        Objects.requireNonNull(entryPoint, "entryPoint");
        Objects.requireNonNull(options, "options");
        ensureOpen();

        ShaderCacheKey cacheKey = cacheKeyFor(moduleName, entryPoint, options, overlay);
        if (artifactCache != null && cacheKey != null) {
            var cached = artifactCache.loadShader(cacheKey);
            if (cached.isPresent()) {
                return new CompiledShader(moduleName, entryPoint, options.target(), cached.get(), List.of());
            }
        }

        List<String> diagnostics = new ArrayList<>();
        CompiledShader compiled = compileUncached(moduleName, entryPoint, stage, options, overlay, diagnostics);

        if (artifactCache != null && cacheKey != null) {
            try {
                artifactCache.storeShader(cacheKey, compiled.bytecode(), diagnostics);
            } catch (IOException _) {
                // A cache that cannot be written must not break the frame; recompiling next launch
                // is far cheaper than failing startup.
            }
        }
        return compiled;
    }

    private CompiledShader compileUncached(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options,
            Map<String, String> overlay,
            List<String> diagnostics) {
        if (!overlay.isEmpty()) {
            return compileWithOverlay(moduleName, entryPoint, stage, options, overlay, diagnostics);
        }
        // Two entry points of one module (resolve's vertexMain and fragmentMain) share this
        // configuration-keyed session: Slang distinguishes entry points at link time, so both
        // stage variants emit correct codegen from one parsed module. Separating them is the
        // disk cache key's job (ShaderCacheKey includes the entry point); the crash of 2026-12-01
        // was a cache-key collision, not a session defect.
        SlangSessionPool.Lease lease = sessionPool.borrow(options);
        try (lease) {
            // The lease's diagnostic buffer is the session's own sink and was cleared on borrow, so
            // every line produced by this compile lands in it exactly once.
            List<String> sessionDiagnostics = lease.diagnostics();
            Module module = lease.session().loadModule(moduleName);
            try (module) {
                CompiledShader compiled = linkAndEmit(
                        lease.session(), module, moduleName, entryPoint, stage, options, sessionDiagnostics);
                diagnostics.addAll(sessionDiagnostics);
                return compiled;
            }
        } catch (ShaderCompilationException e) {
            diagnostics.addAll(lease.diagnostics());
            throw e;
        } catch (SlangException e) {
            diagnostics.addAll(lease.diagnostics());
            throw new ShaderCompilationException(
                    moduleName, e.getMessage(), String.join("\n", diagnostics), e);
        }
    }

    /**
     * Compiles an in-memory module on a dedicated session.
     *
     * <p>Overlay compiles deliberately bypass the session pool: a pooled session caches loaded
     * modules by name, so a second overlay compile of the same module name would silently return the
     * previous source's module.
     */
    private CompiledShader compileWithOverlay(
            String moduleName,
            String entryPoint,
            Stage stage,
            ShaderCompileOptions options,
            Map<String, String> overlay,
            List<String> diagnostics) {
        ClasspathSlangFileSystem fileSystem =
                new ClasspathSlangFileSystem(classLoader, resourceRoot, overlay);
        Session session = SlangSessionPool.defaultSessionFactory(
                globalSession, options, fileSystem, diagnostics);
        try (session) {
            Module module = session.loadModuleFromSource(moduleName, overlay.get(moduleName + ".slang"));
            try (module) {
                return linkAndEmit(session, module, moduleName, entryPoint, stage, options, diagnostics);
            }
        } catch (ShaderCompilationException e) {
            throw e;
        } catch (SlangException e) {
            throw new ShaderCompilationException(
                    moduleName, e.getMessage(), String.join("\n", diagnostics), e);
        }
    }

    /**
     * Computes the cache key for a compilation, or {@code null} when the cache must be bypassed.
     *
     * <p>Bypassed for in-memory overlay sources (unit tests compile synthetic modules whose content
     * is not enumerable as a stable shader tree) and when the shader tree cannot be enumerated.
     *
     * <p>The entry point is part of the key. A GLSL artifact only means anything together with the
     * stage it was emitted for: {@code resolve -> vertexMain} and {@code resolve -> fragmentMain}
     * share a module, so keying on the module alone let a warm cache replay vertex GLSL into the
     * fragment pipeline, which lost the Vulkan device on 2026-12-01.
     */
    private ShaderCacheKey cacheKeyFor(
            String moduleName,
            String entryPoint,
            ShaderCompileOptions options,
            Map<String, String> overlay) {
        if (!overlay.isEmpty()) {
            return null;
        }
        String digest = sourceDigest();
        if (digest == null) {
            return null;
        }
        return ShaderCacheKey.forArtifact(
                slangBuildTag(),
                options.target().name(),
                options.profile(),
                options.defines(),
                digest,
                gpuIdentity,
                moduleName,
                entryPoint);
    }

    /**
     * Returns the SHA-256 digest over every reachable shader source, computing it once per compiler.
     *
     * @return lowercase hex digest, or {@code null} if the sources cannot be enumerated
     */
    private String sourceDigest() {
        String cached = cachedSourceDigest;
        if (cached != null) {
            return cached;
        }
        try {
            Map<String, byte[]> sources =
                    new ClasspathSlangFileSystem(classLoader, resourceRoot, Map.of()).listAllShaderSources();
            if (sources.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, byte[]> entry : new TreeMap<>(sources).entrySet()) {
                sb.append(entry.getKey()).append(':')
                        .append(ShaderCacheKey.sha256Hex(new String(entry.getValue(), java.nio.charset.StandardCharsets.ISO_8859_1)))
                        .append('\n');
            }
            String digest = ShaderCacheKey.sha256Hex(sb.toString());
            cachedSourceDigest = digest;
            return digest;
        } catch (IOException | RuntimeException _) {
            return null;
        }
    }

    /**
     * Returns the Slang compiler build tag string for diagnostics and logging.
     *
     * @return Slang build version tag
     */
    public String slangBuildTag() {
        ensureOpen();
        return globalSession.buildTagString();
    }

    /** @return on-disk cache hit count, or {@code 0} when caching is disabled. */
    public long cacheHitCount() {
        return artifactCache != null ? artifactCache.hitCount() : 0L;
    }

    /** @return on-disk cache miss count, or {@code 0} when caching is disabled. */
    public long cacheMissCount() {
        return artifactCache != null ? artifactCache.missCount() : 0L;
    }

    /** @return number of Slang sessions currently pooled. */
    int pooledSessionCount() {
        return sessionPool.sessionsCreated();
    }

    /** @return number of distinct session configurations seen. */
    int sessionBucketCount() {
        return sessionPool.bucketCount();
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            compileExecutor.shutdownNow();
            sessionPool.close();
            globalSession.close();
        }
    }

    private CompiledShader linkAndEmit(
            Session session,
            Module module,
            String moduleName,
            String entryPointName,
            Stage stage,
            ShaderCompileOptions options,
            List<String> diagnostics) {
        try (EntryPoint entryPoint = stage == null
                ? module.entryPoint(entryPointName)
                : module.entryPoint(entryPointName, stage);
             ComponentType composed = session.composite(module, entryPoint);
             ComponentType linked = composed.link()) {
            byte[] code = linked.entryPointCode(0, 0);
            if (code == null || code.length == 0) {
                throw new ShaderCompilationException(
                        moduleName,
                        "Entry point '" + entryPointName + "' produced empty output",
                        String.join("\n", diagnostics));
            }
            return new CompiledShader(
                    moduleName, entryPointName, options.target(), code, diagnostics);
        }
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("SlangShaderCompiler has been closed");
        }
    }
}
