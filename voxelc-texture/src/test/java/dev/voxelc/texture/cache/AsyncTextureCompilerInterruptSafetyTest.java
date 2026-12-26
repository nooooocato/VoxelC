package dev.voxelc.texture.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.texture.rule.TextureRuleConfig;
import dev.voxelc.texture.rule.TextureRuleResolver;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CancellationException;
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
 * Red-first NIO {@code ZipFileSystem} interrupt-safety tests for {@link AsyncTextureCompiler}.
 *
 * <p>Verifies that closing {@link AsyncTextureCompiler} never interrupts worker threads reading
 * from a shared NIO {@code ZipFileSystem} (which would otherwise close the underlying {@code
 * FileChannel} JVM-wide via {@code AbstractInterruptibleChannel}), while cleanly skipping queued
 * tasks without hanging callers.
 */
class AsyncTextureCompilerInterruptSafetyTest {

    @Test
    void closeDoesNotInterruptActiveZipFileSystemReadOrCloseSharedChannelAndSkipsQueuedTasks(
            @TempDir Path tempDir) throws Exception {
        Path zipPath = tempDir.resolve("pack.zip");
        byte[] entry0Bytes =
                ("entry-0-payload-" + "A".repeat(4096)).getBytes(StandardCharsets.UTF_8);
        byte[] entry1Bytes =
                ("entry-1-payload-" + "B".repeat(4096)).getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("assets/minecraft/textures/block/entry0.bin"));
            zos.write(entry0Bytes);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("assets/minecraft/textures/block/entry1.bin"));
            zos.write(entry1Bytes);
            zos.closeEntry();
        }

        URI zipUri = URI.create("jar:" + zipPath.toUri());
        PackTextureDiskCache diskCache =
                new PackTextureDiskCache(tempDir.resolve("cache"), "zip_safety");
        TextureRuleResolver resolver = new TextureRuleResolver(TextureRuleConfig.defaults());

        try (FileSystem zipFs = FileSystems.newFileSystem(zipUri, Map.of());
                AsyncTextureCompiler compiler = new AsyncTextureCompiler(diskCache, resolver, 1)) {

            CountDownLatch activeReadingLatch = new CountDownLatch(1);
            CountDownLatch allowFinishLatch = new CountDownLatch(1);
            AtomicBoolean workerInterruptedDuringClose = new AtomicBoolean(false);
            AtomicReference<Throwable> activeTaskError = new AtomicReference<>();
            AtomicInteger queuedBodiesExecuted = new AtomicInteger(0);

            CompletableFuture<byte[]> activeFuture =
                    compiler.submitWorkerTask(() -> {
                        Path entry = zipFs.getPath("/assets/minecraft/textures/block/entry0.bin");
                        try (InputStream stream = Files.newInputStream(entry)) {
                            byte[] prefix = stream.readNBytes(16);
                            activeReadingLatch.countDown();
                            if (!allowFinishLatch.await(5, TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "Timed out waiting to finish active ZIP read");
                            }
                            if (Thread.currentThread().isInterrupted()) {
                                workerInterruptedDuringClose.set(true);
                            }
                            byte[] rest = stream.readAllBytes();
                            byte[] full = new byte[prefix.length + rest.length];
                            System.arraycopy(prefix, 0, full, 0, prefix.length);
                            System.arraycopy(rest, 0, full, prefix.length, rest.length);
                            return full;
                        } catch (Throwable t) {
                            activeTaskError.set(t);
                            if (t instanceof InterruptedException) {
                                workerInterruptedDuringClose.set(true);
                                Thread.currentThread().interrupt();
                            }
                            throw new RuntimeException(t);
                        }
                    });

            CompletableFuture<byte[]> queuedWorkerFuture =
                    compiler.submitWorkerTask(() -> {
                        queuedBodiesExecuted.incrementAndGet();
                        try {
                            return Files.readAllBytes(
                                    zipFs.getPath("/assets/minecraft/textures/block/entry1.bin"));
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });

            SpriteCompileInput queuedSprite =
                    new SpriteCompileInput(
                            "minecraft:block/queued_stone",
                            16,
                            16,
                            1,
                            new byte[16 * 16 * 4],
                            null,
                            false,
                            null);
            CompletableFuture<CompiledTextureArtifact> queuedProgressiveFuture =
                    compiler.submitProgressive(queuedSprite);

            assertTrue(
                    activeReadingLatch.await(5, TimeUnit.SECONDS),
                    "Active worker task did not enter ZIP InputStream read in time");
            assertFalse(compiler.isClosed());

            // Close compiler while worker is actively mid-read on ZipFileSystem.
            compiler.close();
            compiler.close();
            assertTrue(compiler.isClosed());

            // Give any spurious interrupt a moment to propagate before releasing the active reader.
            Thread.sleep(50);
            allowFinishLatch.countDown();

            byte[] activeResult = activeFuture.get(5, TimeUnit.SECONDS);
            assertNull(
                    activeTaskError.get(),
                    "Active ZIP read must not fail with ClosedByInterruptException");
            assertArrayEquals(entry0Bytes, activeResult);
            assertFalse(
                    workerInterruptedDuringClose.get(),
                    "AsyncTextureCompiler.close() must NEVER interrupt worker threads");

            // Queued tasks submitted before close() must complete cleanly without running their
            // body or hanging.
            assertThrows(
                    CancellationException.class, () -> queuedWorkerFuture.get(5, TimeUnit.SECONDS));
            assertThrows(Exception.class, () -> queuedProgressiveFuture.get(5, TimeUnit.SECONDS));
            assertEquals(
                    0,
                    queuedBodiesExecuted.get(),
                    "Queued worker task body must be skipped once compiler is closed");
            assertEquals(
                    0,
                    compiler.cacheMisses(),
                    "Queued progressive sprite must skip KTX2 encoding after close()");

            // Independent thread must still be able to read the shared ZipFileSystem cleanly.
            byte[] independentRead =
                    CompletableFuture.supplyAsync(
                                    () -> {
                                        try {
                                            return Files.readAllBytes(
                                                    zipFs.getPath(
                                                            "/assets/minecraft/textures/block/entry1.bin"));
                                        } catch (IOException e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                            .get(5, TimeUnit.SECONDS);
            assertArrayEquals(entry1Bytes, independentRead);
            assertTrue(
                    zipFs.isOpen(), "Shared ZipFileSystem must remain open after compiler.close()");

            // Submissions after close() must skip work without blocking or throwing
            // RejectedExecutionException.
            AtomicInteger postCloseExecuted = new AtomicInteger();
            CompletableFuture<String> postCloseFuture =
                    compiler.submitWorkerTask(() -> {
                        postCloseExecuted.incrementAndGet();
                        return "should-not-run";
                    });
            assertThrows(
                    CancellationException.class, () -> postCloseFuture.get(2, TimeUnit.SECONDS));
            assertEquals(0, postCloseExecuted.get());
        }
    }
}
