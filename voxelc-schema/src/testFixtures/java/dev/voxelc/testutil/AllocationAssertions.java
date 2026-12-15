package dev.voxelc.testutil;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Real JVM heap allocation assertions powered by {@link com.sun.management.ThreadMXBean#getCurrentThreadAllocatedBytes()}.
 */
public final class AllocationAssertions {

    private AllocationAssertions() {
    }

    /**
     * Warms up {@code hotPath} and asserts that {@code measuredIterations} consecutive invocations
     * allocate exactly {@code 0} bytes on the current thread.
     *
     * @param warmupIterations   number of warmup runs to trigger JIT compilation
     * @param measuredIterations number of measured runs
     * @param hotPath            steady-state operation under test (must not capture allocating closures)
     * @param label              diagnostic label for failure messages
     */
    public static void assertZeroAllocations(
            int warmupIterations,
            int measuredIterations,
            Runnable hotPath,
            String label) {
        long allocated = measureAllocatedBytes(warmupIterations, measuredIterations, hotPath);
        assertEquals(0L, allocated, () -> String.format(
                "%s allocated %d bytes across %d steady-state iterations (%.2f B/iter)",
                label, allocated, measuredIterations, (double) allocated / measuredIterations));
    }

    /**
     * Measures heap bytes allocated on the current thread across {@code measuredIterations} after warmup.
     *
     * @param warmupIterations   warmup iterations
     * @param measuredIterations measured iterations
     * @param hotPath            operation to run
     * @return total bytes allocated during {@code measuredIterations}
     */
    public static long measureAllocatedBytes(int warmupIterations, int measuredIterations, Runnable hotPath) {
        Objects.requireNonNull(hotPath, "hotPath");
        java.lang.management.ThreadMXBean raw = ManagementFactory.getThreadMXBean();
        assumeTrue(raw instanceof ThreadMXBean, "com.sun.management.ThreadMXBean unavailable");
        ThreadMXBean bean = (ThreadMXBean) raw;
        assumeTrue(bean.isThreadAllocatedMemorySupported(), "Thread allocated memory measurement unsupported");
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
