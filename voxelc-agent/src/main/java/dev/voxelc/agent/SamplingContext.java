package dev.voxelc.agent;

import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Immutable per-frame correlation context propagated across render, mesher, and compiler threads
 * via JDK 25 {@link ScopedValue} with zero {@code ThreadLocal} leaks (Spec Section 3.1).
 *
 * @param frameIndex  monotonic frame number ({@code -1} when unbound)
 * @param renderStage logical render stage or subsystem name
 * @param threadRole  classified worker role
 */
public record SamplingContext(long frameIndex, String renderStage, ThreadRole threadRole) {

    /**
     * Thread role classification for cross-thread sampling correlation.
     */
    public enum ThreadRole {
        RENDER_THREAD,
        MESHER_WORKER,
        SLANG_COMPILER,
        HTTP_INSPECTOR,
        UNKNOWN
    }

    /**
     * Default sentinel context returned when {@link #CURRENT} is not bound.
     */
    public static final SamplingContext UNBOUND = new SamplingContext(-1L, "unbound", ThreadRole.UNKNOWN);

    /**
     * Scoped value binding the active {@link SamplingContext} on the current execution scope.
     */
    public static final ScopedValue<SamplingContext> CURRENT = ScopedValue.newInstance();

    public SamplingContext {
        renderStage = Objects.requireNonNullElse(renderStage, "unknown");
        threadRole = Objects.requireNonNullElse(threadRole, ThreadRole.UNKNOWN);
    }

    /**
     * Returns the bound {@link SamplingContext} or {@link #UNBOUND} if none is bound.
     *
     * @return current or default sampling context
     */
    public static SamplingContext currentOrDefault() {
        return CURRENT.orElse(UNBOUND);
    }

    /**
     * Executes {@code task} with {@code context} bound to {@link #CURRENT}.
     *
     * @param context immutable context to bind
     * @param task    runnable body
     */
    public static void runWith(SamplingContext context, Runnable task) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(task, "task");
        ScopedValue.where(CURRENT, context).run(task);
    }

    /**
     * Executes {@code task} with {@code context} bound to {@link #CURRENT} and returns its result.
     *
     * @param context immutable context to bind
     * @param task    callable body
     * @param <T>     return type
     * @return result of {@code task}
     * @throws Exception if {@code task} throws
     */
    public static <T> T callWith(SamplingContext context, Callable<T> task) throws Exception {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(task, "task");
        return ScopedValue.where(CURRENT, context).call(task::call);
    }
}
