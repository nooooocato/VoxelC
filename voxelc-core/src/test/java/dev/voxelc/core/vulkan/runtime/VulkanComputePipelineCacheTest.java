package dev.voxelc.core.vulkan.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.voxelc.compiler.cache.ShaderArtifactCache;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Red-phase tests for {@code VkPipelineCache} disk persistence in {@link VulkanComputePipelineSet}
 * (FR-1: load cached blob, corrupt-blob fallback, save updated blob, always destroy native handle).
 */
final class VulkanComputePipelineCacheTest {

    @Test
    void loadsPersistedBlobAndStoresUpdatedPipelineCache(@TempDir Path dir) throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir);
        byte[] initialBlob = "initial-vk-pipeline-cache".getBytes(StandardCharsets.UTF_8);
        byte[] updatedBlob =
                "updated-vk-pipeline-cache-with-11-psos".getBytes(StandardCharsets.UTF_8);
        cache.storePipelineCache("10de_1b80_driver1_uuid1", initialBlob);

        List<byte[]> receivedInitialData = new ArrayList<>();
        AtomicInteger destroyedCount = new AtomicInteger();

        VulkanComputePipelineSet.PipelineCacheOps ops =
                new VulkanComputePipelineSet.PipelineCacheOps() {
                    @Override
                    public long createPipelineCache(byte[] initialData) {
                        receivedInitialData.add(initialData);
                        return 0xCAFE_0001L;
                    }

                    @Override
                    public byte[] getPipelineCacheData(long cacheHandle) {
                        assertEquals(0xCAFE_0001L, cacheHandle);
                        return updatedBlob;
                    }

                    @Override
                    public void destroyPipelineCache(long cacheHandle) {
                        assertEquals(0xCAFE_0001L, cacheHandle);
                        destroyedCount.incrementAndGet();
                    }
                };

        long handle =
                VulkanComputePipelineSet.withPipelineCache(
                        cache,
                        "10de_1b80_driver1_uuid1",
                        ops,
                        pipelineCacheHandle -> assertEquals(0xCAFE_0001L, pipelineCacheHandle));

        assertEquals(0xCAFE_0001L, handle);
        assertEquals(1, receivedInitialData.size());
        assertArrayEquals(initialBlob, receivedInitialData.getFirst());
        assertEquals(
                1, destroyedCount.get(), "VkPipelineCache handle must be destroyed after build");
        assertArrayEquals(
                updatedBlob, cache.loadPipelineCache("10de_1b80_driver1_uuid1").orElseThrow());
    }

    @Test
    void fallsBackToEmptyPipelineCacheWhenCorruptBlobIsRejected(@TempDir Path dir)
            throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir);
        cache.storePipelineCache("corrupt-key", new byte[] {1, 2, 3, 4});

        List<Integer> initialLengths = new ArrayList<>();
        AtomicInteger destroyedCount = new AtomicInteger();

        VulkanComputePipelineSet.PipelineCacheOps ops =
                new VulkanComputePipelineSet.PipelineCacheOps() {
                    @Override
                    public long createPipelineCache(byte[] initialData) {
                        initialLengths.add(initialData == null ? 0 : initialData.length);
                        if (initialData != null && initialData.length > 0) {
                            throw new IllegalStateException(
                                    "Driver rejected stale VkPipelineCache header");
                        }
                        return 0xBEEF_0002L;
                    }

                    @Override
                    public byte[] getPipelineCacheData(long cacheHandle) {
                        return new byte[] {9, 8, 7};
                    }

                    @Override
                    public void destroyPipelineCache(long cacheHandle) {
                        destroyedCount.incrementAndGet();
                    }
                };

        VulkanComputePipelineSet.withPipelineCache(
                cache,
                "corrupt-key",
                ops,
                pipelineCacheHandle -> assertEquals(0xBEEF_0002L, pipelineCacheHandle));

        assertEquals(
                List.of(4, 0),
                initialLengths,
                "must retry with empty initialData on driver rejection");
        assertEquals(1, destroyedCount.get());
        assertArrayEquals(
                new byte[] {9, 8, 7}, cache.loadPipelineCache("corrupt-key").orElseThrow());
    }

    @Test
    void destroysPipelineCacheHandleEvenWhenPipelineBuildThrows(@TempDir Path dir)
            throws IOException {
        ShaderArtifactCache cache = new ShaderArtifactCache(dir);
        AtomicInteger destroyedCount = new AtomicInteger();

        VulkanComputePipelineSet.PipelineCacheOps ops =
                new VulkanComputePipelineSet.PipelineCacheOps() {
                    @Override
                    public long createPipelineCache(byte[] initialData) {
                        return 0xDEAD_0003L;
                    }

                    @Override
                    public byte[] getPipelineCacheData(long cacheHandle) {
                        throw new AssertionError(
                                "should not read cache data when pipeline creation fails");
                    }

                    @Override
                    public void destroyPipelineCache(long cacheHandle) {
                        destroyedCount.incrementAndGet();
                    }
                };

        assertThrows(
                IllegalStateException.class,
                () ->
                        VulkanComputePipelineSet.withPipelineCache(
                                cache,
                                "fail-key",
                                ops,
                                _ -> {
                                    throw new IllegalStateException("boom");
                                }));

        assertEquals(1, destroyedCount.get());
        assertTrue(cache.loadPipelineCache("fail-key").isEmpty());
    }
}
