package dev.voxelc.compiler.backend.refux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.voxelc.compiler.api.ShaderCompileOptions;
import io.github.refux.slang.GlobalSession;
import io.github.refux.slang.Slang;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link SlangSessionPool} (Spec FR-1 shared sessions, cross-config parallelism).
 *
 * <p>The bucket key is what decides whether two compiles share a parsed-module cache, so the
 * ordering and distinctness properties are asserted directly; the borrow/release contract is
 * exercised against real Slang sessions because that is the only way to prove a session is not
 * handed to two threads at once.
 */
final class SlangSessionPoolTest {

    @Test
    void canonicalTextIsStableAcrossDefineOrdering() {
        var a = ShaderCompileOptions.spirv15(Map.of("B", "2", "A", "1"));
        var b = ShaderCompileOptions.spirv15(Map.of("A", "1", "B", "2"));

        assertEquals(
                SlangSessionPool.canonical(a),
                SlangSessionPool.canonical(b),
                "map iteration order must not split a bucket");
    }

    @Test
    void canonicalTextDistinguishesEveryInputThatChangesOutput() {
        var baseline = SlangSessionPool.canonical(ShaderCompileOptions.spirv15(Map.of("A", "1")));

        assertNotEquals(
                baseline,
                SlangSessionPool.canonical(ShaderCompileOptions.spirv15(Map.of("A", "2"))),
                "define value must split buckets");
        assertNotEquals(
                baseline,
                SlangSessionPool.canonical(
                        ShaderCompileOptions.spirv15(Map.of("A", "1", "B", "1"))),
                "an extra define must split buckets");
        assertNotEquals(
                baseline,
                SlangSessionPool.canonical(ShaderCompileOptions.glsl460(Map.of("A", "1"))),
                "target and profile must split buckets");
    }

    @Test
    void perPassMacrosSelectDifferentBuckets() {
        // LARRABEE_OPAQUE_ONLY lives in ComputePassId.compileMacros, so the two raster variants
        // must
        // never share a session: sharing would let each variant see the other's cached module.
        var opaque = ShaderCompileOptions.spirv15(Map.of("LARRABEE_OPAQUE_ONLY", "1"));
        var cutout = ShaderCompileOptions.spirv15(Map.of("LARRABEE_OPAQUE_ONLY", "0"));

        assertNotEquals(SlangSessionPool.canonical(opaque), SlangSessionPool.canonical(cutout));
    }

    @Test
    void sessionsPerConfigurationAreCappedAtOneUntilUpstreamThreadSafetyIsFixed() {
        // This is a guard, not a performance preference. Two sessions of one GlobalSession driven
        // concurrently fault inside slang-compiler.dll (see SlangShaderCompiler's UPSTREAM
        // LIMITATION note). Raising this without making the binding thread-safe would crash the
        // JVM.
        assertEquals(
                1,
                SlangSessionPool.MAX_SESSIONS_PER_CONFIG,
                "compilation is serial until the Slang binding is thread-safe");
    }

    @Test
    @Tag("contract")
    void borrowedSessionsAreReusedNotAccumulated() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) ->
                                    SlangSessionPool.defaultSessionFactory(
                                            global, options, fileSystem, diagnostics),
                            overlay ->
                                    new ClasspathSlangFileSystem(
                                            SlangSessionPoolTest.class.getClassLoader(),
                                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                            overlay));
            try (pool) {
                var options = ShaderCompileOptions.spirv15(Map.of("PROBE", "1"));

                for (int i = 0; i < 3; i++) {
                    try (var lease = pool.borrow(options)) {
                        assertNotNull(lease.session());
                    }
                }

                assertEquals(
                        1,
                        pool.sessionsCreated(),
                        "with a cap of one, repeated borrows must reuse the same session");
                assertEquals(1, pool.bucketCount());
            }
        }
    }

    @Test
    @Tag("contract")
    void distinctConfigurationsStillGetDistinctBuckets() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) ->
                                    SlangSessionPool.defaultSessionFactory(
                                            global, options, fileSystem, diagnostics),
                            overlay ->
                                    new ClasspathSlangFileSystem(
                                            SlangSessionPoolTest.class.getClassLoader(),
                                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                            overlay));
            try (pool) {
                try (var a = pool.borrow(ShaderCompileOptions.spirv15(Map.of("PROBE", "1")))) {
                    assertNotNull(a.session());
                }
                try (var b = pool.borrow(ShaderCompileOptions.spirv15(Map.of("PROBE", "2")))) {
                    assertNotNull(b.session());
                }
                assertEquals(
                        2,
                        pool.bucketCount(),
                        "different macros must not share a parsed-module cache");
            }
        }
    }

    @Test
    @Tag("contract")
    void borrowAfterCloseThrows() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) ->
                                    SlangSessionPool.defaultSessionFactory(
                                            global, options, fileSystem, diagnostics),
                            overlay ->
                                    new ClasspathSlangFileSystem(
                                            SlangSessionPoolTest.class.getClassLoader(),
                                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                            overlay));
            pool.close();

            assertThrows(
                    IllegalStateException.class,
                    () -> pool.borrow(ShaderCompileOptions.spirv15(Map.of("PROBE", "1"))));
        }
    }

    @Test
    @Tag("contract")
    void leaseCloseIsIdempotent() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) ->
                                    SlangSessionPool.defaultSessionFactory(
                                            global, options, fileSystem, diagnostics),
                            overlay ->
                                    new ClasspathSlangFileSystem(
                                            SlangSessionPoolTest.class.getClassLoader(),
                                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                            overlay));
            try (pool) {
                var lease = pool.borrow(ShaderCompileOptions.spirv15(Map.of("PROBE", "1")));
                lease.close();
                lease.close();

                try (var reused = pool.borrow(ShaderCompileOptions.spirv15(Map.of("PROBE", "1")))) {
                    assertEquals(
                            1,
                            pool.sessionsCreated(),
                            "a double close must not duplicate the pooled session");
                    assertEquals(1, pool.bucketCount());
                }
            }
        }
    }

    @Test
    @Tag("contract")
    void transientCreationFailureDoesNotDeadlockSubsequentBorrow() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            AtomicInteger fsAttempts = new AtomicInteger();
            AtomicInteger sessionAttempts = new AtomicInteger();
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) -> {
                                if (sessionAttempts.incrementAndGet() == 1) {
                                    throw new IllegalStateException(
                                            "transient session creation failure");
                                }
                                return SlangSessionPool.defaultSessionFactory(
                                        global, options, fileSystem, diagnostics);
                            },
                            overlay -> {
                                if (fsAttempts.incrementAndGet() == 1) {
                                    throw new IllegalStateException(
                                            "transient filesystem creation failure");
                                }
                                return new ClasspathSlangFileSystem(
                                        SlangSessionPoolTest.class.getClassLoader(),
                                        ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                        overlay);
                            });
            try (pool) {
                var options = ShaderCompileOptions.spirv15(Map.of("PROBE", "transient"));

                assertThrows(IllegalStateException.class, () -> pool.borrow(options));
                assertEquals(
                        0,
                        pool.sessionsCreated(),
                        "failed fileSystemFactory must not increment created session counter");

                assertThrows(IllegalStateException.class, () -> pool.borrow(options));
                assertEquals(
                        0,
                        pool.sessionsCreated(),
                        "failed sessionFactory must not increment created session counter");

                assertTimeoutPreemptively(
                        Duration.ofSeconds(5),
                        () -> {
                            try (var lease = pool.borrow(options)) {
                                assertNotNull(lease.session());
                            }
                        });
                assertEquals(
                        1,
                        pool.sessionsCreated(),
                        "subsequent borrow after transient failures must succeed and create one session");
            }
        }
    }

    @Test
    @Tag("contract")
    void evictDuringActiveLeaseDiscardsStaleSessionOnReleaseWithoutDeadlockingWaiters() {
        try (GlobalSession global = Slang.createGlobalSession()) {
            AtomicInteger createdCount = new AtomicInteger();
            SlangSessionPool pool =
                    new SlangSessionPool(
                            (options, fileSystem, diagnostics) -> {
                                createdCount.incrementAndGet();
                                return SlangSessionPool.defaultSessionFactory(
                                        global, options, fileSystem, diagnostics);
                            },
                            overlay ->
                                    new ClasspathSlangFileSystem(
                                            SlangSessionPoolTest.class.getClassLoader(),
                                            ClasspathSlangFileSystem.DEFAULT_SHADER_ROOT,
                                            overlay));
            try (pool) {
                var options = ShaderCompileOptions.spirv15(Map.of("PROBE", "evict-race"));
                var firstLease = pool.borrow(options);
                var firstSession = firstLease.session();
                assertEquals(1, createdCount.get());

                // Evict while firstLease is still checked out; releasing firstLease must close it
                // instead of re-inserting it into the pool.
                pool.evictIdleSessions();
                firstLease.close();
                assertEquals(
                        0,
                        pool.sessionsCreated(),
                        "stale lease released after eviction must be closed and decremented");

                assertTimeoutPreemptively(
                        Duration.ofSeconds(5),
                        () -> {
                            try (var secondLease = pool.borrow(options)) {
                                assertNotEquals(
                                        firstSession,
                                        secondLease.session(),
                                        "borrow after eviction must receive a fresh session, never a stale one");
                            }
                        });
                assertEquals(2, createdCount.get());
            }
        }
    }
}
