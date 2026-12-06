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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Bounded pool of Slang sessions keyed by compile configuration (including virtual overlay digest).
 */
final class SlangSessionPool implements AutoCloseable {

    static final int MAX_SESSIONS_PER_CONFIG = 1;

    static final class PooledSession {
        private final Session session;
        private final List<String> diagnostics;

        private PooledSession(Session session, List<String> diagnostics) {
            this.session = session;
            this.diagnostics = diagnostics;
        }

        Session session() {
            return session;
        }

        List<String> diagnostics() {
            return diagnostics;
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
        Session create(ShaderCompileOptions options, SlangFileSystem fileSystem, List<String> diagnostics);
    }

    private final SessionFactory sessionFactory;
    private final Function<VirtualShaderOverlay, SlangFileSystem> fileSystemFactory;
    private final Map<String, ArrayBlockingQueue<PooledSession>> idle = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> created = new ConcurrentHashMap<>();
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
        ArrayBlockingQueue<PooledSession> bucket =
                idle.computeIfAbsent(key, _ -> new ArrayBlockingQueue<>(MAX_SESSIONS_PER_CONFIG));

        PooledSession pooled = bucket.poll();
        if (pooled != null) {
            pooled.diagnostics().clear();
            return new Lease(key, pooled);
        }

        AtomicInteger counter = created.computeIfAbsent(key, _ -> new AtomicInteger());
        synchronized (counter) {
            if (closed) {
                throw new IllegalStateException("SlangSessionPool is closed");
            }
            if (counter.get() < MAX_SESSIONS_PER_CONFIG) {
                List<String> diagnostics = Collections.synchronizedList(new ArrayList<>());
                SlangFileSystem fs = fileSystemFactory.apply(options.overlay());
                PooledSession fresh = new PooledSession(
                        sessionFactory.create(options, fs, diagnostics), diagnostics);
                counter.incrementAndGet();
                return new Lease(key, fresh);
            }
        }

        try {
            PooledSession returned = bucket.take();
            returned.diagnostics().clear();
            return new Lease(key, returned);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for a Slang session", e);
        }
    }

    private void release(String key, PooledSession pooled) {
        ArrayBlockingQueue<PooledSession> bucket = idle.get(key);
        if (closed || bucket == null || !bucket.offer(pooled)) {
            pooled.session().close();
        }
    }

    static Session defaultSessionFactory(
            GlobalSession globalSession,
            ShaderCompileOptions options,
            SlangFileSystem fileSystem,
            List<String> diagnostics) {
        var builder = globalSession.newSession()
                .target(toRefuxTarget(options.target()), targetOpts -> targetOpts.profile(options.profile()))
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
        return idle.size();
    }

    int sessionsCreated() {
        return created.values().stream().mapToInt(AtomicInteger::get).sum();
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
     * Evicts and closes all currently idle pooled Slang sessions and resets per-bucket counters
     * without closing the pool itself, forcing subsequent borrows to create fresh sessions.
     */
    void evictIdleSessions() {
        if (closed) {
            return;
        }
        List<PooledSession> toClose = new ArrayList<>();
        for (Map.Entry<String, ArrayBlockingQueue<PooledSession>> entry : idle.entrySet()) {
            String key = entry.getKey();
            ArrayBlockingQueue<PooledSession> bucket = entry.getValue();
            List<PooledSession> drained = new ArrayList<>();
            bucket.drainTo(drained);
            if (!drained.isEmpty()) {
                AtomicInteger counter = created.get(key);
                if (counter != null) {
                    counter.addAndGet(-drained.size());
                }
                toClose.addAll(drained);
            }
        }
        idle.clear();
        created.clear();
        for (PooledSession pooled : toClose) {
            pooled.session().close();
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        List<PooledSession> toClose = new ArrayList<>();
        for (ArrayBlockingQueue<PooledSession> bucket : idle.values()) {
            bucket.drainTo(toClose);
        }
        idle.clear();
        created.clear();
        for (PooledSession pooled : toClose) {
            pooled.session().close();
        }
    }
}
