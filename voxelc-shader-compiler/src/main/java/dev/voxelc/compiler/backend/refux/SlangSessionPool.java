package dev.voxelc.compiler.backend.refux;

import dev.voxelc.compiler.api.ShaderCompileOptions;
import dev.voxelc.compiler.api.ShaderMatrixLayout;
import dev.voxelc.compiler.api.ShaderOptLevel;
import dev.voxelc.compiler.api.ShaderTarget;
import dev.voxelc.compiler.api.VirtualShaderOverlay;
import dev.voxelc.compiler.cache.ShaderCacheKey;
import io.github.refux.slang.CompileTarget;
import io.github.refux.slang.GlobalSession;
import io.github.refux.slang.MatrixLayout;
import io.github.refux.slang.OptimizationLevel;
import io.github.refux.slang.Session;
import io.github.refux.slang.SlangFileSystem;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Bounded pool of Slang sessions keyed by compile configuration (including virtual overlay digest).
 */
final class SlangSessionPool implements AutoCloseable {

    static final int MAX_SESSIONS_PER_CONFIG = 1;

    static final class PooledSession {
        private final Session session;
        private final List<String> diagnostics;
        private final long generation;

        private PooledSession(Session session, List<String> diagnostics, long generation) {
            this.session = session;
            this.diagnostics = diagnostics;
            this.generation = generation;
        }

        Session session() {
            return session;
        }

        List<String> diagnostics() {
            return diagnostics;
        }

        long generation() {
            return generation;
        }
    }

    final class Lease implements AutoCloseable {
        private final String configKey;
        private final PooledSession pooled;
        private boolean released;

        private Lease(String configKey, PooledSession pooled) {
            this.configKey = configKey;
            this.pooled = pooled;
        }

        Session session() {
            return pooled.session();
        }

        List<String> diagnostics() {
            return pooled.diagnostics();
        }

        @Override
        public void close() {
            if (released) {
                return;
            }
            released = true;
            release(configKey, pooled);
        }
    }

    @FunctionalInterface
    interface SessionFactory {
        Session create(
                ShaderCompileOptions options, SlangFileSystem fileSystem, List<String> diagnostics);
    }

    private static final class Bucket {
        final Deque<PooledSession> idle = new ArrayDeque<>(MAX_SESSIONS_PER_CONFIG);
        int created;
    }

    private final SessionFactory sessionFactory;
    private final Function<VirtualShaderOverlay, SlangFileSystem> fileSystemFactory;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
    private final AtomicLong poolGeneration = new AtomicLong();
    private volatile boolean closed;

    SlangSessionPool(
            SessionFactory sessionFactory,
            Function<VirtualShaderOverlay, SlangFileSystem> fileSystemFactory) {
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
        this.fileSystemFactory = Objects.requireNonNull(fileSystemFactory, "fileSystemFactory");
    }

    Lease borrow(ShaderCompileOptions options) {
        Objects.requireNonNull(options, "options");
        String key = configKey(options);
        Bucket bucket = buckets.computeIfAbsent(key, _ -> new Bucket());

        while (true) {
            List<PooledSession> staleToClose = null;
            PooledSession borrowed = null;
            boolean createNew = false;
            long createGen = 0L;

            synchronized (bucket) {
                while (true) {
                    if (closed) {
                        throw new IllegalStateException("SlangSessionPool is closed");
                    }
                    long gen = poolGeneration.get();
                    while (!bucket.idle.isEmpty() && bucket.idle.peekFirst().generation() != gen) {
                        if (staleToClose == null) {
                            staleToClose = new ArrayList<>(2);
                        }
                        staleToClose.add(bucket.idle.pollFirst());
                        bucket.created = Math.max(0, bucket.created - 1);
                    }
                    PooledSession pooled = bucket.idle.pollFirst();
                    if (pooled != null) {
                        pooled.diagnostics().clear();
                        borrowed = pooled;
                        break;
                    }
                    if (bucket.created < MAX_SESSIONS_PER_CONFIG) {
                        bucket.created++;
                        createNew = true;
                        createGen = gen;
                        break;
                    }
                    try {
                        bucket.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(
                                "Interrupted while waiting for a Slang session", e);
                    }
                }
            }

            if (staleToClose != null) {
                closeAllQuietly(staleToClose);
            }
            if (borrowed != null) {
                return new Lease(key, borrowed);
            }
            if (createNew) {
                try {
                    List<String> diagnostics = Collections.synchronizedList(new ArrayList<>());
                    SlangFileSystem fs = fileSystemFactory.apply(options.overlay());
                    PooledSession fresh =
                            new PooledSession(
                                    sessionFactory.create(options, fs, diagnostics),
                                    diagnostics,
                                    createGen);
                    return new Lease(key, fresh);
                } catch (Throwable t) {
                    synchronized (bucket) {
                        bucket.created = Math.max(0, bucket.created - 1);
                        bucket.notifyAll();
                    }
                    throw t;
                }
            }
        }
    }

    private void release(String key, PooledSession pooled) {
        Bucket bucket = buckets.get(key);
        boolean shouldClose;
        if (bucket == null) {
            shouldClose = true;
        } else {
            synchronized (bucket) {
                if (closed
                        || pooled.generation() != poolGeneration.get()
                        || bucket.idle.size() >= MAX_SESSIONS_PER_CONFIG) {
                    bucket.created = Math.max(0, bucket.created - 1);
                    shouldClose = true;
                } else {
                    bucket.idle.addLast(pooled);
                    shouldClose = false;
                }
                bucket.notifyAll();
            }
        }
        if (shouldClose) {
            closeSessionQuietly(pooled);
        }
    }

    private static void closeAllQuietly(List<PooledSession> sessions) {
        for (PooledSession pooled : sessions) {
            closeSessionQuietly(pooled);
        }
    }

    private static void closeSessionQuietly(PooledSession pooled) {
        try {
            pooled.session().close();
        } catch (RuntimeException _) {
            // Ensure remaining sessions still close cleanly on eviction/shutdown.
        }
    }

    static Session defaultSessionFactory(
            GlobalSession globalSession,
            ShaderCompileOptions options,
            SlangFileSystem fileSystem,
            List<String> diagnostics) {
        var builder =
                globalSession
                        .newSession()
                        .target(
                                toRefuxTarget(options.target()),
                                targetOpts -> targetOpts.profile(options.profile()))
                        .matrixLayout(toRefuxMatrixLayout(options.matrixLayout()))
                        .optimization(toRefuxOptLevel(options.optimizationLevel()))
                        .searchPath(Path.of("."))
                        .fileSystem(fileSystem)
                        .onDiagnostics(diagnostics::add);
        for (String capability : options.capabilities()) {
            builder.capability(capability);
        }
        for (Map.Entry<String, String> entry : options.defines().entrySet()) {
            builder.define(entry.getKey(), entry.getValue());
        }
        return builder.create();
    }

    static CompileTarget toRefuxTarget(ShaderTarget target) {
        return switch (target) {
            case SPIRV -> CompileTarget.SPIRV;
            case SPIRV_ASM -> CompileTarget.SPIRV_ASM;
            case GLSL -> CompileTarget.GLSL;
            case HLSL -> CompileTarget.HLSL;
            case WGSL -> CompileTarget.WGSL;
            case METAL -> CompileTarget.METAL;
            case DXIL -> CompileTarget.DXIL;
            case PTX -> CompileTarget.PTX;
        };
    }

    private static MatrixLayout toRefuxMatrixLayout(ShaderMatrixLayout layout) {
        return switch (layout) {
            case COLUMN_MAJOR -> MatrixLayout.COLUMN_MAJOR;
            case ROW_MAJOR -> MatrixLayout.ROW_MAJOR;
        };
    }

    private static OptimizationLevel toRefuxOptLevel(ShaderOptLevel level) {
        return switch (level) {
            case NONE -> OptimizationLevel.NONE;
            case DEFAULT -> OptimizationLevel.DEFAULT;
            case HIGH -> OptimizationLevel.HIGH;
            case MAXIMAL -> OptimizationLevel.MAXIMAL;
        };
    }

    int bucketCount() {
        return buckets.size();
    }

    int sessionsCreated() {
        int sum = 0;
        for (Bucket bucket : buckets.values()) {
            synchronized (bucket) {
                sum += bucket.created;
            }
        }
        return sum;
    }

    static String canonical(ShaderCompileOptions options) {
        StringBuilder sb = new StringBuilder(224);
        sb.append("target=").append(options.target());
        sb.append("|profile=").append(options.profile());
        sb.append("|matrix=").append(options.matrixLayout());
        sb.append("|opt=").append(options.optimizationLevel());
        sb.append("|caps=").append(String.join(",", options.capabilities()));
        sb.append("|overlay=").append(options.overlay().contentDigest());
        sb.append("|defines=");
        boolean first = true;
        for (Map.Entry<String, String> entry : new TreeMap<>(options.defines()).entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    private static String configKey(ShaderCompileOptions options) {
        return ShaderCacheKey.sha256Hex(canonical(options));
    }

    /**
     * Advances the pool generation and evicts/closes all currently idle pooled Slang sessions
     * without orphaning active buckets or waiters; in-flight leases from older generations are
     * closed automatically upon release instead of returning to the pool.
     */
    void evictIdleSessions() {
        if (closed) {
            return;
        }
        poolGeneration.incrementAndGet();
        List<PooledSession> toClose = new ArrayList<>();
        for (Bucket bucket : buckets.values()) {
            synchronized (bucket) {
                int drained = 0;
                while (!bucket.idle.isEmpty()) {
                    toClose.add(bucket.idle.pollFirst());
                    drained++;
                }
                if (drained > 0) {
                    bucket.created = Math.max(0, bucket.created - drained);
                    bucket.notifyAll();
                }
            }
        }
        closeAllQuietly(toClose);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        poolGeneration.incrementAndGet();
        List<PooledSession> toClose = new ArrayList<>();
        for (Bucket bucket : buckets.values()) {
            synchronized (bucket) {
                while (!bucket.idle.isEmpty()) {
                    toClose.add(bucket.idle.pollFirst());
                }
                bucket.created = 0;
                bucket.notifyAll();
            }
        }
        buckets.clear();
        closeAllQuietly(toClose);
    }
}
