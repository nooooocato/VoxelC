package dev.voxelc.adapter.texture;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure thread-safe circuit-breaker and error deduplicator for Tier-A parallel texture prewarming.
 *
 * <p>Unwraps {@link CompletionException} / {@link ExecutionException}, trips immediately on any
 * {@link LinkageError} ({@link NoClassDefFoundError}, {@link UnsatisfiedLinkError}, {@link
 * NoSuchMethodError}, {@link ExceptionInInitializerError}) or after {@value #MAX_UNEXPECTED_ERRORS}
 * unexpected {@link Throwable}s, and returns {@code true} from {@link #recordFailure(Throwable)}
 * strictly once for the first tripping error so callers emit a single stacktrace without flooding
 * logs.
 */
public final class TierAPrewarmCircuitBreaker {

    /** Maximum number of non-linkage unexpected worker errors tolerated before tripping. */
    public static final int MAX_UNEXPECTED_ERRORS = 3;

    private final AtomicBoolean tripped = new AtomicBoolean(false);
    private final AtomicReference<Throwable> firstFatal = new AtomicReference<>();
    private final AtomicInteger suppressedCount = new AtomicInteger(0);
    private final AtomicInteger nonFatalCount = new AtomicInteger(0);

    /**
     * Unwraps nested {@link CompletionException} and {@link ExecutionException} wrappers to expose
     * the underlying failure cause.
     */
    public static Throwable unwrap(Throwable throwable) {
        Throwable cur = throwable;
        while ((cur instanceof CompletionException || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * Returns {@code true} if {@code throwable} or any cause in its chain is a {@link
     * LinkageError}.
     */
    public static boolean isFatalLinkageError(Throwable throwable) {
        Throwable cur = unwrap(throwable);
        while (cur != null) {
            if (cur instanceof LinkageError) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /**
     * Records a worker failure.
     *
     * @param throwable failure thrown by a prewarm worker or reload step
     * @return {@code true} strictly once when this call trips the circuit-breaker (caller should
     *     log one full stacktrace); {@code false} for sub-threshold errors or suppressed repeats
     */
    public boolean recordFailure(Throwable throwable) {
        if (throwable == null) {
            return false;
        }
        Throwable root = unwrap(throwable);
        if (tripped.get()) {
            suppressedCount.incrementAndGet();
            return false;
        }
        if (isFatalLinkageError(root)) {
            if (tripped.compareAndSet(false, true)) {
                firstFatal.compareAndSet(null, root);
                return true;
            }
            suppressedCount.incrementAndGet();
            return false;
        }
        int count = nonFatalCount.incrementAndGet();
        if (count >= MAX_UNEXPECTED_ERRORS) {
            if (tripped.compareAndSet(false, true)) {
                firstFatal.compareAndSet(null, root);
                return true;
            }
            suppressedCount.incrementAndGet();
            return false;
        }
        return false;
    }

    /**
     * Returns whether the circuit-breaker has tripped and all remaining prewarm work should abort.
     */
    public boolean isTripped() {
        return tripped.get();
    }

    /** Returns whether the breaker tripped due to a fatal {@link LinkageError}. */
    public boolean isLinkageErrorTripped() {
        Throwable fatal = firstFatal.get();
        return fatal != null && isFatalLinkageError(fatal);
    }

    /** Returns the unwrapped first tripping error, or {@code null} if not yet tripped. */
    public Throwable firstFatal() {
        return firstFatal.get();
    }

    /** Returns the number of duplicate/subsequent failures silently suppressed after tripping. */
    public int suppressedCount() {
        return suppressedCount.get();
    }

    /** Returns the number of non-linkage unexpected errors observed prior to (or causing) trip. */
    public int nonFatalCount() {
        return nonFatalCount.get();
    }
}
