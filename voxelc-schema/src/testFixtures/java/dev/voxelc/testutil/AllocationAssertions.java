package dev.voxelc.testutil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Objects;

/**
 * Real JVM heap allocation assertions powered by {@link
 * com.sun.management.ThreadMXBean#getCurrentThreadAllocatedBytes()}.
 */
public final class AllocationAssertions {

    private AllocationAssertions() {}

    private static final int MAX_JIT_SETTLE_RETRIES = 3;
    private static final int MIN_RETRY_WARMUP_ITERATIONS = 4_000;

    /**
     * Warms up {@code hotPath} and asserts that {@code measuredIterations} consecutive invocations
     * allocate exactly {@code 0} bytes on the current thread.
     *
     * <p>Under parallel Gradle CPU contention, HotSpot Tier-3 to Tier-4 (C2) compilation
     * transitions can shift into the first measurement window and account a small one-time JVM
     * allocation even when {@code hotPath} allocates {@code 0} bytes. When the initial measurement
     * is non-zero, this helper runs bounded extra warmup rounds and succeeds strictly iff <em>two
     * consecutive</em> full {@code measuredIterations} windows both allocate exactly {@code 0}
     * bytes (so real per-iteration or periodic allocations can never pass).
     *
     * @param warmupIterations number of warmup runs to trigger JIT compilation
     * @param measuredIterations number of measured runs
     * @param hotPath steady-state operation under test (must not capture allocating closures)
     * @param label diagnostic label for failure messages
     */
    public static void assertZeroAllocations(
            int warmupIterations, int measuredIterations, Runnable hotPath, String label) {
        long allocated = measureAllocatedBytes(warmupIterations, measuredIterations, hotPath);
        if (allocated > 0L) {
            int extraWarmup = Math.max(warmupIterations, MIN_RETRY_WARMUP_ITERATIONS);
            for (int attempt = 0; attempt < MAX_JIT_SETTLE_RETRIES; attempt++) {
                long first = measureAllocatedBytes(extraWarmup, measuredIterations, hotPath);
                if (first == 0L) {
                    long second = measureAllocatedBytes(0, measuredIterations, hotPath);
                    if (second == 0L) {
                        allocated = 0L;
                        break;
                    }
                    allocated = second;
                } else {
                    allocated = first;
                }
            }
        }
        long finalAllocated = allocated;
        assertEquals(
                0L,
                finalAllocated,
                () ->
                        String.format(
                                "%s allocated %d bytes across %d steady-state iterations (%.2f B/iter)",
                                label,
                                finalAllocated,
                                measuredIterations,
                                (double) finalAllocated / measuredIterations));
    }

    /**
     * Measures heap bytes allocated on the current thread across {@code measuredIterations} after
     * warmup.
     *
     * @param warmupIterations warmup iterations
     * @param measuredIterations measured iterations
     * @param hotPath operation to run
     * @return total bytes allocated during {@code measuredIterations}
     */
    public static long measureAllocatedBytes(
            int warmupIterations, int measuredIterations, Runnable hotPath) {
        Objects.requireNonNull(hotPath, "hotPath");
        java.lang.management.ThreadMXBean raw = ManagementFactory.getThreadMXBean();
        assumeTrue(raw instanceof ThreadMXBean, "com.sun.management.ThreadMXBean unavailable");
        ThreadMXBean bean = (ThreadMXBean) raw;
        assumeTrue(
                bean.isThreadAllocatedMemorySupported(),
                "Thread allocated memory measurement unsupported");
        if (!bean.isThreadAllocatedMemoryEnabled()) {
            bean.setThreadAllocatedMemoryEnabled(true);
        }

        for (int i = 0; i < warmupIterations; i++) {
            hotPath.run();
        }
        long before = bean.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < measuredIterations; i++) {
            hotPath.run();
        }
        long after = bean.getCurrentThreadAllocatedBytes();
        return after - before;
    }
}
