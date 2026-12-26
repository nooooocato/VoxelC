package dev.voxelc.core.shader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-first NIO {@code ZipFileSystem} interrupt-safety tests for {@link ShaderPackHotReloadBridge}.
 */
final class ShaderPackHotReloadBridgeInterruptSafetyTest {

    @Test
    void closeDoesNotInterruptActiveZipFileSystemReadAndSkipsQueuedReloads(@TempDir Path tempDir)
            throws Exception {
        Path zipPath = tempDir.resolve("shaders.zip");
        byte[] shaderBytes = "module test_shader;\n".repeat(128).getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("assets/voxelc/shaders/test.slang"));
            zos.write(shaderBytes);
            zos.closeEntry();
        }

        URI zipUri = URI.create("jar:" + zipPath.toUri());
        AtomicInteger fallbackCalls = new AtomicInteger();

        try (FileSystem zipFs = FileSystems.newFileSystem(zipUri, Map.of());
                ShaderPackHotReloadBridge<String> bridge =
                        new ShaderPackHotReloadBridge<>(
                                "init-pack",
                                () -> {
                                    fallbackCalls.incrementAndGet();
                                    return "fallback-pack";
                                })) {

            CountDownLatch activeReadingLatch = new CountDownLatch(1);
            CountDownLatch allowFinishLatch = new CountDownLatch(1);
            AtomicBoolean workerInterrupted = new AtomicBoolean(false);
            AtomicReference<Throwable> activeError = new AtomicReference<>();
            AtomicReference<byte[]> readBack = new AtomicReference<>();
            AtomicInteger queuedExecuted = new AtomicInteger(0);

            CompletableFuture<Void> activeFuture =
                    bridge.requestReload(() -> {
                        Path entry = zipFs.getPath("/assets/voxelc/shaders/test.slang");
                        try (InputStream stream = Files.newInputStream(entry)) {
                            byte[] prefix = stream.readNBytes(12);
                            activeReadingLatch.countDown();
                            if (!allowFinishLatch.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "Timed out waiting to finish active reload ZIP read");
                            }
                            if (Thread.currentThread().isInterrupted()) {
                                workerInterrupted.set(true);
                            }
                            byte[] rest = stream.readAllBytes();
                            byte[] full = new byte[prefix.length + rest.length];
                            System.arraycopy(prefix, 0, full, 0, prefix.length);
                            System.arraycopy(rest, 0, full, prefix.length, rest.length);
                            readBack.set(full);
                            return "reloaded-v1";
                        } catch (Throwable t) {
                            activeError.set(t);
                            if (t instanceof InterruptedException) {
                                workerInterrupted.set(true);
                                Thread.currentThread().interrupt();
                            }
                            throw new RuntimeException(t);
                        }
                    });

            CompletableFuture<Void> queuedFuture =
                    bridge.requestReload(() -> {
                        queuedExecuted.incrementAndGet();
                        return "queued-should-not-run";
                    });

            assertTrue(activeReadingLatch.await(5, TimeUnit.SECONDS));

            bridge.close();
            Thread.sleep(50);
            allowFinishLatch.countDown();

            activeFuture.get(5, TimeUnit.SECONDS);
            queuedFuture.get(5, TimeUnit.SECONDS);

            assertNull(
                    activeError.get(),
                    "Active ZIP read must not fail with ClosedByInterruptException");
            assertArrayEquals(shaderBytes, readBack.get());
            assertFalse(
                    workerInterrupted.get(),
                    "ShaderPackHotReloadBridge.close() must NEVER interrupt VoxelC-Slang-Compiler");
            assertEquals(
                    0,
                    queuedExecuted.get(),
                    "Queued reload task must skip packCompiler.get() after bridge is closed");
            assertEquals(
                    0,
                    fallbackCalls.get(),
                    "Skipped closed reload must not invoke vanillaDirectPackFallback");

            byte[] independentRead =
                    CompletableFuture.supplyAsync(
                                    () -> {
                                        try {
                                            return Files.readAllBytes(
                                                    zipFs.getPath(
                                                            "/assets/voxelc/shaders/test.slang"));
                                        } catch (IOException e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                            .get(5, TimeUnit.SECONDS);
            assertArrayEquals(shaderBytes, independentRead);
            assertTrue(zipFs.isOpen(), "Shared ZipFileSystem must stay open after bridge.close()");

            assertThrows(IllegalStateException.class, () -> bridge.requestReload(() -> "late"));
        }
    }
}
