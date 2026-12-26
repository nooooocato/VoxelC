package dev.voxelc.compiler.backend.refux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pure-Java L0 tests for {@link CompileExecutorLifecycle} verifying that batch cancellation and
 * executor shutdown never interrupt active NIO {@code ZipFileSystem} reads.
 */
final class CompileExecutorLifecycleInterruptSafetyTest {

    @Test
    void shutdownGracefullyAndCancelPendingNeverInterruptActiveZipFileSystemRead(
            @TempDir Path tempDir) throws Exception {
        Path zipPath = tempDir.resolve("slang-assets.zip");
        byte[] shaderBytes = "module sample_shader;\n".repeat(128).getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("assets/voxelc/shaders/sample.slang"));
            zos.write(shaderBytes);
            zos.closeEntry();
        }

        URI zipUri = URI.create("jar:" + zipPath.toUri());
        ExecutorService executor =
                new ThreadPoolExecutor(
                        1,
                        1,
                        5L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(),
                        runnable -> {
                            Thread t = new Thread(runnable, "VoxelC-Slang-Parallel");
                            t.setDaemon(true);
                            return t;
                        });

        try (FileSystem zipFs = FileSystems.newFileSystem(zipUri, Map.of())) {
            AtomicBoolean closed = new AtomicBoolean(false);
            CountDownLatch readingLatch = new CountDownLatch(1);
            CountDownLatch allowFinishLatch = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean(false);
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicReference<byte[]> readBytesRef = new AtomicReference<>();
            AtomicInteger queuedExecuted = new AtomicInteger(0);

            Future<byte[]> active =
                    executor.submit(() -> {
                        Path entry = zipFs.getPath("/assets/voxelc/shaders/sample.slang");
                        try (InputStream stream = Files.newInputStream(entry)) {
                            byte[] prefix = stream.readNBytes(16);
                            readingLatch.countDown();
                            if (!allowFinishLatch.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Timed out waiting in ZIP read");
                            }
                            if (Thread.currentThread().isInterrupted()) {
                                interrupted.set(true);
                            }
                            byte[] rest = stream.readAllBytes();
                            byte[] full = new byte[prefix.length + rest.length];
                            System.arraycopy(prefix, 0, full, 0, prefix.length);
                            System.arraycopy(rest, 0, full, prefix.length, rest.length);
                            readBytesRef.set(full);
                            return full;
                        } catch (Throwable t) {
                            error.set(t);
                            if (t instanceof InterruptedException) {
                                interrupted.set(true);
                                Thread.currentThread().interrupt();
                            }
                            throw t;
                        }
                    });

            Future<byte[]> queued =
                    executor.submit(() -> {
                        if (closed.get()) {
                            throw new IllegalStateException("Backend closed");
                        }
                        queuedExecuted.incrementAndGet();
                        return Files.readAllBytes(
                                zipFs.getPath("/assets/voxelc/shaders/sample.slang"));
                    });

            assertTrue(readingLatch.await(5, TimeUnit.SECONDS));

            // Cancel pending without interrupting running task, then shut down gracefully.
            closed.set(true);
            CompileExecutorLifecycle.cancelPendingWithoutInterrupt(List.of(active, queued));
            CompletableFuture<Void> shutdownFuture =
                    CompletableFuture.runAsync(() ->
                            CompileExecutorLifecycle.shutdownGracefullyWithoutInterrupt(
                                    executor, 5, TimeUnit.SECONDS));

            Thread.sleep(50);
            allowFinishLatch.countDown();

            shutdownFuture.get(5, TimeUnit.SECONDS);

            assertNull(error.get(), "Active ZIP read must not see ClosedByInterruptException");
            assertArrayEquals(shaderBytes, readBytesRef.get());
            assertFalse(interrupted.get(), "Graceful shutdown/cancel must never interrupt worker");
            assertTrue(active.isCancelled());
            assertTrue(queued.isCancelled());
            assertEquals(0, queuedExecuted.get());
            assertTrue(zipFs.isOpen(), "ZipFileSystem must remain open");
            assertArrayEquals(
                    shaderBytes,
                    CompletableFuture.supplyAsync(
                                    () -> {
                                        try {
                                            return Files.readAllBytes(
                                                    zipFs.getPath(
                                                            "/assets/voxelc/shaders/sample.slang"));
                                        } catch (IOException e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                            .get(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
        }
    }
}
