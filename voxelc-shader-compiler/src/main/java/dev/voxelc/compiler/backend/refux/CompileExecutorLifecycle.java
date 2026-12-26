package dev.voxelc.compiler.backend.refux;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Non-interrupting executor shutdown and batch-cancellation helpers for Slang compilation.
 *
 * <p>Never invokes {@code shutdownNow()} or {@code Future.cancel(true)} because sending {@code
 * Thread.interrupt()} to worker threads reading JAR/ZIP resources via Java NIO closes shared {@code
 * ZipFileSystem} channels JVM-wide.
 */
final class CompileExecutorLifecycle {

    private CompileExecutorLifecycle() {}

    static void shutdownGracefullyWithoutInterrupt(
            ExecutorService executor, long timeout, TimeUnit unit) {
        executor.shutdown();
        try {
            executor.awaitTermination(timeout, unit);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    static <T> void cancelPendingWithoutInterrupt(List<Future<T>> futures) {
        for (Future<T> future : futures) {
            future.cancel(false);
        }
    }
}
