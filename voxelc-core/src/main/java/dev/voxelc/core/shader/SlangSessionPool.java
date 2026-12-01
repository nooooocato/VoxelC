package dev.voxelc.core.shader;

import io.github.refux.slang.GlobalSession;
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

/**
 * Bounded pool of Slang sessions keyed by compile configuration (Spec FR-1).
 *
 * <p>What this buys today is <b>module-cache reuse</b>: a Slang session retains parsed modules, so
 * the passes sharing one macro set stop re-parsing {@code common.config}, {@code common.v2_types}
 * and the rest once per pass. Buckets are keyed by the whole compile configuration, so a pass with
 * its own macros (e.g. {@code LARRABEE_OPAQUE_ONLY}) gets its own session and its own cache instead
 * of poisoning the shared one.
 *
 * <p><b>Not</b> cross-config parallelism. See
 * {@link SlangShaderCompiler}'s UPSTREAM LIMITATION note: driving several sessions of one
 * {@link io.github.refux.slang.GlobalSession} from multiple threads faults in
 * {@code slang-compiler.dll}. {@link #MAX_SESSIONS_PER_CONFIG} is therefore {@code 1}; raising it is
 * part of enabling real parallelism once a thread-safe binding exists.
 *
 * <p>A session is never used by two threads at once: {@link #borrow} blocks once every session in a
 * bucket is checked out. Diagnostics are collected per session and reset on borrow, which is sound
 * precisely because of that exclusivity.
 */
final class SlangSessionPool implements AutoCloseable {

    /**
     * Maximum simultaneous sessions per distinct configuration.
     *
     * <p>{@code 1} because compilation is serial (upstream native thread-safety limit). Raise this
     * together with widening {@link SlangShaderCompiler} onto a multi-threaded executor, never on
     * its own.
     */
    static final int MAX_SESSIONS_PER_CONFIG = 1;

    /** A session plus the diagnostics sink bound to it at creation time. */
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

    /** Bracket returned by {@link #borrow}; closing it returns the session to its bucket. */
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

    /** Creates a session bound to {@code options} and a diagnostics sink. */
    @FunctionalInterface
    interface SessionFactory {
        Session create(ShaderCompileOptions options, SlangFileSystem fileSystem, List<String> diagnostics);
    }

    private final SessionFactory sessionFactory;
    private final SlangFileSystem fileSystem;
    private final Map<String, ArrayBlockingQueue<PooledSession>> idle = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> created = new ConcurrentHashMap<>();
    private final Map<String, String> canonicalByKey = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /**
     * Creates a pool.
     *
     * @param sessionFactory factory creating a session for a compile configuration
     * @param fileSystem     file system resolving shader modules for every session
     */
    SlangSessionPool(SessionFactory sessionFactory, SlangFileSystem fileSystem) {
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
        this.fileSystem = Objects.requireNonNull(fileSystem, "fileSystem");
    }

    /**
     * Borrows a session for {@code options}, creating one if its bucket still has room, and clears
     * the session's diagnostic buffer.
     *
     * <p>The bucket is keyed by the whole compile configuration (macros, target, profile) <em>only</em>.
     * Different entry points of the same module (<em>resolve</em>'s {@code vertexMain} and
     * {@code fragmentMain}) deliberately share a session: a Slang session distinguishes entry points
     * at link time, so both stage variants get correct codegen from one parsed module. The disk
     * cache key is what has to separate them ({@link ShaderCacheKey} includes the entry point), not
     * the session.
     *
     * @param options compile options identifying the bucket
     * @return lease that returns the session on {@link Lease#close()}
     */
    Lease borrow(ShaderCompileOptions options) {
        Objects.requireNonNull(options, "options");
        String key = configKey(options);
        canonicalByKey.put(key, canonical(options));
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
                counter.incrementAndGet();
                List<String> diagnostics = Collections.synchronizedList(new ArrayList<>());
                PooledSession fresh = new PooledSession(
                        sessionFactory.create(options, fileSystem, diagnostics), diagnostics);
                return new Lease(key, fresh);
            }
        }

        try {
            // Every session in this bucket is checked out: wait for one to come back.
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

    /**
     * Creates a session using the standard VoxelC configuration.
     *
     * @param globalSession global Slang session
     * @param options       compile options
     * @param fileSystem    module file system
     * @param diagnostics   diagnostics sink bound to the session
     * @return created session
     */
    static Session defaultSessionFactory(
            GlobalSession globalSession,
            ShaderCompileOptions options,
            SlangFileSystem fileSystem,
            List<String> diagnostics) {
        var builder = globalSession.newSession()
                .target(options.target(), targetOpts -> targetOpts.profile(options.profile()))
                .matrixLayout(options.matrixLayout())
                .optimization(options.optimizationLevel())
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

    /** @return number of distinct session configurations currently known. */
    int bucketCount() {
        return idle.size();
    }

    /** @return total number of sessions created so far. */
    int sessionsCreated() {
        return created.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    /** @return canonical config text for {@code options}, for logging and tests. */
    static String canonical(ShaderCompileOptions options) {
        StringBuilder sb = new StringBuilder(192);
        sb.append("target=").append(options.target());
        sb.append("|profile=").append(options.profile());
        sb.append("|matrix=").append(options.matrixLayout());
        sb.append("|opt=").append(options.optimizationLevel());
        sb.append("|caps=").append(String.join(",", options.capabilities()));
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
        canonicalByKey.clear();
        for (PooledSession pooled : toClose) {
            pooled.session().close();
        }
    }
}
