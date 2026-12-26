package dev.voxelc.testutil;

import dev.voxelc.compiler.api.CompileRequest;
import dev.voxelc.compiler.api.CompiledArtifact;
import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderCompilerBackend;
import dev.voxelc.compiler.api.ShaderReflection;
import dev.voxelc.compiler.backend.refux.RefuxSlangBackend;
import dev.voxelc.compiler.cache.ShaderArtifactCache;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared two-level (in-process L1 + persistent on-disk L2) Slang compiler for test suites.
 *
 * <p>Avoids creating redundant {@code GlobalSession} instances and recompiling unchanged {@code
 * .slang} passes across test classes and Gradle invocations. Persists compiled artifacts under
 * {@code .gradle/voxelc-test-shader-cache} (override with {@code -Dvoxelc.test.shaderCacheDir=...})
 * and can be bypassed with {@code -Dvoxelc.test.shaderCache=false}.
 */
public final class SharedTestShaderCompiler {

    private static final String CACHE_ENABLED_PROP = "voxelc.test.shaderCache";
    private static final String CACHE_DIR_PROP = "voxelc.test.shaderCacheDir";
    private static final String DEFAULT_RESOURCE_ROOT = "assets/voxelc/shaders/";
    private static final String TEST_GPU_IDENTITY = "test-shared";

    private SharedTestShaderCompiler() {}

    /**
     * Returns whether test shader caching is enabled ({@code true} by default).
     *
     * @return {@code true} unless {@code -Dvoxelc.test.shaderCache=false} is specified
     */
    public static boolean isCacheEnabled() {
        return Boolean.parseBoolean(System.getProperty(CACHE_ENABLED_PROP, "true"));
    }

    /**
     * Resolves the persistent test shader cache root directory.
     *
     * @return normalized cache root path
     */
    public static Path cacheRoot() {
        String configured = System.getProperty(CACHE_DIR_PROP);
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return findRepoRoot()
                .resolve(".gradle/voxelc-test-shader-cache")
                .toAbsolutePath()
                .normalize();
    }

    /**
     * Returns a {@link ShaderCompilerBackend} backed by the shared L1/L2 test cache (or a fresh
     * uncached {@link RefuxSlangBackend} when {@code -Dvoxelc.test.shaderCache=false}).
     *
     * <p>When caching is enabled, {@link ShaderCompilerBackend#close()} on the returned handle is a
     * no-op so {@code try-with-resources} blocks in individual tests do not tear down the shared
     * JVM singleton.
     *
     * @return compiler backend handle
     */
    public static ShaderCompilerBackend backend() {
        if (!isCacheEnabled()) {
            return new RefuxSlangBackend();
        }
        return SharedHolder.INSTANCE.handle;
    }

    private static Path findRepoRoot() {
        Path dir = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 8 && dir != null; i++, dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle"))) {
                return dir;
            }
        }
        return Path.of("").toAbsolutePath().normalize();
    }

    private static final class SharedHolder {
        private static final SharedState INSTANCE = new SharedState();
    }

    private static final class SharedState {
        private final ShaderArtifactCache diskCache;
        private final RefuxSlangBackend delegate;
        private final ConcurrentHashMap<String, CompiledArtifact> l1Cache =
                new ConcurrentHashMap<>();
        private final Object compileLock = new Object();
        private final ShaderCompilerBackend handle;

        private SharedState() {
            try {
                this.diskCache = new ShaderArtifactCache(cacheRoot());
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed to initialize shared test shader cache", ex);
            }
            this.delegate =
                    new RefuxSlangBackend(
                            SharedTestShaderCompiler.class.getClassLoader(),
                            DEFAULT_RESOURCE_ROOT,
                            diskCache,
                            TEST_GPU_IDENTITY);
            Runtime.getRuntime()
                    .addShutdownHook(
                            new Thread(delegate::close, "VoxelC-TestShaderCache-Shutdown"));
            this.handle = new NonClosingCachedBackend(this);
        }

        private CompiledArtifact compile(CompileRequest request) {
            Objects.requireNonNull(request, "request");
            String l1Key = buildL1Key(request);
            CompiledArtifact cached = l1Cache.get(l1Key);
            if (cached != null) {
                return cached;
            }
            if (request.inlineSource() != null) {
                CompiledArtifact artifact = compileInlineCached(request);
                l1Cache.putIfAbsent(l1Key, artifact);
                return artifact;
            }
            CompiledArtifact compiled;
            synchronized (compileLock) {
                compiled = l1Cache.get(l1Key);
                if (compiled == null) {
                    compiled = delegate.compile(request);
                    l1Cache.putIfAbsent(l1Key, compiled);
                }
            }
            return compiled;
        }

        private CompiledArtifact compileInlineCached(CompileRequest request) {
            ShaderCompileOptions opts = request.options();
            String baseDigest = delegate.baseSourceDigest();
            String inlineDigest =
                    ShaderCacheKey.sha256Hex(
                            request.inlineSource()
                                    + "|"
                                    + (baseDigest != null ? baseDigest : "none"));
            ShaderCacheKey key =
                    ShaderCacheKey.forArtifact(
                            delegate.compilerVersionTag(),
                            opts.target().name(),
                            opts.profile(),
                            opts.capabilities(),
                            opts.defines(),
                            inlineDigest,
                            opts.overlay().contentDigest(),
                            TEST_GPU_IDENTITY,
                            "inline/" + request.moduleName(),
                            request.entryPoint(),
                            opts.optimizationLevel().name(),
                            opts.matrixLayout().name());
            var fromDisk = diskCache.loadShader(key);
            if (fromDisk.isPresent()) {
                return new CompiledArtifact(
                        request.moduleName(),
                        request.entryPoint(),
                        opts.target(),
                        fromDisk.get(),
                        List.of(),
                        ShaderReflection.empty());
            }
            synchronized (compileLock) {
                var recheck = diskCache.loadShader(key);
                if (recheck.isPresent()) {
                    return new CompiledArtifact(
                            request.moduleName(),
                            request.entryPoint(),
                            opts.target(),
                            recheck.get(),
                            List.of(),
                            ShaderReflection.empty());
                }
                CompiledArtifact compiled = delegate.compile(request);
                try {
                    diskCache.storeShader(key, compiled.bytecode(), compiled.diagnostics());
                } catch (IOException _) {
                    // Best-effort cache write in tests.
                }
                return compiled;
            }
        }

        private static String buildL1Key(CompileRequest request) {
            ShaderCompileOptions opts = request.options();
            StringBuilder sb = new StringBuilder(256);
            sb.append(request.moduleName())
                    .append('|')
                    .append(request.entryPoint())
                    .append('|')
                    .append(request.stage() != null ? request.stage().name() : "auto")
                    .append('|')
                    .append(opts.target().name())
                    .append('|')
                    .append(opts.profile())
                    .append('|')
                    .append(opts.optimizationLevel().name())
                    .append('|')
                    .append(opts.matrixLayout().name())
                    .append('|')
                    .append(String.join(",", opts.capabilities()))
                    .append('|')
                    .append(opts.overlay().contentDigest())
                    .append('|')
                    .append(
                            request.inlineSource() != null
                                    ? ShaderCacheKey.sha256Hex(request.inlineSource())
                                    : "classpath");
            for (Map.Entry<String, String> e : new TreeMap<>(opts.defines()).entrySet()) {
                sb.append('|').append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }
    }

    private static final class NonClosingCachedBackend implements ShaderCompilerBackend {
        private final SharedState state;

        private NonClosingCachedBackend(SharedState state) {
            this.state = state;
        }

        @Override
        public String backendId() {
            return state.delegate.backendId();
        }

        @Override
        public String compilerVersionTag() {
            return state.delegate.compilerVersionTag();
        }

        @Override
        public CompiledArtifact compile(CompileRequest request) {
            return state.compile(request);
        }

        @Override
        public List<CompiledArtifact> compileBatch(List<CompileRequest> requests) {
            Objects.requireNonNull(requests, "requests");
            if (requests.isEmpty()) {
                return List.of();
            }
            List<CompiledArtifact> results = new ArrayList<>(requests.size());
            for (CompileRequest req : requests) {
                results.add(compile(req));
            }
            return results;
        }

        @Override
        public long cacheHitCount() {
            return state.delegate.cacheHitCount();
        }

        @Override
        public long cacheMissCount() {
            return state.delegate.cacheMissCount();
        }

        @Override
        public void close() {
            // Shared singleton stays open for the lifetime of the test JVM.
        }
    }
}
